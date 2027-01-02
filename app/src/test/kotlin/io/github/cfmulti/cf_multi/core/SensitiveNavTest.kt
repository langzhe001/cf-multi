package io.github.cfmulti.cf_multi.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure JVM tests for the sensitive-operation second confirmation
 * (URL layer): default pattern coverage, exact-host rule, spoof /
 * query / encoding tricks, pattern validation caps, settings
 * persistence shape, and the one-shot allow gate.
 */
class SensitiveNavTest {

    private fun matched(url: String): String? =
        SensitiveNavPolicy.matchedPattern(
            url, SensitiveNavPolicy.DEFAULT_PATTERNS)

    @Test
    fun `default patterns cover the high-risk areas`() {
        val sensitive = listOf(
            // Profile API tokens / authentication.
            "https://dash.cloudflare.com/profile/api-tokens",
            "https://dash.cloudflare.com/profile/api-tokens/create",
            "https://dash.cloudflare.com/profile/authentication",
            // Account members / roles / billing / tokens / settings.
            "https://dash.cloudflare.com/acct123/manage-account/members",
            "https://dash.cloudflare.com/acct123/members",
            "https://dash.cloudflare.com/acct123/roles",
            "https://dash.cloudflare.com/acct123/billing/subscriptions",
            "https://dash.cloudflare.com/acct123/api-tokens",
            "https://dash.cloudflare.com/acct123/account/settings",
            "https://dash.cloudflare.com/acct123/settings",
            // Zone settings / advanced / dns / security / ssl-tls.
            "https://dash.cloudflare.com/acct123/example.com/settings",
            "https://dash.cloudflare.com/acct123/example.com/settings/advanced",
            "https://dash.cloudflare.com/acct123/example.com/dns",
            "https://dash.cloudflare.com/acct123/example.com/dns/records",
            "https://dash.cloudflare.com/acct123/example.com/security/firewall",
            "https://dash.cloudflare.com/acct123/example.com/firewall/rules",
            "https://dash.cloudflare.com/acct123/example.com/ssl-tls/edge-certificates",
            // Workers settings / delete at nesting depth.
            "https://dash.cloudflare.com/acct123/workers/services/view/my-worker/production/settings",
            "https://dash.cloudflare.com/acct123/workers/services/view/my-worker/production/settings/delete",
            "https://dash.cloudflare.com/acct123/workers-and-pages/view/my-worker/settings",
            // KV / D1 / R2 settings / delete.
            "https://dash.cloudflare.com/acct123/workers/kv/namespaces/ns1/settings",
            "https://dash.cloudflare.com/acct123/d1/databases/db1/settings",
            "https://dash.cloudflare.com/acct123/d1/databases/db1/delete",
            "https://dash.cloudflare.com/acct123/r2/default/buckets/b1/settings",
            "https://dash.cloudflare.com/acct123/r2/default/buckets/b1/delete",
        )
        sensitive.forEach { url ->
            assertNotNull(url, matched(url))
        }
    }

    @Test
    fun `ordinary dashboard pages do not match`() {
        val ordinary = listOf(
            "https://dash.cloudflare.com/",
            "https://dash.cloudflare.com/login",
            "https://dash.cloudflare.com/acct123",
            "https://dash.cloudflare.com/acct123/home",
            "https://dash.cloudflare.com/acct123/example.com",
            "https://dash.cloudflare.com/acct123/example.com/analytics",
            "https://dash.cloudflare.com/acct123/workers/overview",
            "https://dash.cloudflare.com/acct123/workers/kv",
            "https://dash.cloudflare.com/acct123/d1/overview",
            "https://dash.cloudflare.com/acct123/r2/overview",
            "https://dash.cloudflare.com/profile",
        )
        ordinary.forEach { url ->
            assertNull(url, matched(url))
        }
    }

    @Test
    fun `only exact https dashboard host can match`() {
        val path = "/profile/api-tokens"
        assertNull(matched("http://dash.cloudflare.com$path"))
        assertNull(matched("https://dash.cloudflare.com.evil.com$path"))
        assertNull(matched("https://evil-dash.cloudflare.com$path"))
        assertNull(matched("https://www.cloudflare.com$path"))
        assertNull(matched("https://cloudflare.com$path"))
        assertNull(matched("https://dash.cloudflare.com.$path"))
        assertNull(matched("https://dash.cloudflare.com:8443$path"))
        assertNull(matched("https://user@dash.cloudflare.com$path"))
        // userInfo trick: real host is evil.com.
        assertNull(matched("https://dash.cloudflare.com@evil.com$path"))
        assertNull(matched("javascript:alert(1)"))
        assertNull(matched("about:blank"))
        // Explicit default port and uppercase host are the same origin.
        assertNotNull(matched("https://dash.cloudflare.com:443$path"))
        assertNotNull(matched("https://DASH.Cloudflare.COM$path"))
    }

    @Test
    fun `query and fragment tricks never match`() {
        assertNull(matched(
            "https://dash.cloudflare.com/login?next=/profile/api-tokens"))
        assertNull(matched(
            "https://dash.cloudflare.com/acct123/home#/profile/api-tokens"))
        assertNull(matched(
            "https://dash.cloudflare.com/acct123/home?x=billing"))
        // A real sensitive path still matches with a query attached.
        assertNotNull(matched(
            "https://dash.cloudflare.com/profile/api-tokens?name=x"))
    }

    @Test
    fun `encoded and dot segment tricks cannot slip past`() {
        // Percent-encoded literal segment.
        assertNotNull(matched(
            "https://dash.cloudflare.com/acct123/%73ettings"))
        // Double-encoded literal segment.
        assertNotNull(matched(
            "https://dash.cloudflare.com/acct123/%2573ettings"))
        // Encoded slash splitting into the sensitive segment.
        assertNotNull(matched(
            "https://dash.cloudflare.com/acct123%2Fsettings"))
        // Dot-segment resolution, as the browser would load it.
        assertNotNull(matched(
            "https://dash.cloudflare.com/acct123/home/../settings"))
        assertNotNull(matched(
            "https://dash.cloudflare.com/acct123/%2e%2e/acct123/settings"))
        // Case-insensitive literal segments.
        assertNotNull(matched(
            "https://dash.cloudflare.com/acct123/Members"))
        // Trailing slash is the same page.
        assertNotNull(matched(
            "https://dash.cloudflare.com/profile/api-tokens/"))
    }

    @Test
    fun `wildcard semantics are whole-path`() {
        val patterns = listOf("/*/billing/**", "/*/workers/**/settings/**")
        fun m(url: String) =
            SensitiveNavPolicy.matchedPattern(url, patterns)
        assertNotNull(m("https://dash.cloudflare.com/a/billing"))
        assertNotNull(m("https://dash.cloudflare.com/a/billing/x/y"))
        // * is exactly one segment.
        assertNull(m("https://dash.cloudflare.com/billing"))
        assertNull(m("https://dash.cloudflare.com/a/b/billing"))
        // ** is zero or more segments, anywhere.
        assertNotNull(m("https://dash.cloudflare.com/a/workers/settings"))
        assertNotNull(m(
            "https://dash.cloudflare.com/a/workers/x/y/settings/z"))
        // Whole-path: a suffix alone does not match.
        assertNull(m("https://dash.cloudflare.com/a/workers/x/settings2"))
    }

    @Test
    fun `pattern validation rejects unsafe shapes`() {
        val invalid = listOf(
            "", "   ", "billing/**", "/", "//billing/**",
            "/*/billing//**", "/*/bill*/**", "/*/*/..",
            "/*/billing/**?x=1", "/*/billing/**#frag",
            "/*/billing/%73ettings", "/*/billing\\**",
            "/*/billing/**/**/**", // more than 2 glob segments
            "/[a-z]+/**", "/(a|b)/**", "/a b/**", "/a\tb/**",
            "/" + "a".repeat(201),
            "/" + List(17) { "a" }.joinToString("/"),
        )
        invalid.forEach { raw ->
            assertNull(raw, SensitiveNavPolicy.normalizePattern(raw))
            assertNotNull(raw, SensitiveNavPolicy.patternError(raw))
        }
        assertEquals("/*/billing/**",
            SensitiveNavPolicy.normalizePattern(" /*/Billing/** "))
        assertEquals("/*/billing",
            SensitiveNavPolicy.normalizePattern("/*/billing/"))
        assertNull(SensitiveNavPolicy.patternError("/*/billing/**"))
    }

    @Test
    fun `pattern list sanitization caps and dedupes`() {
        val many = (1..150).map { "/zone$it/**" } +
            listOf("not-a-pattern", "/zone1/**", 42, null)
        val sanitized = SensitiveNavPolicy.sanitizePatterns(many)
        assertEquals(SensitiveNavPolicy.MAX_PATTERNS, sanitized.size)
        assertEquals(sanitized.size, sanitized.toSet().size)
        assertTrue(SensitiveNavPolicy.sanitizePatterns(null).isEmpty())
        assertTrue(SensitiveNavPolicy.sanitizePatterns(
            listOf("junk")).isEmpty())
        // Every shipped default is itself valid.
        SensitiveNavPolicy.DEFAULT_PATTERNS.forEach { pattern ->
            assertEquals(pattern,
                SensitiveNavPolicy.normalizePattern(pattern))
        }
        assertTrue(SensitiveNavPolicy.DEFAULT_PATTERNS.size <=
            SensitiveNavPolicy.MAX_PATTERNS)
    }

    @Test
    fun `config disabled or empty patterns never match`() {
        val url = "https://dash.cloudflare.com/profile/api-tokens"
        assertNotNull(SensitiveNavConfig().matchedPattern(url))
        assertTrue(SensitiveNavConfig().enabled)
        assertFalse(SensitiveNavConfig().pageLayerInjectionEnabled)
        assertNull(SensitiveNavConfig(enabled = false)
            .matchedPattern(url))
        assertNull(SensitiveNavConfig(patterns = emptyList())
            .matchedPattern(url))
    }

    @Test
    fun `settings defaults round trip and sanitize`() {
        // Old payload without the appended keys: enabled + defaults.
        val old = CfSettings.fromJson(mapOf(
            "dashboardUrl" to "https://dash.cloudflare.com/",
            "userAgentOverride" to "",
            "themeModeIndex" to 0L,
        ))
        assertTrue(old.sensitiveNavConfirmEnabled)
        assertNull(old.sensitiveNavPatterns)
        assertEquals(SensitiveNavPolicy.DEFAULT_PATTERNS,
            old.effectiveSensitiveNavPatterns)
        assertFalse(old.sensitivePageLayerInjectionEnabled)

        // Customized list round-trips; invalid entries dropped.
        val custom = CfSettings(
            sensitiveNavConfirmEnabled = false,
            sensitiveNavPatterns = listOf("/*/billing/**", "junk"),
        )
        val restored = CfSettings.fromJson(custom.toJson())
        assertFalse(restored.sensitiveNavConfirmEnabled)
        assertEquals(listOf("/*/billing/**"),
            restored.sensitiveNavPatterns)

        // Cleared-all is distinct from never-customized.
        val cleared = CfSettings.fromJson(
            CfSettings(sensitiveNavPatterns = emptyList()).toJson())
        assertEquals(emptyList<String>(), cleared.sensitiveNavPatterns)
        assertTrue(cleared.effectiveSensitiveNavPatterns.isEmpty())

        // A stored page-layer true is forced off: no injection exists.
        val forced = CfSettings.fromJson(mapOf(
            "sensitivePageLayerInjectionEnabled" to true,
        ))
        assertFalse(forced.sensitivePageLayerInjectionEnabled)
        assertFalse(forced.sensitiveNavConfig()
            .pageLayerInjectionEnabled)
    }

    @Test
    fun `one-shot gate allows exactly once for account and url`() {
        val gate = SensitiveNavOneShotGate(ttlMillis = 1_000)
        val url = "https://dash.cloudflare.com/profile/api-tokens"
        assertFalse(gate.consume("a", url, 0))
        gate.grant("a", url, 0)
        // Wrong account / wrong URL do not consume.
        assertFalse(gate.consume("b", url, 10))
        assertFalse(gate.consume("a", "$url/create", 10))
        // The confirmed navigation proceeds exactly once.
        assertTrue(gate.consume("a", url, 20))
        assertFalse(gate.consume("a", url, 30))
        // Expired tokens never allow.
        gate.grant("a", url, 0)
        assertFalse(gate.consume("a", url, 1_001))
        // A new grant replaces the old one for the account.
        gate.grant("a", url, 0)
        gate.grant("a", "$url/create", 0)
        assertFalse(gate.consume("a", url, 10))
        assertTrue(gate.consume("a", "$url/create", 10))
        // Revoke / clear drop pending tokens.
        gate.grant("a", url, 0)
        gate.revoke("a")
        assertFalse(gate.consume("a", url, 10))
        gate.grant("a", url, 0)
        gate.clear()
        assertFalse(gate.consume("a", url, 10))
    }
}
