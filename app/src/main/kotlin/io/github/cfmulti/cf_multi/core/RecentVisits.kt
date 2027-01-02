package io.github.cfmulti.cf_multi.core

import java.net.URI
import java.util.Locale

/**
 * Recent dashboard visits (Phase 2 slice C): per-account console
 * paths the user actually opened, newest first, so they can jump
 * back without hunting through the dashboard.
 *
 * Privacy contract — this is a browsing-history feature, so it is
 * deliberately lossy:
 *  - Only `https://dash.cloudflare.com` URLs are recorded (exact host,
 *    mirroring WebNavPolicy.DASHBOARD_HOST; core must not import web,
 *    so the constant is duplicated here and must stay in sync).
 *    Other Cloudflare subdomains and user-configured hosts are NOT
 *    recorded.
 *  - Query and fragment are always stripped, never stored: reset /
 *    invite / token parameters live there.
 *  - Any path containing a sensitive segment (login, api-tokens,
 *    members, billing, profile, secrets, ...) is dropped whole.
 *  - Token-like segments (long hex / base64 / UUID / long numeric
 *    ids) are never stored. A token-like FIRST segment is the
 *    Cloudflare account id position and is replaced by the
 *    [RecentVisitPolicy.ACCOUNT_PLACEHOLDER] placeholder, which the
 *    coordinator substitutes with the account's known cfAccountId
 *    when opening (see [RecentVisitPolicy.openUrl]). A token-like
 *    segment deeper in the path truncates the path before it, so
 *    `/<id>/workers/kv/namespaces/<hex>` is kept only as
 *    `/{account}/workers/kv/namespaces`.
 *  - Percent-encoded, backslash, dot-segment, email-bearing or
 *    otherwise unparseable paths are dropped (fail closed).
 *  - The dashboard root and the bare account home (`/<id>`) are not
 *    recorded; they would always sit on top and say nothing.
 *
 * Storage: encrypted KV key `recents.v1` through the existing
 * [EncryptedFileKvStore] single-master-key envelope (the caller
 * passes that store in, exactly like [ResourcesStore]). Payload:
 * `{"v":1,"enabled":true,"entries":[{"a":<localAccountId>,
 * "p":<sanitizedPath>,"t":<visitedAtMillis>},...]}`, newest first,
 * capped at [RecentVisitsStore.MAX_ENTRIES] entries TOTAL across
 * accounts. The disable flag lives in this payload rather than
 * CfSettings: CfSettings is in Models.kt (outside this slice) and
 * the flag is meaningless without the entries it governs.
 *
 * Disable semantics: recording is ON by default; turning it off
 * stops recording AND immediately clears existing entries (the
 * Settings copy says so). A corrupt payload reads as empty +
 * disabled (fail closed) until the user toggles it back on, which
 * rewrites a fresh payload. An absent payload is the first-run
 * default: enabled, empty.
 *
 * Pure JVM (no Android imports): the filter/store logic is unit
 * tested directly and via a kotlinc harness.
 */

/** One recorded visit. [path] is already sanitized (see file doc). */
data class RecentVisit(
    /** Local account id (Account.id), never the Cloudflare id. */
    val accountId: String,
    /** Sanitized dashboard path, may start with `/{account}/`. */
    val path: String,
    val visitedAtMillis: Long,
) {
    /** Display label derived from [path]; never stored separately. */
    val label: String get() = RecentVisitPolicy.labelFor(path)
}

object RecentVisitPolicy {

    /** Only host ever recorded. Keep in sync with
     *  WebNavPolicy.DASHBOARD_HOST (web imports core, not vice versa). */
    const val DASHBOARD_HOST = "dash.cloudflare.com"

    /** Stored in place of the Cloudflare account id segment. */
    const val ACCOUNT_PLACEHOLDER = "{account}"

    private const val MAX_SEGMENTS = 8
    private const val MAX_PATH_LENGTH = 200
    private const val MAX_SEGMENT_LENGTH = 64
    private const val MAX_DOMAIN_LENGTH = 253

    /**
     * Segments that make a whole path unrecordable, wherever they
     * appear. Exact segment match, lowercased. Deliberately NOT
     * here: `security` / `access` / `analytics` etc. are ordinary
     * zone/product sections; the sensitive account surfaces under
     * them are caught by `profile` / `members` / `billing` / ...
     */
    private val SENSITIVE_SEGMENTS = setOf(
        "login", "logout", "sign-in", "signin", "sign-up", "signup",
        "forgot-password", "reset-password", "password",
        "oauth", "authorize", "sso", "saml", "oidc", "scim",
        "two-factor", "2fa", "mfa", "totp",
        "verify", "verification", "verify-email",
        "profile", "api-tokens", "api-token", "tokens", "token",
        "global-api-key", "api-keys", "credentials", "credential",
        "secrets", "secret",
        "members", "member", "invite", "invitations",
        "roles", "permissions",
        "billing", "payment", "payments", "pay", "checkout",
        "subscriptions", "invoices",
        "sessions", "audit-log", "audit-logs",
        "manage-account", "account-settings",
    )

    private val SEGMENT_PATTERN = Regex("^[A-Za-z0-9._~-]+$")
    private val HEX_PATTERN = Regex("^[0-9a-fA-F]+$")
    private val UUID_PATTERN = Regex(
        "^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-" +
            "[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$",
    )
    private val BASE64ISH_PATTERN = Regex("^[A-Za-z0-9_+/=-]+$")
    private val DOMAIN_PATTERN = Regex(
        "^[A-Za-z0-9]([A-Za-z0-9-]*[A-Za-z0-9])?" +
            "(\\.[A-Za-z0-9]([A-Za-z0-9-]*[A-Za-z0-9])?)+$",
    )
    private val CF_ACCOUNT_ID_PATTERN = Regex("^[A-Za-z0-9_-]{8,64}$")

    /**
     * Sanitize a finished-page URL into a storable path, or null
     * when the visit must not be recorded at all. See file doc for
     * the full rule set.
     */
    fun sanitizePath(url: String?): String? {
        val trimmed = url?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        val uri = try {
            URI(trimmed)
        } catch (e: Exception) {
            return null
        }
        if (!uri.scheme.equals("https", ignoreCase = true)) return null
        if (!uri.userInfo.isNullOrEmpty()) return null
        if (uri.port != -1 && uri.port != 443) return null
        val host = uri.host?.lowercase(Locale.ROOT)?.trimEnd('.')
            ?: return null
        if (host != DASHBOARD_HOST) return null

        // rawPath, not path: percent-encoded segments stay visible
        // and are rejected below instead of being decoded into
        // something the checks never saw. Query/fragment are simply
        // never read.
        val rawPath = uri.rawPath ?: return null
        if (rawPath.isEmpty() || rawPath == "/") return null
        if (rawPath.contains('%') || rawPath.contains('\\') ||
            rawPath.any { it.isWhitespace() || it.isISOControl() }
        ) {
            return null
        }
        val segments = rawPath.split('/').filter { it.isNotEmpty() }
        if (segments.isEmpty() || segments.size > MAX_SEGMENTS) return null
        if (segments.any { it == "." || it == ".." }) return null
        if (segments.any { it.contains('@') }) return null
        if (segments.any {
                it.lowercase(Locale.ROOT) in SENSITIVE_SEGMENTS
            }
        ) {
            return null
        }

        val kept = mutableListOf<String>()
        for ((index, segment) in segments.withIndex()) {
            when {
                isDomainLike(segment) -> kept.add(segment)
                isTokenLikeSegment(segment) -> {
                    if (index == 0) {
                        // Cloudflare account id position: keep the
                        // shape, never the value.
                        kept.add(ACCOUNT_PLACEHOLDER)
                    } else {
                        // Truncate before the id/token segment; the
                        // prefix is the useful landing page.
                        break
                    }
                }
                segment.length > MAX_SEGMENT_LENGTH -> {
                    // Over-long non-domain segment: treat like a
                    // token (placeholder first, truncate deeper).
                    if (index == 0) kept.add(ACCOUNT_PLACEHOLDER)
                    else break
                }
                !SEGMENT_PATTERN.matches(segment) -> return null
                else -> kept.add(segment)
            }
        }
        // Nothing meaningful left: bare account home, or a path
        // truncated down to just the placeholder.
        if (kept.isEmpty()) return null
        if (kept.size == 1 && kept[0] == ACCOUNT_PLACEHOLDER) return null
        val path = "/" + kept.joinToString("/")
        if (path.length > MAX_PATH_LENGTH) return null
        return path
    }

    /**
     * True when [segment] looks like an id/token rather than a
     * human slug: UUID, long hex, long all-digit, or a long
     * mixed-case base64-ish run. Ordinary slugs (lowercase words,
     * hyphens, short numbers, domain names) are not token-like.
     */
    fun isTokenLikeSegment(segment: String): Boolean {
        if (segment.isEmpty()) return false
        if (UUID_PATTERN.matches(segment)) return true
        if (isDomainLike(segment)) return false
        if (segment.length >= 16 && HEX_PATTERN.matches(segment) &&
            segment.any { it.isDigit() } &&
            segment.any { it in 'a'..'f' || it in 'A'..'F' }
        ) {
            return true
        }
        if (segment.length >= 12 && segment.all { it.isDigit() }) {
            return true
        }
        if (!BASE64ISH_PATTERN.matches(segment)) return false
        val hasDigit = segment.any { it.isDigit() }
        val hasUpper = segment.any { it.isUpperCase() }
        val hasLower = segment.any { it.isLowerCase() }
        if (segment.length >= 24 && hasDigit && hasUpper && hasLower) {
            return true
        }
        if (segment.length >= 40 && hasDigit &&
            (hasUpper || hasLower)
        ) {
            return true
        }
        return false
    }

    /** Zone/domain segment, e.g. `example.com` (kept: it is the
     *  page identity, and resources.v1 already stores zone names
     *  encrypted the same way). */
    fun isDomainLike(segment: String): Boolean =
        segment.length in 4..MAX_DOMAIN_LENGTH &&
            segment.contains('.') &&
            DOMAIN_PATTERN.matches(segment) &&
            segment.substringAfterLast('.').any { it.isLetter() }

    /**
     * Re-validate a path read back from storage (tamper/corruption
     * defence): same shape [sanitizePath] can produce, placeholder
     * only in first position, no sensitive/token-like segment.
     */
    fun isStorablePath(path: String?): Boolean {
        if (path.isNullOrEmpty() || path == "/") return false
        if (!path.startsWith("/") || path.length > MAX_PATH_LENGTH) {
            return false
        }
        if (path.any {
                it == '?' || it == '#' || it == '%' || it == '\\' ||
                    it.isWhitespace() || it.isISOControl()
            }
        ) {
            return false
        }
        val segments = path.split('/').filter { it.isNotEmpty() }
        if (segments.isEmpty() || segments.size > MAX_SEGMENTS) {
            return false
        }
        if (segments.size == 1 && segments[0] == ACCOUNT_PLACEHOLDER) {
            return false
        }
        for ((index, segment) in segments.withIndex()) {
            if (segment == ACCOUNT_PLACEHOLDER) {
                if (index != 0) return false
                continue
            }
            if (segment == "." || segment == "..") return false
            if (segment.contains('@')) return false
            if (segment.lowercase(Locale.ROOT) in SENSITIVE_SEGMENTS) {
                return false
            }
            if (isDomainLike(segment)) continue
            if (isTokenLikeSegment(segment)) return false
            if (segment.length > MAX_SEGMENT_LENGTH) return false
            if (!SEGMENT_PATTERN.matches(segment)) return false
        }
        return true
    }

    /**
     * Build the whitelist URL to open for a stored [path],
     * substituting [ACCOUNT_PLACEHOLDER] with the account's known
     * Cloudflare account id. Returns null when the path fails
     * re-validation or the placeholder cannot be resolved (caller
     * falls back to the dashboard home or does nothing — it must
     * never open the literal placeholder).
     */
    fun openUrl(path: String?, cfAccountId: String?): String? {
        if (!isStorablePath(path)) return null
        val segments = path!!.split('/').filter { it.isNotEmpty() }
        val resolved = segments.map { segment ->
            if (segment == ACCOUNT_PLACEHOLDER) {
                val id = cfAccountId?.trim().orEmpty()
                if (!CF_ACCOUNT_ID_PATTERN.matches(id)) return null
                id
            } else {
                segment
            }
        }
        return "https://$DASHBOARD_HOST/" + resolved.joinToString("/")
    }

    /** Human label for a sanitized [path], e.g. `example.com · DNS`
     *  or `Workers · 概览`. Generic when nothing is recognised. */
    fun labelFor(path: String): String {
        val segments = path.split('/').filter {
            it.isNotEmpty() && it != ACCOUNT_PLACEHOLDER
        }
        if (segments.isEmpty()) return "控制台页面"
        val domain = segments.firstOrNull { isDomainLike(it) }
        val feature = segments.lastOrNull { !isDomainLike(it) }
        val featureLabel = feature?.let { FEATURE_LABELS[it] ?: it }
        return when {
            domain != null && featureLabel != null &&
                feature != domain -> "$domain · $featureLabel"
            domain != null -> domain
            featureLabel != null -> {
                val parent = segments.getOrNull(segments.size - 2)
                    ?.takeIf { !isDomainLike(it) }
                    ?.let { FEATURE_LABELS[it] ?: it }
                if (parent != null && parent != featureLabel &&
                    !featureLabel.contains(parent)
                ) {
                    "$parent · $featureLabel"
                } else {
                    featureLabel
                }
            }
            else -> "控制台页面"
        }
    }

    /** Coarse relative time for list rows; no fake precision. */
    fun relativeTimeLabel(nowMillis: Long, visitedAtMillis: Long): String {
        val delta = nowMillis - visitedAtMillis
        if (delta < 60_000L) return "刚刚"
        val minutes = delta / 60_000L
        if (minutes < 60L) return "${minutes}分钟前"
        val hours = minutes / 60L
        if (hours < 24L) return "${hours}小时前"
        val days = hours / 24L
        if (days < 30L) return "${days}天前"
        return "较早"
    }

    private val FEATURE_LABELS = mapOf(
        "overview" to "概览",
        "workers" to "Workers",
        "pages" to "Pages",
        "dns" to "DNS",
        "records" to "DNS 记录",
        "ssl-tls" to "SSL/TLS",
        "caching" to "缓存",
        "cache" to "缓存",
        "rules" to "规则",
        "analytics" to "分析",
        "speed" to "速度",
        "security" to "安全",
        "firewall" to "防火墙",
        "network" to "网络",
        "traffic" to "流量",
        "kv" to "KV",
        "namespaces" to "KV 命名空间",
        "d1" to "D1",
        "r2" to "R2",
        "queues" to "Queues",
        "hyperdrive" to "Hyperdrive",
        "ai" to "Workers AI",
        "vectorize" to "Vectorize",
        "images" to "Images",
        "stream" to "Stream",
        "access" to "Access",
        "gateway" to "Gateway",
        "tunnel" to "Tunnel",
        "zero-trust" to "Zero Trust",
        "domains" to "域名",
        "websites" to "网站",
        "registrar" to "域名注册",
        "email" to "电子邮件",
        "logs" to "日志",
        "settings" to "设置",
        "deployments" to "部署",
        "production" to "生产环境",
        "preview" to "预览环境",
    )
}

/**
 * Encrypted-KV backed store. Construct with the shared
 * [EncryptedFileKvStore] (production) or [InMemoryKvStore] (tests).
 * Every operation reads through the KV — payload is tiny (<= 50
 * short paths) and this keeps multiple instances consistent
 * without a cache to invalidate. All methods synchronized.
 */
class RecentVisitsStore(private val kv: KvStore) {

    private data class State(
        val enabled: Boolean,
        val entries: List<RecentVisit>,
    )

    /** Recording on/off. Default (no payload yet) is ON. */
    @Synchronized
    fun isEnabled(): Boolean = readState().enabled

    /** Newest first, across all accounts. */
    @Synchronized
    fun entries(): List<RecentVisit> = readState().entries

    /** Newest first, one local account only. */
    @Synchronized
    fun entriesForAccount(accountId: String): List<RecentVisit> =
        readState().entries.filter { it.accountId == accountId }

    /**
     * Record a finished dashboard page for [accountId]. Returns
     * true when an entry was stored/updated. No-ops (false, no
     * write) when disabled, the account id is blank, or the URL is
     * filtered by [RecentVisitPolicy.sanitizePath]. Re-visiting the
     * same path moves it to the front with a fresh timestamp.
     * Persistence failure throws; WebView-callback callers should
     * runCatching this (a history write must never break browsing).
     */
    @Synchronized
    fun record(
        accountId: String,
        url: String?,
        nowMillis: Long = System.currentTimeMillis(),
    ): Boolean {
        if (accountId.isBlank()) return false
        val state = readState()
        if (!state.enabled) return false
        val path = RecentVisitPolicy.sanitizePath(url) ?: return false
        val ts = if (nowMillis > 0) nowMillis
            else System.currentTimeMillis()
        val next = mutableListOf(
            RecentVisit(accountId, path, ts),
        )
        state.entries.filterTo(next) {
            !(it.accountId == accountId && it.path == path)
        }
        writeState(State(true, next.take(MAX_ENTRIES)))
        return true
    }

    /**
     * Persist the toggle. Disabling also clears existing entries
     * (stated in the Settings copy); enabling starts empty and
     * records from then on. No-op when already in that state with
     * nothing to clear.
     */
    @Synchronized
    fun setEnabled(enabled: Boolean) {
        val state = readState()
        if (enabled) {
            if (state.enabled) return
            writeState(State(true, state.entries))
        } else {
            if (!state.enabled && state.entries.isEmpty()) return
            writeState(State(false, emptyList()))
        }
    }

    /** Clear all entries; the enabled flag is preserved. */
    @Synchronized
    fun clearAll() {
        val state = readState()
        if (state.entries.isEmpty()) return
        writeState(State(state.enabled, emptyList()))
    }

    /**
     * Account-deletion cleanup hook: drop that account's entries.
     * Returns how many were removed. Coordinator: call next to
     * ResourcesStore.deleteAllForAccount(id) in the delete flow.
     */
    @Synchronized
    fun deleteForAccount(accountId: String): Int {
        val state = readState()
        val kept = state.entries.filter { it.accountId != accountId }
        val removed = state.entries.size - kept.size
        if (removed == 0) return 0
        writeState(State(state.enabled, kept))
        return removed
    }

    private fun readState(): State {
        val raw = kv.read(RECENTS_KEY)
            ?: return State(enabled = true, entries = emptyList())
        val root = try {
            MiniJson.parseObject(raw)
        } catch (e: IllegalArgumentException) {
            // Corrupt history payload: fail closed (disabled, empty)
            // rather than silently resuming recording. Toggling on
            // in Settings rewrites a fresh payload.
            return State(enabled = false, entries = emptyList())
        }
        val enabled = root["enabled"] as? Boolean ?: true
        val rawEntries = root["entries"] as? List<*> ?: emptyList<Any?>()
        val seen = HashSet<Pair<String, String>>()
        val entries = mutableListOf<RecentVisit>()
        for (item in rawEntries) {
            val m = item as? Map<*, *> ?: continue
            val accountId = (m["a"] as? String)?.takeIf {
                it.isNotBlank()
            } ?: continue
            val path = m["p"] as? String ?: continue
            if (!RecentVisitPolicy.isStorablePath(path)) continue
            val ts = (m["t"] as? Number)?.toLong() ?: continue
            if (ts <= 0) continue
            if (!seen.add(accountId to path)) continue
            entries.add(RecentVisit(accountId, path, ts))
            if (entries.size >= MAX_ENTRIES) break
        }
        return State(enabled, entries)
    }

    private fun writeState(state: State) {
        kv.write(
            RECENTS_KEY,
            MiniJson.stringify(
                linkedMapOf<String, Any?>(
                    "v" to 1L,
                    "enabled" to state.enabled,
                    "entries" to state.entries.map {
                        linkedMapOf<String, Any?>(
                            "a" to it.accountId,
                            "p" to it.path,
                            "t" to it.visitedAtMillis,
                        )
                    },
                ),
            ),
        )
    }

    companion object {
        const val RECENTS_KEY = "recents.v1"

        /** Total cap across all accounts (not per account). */
        const val MAX_ENTRIES = 50
    }
}
