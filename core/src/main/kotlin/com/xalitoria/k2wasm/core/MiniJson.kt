package com.xalitoria.k2wasm.core

/** Minimal, zero-dependency RFC 8259 JSON parser and string escaper for k2wasm metadata/reports. */
internal object MiniJson {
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

    private class Parser(private val text: String) {
        var index: Int = 0

        fun skipWhitespace() {
            while (index < text.length && text[index].isWhitespace()) index++
        }

        fun readValue(): Any? {
            skipWhitespace()
            require(index < text.length) { "Unexpected end of JSON input" }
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
        }

        private fun readArray(): List<Any?> {
            expect('[')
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
        }

        private fun readString(): String {
            expect('"')
            val out = StringBuilder()
            while (index < text.length) {
                val ch = text[index++]
                if (ch == '"') return out.toString()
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
            while (index < text.length && text[index] in '0'..'9') index++
            var isFloat = false
            if (peek() == '.') {
                isFloat = true
                index++
                while (index < text.length && text[index] in '0'..'9') index++
            }
            if (peek() == 'e' || peek() == 'E') {
                isFloat = true
                index++
                if (peek() == '+' || peek() == '-') index++
                while (index < text.length && text[index] in '0'..'9') index++
            }
            val token = text.substring(start, index)
            return if (isFloat) token.toDouble() else token.toLong()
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
