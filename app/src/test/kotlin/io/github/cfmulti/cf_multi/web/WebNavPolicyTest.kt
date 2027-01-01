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
        // Cloudflare and off-host https stay in-view at this layer;
        // known IdP hops are intercepted one layer up via
        // thirdPartyLoginProvider (see the IdP table test below).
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

    @Test
    fun `third party login providers are recognized by host`() {
        val cases = mapOf(
            "https://accounts.google.com/signin/v2/identifier" to "Google",
            "https://accounts.google.com/o/oauth2/auth?client_id=x" to "Google",
            "https://appleid.apple.com/auth/authorize" to "Apple",
            "https://login.microsoftonline.com/common/oauth2/v2.0/authorize"
                to "Microsoft",
            "https://login.live.com/oauth20_authorize.srf" to "Microsoft",
            "https://github.com/login" to "GitHub",
            "https://github.com/login/oauth/authorize?client_id=x" to "GitHub",
            "https://gitlab.com/users/sign_in" to "GitLab",
            "https://www.facebook.com/login.php" to "Facebook",
            "https://www.facebook.com/dialog/oauth?client_id=x" to "Facebook",
            "https://x.com/i/flow/login" to "X",
            "https://twitter.com/i/flow/login" to "X",
            "https://api.twitter.com/oauth/authenticate" to "X",
            "https://discord.com/oauth2/authorize" to "Discord",
            "https://acme.okta.com/oauth2/v1/authorize" to "Okta",
            "https://acme.auth0.com/authorize" to "Auth0",
            "https://acme.onelogin.com/login" to "OneLogin",
            "https://id.atlassian.com/login" to "Atlassian",
            "https://login.salesforce.com/services/oauth2/authorize"
                to "Salesforce",
            "https://login.yahoo.com/oauth2/request_auth" to "Yahoo",
        )
        cases.forEach { (url, provider) ->
            assertEquals(url, provider,
                WebNavPolicy.thirdPartyLoginProvider(url))
        }
    }

    @Test
    fun `non-idp and lookalike urls are not recognized`() {
        val refused = listOf(
            "https://dash.cloudflare.com/login",
            "https://dash.cloudflare.com/",
            "https://acme.cloudflareaccess.com/cdn-cgi/access/login",
            "https://github.com/cloudflare",
            "https://github.com/loginx",
            "https://www.facebook.com/cloudflare",
            "https://x.com/cloudflare",
            "https://accounts.google.com.evil.com/signin",
            "https://evilaccounts.google.com/signin",
            "https://accounts.google.com@evil.com/signin",
            "https://okta.com.evil.com/login",
            "https://evilokta.com/login",
            "http://accounts.google.com/signin",
            "",
            "not a url",
        )
        refused.forEach {
            assertNull(it, WebNavPolicy.thirdPartyLoginProvider(it))
        }
        assertNull(WebNavPolicy.thirdPartyLoginProvider(null))
    }
}
