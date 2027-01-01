package io.github.cfmulti.cf_multi.core

import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Local HOTP/TOTP (RFC 4226 / RFC 6238), zero dependencies, pure JVM.
 *
 * Secrets are Base32 (RFC 4648, padding optional on input). Codes are
 * computed entirely on device from the system clock; nothing here logs,
 * persists, or transmits the secret or the code. Callers must treat both
 * as secrets: never write them to logs or plain files.
 */
enum class TotpAlgorithm(val wireName: String, val macAlgorithm: String) {
    SHA1("SHA1", "HmacSHA1"),
    SHA256("SHA256", "HmacSHA256"),
    SHA512("SHA512", "HmacSHA512"),
    ;

    companion object {
        /** Accepts SHA1 / SHA-1 / sha256 style spellings; null if unknown. */
        fun fromWireName(raw: String?): TotpAlgorithm? {
            val normalized = raw?.trim()?.uppercase()?.replace("-", "")
                ?.replace("_", "") ?: return null
            return entries.firstOrNull { it.wireName == normalized }
        }
    }
}

/** Parsed `otpauth://totp/...` parameters (Key URI Format). */
data class OtpAuthParams(
    /** Normalized Base32 secret (uppercase, no spaces/padding). */
    val secretBase32: String,
    val digits: Int = Totp.DEFAULT_DIGITS,
    val periodSeconds: Int = Totp.DEFAULT_PERIOD_SECONDS,
    val algorithm: TotpAlgorithm = TotpAlgorithm.SHA1,
    val issuer: String? = null,
    val accountName: String? = null,
)

object Totp {
    const val DEFAULT_DIGITS = 6
    const val DEFAULT_PERIOD_SECONDS = 30
    const val MIN_PERIOD_SECONDS = 5
    const val MAX_PERIOD_SECONDS = 600

    private const val BASE32_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"

    // ------------------------------------------------------------------
    // Base32 (RFC 4648)
    // ------------------------------------------------------------------

    /**
     * Normalize a user-typed secret: uppercase, drop spaces/hyphens and
     * trailing padding. Throws [IllegalArgumentException] on any other
     * character or an impossible Base32 length; the message never echoes
     * the secret.
     */
    fun normalizeSecret(raw: String): String {
        val cleaned = raw.trim().uppercase()
            .filter { it != ' ' && it != '-' && it != '\t' }
            .trimEnd('=')
        require(cleaned.isNotEmpty()) { "TOTP secret is empty" }
        require(cleaned.all { it in BASE32_ALPHABET }) {
            "TOTP secret is not valid Base32"
        }
        // Valid unpadded lengths mod 8 are 0,2,4,5,7 (1,3,6 cannot occur).
        require(cleaned.length % 8 !in intArrayOf(1, 3, 6)) {
            "TOTP secret has an invalid Base32 length"
        }
        return cleaned
    }

    /** Decode Base32 (padding optional). Throws on malformed input. */
    fun decodeBase32(raw: String): ByteArray {
        val text = normalizeSecret(raw)
        val out = ArrayList<Byte>(text.length * 5 / 8)
        var buffer = 0
        var bits = 0
        for (c in text) {
            buffer = (buffer shl 5) or BASE32_ALPHABET.indexOf(c)
            bits += 5
            if (bits >= 8) {
                bits -= 8
                out.add(((buffer ushr bits) and 0xFF).toByte())
            }
        }
        require(out.isNotEmpty()) { "TOTP secret decodes to no bytes" }
        return ByteArray(out.size) { out[it] }
    }

    /** Encode bytes as unpadded uppercase Base32. */
    fun encodeBase32(data: ByteArray): String {
        if (data.isEmpty()) return ""
        val out = StringBuilder((data.size * 8 + 4) / 5)
        var buffer = 0
        var bits = 0
        for (b in data) {
            buffer = (buffer shl 8) or (b.toInt() and 0xFF)
            bits += 8
            while (bits >= 5) {
                bits -= 5
                out.append(BASE32_ALPHABET[(buffer ushr bits) and 0x1F])
            }
        }
        if (bits > 0) {
            out.append(BASE32_ALPHABET[(buffer shl (5 - bits)) and 0x1F])
        }
        return out.toString()
    }

    // ------------------------------------------------------------------
    // HOTP / TOTP
    // ------------------------------------------------------------------

    fun requireValidDigits(digits: Int) {
        require(digits == 6 || digits == 8) { "TOTP digits must be 6 or 8" }
    }

    fun requireValidPeriod(periodSeconds: Int) {
        require(periodSeconds in MIN_PERIOD_SECONDS..MAX_PERIOD_SECONDS) {
            "TOTP period out of range"
        }
    }

    /** RFC 4226 HOTP for an explicit counter. */
    fun hotp(
        secret: ByteArray,
        counter: Long,
        digits: Int = DEFAULT_DIGITS,
        algorithm: TotpAlgorithm = TotpAlgorithm.SHA1,
    ): String {
        requireValidDigits(digits)
        require(secret.isNotEmpty()) { "TOTP secret is empty" }
        require(counter >= 0) { "HOTP counter must not be negative" }
        val message = ByteArray(8)
        var value = counter
        for (i in 7 downTo 0) {
            message[i] = (value and 0xFF).toByte()
            value = value ushr 8
        }
        val mac = Mac.getInstance(algorithm.macAlgorithm)
        mac.init(SecretKeySpec(secret, algorithm.macAlgorithm))
        val hash = mac.doFinal(message)
        // Dynamic truncation (RFC 4226 section 5.3).
        val offset = hash[hash.size - 1].toInt() and 0x0F
        val binary = ((hash[offset].toInt() and 0x7F) shl 24) or
            ((hash[offset + 1].toInt() and 0xFF) shl 16) or
            ((hash[offset + 2].toInt() and 0xFF) shl 8) or
            (hash[offset + 3].toInt() and 0xFF)
        var modulus = 1
        repeat(digits) { modulus *= 10 }
        return (binary % modulus).toString().padStart(digits, '0')
    }

    /** RFC 6238 TOTP at [epochSeconds] (system time at the call site). */
    fun totp(
        secretBase32: String,
        epochSeconds: Long,
        digits: Int = DEFAULT_DIGITS,
        periodSeconds: Int = DEFAULT_PERIOD_SECONDS,
        algorithm: TotpAlgorithm = TotpAlgorithm.SHA1,
    ): String {
        requireValidPeriod(periodSeconds)
        require(epochSeconds >= 0) { "epoch seconds must not be negative" }
        val secret = decodeBase32(secretBase32)
        try {
            return hotp(secret, epochSeconds / periodSeconds, digits, algorithm)
        } finally {
            secret.fill(0)
        }
    }

    /** Convenience for a vault entry's stored parameters. */
    fun codeFor(
        secretBase32: String,
        digits: Int,
        periodSeconds: Int,
        algorithm: TotpAlgorithm,
        epochMillis: Long = System.currentTimeMillis(),
    ): String = totp(secretBase32, epochMillis / 1000, digits, periodSeconds, algorithm)

    /** Seconds until the current code rolls over, in `1..periodSeconds`. */
    fun secondsRemaining(epochSeconds: Long, periodSeconds: Int): Int {
        requireValidPeriod(periodSeconds)
        val intoPeriod = Math.floorMod(epochSeconds, periodSeconds.toLong())
        return (periodSeconds - intoPeriod).toInt()
    }

    // ------------------------------------------------------------------
    // otpauth:// parsing
    // ------------------------------------------------------------------

    /**
     * Parse an `otpauth://totp/<label>?secret=...&digits=...&period=...&
     * algorithm=...&issuer=...` URI. HOTP URIs are rejected (counter-based
     * codes are not supported). Throws [IllegalArgumentException] with a
     * secret-free message on any malformed input.
     */
    fun parseOtpAuth(uri: String): OtpAuthParams {
        val text = uri.trim()
        require(text.lowercase().startsWith("otpauth://")) {
            "not an otpauth URI"
        }
        val rest = text.substring("otpauth://".length)
        val slash = rest.indexOf('/')
        require(slash > 0) { "otpauth URI is missing its label" }
        val type = rest.substring(0, slash).lowercase()
        require(type == "totp") { "only otpauth totp URIs are supported" }
        val afterType = rest.substring(slash + 1)
        val q = afterType.indexOf('?')
        val labelRaw = if (q >= 0) afterType.substring(0, q) else afterType
        val query = if (q >= 0) afterType.substring(q + 1) else ""
        val label = percentDecode(labelRaw).trim()

        val params = LinkedHashMap<String, String>()
        if (query.isNotEmpty()) {
            for (pair in query.split('&')) {
                if (pair.isEmpty()) continue
                val eq = pair.indexOf('=')
                require(eq > 0) { "malformed otpauth parameter" }
                val key = percentDecode(pair.substring(0, eq)).lowercase()
                val value = percentDecode(
                    pair.substring(eq + 1).replace('+', ' '),
                )
                require(!params.containsKey(key)) {
                    "duplicate otpauth parameter"
                }
                params[key] = value
            }
        }

        val secretRaw = params["secret"]
            ?: throw IllegalArgumentException("otpauth URI has no secret")
        val secret = normalizeSecret(secretRaw)
        decodeBase32(secret).fill(0) // validate decodability, keep nothing

        val digits = params["digits"]?.let {
            it.trim().toIntOrNull()
                ?: throw IllegalArgumentException("invalid otpauth digits")
        } ?: DEFAULT_DIGITS
        requireValidDigits(digits)
        val period = params["period"]?.let {
            it.trim().toIntOrNull()
                ?: throw IllegalArgumentException("invalid otpauth period")
        } ?: DEFAULT_PERIOD_SECONDS
        requireValidPeriod(period)
        val algorithm = params["algorithm"]?.let {
            TotpAlgorithm.fromWireName(it)
                ?: throw IllegalArgumentException("unsupported otpauth algorithm")
        } ?: TotpAlgorithm.SHA1

        // Label is usually "Issuer:account"; the issuer query parameter,
        // when present, wins over the label prefix.
        var labelIssuer: String? = null
        var accountName: String? = label.ifEmpty { null }
        val colon = label.indexOf(':')
        if (colon > 0) {
            labelIssuer = label.substring(0, colon).trim().ifEmpty { null }
            accountName = label.substring(colon + 1).trim().ifEmpty { null }
        }
        val issuer = params["issuer"]?.trim()?.ifEmpty { null } ?: labelIssuer
        return OtpAuthParams(
            secretBase32 = secret,
            digits = digits,
            periodSeconds = period,
            algorithm = algorithm,
            issuer = issuer,
            accountName = accountName,
        )
    }

    /** Strict percent-decoding (UTF-8); malformed escapes are rejected. */
    private fun percentDecode(text: String): String {
        if (!text.contains('%')) return text
        val bytes = ArrayList<Byte>(text.length)
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (c == '%') {
                require(i + 2 < text.length) { "malformed percent escape" }
                val hex = text.substring(i + 1, i + 3)
                val value = hex.toIntOrNull(16)
                    ?: throw IllegalArgumentException("malformed percent escape")
                bytes.add(value.toByte())
                i += 3
            } else {
                // Re-encode the raw char as UTF-8 so mixed input decodes
                // as one consistent byte stream.
                for (b in c.toString().toByteArray(Charsets.UTF_8)) {
                    bytes.add(b)
                }
                i++
            }
        }
        return String(ByteArray(bytes.size) { bytes[it] }, Charsets.UTF_8)
    }
}
