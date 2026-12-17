package com.xalitoria.k2wasm.core

/** Minimal, zero-dependency RFC 8259 JSON parser and string escaper for k2wasm metadata/reports. */
internal object MiniJson {
    private const val MAX_DEPTH: Int = 128

    fun quote(value: String): String = buildString(value.length + 2) {
        append('"')
        for (ch in value) {
            when (ch) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\b' -> append("\\b")
                '\u000C' -> append("\\f")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (ch.code < 0x20) {
                    append("\\u")
                    append(ch.code.toString(16).padStart(4, '0'))
                } else {
                    append(ch)
                }
            }
        }
        append('"')
    }

    fun parseObject(text: String): Map<String, Any?> {
        val parser = Parser(text)
        parser.skipWhitespace()
        val value = parser.readObject()
        parser.skipWhitespace()
        require(parser.index == text.length) { "Unexpected trailing JSON content at offset ${parser.index}" }
        return value
    }

    private fun isHexDigit(ch: Char): Boolean =
        ch in '0'..'9' || ch in 'a'..'f' || ch in 'A'..'F'

    private fun isJsonWhitespace(ch: Char): Boolean =
        ch == ' ' || ch == '\t' || ch == '\n' || ch == '\r'

    private class Parser(private val text: String) {
        var index: Int = 0
        private var depth: Int = 0

        fun skipWhitespace() {
            while (index < text.length && isJsonWhitespace(text[index])) index++
        }

        fun readValue(): Any? {
            skipWhitespace()
            require(index < text.length) { "Unexpected end of JSON input at offset $index" }
            return when (val ch = text[index]) {
                '{' -> readObject()
                '[' -> readArray()
                '"' -> readString()
                't' -> { consumeLiteral("true"); true }
                'f' -> { consumeLiteral("false"); false }
                'n' -> { consumeLiteral("null"); null }
                '-', in '0'..'9' -> readNumber()
                else -> throw IllegalArgumentException("Unexpected JSON character '$ch' at offset $index")
            }
        }

        fun readObject(): Map<String, Any?> {
            expect('{')
            depth++
            require(depth <= MAX_DEPTH) { "JSON nesting depth exceeds maximum of $MAX_DEPTH at offset $index" }
            try {
                val map = LinkedHashMap<String, Any?>()
                skipWhitespace()
                if (peek() == '}') {
                    index++
                    return map
                }
                while (true) {
                    skipWhitespace()
                    val key = readString()
                    skipWhitespace()
                    expect(':')
                    val value = readValue()
                    map[key] = value
                    skipWhitespace()
                    when (peek()) {
                        ',' -> index++
                        '}' -> { index++; return map }
                        else -> throw IllegalArgumentException("Expected ',' or '}' in JSON object at offset $index")
                    }
                }
            } finally {
                depth--
            }
        }

        private fun readArray(): List<Any?> {
            expect('[')
            depth++
            require(depth <= MAX_DEPTH) { "JSON nesting depth exceeds maximum of $MAX_DEPTH at offset $index" }
            try {
                val list = ArrayList<Any?>()
                skipWhitespace()
                if (peek() == ']') {
                    index++
                    return list
                }
                while (true) {
                    list.add(readValue())
                    skipWhitespace()
                    when (peek()) {
                        ',' -> index++
                        ']' -> { index++; return list }
                        else -> throw IllegalArgumentException("Expected ',' or ']' in JSON array at offset $index")
                    }
                }
            } finally {
                depth--
            }
        }

        private fun readString(): String {
            expect('"')
            val out = StringBuilder()
            while (index < text.length) {
                val ch = text[index++]
                if (ch == '"') return out.toString()
                if (ch.code < 0x20) {
                    throw IllegalArgumentException(
                        "Unescaped control character U+${ch.code.toString(16).padStart(4, '0')} in JSON string at offset ${index - 1}",
                    )
                }
                if (ch == '\\') {
                    require(index < text.length) { "Unterminated JSON escape at end of input" }
                    when (val esc = text[index++]) {
                        '"' -> out.append('"')
                        '\\' -> out.append('\\')
                        '/' -> out.append('/')
                        'b' -> out.append('\b')
                        'f' -> out.append('\u000C')
                        'n' -> out.append('\n')
                        'r' -> out.append('\r')
                        't' -> out.append('\t')
                        'u' -> {
                            require(index + 4 <= text.length) { "Truncated JSON unicode escape at offset $index" }
                            for (i in 0 until 4) {
                                require(isHexDigit(text[index + i])) {
                                    "Invalid hex digit '${text[index + i]}' in JSON unicode escape at offset ${index + i}"
                                }
                            }
                            val code = text.substring(index, index + 4).toInt(16)
                            index += 4
                            out.append(code.toChar())
                        }
                        else -> throw IllegalArgumentException("Invalid JSON escape '\\$esc' at offset ${index - 1}")
                    }
                } else {
                    out.append(ch)
                }
            }
            throw IllegalArgumentException("Unterminated JSON string")
        }

        private fun readNumber(): Number {
            val start = index
            if (peek() == '-') index++
            require(index < text.length && text[index] in '0'..'9') {
                "Invalid JSON number at offset $start"
            }
            if (text[index] == '0') {
                index++
                require(peek() !in '0'..'9') {
                    "Leading zeros are not allowed in JSON numbers at offset $start"
                }
            } else {
                while (index < text.length && text[index] in '0'..'9') index++
            }
            var isFloat = false
            if (peek() == '.') {
                isFloat = true
                index++
                require(index < text.length && text[index] in '0'..'9') {
                    "Expected digit after decimal point in JSON number at offset $start"
                }
                while (index < text.length && text[index] in '0'..'9') index++
            }
            if (peek() == 'e' || peek() == 'E') {
                isFloat = true
                index++
                if (peek() == '+' || peek() == '-') index++
                require(index < text.length && text[index] in '0'..'9') {
                    "Expected digit in JSON number exponent at offset $start"
                }
                while (index < text.length && text[index] in '0'..'9') index++
            }
            val token = text.substring(start, index)
            return try {
                if (isFloat) {
                    val value = token.toDouble()
                    require(value.isFinite()) { "JSON number out of Double range: '$token'" }
                    value
                } else {
                    token.toLong()
                }
            } catch (e: NumberFormatException) {
                throw IllegalArgumentException("Invalid JSON number '$token' at offset $start", e)
            }
        }

        private fun consumeLiteral(literal: String) {
            require(text.startsWith(literal, index)) { "Expected '$literal' at offset $index" }
            index += literal.length
        }

        private fun expect(ch: Char) {
            require(index < text.length && text[index] == ch) { "Expected '$ch' at offset $index" }
            index++
        }

        private fun peek(): Char = if (index < text.length) text[index] else '\u0000'
    }
}
