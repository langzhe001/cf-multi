package io.github.cfmulti.cf_multi.core

import android.content.Context

/**
 * Settings persisted in the encrypted KV under key `settings.v1`
 * (native_bridge.dart PersistentSettingsStore). Payload is exactly
 * [CfSettings.toJson]: `{"dashboardUrl":...,"userAgentOverride":...,
 * "themeModeIndex":...}` — no version wrapper, matching the Flutter
 * build byte-for-byte at the JSON level.
 */
class SettingsStore(private val kv: KvStore) {

    constructor(context: Context) : this(EncryptedFileKvStore(context))

    @Volatile
    var settings: CfSettings = CfSettings()
        private set

    /** Invoked after a committed update, never on a no-op. */
    var onChanged: (() -> Unit)? = null

    @Synchronized
    fun load() {
        val raw = kv.read(SETTINGS_KEY)
        if (raw == null) {
            settings = CfSettings()
            return
        }
        val decoded = try {
            MiniJson.parse(raw)
        } catch (e: IllegalArgumentException) {
            throw IllegalArgumentException("stored settings payload is malformed")
        }
        @Suppress("UNCHECKED_CAST")
        val map = decoded as? Map<String, Any?>
            ?: throw IllegalArgumentException("stored settings payload is malformed")
        settings = CfSettings.fromJson(map)
    }

    /**
     * Persist first; only then render. A failed write throws and the
     * visible settings stay at the last actually-stored values.
     * Synchronized so a slow earlier write cannot land after a newer
     * one and resurrect stale settings.
     */
    @Synchronized
    fun update(newSettings: CfSettings) {
        if (newSettings == settings) return
        kv.write(SETTINGS_KEY, MiniJson.stringify(newSettings.toJson()))
        settings = newSettings
        onChanged?.invoke()
    }

    companion object {
        const val SETTINGS_KEY = "settings.v1"
    }
}
