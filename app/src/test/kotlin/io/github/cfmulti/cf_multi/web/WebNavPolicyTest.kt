package io.github.cfmulti.cf_multi.web

import io.github.cfmulti.cf_multi.core.LoginState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure JVM tests for the dashboard navigation allowlist, address-bar
 * normalization, and honest login-state probe (shard C). No Robolectric
 * needed: WebNavPolicy has no Android imports.
 */
class WebNavPolicyTest {

    @Test
    fun `dashboard allowlist accepts cloudflare https hosts`() {
        assertTrue(WebNavPolicy.isAllowedDashboardUrl("https://dash.cloudflare.com/"))
        assertTrue(WebNavPolicy.isAllowedDashboardUrl("https://cloudflare.com/"))
        assertTrue(
            WebNavPolicy.isAllowedDashboardUrl(
                "https://api.cloudflare.com/client/v4/user",
            ),
        )
        assertTrue(WebNavPolicy.isAllowedDashboardUrl("https://DASH.Cloudflare.COM/"))
    }

    @Test
    fun `dashboard allowlist rejects lookalikes and non-https`() {
        assertFalse(
            WebNavPolicy.isAllowedDashboardUrl("https://dash.cloudflare.com.evil.com/"),
        )
        assertFalse(WebNavPolicy.isAllowedDashboardUrl("https://evilcloudflare.com/"))
        assertFalse(WebNavPolicy.isAllowedDashboardUrl("https://not-cloudflare.com/"))
        assertFalse(WebNavPolicy.isAllowedDashboardUrl("http://dash.cloudflare.com/"))
        assertFalse(
            WebNavPolicy.isAllowedDashboardUrl(
                "https://dash.cloudflare.com@evil.com/",
            ),
        )
        assertFalse(WebNavPolicy.isAllowedDashboardUrl("https://evil.com/"))
        assertFalse(WebNavPolicy.isAllowedDashboardUrl(""))
        assertFalse(WebNavPolicy.isAllowedDashboardUrl(null))
        assertFalse(WebNavPolicy.isAllowedDashboardUrl("not a url"))
    }

    @Test
    fun `user configured hosts extend the allowlist`() {
        val extra = setOf("example.com", ".corp.example.org")
        assertTrue(
            WebNavPolicy.isAllowedDashboardUrl("https://example.com/", extra),
        )
        assertTrue(
            WebNavPolicy.isAllowedDashboardUrl("https://sso.example.com/", extra),
        )
        assertTrue(
            WebNavPolicy.isAllowedDashboardUrl("https://id.corp.example.org/", extra),
        )
        assertFalse(
            WebNavPolicy.isAllowedDashboardUrl("https://example.com.evil.com/", extra),
        )
        assertFalse(
            WebNavPolicy.isAllowedDashboardUrl("http://example.com/", extra),
        )
    }

    @Test
    fun `sanitize falls back to default dashboard`() {
        assertEquals(
            WebNavPolicy.DEFAULT_DASHBOARD_URL,
            WebNavPolicy.sanitizeDashboardUrl("https://evil.com/"),
        )
        assertEquals(
            WebNavPolicy.DEFAULT_DASHBOARD_URL,
            WebNavPolicy.sanitizeDashboardUrl(null),
        )
        assertEquals(
            "https://dash.cloudflare.com/login",
            WebNavPolicy.sanitizeDashboardUrl("https://dash.cloudflare.com/login"),
        )
    }

    @Test
    fun `in-view navigation keeps https and blocks other schemes`() {
        // Cloudflare, configured, and off-host SSO https all stay in-view
        // (CfWebViewPlugin.shouldOverrideUrlLoading parity).
        assertFalse(WebNavPolicy.shouldBlockNavigation("https://dash.cloudflare.com/"))
        assertFalse(
            WebNavPolicy.shouldBlockNavigation("https://accounts.google.com/signin"),
        )
        assertFalse(WebNavPolicy.shouldBlockNavigation("about:blank"))
        assertTrue(WebNavPolicy.shouldBlockNavigation("http://dash.cloudflare.com/"))
        assertTrue(WebNavPolicy.shouldBlockNavigation("intent://scan/#Intent;end"))
        assertTrue(WebNavPolicy.shouldBlockNavigation("tel:+123"))
        assertTrue(WebNavPolicy.shouldBlockNavigation("file:///etc/passwd"))
        assertTrue(WebNavPolicy.shouldBlockNavigation("javascript:alert(1)"))
        assertTrue(WebNavPolicy.shouldBlockNavigation(null))
        assertTrue(WebNavPolicy.shouldBlockNavigation(""))
    }

    @Test
    fun `address input normalization matches dashboard page`() {
        assertEquals(
            "https://dash.cloudflare.com/",
            WebNavPolicy.normalizeAddressInput("dash.cloudflare.com/"),
        )
        assertEquals(
            "https://dash.cloudflare.com/login",
            WebNavPolicy.normalizeAddressInput("  https://dash.cloudflare.com/login "),
        )
        assertNull(WebNavPolicy.normalizeAddressInput(""))
        assertNull(WebNavPolicy.normalizeAddressInput("   "))
        assertNull(WebNavPolicy.normalizeAddressInput(null))
        // Typed http is refused, never loaded cleartext in the profile.
        assertNull(WebNavPolicy.normalizeAddressInput("http://dash.cloudflare.com/"))
        assertNull(
            WebNavPolicy.normalizeAddressInput("https://dash.cloudflare.com@evil.com/"),
        )
    }

    @Test
    fun `login probe is honest unknown or expired only`() {
        assertEquals(
            LoginState.EXPIRED,
            WebNavPolicy.probeLoginState("https://dash.cloudflare.com/login"),
        )
        assertEquals(
            LoginState.EXPIRED,
            WebNavPolicy.probeLoginState("https://dash.cloudflare.com/login?r=1"),
        )
        // Any other dashboard path: unknown, never fabricated logged-in.
        assertEquals(
            LoginState.UNKNOWN,
            WebNavPolicy.probeLoginState("https://dash.cloudflare.com/"),
        )
        assertEquals(
            LoginState.UNKNOWN,
            WebNavPolicy.probeLoginState(
                "https://dash.cloudflare.com/abc123/home",
            ),
        )
        // Off-host (SSO/IdP) pages emit nothing.
        assertNull(
            WebNavPolicy.probeLoginState("https://accounts.google.com/login"),
        )
        assertNull(
            WebNavPolicy.probeLoginState("https://www.cloudflare.com/login"),
        )
        assertNull(WebNavPolicy.probeLoginState(null))
        assertNull(WebNavPolicy.probeLoginState("not a url"))
    }
}
