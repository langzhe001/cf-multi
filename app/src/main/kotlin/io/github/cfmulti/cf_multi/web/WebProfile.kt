package io.github.cfmulti.cf_multi.web

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Pure profile/cookie/login-state logic for the web shard.
 * No Android imports: JVM-testable (see WebProfileTest).
 *
 * Constants and rules are copied from the Flutter v0.1.15 native plugin
 * (android/.../CfWebViewPlugin.kt) so the native rewrite reuses the very
 * same on-device WebView profiles: an install-over upgrade keeps each
 * account's existing isolated session.
 */

/**
 * Thrown / surfaced when AndroidX WebKit MULTI_PROFILE is unavailable.
 * Message identical to the source plugin's MULTI_PROFILE_UNSUPPORTED
 * error. There is never a shared/default-profile fallback.
 */
class MultiProfileUnsupportedException :
    IllegalStateException(
        "device WebView lacks multi-profile; refusing shared profile",
    )

/** One cookie handed to [ProfileWebView.importCookies] by the import shard. */
data class ImportCookie(
    val name: String,
    val value: String,
    val domain: String,
    val path: String = "/",
    val httpOnly: Boolean = false,
    /** Epoch milliseconds; null = session cookie. */
    val expiresAtMs: Long? = null,
)

object WebProfile {

    /** Pending-delete queue prefs, identical to CfWebViewPlugin. */
    const val PENDING_PREFS = "cf-multi.pendingProfileDeletes"
    const val PENDING_KEY = "profileNames"

    /**
     * Profile name for an account, IDENTICAL to CfWebViewPlugin:
     * `"cf-" + hex(utf8(accountId))`. Hex encoding is injective, so
     * distinct account ids can never collide into one profile (a lossy
     * sanitize would silently share sessions). Changing this string
     * would orphan every existing account session on upgrade.
     */
    fun profileName(accountId: String): String =
        "cf-" + accountId.toByteArray(Charsets.UTF_8)
            .joinToString("") { "%02x".format(it) }

    /**
     * Fail-closed creation gate: a dashboard WebView may only be created
     * when MULTI_PROFILE is supported AND the account id is non-blank
     * (a blank id would key accounts to one shared profile). Callers
     * show the honest unsupported UI state when this is false; they must
     * never fall back to the default/shared profile.
     */
    fun canCreateProfileWebView(multiProfileSupported: Boolean, accountId: String?): Boolean =
        multiProfileSupported && !accountId.isNullOrBlank()

    /**
     * Build the Set-Cookie header for one imported cookie, or null when
     * the cookie must be skipped. Exact port of the validation in
     * CfWebViewPlugin.importCookies:
     * - domain normalized (trim/lowercase/leading dot stripped) and bound
     *   to cloudflare.com / *.cloudflare.com only;
     * - name/value/path containing separators or whitespace are dropped
     *   (header-injection guard);
     * - always Secure (dashboard cookies are https-only), HttpOnly and
     *   Expires preserved when present.
     * Cookie values are secrets: never log the returned header.
     */
    fun buildImportCookieHeader(cookie: ImportCookie): String? {
        val domain = cookie.domain.trim().lowercase(Locale.ROOT).trimStart('.')
        if (domain != "cloudflare.com" && !domain.endsWith(".cloudflare.com")) {
            return null
        }
        val name = cookie.name
        val value = cookie.value
        val path = cookie.path
        if (name.isEmpty() || name.any { it in ";=\r\n " }) return null
        if (value.any { it in ";\r\n " }) return null
        if (path.any { it in ";\r\n " }) return null
        val sb = StringBuilder("$name=$value; Domain=$domain; Path=$path")
        sb.append("; Secure")
        if (cookie.httpOnly) sb.append("; HttpOnly")
        cookie.expiresAtMs?.let { sb.append("; Expires=").append(httpDate(it)) }
        return sb.toString()
    }

    /** URL the cookie is set against, identical to the source plugin. */
    fun importCookieUrl(cookie: ImportCookie): String =
        "https://${cookie.domain.trim().lowercase(Locale.ROOT).trimStart('.')}/"

    /** RFC 1123 GMT date, identical format to CfWebViewPlugin.httpDate. */
    fun httpDate(epochMs: Long): String {
        val fmt = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US)
        fmt.timeZone = TimeZone.getTimeZone("GMT")
        return fmt.format(Date(epochMs))
    }
}
