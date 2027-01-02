package io.github.cfmulti.cf_multi.ui

import io.github.cfmulti.cf_multi.core.LoginState
import io.github.cfmulti.cf_multi.core.OpenMode
import io.github.cfmulti.cf_multi.core.QuotaSummary
import io.github.cfmulti.cf_multi.core.SensitiveNavPolicy

/**
 * UI-side view models + gateways.
 *
 * The account/settings pages depend only on these small interfaces, never
 * on the encrypted core stores directly: MainActivity adapts
 * core.AccountStore / core.SettingsStore onto them (see the INTERFACES
 * addendum comment in MainActivity.kt). That keeps the pages pumpable in
 * Robolectric tests with in-memory fakes — the real stores sit behind
 * Android Keystore, which Robolectric cannot provide — and confines every
 * assumption about the core shard's API to one adapter in MainActivity.
 */

/** Display projection of core.Account (fields match lib/models.dart). */
data class AccountUi(
    val id: String,
    val name: String,
    val colorValue: Int,
    val loginState: LoginState = LoginState.UNKNOWN,
    val sortOrder: Int = 0,
    val emailHint: String? = null,
    val cfAccountId: String? = null,
    val note: String? = null,
    val openMode: OpenMode = OpenMode.HOME,
    val customOpenUrl: String? = null,
    val lastUrl: String? = null,
    /** User group （分组） for sectioned list display; null = ungrouped.
     *  Stored normalized (core Account.normalizeGroup, max 40 chars). */
    val group: String? = null,
) {
    val displayName: String get() = note?.trim()?.ifBlank { name } ?: name
    val avatarInitial: String get() {
        val s = displayName.trim(); if (s.isEmpty()) return ""
        return String(Character.toChars(Character.codePointAt(s, 0)))
    }
    /** First character for the avatar, or "" when unnamed (models.dart). */
    val initial: String
        get() {
            val trimmed = name.trim()
            if (trimmed.isEmpty()) return ""
            val cp = trimmed.codePointAt(0)
            return String(Character.toChars(cp))
        }
}

/** Display projection of core.Settings (fields match lib/store.dart). */
data class SettingsUi(
    val dashboardUrl: String = DEFAULT_DASHBOARD_URL,
    val userAgentOverride: String = "",
    /** 0 system, 1 light, 2 dark. */
    val themeModeIndex: Int = 0,
    val webViewPoolCap: Int = 4,
    /** Sensitive-area second confirmation (URL layer), default ON. */
    val sensitiveNavConfirmEnabled: Boolean = true,
    /** Custom sensitive patterns; null = defaults, [] = cleared. */
    val sensitiveNavPatterns: List<String>? = null,
    /** Page-layer injection skeleton: always false, row disabled. */
    val sensitivePageLayerInjectionEnabled: Boolean = false,
) {
    /** Effective sensitive patterns: defaults until customized. */
    val effectiveSensitiveNavPatterns: List<String>
        get() = sensitiveNavPatterns
            ?.let { SensitiveNavPolicy.sanitizePatterns(it) }
            ?: SensitiveNavPolicy.DEFAULT_PATTERNS

    companion object {
        const val DEFAULT_DASHBOARD_URL = "https://dash.cloudflare.com/"
    }
}

// Chinese login-state chip copy comes from core LoginState.label
// (models.dart LoginStateLabel; loginPending/error project to 未检测）.

/**
 * Account operations the list page needs (lib/store.dart AccountStore).
 * Implementations throw on persistence failure; the page surfaces the
 * exact Dart error copy and leaves records untouched.
 */
interface AccountGateway {
    /** All accounts, sorted by sortOrder ascending. */
    fun accounts(): List<AccountUi>
    fun byId(id: String): AccountUi?
    fun activeAccountId(): String?
    fun add(name: String, colorValue: Int, emailHint: String?,
            cfAccountId: String?): AccountUi
    fun update(account: AccountUi)
    fun delete(id: String)

    /** Persist a new display order; [orderedIds] is the full list. */
    fun reorder(orderedIds: List<String>)
    fun setActive(id: String?)

    /** Name / email hint / CF account id / group substring match,
     *  case-insensitive. */
    fun search(query: String): List<AccountUi>

    // ---- Phase 1: quota summaries / usage sort / groups -------------
    // Default implementations keep existing fakes and adapters
    // compiling; the host overrides them with the real stores.

    /** Cached quota summary per account id; missing/null = no data,
     *  the card renders no quota area at all. */
    fun quotaSummaries(): Map<String, QuotaSummary?> = emptyMap()

    /** Persisted "sort by usage" toggle for the account list. */
    fun sortByUsage(): Boolean = false
    fun setSortByUsage(v: Boolean) {}

    /** Persisted collapsed group names. The ungrouped section uses
     *  AccountListPage.UNGROUPED_KEY (a private-use sentinel), since
     *  core normalization drops blank names. */
    fun collapsedGroups(): Set<String> = emptySet()
    fun setCollapsedGroups(groups: Set<String>) {}

    /** Refresh quota/resources data for one group's accounts. */
    fun refreshGroup(accountIds: List<String>) {}
}

interface SettingsGateway {
    fun settings(): SettingsUi
    fun update(settings: SettingsUi)
}

/**
 * Dashboard entry point may only ever be an https Cloudflare host: an
 * editable arbitrary URL would let a lookalike page harvest credentials
 * typed into an account's isolated WebView (store.dart
 * isAllowedDashboardUrl, ported verbatim).
 */
fun isAllowedDashboardUrl(url: String): Boolean =
    io.github.cfmulti.cf_multi.core.isAllowedDashboardUrl(url)

/**
 * Callbacks handed to web.DashboardPage (see MainActivity addendum).
 * [onLoginStateChanged] lets the dashboard probe report back so the
 * account list chip stays current without the UI ever probing itself.
 */
data class DashboardCallbacks(
    val onBack: () -> Unit,
    val onLoginStateChanged: (accountId: String, state: LoginState) -> Unit,
)

/** Callbacks handed to importing.ImportPage (see MainActivity addendum). */
data class ImportCallbacks(
    /** Web-login / open-dashboard request for an account id. */
    val onOpenAccount: (accountId: String) -> Unit,
    /** Import mutated the account set; list page must refresh. */
    val onAccountsChanged: () -> Unit,
)
