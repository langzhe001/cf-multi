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
 *   every https navigation stays in-view (SSO / social-login IdP hops are
 *   off-host https and must not be blocked), every non-https scheme is
 *   blocked outright. There is no external-intent dispatch in the source
 *   and none here: external links never leave the isolated profile.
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
