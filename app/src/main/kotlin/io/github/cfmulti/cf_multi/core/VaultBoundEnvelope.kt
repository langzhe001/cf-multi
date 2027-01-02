package io.github.cfmulti.cf_multi.core

import android.app.KeyguardManager
import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.security.keystore.StrongBoxUnavailableException
import android.security.keystore.UserNotAuthenticatedException
import java.io.File
import java.security.KeyStore
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Vault-only Keystore key bound to user authentication
 * (`setUserAuthenticationRequired(true)`), alias `cf-multi.vault.v2`.
 *
 * Design choices, stated honestly (docs/vault-hardening.md):
 * - Timed validity window ([AUTH_VALIDITY_SECONDS] = 15 min) instead of
 *   per-use CryptoObject: the vault document is read/written many times
 *   per unlock session (list, fill, TOTP), and a prompt per read would
 *   train users to approve blindly. The window is the hard cap on an
 *   unlock session even if auto-lock is set to "never".
 * - API 30+ `setUserAuthenticationParameters(900, BIOMETRIC_STRONG or
 *   DEVICE_CREDENTIAL)`; API 23-29 the legacy validity-duration setter
 *   (biometric or device credential both count there).
 * - `setInvalidatedByBiometricEnrollment(false)`: enrolling a new
 *   fingerprint (which itself requires the device credential, an
 *   already-accepted auth type here) must not destroy the vault.
 *   Enrollment invalidation would add little while DEVICE_CREDENTIAL
 *   is accepted, and would risk silent data loss — the dispatch line
 *   is "no data loss". The tradeoff is documented for lz.
 * - StrongBox attempted first on API 28+, transparent fallback to TEE
 *   when unavailable; [isStrongBox] reports which actually happened.
 * - Devices with no secure lock screen cannot use an auth-bound key:
 *   [canBind] is false and the vault stays on the legacy master key
 *   behind the app-passphrase gate, with the status surfaced in UI.
 */
class VaultBoundKey(private val context: Context) {

    val canBind: Boolean
        get() = try {
            val keyguard = context.getSystemService(Context.KEYGUARD_SERVICE)
                as? KeyguardManager
            keyguard?.isDeviceSecure == true
        } catch (e: Exception) {
            false
        }

    @Volatile
    var isStrongBox: Boolean = false
        private set

    fun keyExists(): Boolean = try {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        keyStore.containsAlias(KEY_ALIAS)
    } catch (e: Exception) {
        false
    }

    fun getOrCreateKey(): SecretKey {
        synchronized(KEY_LOCK) {
            val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply {
                load(null)
            }
            val existing = keyStore.getKey(KEY_ALIAS, null)
            if (existing != null) {
                return existing as? SecretKey ?: throw unavailable()
            }
            if (Build.VERSION.SDK_INT >= 28) {
                try {
                    val key = generate(strongBox = true)
                    isStrongBox = true
                    return key
                } catch (e: StrongBoxUnavailableException) {
                    // Fall through to TEE-backed key; stated in UI/docs.
                } catch (e: Exception) {
                    // Some OEMs throw generic ProviderException for
                    // StrongBox; one TEE attempt before failing closed.
                }
            }
            return generate(strongBox = false)
        }
    }

    private fun generate(strongBox: Boolean): SecretKey {
        val generator = KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE,
        )
        val builder = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setRandomizedEncryptionRequired(true)
            .setUserAuthenticationRequired(true)
            .setInvalidatedByBiometricEnrollment(false)
        if (Build.VERSION.SDK_INT >= 30) {
            builder.setUserAuthenticationParameters(
                AUTH_VALIDITY_SECONDS,
                KeyProperties.AUTH_BIOMETRIC_STRONG or
                    KeyProperties.AUTH_DEVICE_CREDENTIAL,
            )
        } else {
            @Suppress("DEPRECATION")
            builder.setUserAuthenticationValidityDurationSeconds(
                AUTH_VALIDITY_SECONDS,
            )
        }
        if (strongBox && Build.VERSION.SDK_INT >= 28) {
            builder.setIsStrongBoxBacked(true)
        }
        generator.init(builder.build())
        return generator.generateKey()
    }

    fun encrypt(plaintext: String): String {
        val key = getOrCreateKey()
        val plainBytes = plaintext.toByteArray(Charsets.UTF_8)
        try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, key)
            val iv = cipher.iv ?: throw NativeCryptoException(
                NativeCryptoException.CRYPTO_FAILED,
                "encryption produced no IV",
            )
            val ciphertext = cipher.doFinal(plainBytes)
            return Base64Codec.encode(EnvelopeCodec.encode(iv, ciphertext))
        } catch (e: UserNotAuthenticatedException) {
            throw VaultAuthRequiredException(
                "vault key needs fresh user authentication",
            )
        } catch (e: KeyPermanentlyInvalidatedException) {
            throw VaultAuthRequiredException(
                "vault key invalidated; restore from encrypted backup",
            )
        } finally {
            Wipe.bytes(plainBytes)
        }
    }

    fun decrypt(envelopeBase64: String): String {
        val frame = decodeFrame(envelopeBase64)
        val key = getOrCreateKey()
        val plainBytes = try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(
                Cipher.DECRYPT_MODE, key,
                GCMParameterSpec(GCM_TAG_BITS, frame.iv),
            )
            cipher.doFinal(frame.ciphertext)
        } catch (e: UserNotAuthenticatedException) {
            throw VaultAuthRequiredException(
                "vault key needs fresh user authentication",
            )
        } catch (e: KeyPermanentlyInvalidatedException) {
            throw VaultAuthRequiredException(
                "vault key invalidated; restore from encrypted backup",
            )
        } catch (e: AEADBadTagException) {
            throw NativeCryptoException(
                NativeCryptoException.CRYPTO_FAILED,
                "decryption failed (corrupted or tampered envelope)",
            )
        }
        try {
            return String(plainBytes, Charsets.UTF_8)
        } finally {
            Wipe.bytes(plainBytes)
        }
    }

    private fun decodeFrame(envelopeBase64: String): EnvelopeCodec.Frame {
        if (envelopeBase64.isEmpty()) throw malformed()
        val frameBytes = try {
            Base64Codec.decode(envelopeBase64)
        } catch (e: IllegalArgumentException) {
            throw malformed()
        }
        return try {
            EnvelopeCodec.decode(frameBytes)
        } catch (e: IllegalArgumentException) {
            throw malformed()
        }
    }

    private fun unavailable(): NativeCryptoException = NativeCryptoException(
        NativeCryptoException.CRYPTO_UNAVAILABLE,
        "Android Keystore crypto unavailable",
    )

    private fun malformed(): NativeCryptoException = NativeCryptoException(
        NativeCryptoException.CRYPTO_FAILED,
        "malformed ciphertext envelope",
    )

    companion object {
        const val KEY_ALIAS = "cf-multi.vault.v2"
        const val AUTH_VALIDITY_SECONDS = 900
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_TAG_BITS = 128
        private val KEY_LOCK = Any()
    }
}

/**
 * TextEnvelope for the vault document only: legacy master key before
 * migration, auth-bound key after. Migration state is a non-secret
 * flag file; it is flipped only after the re-encrypted document has
 * been read back successfully under the bound key, so a crash
 * mid-migration leaves either the old ciphertext (flag off, legacy
 * decrypt tried first) or the new one (flag on, bound only) readable —
 * never neither. Once migrated, legacy decrypt is refused outright:
 * an attacker swapping in a pre-migration ciphertext gains nothing.
 */
class MigratingVaultEnvelope(
    context: Context,
    private val legacy: TextEnvelope = KeystoreEnvelope(),
    private val bound: VaultBoundKey = VaultBoundKey(context),
) : TextEnvelope, VaultKeyMigration {

    private val flagFile = File(
        File(context.applicationContext.filesDir, EncryptedFileKvStore.DEFAULT_DIRECTORY),
        MIGRATED_FLAG,
    )

    @Volatile
    private var forceBoundEncrypt = false

    override val isMigrated: Boolean
        get() = try {
            flagFile.isFile && flagFile.readText(Charsets.UTF_8).trim() == "1"
        } catch (e: Exception) {
            false
        }

    override val canBind: Boolean get() = bound.canBind

    val isStrongBox: Boolean get() = bound.isStrongBox

    /** Human status for the vault settings card. */
    fun bindingStatus(): String = when {
        isMigrated && bound.isStrongBox -> "生物/设备凭据绑定密钥（StrongBox）"
        isMigrated -> "生物/设备凭据绑定密钥（TEE）"
        !canBind -> "未绑定：设备未设置锁屏凭据，仅应用口令门"
        else -> "未迁移：下次解锁后自动迁移到绑定密钥"
    }

    override fun encrypt(plaintext: String): String =
        if (isMigrated || forceBoundEncrypt) {
            bound.encrypt(plaintext)
        } else {
            legacy.encrypt(plaintext)
        }

    override fun decrypt(ciphertext: String): String {
        if (isMigrated) return bound.decrypt(ciphertext)
        // Pre-migration: current ciphertext is legacy; if a previous
        // migration wrote bound ciphertext but died before flipping
        // the flag, bound decrypt is the fallback. Auth-required is
        // NOT swallowed into a legacy success claim.
        return try {
            legacy.decrypt(ciphertext)
        } catch (legacyFailure: Exception) {
            if (!bound.keyExists()) throw legacyFailure
            bound.decrypt(ciphertext)
        }
    }

    override fun isAvailable(): Boolean = legacy.isAvailable()

    @Synchronized
    override fun migrate(
        reencrypt: () -> Unit,
        verify: () -> Boolean,
    ): Boolean {
        if (isMigrated) return true
        if (!canBind) return false
        forceBoundEncrypt = true
        try {
            reencrypt()
            if (!verify()) return false
        } finally {
            forceBoundEncrypt = false
        }
        // Flip the flag only after read-back under the bound key.
        flagFile.parentFile?.mkdirs()
        val tmp = File(flagFile.parentFile, "$MIGRATED_FLAG.tmp")
        tmp.writeText("1", Charsets.UTF_8)
        if (!tmp.renameTo(flagFile)) {
            flagFile.writeText("1", Charsets.UTF_8)
            tmp.delete()
        }
        return isMigrated
    }

    companion object {
        const val MIGRATED_FLAG = "vault-bound.v2.flag"
    }
}
