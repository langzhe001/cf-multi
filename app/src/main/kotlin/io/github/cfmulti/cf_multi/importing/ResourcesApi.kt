package io.github.cfmulti.cf_multi.importing

import io.github.cfmulti.cf_multi.core.ParallelFetch
import io.github.cfmulti.cf_multi.core.ParallelSections
import io.github.cfmulti.cf_multi.core.ResourceAccountRef
import io.github.cfmulti.cf_multi.core.ResourceD1Database
import io.github.cfmulti.cf_multi.core.ResourceDnsRecord
import io.github.cfmulti.cf_multi.core.ResourceKvNamespace
import io.github.cfmulti.cf_multi.core.ResourceQuotaEntry
import io.github.cfmulti.cf_multi.core.ResourceR2Bucket
import io.github.cfmulti.cf_multi.core.ResourceSection
import io.github.cfmulti.cf_multi.core.ResourceSectionError
import io.github.cfmulti.cf_multi.core.ResourceSectionErrorKind
import io.github.cfmulti.cf_multi.core.ResourceUser
import io.github.cfmulti.cf_multi.core.ResourceWorkerScript
import io.github.cfmulti.cf_multi.core.ResourceZone
import io.github.cfmulti.cf_multi.core.ResourcesSnapshot
import io.github.cfmulti.cf_multi.core.SectionGate
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URLEncoder
import java.net.URL

/**
 * Read-only Cloudflare resources API (plan item 5, P1 slice B).
 *
 * Verified endpoints/permissions: docs/resources-endpoints.md
 * (developers.cloudflare.com, checked 2027-01-01). Nothing unverified
 * is called and no quota number is invented:
 *  - GET only, pinned to https://api.cloudflare.com/client/v4,
 *    allowlist-checked ([isAllowedCloudflareApiUri]) before the
 *    credential header attaches, redirects never followed.
 *  - Pagination via `result_info` (page/total_pages); R2 buckets use
 *    the documented cursor parameter. Page caps mark `truncated`
 *    instead of looping forever.
 *  - HTTP 429: bounded retries honoring `Retry-After` (seconds),
 *    else exponential backoff, through an injectable sleeper.
 *  - Per-section isolation: a 401/403 (permission), 429 exhaustion,
 *    parse failure or network error in one section becomes that
 *    section's [ResourceSectionError]; other sections still return.
 *  - Usage/quota: official usage lives in GraphQL Analytics
 *    (`POST /client/v4/graphql`, Account Analytics Read) which is
 *    outside this slice's GET-only boundary, so [quotaEntries]
 *    emits explicit no-interface lines for Workers/KV/D1/R2 usage
 *    plus local aggregates of the verified GET lists. See the doc.
 *  - The token never appears in errors/toString/logs.
 */

class ResourcesHttpResponse(
    val statusCode: Int,
    val body: String,
    val headers: Map<String, String> = emptyMap(),
) {
    fun header(name: String): String? =
        headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value
}

/** Injected HTTP GET (fake in tests, [ResourcesHttpClient] in app). */
fun interface ResourcesHttpGet {
    fun get(request: ApiRequestSpec): ResourcesHttpResponse
}

fun interface ResourcesSleeper {
    fun sleep(millis: Long)
}

/**
 * Real client: GET-only, allowlist before headers, no redirect follow,
 * 15s timeouts, 2 MiB body cap (DNS pages), nothing logged.
 * Blocking — call off the main thread.
 */
object ResourcesHttpClient : ResourcesHttpGet {
    override fun get(request: ApiRequestSpec): ResourcesHttpResponse {
        if (request.method != "GET" || !isAllowedCloudflareApiUri(request.uri)) {
            throw IllegalArgumentException(
                "refusing non-GET or non-api.cloudflare.com request: " +
                    request.redactedDescription,
            )
        }
        val conn = URL(request.uri.toString()).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "GET"
            conn.connectTimeout = 15_000
            conn.readTimeout = 15_000
            conn.instanceFollowRedirects = false
            request.headers.forEach { (k, v) -> conn.setRequestProperty(k, v) }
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
                        throw IOException("Cloudflare API response too large")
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

/** Verified minimum read-only permission names for the UI copy. */
object ResourcesPermissions {
    /** (scope, name) pairs, all verified in docs/resources-endpoints.md. */
    val MINIMUM_READ_ONLY: List<String> = listOf(
        "Zone > Zone > Read",
        "Zone > DNS > Read",
        "Account > Workers Scripts > Read",
        "Account > Workers KV Storage Metadata Read",
        "Account > D1 Metadata Read",
        "Account > Workers R2 Storage Metadata Read",
        "User > User Details > Read",
    )
    const val NOTE: String =
        "只需以上只读权限（账号列表另需账号级只读权限，官方接受多种）；" +
            "不要勾选任何 Edit/Write。" +
            "用量统计（GraphQL）另需 Account > Account Analytics > Read，" +
            "本页只-GET 边界内不调用，可不勾。"
}

private const val API_BASE = "https://api.cloudflare.com/client/v4"
private val ID_PATTERN = Regex("^[A-Za-z0-9_-]{1,64}$")

class ResourcesApi(
    private val http: ResourcesHttpGet,
    private val sleeper: ResourcesSleeper = ResourcesSleeper { Thread.sleep(it) },
    private val maxRetries: Int = 3,
    private val perPage: Int = 100,
    private val maxPages: Int = 50,
    private val maxDnsZones: Int = 50,
) {

    // ---- single-resource sections -----------------------------------

    fun fetchUser(token: String): Pair<ResourceUser?, ResourceSectionError?> =
        when (val r = getEnvelope(token, "/user")) {
            is EnvelopeResult.Ok -> {
                val result = r.envelope["result"] as? Map<*, *>
                if (result == null) {
                    null to ResourceSectionError(
                        ResourceSectionErrorKind.PARSE, "user 响应缺少 result",
                    )
                } else {
                    parseUser(result) to null
                }
            }
            is EnvelopeResult.Err -> null to r.error
        }

    fun fetchAccounts(token: String): ResourceSection<ResourceAccountRef> =
        fetchPaged(token, "/accounts") { parseAccountRef(it) }

    fun fetchZones(
        token: String,
        cloudflareAccountId: String? = null,
    ): ResourceSection<ResourceZone> {
        val filter = cloudflareAccountId
            ?.takeIf { ID_PATTERN.matches(it) }
            ?.let { "&account.id=$it" } ?: ""
        return fetchPaged(token, "/zones", extraQuery = filter) { parseZone(it) }
    }

    fun fetchDnsRecords(
        token: String,
        zoneId: String,
    ): ResourceSection<ResourceDnsRecord> {
        if (!ID_PATTERN.matches(zoneId)) {
            return ResourceSection(
                error = ResourceSectionError(
                    ResourceSectionErrorKind.PARSE, "zone id 格式无效",
                ),
            )
        }
        return fetchPaged(token, "/zones/$zoneId/dns_records") { parseDnsRecord(it) }
    }

    fun fetchWorkers(
        token: String,
        cloudflareAccountId: String,
    ): ResourceSection<ResourceWorkerScript> =
        fetchAccountPaged(token, cloudflareAccountId, "workers/scripts", paged = false) {
            parseWorkerScript(it)
        }

    fun fetchKvNamespaces(
        token: String,
        cloudflareAccountId: String,
    ): ResourceSection<ResourceKvNamespace> =
        fetchAccountPaged(token, cloudflareAccountId, "storage/kv/namespaces") {
            parseKvNamespace(it)
        }

    fun fetchD1Databases(
        token: String,
        cloudflareAccountId: String,
    ): ResourceSection<ResourceD1Database> =
        fetchAccountPaged(token, cloudflareAccountId, "d1/database") {
            parseD1Database(it)
        }

    /** R2 buckets: documented cursor pagination. The cursor's exact
     *  location in the response is not shown on the official page we
     *  verified, so look in the plausible spots; if none is present
     *  while a full page came back, stop and mark truncated rather
     *  than guessing further. */
    fun fetchR2Buckets(
        token: String,
        cloudflareAccountId: String,
    ): ResourceSection<ResourceR2Bucket> {
        if (!ID_PATTERN.matches(cloudflareAccountId)) return badAccountId()
        val items = mutableListOf<ResourceR2Bucket>()
        var cursor: String? = null
        var page = 0
        while (true) {
            page++
            val query = "?per_page=$perPage" +
                (cursor?.let { "&cursor=" + URLEncoder.encode(it, "UTF-8") } ?: "")
            when (val r = getEnvelope(
                token, "/accounts/$cloudflareAccountId/r2/buckets$query",
            )) {
                is EnvelopeResult.Err ->
                    return ResourceSection(items, r.error, truncated = items.isNotEmpty())
                is EnvelopeResult.Ok -> {
                    val result = r.envelope["result"] as? Map<*, *>
                    val buckets = (result?.get("buckets") as? List<*>)
                        ?: (r.envelope["result"] as? List<*>)
                        ?: return ResourceSection(
                            items,
                            ResourceSectionError(
                                ResourceSectionErrorKind.PARSE,
                                "R2 响应缺少 result.buckets",
                            ),
                        )
                    buckets.forEach { e ->
                        (e as? Map<*, *>)?.let { parseR2Bucket(it)?.let(items::add) }
                    }
                    val next = extractCursor(r.envelope, result)
                    if (next.isNullOrEmpty() || next == cursor) {
                        return ResourceSection(
                            items,
                            truncated = buckets.size >= perPage && next.isNullOrEmpty(),
                        )
                    }
                    if (page >= maxPages) {
                        return ResourceSection(items, truncated = true)
                    }
                    cursor = next
                }
            }
        }
    }

    // ---- whole-account fetch (per-section isolation) ----------------

    /**
     * Fetch everything for one Cloudflare account. Sections fail
     * independently; DNS is fetched per zone (isolated, capped at
     * [maxDnsZones] zones). [cloudflareAccountId] may be null only
     * for user/accounts/zones discovery (prefill); account-scoped
     * sections then carry an explicit error instead of guessing.
     */
    fun fetchAll(
        token: String,
        localAccountId: String,
        cloudflareAccountId: String?,
        includeDns: Boolean = true,
        nowMillis: Long = System.currentTimeMillis(),
        /** Shared per-account gate: pass the same instance to the
         *  usage fetch of this refresh so resources + usage share
         *  the in-flight cap and the 429 stop-launching trip. */
        gate: SectionGate = SectionGate(),
    ): ResourcesSnapshot {
        // Independent sections in parallel under the gate (cap +
        // 429 stop, core/ParallelFetch.kt); merge order below is
        // fixed regardless of completion order. DNS depends on the
        // zones result, so it runs as a second parallel wave.
        fun <T> gatedSection(
            fetch: () -> ResourceSection<T>,
        ): ResourceSection<T> = gate.execute(
            skipped = {
                ResourceSection<T>(
                    error = ParallelFetch.skippedAfterRateLimit(),
                )
            },
            detectRateLimited = { ParallelFetch.isRateLimit(it.error) },
            block = fetch,
        )
        val noAccount = ResourceSectionError(
            ResourceSectionErrorKind.PARSE,
            "未选择 Cloudflare account id，未拉取账号级资源",
        )
        fun <T> accountSection(
            fetch: (String) -> ResourceSection<T>,
        ): () -> ResourceSection<T> = {
            if (cloudflareAccountId.isNullOrBlank()) {
                ResourceSection(error = noAccount)
            } else {
                gatedSection { fetch(cloudflareAccountId) }
            }
        }
        val wave = ParallelSections.runAll(
            listOf<() -> Any?>(
                {
                    gate.execute(
                        skipped = {
                            null to ParallelFetch.skippedAfterRateLimit()
                        },
                        detectRateLimited = {
                            ParallelFetch.isRateLimit(it.second)
                        },
                    ) { fetchUser(token) }
                },
                { gatedSection { fetchAccounts(token) } },
                { gatedSection { fetchZones(token, cloudflareAccountId) } },
                accountSection { fetchWorkers(token, it) },
                accountSection { fetchKvNamespaces(token, it) },
                accountSection { fetchD1Databases(token, it) },
                accountSection { fetchR2Buckets(token, it) },
            ),
        )
        @Suppress("UNCHECKED_CAST")
        val userPair =
            wave[0] as Pair<ResourceUser?, ResourceSectionError?>
        val (user, userError) = userPair
        @Suppress("UNCHECKED_CAST")
        val accounts = wave[1] as ResourceSection<ResourceAccountRef>
        @Suppress("UNCHECKED_CAST")
        val zones = wave[2] as ResourceSection<ResourceZone>
        @Suppress("UNCHECKED_CAST")
        val workers = wave[3] as ResourceSection<ResourceWorkerScript>
        @Suppress("UNCHECKED_CAST")
        val kv = wave[4] as ResourceSection<ResourceKvNamespace>
        @Suppress("UNCHECKED_CAST")
        val d1 = wave[5] as ResourceSection<ResourceD1Database>
        @Suppress("UNCHECKED_CAST")
        val r2 = wave[6] as ResourceSection<ResourceR2Bucket>
        val dnsZones = if (includeDns) {
            zones.items.take(maxDnsZones)
        } else {
            emptyList()
        }
        val dnsSections = ParallelSections.runAll(
            dnsZones.map { zone ->
                { gatedSection { fetchDnsRecords(token, zone.id) } }
            },
        )
        // Zone order preserved: deterministic merge.
        val dnsByZone: Map<String, ResourceSection<ResourceDnsRecord>> =
            dnsZones.mapIndexed { index, zone ->
                zone.id to dnsSections[index]
            }.toMap()
        val snapshot = ResourcesSnapshot(
            localAccountId = localAccountId,
            cloudflareAccountId = cloudflareAccountId,
            fetchedAtMillis = nowMillis,
            user = user,
            userError = userError,
            accounts = accounts,
            zones = zones,
            dnsByZone = dnsByZone,
            workers = workers,
            kvNamespaces = kv,
            d1Databases = d1,
            r2Buckets = r2,
        )
        return snapshot.copy(quota = quotaEntries(snapshot))
    }

    // ---- internals ---------------------------------------------------

    private fun <T> badAccountId(): ResourceSection<T> = ResourceSection(
        error = ResourceSectionError(
            ResourceSectionErrorKind.PARSE, "Cloudflare account id 格式无效",
        ),
    )

    private fun <T> fetchAccountPaged(
        token: String,
        cloudflareAccountId: String,
        suffix: String,
        paged: Boolean = true,
        parse: (Map<*, *>) -> T?,
    ): ResourceSection<T> {
        if (!ID_PATTERN.matches(cloudflareAccountId)) return badAccountId()
        return fetchPaged(
            token, "/accounts/$cloudflareAccountId/$suffix", paged = paged, parse = parse,
        )
    }

    /**
     * Offset pagination driven by `result_info.total_pages` only;
     * without it we stop after the first page and mark truncated if
     * it was full, rather than guessing (bounded by [maxPages] when
     * total_pages is present). [paged] false (Workers scripts:
     * pagination params unverified) sends no page params first.
     */
    private fun <T> fetchPaged(
        token: String,
        path: String,
        extraQuery: String = "",
        paged: Boolean = true,
        parse: (Map<*, *>) -> T?,
    ): ResourceSection<T> {
        val items = mutableListOf<T>()
        var page = 1
        while (true) {
            val query = if (paged || page > 1) {
                "?page=$page&per_page=$perPage$extraQuery"
            } else {
                if (extraQuery.isEmpty()) "" else "?" + extraQuery.removePrefix("&")
            }
            when (val r = getEnvelope(token, path + query)) {
                is EnvelopeResult.Err ->
                    return ResourceSection(items, r.error, truncated = items.isNotEmpty())
                is EnvelopeResult.Ok -> {
                    val result = r.envelope["result"] as? List<*>
                        ?: return ResourceSection(
                            items,
                            ResourceSectionError(
                                ResourceSectionErrorKind.PARSE,
                                "响应 result 不是列表",
                            ),
                        )
                    result.forEach { e ->
                        (e as? Map<*, *>)?.let { parse(it)?.let(items::add) }
                    }
                    val info = r.envelope["result_info"] as? Map<*, *>
                    val totalPages = (info?.get("total_pages") as? Number)?.toInt()
                    // Only an explicit total_pages authorizes another
                    // page; without result_info a full page might be
                    // all there is (or the server may ignore `page`),
                    // so stop and mark truncated instead of guessing
                    // and duplicating items.
                    val hasMore = totalPages != null && page < totalPages
                    if (!hasMore) {
                        return ResourceSection(
                            items,
                            truncated = totalPages == null && paged &&
                                result.size >= perPage,
                        )
                    }
                    if (page >= maxPages) {
                        return ResourceSection(items, truncated = true)
                    }
                    page++
                }
            }
        }
    }

    private sealed interface EnvelopeResult {
        data class Ok(val envelope: Map<*, *>) : EnvelopeResult
        data class Err(val error: ResourceSectionError) : EnvelopeResult
    }

    /** One GET with 429 backoff; every failure becomes a section error. */
    private fun getEnvelope(token: String, pathAndQuery: String): EnvelopeResult {
        val shape = validateApiTokenShape(token)
        if (!shape.valid) {
            return EnvelopeResult.Err(
                ResourceSectionError(
                    ResourceSectionErrorKind.PARSE,
                    "API Token 格式无效：${shape.reasons.joinToString("; ")}",
                ),
            )
        }
        val request = ApiRequestSpec(
            method = "GET",
            uri = URI.create(API_BASE + pathAndQuery),
            headers = mapOf(
                "Authorization" to "Bearer ${token.trim()}",
                "Accept" to "application/json",
            ),
        )
        var attempt = 0
        while (true) {
            val response = try {
                http.get(request)
            } catch (e: Exception) {
                return EnvelopeResult.Err(
                    ResourceSectionError(
                        ResourceSectionErrorKind.NETWORK,
                        "网络请求失败（${e.javaClass.simpleName}）",
                    ),
                )
            }
            when {
                response.statusCode == 429 -> {
                    if (attempt >= maxRetries) {
                        return EnvelopeResult.Err(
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
                response.statusCode in 300..399 -> return EnvelopeResult.Err(
                    ResourceSectionError(
                        ResourceSectionErrorKind.REDIRECT,
                        "接口返回重定向（HTTP ${response.statusCode}），" +
                            "为防凭据外泄不跟随",
                        response.statusCode,
                    ),
                )
                else -> {
                    val envelope = try {
                        val parsed = JsonMini.parse(response.body)
                        parsed as? Map<*, *>
                    } catch (_: Exception) {
                        null
                    } ?: return EnvelopeResult.Err(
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
                    if (response.statusCode == 200 && envelope["success"] == true) {
                        return EnvelopeResult.Ok(envelope)
                    }
                    val messages = (envelope["errors"] as? List<*>)
                        ?.mapNotNull { (it as? Map<*, *>)?.get("message")?.toString() }
                        ?.joinToString("; ")
                        ?.replace(token.trim(), "<redacted>")
                        ?.take(200)
                    val kind = when (response.statusCode) {
                        401, 403 -> ResourceSectionErrorKind.PERMISSION
                        429 -> ResourceSectionErrorKind.RATE_LIMITED
                        else -> ResourceSectionErrorKind.HTTP
                    }
                    return EnvelopeResult.Err(
                        ResourceSectionError(
                            kind,
                            when (kind) {
                                ResourceSectionErrorKind.PERMISSION ->
                                    "无权限（HTTP ${response.statusCode}）" +
                                        (messages?.let { "：$it" } ?: "") +
                                        "。请确认 Token 含该区只读权限"
                                else ->
                                    "请求失败（HTTP ${response.statusCode}）" +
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
        // Exponential backoff 1s, 2s, 4s... capped.
        return (1000L shl attempt.coerceAtMost(4)).coerceAtMost(30_000L)
    }

    private fun extractCursor(envelope: Map<*, *>, result: Map<*, *>?): String? {
        val info = envelope["result_info"] as? Map<*, *>
        return (info?.get("cursor") as? String)
            ?: (result?.get("cursor") as? String)
            ?: (envelope["cursor"] as? String)
    }
}

// ---- pure parsers (tolerant: missing fields -> null/empty) ----------

fun parseUser(result: Map<*, *>): ResourceUser = ResourceUser(
    id = result["id"]?.toString(),
    email = (result["email"] as? String)?.trim()?.ifEmpty { null },
)

fun parseAccountRef(e: Map<*, *>): ResourceAccountRef? {
    val id = e["id"]?.toString()?.ifEmpty { null } ?: return null
    return ResourceAccountRef(id, e["name"]?.toString() ?: "")
}

fun parseZone(e: Map<*, *>): ResourceZone? {
    val id = e["id"]?.toString()?.ifEmpty { null } ?: return null
    return ResourceZone(
        id = id,
        name = e["name"]?.toString() ?: "",
        status = e["status"]?.toString(),
        accountId = (e["account"] as? Map<*, *>)?.get("id")?.toString(),
        planName = (e["plan"] as? Map<*, *>)?.get("name")?.toString(),
    )
}

fun parseDnsRecord(e: Map<*, *>): ResourceDnsRecord? {
    val id = e["id"]?.toString()?.ifEmpty { null } ?: return null
    return ResourceDnsRecord(
        id = id,
        type = e["type"]?.toString() ?: "",
        name = e["name"]?.toString() ?: "",
        content = e["content"]?.toString() ?: "",
        ttl = (e["ttl"] as? Number)?.toLong(),
        proxied = e["proxied"] as? Boolean,
        priority = (e["priority"] as? Number)?.toLong(),
    )
}

fun parseWorkerScript(e: Map<*, *>): ResourceWorkerScript? {
    val name = e["id"]?.toString()?.ifEmpty { null } ?: return null
    return ResourceWorkerScript(
        name = name,
        tag = e["tag"]?.toString(),
        createdOn = e["created_on"]?.toString(),
        modifiedOn = e["modified_on"]?.toString(),
        compatibilityDate = e["compatibility_date"]?.toString(),
    )
}

fun parseKvNamespace(e: Map<*, *>): ResourceKvNamespace? {
    val id = e["id"]?.toString()?.ifEmpty { null } ?: return null
    return ResourceKvNamespace(
        id = id,
        title = e["title"]?.toString() ?: "",
        jurisdiction = e["jurisdiction"]?.toString(),
    )
}

fun parseD1Database(e: Map<*, *>): ResourceD1Database? {
    val uuid = e["uuid"]?.toString()?.ifEmpty { null } ?: return null
    return ResourceD1Database(
        uuid = uuid,
        name = e["name"]?.toString() ?: "",
        fileSize = (e["file_size"] as? Number)?.toLong(),
        createdAt = e["created_at"]?.toString(),
        jurisdiction = e["jurisdiction"]?.toString(),
    )
}

fun parseR2Bucket(e: Map<*, *>): ResourceR2Bucket? {
    val name = e["name"]?.toString()?.ifEmpty { null } ?: return null
    return ResourceR2Bucket(
        name = name,
        creationDate = e["creation_date"]?.toString(),
        location = e["location"]?.toString(),
        jurisdiction = e["jurisdiction"]?.toString(),
    )
}

// ---- quota aggregate (verified GET lists + explicit no-interface) ---

/**
 * Quota section content. Counts/D1 raw-size sum are local aggregates
 * of the verified GET lists in [snapshot] (source + fetch date are
 * shown by the UI). Official usage has no GET interface inside the
 * snapshot. Real usage comes from read-only POST GraphQL
 * (GraphqlUsage, lz-approved); when usage is unavailable these lines
 * stay explicit no-interface entries — never invented numbers, and no
 * free-tier limit table (not verified).
 */
fun quotaEntries(snapshot: ResourcesSnapshot): List<ResourceQuotaEntry> {
    val d1SizeSum = snapshot.d1Databases.items.mapNotNull { it.fileSize }
    return listOf(
        ResourceQuotaEntry(
            "域名（Zone）数量", snapshot.zones.items.size.toString(),
            "本地聚合，非官方用量", "GET /zones",
        ),
        ResourceQuotaEntry(
            "Workers 脚本数量", snapshot.workers.items.size.toString(),
            "本地聚合，非官方用量", "GET /accounts/{account_id}/workers/scripts",
        ),
        ResourceQuotaEntry(
            "KV 命名空间数量", snapshot.kvNamespaces.items.size.toString(),
            "本地聚合，非官方用量",
            "GET /accounts/{account_id}/storage/kv/namespaces",
        ),
        ResourceQuotaEntry(
            "D1 数据库数量", snapshot.d1Databases.items.size.toString(),
            "本地聚合，非官方用量", "GET /accounts/{account_id}/d1/database",
        ),
        ResourceQuotaEntry(
            "D1 file_size 合计（接口原值）",
            if (d1SizeSum.isEmpty()) null else d1SizeSum.sum().toString(),
            if (d1SizeSum.isEmpty()) {
                "接口未返回 file_size"
            } else {
                "各库 file_size 原值相加，单位以官方为准"
            },
            "GET /accounts/{account_id}/d1/database",
        ),
        ResourceQuotaEntry(
            "R2 桶数量", snapshot.r2Buckets.items.size.toString(),
            "本地聚合，非官方用量", "GET /accounts/{account_id}/r2/buckets",
        ),
        ResourceQuotaEntry(
            "Workers 请求量", null,
            "官方未提供只-GET 接口：GraphQL workersInvocationsAdaptive " +
                "需 POST /client/v4/graphql（Account Analytics Read），" +
                "超出本页只-GET 边界，未拉取",
            "developers.cloudflare.com/analytics/graphql-api/tutorials/" +
                "querying-workers-metrics",
        ),
        ResourceQuotaEntry(
            "KV 读写/存储用量", null,
            "官方未提供只-GET 接口：GraphQL kvOperationsAdaptiveGroups / " +
                "kvStorageAdaptiveGroups 需 POST，未拉取",
            "developers.cloudflare.com/kv/observability/metrics-analytics",
        ),
        ResourceQuotaEntry(
            "D1 行读/行写用量", null,
            "官方称源自 GraphQL Analytics，但数据集名本次未核实；" +
                "不猜名、不拉取",
            "developers.cloudflare.com/d1/observability/billing",
        ),
        ResourceQuotaEntry(
            "R2 操作/存储用量", null,
            "官方未提供只-GET 接口：GraphQL r2OperationsAdaptiveGroups / " +
                "r2StorageAdaptiveGroups 需 POST；账号级 metrics 端点路径" +
                "本次未核实，未拉取",
            "developers.cloudflare.com/r2/platform/metrics-analytics",
        ),
    )
}

// ---- prefill: multi-account choices, never auto-pick first ----------

data class PrefillChoice(
    val account: ResourceAccountRef,
    /** Suggested label (account name); user confirms/edits. */
    val labelSuggestion: String,
    /** Suggested email from GET /user, if readable. */
    val emailSuggestion: String?,
)

data class PrefillSuggestion(
    val choices: List<PrefillChoice>,
    /** Always null: the user must pick, even with a single account.
     *  (Fixes the old suggestPrefill first-account auto-pick.) */
    val selected: PrefillChoice? = null,
    val emailSuggestion: String? = null,
) {
    val requiresChoice: Boolean get() = choices.size != 1
}

/**
 * Prefill suggestions from GET /accounts + GET /user. Returns every
 * account as a choice and never auto-picks the first (or the only)
 * one; the caller renders a picker and applies the user's selection
 * via the existing applyTokenPrefill path.
 */
fun suggestPrefillMulti(
    accounts: List<ResourceAccountRef>,
    user: ResourceUser?,
): PrefillSuggestion {
    val email = user?.email?.trim()?.ifEmpty { null }
    return PrefillSuggestion(
        choices = accounts.map {
            PrefillChoice(it, labelSuggestion = it.name, emailSuggestion = email)
        },
        selected = null,
        emailSuggestion = email,
    )
}
