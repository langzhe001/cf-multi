package io.github.cfmulti.cf_multi.core

import java.security.SecureRandom
import kotlin.math.ln

/**
 * Developer-toolbox core: password/token generation and UUID / random
 * generation only.
 *
 * Pure JVM, zero dependencies, no Android imports, minSdk 23 safe:
 * no `java.util.Base64` (API 26) — Base64 output is encoded here.
 * All validation failures throw [IllegalArgumentException] with a Chinese
 * message. Nothing here logs, persists or transmits its inputs; callers
 * must treat generated passwords / tokens as secrets.
 */
object DevTools {
    // ------------------------------------------------------------------
    // Password generation
    // ------------------------------------------------------------------

    data class PasswordOptions(
        val length: Int = 20,
        val upper: Boolean = true,
        val lower: Boolean = true,
        val digits: Boolean = true,
        val symbols: Boolean = true,
        val excludeAmbiguous: Boolean = false,
        val customCharset: String = "",
        val customOnly: Boolean = false,
        val prefix: String = "",
        val suffix: String = "",
        val separator: String = "",
        val groupSize: Int = 0,
        val batch: Int = 1,
    )

    data class PasswordResult(
        val passwords: List<String>,
        val entropyBits: Double,
        val poolSize: Int,
    )

    private const val UPPER = "ABCDEFGHIJKLMNOPQRSTUVWXYZ"
    private const val LOWER = "abcdefghijklmnopqrstuvwxyz"
    private const val DIGITS = "0123456789"

    /** All 32 ASCII punctuation characters. */
    private const val SYMBOLS = "!\"#\$%&'()*+,-./:;<=>?@[\\]^_`{|}~"

    /**
     * Visually ambiguous characters removed when
     * [PasswordOptions.excludeAmbiguous] is set (built-in classes only;
     * an explicit custom charset is used as given).
     */
    private const val AMBIGUOUS = "Il1O0|`'\"{}[]()/\\;:.,<>~"

    /**
     * Generates [PasswordOptions.batch] passwords.
     *
     * Characters are drawn with [SecureRandom.nextInt] (unbiased). When
     * [PasswordOptions.length] permits, each enabled built-in class is
     * guaranteed to appear at least once and the guaranteed characters are
     * shuffled into random positions (no class guarantee in customOnly
     * mode, and none when length < number of enabled classes). Pool
     * characters are de-duplicated. [PasswordOptions.separator] is inserted
     * every [PasswordOptions.groupSize] characters of the generated core
     * only — never inside prefix/suffix and never trailing; it is a no-op
     * unless both separator is non-empty and groupSize > 0.
     * Entropy is `length * log2(poolSize)` at the actual length
     * (0..512); prefix/suffix/separator add 0 bits. Length 0 yields an
     * empty core (entropy 0, class guarantee vacuous); prefix/suffix,
     * if set, still wrap the empty core.
     */
    fun generatePasswords(
        o: PasswordOptions,
        random: SecureRandom = SecureRandom(),
    ): PasswordResult {
        if (o.length !in 0..512) throw IllegalArgumentException("密码长度必须在 0..512 之间：${o.length}")
        if (o.batch !in 1..100) throw IllegalArgumentException("生成数量必须在 1..100 之间：${o.batch}")
        if (o.groupSize !in 0..64) throw IllegalArgumentException("分组大小必须在 0..64 之间：${o.groupSize}")
        if (o.customOnly && o.customCharset.isEmpty()) {
            throw IllegalArgumentException("仅使用自定义字符集时，自定义字符集不能为空")
        }

        // Separator characters are excluded from the pool when grouping is
        // active, so groups stay unambiguous.
        val separatorChars =
            if (o.separator.isNotEmpty() && o.groupSize > 0) o.separator.toSet() else emptySet()
        fun filtered(cls: String): String = cls.filter {
            it !in separatorChars && (!o.excludeAmbiguous || it !in AMBIGUOUS)
        }

        val classes = ArrayList<String>()
        if (!o.customOnly) {
            if (o.upper) classes.add(filtered(UPPER))
            if (o.lower) classes.add(filtered(LOWER))
            if (o.digits) classes.add(filtered(DIGITS))
            if (o.symbols) classes.add(filtered(SYMBOLS))
        }
        val poolChars = LinkedHashSet<Char>()
        for (cls in classes) for (c in cls) poolChars.add(c)
        for (c in o.customCharset) if (c !in separatorChars) poolChars.add(c)
        if (poolChars.isEmpty()) {
            throw IllegalArgumentException("字符池为空：请至少启用一类字符或填写自定义字符集")
        }
        val pool = poolChars.toList()
        val guaranteedClasses = classes.filter { it.isNotEmpty() }

        val passwords = ArrayList<String>(o.batch)
        repeat(o.batch) {
            val core = CharArray(o.length)
            var pos = 0
            if (!o.customOnly && o.length >= guaranteedClasses.size) {
                for (cls in guaranteedClasses) {
                    core[pos++] = cls[random.nextInt(cls.length)]
                }
            }
            while (pos < o.length) {
                core[pos++] = pool[random.nextInt(pool.size)]
            }
            // Fisher-Yates shuffle so guaranteed classes land anywhere.
            for (i in core.size - 1 downTo 1) {
                val j = random.nextInt(i + 1)
                val tmp = core[i]; core[i] = core[j]; core[j] = tmp
            }
            val coreText = String(core)
            val grouped = if (o.separator.isNotEmpty() && o.groupSize > 0) {
                coreText.chunked(o.groupSize).joinToString(o.separator)
            } else {
                coreText
            }
            passwords.add(o.prefix + grouped + o.suffix)
        }
        val entropy = if (pool.size <= 1) 0.0 else o.length * (ln(pool.size.toDouble()) / ln(2.0))
        return PasswordResult(passwords, entropy, pool.size)
    }

    // ------------------------------------------------------------------
    // UUID / random bytes
    // ------------------------------------------------------------------

    /** [count] RFC 4122 version-4 UUIDs from [SecureRandom] bytes. */
    fun uuids(count: Int, random: SecureRandom = SecureRandom()): List<String> {
        if (count !in 1..100) throw IllegalArgumentException("UUID 数量必须在 1..100 之间：$count")
        return List(count) {
            val b = ByteArray(16)
            random.nextBytes(b)
            b[6] = ((b[6].toInt() and 0x0F) or 0x40).toByte() // version 4
            b[8] = ((b[8].toInt() and 0x3F) or 0x80).toByte() // variant 10xx
            val hex = hexEncode(b)
            "${hex.substring(0, 8)}-${hex.substring(8, 12)}-${hex.substring(12, 16)}-" +
                "${hex.substring(16, 20)}-${hex.substring(20, 32)}"
        }
    }

    /** Lowercase hex of [byteCount] random bytes. */
    fun randomHex(byteCount: Int, random: SecureRandom = SecureRandom()): String {
        checkByteCount(byteCount)
        val b = ByteArray(byteCount)
        random.nextBytes(b)
        return hexEncode(b)
    }

    /** Padded Base64 (standard or URL-safe) of [byteCount] random bytes. */
    fun randomBase64(
        byteCount: Int,
        urlSafe: Boolean = false,
        random: SecureRandom = SecureRandom(),
    ): String {
        checkByteCount(byteCount)
        val b = ByteArray(byteCount)
        random.nextBytes(b)
        return base64Encode(b, urlSafe = urlSafe)
    }

    private fun checkByteCount(byteCount: Int) {
        if (byteCount !in 1..1024) throw IllegalArgumentException("随机字节数必须在 1..1024 之间：$byteCount")
    }

    // ------------------------------------------------------------------
    // Private encoders for UUID / random output only
    // (own Base64 implementation; java.util.Base64 is API 26)
    // ------------------------------------------------------------------

    private const val HEX_LOWER = "0123456789abcdef"
    private const val B64_STD = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
    private const val B64_URL = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"

    private fun hexEncode(bytes: ByteArray): String {
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            sb.append(HEX_LOWER[v shr 4]).append(HEX_LOWER[v and 0x0F])
        }
        return sb.toString()
    }

    /** Padded Base64 (standard or URL-safe). */
    private fun base64Encode(bytes: ByteArray, urlSafe: Boolean): String {
        val alphabet = if (urlSafe) B64_URL else B64_STD
        val sb = StringBuilder((bytes.size + 2) / 3 * 4)
        var i = 0
        while (i + 3 <= bytes.size) {
            val v = ((bytes[i].toInt() and 0xFF) shl 16) or
                ((bytes[i + 1].toInt() and 0xFF) shl 8) or
                (bytes[i + 2].toInt() and 0xFF)
            sb.append(alphabet[(v shr 18) and 0x3F])
            sb.append(alphabet[(v shr 12) and 0x3F])
            sb.append(alphabet[(v shr 6) and 0x3F])
            sb.append(alphabet[v and 0x3F])
            i += 3
        }
        when (bytes.size - i) {
            1 -> {
                val v = (bytes[i].toInt() and 0xFF) shl 16
                sb.append(alphabet[(v shr 18) and 0x3F])
                sb.append(alphabet[(v shr 12) and 0x3F])
                sb.append("==")
            }
            2 -> {
                val v = ((bytes[i].toInt() and 0xFF) shl 16) or ((bytes[i + 1].toInt() and 0xFF) shl 8)
                sb.append(alphabet[(v shr 18) and 0x3F])
                sb.append(alphabet[(v shr 12) and 0x3F])
                sb.append(alphabet[(v shr 6) and 0x3F])
                sb.append('=')
            }
        }
        return sb.toString()
    }
}
