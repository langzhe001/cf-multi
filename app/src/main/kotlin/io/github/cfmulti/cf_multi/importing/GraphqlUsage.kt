package io.github.cfmulti.cf_multi.importing

import io.github.cfmulti.cf_multi.core.ResourceSectionError
import io.github.cfmulti.cf_multi.core.ResourceSectionErrorKind
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Read-only GraphQL Analytics usage (Workers/KV/D1/R2), the POST
 * counterpart to the GET-only [ResourcesApi].
 *
 * Verification record: docs/graphql-usage.md (developers.cloudflare.com,
 * checked 2027-01-01). Only datasets/fields verified there are queried;
 * unverified surfaces (Pages Functions fields, D1 storage aggregator)
 * are explicit no-interface entries, never guessed queries, and no
 * free-tier limit comparison is shown (not verified this slice).
 *
 * Safety boundary:
 *  - POST only to the single pinned URI [GRAPHQL_URI]
 *    (https://api.cloudflare.com/client/v4/graphql): exact scheme/host,
 *    no port/userinfo/query/fragment, path exactly /client/v4/graphql,
 *    checked before the credential header attaches; redirects are
 *    never followed (a 3xx becomes a section error).
 *  - Fixed query templates below; the only variables are accountTag
 *    (shape-validated) and internally generated UTC datetime/date
 *    range strings. No user-supplied query text ever reaches the wire;
 *    the JSON body is built by [JsonMini.encode], so variable values
 *    are escaped by construction.
 *  - One POST per section/period: a failure (permission, GraphQL
 *    error, 429 exhaustion, parse, network) becomes that section's
 *    [ResourceSectionError] and never blanks the other sections.
 *  - HTTP 429: bounded retries honoring `Retry-After`, else
 *    exponential backoff, through an injectable sleeper (same policy
 *    as [ResourcesApi]).
 *  - Bearer API token only (needs Account > Account Analytics > Read);
 *    the token never appears in errors/toString/logs.
 */

const val GRAPHQL_URI_STRING = "https://api.cloudflare.com/client/v4/graphql"

/** Exact pin: nothing but the official GraphQL endpoint may receive
 *  the credential header. Stricter than [isAllowedCloudflareApiUri]
 *  (which allows any /client/v4 path for GET). */
fun isPinnedGraphqlUri(uri: URI): Boolean =
    uri.scheme == "https" &&
        uri.host == "api.cloudflare.com" &&
        uri.port == -1 &&
        uri.userInfo.isNullOrEmpty() &&
        uri.path == "/client/v4/graphql" &&
        uri.query.isNullOrEmpty() &&
        uri.fragment.isNullOrEmpty()

/** One GraphQL POST. Headers carry the credential: do not log them.
 *  The body holds only the fixed template + accountTag/date variables. */
class GraphqlRequestSpec(
    val uri: URI,
    val headers: Map<String, String>,
    val body: String,
) {
    val method: String = "POST"
    val redactedDescription: String
        get() = "POST $uri (Authorization: Bearer <redacted>)"

    override fun toString(): String = "GraphqlRequestSpec($redactedDescription)"
}

/** Injected HTTP POST (fake in tests, [GraphqlHttpClient] in app). */
fun interface GraphqlHttpPost {
    fun post(request: GraphqlRequestSpec): ResourcesHttpResponse
}

/**
 * Real client: pinned-URI POST only, no redirect follow, 15s
 * timeouts, 2 MiB body cap, nothing logged.
 * Blocking — call off the main thread.
 */
object GraphqlHttpClient : GraphqlHttpPost {
    override fun post(request: GraphqlRequestSpec): ResourcesHttpResponse {
        if (!isPinnedGraphqlUri(request.uri)) {
            throw IllegalArgumentException(
                "refusing non-pinned GraphQL request: " +
                    request.redactedDescription,
            )
        }
        val conn = URL(request.uri.toString()).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.connectTimeout = 15_000
            conn.readTimeout = 15_000
            conn.instanceFollowRedirects = false
            conn.doOutput = true
            request.headers.forEach { (k, v) -> conn.setRequestProperty(k, v) }
            conn.outputStream.use { it.write(request.body.toByteArray(Charsets.UTF_8)) }
            val status = conn.responseCode
            val headers = conn.headerFields.entries
                .filter { it.key != null && it.value.isNotEmpty() }
                .associate { it.key to it.value.joinToString(",") }
            val stream = if (status in 200..299) conn.inputStream else conn.errorStream
            val body = if (stream == null) "" else stream.use { input ->
                val buf = ByteArray(8192)
                val out = java.io.ByteArrayOutputStream()
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    if (out.size() > 2 * 1024 * 1024) {
                        throw IOException("Cloudflare GraphQL response too large")
                    }
                }
                String(out.toByteArray(), Charsets.UTF_8)
            }
            return ResourcesHttpResponse(status, body, headers)
        } finally {
            conn.disconnect()
        }
    }
}

// ---- usage model -----------------------------------------------------

data class UsageLine(
    val label: String,
    /** Null = no verified value (no-interface / no data), never 0-filled. */
    val value: Long?,
    val note: String? = null,
)

/** One dataset/period outcome: lines XOR/AND an isolated error. */
data class UsageSection(
    val label: String,
    /** Human period, e.g. 近24小时 / 近30天（UTC 日期 … 至 …）. */
    val periodLabel: String,
    /** Dataset name or doc source shown next to the numbers. */
    val source: String,
    val lines: List<UsageLine> = emptyList(),
    val error: ResourceSectionError? = null,
    /** True when the row limit was hit: totals may undercount. */
    val truncated: Boolean = false,
)

data class AccountUsage(
    val cloudflareAccountId: String,
    val fetchedAtMillis: Long,
    val sections: List<UsageSection>,
) {
    companion object {
        /** Permission the token additionally needs for usage. */
        const val PERMISSION_NOTE: String =
            "用量查询需 Token 含 Account > Account Analytics > Read（只读）；" +
                "未做免费版限额对照（限额数字本次未核实，不呈现）。"
    }
}

// ---- fixed query templates (verified shapes only, see docs) ---------

internal object GraphqlTemplates {
    // workersInvocationsAdaptive: sum{requests,errors,subrequests},
    // datetime_geq/leq verified; scriptName filter omitted for the
    // account total, grouped by dimensions{scriptName} and summed
    // locally (row limit hit => truncated, never silently exact).
    const val WORKERS: String =
        "query CfUsageWorkers(\$accountTag: string!, \$start: Time!, \$end: Time!) {" +
            " viewer { accounts(filter: { accountTag: \$accountTag }) {" +
            " workersInvocationsAdaptive(limit: 10000, filter: {" +
            " datetime_geq: \$start, datetime_leq: \$end }) {" +
            " sum { requests errors subrequests }" +
            " dimensions { scriptName } } } } }"

    // kvOperationsAdaptiveGroups account-wide example verbatim in
    // shape: date_geq/date_leq, sum{requests}, dimensions{actionType}.
    const val KV_OPERATIONS: String =
        "query CfUsageKvOps(\$accountTag: string!, \$start: Date, \$end: Date) {" +
            " viewer { accounts(filter: { accountTag: \$accountTag }) {" +
            " kvOperationsAdaptiveGroups(limit: 10000, filter: {" +
            " date_geq: \$start, date_leq: \$end }) {" +
            " sum { requests } dimensions { actionType } } } } }"

    // kvStorageAdaptiveGroups: max{keyCount,byteCount} + date verified
    // per namespace; namespaceId (verified filter field) also grouped
    // so the latest day per namespace can be summed account-wide. If
    // the API rejects the dimension this section errors in isolation.
    const val KV_STORAGE: String =
        "query CfUsageKvStorage(\$accountTag: string!, \$start: Date, \$end: Date) {" +
            " viewer { accounts(filter: { accountTag: \$accountTag }) {" +
            " kvStorageAdaptiveGroups(limit: 10000, filter: {" +
            " date_geq: \$start, date_leq: \$end }, orderBy: [date_DESC]) {" +
            " max { keyCount byteCount }" +
            " dimensions { date namespaceId } } } } }"

    // d1AnalyticsAdaptiveGroups: date range + sum{readQueries,
    // writeQueries} verified; rowsRead/rowsWritten are the verified
    // field names from the same metrics table, summed the same way.
    const val D1_ROWS: String =
        "query CfUsageD1(\$accountTag: string!, \$start: Date, \$end: Date) {" +
            " viewer { accounts(filter: { accountTag: \$accountTag }) {" +
            " d1AnalyticsAdaptiveGroups(limit: 10000, filter: {" +
            " date_geq: \$start, date_leq: \$end }) {" +
            " sum { rowsRead rowsWritten readQueries writeQueries }" +
            " } } } }"

    // r2OperationsAdaptiveGroups: bucketName removable for account
    // overview (verified), sum{requests}, dimensions{actionType}.
    const val R2_OPERATIONS: String =
        "query CfUsageR2Ops(\$accountTag: string!, \$start: Time!, \$end: Time!) {" +
            " viewer { accounts(filter: { accountTag: \$accountTag }) {" +
            " r2OperationsAdaptiveGroups(limit: 10000, filter: {" +
            " datetime_geq: \$start, datetime_leq: \$end }) {" +
            " sum { requests } dimensions { actionType } } } } }"

    // r2StorageAdaptiveGroups: max{objectCount,uploadCount,
    // payloadSize,metadataSize} + datetime verified per bucket;
    // bucketName is a listed storage-dataset field, grouped so the
    // latest snapshot per bucket can be summed account-wide.
    const val R2_STORAGE: String =
        "query CfUsageR2Storage(\$accountTag: string!, \$start: Time!, \$end: Time!) {" +
            " viewer { accounts(filter: { accountTag: \$accountTag }) {" +
            " r2StorageAdaptiveGroups(limit: 10000, filter: {" +
            " datetime_geq: \$start, datetime_leq: \$end }," +
            " orderBy: [datetime_DESC]) {" +
            " max { objectCount uploadCount payloadSize metadataSize }" +
            " dimensions { datetime bucketName } } } } }"
}

/** JSON body for one template; variables escaped by the encoder. */
internal fun buildGraphqlBody(
    query: String,
    variables: Map<String, String>,
): String = JsonMini.encode(
    linkedMapOf<String, Any?>("query" to query, "variables" to variables),
)

private val ACCOUNT_ID_PATTERN = Regex("^[A-Za-z0-9_-]{1,64}$")
private const val ROW_LIMIT = 10000
private const val DAY_MILLIS = 24L * 60 * 60 * 1000

class GraphqlUsageApi(
    private val http: GraphqlHttpPost,
    private val sleeper: ResourcesSleeper = ResourcesSleeper { Thread.sleep(it) },
    private val maxRetries: Int = 3,
) {

    /**
     * Fetch account usage: operations for the last 24h and last 30d
     * (date-based datasets use UTC calendar dates, labelled as such),
     * plus the latest storage snapshot inside 30d. Every section is
     * isolated; Pages/D1-storage are explicit no-interface entries.
     * Blocking — call off the main thread.
     */
    fun fetchUsage(
        token: String,
        cloudflareAccountId: String,
        nowMillis: Long = System.currentTimeMillis(),
    ): AccountUsage {
        val shape = validateApiTokenShape(token)
        val accountOk = ACCOUNT_ID_PATTERN.matches(cloudflareAccountId)
        fun blocked(label: String, period: String, source: String): UsageSection =
            UsageSection(
                label, period, source,
                error = ResourceSectionError(
                    ResourceSectionErrorKind.PARSE,
                    when {
                        !shape.valid ->
                            "API Token 格式无效：${shape.reasons.joinToString("; ")}"
                        else -> "Cloudflare account id 格式无效"
                    },
                ),
            )

        val end = nowMillis
        val start24 = end - DAY_MILLIS
        val start30 = end - 30 * DAY_MILLIS
        // Date datasets (KV/D1): UTC calendar dates. "Last 24h" is not
        // expressible, so use yesterday..today and label it honestly;
        // 30d = today-29..today (inside the verified 31-day retention).
        val today = utcDate(end)
        val yesterday = utcDate(end - DAY_MILLIS)
        val date30Start = utcDate(end - 29 * DAY_MILLIS)
        val date24Label = "UTC 日期 $yesterday 至 $today（日期粒度）"
        val date30Label = "近30天（UTC 日期 $date30Start 至 $today）"

        fun section(
            label: String,
            period: String,
            source: String,
            query: String,
            variables: Map<String, String>,
            dataset: String,
            aggregate: (List<Map<*, *>>) -> List<UsageLine>,
        ): UsageSection {
            if (!shape.valid || !accountOk) return blocked(label, period, source)
            return when (val r = postGraphql(token, query, variables)) {
                is GraphqlResult.Err ->
                    UsageSection(label, period, source, error = r.error)
                is GraphqlResult.Ok -> {
                    val rows = extractRows(r.root, dataset)
                    if (rows == null) {
                        UsageSection(
                            label, period, source,
                            error = ResourceSectionError(
                                ResourceSectionErrorKind.PARSE,
                                "GraphQL 响应缺少 data.viewer.accounts[0].$dataset",
                            ),
                        )
                    } else {
                        UsageSection(
                            label, period, source,
                            lines = aggregate(rows),
                            truncated = rows.size >= ROW_LIMIT,
                        )
                    }
                }
            }
        }

        fun vars(start: String, endV: String): Map<String, String> = linkedMapOf(
            "accountTag" to cloudflareAccountId,
            "start" to start,
            "end" to endV,
        )

        val sections = mutableListOf<UsageSection>()
        // Workers invocations (datetime range: exact 24h / 30d).
        for ((period, start) in listOf("近24小时" to start24, "近30天" to start30)) {
            sections += section(
                "Workers 请求量", period, "workersInvocationsAdaptive",
                GraphqlTemplates.WORKERS,
                vars(utcDateTime(start), utcDateTime(end)),
                "workersInvocationsAdaptive",
            ) { rows ->
                listOf(
                    UsageLine("请求", rows.sumField("sum", "requests")),
                    UsageLine("错误", rows.sumField("sum", "errors")),
                    UsageLine("子请求", rows.sumField("sum", "subrequests")),
                )
            }
        }
        // KV operations by actionType (read/write/delete/list).
        for ((period, startD) in listOf(date24Label to yesterday, date30Label to date30Start)) {
            sections += section(
                "KV 操作", period, "kvOperationsAdaptiveGroups",
                GraphqlTemplates.KV_OPERATIONS, vars(startD, today),
                "kvOperationsAdaptiveGroups",
            ) { rows -> actionTypeLines(rows) }
        }
        // KV storage: latest day per namespace, summed.
        sections += section(
            "KV 存储（最新）", date30Label, "kvStorageAdaptiveGroups",
            GraphqlTemplates.KV_STORAGE, vars(date30Start, today),
            "kvStorageAdaptiveGroups",
        ) { rows ->
            val latest = latestPerKey(rows, "namespaceId", "date")
            listOf(
                UsageLine("键数量", latest.sumField("max", "keyCount")),
                UsageLine("字节数 byteCount", latest.sumField("max", "byteCount")),
            )
        }
        // D1 rows read/written (+ query counts).
        for ((period, startD) in listOf(date24Label to yesterday, date30Label to date30Start)) {
            sections += section(
                "D1 行读/行写", period, "d1AnalyticsAdaptiveGroups",
                GraphqlTemplates.D1_ROWS, vars(startD, today),
                "d1AnalyticsAdaptiveGroups",
            ) { rows ->
                listOf(
                    UsageLine("行读 rowsRead", rows.sumField("sum", "rowsRead")),
                    UsageLine("行写 rowsWritten", rows.sumField("sum", "rowsWritten")),
                    UsageLine("读查询", rows.sumField("sum", "readQueries")),
                    UsageLine("写查询", rows.sumField("sum", "writeQueries")),
                )
            }
        }
        sections += UsageSection(
            "D1 存储", "—", "d1StorageAdaptiveGroups",
            lines = listOf(
                UsageLine(
                    "databaseSizeBytes", null,
                    "无接口：数据集与字段名已核实，但聚合方式（max/sum）与" +
                        "维度未在官方示例中核实，不猜查询；" +
                        "各库 file_size 见额度汇总本地聚合",
                ),
            ),
        )
        // R2 operations by actionType (datetime range).
        for ((period, start) in listOf("近24小时" to start24, "近30天" to start30)) {
            sections += section(
                "R2 操作", period, "r2OperationsAdaptiveGroups",
                GraphqlTemplates.R2_OPERATIONS,
                vars(utcDateTime(start), utcDateTime(end)),
                "r2OperationsAdaptiveGroups",
            ) { rows -> actionTypeLines(rows) }
        }
        // R2 storage: latest snapshot per bucket, summed.
        sections += section(
            "R2 存储（最新）", "近30天内最新快照", "r2StorageAdaptiveGroups",
            GraphqlTemplates.R2_STORAGE,
            vars(utcDateTime(start30), utcDateTime(end)),
            "r2StorageAdaptiveGroups",
        ) { rows ->
            val latest = latestPerKey(rows, "bucketName", "datetime")
            listOf(
                UsageLine("对象数", latest.sumField("max", "objectCount")),
                UsageLine("payloadSize（字节）", latest.sumField("max", "payloadSize")),
                UsageLine("metadataSize（字节）", latest.sumField("max", "metadataSize")),
                UsageLine("未完成分片上传", latest.sumField("max", "uploadCount")),
            )
        }
        sections += UsageSection(
            "Pages Functions 请求量", "—", "pagesFunctionsInvocationsAdaptiveGroups",
            lines = listOf(
                UsageLine(
                    "请求", null,
                    "无接口：数据集名仅在官方数据本地化清单中核实，" +
                        "字段/过滤形状未核实，不猜查询、不编造数字",
                ),
            ),
        )
        return AccountUsage(cloudflareAccountId, nowMillis, sections)
    }

    // ---- internals ---------------------------------------------------

    private sealed interface GraphqlResult {
        data class Ok(val root: Map<*, *>) : GraphqlResult
        data class Err(val error: ResourceSectionError) : GraphqlResult
    }

    /** One POST with 429 backoff; every failure is a section error. */
    private fun postGraphql(
        token: String,
        query: String,
        variables: Map<String, String>,
    ): GraphqlResult {
        val request = GraphqlRequestSpec(
            uri = URI.create(GRAPHQL_URI_STRING),
            headers = mapOf(
                "Authorization" to "Bearer ${token.trim()}",
                "Accept" to "application/json",
                "Content-Type" to "application/json",
            ),
            body = buildGraphqlBody(query, variables),
        )
        var attempt = 0
        while (true) {
            val response = try {
                http.post(request)
            } catch (e: Exception) {
                return GraphqlResult.Err(
                    ResourceSectionError(
                        ResourceSectionErrorKind.NETWORK,
                        "网络请求失败（${e.javaClass.simpleName}）",
                    ),
                )
            }
            when {
                response.statusCode == 429 -> {
                    if (attempt >= maxRetries) {
                        return GraphqlResult.Err(
                            ResourceSectionError(
                                ResourceSectionErrorKind.RATE_LIMITED,
                                "请求过频（HTTP 429），退避重试后仍受限，稍后再刷新",
                                429,
                            ),
                        )
                    }
                    sleeper.sleep(retryAfterMillis(response, attempt))
                    attempt++
                }
                response.statusCode in 300..399 -> return GraphqlResult.Err(
                    ResourceSectionError(
                        ResourceSectionErrorKind.REDIRECT,
                        "接口返回重定向（HTTP ${response.statusCode}），" +
                            "为防凭据外泄不跟随",
                        response.statusCode,
                    ),
                )
                else -> {
                    val root = try {
                        JsonMini.parse(response.body) as? Map<*, *>
                    } catch (_: Exception) {
                        null
                    } ?: return GraphqlResult.Err(
                        ResourceSectionError(
                            if (response.statusCode in 401..403) {
                                ResourceSectionErrorKind.PERMISSION
                            } else {
                                ResourceSectionErrorKind.PARSE
                            },
                            "响应不是有效 JSON（HTTP ${response.statusCode}）",
                            response.statusCode,
                        ),
                    )
                    val errors = (root["errors"] as? List<*>)
                        ?.mapNotNull { (it as? Map<*, *>)?.get("message")?.toString() }
                        .orEmpty()
                    val hasData = root["data"] is Map<*, *>
                    if (response.statusCode == 200 && hasData && errors.isEmpty()) {
                        return GraphqlResult.Ok(root)
                    }
                    // Partial data with errors is not silently trusted:
                    // the section fails with the server's message.
                    val messages = errors.joinToString("; ")
                        .replace(token.trim(), "<redacted>")
                        .take(200)
                        .ifEmpty { null }
                    val permission = response.statusCode in 401..403 ||
                        messages?.contains("not authorized", ignoreCase = true) == true ||
                        messages?.contains("permission", ignoreCase = true) == true ||
                        messages?.contains("authentication", ignoreCase = true) == true
                    val kind = when {
                        permission -> ResourceSectionErrorKind.PERMISSION
                        response.statusCode == 200 -> ResourceSectionErrorKind.PARSE
                        else -> ResourceSectionErrorKind.HTTP
                    }
                    return GraphqlResult.Err(
                        ResourceSectionError(
                            kind,
                            when (kind) {
                                ResourceSectionErrorKind.PERMISSION ->
                                    "无权限（HTTP ${response.statusCode}）" +
                                        (messages?.let { "：$it" } ?: "") +
                                        "。请确认 Token 含 Account > " +
                                        "Account Analytics > Read"
                                else ->
                                    "GraphQL 请求失败（HTTP " +
                                        "${response.statusCode}）" +
                                        (messages?.let { "：$it" } ?: "")
                            },
                            response.statusCode,
                        ),
                    )
                }
            }
        }
    }

    private fun retryAfterMillis(response: ResourcesHttpResponse, attempt: Int): Long {
        val seconds = response.header("Retry-After")?.trim()?.toLongOrNull()
        if (seconds != null) return seconds.coerceIn(0, 30) * 1000L
        return (1000L shl attempt.coerceAtMost(4)).coerceAtMost(30_000L)
    }
}

// ---- tolerant parsing / aggregation ----------------------------------

/** data.viewer.accounts[0].<dataset> rows; null if shape is absent. */
internal fun extractRows(root: Map<*, *>, dataset: String): List<Map<*, *>>? {
    val data = root["data"] as? Map<*, *> ?: return null
    val viewer = data["viewer"] as? Map<*, *> ?: return null
    val accounts = viewer["accounts"] as? List<*> ?: return null
    val account = accounts.firstOrNull() as? Map<*, *> ?: return emptyList()
    val rows = account[dataset] as? List<*> ?: return null
    return rows.mapNotNull { it as? Map<*, *> }
}

private fun List<Map<*, *>>.sumField(group: String, field: String): Long {
    var total = 0L
    for (row in this) {
        val g = row[group] as? Map<*, *> ?: continue
        total += (g[field] as? Number)?.toLong() ?: 0L
    }
    return total
}

/** Total first, then per-actionType lines in stable order. */
private fun actionTypeLines(rows: List<Map<*, *>>): List<UsageLine> {
    val byType = linkedMapOf<String, Long>()
    for (row in rows) {
        val type = (row["dimensions"] as? Map<*, *>)
            ?.get("actionType")?.toString() ?: "(未知类型)"
        val n = ((row["sum"] as? Map<*, *>)?.get("requests") as? Number)
            ?.toLong() ?: 0L
        byType[type] = (byType[type] ?: 0L) + n
    }
    val lines = mutableListOf(UsageLine("总操作数", byType.values.sum()))
    byType.entries.sortedByDescending { it.value }.forEach { (type, n) ->
        lines += UsageLine(type, n)
    }
    return lines
}

/**
 * Latest row per key dimension (ISO date/datetime strings sort
 * lexicographically). Rows without the key collapse into one bucket
 * so a missing dimension degrades to a single latest row instead of
 * summing every snapshot (which would multiply-count storage).
 */
private fun latestPerKey(
    rows: List<Map<*, *>>,
    keyField: String,
    timeField: String,
): List<Map<*, *>> {
    val best = linkedMapOf<String, Pair<String, Map<*, *>>>()
    for (row in rows) {
        val dims = row["dimensions"] as? Map<*, *>
        val key = dims?.get(keyField)?.toString() ?: ""
        val time = dims?.get(timeField)?.toString() ?: ""
        val current = best[key]
        if (current == null || time > current.first) {
            best[key] = time to row
        }
    }
    return best.values.map { it.second }
}

// ---- UTC formatting (java.time needs API 26; minSdk is 23) ----------

internal fun utcDateTime(millis: Long): String =
    SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
        timeZone = TimeZone.getTimeZone("UTC")
    }.format(Date(millis))

internal fun utcDate(millis: Long): String =
    SimpleDateFormat("yyyy-MM-dd", Locale.US).apply {
        timeZone = TimeZone.getTimeZone("UTC")
    }.format(Date(millis))
