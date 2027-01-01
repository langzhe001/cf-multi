package io.github.cfmulti.cf_multi.mcp

import io.github.cfmulti.cf_multi.core.MiniJson
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URL
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.HttpsURLConnection

/**
 * MCP tool-call classification, parameter redaction, and the official
 * Cloudflare remote-MCP client.
 *
 * Safety model (fail-closed):
 *  - Only an explicit read allowlist (plus clearly read-only resource
 *    queries) classifies as [McpToolRisk.READ] and may run unattended.
 *  - `execute` (code-mode) and every unknown tool classify as
 *    [McpToolRisk.WRITE]: they need user confirmation before running.
 *  - Anything matching an enabled high-risk pattern (preset or
 *    user-edited) classifies as [McpToolRisk.HIGH_RISK] regardless of
 *    the tool name, except that free-text arguments of allowlisted read
 *    tools (e.g. a `search` query mentioning "delete worker") are not
 *    scanned — the tool itself cannot mutate anything.
 *
 * Nothing in this file logs. Tokens are only ever placed in the
 * Authorization header of the pinned official endpoint.
 */

enum class McpToolRisk { READ, WRITE, HIGH_RISK }

/** One tool invocation as received from the relay / model. */
data class McpToolCall(
    val name: String,
    val arguments: Map<String, Any?> = emptyMap(),
)

data class McpClassification(
    val risk: McpToolRisk,
    val reason: String,
    /** Id of the high-risk pattern that matched, when [risk] is HIGH_RISK. */
    val matchedPatternId: String? = null,
) {
    val isReadOnly: Boolean get() = risk == McpToolRisk.READ
    val requiresConfirmation: Boolean get() = risk != McpToolRisk.READ
}

/**
 * One editable high-risk rule. [pattern] is a case-insensitive regex
 * matched against a normalized haystack: tool name plus flattened
 * argument text with `_`/`-`/`/` turned into spaces, so presets can be
 * written in plain words ("delete worker") and still match
 * `delete_worker`, `/workers/scripts/...` + DELETE, code-mode snippets,
 * etc.
 */
data class HighRiskPattern(
    val id: String,
    val label: String,
    val pattern: String,
    val enabled: Boolean = true,
) {
    init {
        require(id.isNotBlank()) { "high-risk pattern id is blank" }
        require(label.isNotBlank()) { "high-risk pattern label is blank" }
        // Compile eagerly so an invalid user regex is rejected at edit
        // time, never silently ignored at classification time.
        Regex(pattern, RegexOption.IGNORE_CASE)
    }

    internal fun regex(): Regex = Regex(pattern, RegexOption.IGNORE_CASE)

    fun toJson(): Map<String, Any?> = linkedMapOf(
        "id" to id, "label" to label, "pattern" to pattern, "enabled" to enabled,
    )

    companion object {
        fun fromJson(value: Any?): HighRiskPattern? {
            val map = value as? Map<*, *> ?: return null
            val id = map["id"] as? String ?: return null
            val label = map["label"] as? String ?: return null
            val pattern = map["pattern"] as? String ?: return null
            val enabled = map["enabled"] as? Boolean ?: true
            return try {
                HighRiskPattern(id, label, pattern, enabled)
            } catch (_: IllegalArgumentException) {
                null
            }
        }
    }
}

/**
 * Editable list model for high-risk patterns, for the settings UI.
 * Mutations validate ids/regexes and fail loudly; [snapshot] is what
 * the classifier consumes, so edits never race a classification.
 */
class HighRiskPatternList(initial: List<HighRiskPattern> = McpToolClassifier.PRESET_PATTERNS) {
    private val items = ArrayList<HighRiskPattern>()

    init {
        initial.forEach { add(it) }
    }

    @Synchronized
    fun snapshot(): List<HighRiskPattern> = ArrayList(items)

    @Synchronized
    fun add(pattern: HighRiskPattern) {
        require(items.none { it.id == pattern.id }) {
            "duplicate high-risk pattern id: ${pattern.id}"
        }
        items.add(pattern)
    }

    @Synchronized
    fun remove(id: String): Boolean = items.removeAll { it.id == id }

    @Synchronized
    fun update(pattern: HighRiskPattern): Boolean {
        val index = items.indexOfFirst { it.id == pattern.id }
        if (index < 0) return false
        items[index] = pattern
        return true
    }

    @Synchronized
    fun setEnabled(id: String, enabled: Boolean): Boolean {
        val index = items.indexOfFirst { it.id == id }
        if (index < 0) return false
        items[index] = items[index].copy(enabled = enabled)
        return true
    }

    @Synchronized
    fun resetToPresets() {
        items.clear()
        items.addAll(McpToolClassifier.PRESET_PATTERNS)
    }

    fun toJson(): String = MiniJson.stringify(snapshot().map { it.toJson() })

    companion object {
        /** Malformed entries are skipped; a wholly malformed document
         *  yields the presets (fail-closed, never an empty rule set
         *  by accident). An explicitly empty JSON array stays empty —
         *  that is a deliberate user choice. */
        fun fromJson(text: String): HighRiskPatternList {
            val parsed = try {
                MiniJson.parse(text)
            } catch (_: IllegalArgumentException) {
                return HighRiskPatternList()
            }
            val list = parsed as? List<*> ?: return HighRiskPatternList()
            val patterns = list.mapNotNull { HighRiskPattern.fromJson(it) }
                .distinctBy { it.id }
            return HighRiskPatternList(patterns)
        }
    }
}

class McpToolClassifier(
    patterns: List<HighRiskPattern> = PRESET_PATTERNS,
) {
    private val compiled: List<Pair<HighRiskPattern, Regex>> =
        patterns.filter { it.enabled }.map { it to it.regex() }

    fun classify(call: McpToolCall): McpClassification {
        val name = normalizeToolName(call.name)
        if (name.isEmpty()) {
            return McpClassification(McpToolRisk.WRITE, "empty tool name (fail-closed)")
        }
        val allowlistedRead = name in READ_ALLOWLIST
        // High-risk scan. For allowlisted read tools only the name is
        // scanned: their arguments are free text (search queries, doc
        // topics) and the tool cannot mutate state. Everything else
        // scans name + arguments, so code-mode `execute` snippets and
        // REST-shaped arguments (method/path) are caught.
        val haystack = if (allowlistedRead) {
            normalizeHaystack(name)
        } else {
            normalizeHaystack(name + " " + flattenArguments(call.arguments))
        }
        for ((pattern, regex) in compiled) {
            if (regex.containsMatchIn(haystack)) {
                return McpClassification(
                    McpToolRisk.HIGH_RISK,
                    "matches high-risk pattern: ${pattern.label}",
                    pattern.id,
                )
            }
        }
        if (allowlistedRead) {
            return McpClassification(McpToolRisk.READ, "read allowlist: $name")
        }
        if (isResourceQuery(name, call.arguments)) {
            return McpClassification(McpToolRisk.READ, "read-only resource query: $name")
        }
        return if (name == "execute" || name.endsWith("_execute")) {
            McpClassification(McpToolRisk.WRITE, "execute is always a write (fail-closed)")
        } else {
            McpClassification(McpToolRisk.WRITE, "unknown tool is a write (fail-closed): $name")
        }
    }

    /**
     * Read-only resource queries: an explicit GET, or a read-verb tool
     * name with no mutating method argument. A mutating method anywhere
     * in the arguments disqualifies the call even if the name sounds
     * read-only (e.g. `get_resource` with method=DELETE — the preset
     * patterns usually catch those first, this is the second wall).
     */
    private fun isResourceQuery(name: String, arguments: Map<String, Any?>): Boolean {
        val method = findMethod(arguments)
        if (method != null && method != "GET" && method != "HEAD") return false
        if (method == "GET" && RESOURCE_QUERY_NAME.containsMatchIn(name)) return true
        return READ_VERB_PREFIX.containsMatchIn(name)
    }

    private fun findMethod(value: Any?, depth: Int = 0): String? {
        if (depth > 6) return null
        return when (value) {
            is Map<*, *> -> {
                for ((k, v) in value) {
                    val key = (k as? String)?.lowercase()
                    if ((key == "method" || key == "http_method" || key == "httpmethod") &&
                        v is String
                    ) {
                        return v.trim().uppercase()
                    }
                }
                value.values.firstNotNullOfOrNull { findMethod(it, depth + 1) }
            }
            is List<*> -> value.firstNotNullOfOrNull { findMethod(it, depth + 1) }
            else -> null
        }
    }

    companion object {
        /** Exact read-only tools of the official Cloudflare MCP server
         *  (and obvious aliases). Normalized: lowercase, `-`/space -> `_`. */
        val READ_ALLOWLIST: Set<String> = setOf(
            "list_accounts",
            "whoami",
            "search",
            "docs",
            "search_docs",
            "get_docs",
            "fetch_docs",
            "documentation",
            "list_zones",
            "list_workers",
            "get_account",
            "get_zone",
            "get_worker",
            "get_user",
            "verify_token",
            "token_verify",
        )

        private val RESOURCE_QUERY_NAME =
            Regex("""(^|_)(resource|resources|query|fetch|read)(_|$)""")
        private val READ_VERB_PREFIX =
            Regex("""^(get|list|read|fetch|describe|show|view|check|verify|inspect)_""")

        /**
         * Preset high-risk rules. Written against the normalized
         * haystack (words separated by spaces), each rule accepts both
         * verb-first ("delete worker") and noun-first ("worker delete",
         * "workers scripts x delete" from a REST path + method).
         */
        val PRESET_PATTERNS: List<HighRiskPattern> = listOf(
            HighRiskPattern(
                "delete-worker", "删除 Worker",
                """\b(delete|remove|destroy)\b[^.]{0,60}\bworkers?\b""" +
                    """|\bworkers?\b[^.]{0,60}\b(delete|remove|destroy)\b""",
            ),
            HighRiskPattern(
                "dns-modify", "修改/删除 DNS 记录",
                """\bdns\b[^.]{0,60}\b(delete|create|update|patch|put|post|modify|edit|add|remove)\b""" +
                    """|\b(delete|create|update|patch|put|post|modify|edit|add|remove)\b[^.]{0,60}\bdns\b""",
            ),
            HighRiskPattern(
                "delete-zone", "删除 Zone（域名）",
                """\b(delete|remove|destroy)\b[^.]{0,60}\bzones?\b""" +
                    """|\bzones?\b[^.]{0,60}\b(delete|remove|destroy)\b""",
            ),
            HighRiskPattern(
                "delete-storage", "删除 KV / D1 / R2",
                """\b(delete|remove|destroy|drop|purge|empty|truncate)\b[^.]{0,60}""" +
                    """\b(kv|d1|r2|bucket|buckets|namespace|namespaces|database|databases)\b""" +
                    """|\b(kv|d1|r2|bucket|buckets|namespace|namespaces|database|databases)\b""" +
                    """[^.]{0,60}\b(delete|remove|destroy|drop|purge|empty|truncate)\b""",
            ),
            HighRiskPattern(
                "members-tokens", "成员 / API Token 变更",
                """\b(members?|memberships?|api tokens?|tokens?)\b[^.]{0,60}""" +
                    """\b(create|delete|update|invite|revoke|roll|edit|add|remove|modify|patch|put|post)\b""" +
                    """|\b(create|delete|update|invite|revoke|roll|edit|add|remove|modify)\b""" +
                    """[^.]{0,60}\b(members?|memberships?|api tokens?|tokens?)\b""",
            ),
            HighRiskPattern(
                "firewall-ssl", "防火墙 / SSL 变更",
                """\b(firewall|waf|ssl|tls|certificates?|certs?)\b[^.]{0,60}""" +
                    """\b(delete|create|update|modify|disable|enable|patch|put|post|edit|set|remove|add)\b""" +
                    """|\b(delete|create|update|modify|disable|enable|edit|set|remove)\b""" +
                    """[^.]{0,60}\b(firewall|waf|ssl|tls|certificates?|certs?)\b""",
            ),
            // Catch-all last, so specific rules above win the audit
            // reason: any DELETE/destroy/drop is destructive by
            // definition (matches the settings UI's matcher).
            HighRiskPattern(
                "delete-any", "删除操作（DELETE）",
                """\b(delete|destroy|drop)\b""",
            ),
        )

        fun normalizeToolName(name: String): String =
            name.trim().lowercase()
                .replace('-', '_').replace(' ', '_').replace('.', '_')
                .trim('_')

        /** Lowercase, camelCase split, non-alphanumeric runs become
         *  one space — so `deleteWorker`, `delete_worker` and
         *  `/workers/...` + DELETE all read as plain words. */
        fun normalizeHaystack(text: String): String =
            text.replace(Regex("(?<=[a-z0-9])(?=[A-Z])"), " ")
                .lowercase().replace(Regex("[^a-z0-9]+"), " ").trim()

        /** Flatten argument keys + scalar values for pattern scanning.
         *  Bounded so a huge argument cannot stall classification. */
        fun flattenArguments(arguments: Map<String, Any?>): String {
            val out = StringBuilder()
            fun walk(value: Any?, depth: Int) {
                if (out.length > 65_536 || depth > 8) return
                when (value) {
                    null -> Unit
                    is Map<*, *> -> for ((k, v) in value) {
                        out.append(k).append(' ')
                        walk(v, depth + 1)
                    }
                    is List<*> -> value.forEach { walk(it, depth + 1) }
                    else -> out.append(value.toString()).append(' ')
                }
            }
            walk(arguments, 0)
            return out.toString()
        }
    }
}

/**
 * Parameter redaction for audit logs / UI display. Any field whose name
 * contains a sensitive segment (token, password, secret, key, ...) has
 * its value replaced, at any nesting depth; bearer tokens embedded in
 * free-text values are masked too. Redaction is one-way and applied
 * before anything is persisted or shown.
 */
object McpRedactor {
    const val MASK = "***"

    private val SENSITIVE_SEGMENTS = setOf(
        "token", "password", "passwd", "pwd", "secret", "key", "apikey",
        "authorization", "auth", "cookie", "cookies", "credential",
        "credentials", "session", "private", "bearer", "otp", "totp",
        "signature", "passphrase",
    )

    private val BEARER = Regex("""(?i)\bBearer\s+[A-Za-z0-9._\-+/=]{8,}""")
    private val KEY_VALUE = Regex(
        """(?i)\b(token|password|passwd|secret|api[_-]?key|authorization|cookie)""" +
            """\s*[:=]\s*\S+""",
    )

    fun isSensitiveField(fieldName: String): Boolean {
        // Split camelCase and snake/kebab so "apiToken" and "api_token"
        // both expose the "token" segment, while "monkey"/"keyboard"
        // (single segment, not in the set) stay visible.
        val spaced = fieldName.replace(Regex("(?<=[a-z0-9])(?=[A-Z])"), "_")
        val segments = spaced.lowercase().split(Regex("[^a-z0-9]+"))
            .filter { it.isNotEmpty() }
        return segments.any { it in SENSITIVE_SEGMENTS } ||
            fieldName.lowercase().replace(Regex("[^a-z0-9]"), "") in SENSITIVE_SEGMENTS
    }

    fun redact(value: Any?): Any? = when (value) {
        null, is Boolean, is Number -> value
        is String -> redactText(value)
        is Map<*, *> -> {
            val out = LinkedHashMap<String, Any?>()
            for ((k, v) in value) {
                val key = k?.toString() ?: "null"
                out[key] = if (isSensitiveField(key)) MASK else redact(v)
            }
            out
        }
        is List<*> -> value.map { redact(it) }
        is Array<*> -> value.map { redact(it) }
        else -> redactText(value.toString())
    }

    @Suppress("UNCHECKED_CAST")
    fun redactArguments(arguments: Map<String, Any?>): Map<String, Any?> =
        redact(arguments) as Map<String, Any?>

    /** Redacted, length-capped JSON for audit storage. */
    fun redactToJson(arguments: Map<String, Any?>, maxChars: Int = 4_096): String {
        val json = MiniJson.stringify(redactArguments(arguments))
        return if (json.length <= maxChars) json else json.take(maxChars) + "…(truncated)"
    }

    fun redactText(text: String): String =
        text.replace(BEARER, "Bearer $MASK")
            .replace(KEY_VALUE) { "${it.groupValues[1]}=$MASK" }
}

// ---------------------------------------------------------------------
// Official Cloudflare remote MCP client (Streamable HTTP transport).
// ---------------------------------------------------------------------

class McpRpcException(val code: Long?, message: String) : IOException(message)

data class McpHttpResponse(
    val status: Int,
    val headers: Map<String, String>,
    val body: String,
) {
    fun header(name: String): String? =
        headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value
}

/** Injected POST transport; the app uses [PinnedMcpHttpTransport]. */
fun interface McpHttpTransport {
    fun post(url: String, headers: Map<String, String>, body: String): McpHttpResponse
}

/**
 * Real transport: HTTPS POST to the pinned official endpoint only,
 * redirects never followed (a redirect would carry the bearer token to
 * another host), 15s connect / 60s read timeouts, 1 MiB response cap.
 * Blocking — call off the main thread.
 */
object PinnedMcpHttpTransport : McpHttpTransport {
    const val MAX_RESPONSE_BYTES = 1024 * 1024

    override fun post(url: String, headers: Map<String, String>, body: String): McpHttpResponse {
        require(url == CloudflareMcpClient.ENDPOINT) {
            "refusing MCP POST to non-pinned endpoint"
        }
        val conn = URL(url).openConnection() as HttpsURLConnection
        try {
            conn.requestMethod = "POST"
            conn.connectTimeout = 15_000
            conn.readTimeout = 60_000
            conn.instanceFollowRedirects = false
            conn.doOutput = true
            headers.forEach { (k, v) -> conn.setRequestProperty(k, v) }
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val status = conn.responseCode
            if (status in 300..399) {
                throw IOException("MCP endpoint redirected (HTTP $status); not following")
            }
            val stream = if (status in 200..299) conn.inputStream else conn.errorStream
            val bytes = if (stream == null) ByteArray(0) else stream.use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(8192)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    if (out.size() > MAX_RESPONSE_BYTES) {
                        throw IOException("MCP response too large (>1 MiB)")
                    }
                }
                out.toByteArray()
            }
            val responseHeaders = LinkedHashMap<String, String>()
            for ((k, v) in conn.headerFields) {
                if (k != null && v.isNotEmpty()) responseHeaders[k] = v.joinToString(",")
            }
            return McpHttpResponse(status, responseHeaders, String(bytes, Charsets.UTF_8))
        } finally {
            conn.disconnect()
        }
    }
}

data class McpToolResult(
    /** Parsed `result` value (Map/List/String/...), or null. */
    val result: Any?,
    /** True when the tool itself reported an error (`isError`). */
    val isError: Boolean,
    /** Human-readable text content, redacted and capped. */
    val text: String,
    val truncated: Boolean,
)

/**
 * JSON-RPC 2.0 client for https://mcp.cloudflare.com/mcp.
 *
 * The endpoint is pinned in code — there is no parameter to point the
 * bearer token anywhere else. Responses may be plain JSON or SSE
 * (`text/event-stream`); both are parsed, notifications interleaved in
 * an SSE stream are skipped, and the response matching the request id
 * wins. Result text is capped at [MAX_RESULT_CHARS].
 *
 * Blocking; one instance per account token. Not thread-safe for
 * concurrent calls — serialize calls per instance.
 */
class CloudflareMcpClient(
    private val tokenProvider: () -> String?,
    private val transport: McpHttpTransport = PinnedMcpHttpTransport,
    private val clientName: String = "cf-multi",
    private val clientVersion: String = "0.5.0",
) {
    private val nextId = AtomicLong(1)
    private var sessionId: String? = null
    private var protocolVersion: String = PROTOCOL_VERSION

    @Volatile
    var initialized: Boolean = false
        private set

    /** MCP `initialize` + `notifications/initialized` handshake. */
    fun initialize(): Map<String, Any?> {
        val result = request(
            "initialize",
            linkedMapOf(
                "protocolVersion" to PROTOCOL_VERSION,
                "capabilities" to emptyMap<String, Any?>(),
                "clientInfo" to linkedMapOf(
                    "name" to clientName, "version" to clientVersion,
                ),
            ),
        )
        @Suppress("UNCHECKED_CAST")
        val map = result as? Map<String, Any?>
            ?: throw McpRpcException(null, "initialize result is not an object")
        (map["protocolVersion"] as? String)?.takeIf { it.isNotBlank() }
            ?.let { protocolVersion = it }
        notify("notifications/initialized", emptyMap())
        initialized = true
        return map
    }

    fun listTools(): List<Map<String, Any?>> {
        ensureInitialized()
        val result = request("tools/list", emptyMap())
        val tools = (result as? Map<*, *>)?.get("tools") as? List<*> ?: return emptyList()
        @Suppress("UNCHECKED_CAST")
        return tools.filterIsInstance<Map<String, Any?>>()
    }

    fun callTool(call: McpToolCall): McpToolResult {
        ensureInitialized()
        val result = request(
            "tools/call",
            linkedMapOf("name" to call.name, "arguments" to call.arguments),
        )
        val map = result as? Map<*, *>
        val isError = map?.get("isError") == true
        val text = extractText(map?.get("content") ?: result)
        val capped = capText(McpRedactor.redactText(text))
        return McpToolResult(result, isError, capped.first, capped.second)
    }

    private fun ensureInitialized() {
        if (!initialized) initialize()
    }

    private fun request(method: String, params: Map<String, Any?>): Any? {
        val id = nextId.getAndIncrement()
        val payload = linkedMapOf<String, Any?>(
            "jsonrpc" to "2.0", "id" to id, "method" to method, "params" to params,
        )
        val response = post(payload)
        if (response.status == 401 || response.status == 403) {
            throw McpRpcException(
                response.status.toLong(),
                "MCP authorization failed (HTTP ${response.status})",
            )
        }
        if (response.status !in 200..299) {
            throw McpRpcException(
                response.status.toLong(),
                "MCP request failed (HTTP ${response.status}): " +
                    capText(McpRedactor.redactText(response.body.trim())).first,
            )
        }
        val message = extractResponseMessage(response, id)
            ?: throw McpRpcException(null, "MCP response contained no reply for id $id")
        val error = message["error"] as? Map<*, *>
        if (error != null) {
            val code = (error["code"] as? Number)?.toLong()
            val text = (error["message"] as? String) ?: "unknown MCP error"
            throw McpRpcException(code, capText(McpRedactor.redactText(text)).first)
        }
        if (!message.containsKey("result")) {
            throw McpRpcException(null, "MCP response has neither result nor error")
        }
        return message["result"]
    }

    private fun notify(method: String, params: Map<String, Any?>) {
        val payload = linkedMapOf<String, Any?>(
            "jsonrpc" to "2.0", "method" to method, "params" to params,
        )
        val response = post(payload)
        // 202 Accepted is the spec answer; tolerate 200/204. Anything
        // else means the session is not usable.
        if (response.status !in setOf(200, 202, 204)) {
            throw McpRpcException(
                response.status.toLong(),
                "MCP notification $method failed (HTTP ${response.status})",
            )
        }
    }

    private fun post(payload: Map<String, Any?>): McpHttpResponse {
        val token = tokenProvider()?.trim()
        if (token.isNullOrEmpty() || token.any { it == '\r' || it == '\n' }) {
            throw McpRpcException(null, "no usable Cloudflare API token for MCP")
        }
        val headers = LinkedHashMap<String, String>()
        headers["Authorization"] = "Bearer $token"
        headers["Content-Type"] = "application/json"
        headers["Accept"] = "application/json, text/event-stream"
        headers["MCP-Protocol-Version"] = protocolVersion
        sessionId?.let { headers["Mcp-Session-Id"] = it }
        val response = transport.post(ENDPOINT, headers, MiniJson.stringify(payload))
        response.header("Mcp-Session-Id")?.takeIf { it.isNotBlank() }
            ?.let { sessionId = it }
        return response
    }

    /**
     * Pull the JSON-RPC message with [id] out of a JSON or SSE body.
     * SSE frames are `data:` lines; comment/heartbeat lines and
     * server notifications (no matching id) are skipped.
     */
    internal fun extractResponseMessage(
        response: McpHttpResponse,
        id: Long,
    ): Map<String, Any?>? {
        val body = response.body
        if (body.length > MAX_BODY_CHARS) {
            throw McpRpcException(null, "MCP response too large")
        }
        val contentType = response.header("Content-Type")?.lowercase() ?: ""
        val candidates: List<String> = if (
            contentType.contains("text/event-stream") ||
            body.trimStart().startsWith("event:") ||
            body.trimStart().startsWith("data:")
        ) {
            parseSseData(body)
        } else {
            listOf(body.trim()).filter { it.isNotEmpty() }
        }
        var fallback: Map<String, Any?>? = null
        for (candidate in candidates) {
            val parsed = try {
                MiniJson.parse(candidate)
            } catch (_: IllegalArgumentException) {
                continue
            }
            // A batch reply is an array; scan its members too.
            val messages = if (parsed is List<*>) parsed else listOf(parsed)
            for (message in messages) {
                @Suppress("UNCHECKED_CAST")
                val map = message as? Map<String, Any?> ?: continue
                val messageId = (map["id"] as? Number)?.toLong()
                if (messageId == id) return map
                if (fallback == null && (map.containsKey("result") || map.containsKey("error"))) {
                    fallback = map
                }
            }
        }
        // Single-message JSON replies from some servers omit/echo the
        // id loosely; only trust the fallback when there was exactly
        // one candidate message.
        return if (candidates.size == 1) fallback else null
    }

    internal fun parseSseData(body: String): List<String> {
        val events = ArrayList<String>()
        val data = StringBuilder()
        fun flush() {
            if (data.isNotEmpty()) {
                events.add(data.toString())
                data.setLength(0)
            }
        }
        for (rawLine in body.split('\n')) {
            val line = rawLine.removeSuffix("\r")
            when {
                line.isEmpty() -> flush()
                line.startsWith(":") -> Unit // heartbeat comment
                line.startsWith("data:") -> {
                    if (data.isNotEmpty()) data.append('\n')
                    data.append(line.removePrefix("data:").removePrefix(" "))
                }
                else -> Unit // event:/id:/retry: fields
            }
        }
        flush()
        return events
    }

    private fun extractText(content: Any?): String = when (content) {
        null -> ""
        is String -> content
        is List<*> -> content.joinToString("\n") { item ->
            val map = item as? Map<*, *>
            when {
                map == null -> item?.toString() ?: ""
                map["type"] == "text" -> map["text"]?.toString() ?: ""
                map.containsKey("text") -> map["text"]?.toString() ?: ""
                else -> MiniJson.stringify(item)
            }
        }
        else -> MiniJson.stringify(content)
    }

    private fun capText(text: String): Pair<String, Boolean> =
        if (text.length <= MAX_RESULT_CHARS) text to false
        else text.take(MAX_RESULT_CHARS) + "\n…(result truncated)" to true

    companion object {
        /** Pinned official endpoint. Never parameterize this. */
        const val ENDPOINT = "https://mcp.cloudflare.com/mcp"
        const val PROTOCOL_VERSION = "2025-03-26"
        const val MAX_RESULT_CHARS = 256 * 1024
        const val MAX_BODY_CHARS = 1024 * 1024
    }
}
