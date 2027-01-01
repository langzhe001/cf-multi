package io.github.cfmulti.cf_multi.web

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure JVM tests for profile naming, the fail-closed creation gate, and
 * cookie-import header building (shard C). Profile naming must stay
 * byte-identical to the Flutter CfWebViewPlugin so install-over
 * upgrades reuse existing per-account WebView profiles.
 */
class WebProfileTest {

    @Test
    fun `profile name is cf plus utf8 hex identical to source plugin`() {
        // "a" = 0x61, "acct-1" hex computed independently.
        assertEquals("cf-61", WebProfile.profileName("a"))
        assertEquals("cf-616363742d31", WebProfile.profileName("acct-1"))
        // Multi-byte UTF-8: 中 = e4 b8 ad.
        assertEquals("cf-e4b8ad", WebProfile.profileName("中"))
        assertEquals("cf-", WebProfile.profileName(""))
    }

    @Test
    fun `profile names are injective across tricky ids`() {
        // A lossy sanitize would collide these into one shared profile.
        val ids = listOf("a/b", "a_b", "a b", "a%2Fb", "A", "a", "acct-1", "acct_1")
        val names = ids.map { WebProfile.profileName(it) }
        assertEquals(ids.size, names.toSet().size)
        assertNotEquals(
            WebProfile.profileName("a/b"),
            WebProfile.profileName("a_b"),
        )
    }

    @Test
    fun `creation gate fails closed without multi profile`() {
        assertTrue(WebProfile.canCreateProfileWebView(true, "acct-1"))
        // Unsupported device: never create (no shared-profile fallback).
        assertFalse(WebProfile.canCreateProfileWebView(false, "acct-1"))
        // Blank id would key accounts to one profile: never create.
        assertFalse(WebProfile.canCreateProfileWebView(true, ""))
        assertFalse(WebProfile.canCreateProfileWebView(true, "   "))
        assertFalse(WebProfile.canCreateProfileWebView(true, null))
        assertFalse(WebProfile.canCreateProfileWebView(false, null))
    }

    @Test
    fun `pending delete prefs constants match source plugin`() {
        assertEquals("cf-multi.pendingProfileDeletes", WebProfile.PENDING_PREFS)
        assertEquals("profileNames", WebProfile.PENDING_KEY)
    }

    @Test
    fun `cookie header binds domain and forces secure`() {
        val header = WebProfile.buildImportCookieHeader(
            ImportCookie(
                name = "session",
                value = "abc123",
                domain = ".dash.cloudflare.com",
                path = "/",
                httpOnly = true,
            ),
        )
        assertEquals(
            "session=abc123; Domain=dash.cloudflare.com; Path=/; Secure; HttpOnly",
            header,
        )
        assertEquals(
            "https://dash.cloudflare.com/",
            WebProfile.importCookieUrl(
                ImportCookie("n", "v", ".Dash.Cloudflare.com"),
            ),
        )
    }

    @Test
    fun `cookie header preserves expiry as http date`() {
        val header = WebProfile.buildImportCookieHeader(
            ImportCookie(
                name = "n",
                value = "v",
                domain = "cloudflare.com",
                expiresAtMs = 0L,
            ),
        )
        assertEquals(
            "n=v; Domain=cloudflare.com; Path=/; Secure; " +
                "Expires=Thu, 01 Jan 1970 00:00:00 GMT",
            header,
        )
    }

    @Test
    fun `cookie import rejects foreign domains`() {
        assertNull(
            WebProfile.buildImportCookieHeader(
                ImportCookie("n", "v", "evil.com"),
            ),
        )
        assertNull(
            WebProfile.buildImportCookieHeader(
                ImportCookie("n", "v", "cloudflare.com.evil.com"),
            ),
        )
        assertNull(
            WebProfile.buildImportCookieHeader(
                ImportCookie("n", "v", "evilcloudflare.com"),
            ),
        )
        assertNull(
            WebProfile.buildImportCookieHeader(
                ImportCookie("n", "v", ""),
            ),
        )
    }

    @Test
    fun `cookie import rejects header injection`() {
        val domain = "dash.cloudflare.com"
        assertNull(
            WebProfile.buildImportCookieHeader(
                ImportCookie("n; Domain=evil.com", "v", domain),
            ),
        )
        assertNull(
            WebProfile.buildImportCookieHeader(
                ImportCookie("n=v", "v", domain),
            ),
        )
        assertNull(
            WebProfile.buildImportCookieHeader(
                ImportCookie("n", "v; Secure", domain),
            ),
        )
        assertNull(
            WebProfile.buildImportCookieHeader(
                ImportCookie("n", "v\r\nSet-Cookie: x=y", domain),
            ),
        )
        assertNull(
            WebProfile.buildImportCookieHeader(
                ImportCookie("n", "v", domain, path = "/; Domain=evil.com"),
            ),
        )
        assertNull(
            WebProfile.buildImportCookieHeader(
                ImportCookie("", "v", domain),
            ),
        )
    }
}
