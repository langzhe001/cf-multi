package io.github.cfmulti.cf_multi.importing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Port of Flutter test/core_test.dart cookie-import checks. */
class ImportCookieTest {
    private val nowMs = 1_800_000_000_000L // fixed
    private val futureSec = nowMs / 1000 + 30L * 24 * 3600
    private val pastSec = nowMs / 1000 - 24L * 3600

    @Test
    fun jsonDomainBindingDedupeExpiryRedaction() {
        val result = CookieImport.parseJson(
            """
            [
              {"name":"cf_clearance","value":"SECRETVALUE1","domain":".dash.cloudflare.com",
               "path":"/","secure":true,"httpOnly":true,"expirationDate":$futureSec},
              {"name":"evil","value":"SECRETVALUE2","domain":"example.com","path":"/"},
              {"name":"lookalike","value":"SECRETVALUE3","domain":"cloudflare.com.evil.com","path":"/"},
              {"name":"old","value":"SECRETVALUE4","domain":"cloudflare.com","path":"/",
               "expirationDate":$pastSec},
              {"name":"cf_clearance","value":"SECRETVALUE5","domain":"dash.cloudflare.com",
               "path":"/","secure":true,"httpOnly":true,"expirationDate":$futureSec}
            ]
            """.trimIndent(),
            nowMs,
        )
        assertEquals(1, result.accepted.size)
        assertEquals("SECRETVALUE5", result.accepted.single().value)
        assertEquals(1, result.duplicatesRemoved)
        assertEquals(2, result.rejected.size)
        assertTrue(result.rejected.all { it.reason.contains("not bound") })
        assertEquals(1, result.expired.size)
        assertFalse(result.summary().contains("SECRETVALUE"))
        assertTrue(result.summary().contains("cf_clearance@dash.cloudflare.com"))
        assertFalse(result.accepted.single().toString().contains("SECRETVALUE"))
    }

    @Test
    fun jsonMalformedAndWrapperShape() {
        assertEquals(1, CookieImport.parseJson("not json", nowMs).rejected.size)
        assertEquals(
            1,
            CookieImport.parseJson(
                """{"cookies":[{"name":"a","value":"v","domain":"cloudflare.com"}]}""",
                nowMs,
            ).accepted.size,
        )
        // Millisecond expirationDate tolerated.
        val ms = CookieImport.parseJson(
            """[{"name":"a","value":"v","domain":"cloudflare.com","expirationDate":${futureSec * 1000}}]""",
            nowMs,
        )
        assertEquals(futureSec * 1000, ms.accepted.single().expiresAtMs)
    }

    @Test
    fun netscapeHttpOnlySessionAndRejections() {
        val netscape = listOf(
            "# Netscape HTTP Cookie File",
            "#HttpOnly_.cloudflare.com\tTRUE\t/\tTRUE\t$futureSec\t__cf_bm\tSECRETBM",
            "dash.cloudflare.com\tFALSE\t/\tTRUE\t0\tsession_cookie\tSECRETSESS",
            "example.com\tFALSE\t/\tFALSE\t0\tbad\tSECRETBAD",
            "cloudflare.com\tTRUE\t/\tTRUE\t$pastSec\tstale\tSECRETSTALE",
            "broken-line-without-tabs",
        ).joinToString("\n")
        val result = CookieImport.parseNetscape(netscape, nowMs)
        assertEquals(2, result.accepted.size)
        assertTrue(result.accepted.first().httpOnly)
        assertNull(result.accepted.last().expiresAtMs)
        assertEquals(2, result.rejected.size)
        assertEquals(1, result.expired.size)
        assertFalse(result.summary().contains("SECRET"))
    }

    @Test
    fun headerDefaultDomainAttributesSkipped() {
        val result = CookieImport.parseHeader(
            "Cookie: cf_clearance=SECRETHDR; __cf_bm=SECRETBM2; Path=/; Secure",
            nowMs = nowMs,
        )
        assertEquals(2, result.accepted.size)
        assertEquals("dash.cloudflare.com", result.accepted.first().domain)
        assertEquals("cf_clearance=SECRETHDR", result.accepted.first().toHeaderPair())

        val bad = CookieImport.parseHeader("a=b", domain = "example.com", nowMs = nowMs)
        assertEquals(0, bad.accepted.size)
        assertEquals(1, bad.rejected.size)
    }

    @Test
    fun domainBindingLookalikes() {
        assertTrue(CookieImport.isAllowedDomain(".dash.cloudflare.com"))
        assertTrue(CookieImport.isAllowedDomain("cloudflare.com"))
        assertFalse(CookieImport.isAllowedDomain("evilcloudflare.com"))
        assertFalse(CookieImport.isAllowedDomain("cloudflare.com.evil.com"))
    }

    @Test
    fun illegalNameValuePathRejected() {
        val result = CookieImport.parseJson(
            """[
              {"name":"bad name","value":"v","domain":"cloudflare.com"},
              {"name":"ok","value":"has space","domain":"cloudflare.com"},
              {"name":"ok2","value":"","domain":"cloudflare.com"},
              {"name":"ok3","value":"v","domain":"cloudflare.com","path":"/a b"}
            ]""",
            nowMs,
        )
        assertEquals(0, result.accepted.size)
        assertEquals(4, result.rejected.size)
    }

    @Test
    fun detectFormats() {
        assertEquals(CookieFormat.AUTO, detectCookieFormat(""))
        assertEquals(CookieFormat.JSON, detectCookieFormat("""[{"name":"a"}]"""))
        assertEquals(
            CookieFormat.NETSCAPE,
            detectCookieFormat("cloudflare.com\tTRUE\t/\tTRUE\t0\ta\tb"),
        )
        assertEquals(
            CookieFormat.NETSCAPE,
            detectCookieFormat("#HttpOnly_.cloudflare.com\tTRUE\t/\tTRUE\t0\ta\tb"),
        )
        assertEquals(CookieFormat.HEADER, detectCookieFormat("a=b; c=d"))
        assertEquals(CookieFormat.AUTO, detectCookieFormat("no equals here"))
    }
}
