package io.github.cfmulti.cf_multi.core

import java.math.BigDecimal
import java.math.BigInteger
import java.math.RoundingMode
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.GregorianCalendar
import java.util.Locale
import java.util.TimeZone
import java.util.regex.Pattern
import java.util.regex.PatternSyntaxException
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Developer-toolbox core: password / UUID / random generation, hash & HMAC,
 * hex / Base64 / URL codecs, JWT decoding (no signature verification),
 * timestamps, JSON format/minify, guarded regex testing, color conversion
 * and CIDR calculation.
 *
 * Pure JVM, zero dependencies, no Android imports, minSdk 23 safe:
 * no `java.util.Base64` and no `java.time` (both API 26) — Base64 is
 * implemented here, dates use [Calendar]/[TimeZone]/[SimpleDateFormat].
 * All validation failures throw [IllegalArgumentException] with a Chinese
 * message. Nothing here logs, persists or transmits its inputs; callers
 * must treat generated passwords / keys / tokens as secrets.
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
     * Entropy is `length * log2(poolSize)`; prefix/suffix/separator add
     * 0 bits.
     */
    fun generatePasswords(
        o: PasswordOptions,
        random: SecureRandom = SecureRandom(),
    ): PasswordResult {
        if (o.length !in 4..256) throw IllegalArgumentException("密码长度必须在 4..256 之间：${o.length}")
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
        return base64Encode(b, urlSafe = urlSafe, padding = true)
    }

    private fun checkByteCount(byteCount: Int) {
        if (byteCount !in 1..1024) throw IllegalArgumentException("随机字节数必须在 1..1024 之间：$byteCount")
    }

    // ------------------------------------------------------------------
    // Hash / HMAC
    // ------------------------------------------------------------------

    enum class HashAlgo(val jca: String, val hmacJca: String) {
        SHA1("SHA-1", "HmacSHA1"),
        SHA256("SHA-256", "HmacSHA256"),
        SHA384("SHA-384", "HmacSHA384"),
        SHA512("SHA-512", "HmacSHA512"),
    }

    fun hash(algo: HashAlgo, input: ByteArray): ByteArray =
        MessageDigest.getInstance(algo.jca).digest(input)

    fun hmac(algo: HashAlgo, key: ByteArray, input: ByteArray): ByteArray {
        if (key.isEmpty()) throw IllegalArgumentException("HMAC 密钥不能为空")
        val mac = Mac.getInstance(algo.hmacJca)
        mac.init(SecretKeySpec(key, algo.hmacJca))
        return mac.doFinal(input)
    }

    // ------------------------------------------------------------------
    // Hex codec
    // ------------------------------------------------------------------

    private const val HEX_LOWER = "0123456789abcdef"
    private const val HEX_UPPER = "0123456789ABCDEF"

    fun hexEncode(bytes: ByteArray, upper: Boolean = false): String {
        val digits = if (upper) HEX_UPPER else HEX_LOWER
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            sb.append(digits[v shr 4]).append(digits[v and 0x0F])
        }
        return sb.toString()
    }

    /** Whitespace-tolerant; odd length or a non-hex character is an error. */
    fun hexDecode(text: String): ByteArray {
        val cleaned = text.filter { it != ' ' && it != '\t' && it != '\n' && it != '\r' }
        if (cleaned.length % 2 != 0) {
            throw IllegalArgumentException("十六进制字符串长度必须为偶数：${cleaned.length}")
        }
        val out = ByteArray(cleaned.length / 2)
        var i = 0
        while (i < cleaned.length) {
            val hi = hexValue(cleaned[i])
                ?: throw IllegalArgumentException("非法十六进制字符 '${cleaned[i]}'（位置 ${i + 1}）")
            val lo = hexValue(cleaned[i + 1])
                ?: throw IllegalArgumentException("非法十六进制字符 '${cleaned[i + 1]}'（位置 ${i + 2}）")
            out[i / 2] = ((hi shl 4) or lo).toByte()
            i += 2
        }
        return out
    }

    private fun hexValue(c: Char): Int? = when (c) {
        in '0'..'9' -> c - '0'
        in 'a'..'f' -> c - 'a' + 10
        in 'A'..'F' -> c - 'A' + 10
        else -> null
    }

    // ------------------------------------------------------------------
    // Base64 codec (own implementation; java.util.Base64 is API 26)
    // ------------------------------------------------------------------

    private const val B64_STD = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
    private const val B64_URL = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"

    fun base64Encode(bytes: ByteArray, urlSafe: Boolean = false, padding: Boolean = true): String {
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
                if (padding) sb.append("==")
            }
            2 -> {
                val v = ((bytes[i].toInt() and 0xFF) shl 16) or ((bytes[i + 1].toInt() and 0xFF) shl 8)
                sb.append(alphabet[(v shr 18) and 0x3F])
                sb.append(alphabet[(v shr 12) and 0x3F])
                sb.append(alphabet[(v shr 6) and 0x3F])
                if (padding) sb.append('=')
            }
        }
        return sb.toString()
    }

    /**
     * Strict per-variant alphabet (standard rejects `-_`, URL-safe rejects
     * `+/`), whitespace stripped, padding optional but, when present, must
     * be well-formed. Any other character or shape is an explicit error.
     */
    fun base64Decode(text: String, urlSafe: Boolean = false): ByteArray {
        val alphabet = if (urlSafe) B64_URL else B64_STD
        val cleaned = text.filter { it != ' ' && it != '\t' && it != '\n' && it != '\r' }
        if (cleaned.isEmpty()) return ByteArray(0)
        var pad = 0
        while (pad < cleaned.length && cleaned[cleaned.length - 1 - pad] == '=') pad++
        if (pad > 2) throw IllegalArgumentException("Base64 填充 '=' 最多 2 个")
        val data = cleaned.substring(0, cleaned.length - pad)
        if (data.contains('=')) throw IllegalArgumentException("Base64 填充 '=' 只能出现在末尾")
        if (data.length % 4 == 1) throw IllegalArgumentException("Base64 长度非法")
        if (pad > 0) {
            val expected = (4 - data.length % 4) % 4
            if (cleaned.length % 4 != 0 || pad != expected) {
                throw IllegalArgumentException("Base64 填充长度与数据长度不匹配")
            }
        }
        val out = ArrayList<Byte>(data.length * 3 / 4 + 3)
        var buffer = 0
        var bits = 0
        for ((index, c) in data.withIndex()) {
            val v = alphabet.indexOf(c)
            if (v < 0) {
                throw IllegalArgumentException(
                    "非法 Base64 字符 '$c'（位置 ${index + 1}，${if (urlSafe) "URL 安全" else "标准"}字母表）",
                )
            }
            buffer = (buffer shl 6) or v
            bits += 6
            if (bits >= 8) {
                bits -= 8
                out.add(((buffer shr bits) and 0xFF).toByte())
                buffer = if (bits == 0) 0 else buffer and ((1 shl bits) - 1)
            }
        }
        val result = ByteArray(out.size)
        for (i in out.indices) result[i] = out[i]
        return result
    }

    // ------------------------------------------------------------------
    // URL percent codec (UTF-8)
    // ------------------------------------------------------------------

    private const val UNRESERVED =
        "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_.~"

    /** Reserved characters kept only in non-component (encodeURI-like) mode. */
    private const val RESERVED_KEPT = ":/?#[]@!\$&'()*+,;="

    /**
     * Percent-encodes [text] as UTF-8. Component mode (default) encodes
     * everything except RFC 3986 unreserved characters; non-component mode
     * additionally keeps reserved delimiters (like JS `encodeURI`).
     */
    fun urlEncode(text: String, component: Boolean = true): String {
        val bytes = utf8EncodeStrict(text)
        val sb = StringBuilder()
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            val c = v.toChar()
            if (v < 128 && (c in UNRESERVED || (!component && c in RESERVED_KEPT))) {
                sb.append(c)
            } else {
                sb.append('%').append(HEX_UPPER[v shr 4]).append(HEX_UPPER[v and 0x0F])
            }
        }
        return sb.toString()
    }

    /**
     * Decodes percent-escapes as UTF-8. `+` is a literal plus (component
     * semantics, not form encoding). A malformed `%` escape or invalid
     * UTF-8 byte sequence is an explicit error.
     */
    fun urlDecode(text: String): String {
        val bytes = ArrayList<Byte>(text.length)
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (c == '%') {
                if (i + 2 >= text.length) {
                    throw IllegalArgumentException("URL 百分号转义不完整（位置 ${i + 1}）")
                }
                val hi = hexValue(text[i + 1])
                    ?: throw IllegalArgumentException("URL 百分号转义非法（位置 ${i + 1}）")
                val lo = hexValue(text[i + 2])
                    ?: throw IllegalArgumentException("URL 百分号转义非法（位置 ${i + 1}）")
                bytes.add(((hi shl 4) or lo).toByte())
                i += 3
            } else {
                // Literal character: contribute its UTF-8 bytes (surrogate
                // pairs handled by encoding the code point as a unit).
                val end = if (c.isHighSurrogate() && i + 1 < text.length &&
                    text[i + 1].isLowSurrogate()
                ) i + 2 else i + 1
                for (b in utf8EncodeStrict(text.substring(i, end))) bytes.add(b)
                i = end
            }
        }
        val arr = ByteArray(bytes.size)
        for (j in bytes.indices) arr[j] = bytes[j]
        return utf8DecodeStrict(arr, "URL 解码结果不是合法 UTF-8")
    }

    private val UTF8: Charset get() = Charset.forName("UTF-8")

    private fun utf8EncodeStrict(text: String): ByteArray {
        return try {
            val buf = UTF8.newEncoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .encode(CharBuffer.wrap(text))
            val arr = ByteArray(buf.remaining())
            buf.get(arr)
            arr
        } catch (e: CharacterCodingException) {
            throw IllegalArgumentException("文本包含无法编码为 UTF-8 的字符（孤立代理项）")
        }
    }

    private fun utf8DecodeStrict(bytes: ByteArray, errorMessage: String): String {
        return try {
            UTF8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString()
        } catch (e: CharacterCodingException) {
            throw IllegalArgumentException(errorMessage)
        }
    }

    // ------------------------------------------------------------------
    // JWT decoding (NO signature verification)
    // ------------------------------------------------------------------

    data class JwtResult(
        val headerJson: String,
        val payloadJson: String,
        val algorithm: String?,
        val type: String?,
        val expiresAtSec: Long?,
        val issuedAtSec: Long?,
        val notBeforeSec: Long?,
        val signaturePresent: Boolean,
    )

    /**
     * Decodes a JWT's header/payload for display only. The signature is
     * **not verified** — never trust the claims for authorization.
     * Malformed structure, non-object header/payload, non-string alg/typ
     * or non-numeric exp/iat/nbf are explicit errors. Fractional numeric
     * dates are truncated toward zero to whole seconds.
     */
    fun decodeJwt(token: String): JwtResult {
        val parts = token.trim().split('.')
        if (parts.size != 3) {
            throw IllegalArgumentException("JWT 必须由 3 段组成（header.payload.signature），实际 ${parts.size} 段")
        }
        val header = decodeJwtPart(parts[0], "header")
        val payload = decodeJwtPart(parts[1], "payload")
        val signaturePresent = parts[2].isNotEmpty()
        if (signaturePresent) {
            try {
                base64Decode(parts[2], urlSafe = true)
            } catch (e: IllegalArgumentException) {
                throw IllegalArgumentException("JWT signature 段不是合法 Base64URL：${e.message}")
            }
        }
        return JwtResult(
            headerJson = renderJson(header, indent = 2, pretty = true),
            payloadJson = renderJson(payload, indent = 2, pretty = true),
            algorithm = stringClaim(header, "alg"),
            type = stringClaim(header, "typ"),
            expiresAtSec = numericDateClaim(payload, "exp"),
            issuedAtSec = numericDateClaim(payload, "iat"),
            notBeforeSec = numericDateClaim(payload, "nbf"),
            signaturePresent = signaturePresent,
        )
    }

    private fun decodeJwtPart(part: String, name: String): JsonNode.Obj {
        if (part.isEmpty()) throw IllegalArgumentException("JWT $name 段为空")
        val bytes = try {
            base64Decode(part, urlSafe = true)
        } catch (e: IllegalArgumentException) {
            throw IllegalArgumentException("JWT $name 段不是合法 Base64URL：${e.message}")
        }
        val text = utf8DecodeStrict(bytes, "JWT $name 段不是合法 UTF-8")
        val node = try {
            JsonParser(text).parse()
        } catch (e: IllegalArgumentException) {
            throw IllegalArgumentException("JWT $name 段不是合法 JSON：${e.message}")
        }
        return node as? JsonNode.Obj
            ?: throw IllegalArgumentException("JWT $name 段必须是 JSON 对象")
    }

    private fun stringClaim(obj: JsonNode.Obj, name: String): String? {
        val node = obj.entries.firstOrNull { it.first == name }?.second ?: return null
        return (node as? JsonNode.Str)?.value
            ?: throw IllegalArgumentException("JWT 字段 $name 必须是字符串")
    }

    private fun numericDateClaim(obj: JsonNode.Obj, name: String): Long? {
        val node = obj.entries.firstOrNull { it.first == name }?.second ?: return null
        val num = node as? JsonNode.Num
            ?: throw IllegalArgumentException("JWT 字段 $name 必须是数字（NumericDate）")
        return try {
            BigDecimal(num.lexeme).setScale(0, RoundingMode.DOWN).longValueExact()
        } catch (e: ArithmeticException) {
            throw IllegalArgumentException("JWT 字段 $name 超出范围：${num.lexeme}")
        } catch (e: NumberFormatException) {
            throw IllegalArgumentException("JWT 字段 $name 不是合法数字：${num.lexeme}")
        }
    }

    // ------------------------------------------------------------------
    // Timestamps
    // ------------------------------------------------------------------

    /**
     * Parses an epoch timestamp to milliseconds, auto-detecting the unit
     * by magnitude (significant digit count of the absolute value):
     * 1–10 digits = seconds, 11–13 = milliseconds, 14–16 = microseconds,
     * 17–19 = nanoseconds. Negatives are allowed; sub-millisecond
     * remainder truncates toward zero. A decimal point means decimal
     * seconds (e.g. `1700000000.123`), rounded half-up to milliseconds.
     */
    fun parseTimestampMillis(input: String): Long {
        val text = input.trim()
        if (text.isEmpty()) throw IllegalArgumentException("时间戳不能为空")
        if (text.contains('.')) {
            if (!Regex("^[+-]?(\\d+\\.\\d+|\\.\\d+)$").matches(text)) {
                throw IllegalArgumentException("时间戳格式非法：$input")
            }
            return try {
                BigDecimal(text).multiply(BigDecimal(1000))
                    .setScale(0, RoundingMode.HALF_UP).longValueExact()
            } catch (e: ArithmeticException) {
                throw IllegalArgumentException("时间戳超出范围：$input")
            }
        }
        if (!Regex("^[+-]?\\d+$").matches(text)) {
            throw IllegalArgumentException("时间戳格式非法：$input")
        }
        val significant = text.trimStart('+', '-').trimStart('0')
        if (significant.isEmpty()) return 0L
        val value = BigInteger(text)
        val millis = when (significant.length) {
            in 1..10 -> value.multiply(BigInteger.valueOf(1000))
            in 11..13 -> value
            in 14..16 -> value.divide(BigInteger.valueOf(1_000))
            in 17..19 -> value.divide(BigInteger.valueOf(1_000_000))
            else -> throw IllegalArgumentException("时间戳位数过多，无法识别单位：$input")
        }
        return try {
            millis.longValueExact()
        } catch (e: ArithmeticException) {
            throw IllegalArgumentException("时间戳超出范围：$input")
        }
    }

    /** `yyyy-MM-dd HH:mm:ss.SSS zzz` in [timeZone] (Locale.US zone names). */
    fun formatTimestamp(millis: Long, timeZone: TimeZone): String {
        val format = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS zzz", Locale.US)
        format.timeZone = timeZone
        format.isLenient = false
        return format.format(java.util.Date(millis))
    }

    /**
     * Strictly parses `yyyy-MM-dd[ HH:mm[:ss[.SSS]]]` (a `T` separator is
     * also accepted; fraction 1–3 digits) as local time in [timeZone].
     * Impossible dates (e.g. Feb 30) and nonexistent local times (DST
     * spring-forward gap) are explicit errors.
     */
    fun parseDateTimeToMillis(input: String, timeZone: TimeZone): Long {
        val text = input.trim()
        val match = Regex(
            "^(\\d{4})-(\\d{2})-(\\d{2})(?:[ T](\\d{2}):(\\d{2})(?::(\\d{2})(?:\\.(\\d{1,3}))?)?)?$",
        ).matchEntire(text) ?: throw IllegalArgumentException(
            "日期时间格式应为 yyyy-MM-dd[ HH:mm[:ss[.SSS]]]：$input",
        )
        val g = match.groupValues
        val year = g[1].toInt()
        val month = g[2].toInt()
        val day = g[3].toInt()
        val hour = if (g[4].isEmpty()) 0 else g[4].toInt()
        val minute = if (g[5].isEmpty()) 0 else g[5].toInt()
        val second = if (g[6].isEmpty()) 0 else g[6].toInt()
        val milli = if (g[7].isEmpty()) 0 else g[7].padEnd(3, '0').toInt()
        if (month !in 1..12) throw IllegalArgumentException("月份必须在 1..12 之间：$month")
        if (day !in 1..31) throw IllegalArgumentException("日期必须在 1..31 之间：$day")
        if (hour !in 0..23) throw IllegalArgumentException("小时必须在 0..23 之间：$hour")
        if (minute !in 0..59) throw IllegalArgumentException("分钟必须在 0..59 之间：$minute")
        if (second !in 0..59) throw IllegalArgumentException("秒必须在 0..59 之间：$second")

        val cal = GregorianCalendar(timeZone)
        cal.isLenient = false
        cal.clear()
        cal.set(year, month - 1, day, hour, minute, second)
        cal.set(Calendar.MILLISECOND, milli)
        val millis = try {
            cal.timeInMillis
        } catch (e: IllegalArgumentException) {
            throw IllegalArgumentException("日期不存在：$input")
        }
        // Round-trip check catches DST-gap normalization.
        if (cal.get(Calendar.YEAR) != year || cal.get(Calendar.MONTH) != month - 1 ||
            cal.get(Calendar.DAY_OF_MONTH) != day || cal.get(Calendar.HOUR_OF_DAY) != hour ||
            cal.get(Calendar.MINUTE) != minute || cal.get(Calendar.SECOND) != second
        ) {
            throw IllegalArgumentException("该本地时间不存在（可能处于夏令时跳变区间）：$input")
        }
        return millis
    }

    // ------------------------------------------------------------------
    // JSON format / minify (own recursive parser)
    // ------------------------------------------------------------------

    private const val JSON_MAX_INPUT = 1_000_000
    private const val JSON_MAX_DEPTH = 200

    /**
     * Pretty-prints JSON with [indent] spaces per level (0..16). Number
     * lexemes, key order and duplicate keys are preserved; string escapes
     * are decoded then re-encoded (unicode characters kept as-is, `/`
     * unescaped). Errors carry line/column.
     */
    fun jsonFormat(input: String, indent: Int = 2): String {
        if (indent !in 0..16) throw IllegalArgumentException("JSON 缩进必须在 0..16 之间：$indent")
        return renderJson(parseJsonChecked(input), indent = indent, pretty = true)
    }

    /** Minifies JSON with the same preservation rules as [jsonFormat]. */
    fun jsonMinify(input: String): String =
        renderJson(parseJsonChecked(input), indent = 0, pretty = false)

    private fun parseJsonChecked(input: String): JsonNode {
        if (input.length > JSON_MAX_INPUT) {
            throw IllegalArgumentException("JSON 输入超过上限 $JSON_MAX_INPUT 字符")
        }
        if (input.isBlank()) throw IllegalArgumentException("JSON 输入为空")
        return JsonParser(input).parse()
    }

    private sealed class JsonNode {
        class Obj(val entries: List<Pair<String, JsonNode>>) : JsonNode()
        class Arr(val items: List<JsonNode>) : JsonNode()
        class Str(val value: String) : JsonNode()
        class Num(val lexeme: String) : JsonNode()
        class Bool(val value: Boolean) : JsonNode()
        object Null : JsonNode()
    }

    private class JsonParser(private val input: String) {
        private var pos = 0

        fun parse(): JsonNode {
            val node = value(depth = 0)
            skipWhitespace()
            if (pos != input.length) fail("JSON 顶层值之后有多余内容")
            return node
        }

        private fun fail(message: String): Nothing {
            var line = 1
            var lineStart = 0
            var i = 0
            while (i < pos && i < input.length) {
                if (input[i] == '\n') {
                    line++
                    lineStart = i + 1
                }
                i++
            }
            throw IllegalArgumentException(
                "$message（第 $line 行第 ${pos - lineStart + 1} 列）",
            )
        }

        private fun skipWhitespace() {
            while (pos < input.length &&
                (input[pos] == ' ' || input[pos] == '\t' || input[pos] == '\n' || input[pos] == '\r')
            ) pos++
        }

        private fun peek(): Char? = if (pos < input.length) input[pos] else null

        private fun value(depth: Int): JsonNode {
            if (depth > JSON_MAX_DEPTH) fail("JSON 嵌套深度超过上限 $JSON_MAX_DEPTH")
            skipWhitespace()
            return when (val c = peek() ?: fail("JSON 输入意外结束")) {
                '{' -> obj(depth)
                '[' -> arr(depth)
                '"' -> JsonNode.Str(string())
                't' -> literal("true", JsonNode.Bool(true))
                'f' -> literal("false", JsonNode.Bool(false))
                'n' -> literal("null", JsonNode.Null)
                '-', in '0'..'9' -> number()
                else -> fail("JSON 出现非法字符 '$c'")
            }
        }

        private fun obj(depth: Int): JsonNode.Obj {
            pos++ // '{'
            val entries = ArrayList<Pair<String, JsonNode>>()
            skipWhitespace()
            if (peek() == '}') {
                pos++
                return JsonNode.Obj(entries)
            }
            while (true) {
                skipWhitespace()
                if (peek() != '"') fail("JSON 对象键必须是字符串")
                val key = string()
                skipWhitespace()
                if (peek() != ':') fail("JSON 对象键之后应为 ':'")
                pos++
                entries.add(key to value(depth + 1))
                skipWhitespace()
                when (peek()) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        return JsonNode.Obj(entries)
                    }
                    else -> fail("JSON 对象中应为 ',' 或 '}'")
                }
            }
        }

        private fun arr(depth: Int): JsonNode.Arr {
            pos++ // '['
            val items = ArrayList<JsonNode>()
            skipWhitespace()
            if (peek() == ']') {
                pos++
                return JsonNode.Arr(items)
            }
            while (true) {
                items.add(value(depth + 1))
                skipWhitespace()
                when (peek()) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        return JsonNode.Arr(items)
                    }
                    else -> fail("JSON 数组中应为 ',' 或 ']'")
                }
            }
        }

        private fun string(): String {
            pos++ // opening quote
            val sb = StringBuilder()
            while (true) {
                if (pos >= input.length) fail("JSON 字符串未闭合")
                val c = input[pos++]
                when {
                    c == '"' -> return sb.toString()
                    c == '\\' -> {
                        if (pos >= input.length) fail("JSON 字符串转义不完整")
                        when (val e = input[pos++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> sb.append(unicodeEscape())
                            else -> fail("JSON 字符串非法转义 '\\$e'")
                        }
                    }
                    c < ' ' -> fail("JSON 字符串包含未转义的控制字符")
                    else -> sb.append(c)
                }
            }
        }

        /** Decodes one `\uXXXX`, joining surrogate pairs; lone surrogates error. */
        private fun unicodeEscape(): String {
            val first = hex4()
            return when {
                first in 0xD800..0xDBFF -> {
                    if (pos + 1 < input.length && input[pos] == '\\' && input[pos + 1] == 'u') {
                        pos += 2
                        val second = hex4()
                        if (second !in 0xDC00..0xDFFF) fail("JSON 字符串代理对不完整")
                        String(charArrayOf(first.toChar(), second.toChar()))
                    } else {
                        fail("JSON 字符串包含孤立的高代理项转义")
                    }
                }
                first in 0xDC00..0xDFFF -> fail("JSON 字符串包含孤立的低代理项转义")
                else -> first.toChar().toString()
            }
        }

        private fun hex4(): Int {
            if (pos + 4 > input.length) fail("JSON \\u 转义不完整")
            var v = 0
            repeat(4) {
                val d = hexValue(input[pos]) ?: fail("JSON \\u 转义包含非法十六进制字符")
                v = (v shl 4) or d
                pos++
            }
            return v
        }

        private fun number(): JsonNode.Num {
            val start = pos
            if (peek() == '-') pos++
            when {
                peek() == '0' -> pos++
                peek() != null && peek() in '1'..'9' -> {
                    while (peek() != null && peek() in '0'..'9') pos++
                }
                else -> fail("JSON 数字格式非法")
            }
            if (peek() == '.') {
                pos++
                if (peek() == null || peek() !in '0'..'9') fail("JSON 数字小数部分非法")
                while (peek() != null && peek() in '0'..'9') pos++
            }
            if (peek() == 'e' || peek() == 'E') {
                pos++
                if (peek() == '+' || peek() == '-') pos++
                if (peek() == null || peek() !in '0'..'9') fail("JSON 数字指数部分非法")
                while (peek() != null && peek() in '0'..'9') pos++
            }
            return JsonNode.Num(input.substring(start, pos))
        }

        private fun literal(word: String, node: JsonNode): JsonNode {
            if (!input.regionMatches(pos, word, 0, word.length)) {
                fail("JSON 字面量非法，应为 $word")
            }
            pos += word.length
            return node
        }
    }

    private fun renderJson(node: JsonNode, indent: Int, pretty: Boolean): String {
        val sb = StringBuilder()
        renderJsonInto(node, indent, pretty, level = 0, sb)
        return sb.toString()
    }

    private fun renderJsonInto(
        node: JsonNode,
        indent: Int,
        pretty: Boolean,
        level: Int,
        sb: StringBuilder,
    ) {
        when (node) {
            is JsonNode.Obj -> {
                if (node.entries.isEmpty()) {
                    sb.append("{}")
                    return
                }
                sb.append('{')
                node.entries.forEachIndexed { index, (key, child) ->
                    if (index > 0) sb.append(',')
                    if (pretty) {
                        sb.append('\n')
                        repeat(indent * (level + 1)) { sb.append(' ') }
                    }
                    appendJsonString(key, sb)
                    sb.append(if (pretty) ": " else ":")
                    renderJsonInto(child, indent, pretty, level + 1, sb)
                }
                if (pretty) {
                    sb.append('\n')
                    repeat(indent * level) { sb.append(' ') }
                }
                sb.append('}')
            }
            is JsonNode.Arr -> {
                if (node.items.isEmpty()) {
                    sb.append("[]")
                    return
                }
                sb.append('[')
                node.items.forEachIndexed { index, child ->
                    if (index > 0) sb.append(',')
                    if (pretty) {
                        sb.append('\n')
                        repeat(indent * (level + 1)) { sb.append(' ') }
                    }
                    renderJsonInto(child, indent, pretty, level + 1, sb)
                }
                if (pretty) {
                    sb.append('\n')
                    repeat(indent * level) { sb.append(' ') }
                }
                sb.append(']')
            }
            is JsonNode.Str -> appendJsonString(node.value, sb)
            is JsonNode.Num -> sb.append(node.lexeme)
            is JsonNode.Bool -> sb.append(if (node.value) "true" else "false")
            JsonNode.Null -> sb.append("null")
        }
    }

    private fun appendJsonString(value: String, sb: StringBuilder) {
        sb.append('"')
        for (c in value) {
            when (c) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> if (c < ' ') {
                    sb.append("\\u")
                    sb.append(HEX_LOWER[(c.code shr 12) and 0xF])
                    sb.append(HEX_LOWER[(c.code shr 8) and 0xF])
                    sb.append(HEX_LOWER[(c.code shr 4) and 0xF])
                    sb.append(HEX_LOWER[c.code and 0xF])
                } else {
                    sb.append(c)
                }
            }
        }
        sb.append('"')
    }

    // ------------------------------------------------------------------
    // Regex testing with a catastrophic-backtracking guard
    // ------------------------------------------------------------------

    data class RegexMatch(
        val value: String,
        val start: Int,
        val end: Int,
        val groups: List<String?>,
    )

    private const val REGEX_MAX_PATTERN = 500
    private const val REGEX_MAX_INPUT = 20_000
    private const val REGEX_MAX_MATCHES = 200
    private const val REGEX_MAX_ACCESSES = 2_000_000L

    /**
     * Finds all matches (at most 200; more is an explicit error).
     * The input is wrapped in a [CharSequence] that counts `charAt`/`length`
     * accesses and throws `正则执行超限` after 2,000,000, so catastrophic
     * patterns fail fast instead of hanging. Invalid patterns surface the
     * original [PatternSyntaxException] message.
     */
    fun regexTest(
        pattern: String,
        input: String,
        ignoreCase: Boolean = false,
        multiline: Boolean = false,
        dotAll: Boolean = false,
    ): List<RegexMatch> {
        if (pattern.length > REGEX_MAX_PATTERN) {
            throw IllegalArgumentException("正则表达式超过上限 $REGEX_MAX_PATTERN 字符")
        }
        if (input.length > REGEX_MAX_INPUT) {
            throw IllegalArgumentException("正则输入超过上限 $REGEX_MAX_INPUT 字符")
        }
        var flags = 0
        if (ignoreCase) flags = flags or Pattern.CASE_INSENSITIVE or Pattern.UNICODE_CASE
        if (multiline) flags = flags or Pattern.MULTILINE
        if (dotAll) flags = flags or Pattern.DOTALL
        val compiled = try {
            Pattern.compile(pattern, flags)
        } catch (e: PatternSyntaxException) {
            throw IllegalArgumentException("正则表达式无效：${e.message}")
        } catch (e: StackOverflowError) {
            throw IllegalArgumentException("正则执行超限：表达式嵌套过深")
        }
        val matcher = compiled.matcher(GuardedCharSequence(input, longArrayOf(0L)))
        val matches = ArrayList<RegexMatch>()
        try {
            while (matcher.find()) {
                if (matches.size >= REGEX_MAX_MATCHES) {
                    throw IllegalArgumentException("正则匹配数量超过上限 $REGEX_MAX_MATCHES，请缩小范围")
                }
                val groups = ArrayList<String?>(matcher.groupCount())
                for (g in 1..matcher.groupCount()) groups.add(matcher.group(g))
                matches.add(
                    RegexMatch(matcher.group(), matcher.start(), matcher.end(), groups),
                )
            }
        } catch (e: StackOverflowError) {
            throw IllegalArgumentException("正则执行超限：回溯过深")
        }
        return matches
    }

    private class GuardedCharSequence(
        private val inner: String,
        private val counter: LongArray,
    ) : CharSequence {
        private fun tick() {
            if (++counter[0] > REGEX_MAX_ACCESSES) {
                throw IllegalArgumentException(
                    "正则执行超限：字符访问超过 $REGEX_MAX_ACCESSES 次（疑似灾难性回溯）",
                )
            }
        }

        override val length: Int
            get() {
                tick()
                return inner.length
            }

        override fun get(index: Int): Char {
            tick()
            return inner[index]
        }

        override fun subSequence(startIndex: Int, endIndex: Int): CharSequence =
            GuardedCharSequence(inner.substring(startIndex, endIndex), counter)

        override fun toString(): String = inner
    }

    // ------------------------------------------------------------------
    // Color parsing / conversion / WCAG contrast
    // ------------------------------------------------------------------

    data class ColorResult(
        val r: Int,
        val g: Int,
        val b: Int,
        val a: Int,
        val hex: String,
        val rgbText: String,
        val hslText: String,
        val hsvText: String,
        val contrastBlack: Double,
        val contrastWhite: Double,
    )

    /**
     * Parses `#RGB`, `#RGBA`, `#RRGGBB`, `#AARRGGBB` (alpha first in the
     * 8-digit form), `rgb()/rgba()` (0–255 or percent channels, alpha
     * 0–1 or percent; comma or space/slash syntax) and `hsl()/hsla()`
     * (hue degrees, optional `deg`, wraps). [ColorResult.hex] is
     * `#RRGGBB`, or `#AARRGGBB` when alpha < 255. Contrast ratios are
     * WCAG 2.x against pure black/white, treating the color as opaque
     * (alpha ignored).
     */
    fun parseColor(input: String): ColorResult {
        val text = input.trim()
        if (text.isEmpty()) throw IllegalArgumentException("颜色不能为空")
        val rgba: IntArray = if (text.startsWith("#")) {
            parseHexColor(text)
        } else {
            parseFunctionColor(text)
        }
        val (r, g, b, a) = rgba
        val hex = if (a == 255) {
            "#%02X%02X%02X".format(Locale.US, r, g, b)
        } else {
            "#%02X%02X%02X%02X".format(Locale.US, a, r, g, b)
        }
        val alphaText = formatAlpha(a)
        val rgbText = if (a == 255) "rgb($r, $g, $b)" else "rgba($r, $g, $b, $alphaText)"
        val hsl = rgbToHsl(r, g, b)
        val hsv = rgbToHsv(r, g, b)
        val hslText = if (a == 255) {
            "hsl(${hsl[0]}, ${hsl[1]}%, ${hsl[2]}%)"
        } else {
            "hsla(${hsl[0]}, ${hsl[1]}%, ${hsl[2]}%, $alphaText)"
        }
        val hsvText = if (a == 255) {
            "hsv(${hsv[0]}, ${hsv[1]}%, ${hsv[2]}%)"
        } else {
            "hsva(${hsv[0]}, ${hsv[1]}%, ${hsv[2]}%, $alphaText)"
        }
        val luminance = relativeLuminance(r, g, b)
        return ColorResult(
            r = r, g = g, b = b, a = a,
            hex = hex,
            rgbText = rgbText,
            hslText = hslText,
            hsvText = hsvText,
            contrastBlack = (luminance + 0.05) / 0.05,
            contrastWhite = 1.05 / (luminance + 0.05),
        )
    }

    private fun parseHexColor(text: String): IntArray {
        val digits = text.substring(1)
        if (digits.any { hexValue(it) == null }) {
            throw IllegalArgumentException("十六进制颜色包含非法字符：$text")
        }
        fun pair(s: String): Int = s.toInt(16)
        fun expand(c: Char): Int = (hexValue(c)!! shl 4) or hexValue(c)!!
        return when (digits.length) {
            3 -> intArrayOf(expand(digits[0]), expand(digits[1]), expand(digits[2]), 255)
            4 -> intArrayOf(expand(digits[0]), expand(digits[1]), expand(digits[2]), expand(digits[3]))
            6 -> intArrayOf(
                pair(digits.substring(0, 2)), pair(digits.substring(2, 4)),
                pair(digits.substring(4, 6)), 255,
            )
            8 -> intArrayOf(
                pair(digits.substring(2, 4)), pair(digits.substring(4, 6)),
                pair(digits.substring(6, 8)), pair(digits.substring(0, 2)),
            )
            else -> throw IllegalArgumentException(
                "十六进制颜色应为 #RGB、#RGBA、#RRGGBB 或 #AARRGGBB：$text",
            )
        }
    }

    private fun parseFunctionColor(text: String): IntArray {
        val match = Regex("^(rgba?|hsla?)\\((.*)\\)$", RegexOption.IGNORE_CASE)
            .matchEntire(text)
            ?: throw IllegalArgumentException("无法识别的颜色格式：$text")
        val fn = match.groupValues[1].lowercase(Locale.US)
        val inner = match.groupValues[2].trim()
        val args: List<String> = if (inner.contains(',')) {
            inner.split(',').map { it.trim() }
        } else {
            inner.replace('/', ' ').split(Regex("\\s+")).filter { it.isNotEmpty() }
        }
        // rgba()/hsla() require alpha; rgb()/hsl() accept an optional 4th
        // alpha argument (modern space/slash syntax).
        val expectAlpha = fn.endsWith("a")
        if (args.size !in 3..4 || (expectAlpha && args.size != 4)) {
            throw IllegalArgumentException(
                "$fn() 需要 ${if (expectAlpha) "4" else "3 或 4"} 个参数，实际 ${args.size} 个",
            )
        }
        if (args.any { it.isEmpty() }) throw IllegalArgumentException("颜色参数不能为空：$text")
        val alpha = if (args.size == 4) parseAlpha(args[3]) else 255
        return if (fn.startsWith("rgb")) {
            intArrayOf(
                parseRgbChannel(args[0]), parseRgbChannel(args[1]),
                parseRgbChannel(args[2]), alpha,
            )
        } else {
            val hue = parseHue(args[0])
            val saturation = parsePercent(args[1], "饱和度")
            val lightness = parsePercent(args[2], "亮度")
            val rgb = hslToRgb(hue, saturation / 100.0, lightness / 100.0)
            intArrayOf(rgb[0], rgb[1], rgb[2], alpha)
        }
    }

    private fun parseNumber(text: String, what: String): Double {
        val value = text.toDoubleOrNull()
            ?: throw IllegalArgumentException("$what 不是合法数字：$text")
        if (value.isNaN() || value.isInfinite()) {
            throw IllegalArgumentException("$what 不是合法数字：$text")
        }
        return value
    }

    private fun parseRgbChannel(text: String): Int {
        return if (text.endsWith("%")) {
            val percent = parseNumber(text.dropLast(1), "RGB 通道")
            if (percent !in 0.0..100.0) throw IllegalArgumentException("RGB 通道百分比必须在 0..100 之间：$text")
            (percent * 255.0 / 100.0).roundToInt()
        } else {
            val value = parseNumber(text, "RGB 通道")
            if (value !in 0.0..255.0) throw IllegalArgumentException("RGB 通道必须在 0..255 之间：$text")
            value.roundToInt()
        }
    }

    private fun parseAlpha(text: String): Int {
        val fraction = if (text.endsWith("%")) {
            val percent = parseNumber(text.dropLast(1), "透明度")
            if (percent !in 0.0..100.0) throw IllegalArgumentException("透明度百分比必须在 0..100 之间：$text")
            percent / 100.0
        } else {
            val value = parseNumber(text, "透明度")
            if (value !in 0.0..1.0) throw IllegalArgumentException("透明度必须在 0..1 之间：$text")
            value
        }
        return (fraction * 255.0).roundToInt()
    }

    private fun parseHue(text: String): Double {
        val stripped = if (text.lowercase(Locale.US).endsWith("deg")) text.dropLast(3) else text
        val hue = parseNumber(stripped, "色相")
        return ((hue % 360.0) + 360.0) % 360.0
    }

    private fun parsePercent(text: String, what: String): Double {
        val stripped = if (text.endsWith("%")) text.dropLast(1) else text
        val value = parseNumber(stripped, what)
        if (value !in 0.0..100.0) throw IllegalArgumentException("$what 必须在 0..100% 之间：$text")
        return value
    }

    private fun formatAlpha(a: Int): String {
        var s = "%.3f".format(Locale.US, a / 255.0)
        if (s.contains('.')) s = s.trimEnd('0').trimEnd('.')
        return if (s.isEmpty()) "0" else s
    }

    private fun hslToRgb(hue: Double, saturation: Double, lightness: Double): IntArray {
        val chroma = (1.0 - abs(2.0 * lightness - 1.0)) * saturation
        val x = chroma * (1.0 - abs((hue / 60.0) % 2.0 - 1.0))
        val m = lightness - chroma / 2.0
        val (r1, g1, b1) = when {
            hue < 60 -> Triple(chroma, x, 0.0)
            hue < 120 -> Triple(x, chroma, 0.0)
            hue < 180 -> Triple(0.0, chroma, x)
            hue < 240 -> Triple(0.0, x, chroma)
            hue < 300 -> Triple(x, 0.0, chroma)
            else -> Triple(chroma, 0.0, x)
        }
        return intArrayOf(
            ((r1 + m) * 255.0).roundToInt(),
            ((g1 + m) * 255.0).roundToInt(),
            ((b1 + m) * 255.0).roundToInt(),
        )
    }

    /** Returns [hue 0..359, saturation %, lightness %] rounded. */
    private fun rgbToHsl(r: Int, g: Int, b: Int): IntArray {
        val (hue, saturation, lightness) = rgbToHslHsv(r, g, b)
        return intArrayOf(hue.roundToInt() % 360, (saturation * 100).roundToInt(), (lightness * 100).roundToInt())
    }

    /** Returns [hue 0..359, saturation %, value %] rounded. */
    private fun rgbToHsv(r: Int, g: Int, b: Int): IntArray {
        val rf = r / 255.0; val gf = g / 255.0; val bf = b / 255.0
        val maxC = max(rf, max(gf, bf))
        val minC = min(rf, min(gf, bf))
        val delta = maxC - minC
        val saturation = if (maxC == 0.0) 0.0 else delta / maxC
        return intArrayOf(
            hueDegrees(rf, gf, bf, maxC, delta).roundToInt() % 360,
            (saturation * 100).roundToInt(),
            (maxC * 100).roundToInt(),
        )
    }

    private fun rgbToHslHsv(r: Int, g: Int, b: Int): Triple<Double, Double, Double> {
        val rf = r / 255.0; val gf = g / 255.0; val bf = b / 255.0
        val maxC = max(rf, max(gf, bf))
        val minC = min(rf, min(gf, bf))
        val delta = maxC - minC
        val lightness = (maxC + minC) / 2.0
        val saturation = when {
            delta == 0.0 -> 0.0
            lightness > 0.5 -> delta / (2.0 - maxC - minC)
            else -> delta / (maxC + minC)
        }
        return Triple(hueDegrees(rf, gf, bf, maxC, delta), saturation, lightness)
    }

    private fun hueDegrees(r: Double, g: Double, b: Double, maxC: Double, delta: Double): Double {
        if (delta == 0.0) return 0.0
        val hue = when (maxC) {
            r -> 60.0 * (((g - b) / delta) % 6.0)
            g -> 60.0 * ((b - r) / delta + 2.0)
            else -> 60.0 * ((r - g) / delta + 4.0)
        }
        return ((hue % 360.0) + 360.0) % 360.0
    }

    private fun relativeLuminance(r: Int, g: Int, b: Int): Double {
        fun linear(channel: Int): Double {
            val c = channel / 255.0
            return if (c <= 0.03928) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)
        }
        return 0.2126 * linear(r) + 0.7152 * linear(g) + 0.0722 * linear(b)
    }

    // ------------------------------------------------------------------
    // CIDR (IPv4 + IPv6)
    // ------------------------------------------------------------------

    data class CidrResult(
        val version: Int,
        val network: String,
        val lastAddress: String,
        val firstHost: String,
        val lastHost: String,
        val prefix: Int,
        val totalAddresses: String,
        val usableHosts: String,
        val netmask: String?,
    )

    /**
     * Computes CIDR ranges; host bits in the input are masked off. A
     * missing `/prefix` means a host route (/32 or /128).
     *
     * IPv4 usable hosts: total − 2, except /31 = 2 (RFC 3021
     * point-to-point, both addresses usable) and /32 = 1.
     * IPv6 has no broadcast: usable = total − 1 (subnet-router anycast
     * excluded, first host = network + 1) for prefix ≤ 126, /127 = 2,
     * /128 = 1. IPv6 output is RFC 5952 canonical: lowercase, longest
     * zero run (≥ 2 groups) compressed with `::`, pure hex groups.
     * [CidrResult.netmask] is IPv4-only (null for IPv6).
     */
    fun cidr(input: String): CidrResult {
        val text = input.trim()
        if (text.isEmpty()) throw IllegalArgumentException("CIDR 不能为空")
        val slashParts = text.split('/')
        if (slashParts.size > 2) throw IllegalArgumentException("CIDR 格式非法：$input")
        val addressText = slashParts[0]
        if (addressText.isEmpty() || addressText.any { it.isWhitespace() }) {
            throw IllegalArgumentException("CIDR 地址非法：$input")
        }
        val isV6 = addressText.contains(':')
        val maxPrefix = if (isV6) 128 else 32
        val prefix = if (slashParts.size == 2) {
            val p = slashParts[1]
            if (p.isEmpty() || p.any { it !in '0'..'9' }) {
                throw IllegalArgumentException("CIDR 前缀长度非法：$input")
            }
            val value = p.toIntOrNull()
                ?: throw IllegalArgumentException("CIDR 前缀长度非法：$input")
            if (value !in 0..maxPrefix) {
                throw IllegalArgumentException(
                    "IPv${if (isV6) 6 else 4} 前缀长度必须在 0..$maxPrefix 之间：$value",
                )
            }
            value
        } else {
            maxPrefix
        }
        return if (isV6) cidrV6(addressText, prefix) else cidrV4(addressText, prefix)
    }

    private fun parseIpv4(text: String): Long {
        val parts = text.split('.')
        if (parts.size != 4) throw IllegalArgumentException("IPv4 地址应为四段点分十进制：$text")
        var value = 0L
        for (part in parts) {
            if (part.isEmpty() || part.length > 3 || part.any { it !in '0'..'9' }) {
                throw IllegalArgumentException("IPv4 地址段非法：$text")
            }
            if (part.length > 1 && part[0] == '0') {
                throw IllegalArgumentException("IPv4 地址段不允许前导零：$text")
            }
            val octet = part.toInt()
            if (octet > 255) throw IllegalArgumentException("IPv4 地址段必须在 0..255 之间：$text")
            value = (value shl 8) or octet.toLong()
        }
        return value
    }

    private fun formatIpv4(value: Long): String =
        "${(value shr 24) and 0xFF}.${(value shr 16) and 0xFF}." +
            "${(value shr 8) and 0xFF}.${value and 0xFF}"

    private fun cidrV4(addressText: String, prefix: Int): CidrResult {
        val address = parseIpv4(addressText)
        val mask = if (prefix == 0) 0L else (0xFFFFFFFFL shl (32 - prefix)) and 0xFFFFFFFFL
        val network = address and mask
        val last = network or (mask.inv() and 0xFFFFFFFFL)
        val total = BigInteger.ONE.shiftLeft(32 - prefix)
        val usable: BigInteger
        val firstHost: Long
        val lastHost: Long
        when {
            prefix <= 30 -> {
                usable = total.subtract(BigInteger.valueOf(2))
                firstHost = network + 1
                lastHost = last - 1
            }
            prefix == 31 -> { // RFC 3021: both addresses usable
                usable = BigInteger.valueOf(2)
                firstHost = network
                lastHost = last
            }
            else -> { // /32 host route
                usable = BigInteger.ONE
                firstHost = network
                lastHost = last
            }
        }
        return CidrResult(
            version = 4,
            network = formatIpv4(network),
            lastAddress = formatIpv4(last),
            firstHost = formatIpv4(firstHost),
            lastHost = formatIpv4(lastHost),
            prefix = prefix,
            totalAddresses = total.toString(),
            usableHosts = usable.toString(),
            netmask = formatIpv4(mask),
        )
    }

    private fun parseIpv6(text: String): BigInteger {
        if (text.contains('%')) throw IllegalArgumentException("IPv6 地址不支持 zone id：$text")
        if (text.contains(":::")) throw IllegalArgumentException("IPv6 地址格式非法：$text")
        var normalized = text
        if (text.contains('.')) {
            // Embedded IPv4 tail counts as two groups.
            val lastColon = text.lastIndexOf(':')
            if (lastColon < 0) throw IllegalArgumentException("IPv6 地址格式非法：$text")
            val v4 = parseIpv4(text.substring(lastColon + 1))
            normalized = text.substring(0, lastColon + 1) +
                ((v4 shr 16) and 0xFFFF).toString(16) + ":" + (v4 and 0xFFFF).toString(16)
        }
        fun parseGroups(side: String): List<Int> {
            if (side.isEmpty()) return emptyList()
            return side.split(':').map { group ->
                if (group.isEmpty() || group.length > 4 || group.any { hexValue(it) == null }) {
                    throw IllegalArgumentException("IPv6 地址组非法：$text")
                }
                group.toInt(16)
            }
        }
        val doubleColon = normalized.indexOf("::")
        val groups: List<Int> = if (doubleColon >= 0) {
            if (normalized.indexOf("::", doubleColon + 2) >= 0) {
                throw IllegalArgumentException("IPv6 地址只能包含一个 '::'：$text")
            }
            val left = parseGroups(normalized.substring(0, doubleColon))
            val right = parseGroups(normalized.substring(doubleColon + 2))
            if (left.size + right.size >= 8) {
                throw IllegalArgumentException("IPv6 地址组数过多：$text")
            }
            left + List(8 - left.size - right.size) { 0 } + right
        } else {
            val all = parseGroups(normalized)
            if (all.size != 8) throw IllegalArgumentException("IPv6 地址应为 8 组：$text")
            all
        }
        var value = BigInteger.ZERO
        for (group in groups) {
            value = value.shiftLeft(16).or(BigInteger.valueOf(group.toLong()))
        }
        return value
    }

    private fun formatIpv6(value: BigInteger): String {
        val groups = IntArray(8)
        for (i in 0..7) {
            groups[i] = value.shiftRight(16 * (7 - i))
                .and(BigInteger.valueOf(0xFFFF)).toInt()
        }
        // Longest run of >= 2 zero groups (first one wins ties).
        var bestStart = -1
        var bestLength = 0
        var i = 0
        while (i < 8) {
            if (groups[i] == 0) {
                var j = i
                while (j < 8 && groups[j] == 0) j++
                if (j - i > bestLength) {
                    bestLength = j - i
                    bestStart = i
                }
                i = j
            } else {
                i++
            }
        }
        if (bestLength < 2) {
            return groups.joinToString(":") { it.toString(16) }
        }
        val left = groups.slice(0 until bestStart).joinToString(":") { it.toString(16) }
        val right = groups.slice(bestStart + bestLength until 8)
            .joinToString(":") { it.toString(16) }
        return "$left::$right"
    }

    private fun cidrV6(addressText: String, prefix: Int): CidrResult {
        val address = parseIpv6(addressText)
        val hostBits = 128 - prefix
        val mask = if (prefix == 0) {
            BigInteger.ZERO
        } else {
            BigInteger.ONE.shiftLeft(prefix).subtract(BigInteger.ONE).shiftLeft(hostBits)
        }
        val network = address.and(mask)
        val last = network.or(BigInteger.ONE.shiftLeft(hostBits).subtract(BigInteger.ONE))
        val total = BigInteger.ONE.shiftLeft(hostBits)
        val usable: BigInteger
        val firstHost: BigInteger
        when {
            prefix <= 126 -> {
                usable = total.subtract(BigInteger.ONE)
                firstHost = network.add(BigInteger.ONE)
            }
            prefix == 127 -> {
                usable = BigInteger.valueOf(2)
                firstHost = network
            }
            else -> { // /128 host route
                usable = BigInteger.ONE
                firstHost = network
            }
        }
        return CidrResult(
            version = 6,
            network = formatIpv6(network),
            lastAddress = formatIpv6(last),
            firstHost = formatIpv6(firstHost),
            lastHost = formatIpv6(last),
            prefix = prefix,
            totalAddresses = total.toString(),
            usableHosts = usable.toString(),
            netmask = null,
        )
    }
}
