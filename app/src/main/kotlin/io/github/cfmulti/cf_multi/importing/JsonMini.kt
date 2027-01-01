package io.github.cfmulti.cf_multi.importing

/**
 * Minimal dependency-free JSON parser/encoder for the import shard.
 *
 * Zero third-party dependencies is a project rule and org.json is an
 * Android stub on the JVM, so the pure import logic carries its own
 * parser. Values map to: null, Boolean, Double (all numbers), String,
 * List<Any?>, LinkedHashMap<String, Any?>. Integral doubles encode
 * without a decimal point so envelope/metadata output matches the
 * Flutter JsonEncoder shape (e.g. `"version": 1`).
 */
internal object JsonMini {

    class ParseException(message: String) : Exception(message)

    fun parse(source: String): Any? {
        val p = Parser(source)
        p.skipWs()
        val value = p.value()
        p.skipWs()
        if (!p.atEnd()) throw ParseException("trailing characters at offset ${p.pos}")
        return value
    }

    fun encode(value: Any?, indent: Boolean = false): String {
        val sb = StringBuilder()
        write(sb, value, if (indent) 0 else -1)
        return sb.toString()
    }

    private fun write(sb: StringBuilder, value: Any?, level: Int) {
        when (value) {
            null -> sb.append("null")
            is Boolean -> sb.append(value.toString())
            is Int, is Long -> sb.append(value.toString())
            is Double -> sb.append(formatDouble(value))
            is String -> writeString(sb, value)
            is List<*> -> {
                if (value.isEmpty()) { sb.append("[]"); return }
                sb.append('[')
                value.forEachIndexed { i, item ->
                    if (i > 0) sb.append(',')
                    if (level >= 0) { sb.append('\n'); repeat((level + 1) * 2) { sb.append(' ') } }
                    write(sb, item, if (level >= 0) level + 1 else -1)
                }
                if (level >= 0) { sb.append('\n'); repeat(level * 2) { sb.append(' ') } }
                sb.append(']')
            }
            is Map<*, *> -> {
                if (value.isEmpty()) { sb.append("{}"); return }
                sb.append('{')
                var first = true
                for ((k, v) in value) {
                    if (!first) sb.append(',')
                    first = false
                    if (level >= 0) { sb.append('\n'); repeat((level + 1) * 2) { sb.append(' ') } }
                    writeString(sb, k.toString())
                    sb.append(if (level >= 0) ": " else ":")
                    write(sb, v, if (level >= 0) level + 1 else -1)
                }
                if (level >= 0) { sb.append('\n'); repeat(level * 2) { sb.append(' ') } }
                sb.append('}')
            }
            else -> writeString(sb, value.toString())
        }
    }

    private fun formatDouble(d: Double): String = when {
        d.isNaN() || d.isInfinite() -> throw IllegalArgumentException("non-finite JSON number")
        d == Math.floor(d) && Math.abs(d) < 9.007199254740992E15 -> d.toLong().toString()
        else -> d.toString()
    }

    private fun writeString(sb: StringBuilder, s: String) {
        sb.append('"')
        for (c in s) {
            when (c) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                else -> if (c.code < 0x20) sb.append(String.format("\\u%04x", c.code)) else sb.append(c)
            }
        }
        sb.append('"')
    }

    private class Parser(private val s: String) {
        var pos = 0
        fun atEnd() = pos >= s.length
        fun skipWs() { while (pos < s.length && s[pos] in " \t\n\r") pos++ }

        fun value(): Any? {
            if (pos >= s.length) throw ParseException("unexpected end of input")
            return when (s[pos]) {
                '{' -> obj()
                '[' -> arr()
                '"' -> string()
                't' -> literal("true", true)
                'f' -> literal("false", false)
                'n' -> literal("null", null)
                else -> number()
            }
        }

        private fun literal(word: String, v: Any?): Any? {
            if (!s.startsWith(word, pos)) throw ParseException("invalid literal at offset $pos")
            pos += word.length
            return v
        }

        private fun obj(): Map<String, Any?> {
            pos++ // {
            val map = LinkedHashMap<String, Any?>()
            skipWs()
            if (pos < s.length && s[pos] == '}') { pos++; return map }
            while (true) {
                skipWs()
                if (pos >= s.length || s[pos] != '"') throw ParseException("expected object key at offset $pos")
                val key = string()
                skipWs()
                if (pos >= s.length || s[pos] != ':') throw ParseException("expected ':' at offset $pos")
                pos++
                skipWs()
                map[key] = value()
                skipWs()
                if (pos >= s.length) throw ParseException("unterminated object")
                when (s[pos]) {
                    ',' -> pos++
                    '}' -> { pos++; return map }
                    else -> throw ParseException("expected ',' or '}' at offset $pos")
                }
            }
        }

        private fun arr(): List<Any?> {
            pos++ // [
            val list = ArrayList<Any?>()
            skipWs()
            if (pos < s.length && s[pos] == ']') { pos++; return list }
            while (true) {
                skipWs()
                list.add(value())
                skipWs()
                if (pos >= s.length) throw ParseException("unterminated array")
                when (s[pos]) {
                    ',' -> pos++
                    ']' -> { pos++; return list }
                    else -> throw ParseException("expected ',' or ']' at offset $pos")
                }
            }
        }

        private fun string(): String {
            pos++ // opening quote
            val sb = StringBuilder()
            while (true) {
                if (pos >= s.length) throw ParseException("unterminated string")
                val c = s[pos++]
                when (c) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (pos >= s.length) throw ParseException("unterminated escape")
                        when (val e = s[pos++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (pos + 4 > s.length) throw ParseException("bad \\u escape")
                                val hex = s.substring(pos, pos + 4)
                                val code = hex.toIntOrNull(16)
                                    ?: throw ParseException("bad \\u escape")
                                pos += 4
                                // Combine surrogate pairs when present.
                                if (code in 0xD800..0xDBFF && pos + 6 <= s.length &&
                                    s[pos] == '\\' && s[pos + 1] == 'u'
                                ) {
                                    val low = s.substring(pos + 2, pos + 6).toIntOrNull(16)
                                    if (low != null && low in 0xDC00..0xDFFF) {
                                        pos += 6
                                        sb.appendCodePoint(
                                            0x10000 + ((code - 0xD800) shl 10) + (low - 0xDC00),
                                        )
                                    } else sb.append(code.toChar())
                                } else sb.append(code.toChar())
                            }
                            else -> throw ParseException("invalid escape '\\$e'")
                        }
                    }
                    else -> {
                        if (c.code < 0x20) throw ParseException("control character in string")
                        sb.append(c)
                    }
                }
            }
        }

        private fun number(): Double {
            val start = pos
            if (pos < s.length && s[pos] == '-') pos++
            while (pos < s.length && s[pos].isDigit()) pos++
            if (pos < s.length && s[pos] == '.') {
                pos++
                while (pos < s.length && s[pos].isDigit()) pos++
            }
            if (pos < s.length && (s[pos] == 'e' || s[pos] == 'E')) {
                pos++
                if (pos < s.length && (s[pos] == '+' || s[pos] == '-')) pos++
                while (pos < s.length && s[pos].isDigit()) pos++
            }
            val text = s.substring(start, pos)
            return text.toDoubleOrNull()
                ?: throw ParseException("invalid number at offset $start")
        }
    }
}
