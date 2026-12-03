package com.self.gkd.engine

import kotlinx.serialization.json.JsonPrimitive
import java.math.BigInteger

object Json5Parser {
    fun toStrictJson(input: String): String = Parser(input).convert()

    private class Parser(private val input: String) {
        private var offset = 0
        private val output = StringBuilder(input.length)

        fun convert(): String {
            value(0)
            skipTrivia()
            if (offset != input.length) fail("Unexpected content after value")
            return output.toString()
        }

        private fun value(depth: Int) {
            if (depth > 256) fail("JSON5 nesting exceeds 256 levels")
            skipTrivia()
            when (val first = peek()) {
                '{' -> container('{', '}', depth)
                '[' -> container('[', ']', depth)
                '"', '\'' -> output.append(JsonPrimitive(readString(first)))
                null -> fail("Expected a value")
                else -> output.append(normalizeLiteral(readLiteral()))
            }
        }

        private fun container(open: Char, close: Char, depth: Int) {
            offset++
            output.append(open)
            skipTrivia()
            while (peek() != close) {
                if (open == '{') {
                    val key = when (val first = peek()) {
                        '"', '\'' -> readString(first)
                        else -> readIdentifier()
                    }
                    output.append(JsonPrimitive(key)).append(':')
                    skipTrivia()
                    if (!take(':')) fail("Expected ':' after object key")
                }
                value(depth + 1)
                skipTrivia()
                if (peek() == close) break
                if (!take(',')) fail("Expected ',' or '$close'")
                skipTrivia()
                if (peek() != close) output.append(',')
            }
            offset++
            output.append(close)
        }

        private fun readString(quote: Char): String = buildString {
            offset++
            while (true) {
                val char = peek() ?: fail("Unterminated string")
                offset++
                when (char) {
                    quote -> break
                    '\r', '\n' -> fail("Unescaped line break in string")
                    '\\' -> {
                        val escape = peek() ?: fail("Unterminated escape")
                        offset++
                        when (escape) {
                            '\r' -> take('\n')
                            '\n', '\u2028', '\u2029' -> Unit
                            'b' -> append('\b')
                            'f' -> append('\u000c')
                            'n' -> append('\n')
                            'r' -> append('\r')
                            't' -> append('\t')
                            'v' -> append('\u000b')
                            'u' -> append(readHex(4))
                            'x' -> append(readHex(2))
                            '0' -> {
                                if (peek()?.isDigit() == true) fail("Invalid octal escape")
                                append('\u0000')
                            }
                            in '1'..'9' -> fail("Invalid numeric escape")
                            else -> append(escape)
                        }
                    }
                    else -> append(char)
                }
            }
        }

        private fun readIdentifier(): String = buildString {
            while (offset < input.length) {
                val escaped = peek() == '\\'
                val codePoint = if (escaped) {
                    offset++
                    if (!take('u')) fail("Expected Unicode escape in object key")
                    readHex(4).code
                } else {
                    input.codePointAt(offset)
                }
                val valid = if (isEmpty()) isIdentifierStart(codePoint) else isIdentifierPart(codePoint)
                if (!valid) {
                    if (escaped) fail("Invalid character in object key")
                    break
                }
                appendCodePoint(codePoint)
                if (!escaped) offset += Character.charCount(codePoint)
            }
            if (isEmpty()) fail("Expected an object key")
        }

        private fun readHex(length: Int): Char {
            var value = 0
            repeat(length) {
                val digit = peek()?.digitToIntOrNull(16) ?: fail("Expected a hexadecimal digit")
                offset++
                value = value * 16 + digit
            }
            return value.toChar()
        }

        private fun readLiteral(): String {
            val start = offset
            while (offset < input.length) {
                val char = input[offset]
                if (char.isJson5Whitespace() || char in ",]}:/") break
                offset++
            }
            if (start == offset) fail("Expected a value")
            return input.substring(start, offset)
        }

        private fun normalizeLiteral(literal: String): String {
            when (literal) {
                "true", "false", "null" -> return literal
                "Infinity", "+Infinity", "-Infinity", "NaN", "+NaN", "-NaN" -> return "null"
            }

            if (hexNumber.matches(literal)) {
                val digits = literal.removePrefix("+").removePrefix("-").substring(2)
                val number = BigInteger(digits, 16)
                return (if (literal.startsWith('-')) number.negate() else number).toString()
            }

            val decimal = decimalNumber.matchEntire(literal) ?: fail("Invalid value '$literal'")
            val (sign, integer, dot, fraction, exponent) = decimal.destructured
            if ((integer.isEmpty() && fraction.isEmpty()) || (integer.length > 1 && integer[0] == '0')) {
                fail("Invalid value '$literal'")
            }
            return buildString {
                if (sign == "-") append('-')
                append(integer.ifEmpty { "0" })
                if (dot.isNotEmpty()) append('.').append(fraction.ifEmpty { "0" })
                append(exponent)
            }
        }

        private fun skipTrivia() {
            while (offset < input.length) {
                when {
                    input[offset].isJson5Whitespace() -> offset++
                    input.startsWith("//", offset) -> {
                        offset += 2
                        while (offset < input.length && input[offset] !in "\r\n\u2028\u2029") offset++
                    }
                    input.startsWith("/*", offset) -> {
                        val end = input.indexOf("*/", offset + 2)
                        if (end < 0) fail("Unterminated block comment")
                        offset = end + 2
                    }
                    else -> return
                }
            }
        }

        private fun take(char: Char): Boolean {
            if (peek() != char) return false
            offset++
            return true
        }

        private fun peek(): Char? = input.getOrNull(offset)
        private fun fail(message: String): Nothing = throw IllegalArgumentException("$message at offset $offset")
    }

    private val hexNumber = Regex("[+-]?0[xX][0-9a-fA-F]+")
    private val decimalNumber = Regex("([+-]?)([0-9]*)(?:([.])([0-9]*))?([eE][+-]?[0-9]+)?")

    private fun Char.isJson5Whitespace(): Boolean = isWhitespace() || this == '\uFEFF'

    private fun isIdentifierStart(codePoint: Int): Boolean =
        codePoint == '$'.code || codePoint == '_'.code || Character.isUnicodeIdentifierStart(codePoint)

    private fun isIdentifierPart(codePoint: Int): Boolean =
        isIdentifierStart(codePoint) || codePoint in 0x200C..0x200D ||
            (Character.isUnicodeIdentifierPart(codePoint) && !Character.isIdentifierIgnorable(codePoint))
}
