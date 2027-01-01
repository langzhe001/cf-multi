package io.github.cfmulti.cf_multi.core

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import java.security.KeyStore
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Binary framing for the Keystore envelope: `[version][ivLength][iv][ciphertext+tag]`.
 * Pure JVM (no Android APIs) so the framing is host-unit-testable; the
 * base64 layer lives in [KeystoreEnvelope].
 */
object EnvelopeCodec {
    const val VERSION: Byte = 1
    const val IV_BYTES = 12
    private const val MAX_IV_BYTES = 16
    private const val GCM_TAG_BYTES = 16
    private const val HEADER_BYTES = 2

    class Frame(val iv: ByteArray, val ciphertext: ByteArray)

    fun encode(iv: ByteArray, ciphertext: ByteArray): ByteArray {
        require(iv.size in IV_BYTES..MAX_IV_BYTES) { "invalid IV length" }
        require(ciphertext.size >= GCM_TAG_BYTES) { "ciphertext too short" }
        val out = ByteArray(HEADER_BYTES + iv.size + ciphertext.size)
        out[0] = VERSION
        out[1] = iv.size.toByte()
        iv.copyInto(out, HEADER_BYTES)
        ciphertext.copyInto(out, HEADER_BYTES + iv.size)
        return out
    }

    /** Throws [IllegalArgumentException] on any malformed frame. */
    fun decode(frame: ByteArray): Frame {
        require(frame.size >= HEADER_BYTES + IV_BYTES + GCM_TAG_BYTES) {
            "envelope too short"
        }
        require(frame[0] == VERSION) { "unsupported envelope version" }
        val ivLength = frame[1].toInt() and 0xFF
        require(ivLength in IV_BYTES..MAX_IV_BYTES) { "invalid IV length" }
        require(frame.size >= HEADER_BYTES + ivLength + GCM_TAG_BYTES) {
            "envelope truncated"
        }
        val iv = frame.copyOfRange(HEADER_BYTES, HEADER_BYTES + ivLength)
        val ciphertext = frame.copyOfRange(HEADER_BYTES + ivLength, frame.size)
        return Frame(iv, ciphertext)
    }
}

/**
 * Local credential encryption under a single Android Keystore master key.
 *
 * - Alias `cf-multi.master.v1`, AES-256-GCM, randomized encryption
 *   required (the Keystore generates a fresh IV per encryption; callers
 *   never supply one).
 * - Envelope: [EnvelopeCodec] frame, base64 `NO_WRAP` (via [Base64Codec],
 *   byte-identical output to Android `Base64.NO_WRAP`, strict decode).
 * - No plaintext fallback anywhere: any failure throws
 *   [NativeCryptoException] with a static, secret-free message. In
 *   particular, an existing-but-unusable key is never silently deleted
 *   and regenerated — that would orphan every stored credential without
 *   telling anyone; the caller fails closed instead.
 *
 * Requires API 23+ (`KeyGenParameterSpec`); below that, key generation
 * throws and [isAvailable] reports false.
 */
class KeystoreEnvelope : TextEnvelope {

    override fun encrypt(plaintext: String): String {
        val key = getOrCreateMasterKey()
        try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, key)
            val iv = cipher.iv
                ?: throw NativeCryptoException(
                    NativeCryptoException.CRYPTO_FAILED,
                    "encryption produced no IV",
                )
            val ciphertext = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
            val frame = EnvelopeCodec.encode(iv, ciphertext)
            return Base64Codec.encode(frame)
        } catch (e: NativeCryptoException) {
            throw e
        } catch (e: KeyPermanentlyInvalidatedException) {
            throw unavailable()
        } catch (e: Exception) {
            throw NativeCryptoException(
                NativeCryptoException.CRYPTO_FAILED,
                "encryption failed",
            )
        }
    }

    override fun decrypt(envelopeBase64: String): String {
        if (envelopeBase64.isEmpty()) throw malformed()
        val frameBytes = try {
            Base64Codec.decode(envelopeBase64)
        } catch (e: IllegalArgumentException) {
            throw malformed()
        }
        val frame = try {
            EnvelopeCodec.decode(frameBytes)
        } catch (e: IllegalArgumentException) {
            throw malformed()
        }
        val key = getOrCreateMasterKey()
        try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(
                Cipher.DECRYPT_MODE,
                key,
                GCMParameterSpec(GCM_TAG_BITS, frame.iv),
            )
            return String(cipher.doFinal(frame.ciphertext), Charsets.UTF_8)
        } catch (e: AEADBadTagException) {
            throw NativeCryptoException(
                NativeCryptoException.CRYPTO_FAILED,
                "decryption failed (corrupted or tampered envelope)",
            )
        } catch (e: KeyPermanentlyInvalidatedException) {
            throw unavailable()
        } catch (e: NativeCryptoException) {
            throw e
        } catch (e: Exception) {
            throw NativeCryptoException(
                NativeCryptoException.CRYPTO_FAILED,
                "decryption failed",
            )
        }
    }

    /**
     * True only if the master key can be obtained/generated AND a probe
     * encrypt/decrypt round-trip succeeds. Any exception means false —
     * callers must fail closed rather than store plaintext.
     */
    override fun isAvailable(): Boolean = try {
        val probe = "cf-multi-crypto-probe"
        decrypt(encrypt(probe)) == probe
    } catch (e: Exception) {
        false
    }

    private fun getOrCreateMasterKey(): SecretKey {
        synchronized(KEY_LOCK) {
            try {
                val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply {
                    load(null)
                }
                val existing = keyStore.getKey(KEY_ALIAS, null)
                if (existing != null) {
                    return existing as? SecretKey ?: throw unavailable()
                }
                val generator = KeyGenerator.getInstance(
                    KeyProperties.KEY_ALGORITHM_AES,
                    ANDROID_KEYSTORE,
                )
                val spec = KeyGenParameterSpec.Builder(
                    KEY_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .setRandomizedEncryptionRequired(true)
                    .build()
                generator.init(spec)
                return generator.generateKey()
            } catch (e: NativeCryptoException) {
                throw e
            } catch (e: Exception) {
                // Includes ProviderException / InvalidAlgorithmParameterException
                // on devices without a usable Keystore. Fail closed.
                throw unavailable()
            }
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
        const val KEY_ALIAS = "cf-multi.master.v1"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_TAG_BITS = 128

        // Guards get-or-create so concurrent channel calls cannot race
        // two generations of the master key.
        private val KEY_LOCK = Any()
    }
}
