package io.github.cfmulti.cf_multi.importing

import io.github.cfmulti.cf_multi.core.KvStore
import io.github.cfmulti.cf_multi.core.MiniJson
import io.github.cfmulti.cf_multi.core.ParallelFetch
import io.github.cfmulti.cf_multi.core.ResourceSectionError
import io.github.cfmulti.cf_multi.core.ResourceSectionErrorKind

/**
 * Persisted GraphQL usage cache (`usage.v1`, v0.7.7) plus the
 * combined resources+usage account fetch.
 *
 * Why: usage used to be page-memory-only, so background prefetch
 * could not fetch it (the result would be discarded) and every
 * resources-page entry re-fetched all 15 GraphQL sections. Now the
 * last usage result per local account is kept in the same encrypted
 * KV envelope as `resources.v1` (single master key, fail-closed),
 * keyed by local account id, with its fetch timestamp and window
 * labels intact — the page renders the cache immediately with an
 * honest relative-age stamp and auto-refreshes when stale, exactly
 * like the resources snapshot.
 *
 * Guard (same posture as the snapshot): a rate-limited or
 * entirely-failed usage fetch never overwrites an existing cache;
 * with no cache, even a degraded result is saved (errors and all,
 * as a manual refresh would leave it). Corrupt cache = absent.
 * Usage numbers are account data, never credentials; no token is
 * stored here. Account deletion removes the entry (MainActivity).
 */
class UsageStore(private val kv: KvStore) {

    @Synchronized
    fun save(localAccountId: String, usage: AccountUsage) {
        require(localAccountId.isNotBlank()) { "local account id required" }
        val all = readMap().toMutableMap()
        all[localAccountId] = usageToJson(usage)
        kv.write(
            USAGE_KEY,
            MiniJson.stringify(linkedMapOf("v" to 1L, "byAccount" to all)),
        )
    }

    @Synchronized
    fun load(localAccountId: String): AccountUsage? {
        val entry = readMap()[localAccountId] as? Map<*, *> ?: return null
        return usageFromJson(entry)
    }

    @Synchronized
    fun delete(localAccountId: String) {
        val all = readMap().toMutableMap()
        if (all.remove(localAccountId) == null) return
        if (all.isEmpty()) {
            kv.delete(USAGE_KEY)
        } else {
            kv.write(
                USAGE_KEY,
                MiniJson.stringify(
                    linkedMapOf("v" to 1L, "byAccount" to all),
                ),
            )
        }
    }

    private fun readMap(): Map<String, Any?> {
        val raw = kv.read(USAGE_KEY) ?: return emptyMap()
        val root = try {
            MiniJson.parseObject(raw)
        } catch (_: IllegalArgumentException) {
            return emptyMap() // cache; corrupt = absent
        }
        @Suppress("UNCHECKED_CAST")
        return (root["byAccount"] as? Map<String, Any?>) ?: emptyMap()
    }

    companion object {
        const val USAGE_KEY = "usage.v1"
    }
}

/** Save-guard decisions for usage, mirroring PrefetchPlanner's
 *  snapshot rules. Pure, unit-tested. */
object UsageCachePolicy {

    fun isRateLimited(usage: AccountUsage): Boolean =
        usage.sections.any { ParallelFetch.isRateLimit(it.error) } ||
            ParallelFetch.isRateLimit(usage.hourlyError)

    /** Anything worth showing: a section that succeeded (lines may
     *  carry null no-interface values — still real structure) or a
     *  present hourly trend. False only when everything failed. */
    fun hasUsableData(usage: AccountUsage): Boolean =
        usage.sections.any { it.error == null } ||
            usage.hourlyWorkers.isNotEmpty()

    /** Never replace an existing cache with a rate-limited or
     *  entirely failed fetch; no cache = save even degraded. */
    fun shouldSave(fresh: AccountUsage, hasExisting: Boolean): Boolean =
        !hasExisting || (hasUsableData(fresh) && !isRateLimited(fresh))
}

// ---- usage JSON (tolerant reader: unknown/missing keys default) ----

private fun usageErrorToJson(e: ResourceSectionError?): Any? = e?.let {
    linkedMapOf<String, Any?>(
        "kind" to it.kind.name, "message" to it.message,
        "httpStatus" to it.httpStatus?.toLong(),
    )
}

private fun usageErrorFromJson(v: Any?): ResourceSectionError? {
    val m = v as? Map<*, *> ?: return null
    val kind = ResourceSectionErrorKind.entries
        .firstOrNull { it.name == m["kind"] } ?: ResourceSectionErrorKind.HTTP
    return ResourceSectionError(
        kind = kind,
        message = m["message"]?.toString() ?: "",
        httpStatus = (m["httpStatus"] as? Number)?.toInt(),
    )
}

private fun usageToJson(u: AccountUsage): Map<String, Any?> = linkedMapOf(
    "cloudflareAccountId" to u.cloudflareAccountId,
    "fetchedAtMillis" to u.fetchedAtMillis,
    "sections" to u.sections.map { s ->
        linkedMapOf<String, Any?>(
            "label" to s.label,
            "periodLabel" to s.periodLabel,
            "source" to s.source,
            "key" to s.key,
            "window" to s.window?.name,
            "truncated" to s.truncated,
            "error" to usageErrorToJson(s.error),
            "lines" to s.lines.map { line ->
                linkedMapOf<String, Any?>(
                    "label" to line.label,
                    "value" to line.value,
                    "note" to line.note,
                )
            },
        )
    },
    "hourlyWorkers" to u.hourlyWorkers.map {
        linkedMapOf<String, Any?>(
            "hourStartMillis" to it.hourStartMillis,
            "requests" to it.requests,
        )
    },
    "hourlyError" to usageErrorToJson(u.hourlyError),
    "hourlyTruncated" to u.hourlyTruncated,
)

private fun usageFromJson(m: Map<*, *>): AccountUsage? {
    val cfId = m["cloudflareAccountId"] as? String ?: return null
    val fetchedAt = (m["fetchedAtMillis"] as? Number)?.toLong() ?: return null
    val sections = ((m["sections"] as? List<*>) ?: emptyList<Any>())
        .mapNotNull { raw ->
            val s = raw as? Map<*, *> ?: return@mapNotNull null
            UsageSection(
                label = s["label"]?.toString() ?: return@mapNotNull null,
                periodLabel = s["periodLabel"]?.toString() ?: "",
                source = s["source"]?.toString() ?: "",
                lines = ((s["lines"] as? List<*>) ?: emptyList<Any>())
                    .mapNotNull { rawLine ->
                        val line = rawLine as? Map<*, *>
                            ?: return@mapNotNull null
                        UsageLine(
                            label = line["label"]?.toString()
                                ?: return@mapNotNull null,
                            value = (line["value"] as? Number)?.toLong(),
                            note = line["note"] as? String,
                        )
                    },
                error = usageErrorFromJson(s["error"]),
                truncated = s["truncated"] == true,
                key = s["key"]?.toString() ?: "",
                window = UsageWindow.entries
                    .firstOrNull { it.name == s["window"] },
            )
        }
    val hourly = ((m["hourlyWorkers"] as? List<*>) ?: emptyList<Any>())
        .mapNotNull { raw ->
            val h = raw as? Map<*, *> ?: return@mapNotNull null
            val start = (h["hourStartMillis"] as? Number)?.toLong()
                ?: return@mapNotNull null
            val requests = (h["requests"] as? Number)?.toLong()
                ?: return@mapNotNull null
            HourlyPoint(start, requests)
        }
    return AccountUsage(
        cloudflareAccountId = cfId,
        fetchedAtMillis = fetchedAt,
        sections = sections,
        hourlyWorkers = hourly,
        hourlyError = usageErrorFromJson(m["hourlyError"]),
        hourlyTruncated = m["hourlyTruncated"] == true,
    )
}
