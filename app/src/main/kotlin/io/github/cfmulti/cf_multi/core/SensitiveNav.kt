package io.github.cfmulti.cf_multi.core

import java.io.ByteArrayOutputStream
import java.net.URI
import java.util.Locale

/**
 * Sensitive-operation second confirmation, URL layer only (Phase 3
 * slice B). Pure Kotlin/JVM, no Android imports: the pattern matcher
 * and the one-shot allow gate are unit-tested directly and through a
 * kotlinc harness.
 *
 * Scope, stated honestly: this sees navigation URLs only. The
 * Cloudflare dashboard is a single-page app, so in-page route changes
 * (history.pushState / replaceState) and in-page actions (the actual
 * delete buttons and their own confirm dialogs) never pass through
 * WebViewClient.shouldOverrideUrlLoading and are NOT intercepted
 * here. Page-layer script injection could in principle see more, but
 * it is deliberately not implemented in this slice: the settings row
 * is a disabled, clearly labelled skeleton (评估中未启用) and no
 * injection code is active.
 *
 * Pattern format (deliberately not regex, so there is no ReDoS
 * surface):
 * - A pattern is a path of `/`-separated segments, e.g. a wildcard
 *   segment followed by `billing` and a glob segment.
 * - A literal segment matches that segment, case-insensitively.
 * - `*` matches exactly one non-empty segment.
 * - `**` matches zero or more segments.
 * - Matching is whole-path: every pattern segment must be consumed.
 *   A trailing glob segment therefore also matches the bare
 *   prefix (the api-tokens pattern matches the bare api-tokens
 *   path).
 *
 * Only `https://dash.cloudflare.com` (exact host, default port) can
 * match. Other hosts, subdomains, lookalikes, http, and URLs whose
 * sensitive-looking text sits in the query or fragment never match.
 */
object SensitiveNavPolicy {

    const val DASHBOARD_HOST = "dash.cloudflare.com"

    /** Hard caps: a stored/user pattern list can never grow unbounded. */
    const val MAX_PATTERNS = 100
    const val MAX_PATTERN_LENGTH = 200
    const val MAX_PATTERN_SEGMENTS = 16
    const val MAX_GLOB_SEGMENTS = 2

    /**
     * Default high-risk dashboard paths. `<acct>` is the Cloudflare
     * account id segment, `<zone>` the zone (domain) segment; both are
     * the `*` wildcard below. Areas whose destructive action happens
     * in-page (DNS record delete, firewall rule edit, ...) are gated
     * at page entry, because the URL layer cannot see the in-page
     * action itself — that limitation is stated in the settings UI.
     */
    val DEFAULT_PATTERNS: List<String> = listOf(
        // Profile: API tokens and authentication settings.
        "/profile/api-tokens/**",
        "/profile/authentication/**",
        // Account: members / roles / billing / account settings
        // (account deletion lives under manage-account / settings).
        "/*/manage-account/**",
        "/*/members/**",
        "/*/roles/**",
        "/*/billing/**",
        "/*/subscriptions/**",
        "/*/api-tokens/**",
        "/*/account/members/**",
        "/*/account/roles/**",
        "/*/account/billing/**",
        "/*/account/api-tokens/**",
        "/*/account/settings/**",
        "/*/settings/**",
        "/*/delete-account/**",
        // Zone: settings (incl. advanced + zone deletion), DNS,
        // security / firewall rules, SSL/TLS.
        "/*/*/settings/**",
        "/*/*/advanced/**",
        "/*/*/delete/**",
        "/*/*/dns/**",
        "/*/*/security/**",
        "/*/*/firewall/**",
        "/*/*/ssl-tls/**",
        "/*/*/ssl/**",
        "/*/*/tls/**",
        "/*/*/rules/**",
        // Workers (incl. KV namespaces under workers/): settings and
        // delete surfaces at any nesting depth.
        "/*/workers/**/settings/**",
        "/*/workers/**/delete/**",
        "/*/workers-and-pages/**/settings/**",
        "/*/workers-and-pages/**/delete/**",
        // KV / D1 / R2: settings and delete surfaces.
        "/*/workers/kv/**/settings/**",
        "/*/workers/kv/**/delete/**",
        "/*/kv/**/settings/**",
        "/*/kv/**/delete/**",
        "/*/d1/**/settings/**",
        "/*/d1/**/delete/**",
        "/*/r2/**/settings/**",
        "/*/r2/**/delete/**",
    )

    private val LITERAL_SEGMENT = Regex("[a-z0-9._~-]+")

    /**
     * Validate and normalize one user pattern, or return null when it
     * is not a safe segment pattern. Normalization: trim, require a
     * leading `/`, drop a single trailing `/`, lowercase literals.
     * Rejected: empty, over-long, too many segments, empty segments
     * (`//`), `.`/`..` segments, percent-encoding, query/fragment,
     * backslash, whitespace/control, regex metacharacters, a `*`
     * glued to literal text (`bill*`), and more than
     * [MAX_GLOB_SEGMENTS] `**` segments.
     */
    fun normalizePattern(raw: String?): String? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty() || trimmed.length > MAX_PATTERN_LENGTH) {
            return null
        }
        if (!trimmed.startsWith("/")) return null
        if (trimmed.any { it.isWhitespace() || it.isISOControl() }) {
            return null
        }
        if (trimmed.any { it in "?#\\%:[]{}()^$+|<>\"'`" }) return null
        var body = trimmed
        if (body.length > 1 && body.endsWith("/")) {
            body = body.dropLast(1)
        }
        if (body == "/") return null
        val segments = body.removePrefix("/").split("/")
        if (segments.size > MAX_PATTERN_SEGMENTS) return null
        var globs = 0
        val normalized = ArrayList<String>(segments.size)
        for (segment in segments) {
            when {
                segment == "*" -> normalized.add(segment)
                segment == "**" -> {
                    globs++
                    if (globs > MAX_GLOB_SEGMENTS) return null
                    normalized.add(segment)
                }
                segment.isEmpty() || segment == "." || segment == ".." ->
                    return null
                else -> {
                    val lower = segment.lowercase(Locale.ROOT)
                    if (!LITERAL_SEGMENT.matches(lower)) return null
                    normalized.add(lower)
                }
            }
        }
        return "/" + normalized.joinToString("/")
    }

    /** Human-readable reason [raw] is invalid, or null when valid. */
    fun patternError(raw: String?): String? {
        val trimmed = raw?.trim().orEmpty()
        return when {
            trimmed.isEmpty() -> "规则不能为空"
            trimmed.length > MAX_PATTERN_LENGTH ->
                "规则过长（最多 $MAX_PATTERN_LENGTH 个字符）"
            !trimmed.startsWith("/") -> "规则必须以 / 开头，例如 /*/billing/**"
            normalizePattern(trimmed) == null ->
                "格式不正确：每段只能是小写字母/数字/._~-、*（一段）" +
                    "或 **（零或多段），不能含 ? # % 空格等字符"
            else -> null
        }
    }

    /**
     * Sanitize a stored pattern list (untrusted input): keep valid
     * normalized patterns in order, drop invalid ones and duplicates,
     * cap at [MAX_PATTERNS]. An empty result is a real user choice
     * (no rules), distinct from "never customized" at the settings
     * layer, which stores null for defaults.
     */
    fun sanitizePatterns(raw: List<*>?): List<String> {
        if (raw == null) return emptyList()
        val out = ArrayList<String>()
        val seen = HashSet<String>()
        for (item in raw) {
            if (out.size >= MAX_PATTERNS) break
            val normalized = normalizePattern(item as? String) ?: continue
            if (seen.add(normalized)) out.add(normalized)
        }
        return out
    }

    /**
     * Decoded, lowercased path segments of [url] when it is exactly
     * `https://dash.cloudflare.com` (default port only), else null.
     *
     * - Host must be exactly [DASHBOARD_HOST]: subdomains,
     *   `dash.cloudflare.com.evil.com`, trailing-dot and userInfo
     *   tricks (`dash.cloudflare.com@evil.com` parses to host
     *   evil.com) never match. UserInfo on the real host also never
     *   matches: a credential-bearing URL is not a dashboard
     *   navigation this feature should bless or gate.
     * - Query and fragment are ignored entirely, so
     *   `/login?next=/profile/api-tokens` cannot match.
     * - `.`/`..` are resolved first (URI.normalize), mirroring what
     *   the browser will actually load.
     * - Percent-encoding is decoded (up to two passes) before
     *   segment comparison, so `/%73ettings` and double-encoded
     *   variants cannot slip past a literal segment. A decoded `/`
     *   splits the segment, which can only make matching stricter
     *   (an extra confirmation), never weaker.
     */
    fun dashboardPathSegments(url: String?): List<String>? {
        val trimmed = url?.trim().orEmpty()
        if (trimmed.isEmpty() || trimmed.length > MAX_URL_LENGTH) {
            return null
        }
        val uri = try {
            URI(trimmed).normalize()
        } catch (e: Exception) {
            return null
        }
        if (!uri.scheme.equals("https", ignoreCase = true)) return null
        if (!uri.userInfo.isNullOrEmpty()) return null
        val host = uri.host?.lowercase(Locale.ROOT) ?: return null
        if (host != DASHBOARD_HOST) return null
        if (uri.port != -1 && uri.port != 443) return null
        val rawPath = uri.rawPath ?: return emptyList()
        val segments = ArrayList<String>()
        for (rawSegment in rawPath.split("/")) {
            if (rawSegment.isEmpty()) continue
            for (piece in decodeSegment(rawSegment).split("/")) {
                if (piece.isEmpty() || piece == ".") continue
                if (piece == "..") {
                    // URI.normalize already resolved literal dot
                    // segments; an encoded one surfacing here is
                    // resolved the same way rather than trusted.
                    if (segments.isNotEmpty()) {
                        segments.removeAt(segments.size - 1)
                    }
                    continue
                }
                segments.add(piece.lowercase(Locale.ROOT))
                if (segments.size > MAX_URL_SEGMENTS) return null
            }
        }
        return segments
    }

    private const val MAX_URL_LENGTH = 4096
    private const val MAX_URL_SEGMENTS = 64

    /** Percent-decode one segment, at most two passes. Invalid
     *  escapes are left as-is (they simply will not match a literal). */
    private fun decodeSegment(segment: String): String {
        var current = segment
        repeat(2) {
            val decoded = percentDecodeOnce(current)
            if (decoded == current) return current
            current = decoded
        }
        return current
    }

    private fun percentDecodeOnce(value: String): String {
        if (!value.contains('%')) return value
        val bytes = ByteArrayOutputStream(value.length)
        var i = 0
        while (i < value.length) {
            val c = value[i]
            if (c == '%' && i + 2 < value.length) {
                val hi = Character.digit(value[i + 1], 16)
                val lo = Character.digit(value[i + 2], 16)
                if (hi >= 0 && lo >= 0) {
                    bytes.write(hi * 16 + lo)
                    i += 3
                    continue
                }
            }
            // Non-escape characters (incl. multi-byte) pass through as
            // their UTF-8 bytes so the final decode is uniform.
            val encoded = c.toString().toByteArray(Charsets.UTF_8)
            bytes.write(encoded, 0, encoded.size)
            i++
        }
        return String(bytes.toByteArray(), Charsets.UTF_8)
    }

    /**
     * Whole-path segment match. `*` consumes exactly one segment,
     * `**` zero or more. Dynamic programming over at most
     * [MAX_PATTERN_SEGMENTS] x [MAX_URL_SEGMENTS] cells: linear-ish,
     * no backtracking blowup, no regex.
     */
    fun matchesSegments(
        patternSegments: List<String>,
        pathSegments: List<String>,
    ): Boolean {
        // dp[p][s] = pattern suffix from p matches path suffix from s.
        val pCount = patternSegments.size
        val sCount = pathSegments.size
        var next = BooleanArray(sCount + 1)
        next[sCount] = true
        for (p in pCount - 1 downTo 0) {
            val current = BooleanArray(sCount + 1)
            val segment = patternSegments[p]
            for (s in sCount downTo 0) {
                current[s] = when (segment) {
                    "**" -> next[s] ||
                        (s < sCount && current[s + 1])
                    "*" -> s < sCount && next[s + 1]
                    else -> s < sCount &&
                        segment == pathSegments[s] && next[s + 1]
                }
            }
            next = current
        }
        return next[0]
    }

    /** Match one already-normalized [pattern] against [url]. */
    fun matchesPattern(pattern: String, url: String?): Boolean {
        val normalized = normalizePattern(pattern) ?: return false
        val path = dashboardPathSegments(url) ?: return false
        return matchesSegments(
            normalized.removePrefix("/").split("/"), path)
    }

    /**
     * The first pattern in [patterns] matching [url], or null when
     * the navigation is not a sensitive dashboard path. Patterns are
     * re-validated here so a hand-edited stored list cannot smuggle
     * an unsafe matcher past the settings layer.
     */
    fun matchedPattern(url: String?, patterns: List<String>): String? {
        val path = dashboardPathSegments(url) ?: return null
        for (pattern in patterns.take(MAX_PATTERNS)) {
            val normalized = normalizePattern(pattern) ?: continue
            val segments = normalized.removePrefix("/").split("/")
            if (matchesSegments(segments, path)) return normalized
        }
        return null
    }
}

/**
 * Live configuration for the URL-layer confirmation, read fresh on
 * every navigation so a settings change applies without recreating
 * resident WebViews.
 *
 * [pageLayerInjectionEnabled] is a skeleton only: it is always false
 * in this slice, no script is injected, and the settings UI shows it
 * disabled with 评估中未启用 copy. It exists so the persisted shape
 * and UI row are in place for a future, separately reviewed slice.
 */
data class SensitiveNavConfig(
    val enabled: Boolean = true,
    val patterns: List<String> = SensitiveNavPolicy.DEFAULT_PATTERNS,
    val pageLayerInjectionEnabled: Boolean = false,
) {
    /** Matched pattern for [url], or null when disabled / not sensitive. */
    fun matchedPattern(url: String?): String? =
        if (!enabled) null
        else SensitiveNavPolicy.matchedPattern(url, patterns)
}

/**
 * One-shot allow token: after the user confirms entering a sensitive
 * URL, exactly that URL for exactly that account may proceed exactly
 * once (the confirmed load and/or its same-URL redirect re-entering
 * shouldOverrideUrlLoading). There is no permanent whitelist: a
 * later navigation to the same URL prompts again, a different URL or
 * account never consumes the token, and an unconsumed token expires
 * after [ttlMillis]. At most one token per account is held; granting
 * a new one replaces the old.
 */
class SensitiveNavOneShotGate(
    private val ttlMillis: Long = DEFAULT_TTL_MILLIS,
) {
    private data class Token(val url: String, val expiresAtMillis: Long)

    private val tokens = HashMap<String, Token>()

    @Synchronized
    fun grant(accountId: String, url: String, nowMillis: Long) {
        if (accountId.isEmpty() || url.isEmpty()) return
        tokens[accountId] = Token(url, nowMillis + ttlMillis)
    }

    /** Consume the token iff it is for this account+URL and unexpired. */
    @Synchronized
    fun consume(accountId: String, url: String, nowMillis: Long): Boolean {
        val token = tokens[accountId] ?: return false
        if (nowMillis > token.expiresAtMillis) {
            tokens.remove(accountId)
            return false
        }
        if (token.url != url) return false
        tokens.remove(accountId)
        return true
    }

    @Synchronized
    fun revoke(accountId: String) {
        tokens.remove(accountId)
    }

    @Synchronized
    fun clear() {
        tokens.clear()
    }

    companion object {
        const val DEFAULT_TTL_MILLIS = 15_000L
    }
}
