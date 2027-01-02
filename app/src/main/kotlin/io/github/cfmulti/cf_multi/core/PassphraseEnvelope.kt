package io.github.cfmulti.cf_multi.core

import java.security.SecureRandom
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Strict RFC 4648 base64 (standard alphabet, padded, no line wrapping —
 * equivalent output to Android `Base64.NO_WRAP`). Implemented in pure
 * Kotlin so this file stays JVM-unit-testable and does not depend on
 * `java.util.Base64` (Android API 26+). Decoding rejects whitespace,
 * bad padding, and non-canonical encodings.
 */
object Base64Codec {
    private const val ALPHABET =
        "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
    private val DECODE_TABLE = IntArray(128) { -1 }.apply {
        ALPHABET.forEachIndexed { index, c -> this[c.code] = index }
    }

    fun encode(data: ByteArray): String {
        if (data.isEmpty()) return ""
        val out = StringBuilder(((data.size + 2) / 3) * 4)
        var i = 0
        while (i + 3 <= data.size) {
            val n = ((data[i].toInt() and 0xFF) shl 16) or
                ((data[i + 1].toInt() and 0xFF) shl 8) or
                (data[i + 2].toInt() and 0xFF)
            out.append(ALPHABET[(n shr 18) and 0x3F])
            out.append(ALPHABET[(n shr 12) and 0x3F])
            out.append(ALPHABET[(n shr 6) and 0x3F])
            out.append(ALPHABET[n and 0x3F])
            i += 3
        }
        when (data.size - i) {
            1 -> {
                val n = (data[i].toInt() and 0xFF) shl 16
                out.append(ALPHABET[(n shr 18) and 0x3F])
                out.append(ALPHABET[(n shr 12) and 0x3F])
                out.append("==")
            }
            2 -> {
                val n = ((data[i].toInt() and 0xFF) shl 16) or
                    ((data[i + 1].toInt() and 0xFF) shl 8)
                out.append(ALPHABET[(n shr 18) and 0x3F])
                out.append(ALPHABET[(n shr 12) and 0x3F])
                out.append(ALPHABET[(n shr 6) and 0x3F])
                out.append('=')
            }
        }
        return out.toString()
    }

    /** Throws [IllegalArgumentException] on any malformed input. */
    fun decode(text: String): ByteArray {
        if (text.isEmpty()) return ByteArray(0)
        require(text.length % 4 == 0) { "invalid base64 length" }
        var padding = 0
        if (text.endsWith("==")) padding = 2 else if (text.endsWith("=")) padding = 1
        val out = ByteArray(text.length / 4 * 3 - padding)
        var o = 0
        var i = 0
        while (i < text.length) {
            var n = 0
            for (j in 0 until 4) {
                val c = text[i + j]
                if (c == '=') {
                    // '=' is only legal inside the final padding run.
                    require(i + j >= text.length - padding) { "invalid base64 padding" }
                    n = n shl 6
                } else {
                    require(c.code < 128 && DECODE_TABLE[c.code] >= 0) {
                        "invalid base64 character"
                    }
                    n = (n shl 6) or DECODE_TABLE[c.code]
                }
            }
            if (o < out.size) out[o++] = (n shr 16).toByte()
            if (o < out.size) out[o++] = (n shr 8).toByte()
            if (o < out.size) out[o++] = n.toByte()
            i += 4
        }
        // Reject non-canonical encodings (non-zero discarded trailing bits).
        require(encode(out) == text) { "non-canonical base64" }
        return out
    }
}

/**
 * Passphrase-encrypted credentials export envelope (format v1, mirroring
 * `lib/core/crypto_contract.dart` + `CredentialsEnvelope` in
 * `lib/core/export_import.dart`):
 *
 * ```json
 * {"format":"cf-multi.credentials","version":1,
 *  "kdf":{"algorithm":"PBKDF2-HMAC-SHA256","iterations":310000,"salt":"<b64>"},
 *  "cipher":{"algorithm":"AES-256-GCM","nonce":"<b64>"},
 *  "ciphertext":"<b64>"}
 * ```
 *
 * Pure JVM (no Android APIs, no org.json; JSON via shared [MiniJson]) so
 * it is unit-testable on the host. PBKDF2 is implemented directly over HMAC-SHA256 with the
 * passphrase encoded as UTF-8: `SecretKeyFactory` PBKDF2 password
 * encoding is provider-dependent for non-ASCII passphrases, which would
 * make exports non-portable between devices/providers.
 *
 * Fail-closed: every failure throws [NativeCryptoException]; there is no
 * plaintext or weaker-parameter fallback. Wrong passphrase and tampered
 * ciphertext are indistinguishable (both CRYPTO_FAILED), by design.
 */
object PassphraseEnvelope {
    const val FORMAT = "cf-multi.credentials"
    const val VERSION = 1
    const val KDF_ALGORITHM = "PBKDF2-HMAC-SHA256"
    const val CIPHER_ALGORITHM = "AES-256-GCM"
    const val DEFAULT_ITERATIONS = 310_000
    const val MIN_ITERATIONS = 100_000

    // Upper bound so a hostile import file cannot turn decrypt into a
    // CPU denial of service. Raising it requires an envelope version bump
    // discussion, same as lowering the minimum would.
    const val MAX_ITERATIONS = 2_000_000
    const val SALT_BYTES = 16
    const val MAX_SALT_BYTES = 64
    const val NONCE_BYTES = 12
    const val KEY_BYTES = 32
    const val MIN_PASSPHRASE_LENGTH = 12
    private const val GCM_TAG_BITS = 128
    private const val GCM_TAG_BYTES = GCM_TAG_BITS / 8

    private val secureRandom = SecureRandom()

    fun encrypt(plaintext: String, passphrase: String): String {
        enforcePassphrasePolicy(passphrase)
        val salt = ByteArray(SALT_BYTES).also { secureRandom.nextBytes(it) }
        val nonce = ByteArray(NONCE_BYTES).also { secureRandom.nextBytes(it) }
        val key = deriveKey(passphrase, salt, DEFAULT_ITERATIONS)
        try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.ENCRYPT_MODE,
                SecretKeySpec(key, "AES"),
                GCMParameterSpec(GCM_TAG_BITS, nonce),
            )
            val ciphertext = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
            return encodeEnvelope(salt, nonce, ciphertext, DEFAULT_ITERATIONS)
        } catch (e: NativeCryptoException) {
            throw e
        } catch (e: Exception) {
            throw NativeCryptoException(
                NativeCryptoException.CRYPTO_FAILED,
                "passphrase encryption failed",
            )
        } finally {
            Wipe.bytes(key)
        }
    }

    fun decrypt(envelopeJson: String, passphrase: String): String {
        enforcePassphrasePolicy(passphrase)
        val fields = parseEnvelope(envelopeJson)
        val key = deriveKey(passphrase, fields.salt, fields.iterations)
        try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.DECRYPT_MODE,
                SecretKeySpec(key, "AES"),
                GCMParameterSpec(GCM_TAG_BITS, fields.nonce),
            )
            return String(cipher.doFinal(fields.ciphertext), Charsets.UTF_8)
        } catch (e: AEADBadTagException) {
            throw NativeCryptoException(
                NativeCryptoException.CRYPTO_FAILED,
                "decryption failed (wrong passphrase or corrupted envelope)",
            )
        } catch (e: NativeCryptoException) {
            throw e
        } catch (e: Exception) {
            throw NativeCryptoException(
                NativeCryptoException.CRYPTO_FAILED,
                "passphrase decryption failed",
            )
        } finally {
            Wipe.bytes(key)
        }
    }

    /**
     * Mirrors the Dart `validatePassphrase` hard rules: at least
     * [MIN_PASSPHRASE_LENGTH] characters (UTF-16 code units, same count
     * as Dart `String.length`) and not a single repeated character.
     * Enforced natively on both encrypt and decrypt so a caller that
     * skips the Dart check still cannot weaken the export.
     */
    fun enforcePassphrasePolicy(passphrase: String) {
        if (passphrase.length < MIN_PASSPHRASE_LENGTH) {
            throw NativeCryptoException(
                NativeCryptoException.BAD_ARGS,
                "passphrase must be at least $MIN_PASSPHRASE_LENGTH characters",
            )
        }
        if (passphrase.all { it == passphrase[0] }) {
            throw NativeCryptoException(
                NativeCryptoException.BAD_ARGS,
                "passphrase must not be a single repeated character",
            )
        }
    }

    /**
     * PBKDF2-HMAC-SHA256 (RFC 2898), dkLen = 32 = hLen, so a single
     * block suffices. Password bytes are the passphrase's UTF-8 encoding.
     * Public so host tests can pin it against published test vectors.
     */
    fun enforcePassphrasePolicy(passphrase: CharArray) {
        if (passphrase.size < MIN_PASSPHRASE_LENGTH) {
            throw NativeCryptoException(
                NativeCryptoException.BAD_ARGS,
                "passphrase must be at least $MIN_PASSPHRASE_LENGTH characters",
            )
        }
        if (passphrase.all { it == passphrase[0] }) {
            throw NativeCryptoException(
                NativeCryptoException.BAD_ARGS,
                "passphrase must not be a single repeated character",
            )
        }
    }

    /**
     * CharArray variant: UTF-8 encodes without materializing a String
     * copy; the byte buffer is wiped in [deriveKeyBytes]. Caller wipes
     * the CharArray itself.
     */
    fun deriveKey(passphrase: CharArray, salt: ByteArray, iterations: Int): ByteArray {
        val buffer = Charsets.UTF_8.encode(java.nio.CharBuffer.wrap(passphrase))
        val passwordBytes = ByteArray(buffer.remaining()).also { buffer.get(it) }
        if (buffer.hasArray()) buffer.array().fill(0)
        return deriveKeyBytes(passwordBytes, salt, iterations)
    }

    fun deriveKey(passphrase: String, salt: ByteArray, iterations: Int): ByteArray {
        val passwordBytes = passphrase.toByteArray(Charsets.UTF_8)
        return deriveKeyBytes(passwordBytes, salt, iterations)
    }

    private fun deriveKeyBytes(
        passwordBytes: ByteArray,
        salt: ByteArray,
        iterations: Int,
    ): ByteArray {
        try {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(passwordBytes, "HmacSHA256"))
            // U1 = HMAC(password, salt || INT32_BE(1))
            mac.update(salt)
            var u = mac.doFinal(byteArrayOf(0, 0, 0, 1))
            val t = u.copyOf()
            for (round in 2..iterations) {
                u = mac.doFinal(u)
                for (i in t.indices) {
                    t[i] = (t[i].toInt() xor u[i].toInt()).toByte()
                }
            }
            Wipe.bytes(u)
            return t
        } catch (e: Exception) {
            throw NativeCryptoException(
                NativeCryptoException.CRYPTO_UNAVAILABLE,
                "key derivation unavailable",
            )
        } finally {
            Wipe.bytes(passwordBytes)
        }
    }

    private fun encodeEnvelope(
        salt: ByteArray,
        nonce: ByteArray,
        ciphertext: ByteArray,
        iterations: Int,
    ): String = buildString {
        append("{\"format\":\"").append(FORMAT).append('"')
        append(",\"version\":").append(VERSION)
        append(",\"kdf\":{\"algorithm\":\"").append(KDF_ALGORITHM).append('"')
        append(",\"iterations\":").append(iterations)
        append(",\"salt\":\"").append(Base64Codec.encode(salt)).append("\"}")
        append(",\"cipher\":{\"algorithm\":\"").append(CIPHER_ALGORITHM).append('"')
        append(",\"nonce\":\"").append(Base64Codec.encode(nonce)).append("\"}")
        append(",\"ciphertext\":\"").append(Base64Codec.encode(ciphertext)).append("\"}")
    }

    private class EnvelopeFields(
        val iterations: Int,
        val salt: ByteArray,
        val nonce: ByteArray,
        val ciphertext: ByteArray,
    )

    private fun malformed(): NativeCryptoException = NativeCryptoException(
        NativeCryptoException.CRYPTO_FAILED,
        "malformed credentials envelope",
    )

    /** Strict structural validation, mirroring Dart `decodeCredentialsEnvelope`. */
    private fun parseEnvelope(json: String): EnvelopeFields {
        val root = try {
            MiniJson.parse(json)
        } catch (e: IllegalArgumentException) {
            throw malformed()
        }
        val map = root as? Map<*, *> ?: throw malformed()
        if (map["format"] != FORMAT) throw malformed()
        val version = (map["version"] as? Number)?.toLong() ?: throw malformed()
        if (version != VERSION.toLong() || map["version"] !is Long) throw malformed()
        val kdf = map["kdf"] as? Map<*, *> ?: throw malformed()
        val cipher = map["cipher"] as? Map<*, *> ?: throw malformed()
        if (kdf["algorithm"] != KDF_ALGORITHM) throw malformed()
        if (cipher["algorithm"] != CIPHER_ALGORITHM) throw malformed()
        val iterationsRaw = kdf["iterations"] as? Long ?: throw malformed()
        if (iterationsRaw < MIN_ITERATIONS || iterationsRaw > MAX_ITERATIONS) {
            throw malformed()
        }
        val salt = decodeField(kdf["salt"])
        val nonce = decodeField(cipher["nonce"])
        val ciphertext = decodeField(map["ciphertext"])
        if (salt.size < SALT_BYTES || salt.size > MAX_SALT_BYTES) throw malformed()
        if (nonce.size != NONCE_BYTES) throw malformed()
        if (ciphertext.size < GCM_TAG_BYTES) throw malformed()
        return EnvelopeFields(iterationsRaw.toInt(), salt, nonce, ciphertext)
    }

    private fun decodeField(value: Any?): ByteArray {
        val text = value as? String ?: throw malformed()
        if (text.isEmpty()) throw malformed()
        return try {
            Base64Codec.decode(text)
        } catch (e: IllegalArgumentException) {
            throw malformed()
        }
    }
}
