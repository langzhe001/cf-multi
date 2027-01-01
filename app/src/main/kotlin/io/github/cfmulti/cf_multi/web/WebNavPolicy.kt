package io.github.cfmulti.cf_multi.web

import io.github.cfmulti.cf_multi.core.LoginState
import java.net.URI
import java.util.Locale

/**
 * Pure navigation / login-probe policy for the dashboard WebView.
 * No Android imports: JVM-testable (see WebNavPolicyTest).
 *
 * Parity notes against Flutter v0.1.15 (../cf-native-src/cf-multi):
 * - Dashboard entry/home URL allowlist is an exact port of
 *   `isAllowedDashboardUrl` in lib/store.dart: https only, no userInfo,
 *   host `cloudflare.com` or a subdomain of it. The user-configured
 *   dashboard URL (settings) is sanitized through the same allowlist,
 *   plus any extra hosts the caller explicitly configures.
 * - In-view navigation matches CfWebViewPlugin.shouldOverrideUrlLoading:
 *   every https navigation stays in-view, every non-https scheme is
 *   blocked outright. One deliberate deviation (2027-01-01): known
 *   third-party IdP login navigations ([thirdPartyLoginProvider]) are
 *   intercepted one layer up in ProfileWebView, because Google et al.
 *   reject embedded WebViews (disallowed_useragent); the dashboard
 *   offers the system browser + Cookie-import route instead. No user
 *   agent is spoofed and no verification is bypassed.
 * - Login probe matches CfWebViewPlugin.reportLogin: scoped to
 *   dash.cloudflare.com, `/login*` => EXPIRED, any other dashboard path
 *   => UNKNOWN, off-host => null (emit nothing). It never claims
 *   LOGGED_IN from a URL alone and never looks at cookie names.
 */
object WebNavPolicy {

    /** Default dashboard entry, identical to CfSettings.dashboardUrl. */
    const val DEFAULT_DASHBOARD_URL = "https://dash.cloudflare.com/"

    /** Only host the login probe trusts, identical to CfWebViewPlugin. */
    const val DASHBOARD_HOST = "dash.cloudflare.com"

    enum class NavigationDecision {
        /** Load inside the account's isolated WebView. */
        IN_VIEW,

        /** Refuse the navigation; do not hand it to an external app. */
        BLOCK_NON_HTTPS,
    }

    private fun parse(url: String?): URI? {
        val trimmed = url?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        return try {
            URI(trimmed)
        } catch (e: Exception) {
            null
        }
    }

    private fun hostOf(uri: URI?): String? =
        uri?.host?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }

    /** `cloudflare.com` itself or any subdomain (incl. dash.*). */
    fun isCloudflareHost(host: String?): Boolean {
        val h = host?.trim()?.lowercase(Locale.ROOT)?.trimEnd('.') ?: return false
        return h == "cloudflare.com" || h.endsWith(".cloudflare.com")
    }

    /**
     * Allowlist host check: Cloudflare hosts plus user-configured extra
     * hosts (exact host or a subdomain of a configured host). Configured
     * entries are normalized the same way cookie domains are in the
     * source plugin (trim, lowercase, leading dot stripped).
     */
    fun isAllowedHost(host: String?, extraAllowedHosts: Set<String> = emptySet()): Boolean {
        val h = host?.trim()?.lowercase(Locale.ROOT)?.trimEnd('.') ?: return false
        if (h.isEmpty()) return false
        if (isCloudflareHost(h)) return true
        return extraAllowedHosts.any { raw ->
            val extra = raw.trim().lowercase(Locale.ROOT).trimStart('.').trimEnd('.')
            extra.isNotEmpty() && (h == extra || h.endsWith(".$extra"))
        }
    }

    /**
     * Exact port of lib/store.dart `isAllowedDashboardUrl`, extended with
     * the user-configured extra-host allowlist. An editable arbitrary URL
     * would let a lookalike page harvest credentials typed into an
     * account's isolated WebView, so entry/home URLs stay allowlisted.
     */
    fun isAllowedDashboardUrl(
        url: String?,
        extraAllowedHosts: Set<String> = emptySet(),
    ): Boolean {
        val uri = parse(url) ?: return false
        if (!uri.scheme.equals("https", ignoreCase = true)) return false
        if (!uri.userInfo.isNullOrEmpty()) return false
        return isAllowedHost(hostOf(uri), extraAllowedHosts)
    }

    /** Port of CfSettings._sanitizeDashboardUrl: fall back to default. */
    fun sanitizeDashboardUrl(
        url: String?,
        extraAllowedHosts: Set<String> = emptySet(),
    ): String =
        if (url != null && isAllowedDashboardUrl(url, extraAllowedHosts)) {
            url.trim()
        } else {
            DEFAULT_DASHBOARD_URL
        }

    /**
     * In-view navigation decision, matching CfWebViewPlugin:
     * `shouldOverrideUrlLoading` returns `scheme != "https"`, i.e. https
     * (Cloudflare, configured hosts, and off-host SSO/IdP hops alike)
     * loads in-view and everything else (http, intent:, tel:, file:,
     * javascript:, ...) is blocked with no external dispatch.
     * about:blank is allowed so clear-data can park the live page exactly
     * like the source plugin does.
     */
    fun navigationDecision(url: String?): NavigationDecision {
        val scheme = parse(url)?.scheme?.lowercase(Locale.ROOT)
        return when {
            scheme == "https" -> NavigationDecision.IN_VIEW
            url?.trim() == "about:blank" -> NavigationDecision.IN_VIEW
            else -> NavigationDecision.BLOCK_NON_HTTPS
        }
    }

    fun shouldBlockNavigation(url: String?): Boolean =
        navigationDecision(url) == NavigationDecision.BLOCK_NON_HTTPS

    /**
     * Address-bar submit normalization, port of dashboard_page.dart
     * `_submitAddress`: trim, prepend https:// when no scheme separator
     * is present, require a parseable URL with a host. Unlike the source
     * (which forwarded http:// to the channel and surfaced its
     * "https url required" error), a non-https scheme normalizes to null
     * here so the caller shows 地址格式不正确 and loads nothing.
     */
    fun normalizeAddressInput(raw: String?): String? {
        var url = raw?.trim().orEmpty()
        if (url.isEmpty()) return null
        if (!url.contains("://")) url = "https://$url"
        val uri = parse(url) ?: return null
        if (!uri.scheme.equals("https", ignoreCase = true)) return null
        if (hostOf(uri) == null) return null
        if (!uri.userInfo.isNullOrEmpty()) return null
        return url
    }

    /**
     * Honest login-state probe, exact port of CfWebViewPlugin.reportLogin.
     * Returns null off the dashboard host (SSO etc. emit nothing), EXPIRED
     * on the login path, UNKNOWN everywhere else on dash.cloudflare.com.
     * Never LOGGED_IN: a URL alone does not prove a valid session, and no
     * session-cookie name is hardcoded or inspected.
     */
    /**
     * Third-party identity-provider recognition (2027-01-01 owner
     * order). Google and friends reject embedded WebViews with
     * `disallowed_useragent`, so a navigation to a known IdP login
     * surface is intercepted by the caller, which offers the system
     * browser + Cookie-import route instead. This only *recognizes*;
     * it never spoofs a user agent or bypasses any verification.
     *
     * Returns the provider display name, or null when [url] is not a
     * known IdP login navigation. Host matching is exact or a true
     * subdomain of a listed tenant suffix — lookalikes such as
     * `accounts.google.com.evil.com` or `evilaccounts.google.com`
     * never match. Shared hosts (github.com, facebook.com, x.com...)
     * additionally require a login/oauth path, so ordinary browsing
     * of those sites is not mistaken for a login hop. Cloudflare's
     * own login and Cloudflare Access are deliberately absent: they
     * work in the isolated WebView.
     */
    fun thirdPartyLoginProvider(url: String?): String? {
        val uri = parse(url) ?: return null
        if (!uri.scheme.equals("https", ignoreCase = true)) return null
        if (!uri.userInfo.isNullOrEmpty()) return null
        val host = hostOf(uri)?.trimEnd('.') ?: return null
        val path = (uri.path ?: "").lowercase(Locale.ROOT)

        // Dedicated login hosts: any path is a login surface.
        EXACT_IDP_HOSTS[host]?.let { return it }
        // Tenant hosts: <tenant>.okta.com, <tenant>.auth0.com, ...
        for ((suffix, provider) in TENANT_IDP_SUFFIXES) {
            if (host.endsWith(".$suffix")) return provider
        }
        // Shared hosts: login/oauth paths only.
        for ((hosts, provider, pathPrefixes) in SHARED_IDP_HOSTS) {
            if (host in hosts &&
                pathPrefixes.any { path == it || path.startsWith("$it/") ||
                    path.startsWith("$it?") }
            ) {
                return provider
            }
        }
        return null
    }

    private val EXACT_IDP_HOSTS = mapOf(
        "accounts.google.com" to "Google",
        "appleid.apple.com" to "Apple",
        "login.microsoftonline.com" to "Microsoft",
        "login.live.com" to "Microsoft",
        "login.microsoft.com" to "Microsoft",
        "login.yahoo.com" to "Yahoo",
        "id.atlassian.com" to "Atlassian",
        "login.salesforce.com" to "Salesforce",
        "accounts.spotify.com" to "Spotify",
    )

    private val TENANT_IDP_SUFFIXES = listOf(
        "okta.com" to "Okta",
        "oktapreview.com" to "Okta",
        "auth0.com" to "Auth0",
        "onelogin.com" to "OneLogin",
    )

    private data class SharedIdpHost(
        val hosts: Set<String>,
        val provider: String,
        val pathPrefixes: List<String>,
    )

    private val SHARED_IDP_HOSTS = listOf(
        SharedIdpHost(
            setOf("github.com"), "GitHub",
            listOf("/login", "/session"),
        ),
        SharedIdpHost(
            setOf("gitlab.com"), "GitLab",
            listOf("/users/sign_in", "/oauth"),
        ),
        SharedIdpHost(
            setOf("bitbucket.org"), "Bitbucket",
            listOf("/account/signin", "/site/oauth2"),
        ),
        SharedIdpHost(
            setOf("facebook.com", "www.facebook.com", "m.facebook.com"),
            "Facebook",
            listOf("/login", "/login.php", "/dialog/oauth", "/v18.0/dialog/oauth",
                "/v19.0/dialog/oauth", "/v20.0/dialog/oauth",
                "/v21.0/dialog/oauth", "/v22.0/dialog/oauth"),
        ),
        SharedIdpHost(
            setOf("twitter.com", "www.twitter.com", "x.com", "www.x.com",
                "api.twitter.com"),
            "X",
            listOf("/i/flow/login", "/login", "/oauth", "/oauth2"),
        ),
        SharedIdpHost(
            setOf("discord.com", "www.discord.com"), "Discord",
            listOf("/login", "/oauth2"),
        ),
    )

    fun probeLoginState(url: String?): LoginState? {
        val uri = parse(url) ?: return null
        if (hostOf(uri) != DASHBOARD_HOST) return null
        val path = uri.path ?: return LoginState.UNKNOWN
        return if (path.startsWith("/login")) {
            LoginState.EXPIRED
        } else {
            LoginState.UNKNOWN
        }
    }
}
