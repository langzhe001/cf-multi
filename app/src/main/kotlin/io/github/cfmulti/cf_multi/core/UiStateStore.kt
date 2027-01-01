package io.github.cfmulti.cf_multi.core

import android.content.Context

/**
 * UI state persisted in the encrypted KV under key `ui-state.v1`
 * (native_bridge.dart:256-408). Payload:
 * `{"version":1,"activeAccountId":<id|null>}`.
 *
 * On load, a stored active id that no longer resolves to an account is
 * dropped to null (never resurrects a deleted account as active). A
 * malformed payload degrades to no active account, exactly as the Dart
 * original did (it only ever read `activeAccountId` if it was a String
 * naming a live account); corrupt ciphertext still throws earlier, in
 * the KV layer.
 */
class UiStateStore(private val kv: KvStore) {

    constructor(context: Context) : this(EncryptedFileKvStore(context))

    @Volatile
    var state: UiState = UiState()
        private set

    val activeAccountId: String? get() = state.activeAccountId

    /**
     * @param accountExists resolves a stored id against the loaded
     * accounts; ids that fail are dropped.
     */
    @Synchronized
    fun load(accountExists: (String) -> Boolean = { true }) {
        val raw = kv.read(UI_STATE_KEY)
        var active: String? = null
        if (raw != null) {
            val decoded = try {
                MiniJson.parse(raw)
            } catch (e: IllegalArgumentException) {
                // Dart: jsonDecode would throw here and abort startup.
                // Keep that honesty for syntactically corrupt payloads.
                throw IllegalArgumentException("stored ui-state payload is malformed")
            }
            if (decoded is Map<*, *>) {
                val id = decoded["activeAccountId"] as? String
                if (id != null && accountExists(id)) active = id
            }
        }
        state = UiState(activeAccountId = active)
    }

    /**
     * Set + persist the active account. On a write failure the previous
     * value is restored in memory and the error rethrown.
     */
    @Synchronized
    fun setActive(id: String?) {
        if (state.activeAccountId == id) return
        val previous = state
        state = UiState(activeAccountId = id)
        try {
            persist()
        } catch (e: Exception) {
            state = previous
            throw e
        }
    }

    /** Rollback helper for [PersistentAccountStore]; does not persist. */
    @Synchronized
    internal fun restoreActive(id: String?) {
        state = UiState(activeAccountId = id)
    }

    private fun persist() {
        kv.write(UI_STATE_KEY, MiniJson.stringify(state.toJson()))
    }

    companion object {
        const val UI_STATE_KEY = "ui-state.v1"
    }
}
