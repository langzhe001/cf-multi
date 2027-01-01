package io.github.cfmulti.cf_multi.core

/**
 * Minimal strict JSON parser + writer, zero dependencies.
 *
 * Decision (documented in docs/data-compat.md): NOT org.json. org.json is
 * an Android stub that throws in host JVM unit tests, and the Flutter
 * build already shipped a hand-rolled parser for exactly this reason
 * (PassphraseEnvelope.kt `MiniJson` in the Flutter tree). This is that
 * parser, promoted to a shared core type and extended with a writer whose
 * escaping matches Dart `jsonEncode` (the writer that produced every
 * persisted payload in the Flutter build):
 *  - `"` and `\` escaped; control chars as \b \f \n \r \t or \u00XX;
 *  - `/` NOT escaped; non-ASCII emitted raw (UTF-8 on disk);
 *  - no spaces after `:` / `,`.
 *
 * Values: Map<String, Any?> (insertion-ordered), List<Any?>, String,
 * Long (integral numbers), Double (fraction/exponent), Boolean, null.
 * Duplicate object keys, trailing content, leading-zero numbers, raw
 * control chars in strings and nesting deeper than [MAX_DEPTH] are
 * rejected with [IllegalArgumentException].
 */
object MiniJson {
    private const val MAX_DEPTH = 256

    fun parse(text: String): Any? {
        val parser = Parser(text)
        val value = parser.parseValue(0)
        parser.skipWhitespace()
        if (!parser.atEnd()) throw IllegalArgumentException("trailing content")
        return value
    }

    /** Parse and require a JSON object at the top level. */
    fun parseObject(text: String): Map<String, Any?> {
        val value = parse(text)
        @Suppress("UNCHECKED_CAST")
        return value as? Map<String, Any?>
            ?: throw IllegalArgumentException("top level is not a JSON object")
    }

    fun stringify(value: Any?): String {
        val out = StringBuilder()
        writeValue(out, value, 0)
        return out.toString()
    }

    private fun writeValue(out: StringBuilder, value: Any?, depth: Int) {
        if (depth > MAX_DEPTH) throw IllegalArgumentException("JSON nesting too deep")
        when (value) {
            null -> out.append("null")
            is Boolean -> out.append(if (value) "true" else "false")
            is String -> writeString(out, value)
            is Int, is Long, is Short, is Byte -> out.append(value.toString())
            is Double -> {
                require(value.isFinite()) { "non-finite number is not JSON" }
                // Dart jsonEncode prints integral doubles as e.g. 1.0.
                out.append(value.toString())
            }
            is Float -> {
                require(value.isFinite()) { "non-finite number is not JSON" }
                out.append(value.toDouble().toString())
            }
            is Map<*, *> -> {
                out.append('{')
                var first = true
                for ((k, v) in value) {
                    require(k is String) { "JSON object key is not a string" }
                    if (!first) out.append(',')
                    first = false
                    writeString(out, k)
                    out.append(':')
                    writeValue(out, v, depth + 1)
                }
                out.append('}')
            }
            is Iterable<*> -> {
                out.append('[')
                var first = true
                for (item in value) {
                    if (!first) out.append(',')
                    first = false
                    writeValue(out, item, depth + 1)
                }
                out.append(']')
            }
            is Array<*> -> writeValue(out, value.asList(), depth)
            else -> throw IllegalArgumentException(
                "value of type ${value.javaClass.name} is not JSON-encodable",
            )
        }
    }

    private fun writeString(out: StringBuilder, text: String) {
        out.append('"')
        for (c in text) {
            when (c) {
                '"' -> out.append("\\\"")
                '\\' -> out.append("\\\\")
                '\b' -> out.append("\\b")
                '\u000C' -> out.append("\\f")
                '\n' -> out.append("\\n")
                '\r' -> out.append("\\r")
                '\t' -> out.append("\\t")
                else -> {
                    if (c < ' ') {
                        out.append("\\u")
                        out.append(c.code.toString(16).padStart(4, '0'))
                    } else {
                        out.append(c)
                    }
                }
            }
        }
        out.append('"')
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

        fun parseValue(depth: Int): Any? {
            if (depth > MAX_DEPTH) throw IllegalArgumentException("JSON nesting too deep")
            skipWhitespace()
            if (atEnd()) throw IllegalArgumentException("unexpected end")
            return when (text[pos]) {
                '{' -> parseObject(depth)
                '[' -> parseArray(depth)
                '"' -> parseString()
                't' -> parseLiteral("true", true)
                'f' -> parseLiteral("false", false)
                'n' -> parseLiteral("null", null)
                else -> parseNumber()
            }
        }

        private fun parseObject(depth: Int): Map<String, Any?> {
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
                map[key] = parseValue(depth + 1)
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

        private fun parseArray(depth: Int): List<Any?> {
            expect('[')
            val list = ArrayList<Any?>()
            skipWhitespace()
            if (!atEnd() && text[pos] == ']') {
                pos++
                return list
            }
            while (true) {
                list.add(parseValue(depth + 1))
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
                                // Appended as a UTF-16 code unit; a surrogate
                                // pair arrives as two \u escapes and recombines
                                // in the String, same as Dart.
                                out.append(hex.toInt(16).toChar())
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
            var leadingZero = false
            while (!atEnd() && text[pos].isDigit()) {
                if (digits == 0 && text[pos] == '0') leadingZero = true
                pos++
                digits++
            }
            if (leadingZero && digits > 1) {
                throw IllegalArgumentException("leading zero in number")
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
