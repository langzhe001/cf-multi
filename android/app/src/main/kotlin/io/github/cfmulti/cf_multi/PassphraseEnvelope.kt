package io.github.cfmulti.cf_multi

import java.security.SecureRandom
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Error carrying a stable, secret-free code for the platform channel.
 * Messages are static strings: never embed plaintext, passphrases, keys,
 * ciphertext, or file contents in them.
 */
class NativeCryptoException(val code: String, message: String) : Exception(message) {
    companion object {
        const val CRYPTO_UNAVAILABLE = "CRYPTO_UNAVAILABLE"
        const val CRYPTO_FAILED = "CRYPTO_FAILED"
        const val BAD_ARGS = "BAD_ARGS"
        const val INVALID_PATH = "INVALID_PATH"
        const val FILE_FAILED = "FILE_FAILED"
    }
}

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
 * Pure JVM (no Android APIs, no org.json) so it is unit-testable on the
 * host. PBKDF2 is implemented directly over HMAC-SHA256 with the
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
            key.fill(0)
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
            key.fill(0)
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
    fun deriveKey(passphrase: String, salt: ByteArray, iterations: Int): ByteArray {
        val passwordBytes = passphrase.toByteArray(Charsets.UTF_8)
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
            u.fill(0)
            return t
        } catch (e: Exception) {
            throw NativeCryptoException(
                NativeCryptoException.CRYPTO_UNAVAILABLE,
                "key derivation unavailable",
            )
        } finally {
            passwordBytes.fill(0)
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

/**
 * Minimal strict JSON parser (objects, arrays, strings, numbers,
 * booleans, null) so the envelope code needs neither org.json (Android
 * stub, unusable in host unit tests) nor a third-party dependency.
 * Duplicate object keys and trailing content are rejected. Integral
 * numbers parse as [Long], others as [Double].
 */
internal object MiniJson {
    fun parse(text: String): Any? {
        val parser = Parser(text)
        val value = parser.parseValue()
        parser.skipWhitespace()
        if (!parser.atEnd()) throw IllegalArgumentException("trailing content")
        return value
    }

    private class Parser(private val text: String) {
        private var pos = 0

        fun atEnd(): Boolean = pos >= text.length

        fun skipWhitespace() {
            while (pos < text.length &&
                (text[pos] == ' ' || text[pos] == '\t' ||
                    text[pos] == '\n' || text[pos] == '\r')
            ) {
                pos++
            }
        }

        fun parseValue(): Any? {
            skipWhitespace()
            if (atEnd()) throw IllegalArgumentException("unexpected end")
            return when (text[pos]) {
                '{' -> parseObject()
                '[' -> parseArray()
                '"' -> parseString()
                't' -> parseLiteral("true", true)
                'f' -> parseLiteral("false", false)
                'n' -> parseLiteral("null", null)
                else -> parseNumber()
            }
        }

        private fun parseObject(): Map<String, Any?> {
            expect('{')
            val map = LinkedHashMap<String, Any?>()
            skipWhitespace()
            if (!atEnd() && text[pos] == '}') {
                pos++
                return map
            }
            while (true) {
                skipWhitespace()
                if (atEnd() || text[pos] != '"') {
                    throw IllegalArgumentException("expected object key")
                }
                val key = parseString()
                if (map.containsKey(key)) {
                    throw IllegalArgumentException("duplicate key")
                }
                skipWhitespace()
                expect(':')
                map[key] = parseValue()
                skipWhitespace()
                if (atEnd()) throw IllegalArgumentException("unterminated object")
                when (text[pos]) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        return map
                    }
                    else -> throw IllegalArgumentException("expected ',' or '}'")
                }
            }
        }

        private fun parseArray(): List<Any?> {
            expect('[')
            val list = ArrayList<Any?>()
            skipWhitespace()
            if (!atEnd() && text[pos] == ']') {
                pos++
                return list
            }
            while (true) {
                list.add(parseValue())
                skipWhitespace()
                if (atEnd()) throw IllegalArgumentException("unterminated array")
                when (text[pos]) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        return list
                    }
                    else -> throw IllegalArgumentException("expected ',' or ']'")
                }
            }
        }

        private fun parseString(): String {
            expect('"')
            val out = StringBuilder()
            while (true) {
                if (atEnd()) throw IllegalArgumentException("unterminated string")
                val c = text[pos++]
                when {
                    c == '"' -> return out.toString()
                    c == '\\' -> {
                        if (atEnd()) throw IllegalArgumentException("bad escape")
                        when (val esc = text[pos++]) {
                            '"' -> out.append('"')
                            '\\' -> out.append('\\')
                            '/' -> out.append('/')
                            'b' -> out.append('\b')
                            'f' -> out.append('\u000C')
                            'n' -> out.append('\n')
                            'r' -> out.append('\r')
                            't' -> out.append('\t')
                            'u' -> {
                                if (pos + 4 > text.length) {
                                    throw IllegalArgumentException("bad unicode escape")
                                }
                                val hex = text.substring(pos, pos + 4)
                                if (!hex.all {
                                        it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F'
                                    }
                                ) {
                                    throw IllegalArgumentException("bad unicode escape")
                                }
                                val code = hex.toInt(16)
                                out.append(code.toChar())
                                pos += 4
                            }
                            else -> throw IllegalArgumentException("bad escape: $esc")
                        }
                    }
                    c < ' ' -> throw IllegalArgumentException("control char in string")
                    else -> out.append(c)
                }
            }
        }

        private fun parseLiteral(word: String, value: Any?): Any? {
            if (!text.startsWith(word, pos)) {
                throw IllegalArgumentException("invalid literal")
            }
            pos += word.length
            return value
        }

        private fun parseNumber(): Any {
            val start = pos
            if (!atEnd() && text[pos] == '-') pos++
            var integral = true
            var digits = 0
            while (!atEnd() && text[pos].isDigit()) {
                pos++
                digits++
            }
            if (!atEnd() && text[pos] == '.') {
                integral = false
                pos++
                var fracDigits = 0
                while (!atEnd() && text[pos].isDigit()) {
                    pos++
                    fracDigits++
                }
                if (fracDigits == 0) throw IllegalArgumentException("bad number")
            }
            if (!atEnd() && (text[pos] == 'e' || text[pos] == 'E')) {
                integral = false
                pos++
                if (!atEnd() && (text[pos] == '+' || text[pos] == '-')) pos++
                var expDigits = 0
                while (!atEnd() && text[pos].isDigit()) {
                    pos++
                    expDigits++
                }
                if (expDigits == 0) throw IllegalArgumentException("bad number")
            }
            if (digits == 0) throw IllegalArgumentException("bad number")
            val raw = text.substring(start, pos)
            return if (integral) {
                raw.toLongOrNull() ?: throw IllegalArgumentException("number out of range")
            } else {
                raw.toDoubleOrNull() ?: throw IllegalArgumentException("bad number")
            }
        }

        private fun expect(c: Char) {
            if (atEnd() || text[pos] != c) {
                throw IllegalArgumentException("expected '$c'")
            }
            pos++
        }
    }
}
