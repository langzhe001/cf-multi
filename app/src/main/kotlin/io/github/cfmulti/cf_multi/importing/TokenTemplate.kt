package io.github.cfmulti.cf_multi.importing

import java.net.URLEncoder

/**
 * One-click read-only API Token template URL (resources page).
 *
 * Format verified 2027-01-01 against the official template-URL docs
 * (developers.cloudflare.com/fundamentals/api/how-to/
 * account-owned-token-template; full item-by-item record in
 * docs/token-template.md):
 *   https://dash.cloudflare.com/profile/api-tokens
 *     ?permissionGroupKeys=<URL-encoded JSON [{key,type}]>
 *     &accountId=<id>&zoneId=all&name=<name>
 * User-token entries whose key does not match are dropped silently
 * by the dashboard, so ONLY short keys listed in that page's
 * permission reference table are emitted here, all type=read:
 * account_settings / account_analytics / workers_scripts /
 * workers_kv_storage / d1 / workers_r2 (account scope) and
 * zone / dns (zone scope). Note the official R2 key is
 * `workers_r2`, not `workers_r2_storage`.
 *
 * Deliberately NOT emitted (unverified as template short keys):
 * `user_details` — the "User Details Read" group exists (official
 * permissions reference) but its short key is absent from the
 * template reference table, so the UI tells the user to add
 * User > User Details > Read manually if it is not pre-checked.
 * Template granularity is also coarser than the metadata-read
 * groups (KV/D1/R2): the template read keys grant the plain Read
 * groups; the UI copy says so.
 *
 * The URL is opened in the account's own isolated WebView; the
 * created token is copied back by the user into the existing Token
 * input. Nothing is auto-captured or scraped.
 */
object TokenTemplate {

    const val TOKEN_NAME: String = "cf-multi read-only"

    /** (key, scope) pairs, verified; order = dashboard display. */
    val PERMISSIONS: List<Pair<String, String>> = listOf(
        "account_settings" to "account",
        "account_analytics" to "account",
        "workers_scripts" to "account",
        "workers_kv_storage" to "account",
        "d1" to "account",
        "workers_r2" to "account",
        "zone" to "zone",
        "dns" to "zone",
    )

    private val ACCOUNT_ID_PATTERN = Regex("^[A-Za-z0-9_-]{1,64}$")

    /** Permission JSON exactly as the official examples encode it. */
    fun permissionJson(): String = PERMISSIONS.joinToString(
        separator = ",", prefix = "[", postfix = "]",
    ) { (key, _) -> "{\"key\":\"$key\",\"type\":\"read\"}" }

    /**
     * Template URL for [cloudflareAccountId] when known and sane,
     * else accountId left blank for the dashboard to prompt.
     */
    fun url(cloudflareAccountId: String?): String {
        val accountId = cloudflareAccountId?.trim()
            ?.takeIf { ACCOUNT_ID_PATTERN.matches(it) } ?: ""
        return "https://dash.cloudflare.com/profile/api-tokens" +
            "?permissionGroupKeys=" + encode(permissionJson()) +
            "&accountId=" + encode(accountId) +
            "&zoneId=all" +
            "&name=" + encode(TOKEN_NAME)
    }

    /** RFC 3986 percent-encoding (space as %20, not +). */
    private fun encode(value: String): String =
        URLEncoder.encode(value, Charsets.UTF_8.name())
            .replace("+", "%20")
            .replace("%7E", "~")
}
