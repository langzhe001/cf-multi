package io.github.cfmulti.cf_multi.mcp

import io.github.cfmulti.cf_multi.core.MiniJson
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID

/**
 * Audit trail for MCP tool calls.
 *
 * Every call that reaches the classifier leaves an entry: what was
 * asked, how it was classified, who/what approved it, and how it
 * ended. Parameters are redacted (see [McpRedactor]) before an entry
 * is constructed, result/error summaries are redacted and capped, and
 * account identity is recorded as a display label only — never a
 * token, never a credential. Entries are plain data with JSON
 * encode/decode so the storage shard can persist them wherever it
 * likes; retention pruning and text export live here.
 */

enum class McpAuditDecision {
    /** Read-only call, ran without asking. */
    AUTO_ALLOWED,

    /** Write/high-risk call the user explicitly confirmed. */
    USER_CONFIRMED,

    /** Write/high-risk call the user refused, or policy blocked. */
    DENIED,
}

enum class McpAuditOutcome { SUCCESS, ERROR, NOT_RUN }

data class McpAuditEntry(
    val id: String,
    val timestampMs: Long,
    val toolName: String,
    val risk: McpToolRisk,
    val decision: McpAuditDecision,
    val outcome: McpAuditOutcome,
    /** Redacted JSON of the call arguments. Never raw parameters. */
    val redactedParamsJson: String,
    /** Account display label (not an id, never a credential). */
    val accountLabel: String? = null,
    /** Why the classifier graded it this way. */
    val classificationReason: String = "",
    val matchedPatternId: String? = null,
    /** Redacted, capped result summary; null when not run. */
    val resultSummary: String? = null,
    val errorSummary: String? = null,
    val durationMs: Long? = null,
) {
    fun toJson(): Map<String, Any?> = linkedMapOf(
        "id" to id,
        "timestampMs" to timestampMs,
        "toolName" to toolName,
        "risk" to risk.name,
        "decision" to decision.name,
        "outcome" to outcome.name,
        "redactedParamsJson" to redactedParamsJson,
        "accountLabel" to accountLabel,
        "classificationReason" to classificationReason,
        "matchedPatternId" to matchedPatternId,
        "resultSummary" to resultSummary,
        "errorSummary" to errorSummary,
        "durationMs" to durationMs,
    )

    companion object {
        /**
         * Build an entry from a classified call. Redaction and caps
         * are applied here so callers cannot accidentally persist raw
         * parameters or an unbounded result.
         */
        fun fromCall(
            call: McpToolCall,
            classification: McpClassification,
            decision: McpAuditDecision,
            outcome: McpAuditOutcome,
            accountLabel: String? = null,
            resultText: String? = null,
            errorText: String? = null,
            durationMs: Long? = null,
            timestampMs: Long = System.currentTimeMillis(),
            id: String = UUID.randomUUID().toString(),
        ): McpAuditEntry = McpAuditEntry(
            id = id,
            timestampMs = timestampMs,
            toolName = call.name,
            risk = classification.risk,
            decision = decision,
            outcome = outcome,
            redactedParamsJson = McpRedactor.redactToJson(call.arguments),
            accountLabel = accountLabel?.take(MAX_LABEL_CHARS),
            classificationReason = classification.reason.take(MAX_SUMMARY_CHARS),
            matchedPatternId = classification.matchedPatternId,
            resultSummary = resultText?.let { summarize(it) },
            errorSummary = errorText?.let { summarize(it) },
            durationMs = durationMs,
        )

        fun fromJson(value: Any?): McpAuditEntry? {
            val map = value as? Map<*, *> ?: return null
            val id = map["id"] as? String ?: return null
            val timestampMs = (map["timestampMs"] as? Number)?.toLong() ?: return null
            val toolName = map["toolName"] as? String ?: return null
            val risk = enumOrNull<McpToolRisk>(map["risk"] as? String) ?: return null
            val decision =
                enumOrNull<McpAuditDecision>(map["decision"] as? String) ?: return null
            val outcome =
                enumOrNull<McpAuditOutcome>(map["outcome"] as? String) ?: return null
            return McpAuditEntry(
                id = id,
                timestampMs = timestampMs,
                toolName = toolName,
                risk = risk,
                decision = decision,
                outcome = outcome,
                redactedParamsJson = map["redactedParamsJson"] as? String ?: "{}",
                accountLabel = map["accountLabel"] as? String,
                classificationReason = map["classificationReason"] as? String ?: "",
                matchedPatternId = map["matchedPatternId"] as? String,
                resultSummary = map["resultSummary"] as? String,
                errorSummary = map["errorSummary"] as? String,
                durationMs = (map["durationMs"] as? Number)?.toLong(),
            )
        }

        internal fun summarize(text: String): String {
            val redacted = McpRedactor.redactText(text.trim())
            return if (redacted.length <= MAX_SUMMARY_CHARS) redacted
            else redacted.take(MAX_SUMMARY_CHARS) + "…(truncated)"
        }

        private inline fun <reified T : Enum<T>> enumOrNull(name: String?): T? =
            name?.let { n -> enumValues<T>().firstOrNull { it.name == n } }

        const val MAX_SUMMARY_CHARS = 1_024
        const val MAX_LABEL_CHARS = 128
    }
}

/** Retention limits. Both bounds apply; whichever cuts first wins. */
data class McpAuditRetention(
    val maxEntries: Int = 500,
    val maxAgeMs: Long = 30L * 24 * 60 * 60 * 1000,
) {
    init {
        require(maxEntries > 0) { "maxEntries must be positive" }
        require(maxAgeMs > 0) { "maxAgeMs must be positive" }
    }
}

/**
 * In-memory audit log with retention pruning, JSON persistence
 * helpers, and plain-text export. Thread-safe; newest last.
 * Persistence itself (file location, encryption) is the caller's job —
 * [encode]/[decode] are the whole contract.
 */
class McpAuditLog(
    private val retention: McpAuditRetention = McpAuditRetention(),
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    private val entries = ArrayList<McpAuditEntry>()

    @Synchronized
    fun add(entry: McpAuditEntry): McpAuditEntry {
        entries.add(entry)
        pruneLocked(clock())
        return entry
    }

    /** Convenience: classify-then-record in one call. */
    fun record(
        call: McpToolCall,
        classification: McpClassification,
        decision: McpAuditDecision,
        outcome: McpAuditOutcome,
        accountLabel: String? = null,
        resultText: String? = null,
        errorText: String? = null,
        durationMs: Long? = null,
    ): McpAuditEntry = add(
        McpAuditEntry.fromCall(
            call, classification, decision, outcome,
            accountLabel, resultText, errorText, durationMs,
            timestampMs = clock(),
        ),
    )

    @Synchronized
    fun list(): List<McpAuditEntry> = ArrayList(entries)

    @Synchronized
    fun size(): Int = entries.size

    @Synchronized
    fun clear() = entries.clear()

    /** Drop entries older than the retention age or beyond the count
     *  cap (oldest first). Returns how many were removed. */
    @Synchronized
    fun prune(nowMs: Long = clock()): Int = pruneLocked(nowMs)

    private fun pruneLocked(nowMs: Long): Int {
        val before = entries.size
        val cutoff = nowMs - retention.maxAgeMs
        entries.removeAll { it.timestampMs < cutoff }
        if (entries.size > retention.maxEntries) {
            // Entries are appended chronologically, but a decoded log
            // might not be sorted; sort before trimming the oldest.
            entries.sortBy { it.timestampMs }
            val excess = entries.size - retention.maxEntries
            entries.subList(0, excess).clear()
        }
        return before - entries.size
    }

    fun encode(): String = MiniJson.stringify(list().map { it.toJson() })

    /**
     * Human-readable export, oldest first, one block per entry.
     * Parameters and summaries are already redacted in the entries;
     * newlines inside fields are escaped so one entry cannot forge
     * another in the exported text.
     */
    fun exportText(): String {
        val snapshot = list().sortedBy { it.timestampMs }
        val out = StringBuilder()
        out.append("cf-multi MCP audit log (${snapshot.size} entries, UTC)\n")
        for (entry in snapshot) {
            out.append('\n')
            out.append('[').append(formatUtc(entry.timestampMs)).append("] ")
                .append(escape(entry.toolName))
                .append(" risk=").append(entry.risk.name)
                .append(" decision=").append(entry.decision.name)
                .append(" outcome=").append(entry.outcome.name)
            entry.accountLabel?.let { out.append(" account=").append(escape(it)) }
            entry.durationMs?.let { out.append(" durationMs=").append(it) }
            out.append('\n')
            if (entry.classificationReason.isNotEmpty()) {
                out.append("  reason: ").append(escape(entry.classificationReason))
                entry.matchedPatternId?.let { out.append(" (pattern=").append(it).append(')') }
                out.append('\n')
            }
            out.append("  params: ").append(escape(entry.redactedParamsJson)).append('\n')
            entry.resultSummary?.let {
                out.append("  result: ").append(escape(it)).append('\n')
            }
            entry.errorSummary?.let {
                out.append("  error: ").append(escape(it)).append('\n')
            }
        }
        return out.toString()
    }

    companion object {
        /** Malformed entries are skipped; a wholly malformed document
         *  decodes to an empty log (audit loss must not crash calls). */
        fun decode(
            text: String,
            retention: McpAuditRetention = McpAuditRetention(),
            clock: () -> Long = { System.currentTimeMillis() },
        ): McpAuditLog {
            val log = McpAuditLog(retention, clock)
            val parsed = try {
                MiniJson.parse(text)
            } catch (_: IllegalArgumentException) {
                return log
            }
            val list = parsed as? List<*> ?: return log
            synchronized(log) {
                list.mapNotNull { McpAuditEntry.fromJson(it) }
                    .sortedBy { it.timestampMs }
                    .forEach { log.entries.add(it) }
                log.pruneLocked(clock())
            }
            return log
        }

        /** Pure retention prune for callers holding a plain list. */
        fun pruneEntries(
            entries: List<McpAuditEntry>,
            retention: McpAuditRetention,
            nowMs: Long,
        ): List<McpAuditEntry> {
            val cutoff = nowMs - retention.maxAgeMs
            val kept = entries.filter { it.timestampMs >= cutoff }
                .sortedBy { it.timestampMs }
            return if (kept.size <= retention.maxEntries) kept
            else kept.takeLast(retention.maxEntries)
        }

        internal fun formatUtc(timestampMs: Long): String {
            // SimpleDateFormat, not java.time: minSdk 23 has no java.time.
            val format = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
            format.timeZone = TimeZone.getTimeZone("UTC")
            return format.format(Date(timestampMs))
        }

        private fun escape(text: String): String =
            text.replace("\\", "\\\\").replace("\r", "\\r").replace("\n", "\\n")
    }
}
