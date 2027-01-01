package io.github.cfmulti.cf_multi.web

import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Pure JVM tests for the shared static-asset cache. The isolation
 * assertions are the point: the origin fetch never carries an
 * account's Cookie/Authorization, Set-Cookie is never stored or
 * returned, and HTML/API/auth traffic is never intercepted — so a
 * cross-account hit can only ever serve public static bytes.
 */
class SharedStaticCacheTest {

    private lateinit var dir: File
    private var now: Long = System.currentTimeMillis()
    private val fetchLog = mutableListOf<Pair<String, Map<String, String>>>()
    private var handler: (String, Map<String, String>) -> StaticFetchResponse =
        { _, _ -> staticOk() }

    private val fetcher = StaticFetcher { url, headers ->
        fetchLog.add(url to headers)
        handler(url, headers)
    }

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("shared-static-test").toFile()
        now = System.currentTimeMillis()
        fetchLog.clear()
        handler = { _, _ -> staticOk() }
    }

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    private fun cache(maxBytes: Long = SharedStaticCache.DEFAULT_MAX_BYTES) =
        SharedStaticCache(dir, fetcher, maxBytes) { now }

    private fun staticOk(
        body: String = "console.log(1)",
        contentType: String = "application/javascript",
        cacheControl: String = "public, max-age=3600",
        extraHeaders: Map<String, List<String>> = emptyMap(),
    ): StaticFetchResponse = StaticFetchResponse(
        statusCode = 200,
        headers = mapOf(
            "Content-Type" to listOf(contentType),
            "Cache-Control" to listOf(cacheControl),
            "ETag" to listOf("\"v1\""),
        ) + extraHeaders,
        body = body.toByteArray(),
    )

    private fun req(
        url: String,
        headers: Map<String, String> = emptyMap(),
        method: String = "GET",
        mainFrame: Boolean = false,
    ) = StaticCacheRequest(url, method, headers, mainFrame)

    @Test
    fun `static asset fetched once then served from cache`() {
        val cache = cache()
        val url = "https://dash.cloudflare.com/assets/app.js"
        val first = cache.intercept(req(url))!!
        assertFalse(first.fromCache)
        assertEquals("console.log(1)", String(first.body))
        val second = cache.intercept(req(url))!!
        assertTrue(second.fromCache)
        assertEquals("console.log(1)", String(second.body))
        assertEquals(1, fetchLog.size)
    }

    @Test
    fun `html api auth and dynamic requests are never intercepted`() {
        val cache = cache()
        val refused = listOf(
            req("https://dash.cloudflare.com/login", mainFrame = true),
            req("https://dash.cloudflare.com/assets/app.js",
                mainFrame = true),
            req("https://dash.cloudflare.com/assets/app.js",
                method = "POST"),
            req("https://dash.cloudflare.com/index.html"),
            req("https://dash.cloudflare.com/api/v4/user"),
            req("https://dash.cloudflare.com/api/assets/app.js"),
            req("https://dash.cloudflare.com/login/app.js"),
            req("https://dash.cloudflare.com/oauth/callback.css"),
            req("https://dash.cloudflare.com/assets/app.js?token=abc"),
            req("https://dash.cloudflare.com/assets/app.js",
                headers = mapOf("Authorization" to "Bearer secret")),
            req("https://dash.cloudflare.com/assets/app.png",
                headers = mapOf("Range" to "bytes=0-99")),
            req("http://dash.cloudflare.com/assets/app.js"),
            req("https://localhost/assets/app.js"),
            req("https://192.168.1.1/assets/app.js"),
            req("https://dash.cloudflare.com/assets/data.json"),
        )
        refused.forEach { assertNull(it.url, cache.intercept(it)) }
        assertEquals(0, fetchLog.size)
    }

    @Test
    fun `non-static content type is not stored nor served`() {
        handler = { _, _ ->
            staticOk(body = "<html>login</html>",
                contentType = "text/html; charset=utf-8")
        }
        val cache = cache()
        val url = "https://dash.cloudflare.com/assets/app.js"
        assertNull(cache.intercept(req(url)))
        assertNull(cache.intercept(req(url)))
        assertEquals(2, fetchLog.size)
        assertEquals(0, cache.sizeBytes())
    }

    @Test
    fun `no-store private and no-cache responses are not stored`() {
        for (directive in listOf("no-store", "private, max-age=3600",
            "no-cache, max-age=3600")) {
            fetchLog.clear()
            handler = { _, _ -> staticOk(cacheControl = directive) }
            val cache = cache()
            val url = "https://dash.cloudflare.com/assets/app.js"
            val first = cache.intercept(req(url))!!
            assertFalse(directive, first.fromCache)
            val second = cache.intercept(req(url))!!
            assertFalse(directive, second.fromCache)
            assertEquals(directive, 2, fetchLog.size)
            cache.clear()
        }
    }

    @Test
    fun `cross-account hit carries no cookie either way`() {
        val cache = cache()
        val url = "https://dash.cloudflare.com/assets/app.css"
        handler = { _, _ ->
            staticOk(contentType = "text/css", body = "body{}",
                extraHeaders = mapOf(
                    "Set-Cookie" to listOf("session=origin-set; Path=/")))
        }
        // Account A loads it (its WebView request may carry cookies).
        val a = cache.intercept(req(url, headers = mapOf(
            "Cookie" to "cf_session=account-a-secret",
            "Accept" to "text/css",
        )))!!
        assertFalse(a.fromCache)
        // The origin fetch carried no credential of any account.
        val sent = fetchLog.single().second
        assertTrue(sent.keys.none {
            it.equals("Cookie", true) || it.equals("Authorization", true)
        })
        // Set-Cookie is stripped from what the profile receives.
        assertTrue(a.headers.keys.none {
            it.equals("Set-Cookie", true)
        })
        // Account B hits the same entry: no new fetch, no cookie.
        val b = cache.intercept(req(url, headers = mapOf(
            "Cookie" to "cf_session=account-b-secret",
            "Accept" to "text/css",
        )))!!
        assertTrue(b.fromCache)
        assertEquals(1, fetchLog.size)
        assertTrue(b.headers.keys.none {
            it.equals("Set-Cookie", true)
        })
        // Nothing credential-shaped ever reached disk.
        val onDisk = dir.walkTopDown().filter { it.isFile }
            .joinToString("") { it.readText(Charsets.UTF_8) }
        assertFalse(onDisk.contains("account-a-secret"))
        assertFalse(onDisk.contains("account-b-secret"))
        assertFalse(onDisk.contains("origin-set"))
    }

    @Test
    fun `expired entry revalidates with etag and 304 reuses body`() {
        var calls = 0
        handler = { _, headers ->
            calls++
            if (headers["If-None-Match"] == "\"v1\"") {
                StaticFetchResponse(304, mapOf(
                    "Cache-Control" to listOf("public, max-age=3600"),
                    "ETag" to listOf("\"v1\""),
                ))
            } else {
                staticOk(cacheControl = "public, max-age=60")
            }
        }
        val cache = cache()
        val url = "https://dash.cloudflare.com/assets/app.js"
        assertFalse(cache.intercept(req(url))!!.fromCache)
        now += 61_000
        val revalidated = cache.intercept(req(url))!!
        assertTrue(revalidated.fromCache)
        assertEquals("console.log(1)", String(revalidated.body))
        assertEquals(2, calls)
        // Fresh again after 304: no third fetch.
        assertTrue(cache.intercept(req(url))!!.fromCache)
        assertEquals(2, calls)
    }

    @Test
    fun `request no-cache forces revalidation of a fresh entry`() {
        val cache = cache()
        val url = "https://dash.cloudflare.com/assets/app.js"
        cache.intercept(req(url))
        handler = { _, headers ->
            assertEquals("\"v1\"", headers["If-None-Match"])
            StaticFetchResponse(304, mapOf(
                "Cache-Control" to listOf("public, max-age=3600")))
        }
        val result = cache.intercept(req(url,
            headers = mapOf("Cache-Control" to "no-cache")))!!
        assertTrue(result.fromCache)
        assertEquals(2, fetchLog.size)
    }

    @Test
    fun `lru evicts least recently used over the cap`() {
        val body = "x".repeat(100)
        handler = { _, _ -> staticOk(body = body) }
        val cache = cache(maxBytes = 700)
        val a = "https://dash.cloudflare.com/assets/a.js"
        val b = "https://dash.cloudflare.com/assets/b.js"
        val c = "https://dash.cloudflare.com/assets/c.js"
        cache.intercept(req(a))
        now += 1_000
        cache.intercept(req(b))
        now += 1_000
        // Touch A so B becomes least recently used.
        assertTrue(cache.intercept(req(a))!!.fromCache)
        now += 1_000
        cache.intercept(req(c))
        assertTrue(cache.sizeBytes() <= 700)
        fetchLog.clear()
        assertTrue(cache.intercept(req(a))!!.fromCache)
        assertFalse(cache.intercept(req(b))!!.fromCache)
    }

    @Test
    fun `oversized and vary-cookie responses are not stored`() {
        val cache = cache(maxBytes = 10)
        val url = "https://dash.cloudflare.com/assets/app.js"
        assertFalse(cache.intercept(req(url))!!.fromCache)
        assertFalse(cache.intercept(req(url))!!.fromCache)
        assertEquals(2, fetchLog.size)

        fetchLog.clear()
        handler = { _, _ ->
            staticOk(extraHeaders = mapOf("Vary" to listOf("Cookie")))
        }
        val cache2 = cache()
        cache2.intercept(req(url))
        assertFalse(cache2.intercept(req(url))!!.fromCache)
        assertEquals(2, fetchLog.size)
    }

    @Test
    fun `redirect and fetch failure fall back to the webview`() {
        val cache = cache()
        val url = "https://dash.cloudflare.com/assets/app.js"
        handler = { _, _ -> StaticFetchResponse(302, mapOf(
            "Location" to listOf("https://elsewhere.example/app.js"))) }
        assertNull(cache.intercept(req(url)))
        handler = { _, _ -> throw RuntimeException("network down") }
        assertNull(cache.intercept(req(url)))
    }

    @Test
    fun `clear empties the cache and size formatting is stable`() {
        val cache = cache()
        cache.intercept(req("https://dash.cloudflare.com/assets/app.js"))
        assertTrue(cache.sizeBytes() > 0)
        cache.clear()
        assertEquals(0, cache.sizeBytes())
        assertEquals("0 B", SharedStaticCache.formatSize(0))
        assertEquals("512 B", SharedStaticCache.formatSize(512))
        assertEquals("1.5 KB", SharedStaticCache.formatSize(1536))
        assertEquals("1.5 MB",
            SharedStaticCache.formatSize(1536L * 1024))
    }
}
