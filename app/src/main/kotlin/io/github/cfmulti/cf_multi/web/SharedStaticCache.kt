package io.github.cfmulti.cf_multi.web

import android.content.Context
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.security.MessageDigest
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Shared static-asset cache across the per-account isolated WebView
 * profiles (2027-01-01 owner order).
 *
 * Isolation contract — what is shared and what never is:
 * - SHARED: public static assets only (JS/CSS/images/fonts), keyed by
 *   URL, fetched WITHOUT any account's cookies and stored with any
 *   `Set-Cookie` stripped. A hit therefore cannot carry one account's
 *   session into another account's profile.
 * - NEVER shared / never intercepted: HTML, API and auth paths,
 *   non-GET requests, main-frame navigations, requests carrying
 *   `Authorization` or `Range`, and anything the origin marks
 *   `Cache-Control: no-store` / `private` / `no-cache` (no-cache is
 *   treated as do-not-store here — the conservative choice, stated
 *   explicitly rather than store-and-revalidate). Cookies,
 *   localStorage, IndexedDB and tokens stay inside each account's
 *   MULTI_PROFILE profile exactly as before; this layer cannot read
 *   or write them.
 *
 * The policy core ([SharedStaticCache]) has no Android imports and is
 * JVM-tested with a fake fetcher (SharedStaticCacheTest); the Android
 * adapter at the bottom wires it to `shouldInterceptRequest` with a
 * cookie-free [HttpURLConnection] fetcher. Any doubt (fetch failure,
 * redirect, non-static Content-Type, oversized body) returns null and
 * the WebView loads the resource itself, with its own profile cookies,
 * exactly as it did before this cache existed.
 */

/** One subresource request as seen by shouldInterceptRequest. */
data class StaticCacheRequest(
    val url: String,
    val method: String = "GET",
    val headers: Map<String, String> = emptyMap(),
    val isForMainFrame: Boolean = false,
) {
    fun header(name: String): String? =
        headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }
            ?.value
}

/** Raw origin response from a [StaticFetcher]. Headers keep all values. */
data class StaticFetchResponse(
    val statusCode: Int,
    val headers: Map<String, List<String>> = emptyMap(),
    val body: ByteArray = ByteArray(0),
) {
    fun header(name: String): String? =
        headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }
            ?.value?.firstOrNull()

    override fun equals(other: Any?): Boolean =
        other is StaticFetchResponse && statusCode == other.statusCode &&
            headers == other.headers && body.contentEquals(other.body)

    override fun hashCode(): Int =
        31 * (31 * statusCode + headers.hashCode()) + body.contentHashCode()
}

/**
 * Origin fetcher. Implementations MUST NOT attach cookies or any
 * account credential: [requestHeaders] is a whitelist built by the
 * cache (Accept / Accept-Language / User-Agent / conditional
 * validators) and contains no Cookie/Authorization by construction.
 */
fun interface StaticFetcher {
    fun fetch(url: String, requestHeaders: Map<String, String>): StaticFetchResponse
}

/** Response handed back to the WebView; headers are Set-Cookie-free. */
data class StaticCacheResponse(
    val statusCode: Int,
    val mimeType: String,
    val encoding: String?,
    val headers: Map<String, String>,
    val body: ByteArray,
    /** True when served from disk (fresh hit or 304 revalidation). */
    val fromCache: Boolean,
) {
    override fun equals(other: Any?): Boolean =
        other is StaticCacheResponse && statusCode == other.statusCode &&
            mimeType == other.mimeType && encoding == other.encoding &&
            headers == other.headers && body.contentEquals(other.body) &&
            fromCache == other.fromCache

    override fun hashCode(): Int {
        var h = statusCode
        h = 31 * h + mimeType.hashCode()
        h = 31 * h + (encoding?.hashCode() ?: 0)
        h = 31 * h + headers.hashCode()
        h = 31 * h + body.contentHashCode()
        h = 31 * h + fromCache.hashCode()
        return h
    }
}

class SharedStaticCache(
    private val cacheDir: File,
    private val fetcher: StaticFetcher,
    private val maxBytes: Long = DEFAULT_MAX_BYTES,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    private val lock = Any()

    private data class Entry(
        val key: String,
        val url: String,
        val storedAtMillis: Long,
        val maxAgeSeconds: Long,
        val etag: String?,
        val lastModified: String?,
        val contentType: String,
        val headers: Map<String, String>,
        val bodyFile: File,
        val metaFile: File,
        val sizeBytes: Long,
    ) {
        fun isFresh(now: Long): Boolean =
            maxAgeSeconds > 0 && now < storedAtMillis + maxAgeSeconds * 1000
    }

    /**
     * Intercept [request], or return null to let the WebView load it
     * itself (the safe fallback for everything non-static or doubtful).
     * Safe to call from WebView's background resource threads.
     */
    fun intercept(request: StaticCacheRequest): StaticCacheResponse? {
        if (!isEligible(request)) return null
        val key = cacheKey(request)
        val now = clock()
        val cached = synchronized(lock) { readEntry(key) }
        val requestCc = parseCacheControl(request.header("Cache-Control"))
        val mustRevalidate = "no-cache" in requestCc ||
            requestCc["max-age"] == "0"
        if (cached != null && cached.isFresh(now) && !mustRevalidate) {
            touch(cached)
            return serve(cached, fromCache = true)
        }
        // Miss or stale: fetch from origin, conditionally when we hold
        // validators. The fetch runs outside the lock so parallel asset
        // loads are not serialized behind one slow origin.
        val fetchHeaders = buildFetchHeaders(request, cached)
        val fetched = try {
            fetcher.fetch(request.url, fetchHeaders)
        } catch (e: Exception) {
            return null // WebView fallback with its own profile cookies
        }
        if (fetched.statusCode == 304 && cached != null) {
            val refreshed = refreshEntry(cached, fetched)
            touch(refreshed)
            return serve(refreshed, fromCache = true)
        }
        if (fetched.statusCode != 200) return null
        val contentType = fetched.header("Content-Type")
            ?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT)
        // Extension + Content-Type double check: an HTML login page or
        // JSON error served for a .js URL is never stored and never
        // served from here; the WebView refetches it in-profile.
        if (contentType == null || !isStaticContentType(contentType)) {
            return null
        }
        val responseHeaders = sanitizeResponseHeaders(fetched.headers)
        maybeStore(key, request.url, fetched, contentType, responseHeaders)
        return StaticCacheResponse(
            statusCode = 200,
            mimeType = contentType,
            encoding = charsetOf(fetched.header("Content-Type")),
            headers = responseHeaders,
            body = fetched.body,
            fromCache = false,
        )
    }

    /** Total bytes currently held (bodies + metadata). */
    fun sizeBytes(): Long = synchronized(lock) {
        listEntries().sumOf { it.sizeBytes }
    }

    /** Drop every shared static entry. Login data is not held here. */
    fun clear() {
        synchronized(lock) {
            cacheDir.listFiles()?.forEach { it.delete() }
        }
    }

    // ---- eligibility -------------------------------------------------

    private fun isEligible(request: StaticCacheRequest): Boolean {
        if (request.isForMainFrame) return false
        if (!request.method.equals("GET", ignoreCase = true)) return false
        // Credentialed / partial requests are never intercepted.
        if (request.header("Authorization") != null) return false
        if (request.header("Range") != null) return false
        val requestCc = parseCacheControl(request.header("Cache-Control"))
        if ("no-store" in requestCc) return false
        val uri = try {
            URI(request.url.trim())
        } catch (e: Exception) {
            return false
        }
        if (!uri.scheme.equals("https", ignoreCase = true)) return false
        if (!uri.userInfo.isNullOrEmpty()) return false
        val host = uri.host?.lowercase(Locale.ROOT) ?: return false
        if (isPrivateOrLocalHost(host)) return false
        val path = (uri.path ?: return false).lowercase(Locale.ROOT)
        if (isAuthOrApiPath(path)) return false
        if (hasSensitiveQuery(uri.rawQuery)) return false
        val extension = path.substringAfterLast('.', "")
        return extension in STATIC_EXTENSIONS
    }

    private fun isAuthOrApiPath(path: String): Boolean {
        val segments = path.split('/').filter { it.isNotEmpty() }
        return segments.any { it in AUTH_API_SEGMENTS }
    }

    private fun hasSensitiveQuery(rawQuery: String?): Boolean {
        if (rawQuery.isNullOrEmpty()) return false
        return rawQuery.split('&').any { pair ->
            pair.substringBefore('=').lowercase(Locale.ROOT) in
                SENSITIVE_QUERY_KEYS
        }
    }

    /** Never use the app as a fetch proxy into LAN/localhost services. */
    private fun isPrivateOrLocalHost(host: String): Boolean {
        if (host == "localhost" || host.endsWith(".localhost") ||
            host.endsWith(".local") || host.endsWith(".internal")
        ) {
            return true
        }
        val parts = host.split('.')
        if (parts.size == 4 && parts.all { it.toIntOrNull() in 0..255 }) {
            val a = parts[0].toInt()
            val b = parts[1].toInt()
            return a == 10 || a == 127 || a == 0 ||
                (a == 172 && b in 16..31) || (a == 192 && b == 168) ||
                (a == 169 && b == 254) || (a == 100 && b in 64..127)
        }
        return host == "::1" || host.startsWith("fe80:") ||
            host.startsWith("fc") || host.startsWith("fd")
    }

    // ---- storage -----------------------------------------------------

    private fun maybeStore(
        key: String,
        url: String,
        fetched: StaticFetchResponse,
        contentType: String,
        responseHeaders: Map<String, String>,
    ): Boolean {
        val cc = parseCacheControl(fetched.header("Cache-Control"))
        // no-cache = do-not-store (conservative choice, see class doc).
        if ("no-store" in cc || "private" in cc || "no-cache" in cc) {
            return false
        }
        val vary = fetched.header("Vary")?.lowercase(Locale.ROOT)
        if (vary != null && (vary.contains('*') || vary.contains("cookie") ||
                vary.contains("authorization"))
        ) {
            return false
        }
        if (fetched.body.size.toLong() > maxBytes) return false
        val now = clock()
        val maxAge = maxAgeSeconds(cc, fetched.header("Expires"), now)
        val etag = fetched.header("ETag")
        val lastModified = fetched.header("Last-Modified")
        // Nothing to judge freshness or revalidate with: do not store.
        if (maxAge <= 0 && etag == null && lastModified == null) return false
        synchronized(lock) {
            cacheDir.mkdirs()
            val bodyFile = File(cacheDir, "$key.body")
            val metaFile = File(cacheDir, "$key.meta")
            writeAtomically(bodyFile, fetched.body)
            val meta = buildString {
                append("url=").append(url).append('\n')
                append("storedAt=").append(now).append('\n')
                append("maxAge=").append(maxAge).append('\n')
                append("contentType=").append(contentType).append('\n')
                etag?.let { append("etag=").append(it).append('\n') }
                lastModified?.let {
                    append("lastModified=").append(it).append('\n')
                }
                responseHeaders.forEach { (name, value) ->
                    append("h.").append(name).append('=')
                        .append(value.replace("\n", " ")).append('\n')
                }
            }
            writeAtomically(metaFile, meta.toByteArray(Charsets.UTF_8))
            evictLocked(keepKey = key)
        }
        return true
    }

    private fun refreshEntry(
        cached: Entry,
        notModified: StaticFetchResponse,
    ): Entry {
        val now = clock()
        val cc = parseCacheControl(notModified.header("Cache-Control"))
        val newMaxAge = maxAgeSeconds(cc, notModified.header("Expires"), now)
        val updated = cached.copy(
            storedAtMillis = now,
            maxAgeSeconds = if (newMaxAge > 0) newMaxAge
                else cached.maxAgeSeconds,
            etag = notModified.header("ETag") ?: cached.etag,
            lastModified = notModified.header("Last-Modified")
                ?: cached.lastModified,
        )
        synchronized(lock) {
            val meta = buildString {
                append("url=").append(updated.url).append('\n')
                append("storedAt=").append(updated.storedAtMillis).append('\n')
                append("maxAge=").append(updated.maxAgeSeconds).append('\n')
                append("contentType=").append(updated.contentType).append('\n')
                updated.etag?.let { append("etag=").append(it).append('\n') }
                updated.lastModified?.let {
                    append("lastModified=").append(it).append('\n')
                }
                updated.headers.forEach { (name, value) ->
                    append("h.").append(name).append('=').append(value)
                        .append('\n')
                }
            }
            writeAtomically(updated.metaFile, meta.toByteArray(Charsets.UTF_8))
        }
        return updated
    }

    private fun readEntry(key: String): Entry? {
        val metaFile = File(cacheDir, "$key.meta")
        val bodyFile = File(cacheDir, "$key.body")
        if (!metaFile.isFile || !bodyFile.isFile) return null
        val fields = HashMap<String, String>()
        val headers = LinkedHashMap<String, String>()
        try {
            metaFile.readLines(Charsets.UTF_8).forEach { line ->
                val eq = line.indexOf('=')
                if (eq <= 0) return@forEach
                val name = line.substring(0, eq)
                val value = line.substring(eq + 1)
                if (name.startsWith("h.")) headers[name.drop(2)] = value
                else fields[name] = value
            }
        } catch (e: Exception) {
            return null
        }
        val contentType = fields["contentType"] ?: return null
        if (!isStaticContentType(contentType)) return null
        return Entry(
            key = key,
            url = fields["url"] ?: return null,
            storedAtMillis = fields["storedAt"]?.toLongOrNull() ?: return null,
            maxAgeSeconds = fields["maxAge"]?.toLongOrNull() ?: 0,
            etag = fields["etag"],
            lastModified = fields["lastModified"],
            contentType = contentType,
            headers = headers,
            bodyFile = bodyFile,
            metaFile = metaFile,
            sizeBytes = bodyFile.length() + metaFile.length(),
        )
    }

    private fun listEntries(): List<Entry> {
        val files = cacheDir.listFiles() ?: return emptyList()
        return files.filter { it.name.endsWith(".meta") }
            .mapNotNull { readEntry(it.name.removeSuffix(".meta")) }
    }

    /** LRU: evict least-recently-touched entries until under the cap. */
    private fun evictLocked(keepKey: String) {
        val entries = listEntries()
        var total = entries.sumOf { it.sizeBytes }
        if (total <= maxBytes) return
        val byAge = entries.sortedBy { it.metaFile.lastModified() }
        for (entry in byAge) {
            if (total <= maxBytes) break
            if (entry.key == keepKey) continue
            total -= entry.sizeBytes
            entry.bodyFile.delete()
            entry.metaFile.delete()
        }
        // If only the just-stored entry remains it may exceed the cap
        // by its metadata size; it was already size-checked pre-store.
    }

    private fun touch(entry: Entry) {
        synchronized(lock) {
            val now = clock()
            entry.metaFile.setLastModified(now)
            entry.bodyFile.setLastModified(now)
        }
    }

    private fun serve(entry: Entry, fromCache: Boolean): StaticCacheResponse? {
        val body = try {
            entry.bodyFile.readBytes()
        } catch (e: Exception) {
            return null
        }
        return StaticCacheResponse(
            statusCode = 200,
            mimeType = entry.contentType,
            encoding = charsetOf(entry.headers["Content-Type"]),
            headers = entry.headers,
            body = body,
            fromCache = fromCache,
        )
    }

    private fun writeAtomically(target: File, bytes: ByteArray) {
        val tmp = File(target.parentFile, target.name + ".tmp")
        tmp.writeBytes(bytes)
        if (!tmp.renameTo(target)) {
            tmp.copyTo(target, overwrite = true)
            tmp.delete()
        }
    }

    // ---- headers / policy helpers ------------------------------------

    /**
     * Whitelist for the origin fetch. Cookie and Authorization are
     * absent by construction — the account's session never leaves its
     * profile, and the origin sees an anonymous static-asset request.
     */
    private fun buildFetchHeaders(
        request: StaticCacheRequest,
        cached: Entry?,
    ): Map<String, String> {
        val headers = LinkedHashMap<String, String>()
        request.header("Accept")?.let { headers["Accept"] = it }
        request.header("Accept-Language")?.let {
            headers["Accept-Language"] = it
        }
        request.header("User-Agent")?.let { headers["User-Agent"] = it }
        headers["Accept-Encoding"] = "identity"
        cached?.etag?.let { headers["If-None-Match"] = it }
        cached?.lastModified?.let { headers["If-Modified-Since"] = it }
        return headers
    }

    /**
     * Whitelist for headers returned to the WebView and persisted.
     * Set-Cookie (and Set-Cookie2) are stripped: never stored, never
     * handed to any account's profile.
     */
    private fun sanitizeResponseHeaders(
        headers: Map<String, List<String>>,
    ): Map<String, String> {
        val kept = LinkedHashMap<String, String>()
        for ((name, values) in headers) {
            val canonical = RESPONSE_HEADER_WHITELIST
                .firstOrNull { it.equals(name, ignoreCase = true) }
                ?: continue
            values.firstOrNull()?.let { kept[canonical] = it }
        }
        return kept
    }

    private fun cacheKey(request: StaticCacheRequest): String {
        // Accept / language / UA can change the bytes an origin returns
        // for one URL (image formats, font CSS), so they join the key.
        // They are identical across accounts in this app, so cross-
        // account hits still land; no account identifier is in the key.
        val material = buildString {
            append(request.url).append('\n')
            append(request.header("Accept") ?: "").append('\n')
            append(request.header("Accept-Language") ?: "").append('\n')
            append(request.header("User-Agent") ?: "")
        }
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(material.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    companion object {
        const val DEFAULT_MAX_BYTES: Long = 64L * 1024 * 1024
        const val CACHE_DIR_NAME = "shared-static"

        private val STATIC_EXTENSIONS = setOf(
            "js", "mjs", "css", "map",
            "png", "jpg", "jpeg", "gif", "webp", "svg", "ico", "avif",
            "bmp", "woff", "woff2", "ttf", "otf", "eot", "wasm",
        )

        private val AUTH_API_SEGMENTS = setOf(
            "api", "login", "logout", "oauth", "oauth2", "auth",
            "token", "session", "graphql", "signin", "sign-in",
        )

        private val SENSITIVE_QUERY_KEYS = setOf(
            "token", "access_token", "auth", "signature", "sig",
            "key", "api_key", "apikey", "password", "secret",
            "x-amz-signature", "x-goog-signature",
        )

        private val RESPONSE_HEADER_WHITELIST = listOf(
            "Content-Type", "ETag", "Last-Modified", "Cache-Control",
            "Expires", "Access-Control-Allow-Origin",
            "Access-Control-Allow-Credentials", "Timing-Allow-Origin",
            "Content-Language", "Vary",
        )

        fun isStaticContentType(contentType: String): Boolean {
            val type = contentType.substringBefore(';').trim()
                .lowercase(Locale.ROOT)
            return type == "text/css" ||
                type == "text/javascript" ||
                type == "application/javascript" ||
                type == "application/x-javascript" ||
                type == "application/wasm" ||
                type == "application/vnd.ms-fontobject" ||
                type.startsWith("image/") ||
                type.startsWith("font/") ||
                type.startsWith("application/font") ||
                type.startsWith("application/x-font")
        }

        /** Cache-Control directives: name -> value ("" for flags). */
        fun parseCacheControl(header: String?): Map<String, String> {
            if (header.isNullOrBlank()) return emptyMap()
            val directives = LinkedHashMap<String, String>()
            header.split(',').forEach { part ->
                val piece = part.trim()
                if (piece.isEmpty()) return@forEach
                val eq = piece.indexOf('=')
                if (eq < 0) {
                    directives[piece.lowercase(Locale.ROOT)] = ""
                } else {
                    directives[piece.substring(0, eq).trim()
                        .lowercase(Locale.ROOT)] =
                        piece.substring(eq + 1).trim().trim('"')
                }
            }
            return directives
        }

        fun charsetOf(contentType: String?): String? {
            if (contentType == null) return null
            return contentType.split(';').drop(1)
                .map { it.trim() }
                .firstOrNull { it.startsWith("charset=", ignoreCase = true) }
                ?.substringAfter('=')?.trim()?.trim('"')
                ?.takeIf { it.isNotEmpty() }
        }

        /** Human size for the settings row, e.g. `0 B`, `1.5 MB`. */
        fun formatSize(bytes: Long): String {
            if (bytes < 1024) return "$bytes B"
            val kb = bytes / 1024.0
            if (kb < 1024) return "%.1f KB".format(Locale.ROOT, kb)
            return "%.1f MB".format(Locale.ROOT, kb / 1024.0)
        }

        private fun maxAgeSeconds(
            cc: Map<String, String>,
            expiresHeader: String?,
            now: Long,
        ): Long {
            cc["max-age"]?.toLongOrNull()?.let { return it.coerceAtLeast(0) }
            if (!expiresHeader.isNullOrBlank()) {
                try {
                    val expires = ZonedDateTime.parse(
                        expiresHeader.trim(),
                        DateTimeFormatter.RFC_1123_DATE_TIME,
                    ).toInstant().toEpochMilli()
                    return ((expires - now) / 1000).coerceAtLeast(0)
                } catch (e: Exception) {
                    return 0
                }
            }
            return 0
        }
    }
}

/**
 * Android adapter: one process-wide [SharedStaticCache] under
 * `cacheDir/shared-static`, fed by a cookie-free [HttpURLConnection]
 * fetcher. Redirects are not followed (a 3xx returns null and the
 * WebView handles it in-profile), so a static URL can never bounce
 * this anonymous fetcher into an authenticated or off-host target.
 */
object SharedStaticWebCache {

    @Volatile
    private var instance: SharedStaticCache? = null

    fun get(context: Context): SharedStaticCache =
        instance ?: synchronized(this) {
            instance ?: SharedStaticCache(
                cacheDir = File(
                    context.applicationContext.cacheDir,
                    SharedStaticCache.CACHE_DIR_NAME,
                ),
                fetcher = HttpUrlConnectionFetcher,
            ).also { instance = it }
        }

    fun intercept(
        context: Context,
        request: WebResourceRequest,
    ): WebResourceResponse? {
        val url = request.url?.toString() ?: return null
        val result = get(context).intercept(
            StaticCacheRequest(
                url = url,
                method = request.method ?: "GET",
                headers = request.requestHeaders ?: emptyMap(),
                isForMainFrame = request.isForMainFrame,
            ),
        ) ?: return null
        return WebResourceResponse(
            result.mimeType,
            result.encoding,
            result.statusCode,
            "OK",
            result.headers,
            result.body.inputStream(),
        )
    }

    fun sizeBytes(context: Context): Long = get(context).sizeBytes()

    fun clear(context: Context) = get(context).clear()

    private object HttpUrlConnectionFetcher : StaticFetcher {
        private const val MAX_BODY_BYTES = 32 * 1024 * 1024

        override fun fetch(
            url: String,
            requestHeaders: Map<String, String>,
        ): StaticFetchResponse {
            val connection = URL(url).openConnection() as HttpURLConnection
            try {
                connection.requestMethod = "GET"
                connection.instanceFollowRedirects = false
                connection.connectTimeout = 10_000
                connection.readTimeout = 15_000
                connection.useCaches = false
                // Whitelist only; no Cookie / Authorization is ever set,
                // so no account session can leak into the shared cache.
                requestHeaders.forEach { (name, value) ->
                    connection.setRequestProperty(name, value)
                }
                val status = connection.responseCode
                val headers = connection.headerFields
                    .filterKeys { it != null }
                    .mapKeys { it.key!! }
                if (status != 200) {
                    return StaticFetchResponse(status, headers)
                }
                val body = connection.inputStream.use { input ->
                    val buffer = ByteArray(8192)
                    val out = java.io.ByteArrayOutputStream()
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        out.write(buffer, 0, read)
                        if (out.size() > MAX_BODY_BYTES) {
                            // Too large to share: fail the intercept so
                            // the WebView streams it in-profile instead.
                            return StaticFetchResponse(-1, headers)
                        }
                    }
                    out.toByteArray()
                }
                return StaticFetchResponse(status, headers, body)
            } finally {
                connection.disconnect()
            }
        }
    }
}
