package io.github.cfmulti.cf_multi.core

import android.content.Context

/**
 * UI state persisted in the encrypted KV under key `ui-state.v1`
 * (native_bridge.dart:256-408). Payload:
 * `{"version":1,"activeAccountId":<id|null>}` plus appended
 * `sortByUsage` / `collapsedGroups` keys (see [UiState]).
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
     * @param accountExists resolves a stored id against the loaded
     * accounts; ids that fail are dropped. Only the active id is
     * validated — sort/collapsed state is preserved as stored
     * (tolerantly parsed by [UiState.fromJson]).
     */
    @Synchronized
    fun load(accountExists: (String) -> Boolean = { true }) {
        val raw = kv.read(UI_STATE_KEY)
        var loaded = UiState()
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
            }
        }
        val active = loaded.activeAccountId
            ?.takeIf { accountExists(it) }
        state = loaded.copy(activeAccountId = active)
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

    /** Rollback helper for [PersistentAccountStore]; does not persist,
     *  and preserves sort/collapsed state. */
    @Synchronized
    internal fun restoreActive(id: String?) {
        state = state.copy(activeAccountId = id)
    }

    /** Apply + persist [next]; no-op when unchanged, rollback on failure. */
    private fun mutate(next: UiState) {
        if (state == next) return
        val previous = state
        state = next
        try {
            persist()
        } catch (e: Exception) {
            state = previous
            throw e
        }
    }

    private fun persist() {
        kv.write(UI_STATE_KEY, MiniJson.stringify(state.toJson()))
    }

    companion object {
        const val UI_STATE_KEY = "ui-state.v1"
    }
}
