package io.github.cfmulti.cf_multi.core

import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.hardware.biometrics.BiometricPrompt
import android.os.Build
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import java.net.URI
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Native password vault for Cloudflare login credentials (plan item 4).
 *
 * Storage: a dedicated encrypted KV key [VAULT_KEY] (`vault.v1`), physically
 * separate from `accounts.v1` account metadata, through the existing
 * [EncryptedFileKvStore] + single Keystore master key envelope
 * (AES-256-GCM, alias `cf-multi.master.v1`). Secrets never enter
 * `accounts.v1`, logs, or plain files.
 *
 * PQ-ready envelope: the stored JSON document is versioned and carries an
 * explicit key-encapsulation slot so a future post-quantum KEM can be added
 * without a format break:
 *
 * ```json
 * {"v":1,"kem":"none","cipher":"AES-256-GCM",
 *  "key":"keystore:cf-multi.master.v1","settings":{...},"entries":[...]}
 * ```
 *
 * `"kem":"none"` means exactly that: **this is NOT post-quantum encryption
 * today.** No KEM is performed; confidentiality rests on AES-256-GCM under
 * the Android Keystore master key. UI copy must say the same and must never
 * market the current build as post-quantum.
 *
 * Lock model: unlock state is memory-only (process death re-locks) and is
 * an access gate against someone opening the app on an unlocked phone; it
 * is not a second encryption layer. The app passphrase is stored only as a
 * PBKDF2-HMAC-SHA256 verifier hash, never in plaintext, and verifying it
 * does not derive any vault key.
 */

// ----------------------------------------------------------------------
// Model
// ----------------------------------------------------------------------

/** One Cloudflare credential set, bound to an account by [accountId]. */
data class VaultEntry(
    val accountId: String,
    val email: String = "",
    val password: String = "",
    /** Normalized Base32 TOTP secret, or "" when none is stored. */
    val totpSecret: String = "",
    val digits: Int = Totp.DEFAULT_DIGITS,
    val period: Int = Totp.DEFAULT_PERIOD_SECONDS,
    val algorithm: TotpAlgorithm = TotpAlgorithm.SHA1,
    val note: String = "",
    val updatedAt: Long = 0L,
) {
    val hasPassword: Boolean get() = password.isNotEmpty()
    val hasTotp: Boolean get() = totpSecret.isNotEmpty()

    /** Current TOTP code, or null when no secret is stored. */
    fun currentTotpCode(epochMillis: Long = System.currentTimeMillis()): String? =
        if (!hasTotp) null
        else Totp.codeFor(totpSecret, digits, period, algorithm, epochMillis)

    // Secrets must not leak through accidental string interpolation.
    override fun toString(): String =
        "VaultEntry(accountId=$accountId, email=$email, password=<redacted>, " +
            "totpSecret=<redacted>, digits=$digits, period=$period, " +
            "algorithm=$algorithm, note=$note, updatedAt=$updatedAt)"
}

/**
 * Vault security settings, persisted inside the vault document's settings
 * entry (never in `settings.v1` / `accounts.v1`).
 *
 * [autoLockMinutes]: 0 = lock as soon as the vault page is left,
 * 1/5/15 = minutes of inactivity, -1 = never auto-lock. Default 5.
 */
data class VaultSettings(
    val autoLockMinutes: Int = DEFAULT_AUTO_LOCK_MINUTES,
    /** FLAG_SECURE on vault surfaces (anti screenshot / recents preview). */
    val flagSecure: Boolean = true,
    /** Clear copied secrets from the clipboard after 15 seconds. */
    val clipboardAutoClear: Boolean = true,
    /** Submit the login form right after filling. Default off. */
    val autoSubmitAfterFill: Boolean = false,
) {
    init {
        require(autoLockMinutes in AUTO_LOCK_CHOICES) {
            "autoLockMinutes must be one of $AUTO_LOCK_CHOICES"
        }
    }

    companion object {
        const val DEFAULT_AUTO_LOCK_MINUTES = 5
        val AUTO_LOCK_CHOICES = listOf(0, 1, 5, 15, -1)
    }
}

/** Thrown when a secret-bearing operation runs while the vault is locked. */
class VaultLockedException : IllegalStateException("vault is locked")

enum class VaultImportStrategy { SKIP_CONFLICTS, OVERWRITE_CONFLICTS }

data class VaultImportResult(
    val imported: Int,
    val skippedConflicts: Int,
    val overwrittenConflicts: Int,
)

/**
 * Decrypted import payload awaiting the user's conflict decision. Holds
 * secrets in memory only; discard it promptly after applying/cancelling.
 */
class VaultImportPreview internal constructor(
    val totalEntries: Int,
    val newAccountIds: List<String>,
    val conflictAccountIds: List<String>,
    internal val entries: List<VaultEntry>,
) {
    override fun toString(): String =
        "VaultImportPreview(total=$totalEntries, new=${newAccountIds.size}, " +
            "conflicts=${conflictAccountIds.size})"
}

// ----------------------------------------------------------------------
// Store
// ----------------------------------------------------------------------

class VaultStore(
    private val kv: KvStore,
    /** Non-secret hint/guard store (legacy master envelope). */
    private val hintKv: KvStore? = null,
    /** Bound-key migration seam; null in host tests / legacy wiring. */
    private val keyMigration: VaultKeyMigration? = null,
    /** Signature self-check; throws VaultIntegrityException to refuse. */
    private val integrityCheck: (() -> Unit)? = null,
    // Clock last so trailing-lambda test wiring VaultStore(kv) { now }
    // keeps binding to the clock, not integrityCheck.
    private val clock: () -> Long = System::currentTimeMillis,
) {
    constructor(context: Context) : this(EncryptedFileKvStore(context))

    // Memory-only unlock state. Never persisted; process death re-locks.
    @Volatile
    private var unlockedAtMillis: Long = -1L

    @Volatile
    private var lastActivityMillis: Long = -1L

    // -- lock state -----------------------------------------------------

    val isUnlocked: Boolean
        get() {
            val unlockedAt = unlockedAtMillis
            if (unlockedAt < 0) return false
            val timeout = try {
                settings().autoLockMinutes
            } catch (e: Exception) {
                // Unreadable vault: fail closed.
                return false
            }
            // -1 = never (still capped by the bound-key auth window
            // once migrated). 0 = "lock on leave": a 60s hard window
            // so paths without a page detach (Dashboard fill) cannot
            // stay unlocked forever.
            if (timeout == -1) return true
            val idleMillis = clock() - maxOf(unlockedAt, lastActivityMillis)
            val windowMillis = if (timeout == 0) 60_000L else timeout * 60_000L
            return idleMillis < windowMillis
        }

    /**
     * Record a successful gate/passphrase unlock. Refuses (throws
     * [VaultIntegrityException]) when the signing-certificate
     * self-check fails; resets the failure throttle; then, on first
     * unlock after upgrade, migrates the document to the auth-bound
     * key (best-effort: failure leaves legacy ciphertext readable and
     * retries next unlock, never loses data).
     */
    @Synchronized
    fun markUnlocked() {
        integrityCheck?.invoke()
        val now = clock()
        unlockedAtMillis = now
        lastActivityMillis = now
        resetThrottle()
        migrateToBoundKeyIfNeeded()
    }

    private fun migrateToBoundKeyIfNeeded() {
        val migration = keyMigration ?: return
        if (migration.isMigrated || !migration.canBind) return
        try {
            val doc = loadDocument()
            migration.migrate(
                reencrypt = { saveDocument(doc) },
                verify = {
                    // Read back: after migration the envelope decrypts
                    // bound-only, so a successful load proves the new
                    // ciphertext is usable under fresh authentication.
                    try {
                        loadDocument().entries.size == doc.entries.size
                    } catch (e: Exception) {
                        false
                    }
                },
            )
        } catch (e: Exception) {
            // Migration is opportunistic; legacy path remains valid.
        }
    }

    // -- unlock-failure throttle (persisted in hint/guard store) -------

    @Synchronized
    fun throttleRemainingMillis(): Long {
        val state = loadThrottle()
        return UnlockThrottle.remainingMillis(state, clock())
    }

    /** Record a failed gate attempt (biometric/credential/passphrase). */
    @Synchronized
    fun recordUnlockFailure() {
        val next = UnlockThrottle.onFailure(loadThrottle(), clock())
        saveThrottle(next)
    }

    private fun resetThrottle() {
        saveThrottle(UnlockThrottle.onSuccess(clock()))
    }

    private fun loadThrottle(): UnlockThrottleState = try {
        UnlockThrottleState.decode(hintKv?.read(GUARD_KEY))
    } catch (e: Exception) {
        UnlockThrottleState()
    }

    private fun saveThrottle(state: UnlockThrottleState) {
        try {
            hintKv?.write(GUARD_KEY, state.encode())
        } catch (e: Exception) {
            // Throttle persistence is best-effort; in-process gate
            // lockout (platform) still applies.
        }
    }

    /** Lock immediately and drop the in-memory unlock state. */
    @Synchronized
    fun lock() {
        unlockedAtMillis = -1L
        lastActivityMillis = -1L
    }

    /** Note user activity, postponing the inactivity auto-lock. */
    @Synchronized
    fun touch() {
        if (unlockedAtMillis >= 0) lastActivityMillis = clock()
    }

    private fun requireUnlocked() {
        if (!isUnlocked) {
            lock()
            throw VaultLockedException()
        }
    }

    // -- settings (no secrets; readable while locked for page setup) ----

    @Synchronized
    fun settings(): VaultSettings = try {
        loadDocument().settings
    } catch (e: VaultAuthRequiredException) {
        // Bound key needs fresh auth while locked: non-secret hint.
        loadHint()?.settings ?: VaultSettings()
    }

    /** Change security settings. Requires an unlocked vault. */
    @Synchronized
    fun updateSettings(newSettings: VaultSettings) {
        requireUnlocked()
        val doc = loadDocument()
        saveDocument(doc.copy(settings = newSettings))
        touch()
    }

    /** True when an app-passphrase verifier is stored. */
    @Synchronized
    fun hasPassphrase(): Boolean = try {
        loadDocument().passphraseVerifier != null
    } catch (e: VaultAuthRequiredException) {
        loadHint()?.hasPassphrase ?: false
    }

    /**
     * First-run state: no entries and no passphrase yet. The UI may offer
     * one-time setup ([setupPassphraseAndUnlock]) instead of a gate prompt
     * that could never succeed on a device without biometrics/credential.
     */
    @Synchronized
    fun needsSetup(): Boolean = try {
        val doc = loadDocument()
        doc.entries.isEmpty() && doc.passphraseVerifier == null
    } catch (e: VaultAuthRequiredException) {
        val hint = loadHint()
        hint == null || (hint.entryIds.isEmpty() && !hint.hasPassphrase)
    }

    // -- entries (unlocked only) -----------------------------------------

    @Synchronized
    fun entries(): List<VaultEntry> {
        requireUnlocked()
        return loadDocument().entries
    }

    @Synchronized
    fun entryFor(accountId: String): VaultEntry? {
        requireUnlocked()
        return loadDocument().entries.firstOrNull { it.accountId == accountId }
    }

    /**
     * True when a credential exists for [accountId]. Exposes existence
     * only (for showing a fill affordance); never returns secret material
     * and is safe to call while locked.
     */
    @Synchronized
    fun hasEntry(accountId: String): Boolean = try {
        loadDocument().entries.any { it.accountId == accountId }
    } catch (e: VaultAuthRequiredException) {
        loadHint()?.entryIds?.contains(accountId) ?: false
    } catch (e: Exception) {
        false
    }

    /**
     * True when a TOTP secret exists for [accountId]. Existence only
     * (for arming the dashboard code-step fill bar); never returns the
     * secret and is safe to call while locked.
     */
    @Synchronized
    fun hasTotpEntry(accountId: String): Boolean = try {
        loadDocument().entries.any { it.accountId == accountId && it.hasTotp }
    } catch (e: VaultAuthRequiredException) {
        loadHint()?.totpEntryIds?.contains(accountId) ?: false
    } catch (e: Exception) {
        false
    }

    /**
     * Insert or replace the entry for its accountId, stamping
     * [VaultEntry.updatedAt] with the current time. The TOTP secret is
     * normalized (or parsed when an `otpauth://` URI is pasted into it,
     * adopting its digits/period/algorithm).
     */
    @Synchronized
    fun upsert(entry: VaultEntry): VaultEntry {
        requireUnlocked()
        val normalized = normalizeEntry(entry).copy(updatedAt = clock())
        val doc = loadDocument()
        val next = doc.entries.toMutableList()
        val index = next.indexOfFirst { it.accountId == normalized.accountId }
        if (index >= 0) next[index] = normalized else next.add(normalized)
        saveDocument(doc.copy(entries = next))
        touch()
        return normalized
    }

    @Synchronized
    fun remove(accountId: String): Boolean {
        requireUnlocked()
        val doc = loadDocument()
        val next = doc.entries.filterNot { it.accountId == accountId }
        if (next.size == doc.entries.size) return false
        saveDocument(doc.copy(entries = next))
        touch()
        return true
    }

    /** Delete the whole vault document and lock. Requires unlocked. */
    @Synchronized
    fun clear() {
        requireUnlocked()
        try { hintKv?.delete(HINT_KEY) } catch (e: Exception) { }
        kv.delete(VAULT_KEY)
        lock()
    }

    // -- app passphrase verifier (hash only, never plaintext) ------------

    /**
     * Set/replace the fallback app passphrase. Only a PBKDF2-HMAC-SHA256
     * verifier (salt + derived hash) is stored; the passphrase itself is
     * never persisted and does not encrypt the vault.
     */
    @Synchronized
    fun setPassphrase(passphrase: String) {
        requireUnlocked()
        enforceAppPassphrasePolicy(passphrase)
        val doc = loadDocument()
        saveDocument(doc.copy(passphraseVerifier = newVerifier(passphrase)))
        touch()
    }

    @Synchronized
    fun removePassphrase() {
        requireUnlocked()
        val doc = loadDocument()
        saveDocument(doc.copy(passphraseVerifier = null))
        touch()
    }

    /**
     * Constant-time verifier check. False when no passphrase is set.
     * Throws [VaultThrottledException] inside a failure-throttle
     * window; failures are recorded persistently, success resets.
     */
    @Synchronized
    fun verifyPassphrase(passphrase: String): Boolean {
        val remaining = throttleRemainingMillis()
        if (remaining > 0) throw VaultThrottledException(remaining)
        val verifier = loadDocument().passphraseVerifier ?: return false
        val candidate = PassphraseEnvelope.deriveKey(
            passphrase, verifier.salt, verifier.iterations,
        )
        val ok = try {
            MessageDigest.isEqual(candidate, verifier.hash)
        } finally {
            Wipe.bytes(candidate)
        }
        if (ok) resetThrottle() else recordUnlockFailure()
        return ok
    }

    /**
     * One-time first-run setup: only valid while [needsSetup]. Sets the
     * passphrase verifier and unlocks, so a device with no biometric or
     * device credential is never locked out of an empty vault.
     */
    @Synchronized
    fun setupPassphraseAndUnlock(passphrase: String) {
        enforceAppPassphrasePolicy(passphrase)
        val doc = loadDocument()
        check(doc.entries.isEmpty() && doc.passphraseVerifier == null) {
            "vault is already set up"
        }
        saveDocument(doc.copy(passphraseVerifier = newVerifier(passphrase)))
        markUnlocked()
    }

    private fun enforceAppPassphrasePolicy(passphrase: String) {
        require(passphrase.length >= MIN_APP_PASSPHRASE_LENGTH) {
            "app passphrase must be at least $MIN_APP_PASSPHRASE_LENGTH characters"
        }
        require(!passphrase.all { it == passphrase[0] }) {
            "app passphrase must not be a single repeated character"
        }
    }

    private fun newVerifier(passphrase: String): PassphraseVerifier {
        val salt = ByteArray(PassphraseEnvelope.SALT_BYTES)
            .also { SecureRandom().nextBytes(it) }
        val hash = PassphraseEnvelope.deriveKey(
            passphrase, salt, PassphraseEnvelope.DEFAULT_ITERATIONS,
        )
        return PassphraseVerifier(
            iterations = PassphraseEnvelope.DEFAULT_ITERATIONS,
            salt = salt,
            hash = hash,
        )
    }

    // -- encrypted export / import ----------------------------------------
    //
    // This is the ONLY export path that contains credentials, wrapped in
    // the existing PassphraseEnvelope (passphrase >= 12, PBKDF2 310k,
    // AES-256-GCM). The account-metadata export must never include vault
    // content; the two paths stay separate in code and UI copy.

    @Synchronized
    fun exportEncrypted(passphrase: String): String {
        requireUnlocked()
        val doc = loadDocument()
        val payload = linkedMapOf<String, Any?>(
            "format" to EXPORT_FORMAT,
            "v" to DOCUMENT_VERSION,
            // PQ-ready slot, explicitly none: not post-quantum (see header).
            "kem" to KEM_NONE,
            "exportedAt" to clock(),
            "entries" to doc.entries.map { entryToJson(it) },
        )
        touch()
        return PassphraseEnvelope.encrypt(MiniJson.stringify(payload), passphrase)
    }

    /**
     * Decrypt an export for preview without mutating the vault. Wrong
     * passphrase / tampered file throws [NativeCryptoException] from
     * [PassphraseEnvelope]; a structurally invalid payload throws
     * [IllegalArgumentException]. Neither message contains secret material.
     */
    @Synchronized
    fun previewImport(envelopeText: String, passphrase: String): VaultImportPreview {
        requireUnlocked()
        val plaintext = PassphraseEnvelope.decrypt(envelopeText.trim(), passphrase)
        val root = try {
            MiniJson.parseObject(plaintext)
        } catch (e: IllegalArgumentException) {
            throw IllegalArgumentException("vault backup payload is malformed")
        }
        if (root["format"] != EXPORT_FORMAT) {
            throw IllegalArgumentException("not a vault backup file")
        }
        val version = (root["v"] as? Long)
            ?: throw IllegalArgumentException("vault backup payload is malformed")
        if (version != DOCUMENT_VERSION.toLong()) {
            throw IllegalArgumentException("unsupported vault backup version")
        }
        // A future KEM would be named here; unknown values fail closed
        // rather than silently treating the payload as plain AES output.
        if (root["kem"] != KEM_NONE) {
            throw IllegalArgumentException("unsupported vault backup kem")
        }
        val rawEntries = root["entries"] as? List<*>
            ?: throw IllegalArgumentException("vault backup payload is malformed")
        require(rawEntries.size <= MAX_ENTRIES) { "vault backup has too many entries" }
        val incoming = rawEntries.map { raw ->
            @Suppress("UNCHECKED_CAST")
            val map = raw as? Map<String, Any?>
                ?: throw IllegalArgumentException("vault backup entry is malformed")
            normalizeEntry(entryFromJson(map))
        }
        require(incoming.map { it.accountId }.distinct().size == incoming.size) {
            "vault backup contains duplicate account entries"
        }
        val existingIds = loadDocument().entries.map { it.accountId }.toSet()
        touch()
        return VaultImportPreview(
            totalEntries = incoming.size,
            newAccountIds = incoming.map { it.accountId }
                .filter { it !in existingIds },
            conflictAccountIds = incoming.map { it.accountId }
                .filter { it in existingIds },
            entries = incoming,
        )
    }

    /** Apply a previewed import with the user's conflict strategy. */
    @Synchronized
    fun applyImport(
        preview: VaultImportPreview,
        strategy: VaultImportStrategy,
    ): VaultImportResult {
        requireUnlocked()
        val doc = loadDocument()
        val next = doc.entries.toMutableList()
        var imported = 0
        var skipped = 0
        var overwritten = 0
        for (entry in preview.entries) {
            val index = next.indexOfFirst { it.accountId == entry.accountId }
            when {
                index < 0 -> {
                    next.add(entry)
                    imported++
                }
                strategy == VaultImportStrategy.OVERWRITE_CONFLICTS -> {
                    next[index] = entry
                    overwritten++
                }
                else -> skipped++
            }
        }
        require(next.size <= MAX_ENTRIES) { "vault has too many entries" }
        saveDocument(doc.copy(entries = next))
        touch()
        return VaultImportResult(imported, skipped, overwritten)
    }

    // -- document codec ----------------------------------------------------

    private data class PassphraseVerifier(
        val iterations: Int,
        val salt: ByteArray,
        val hash: ByteArray,
    )

    private data class VaultDocument(
        val settings: VaultSettings = VaultSettings(),
        val passphraseVerifier: PassphraseVerifier? = null,
        val entries: List<VaultEntry> = emptyList(),
    )

    private fun loadDocument(): VaultDocument {
        val raw = kv.read(VAULT_KEY) ?: return VaultDocument()
        val root = try {
            MiniJson.parseObject(raw)
        } catch (e: IllegalArgumentException) {
            throw IllegalArgumentException("stored vault payload is malformed")
        }
        val version = root["v"] as? Long
            ?: throw IllegalArgumentException("stored vault payload is malformed")
        if (version != DOCUMENT_VERSION.toLong()) {
            throw IllegalArgumentException("unsupported vault document version")
        }
        // PQ-ready slot: only "none" exists today (NOT post-quantum).
        // Anything else fails closed instead of being misread as AES-only.
        if (root["kem"] != KEM_NONE) {
            throw IllegalArgumentException("unsupported vault kem")
        }
        val settingsMap = root["settings"] as? Map<*, *>
        val settings = VaultSettings(
            autoLockMinutes = ((settingsMap?.get("autoLockMinutes") as? Long)
                ?.toInt()?.takeIf { it in VaultSettings.AUTO_LOCK_CHOICES }
                ?: VaultSettings.DEFAULT_AUTO_LOCK_MINUTES),
            flagSecure = settingsMap?.get("flagSecure") as? Boolean ?: true,
            clipboardAutoClear =
                settingsMap?.get("clipboardAutoClear") as? Boolean ?: true,
            autoSubmitAfterFill =
                settingsMap?.get("autoSubmitAfterFill") as? Boolean ?: false,
        )
        val verifier = (settingsMap?.get("passphraseVerifier") as? Map<*, *>)
            ?.let { map ->
                val iterations = (map["iterations"] as? Long)?.toInt()
                    ?: throw IllegalArgumentException("stored vault verifier is malformed")
                if (iterations < PassphraseEnvelope.MIN_ITERATIONS ||
                    iterations > PassphraseEnvelope.MAX_ITERATIONS
                ) {
                    throw IllegalArgumentException("stored vault verifier is malformed")
                }
                val salt = decodeVerifierField(map["salt"])
                val hash = decodeVerifierField(map["hash"])
                if (salt.size < PassphraseEnvelope.SALT_BYTES ||
                    salt.size > PassphraseEnvelope.MAX_SALT_BYTES ||
                    hash.size != PassphraseEnvelope.KEY_BYTES
                ) {
                    throw IllegalArgumentException("stored vault verifier is malformed")
                }
                PassphraseVerifier(iterations, salt, hash)
            }
        val rawEntries = root["entries"] as? List<*>
            ?: throw IllegalArgumentException("stored vault payload is malformed")
        require(rawEntries.size <= MAX_ENTRIES) { "stored vault has too many entries" }
        val entries = rawEntries.map { rawEntry ->
            @Suppress("UNCHECKED_CAST")
            val map = rawEntry as? Map<String, Any?>
                ?: throw IllegalArgumentException("stored vault entry is malformed")
            normalizeEntry(entryFromJson(map))
        }
        require(entries.map { it.accountId }.distinct().size == entries.size) {
            "stored vault contains duplicate account entries"
        }
        return VaultDocument(settings, verifier, entries)
    }

    private fun decodeVerifierField(value: Any?): ByteArray {
        val text = value as? String
            ?: throw IllegalArgumentException("stored vault verifier is malformed")
        return try {
            Base64Codec.decode(text)
        } catch (e: IllegalArgumentException) {
            throw IllegalArgumentException("stored vault verifier is malformed")
        }
    }

    private fun saveDocument(doc: VaultDocument) {
        val settingsJson = linkedMapOf<String, Any?>(
            "autoLockMinutes" to doc.settings.autoLockMinutes,
            "flagSecure" to doc.settings.flagSecure,
            "clipboardAutoClear" to doc.settings.clipboardAutoClear,
            "autoSubmitAfterFill" to doc.settings.autoSubmitAfterFill,
            "passphraseVerifier" to doc.passphraseVerifier?.let { verifier ->
                linkedMapOf<String, Any?>(
                    "kdf" to PassphraseEnvelope.KDF_ALGORITHM,
                    "iterations" to verifier.iterations,
                    "salt" to Base64Codec.encode(verifier.salt),
                    "hash" to Base64Codec.encode(verifier.hash),
                )
            },
        )
        val root = linkedMapOf<String, Any?>(
            "v" to DOCUMENT_VERSION,
            // PQ-ready envelope slot. "none" = no KEM performed; the
            // document is AES-256-GCM only and NOT post-quantum.
            "kem" to KEM_NONE,
            "cipher" to "AES-256-GCM",
            "key" to "keystore:${KeystoreEnvelope.KEY_ALIAS}",
            "settings" to settingsJson,
            "entries" to doc.entries.map { entryToJson(it) },
        )
        kv.write(VAULT_KEY, MiniJson.stringify(root))
        saveHint(doc)
    }

    // -- non-secret hint (locked-state metadata only) ------------------
    // Settings, passphrase existence, and entry accountIds (already
    // present in accounts.v1) so the locked page and fill affordance
    // work while the bound key awaits fresh authentication. Contains
    // NO password/TOTP/verifier material; stored under the legacy
    // master envelope like other metadata.

    private data class VaultHint(
        val settings: VaultSettings,
        val hasPassphrase: Boolean,
        val entryIds: Set<String>,
        val totpEntryIds: Set<String>,
    )

    private fun saveHint(doc: VaultDocument) {
        val store = hintKv ?: return
        try {
            val root = linkedMapOf<String, Any?>(
                "v" to 1,
                "autoLockMinutes" to doc.settings.autoLockMinutes,
                "flagSecure" to doc.settings.flagSecure,
                "clipboardAutoClear" to doc.settings.clipboardAutoClear,
                "autoSubmitAfterFill" to doc.settings.autoSubmitAfterFill,
                "hasPassphrase" to (doc.passphraseVerifier != null),
                "entryIds" to doc.entries.map { it.accountId },
                "totpEntryIds" to doc.entries.filter { it.hasTotp }
                    .map { it.accountId },
            )
            store.write(HINT_KEY, MiniJson.stringify(root))
        } catch (e: Exception) {
            // Hint is an availability aid, never a correctness input
            // for secret-bearing operations.
        }
    }

    private fun loadHint(): VaultHint? {
        val raw = try {
            hintKv?.read(HINT_KEY)
        } catch (e: Exception) {
            null
        } ?: return null
        return try {
            val root = MiniJson.parseObject(raw)
            fun ids(key: String): Set<String> =
                (root[key] as? List<*>)?.filterIsInstance<String>()
                    ?.take(MAX_ENTRIES)?.toSet() ?: emptySet()
            VaultHint(
                settings = VaultSettings(
                    autoLockMinutes = ((root["autoLockMinutes"] as? Long)
                        ?.toInt()?.takeIf { it in VaultSettings.AUTO_LOCK_CHOICES }
                        ?: VaultSettings.DEFAULT_AUTO_LOCK_MINUTES),
                    flagSecure = root["flagSecure"] as? Boolean ?: true,
                    clipboardAutoClear =
                        root["clipboardAutoClear"] as? Boolean ?: true,
                    autoSubmitAfterFill =
                        root["autoSubmitAfterFill"] as? Boolean ?: false,
                ),
                hasPassphrase = root["hasPassphrase"] as? Boolean ?: false,
                entryIds = ids("entryIds"),
                totpEntryIds = ids("totpEntryIds"),
            )
        } catch (e: Exception) {
            null
        }
    }

    private fun entryToJson(entry: VaultEntry): Map<String, Any?> =
        linkedMapOf(
            "accountId" to entry.accountId,
            "email" to entry.email,
            "password" to entry.password,
            "totpSecret" to entry.totpSecret,
            "digits" to entry.digits,
            "period" to entry.period,
            "algorithm" to entry.algorithm.wireName,
            "note" to entry.note,
            "updatedAt" to entry.updatedAt,
        )

    private fun entryFromJson(map: Map<String, Any?>): VaultEntry {
        fun stringField(key: String): String = when (val value = map[key]) {
            null -> ""
            is String -> value
            else -> throw IllegalArgumentException("vault entry field is malformed")
        }
        fun longField(key: String, default: Long): Long = when (val value = map[key]) {
            null -> default
            is Long -> value
            else -> throw IllegalArgumentException("vault entry field is malformed")
        }
        return VaultEntry(
            accountId = stringField("accountId"),
            email = stringField("email"),
            password = stringField("password"),
            totpSecret = stringField("totpSecret"),
            digits = longField("digits", Totp.DEFAULT_DIGITS.toLong()).toInt(),
            period = longField("period", Totp.DEFAULT_PERIOD_SECONDS.toLong()).toInt(),
            algorithm = TotpAlgorithm.fromWireName(stringField("algorithm"))
                ?: TotpAlgorithm.SHA1,
            note = stringField("note"),
            updatedAt = longField("updatedAt", 0L),
        )
    }

    /**
     * Validate + normalize an entry from UI/import/storage. Messages are
     * static and never echo secret values.
     */
    private fun normalizeEntry(entry: VaultEntry): VaultEntry {
        val accountId = entry.accountId.trim()
        require(accountId.isNotEmpty() && accountId.length <= MAX_ACCOUNT_ID_LENGTH) {
            "vault entry accountId is invalid"
        }
        val email = entry.email.trim()
        require(email.length <= MAX_EMAIL_LENGTH) { "vault entry email is too long" }
        require(entry.password.length <= MAX_PASSWORD_LENGTH) {
            "vault entry password is too long"
        }
        require(entry.note.length <= MAX_NOTE_LENGTH) { "vault entry note is too long" }

        var digits = entry.digits
        var period = entry.period
        var algorithm = entry.algorithm
        val secretInput = entry.totpSecret.trim()
        val secret = when {
            secretInput.isEmpty() -> ""
            secretInput.lowercase().startsWith("otpauth://") -> {
                val parsed = Totp.parseOtpAuth(secretInput)
                digits = parsed.digits
                period = parsed.periodSeconds
                algorithm = parsed.algorithm
                parsed.secretBase32
            }
            else -> Totp.normalizeSecret(secretInput)
        }
        require(secret.length <= MAX_SECRET_LENGTH) { "vault entry secret is too long" }
        if (secret.isNotEmpty()) Totp.decodeBase32(secret).fill(0)
        Totp.requireValidDigits(digits)
        Totp.requireValidPeriod(period)
        return entry.copy(
            accountId = accountId,
            email = email,
            totpSecret = secret,
            digits = digits,
            period = period,
            algorithm = algorithm,
            note = entry.note.trim(),
        )
    }

    companion object {
        /** Encrypted KV key; separate from `accounts.v1` metadata. */
        const val VAULT_KEY = "vault.v1"
        const val HINT_KEY = "vault-hint.v1"
        const val GUARD_KEY = "vault-guard.v1"
        const val DOCUMENT_VERSION = 1

        /** PQ-ready KEM slot value. "none" = NOT post-quantum today. */
        const val KEM_NONE = "none"
        const val EXPORT_FORMAT = "cf-multi.vault"
        const val MIN_APP_PASSPHRASE_LENGTH = 8
        const val MAX_ENTRIES = 1000
        private const val MAX_ACCOUNT_ID_LENGTH = 128
        private const val MAX_EMAIL_LENGTH = 254
        private const val MAX_PASSWORD_LENGTH = 1024
        private const val MAX_SECRET_LENGTH = 256
        private const val MAX_NOTE_LENGTH = 2000
    }
}

// ----------------------------------------------------------------------
// Unlock gate
// ----------------------------------------------------------------------

enum class VaultGateAvailability {
    /** API 28+ framework BiometricPrompt will be attempted. */
    BIOMETRIC,

    /** API 23-27 (or no biometric) device-credential confirmation. */
    DEVICE_CREDENTIAL,

    /** Only the app passphrase can unlock. */
    PASSPHRASE_ONLY,

    /** No gate and no passphrase: vault cannot be unlocked as-is. */
    NONE,
}

/**
 * Unlock-gate abstraction. Implementations report through [onResult]:
 * `(true, null)` on success, `(false, message)` on failure. The special
 * message [ERROR_PASSPHRASE_FALLBACK] means "no platform gate available,
 * offer the app passphrase instead". The host must forward
 * `onActivityResult` to [handleActivityResult] (device-credential path).
 */
interface VaultUnlockGate {
    fun availability(activity: Activity): VaultGateAvailability

    fun authenticate(
        activity: Activity,
        title: String,
        subtitle: String,
        onResult: (success: Boolean, error: String?) -> Unit,
    )

    /** Returns true when the result belonged to this gate. */
    fun handleActivityResult(requestCode: Int, resultCode: Int): Boolean = false

    companion object {
        const val ERROR_PASSPHRASE_FALLBACK = "passphrase-fallback"
        const val REQUEST_CONFIRM_CREDENTIAL = 0xCF01
    }
}

/**
 * Framework-only gate, zero dependencies (no androidx.biometric):
 * API 28+ `android.hardware.biometrics.BiometricPrompt` with a negative
 * button that falls back to the app passphrase; API 23-27
 * `KeyguardManager.createConfirmDeviceCredentialIntent`; otherwise the
 * app-passphrase fallback. Requires the normal `USE_BIOMETRIC` permission
 * in the manifest for the API 28+ path (coordinator wiring); without it
 * the prompt errors and the passphrase fallback is offered.
 */
class AndroidVaultUnlockGate(private val vault: VaultStore) : VaultUnlockGate {

    private var pendingResult: ((Boolean, String?) -> Unit)? = null

    override fun availability(activity: Activity): VaultGateAvailability = when {
        Build.VERSION.SDK_INT >= 28 -> VaultGateAvailability.BIOMETRIC
        isDeviceSecure(activity) -> VaultGateAvailability.DEVICE_CREDENTIAL
        vault.hasPassphrase() -> VaultGateAvailability.PASSPHRASE_ONLY
        else -> VaultGateAvailability.NONE
    }

    override fun authenticate(
        activity: Activity,
        title: String,
        subtitle: String,
        onResult: (success: Boolean, error: String?) -> Unit,
    ) {
        when {
            Build.VERSION.SDK_INT >= 28 ->
                authenticateBiometric(activity, title, subtitle, onResult)
            isDeviceSecure(activity) ->
                authenticateDeviceCredential(activity, title, subtitle, onResult)
            else -> onResult(false, VaultUnlockGate.ERROR_PASSPHRASE_FALLBACK)
        }
    }

    private fun isDeviceSecure(activity: Activity): Boolean = try {
        val keyguard = activity.getSystemService(Context.KEYGUARD_SERVICE)
            as? KeyguardManager
        keyguard?.isDeviceSecure == true
    } catch (e: Exception) {
        false
    }

    private fun authenticateBiometric(
        activity: Activity,
        title: String,
        subtitle: String,
        onResult: (Boolean, String?) -> Unit,
    ) {
        // Guarded by the SDK check in authenticate(); BiometricPrompt is
        // API 28+. The negative button is the passphrase fallback entry.
        val prompt = BiometricPrompt.Builder(activity)
            .setTitle(title)
            .setSubtitle(subtitle)
            .setNegativeButton(
                "使用应用口令",
                { runnable -> Handler(Looper.getMainLooper()).post(runnable) },
            ) { _, _ ->
                onResult(false, VaultUnlockGate.ERROR_PASSPHRASE_FALLBACK)
            }
            .build()
        val callback = object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(
                result: BiometricPrompt.AuthenticationResult?,
            ) {
                onResult(true, null)
            }

            override fun onAuthenticationError(errorCode: Int, errString: CharSequence?) {
                // Negative-button / no-hardware / not-enrolled / lockout all
                // land here; the UI offers the passphrase when one is set.
                if (vault.hasPassphrase() ||
                    errorCode == 13 /* BIOMETRIC_ERROR_NEGATIVE_BUTTON: no framework constant */
                ) {
                    onResult(false, VaultUnlockGate.ERROR_PASSPHRASE_FALLBACK)
                } else {
                    onResult(false, errString?.toString() ?: "生物识别不可用")
                }
            }

            override fun onAuthenticationFailed() {
                // Single failed attempt; the prompt stays up for retry.
            }
        }
        try {
            prompt.authenticate(
                CancellationSignal(),
                { runnable -> Handler(Looper.getMainLooper()).post(runnable) },
                callback,
            )
        } catch (e: Exception) {
            onResult(false, VaultUnlockGate.ERROR_PASSPHRASE_FALLBACK)
        }
    }

    @Suppress("DEPRECATION")
    private fun authenticateDeviceCredential(
        activity: Activity,
        title: String,
        subtitle: String,
        onResult: (Boolean, String?) -> Unit,
    ) {
        val keyguard = activity.getSystemService(Context.KEYGUARD_SERVICE)
            as? KeyguardManager
        val intent: Intent? = keyguard?.createConfirmDeviceCredentialIntent(
            title, subtitle,
        )
        if (intent == null) {
            onResult(false, VaultUnlockGate.ERROR_PASSPHRASE_FALLBACK)
            return
        }
        pendingResult = onResult
        try {
            activity.startActivityForResult(
                intent, VaultUnlockGate.REQUEST_CONFIRM_CREDENTIAL,
            )
        } catch (e: Exception) {
            pendingResult = null
            onResult(false, VaultUnlockGate.ERROR_PASSPHRASE_FALLBACK)
        }
    }

    override fun handleActivityResult(requestCode: Int, resultCode: Int): Boolean {
        if (requestCode != VaultUnlockGate.REQUEST_CONFIRM_CREDENTIAL) return false
        val callback = pendingResult ?: return false
        pendingResult = null
        if (resultCode == Activity.RESULT_OK) {
            callback(true, null)
        } else if (vault.hasPassphrase()) {
            callback(false, VaultUnlockGate.ERROR_PASSPHRASE_FALLBACK)
        } else {
            callback(false, "设备凭据验证未通过")
        }
        return true
    }
}

// ----------------------------------------------------------------------
// WebView autofill helpers (pure; coordinator injects the script)
// ----------------------------------------------------------------------

/**
 * Fill-script builders for the app's own WebView. Hard anti-phishing line:
 * filling is only allowed on the exact host `dash.cloudflare.com` over
 * https on a login path. Scripts only set field values and dispatch
 * `input`/`change` events; they read nothing back, submit nothing unless
 * explicitly asked, and must never be logged (they contain the secret).
 */
object VaultAutofill {
    const val FILL_HOST = "dash.cloudflare.com"

    /**
     * Code-step detection outcome. [CONFIDENT] may offer the fill bar
     * with an inject action; [UNCERTAIN] may only show a manual-copy
     * hint (never inject); [NONE] shows nothing.
     */
    enum class TotpDetection { NONE, UNCERTAIN, CONFIDENT }

    private fun parseFillUri(url: String?): URI? {
        if (url.isNullOrBlank()) return null
        val uri = try {
            URI(url.trim())
        } catch (e: Exception) {
            return null
        }
        if (!"https".equals(uri.scheme, ignoreCase = true)) return null
        // Exact host only: no subdomains, no suffix lookalikes, no userinfo
        // trick (dash.cloudflare.com@evil.example parses host as evil).
        if (!FILL_HOST.equals(uri.host, ignoreCase = true)) return null
        if (uri.userInfo != null) return null
        if (uri.port != -1 && uri.port != 443) return null
        return uri
    }

    private fun isLoginPath(path: String): Boolean =
        path == "/login" || path.startsWith("/login/") ||
            path.endsWith("/login") || path.contains("/login/")

    fun isAllowedFillUrl(url: String?): Boolean {
        val uri = parseFillUri(url) ?: return false
        return isLoginPath((uri.path ?: "").lowercase())
    }

    /**
     * Exact-host gate for the TOTP step. The code step may live on a
     * non-login path (or an SPA transition that keeps the login path),
     * so the path is judged by [totpDetection] instead of here; the
     * host/scheme/port/userinfo line is identical to password fill.
     */
    fun isAllowedTotpHostUrl(url: String?): Boolean = parseFillUri(url) != null

    /** Path segments that name a two-factor step on the exact host. */
    fun isLikelyTotpPath(url: String?): Boolean {
        val uri = parseFillUri(url) ?: return false
        val path = (uri.path ?: "").lowercase()
        return path.split('/').any { segment ->
            segment in TOTP_PATH_SEGMENTS ||
                segment.contains("two-factor") ||
                segment.contains("two_factor") ||
                segment.contains("one-time") ||
                segment.contains("verification-code")
        }
    }

    private val TOTP_PATH_SEGMENTS = setOf(
        "2fa", "totp", "otp", "mfa", "authenticator", "verification",
        "verify-code", "two-factor", "two_factor", "one-time-code",
    )

    /**
     * Combine the URL with the [buildTotpProbeScript] result
     * ("strong" / "weak" / "none", as returned JSON-quoted by
     * evaluateJavascript). Injection is allowed only on [CONFIDENT]:
     * explicit OTP input semantics on the exact host, or a generic
     * code input on a two-factor path. Anything weaker degrades to a
     * manual-copy hint; off-host is always [TotpDetection.NONE].
     */
    fun totpDetection(url: String?, probeResult: String?): TotpDetection {
        if (!isAllowedTotpHostUrl(url)) return TotpDetection.NONE
        val probe = probeResult?.trim()?.trim('"')?.lowercase()
        val likelyPath = isLikelyTotpPath(url)
        return when (probe) {
            "strong" -> TotpDetection.CONFIDENT
            "weak" -> when {
                likelyPath -> TotpDetection.CONFIDENT
                isAllowedFillUrl(url) -> TotpDetection.UNCERTAIN
                else -> TotpDetection.NONE
            }
            else -> if (likelyPath) TotpDetection.UNCERTAIN
                else TotpDetection.NONE
        }
    }

    /**
     * Read-only probe for a one-time-code step. Returns "strong" for
     * explicit OTP semantics (autocomplete=one-time-code, totp/2fa/
     * verification-code naming, or 6/8 segmented single-digit boxes),
     * "weak" for a generic code / numeric 6-8 digit input, else
     * "none". Reads field metadata only — never field values — and
     * contains no secret, so its result is safe to handle/log-free.
     */
    fun buildTotpProbeScript(): String = """
        (function() { /*cf-totp-probe*/
          function visible(el) {
            if (!el || el.disabled || el.readOnly) return false;
            var type = (el.getAttribute('type') || 'text').toLowerCase();
            if (type === 'hidden' || type === 'password') return false;
            var rects = el.getClientRects();
            return rects && rects.length > 0;
          }
          var inputs = Array.prototype.slice.call(
            document.querySelectorAll('input')).filter(visible);
          var segmented = inputs.filter(function(el) {
            var mode = (el.getAttribute('inputmode') || '').toLowerCase();
            var ac = (el.getAttribute('autocomplete') || '').toLowerCase();
            return el.maxLength === 1 &&
              (mode === 'numeric' || mode === 'decimal' ||
               ac === 'one-time-code');
          });
          if (segmented.length === 6 || segmented.length === 8) {
            return 'strong';
          }
          var weak = false;
          for (var i = 0; i < inputs.length; i++) {
            var el = inputs[i];
            var ac = (el.getAttribute('autocomplete') || '').toLowerCase();
            if (ac === 'one-time-code') return 'strong';
            var attrs = [
              el.getAttribute('name') || '', el.id || '',
              el.getAttribute('aria-label') || '',
              el.getAttribute('placeholder') || ''
            ].join(' ').toLowerCase();
            if (/(totp|two[-_ ]?factor|2fa|one[-_ ]?time|verification[-_ ]?code|authenticator)/.test(attrs)) {
              return 'strong';
            }
            var mode = (el.getAttribute('inputmode') || '').toLowerCase();
            var type = (el.getAttribute('type') || '').toLowerCase();
            if (/(^|[^a-z])(code|otp|pin)([^a-z]|${'$'})/.test(attrs) ||
                ((mode === 'numeric' || type === 'tel') &&
                 (el.maxLength === 6 || el.maxLength === 8))) {
              weak = true;
            }
          }
          return weak ? 'weak' : 'none';
        })();
        """.trimIndent()

    /**
     * Script filling email + password. Returns (via evaluateJavascript)
     * how many fields were filled, 0..2; 0 means the page structure did
     * not match and the UI should offer manual copy instead of retrying.
     * [autoSubmit] defaults to false: the user taps the login button.
     */
    fun buildFillScript(
        email: String,
        password: String,
        autoSubmit: Boolean = false,
    ): String {
        val emailLiteral = jsStringLiteral(email)
        val passwordLiteral = jsStringLiteral(password)
        val submit = if (autoSubmit) {
            """
            var form = passwordEl && passwordEl.form;
            var btn = document.querySelector('button[type="submit"],input[type="submit"]');
            if (btn) { btn.click(); }
            else if (form && form.requestSubmit) { form.requestSubmit(); }
            """.trimIndent()
        } else {
            ""
        }
        return """
        (function() {
          function setValue(el, value) {
            if (!el) return 0;
            var proto = window.HTMLInputElement && window.HTMLInputElement.prototype;
            var desc = proto && Object.getOwnPropertyDescriptor(proto, 'value');
            if (desc && desc.set) { desc.set.call(el, value); }
            else { el.value = value; }
            el.dispatchEvent(new Event('input', {bubbles: true}));
            el.dispatchEvent(new Event('change', {bubbles: true}));
            return 1;
          }
          var emailEl = document.querySelector(
            'input[type="email"],input[autocomplete="username"],' +
            'input[autocomplete="email"],input[name="email"],input[id*="email" i]');
          var passwordEl = document.querySelector(
            'input[type="password"],input[autocomplete="current-password"]');
          var filled = 0;
          filled += setValue(emailEl, $emailLiteral);
          filled += setValue(passwordEl, $passwordLiteral);
          $submit
          return filled;
        })();
        """.trimIndent()
    }

    /**
     * Script filling a one-time code. Never submits; the user confirms.
     * Returns 1 when a code field was filled, 0 otherwise. The code is
     * embedded as a JSON-escaped literal ([jsStringLiteral]); callers
     * must never log the script. Selector priority is explicit (a
     * comma selector would return document order, not priority), and
     * segmented single-digit boxes are filled digit by digit. Only
     * call this after [totpDetection] returned CONFIDENT on the exact
     * host — the generic selectors at the end are for the
     * two-factor-path + generic-input case.
     */
    fun buildTotpFillScript(code: String): String {
        require((code.length == 6 || code.length == 8) && code.all { it.isDigit() }) {
            "TOTP code must be 6 or 8 digits"
        }
        val codeLiteral = jsStringLiteral(code)
        return """
        (function() { /*cf-totp-fill*/
          var code = $codeLiteral;
          function visible(el) {
            if (!el || el.disabled || el.readOnly) return false;
            var type = (el.getAttribute('type') || 'text').toLowerCase();
            if (type === 'hidden' || type === 'password') return false;
            var rects = el.getClientRects();
            return rects && rects.length > 0;
          }
          function setValue(el, value) {
            var proto = window.HTMLInputElement &&
              window.HTMLInputElement.prototype;
            var desc = proto &&
              Object.getOwnPropertyDescriptor(proto, 'value');
            if (desc && desc.set) { desc.set.call(el, value); }
            else { el.value = value; }
            el.dispatchEvent(new Event('input', {bubbles: true}));
            el.dispatchEvent(new Event('change', {bubbles: true}));
          }
          var inputs = Array.prototype.slice.call(
            document.querySelectorAll('input')).filter(visible);
          var segmented = inputs.filter(function(el) {
            var mode = (el.getAttribute('inputmode') || '').toLowerCase();
            var ac = (el.getAttribute('autocomplete') || '').toLowerCase();
            return el.maxLength === 1 &&
              (mode === 'numeric' || mode === 'decimal' ||
               ac === 'one-time-code');
          });
          if (segmented.length === code.length) {
            for (var i = 0; i < segmented.length; i++) {
              setValue(segmented[i], code.charAt(i));
            }
            segmented[segmented.length - 1].focus();
            return 1;
          }
          var selectors = [
            'input[autocomplete="one-time-code"]',
            'input[name*="totp" i]', 'input[id*="totp" i]',
            'input[name*="two-factor" i]', 'input[id*="two-factor" i]',
            'input[aria-label*="verification code" i]',
            'input[aria-label*="one-time" i]',
            'input[name*="code" i]', 'input[id*="code" i]',
            'input[inputmode="numeric"][maxlength="6"]',
            'input[inputmode="numeric"][maxlength="8"]',
            'input[type="tel"][maxlength="6"]',
            'input[type="tel"][maxlength="8"]'
          ];
          for (var s = 0; s < selectors.length; s++) {
            var candidates = document.querySelectorAll(selectors[s]);
            for (var c = 0; c < candidates.length; c++) {
              if (visible(candidates[c])) {
                setValue(candidates[c], code);
                candidates[c].focus();
                return 1;
              }
            }
          }
          return 0;
        })();
        """.trimIndent()
    }

    /** JSON string literal, additionally escaping `<` and JS line separators. */
    private fun jsStringLiteral(value: String): String =
        MiniJson.stringify(value)
            .replace("<", "\\u003c")
            .replace("\u2028", "\\u2028")
            .replace("\u2029", "\\u2029")
}
