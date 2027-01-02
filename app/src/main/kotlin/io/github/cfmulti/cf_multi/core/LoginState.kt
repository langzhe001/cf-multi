package io.github.cfmulti.cf_multi.core

import java.net.URI
import java.util.Locale

/**
 * Login-expired detection (Phase 2 slice A): pure, Android-free logic
 * deciding what a *finished* dashboard navigation means for one
 * account's persisted "登录已过期" badge.
 *
 * Naming: the core six-state enum already owns the name [LoginState]
 * (Models.kt), so this file's logic lives in [LoginExpiry] instead of
 * redeclaring it. The badge set itself is persisted by [UiStateStore]
 * as the appended `loginExpiredAccountIds` tail key of `ui-state.v1`;
 * this object only classifies URLs and computes set transitions, so
 * it is harness-testable without Android (see LoginStateTest).
 *
 * Landing rules (judged on the redirect chain's final URL, i.e. the
 * URL a page-finished / progress-complete callback reports — never on
 * an intermediate hop):
 *  - [DashboardLanding.LOGIN]: https on the exact host
 *    `dash.cloudflare.com` (no userinfo, no non-443 port — the same
 *    anti-phishing line as VaultAutofill's fill gate) whose first
 *    path segment is exactly `login` (`/login`, `/login/...`). This
 *    is deliberately narrower than the existing probes:
 *    WebNavPolicy.probeLoginState matches any `/login*` prefix (so
 *    `/loginxyz` counts there) and VaultAutofill.isLoginPath accepts
 *    a `login` segment anywhere; neither shape is whitelisted here,
 *    because a false LOGIN would badge a healthy account.
 *  - [DashboardLanding.DASHBOARD]: https on the exact host, any
 *    other path — landing here means the session was accepted, so a
 *    previously badged account clears. Auth-adjacent top-level paths
 *    that are *not* proof of a live session (sign-up, password
 *    reset, logout, two-factor/verify steps) are excluded and land
 *    in [DashboardLanding.OTHER] instead: they neither badge nor
 *    clear.
 *  - [DashboardLanding.OTHER]: everything else — SSO/IdP intermediate
 *    hosts (Google, Okta, Cloudflare Access, ...), other Cloudflare
 *    hosts, http, lookalike hosts, userinfo tricks, malformed or
 *    blank URLs. OTHER never changes the badge set, so an SSO round
 *    trip cannot badge an account mid-login, and leaving to an
 *    external page cannot clear a real expiry.
 *
 * Manual logout lands on the login page, so it badges exactly like a
 * session expiry; that is accepted behaviour (the remedy — one-tap
 * 重新登录 — is the same).
 */
object LoginExpiry {

    /** Only host a landing is ever trusted on (exact match). */
    const val DASHBOARD_HOST = "dash.cloudflare.com"

    /** Where the card's one-tap 重新登录 opens the account's page. */
    const val LOGIN_URL = "https://dash.cloudflare.com/login"

    /** Cap on persisted badged ids; first entries win. */
    const val MAX_EXPIRED_IDS = 1000

    /** What a finished navigation landed on; see class doc. */
    enum class DashboardLanding { LOGIN, DASHBOARD, OTHER }

    /**
     * Top-level dash paths that must not count as a successful
     * dashboard landing (no badge clear) nor as the login page (no
     * badge): account creation, credential recovery, logout, and
     * second-factor / verification steps that can precede a real
     * dashboard landing.
     */
    private val AUTH_OTHER_SEGMENTS = setOf(
        "sign-up", "signup",
        "forgot-password", "reset-password",
        "logout",
        "two-factor", "2fa", "mfa",
        "verify", "verify-email", "verification",
        // Access / challenge interstitials and OAuth authorize hops
        // can sit on the dash host without a live session behind
        // them; they are intermediates, not dashboard landings.
        "cdn-cgi", "oauth",
    )

    /** Classify a final navigation [url]; null/blank/malformed = OTHER. */
    fun classify(url: String?): DashboardLanding {
        val trimmed = url?.trim().orEmpty()
        if (trimmed.isEmpty()) return DashboardLanding.OTHER
        val uri = try {
            URI(trimmed).normalize()
        } catch (e: Exception) {
            return DashboardLanding.OTHER
        }
        if (!"https".equals(uri.scheme, ignoreCase = true)) {
            return DashboardLanding.OTHER
        }
        // Exact host only: no subdomains, no suffix lookalikes, no
        // trailing-dot variant, no userinfo trick
        // (dash.cloudflare.com@evil.example parses host as evil).
        if (!DASHBOARD_HOST.equals(uri.host, ignoreCase = true)) {
            return DashboardLanding.OTHER
        }
        if (uri.userInfo != null) return DashboardLanding.OTHER
        if (uri.port != -1 && uri.port != 443) {
            return DashboardLanding.OTHER
        }
        val firstSegment = (uri.path ?: "")
            .lowercase(Locale.ROOT)
            .split('/')
            .firstOrNull { it.isNotEmpty() }
        return when {
            firstSegment == "login" -> DashboardLanding.LOGIN
            firstSegment in AUTH_OTHER_SEGMENTS -> DashboardLanding.OTHER
            else -> DashboardLanding.DASHBOARD
        }
    }

    /**
     * Apply one account's [landing] to the badged-id set: LOGIN adds
     * [accountId], DASHBOARD removes it, OTHER (SSO intermediate,
     * off-host, auth-adjacent) leaves the set untouched. Only
     * [accountId] can change — other accounts' badges are isolated
     * from this account's navigation. Blank ids never badge.
     * Returns the input set itself when nothing changes, so callers
     * can cheaply detect no-ops.
     */
    fun applyLanding(
        expiredIds: Set<String>,
        accountId: String,
        landing: DashboardLanding,
    ): Set<String> {
        val id = accountId.trim()
        if (id.isEmpty()) return expiredIds
        return when (landing) {
            DashboardLanding.LOGIN ->
                if (id in expiredIds) expiredIds
                else normalizeExpiredIds(expiredIds + id)
            DashboardLanding.DASHBOARD ->
                if (id in expiredIds) expiredIds - id else expiredIds
            DashboardLanding.OTHER -> expiredIds
        }
    }

    /** [applyLanding] for a raw final [url] (classifies first). */
    fun applyNavigation(
        expiredIds: Set<String>,
        accountId: String,
        url: String?,
    ): Set<String> = applyLanding(expiredIds, accountId, classify(url))

    /**
     * Tolerant normalization for the persisted tail key: non-string
     * entries and blanks dropped, ids trimmed, duplicates removed
     * (first occurrence wins), capped at [MAX_EXPIRED_IDS]. Old
     * payloads without the key, or with a wrong-typed value, degrade
     * to the empty set — no account is badged by corrupt data.
     */
    fun normalizeExpiredIds(raw: Collection<*>?): Set<String> {
        if (raw.isNullOrEmpty()) return emptySet()
        val out = LinkedHashSet<String>()
        for (entry in raw) {
            val id = (entry as? String)?.trim().orEmpty()
            if (id.isEmpty()) continue
            out.add(id)
            if (out.size >= MAX_EXPIRED_IDS) break
        }
        return out
    }

    /**
     * Card badge visibility: badged when the persisted set names the
     * account, or when the account record itself already sits in the
     * core EXPIRED state (e.g. probed before this badge set existed,
     * so an install-over upgrade badges it without waiting for the
     * next login landing). [coreStateExpired] is the caller's
     * `loginState == LoginState.EXPIRED` check, kept as a Boolean so
     * this file stays dependency-free.
     */
    fun badgeVisible(
        expiredIds: Set<String>,
        accountId: String,
        coreStateExpired: Boolean,
    ): Boolean = coreStateExpired || accountId.trim() in expiredIds
}
