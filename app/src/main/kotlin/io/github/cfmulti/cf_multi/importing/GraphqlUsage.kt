package io.github.cfmulti.cf_multi.importing

import io.github.cfmulti.cf_multi.core.ParallelFetch
import io.github.cfmulti.cf_multi.core.ParallelSections
import io.github.cfmulti.cf_multi.core.ResourceSectionError
import io.github.cfmulti.cf_multi.core.SectionGate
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
 * checked 2027-01-01; windows/hourly trend added 2027-01-02). Only
 * datasets/fields verified there are queried; unverified surfaces
 * (Pages Functions fields, D1 storage aggregator) are explicit
 * no-interface entries, never guessed queries. Free-tier limits are
 * verified reference values (docs/quota-limits.md, core/QuotaLimits.kt)
 * shown for comparison only — period mismatches stay labelled.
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

/**
 * Usage window for operation sections. Storage snapshots and
 * no-interface entries carry `window = null` on [UsageSection]:
 * they are latest-state, not a windowed total.
 */
enum class UsageWindow(val label: String) {
    TODAY("今日"),
    D7("近7天"),
    D30("近30天"),
}

data class UsageLine(
    val label: String,
    /** Null = no verified value (no-interface / no data), never 0-filled. */
    val value: Long?,
    val note: String? = null,
)

/** One dataset/period outcome: lines XOR/AND an isolated error. */
data class UsageSection(
    val label: String,
    /** Human period, e.g. 今日（UTC 日期 …）/ 近30天（UTC 日期 … 至 …）. */
    val periodLabel: String,
    /** Dataset name or doc source shown next to the numbers. */
    val source: String,
    val lines: List<UsageLine> = emptyList(),
    val error: ResourceSectionError? = null,
    /** True when the row limit was hit: totals may undercount. */
    val truncated: Boolean = false,
    /**
     * Stable machine key for UI grouping/meter lookup, one of
     * workers / kv_ops / kv_storage / d1_rows / d1_storage /
     * r2_ops / r2_storage / pages. Empty only for sections built
     * outside [GraphqlUsageApi.fetchUsage] (compat default).
     */
    val key: String = "",
    /** Window for operation totals; null for storage snapshots and
     *  no-interface entries (latest-state, not windowed). */
    val window: UsageWindow? = null,
)

/** One UTC hour bucket of the Workers trend. [hourStartMillis] is
 *  the bucket's UTC hour start; [requests] sums every script. */
data class HourlyPoint(
    val hourStartMillis: Long,
    val requests: Long,
)

data class AccountUsage(
    val cloudflareAccountId: String,
    val fetchedAtMillis: Long,
    val sections: List<UsageSection>,
    /**
     * Workers requests per UTC hour: exactly 24 buckets ending at
     * the current hour start, oldest first. Empty means explicitly
     * absent (no parseable in-range rows, or [hourlyError] set) —
     * the UI must say so instead of drawing a flat zero line. A
     * present-but-zero day returns 24 zero buckets, not empty.
     */
    val hourlyWorkers: List<HourlyPoint> = emptyList(),
    /** Isolated hourly-trend failure; sections stay unaffected. */
    val hourlyError: ResourceSectionError? = null,
    /** True when the hourly row limit was hit: buckets may
     *  undercount. */
    val hourlyTruncated: Boolean = false,
) {
    companion object {
        /** Permission the token additionally needs for usage. */
        const val PERMISSION_NOTE: String =
            "用量查询需 Token 含 Account > Account Analytics > Read（只读）；" +
                "免费版限额为已核实参考值（见 docs/quota-limits.md），" +
                "仅供对照，周期口径不同处已标注，不作账单依据。"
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

    // Hourly Workers trend, last 24h: same verified dataset/filter/
    // sum as WORKERS, grouped by dimensions{datetime scriptName}
    // (datetime is a verified dimension in the official Workers
    // metrics tutorial) and bucketed into UTC hours locally.
    // dimensions{datetimeHour} was NOT verified in official docs,
    // so it is never queried. Adaptive granularity may return rows
    // coarser than one hour; each row lands whole in the bucket of
    // its datetime start, so buckets are approximate — docs say so.
    const val WORKERS_HOURLY: String =
        "query CfUsageWorkersHourly(\$accountTag: string!, \$start: Time!, \$end: Time!) {" +
            " viewer { accounts(filter: { accountTag: \$accountTag }) {" +
            " workersInvocationsAdaptive(limit: 10000, filter: {" +
            " datetime_geq: \$start, datetime_leq: \$end }) {" +
            " sum { requests }" +
            " dimensions { datetime scriptName } } } } }"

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
     * Fetch account usage: operation totals for [UsageWindow.TODAY],
     * [UsageWindow.D7] and [UsageWindow.D30], the latest storage
     * snapshot inside 30d, and the last-24h hourly Workers trend.
     *
     * Window ranges (honest labels carry the exact bounds):
     *  - datetime datasets (Workers/R2 ops): TODAY = UTC day start
     *    .. now, D7 = now-7d .. now, D30 = now-30d .. now.
     *  - date datasets (KV/D1): TODAY = today..today,
     *    D7 = today-6..today, D30 = today-29..today (UTC calendar
     *    dates, inside the verified 31-day retention).
     * Every section (and the hourly trend) is isolated; Pages and
     * D1 storage are explicit no-interface entries with window=null.
     * Blocking — call off the main thread.
     */
    fun fetchUsage(
        token: String,
        cloudflareAccountId: String,
        nowMillis: Long = System.currentTimeMillis(),
        /** Shared per-account gate (see ResourcesApi.fetchAll):
         *  usage sections share the in-flight cap and 429 trip
         *  with the resources sections of the same refresh. */
        gate: SectionGate = SectionGate(),
    ): AccountUsage {
        val shape = validateApiTokenShape(token)
        val accountOk = ACCOUNT_ID_PATTERN.matches(cloudflareAccountId)
        val blockedError = ResourceSectionError(
            ResourceSectionErrorKind.PARSE,
            when {
                !shape.valid ->
                    "API Token 格式无效：${shape.reasons.joinToString("; ")}"
                else -> "Cloudflare account id 格式无效"
            },
        )
        fun blocked(
            label: String,
            period: String,
            source: String,
            key: String,
            window: UsageWindow?,
        ): UsageSection = UsageSection(
            label, period, source, error = blockedError,
            key = key, window = window,
        )

        val end = nowMillis
        val utcDayStart = end - Math.floorMod(end, DAY_MILLIS)
        // datetime windows: (window, startMillis, periodLabel)
        val dateTimeWindows = listOf(
            Triple(
                UsageWindow.TODAY, utcDayStart,
                "今日（UTC ${utcDate(end)} 00:00 至 ${utcTime(end)}）",
            ),
            Triple(
                UsageWindow.D7, end - 7 * DAY_MILLIS,
                "近7天（UTC ${utcDateTimeLabel(end - 7 * DAY_MILLIS)}" +
                    " 至 ${utcDateTimeLabel(end)}）",
            ),
            Triple(
                UsageWindow.D30, end - 30 * DAY_MILLIS,
                "近30天（UTC ${utcDateTimeLabel(end - 30 * DAY_MILLIS)}" +
                    " 至 ${utcDateTimeLabel(end)}）",
            ),
        )
        // date windows: (window, startDate, periodLabel); end = today
        val today = utcDate(end)
        val dateWindows = listOf(
            Triple(UsageWindow.TODAY, today, "今日（UTC 日期 $today）"),
            Triple(
                UsageWindow.D7, utcDate(end - 6 * DAY_MILLIS),
                "近7天（UTC 日期 ${utcDate(end - 6 * DAY_MILLIS)}" +
                    " 至 $today，含今日共7日）",
            ),
            Triple(
                UsageWindow.D30, utcDate(end - 29 * DAY_MILLIS),
                "近30天（UTC 日期 ${utcDate(end - 29 * DAY_MILLIS)}" +
                    " 至 $today，含今日共30日）",
            ),
        )
        val date30Start = utcDate(end - 29 * DAY_MILLIS)
        val storageDateLabel =
            "近30天内最新（UTC 日期 $date30Start 至 $today）"

        fun fetchSection(
            label: String,
            period: String,
            source: String,
            key: String,
            window: UsageWindow?,
            query: String,
            variables: Map<String, String>,
            dataset: String,
            aggregate: (List<Map<*, *>>) -> List<UsageLine>,
        ): UsageSection {
            return when (val r = postGraphql(token, query, variables)) {
                is GraphqlResult.Err -> UsageSection(
                    label, period, source, error = r.error,
                    key = key, window = window,
                )
                is GraphqlResult.Ok -> {
                    val rows = extractRows(r.root, dataset)
                    if (rows == null) {
                        UsageSection(
                            label, period, source,
                            error = ResourceSectionError(
                                ResourceSectionErrorKind.PARSE,
                                "GraphQL 响应缺少 data.viewer.accounts[0].$dataset",
                            ),
                            key = key, window = window,
                        )
                    } else {
                        UsageSection(
                            label, period, source,
                            lines = aggregate(rows),
                            truncated = rows.size >= ROW_LIMIT,
                            key = key, window = window,
                        )
                    }
                }
            }
        }

        // Each section is a job; jobs run in parallel under the
        // gate and merge back in declaration order (deterministic).
        fun section(
            label: String,
            period: String,
            source: String,
            key: String,
            window: UsageWindow?,
            query: String,
            variables: Map<String, String>,
            dataset: String,
            aggregate: (List<Map<*, *>>) -> List<UsageLine>,
        ): () -> UsageSection = {
            if (!shape.valid || !accountOk) {
                blocked(label, period, source, key, window)
            } else {
                gate.execute(
                    skipped = {
                        UsageSection(
                            label, period, source,
                            error = ParallelFetch.skippedAfterRateLimit(),
                            key = key, window = window,
                        )
                    },
                    detectRateLimited = {
                        ParallelFetch.isRateLimit(it.error)
                    },
                ) {
                    fetchSection(
                        label, period, source, key, window,
                        query, variables, dataset, aggregate,
                    )
                }
            }
        }

        fun vars(start: String, endV: String): Map<String, String> = linkedMapOf(
            "accountTag" to cloudflareAccountId,
            "start" to start,
            "end" to endV,
        )

        val jobs = mutableListOf<() -> UsageSection>()
        // Workers invocations (datetime windows).
        for ((window, start, period) in dateTimeWindows) {
            jobs += section(
                "Workers 请求量", period, "workersInvocationsAdaptive",
                "workers", window,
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
        for ((window, startD, period) in dateWindows) {
            jobs += section(
                "KV 操作", period, "kvOperationsAdaptiveGroups",
                "kv_ops", window,
                GraphqlTemplates.KV_OPERATIONS, vars(startD, today),
                "kvOperationsAdaptiveGroups",
            ) { rows -> actionTypeLines(rows) }
        }
        // KV storage: latest day per namespace, summed. window=null.
        jobs += section(
            "KV 存储（最新）", storageDateLabel, "kvStorageAdaptiveGroups",
            "kv_storage", null,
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
        for ((window, startD, period) in dateWindows) {
            jobs += section(
                "D1 行读/行写", period, "d1AnalyticsAdaptiveGroups",
                "d1_rows", window,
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
        jobs += { UsageSection(
            "D1 存储", "—", "d1StorageAdaptiveGroups",
            lines = listOf(
                UsageLine(
                    "databaseSizeBytes", null,
                    "无接口：数据集与字段名已核实，但聚合方式（max/sum）与" +
                        "维度未在官方示例中核实，不猜查询；" +
                        "各库 file_size 见额度汇总本地聚合",
                ),
            ),
            key = "d1_storage", window = null,
        ) }
        // R2 operations by actionType (datetime windows).
        for ((window, start, period) in dateTimeWindows) {
            jobs += section(
                "R2 操作", period, "r2OperationsAdaptiveGroups",
                "r2_ops", window,
                GraphqlTemplates.R2_OPERATIONS,
                vars(utcDateTime(start), utcDateTime(end)),
                "r2OperationsAdaptiveGroups",
            ) { rows -> actionTypeLines(rows) }
        }
        // R2 storage: latest snapshot per bucket, summed. window=null.
        jobs += section(
            "R2 存储（最新）", "近30天内最新快照", "r2StorageAdaptiveGroups",
            "r2_storage", null,
            GraphqlTemplates.R2_STORAGE,
            vars(utcDateTime(end - 30 * DAY_MILLIS), utcDateTime(end)),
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
        jobs += { UsageSection(
            "Pages Functions 请求量", "—", "pagesFunctionsInvocationsAdaptiveGroups",
            lines = listOf(
                UsageLine(
                    "请求", null,
                    "无接口：数据集名仅在官方数据本地化清单中核实，" +
                        "字段/过滤形状未核实，不猜查询、不编造数字",
                ),
            ),
            key = "pages", window = null,
        ) }

        // Hourly Workers trend: one extra POST as a parallel job
        // under the same gate, fully isolated — its failure lands
        // in hourlyError, never in a section.
        data class HourlyOutcome(
            val points: List<HourlyPoint>,
            val error: ResourceSectionError?,
            val truncated: Boolean,
        )
        fun hourlyJob(): HourlyOutcome {
            if (!shape.valid || !accountOk) {
                return HourlyOutcome(emptyList(), blockedError, false)
            }
            return gate.execute(
                skipped = {
                    HourlyOutcome(
                        emptyList(),
                        ParallelFetch.skippedAfterRateLimit(), false,
                    )
                },
                detectRateLimited = { ParallelFetch.isRateLimit(it.error) },
            ) {
                when (
                    val r = postGraphql(
                        token, GraphqlTemplates.WORKERS_HOURLY,
                        vars(utcDateTime(end - DAY_MILLIS), utcDateTime(end)),
                    )
                ) {
                    is GraphqlResult.Err ->
                        HourlyOutcome(emptyList(), r.error, false)
                    is GraphqlResult.Ok -> {
                        val rows = extractRows(
                            r.root, "workersInvocationsAdaptive",
                        )
                        if (rows == null) {
                            HourlyOutcome(
                                emptyList(),
                                ResourceSectionError(
                                    ResourceSectionErrorKind.PARSE,
                                    "GraphQL 响应缺少 " +
                                        "data.viewer.accounts[0]." +
                                        "workersInvocationsAdaptive",
                                ),
                                false,
                            )
                        } else {
                            HourlyOutcome(
                                bucketHourlyWorkers(rows, end), null,
                                rows.size >= ROW_LIMIT,
                            )
                        }
                    }
                }
            }
        }
        val results = ParallelSections.runAll(
            jobs.map { job -> { job() as Any } } +
                listOf<() -> Any>({ hourlyJob() }),
        )
        val sections = results.dropLast(1).map { it as UsageSection }
        val hourly = results.last() as HourlyOutcome
        return AccountUsage(
            cloudflareAccountId, nowMillis, sections,
            hourlyWorkers = hourly.points,
            hourlyError = hourly.error,
            hourlyTruncated = hourly.truncated,
        )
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

private const val HOUR_MILLIS = 60L * 60 * 1000

/**
 * Bucket hourly-trend rows into 24 UTC hour buckets ending at the
 * current hour start (oldest first), summing requests across
 * scripts. Rows whose dimensions.datetime does not parse, or whose
 * hour falls outside the 24 buckets, are ignored. Returns an empty
 * list when no parseable in-range row exists (explicitly absent);
 * otherwise exactly 24 points, zero-filled where an hour had no
 * rows. Adaptive granularity may aggregate coarser than an hour —
 * such a row lands whole in its start hour, so buckets approximate.
 */
internal fun bucketHourlyWorkers(
    rows: List<Map<*, *>>,
    nowMillis: Long,
): List<HourlyPoint> {
    val currentHourStart = nowMillis - Math.floorMod(nowMillis, HOUR_MILLIS)
    val firstBucket = currentHourStart - 23 * HOUR_MILLIS
    val sums = LongArray(24)
    var anyInRange = false
    for (row in rows) {
        val raw = (row["dimensions"] as? Map<*, *>)?.get("datetime")
            ?.toString() ?: continue
        val millis = parseUtcDateTimeMillis(raw) ?: continue
        val bucketStart = millis - Math.floorMod(millis, HOUR_MILLIS)
        val index = ((bucketStart - firstBucket) / HOUR_MILLIS).toInt()
        if (index !in 0..23) continue
        anyInRange = true
        sums[index] += ((row["sum"] as? Map<*, *>)?.get("requests")
            as? Number)?.toLong() ?: 0L
    }
    if (!anyInRange) return emptyList()
    return List(24) { i ->
        HourlyPoint(firstBucket + i * HOUR_MILLIS, sums[i])
    }
}

/** Tolerant UTC datetime parse for dimensions.datetime values;
 *  null when unparseable (caller ignores the row, never guesses). */
internal fun parseUtcDateTimeMillis(raw: String): Long? {
    val text = raw.trim()
    val patterns = listOf(
        "yyyy-MM-dd'T'HH:mm:ss'Z'",
        "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'",
        "yyyy-MM-dd'T'HH:mm'Z'",
        "yyyy-MM-dd'T'HH:mm:ssXXX",
        "yyyy-MM-dd'T'HH:mm:ss.SSSXXX",
    )
    for (pattern in patterns) {
        try {
            val format = SimpleDateFormat(pattern, Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
                isLenient = false
            }
            val parsed = format.parse(text) ?: continue
            // Reject partial parses ("...Zjunk") outright.
            if (format.format(parsed) == text) return parsed.time
        } catch (_: Exception) {
            // Try the next shape.
        }
    }
    return null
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

/** "HH:mm" in UTC, for honest period labels. */
internal fun utcTime(millis: Long): String =
    SimpleDateFormat("HH:mm", Locale.US).apply {
        timeZone = TimeZone.getTimeZone("UTC")
    }.format(Date(millis))

/** "yyyy-MM-dd HH:mm" in UTC, for honest period labels. */
internal fun utcDateTimeLabel(millis: Long): String =
    SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).apply {
        timeZone = TimeZone.getTimeZone("UTC")
    }.format(Date(millis))
