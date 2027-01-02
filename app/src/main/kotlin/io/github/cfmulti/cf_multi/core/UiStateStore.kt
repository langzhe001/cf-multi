package io.github.cfmulti.cf_multi.core

import android.content.Context

/**
 * UI state persisted in the encrypted KV under key `ui-state.v1`
 * (native_bridge.dart:256-408). Payload:
 * `{"version":1,"activeAccountId":<id|null>}` plus appended
 * `sortByUsage` / `collapsedGroups` keys (see [UiState]) and the
 * `loginExpiredAccountIds` tail key (Phase 2 slice A, see
 * [LoginExpiry]). The tail key is owned by this store rather than
 * [UiState]: old payloads without it load as "nothing badged", old
 * builds ignore it, and the keys above are never reordered.
 *
 * On load, a stored active id that no longer resolves to an account is
 * dropped to null (never resurrects a deleted account as active); the
 * appended fields survive that validation untouched. A malformed
 * payload degrades to defaults, exactly as the Dart original did (it
 * only ever read `activeAccountId` if it was a String naming a live
 * account); corrupt ciphertext still throws earlier, in the KV layer.
 */
class UiStateStore(private val kv: KvStore) {

    constructor(context: Context) : this(EncryptedFileKvStore(context))

    @Volatile
    var state: UiState = UiState()
        private set

    val activeAccountId: String? get() = state.activeAccountId

    /** Account list sorted by quota usage (worst first). */
    val sortByUsage: Boolean get() = state.sortByUsage

    /** Group names collapsed in the account list. */
    val collapsedGroups: Set<String> get() = state.collapsedGroups

    /**
     * Accounts badged 登录已过期 (landed on the dashboard login
     * page; cleared by a later non-login dashboard landing). Kept
     * beside [state], not inside [UiState], so the persisted
     * [UiState] shape is untouched — see the class doc.
     */
    @Volatile
    var loginExpiredAccountIds: Set<String> = emptySet()
        private set

    /**
     * @param accountExists resolves a stored id against the loaded
     * accounts; ids that fail are dropped. The active id and the
     * login-expired ids are validated this way (a deleted account
     * must not resurrect as active or badged); sort/collapsed state
     * is preserved as stored (tolerantly parsed by
     * [UiState.fromJson]).
     */
    @Synchronized
    fun load(accountExists: (String) -> Boolean = { true }) {
        val raw = kv.read(UI_STATE_KEY)
        var loaded = UiState()
        var loadedExpired: Set<String> = emptySet()
        if (raw != null) {
            val decoded = try {
                MiniJson.parse(raw)
            } catch (e: IllegalArgumentException) {
                // Dart: jsonDecode would throw here and abort startup.
                // Keep that honesty for syntactically corrupt payloads.
                throw IllegalArgumentException("stored ui-state payload is malformed")
            }
            if (decoded is Map<*, *>) {
                val fields = LinkedHashMap<String, Any?>()
                for ((key, value) in decoded) {
                    if (key is String) fields[key] = value
                }
                loaded = UiState.fromJson(fields)
                // Appended tail key; absent/wrong-typed in old or
                // corrupt payloads degrades to "nothing badged".
                loadedExpired = LoginExpiry.normalizeExpiredIds(
                    fields[LOGIN_EXPIRED_KEY] as? List<*>,
                )
            }
        }
        val active = loaded.activeAccountId
            ?.takeIf { accountExists(it) }
        state = loaded.copy(activeAccountId = active)
        loginExpiredAccountIds =
            loadedExpired.filterTo(LinkedHashSet()) { accountExists(it) }
    }

    /**
     * Set + persist the active account, preserving sort/collapsed
     * state. On a write failure the previous value is restored in
     * memory and the error rethrown.
     */
    @Synchronized
    fun setActive(id: String?) {
        mutate(state.copy(activeAccountId = id))
    }

    /** Set + persist sort-by-usage; same rollback contract as [setActive]. */
    @Synchronized
    fun setSortByUsage(sortByUsage: Boolean) {
        mutate(state.copy(sortByUsage = sortByUsage))
    }

    /**
     * Set + persist collapsed group names (normalized/capped like
     * [UiState.fromJson]); same rollback contract as [setActive].
     */
    @Synchronized
    fun setCollapsedGroups(groups: Set<String>) {
        mutate(
            state.copy(
                collapsedGroups = UiState.normalizeCollapsedGroups(groups),
            ),
        )
    }

    /**
     * Badge/clear one account's 登录已过期 mark and persist it;
     * same rollback contract as [setActive]. Returns true only when
     * the set actually changed, so navigation callbacks that repeat
     * the same landing neither rewrite the payload nor refresh UI.
     * Blank ids are ignored (never badged).
     */
    @Synchronized
    fun setLoginExpired(id: String, expired: Boolean): Boolean {
        val next = LoginExpiry.applyLanding(
            loginExpiredAccountIds, id,
            if (expired) LoginExpiry.DashboardLanding.LOGIN
            else LoginExpiry.DashboardLanding.DASHBOARD,
        )
        if (next == loginExpiredAccountIds) return false
        mutate(state, next)
        return true
    }

    /** Rollback helper for [PersistentAccountStore]; does not persist,
     *  and preserves sort/collapsed state. */
    @Synchronized
    internal fun restoreActive(id: String?) {
        state = state.copy(activeAccountId = id)
    }

    /**
     * Apply + persist [next] (and [nextExpired]); no-op when both are
     * unchanged, rollback of both on failure. Every mutation goes
     * through here so no setter can clobber another field by
     * persisting a stale payload.
     */
    private fun mutate(
        next: UiState,
        nextExpired: Set<String> = loginExpiredAccountIds,
    ) {
        if (state == next && loginExpiredAccountIds == nextExpired) return
        val previous = state
        val previousExpired = loginExpiredAccountIds
        state = next
        loginExpiredAccountIds = nextExpired
        try {
            persist()
        } catch (e: Exception) {
            state = previous
            loginExpiredAccountIds = previousExpired
            throw e
        }
    }

    private fun persist() {
        // Tail key appended after every UiState key, sorted for a
        // stable payload; old builds ignore the unknown key.
        val payload = LinkedHashMap<String, Any?>(state.toJson())
        payload[LOGIN_EXPIRED_KEY] =
            LoginExpiry.normalizeExpiredIds(loginExpiredAccountIds).sorted()
        kv.write(UI_STATE_KEY, MiniJson.stringify(payload))
    }

    companion object {
        const val UI_STATE_KEY = "ui-state.v1"

        /** Appended tail key: badged 登录已过期 account ids. */
        const val LOGIN_EXPIRED_KEY = "loginExpiredAccountIds"
    }
}
