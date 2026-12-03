package com.self.gkd.engine

object GkdSelectorParser {
    fun parse(source: String): GkdSelector = Parser(source).parse()

    fun parseOrNull(source: String): GkdSelector? = try {
        parse(source)
    } catch (_: IllegalArgumentException) {
        null
    }

    private class Parser(private val source: String) {
        private var offset = 0
        private var expressionNodes = 0
        private var patternNodes = 0

        fun parse(): GkdSelector {
            val pattern = pattern()
            skipWhitespace()
            if (offset != source.length) fail("Expected the end of the selector")
            return GkdSelector(source, pattern)
        }

        private fun pattern(minPrecedence: Int = 1, depth: Int = 0): SelectorPattern {
            if (depth > MAX_EXPRESSION_DEPTH || ++patternNodes > MAX_EXPRESSION_NODES) fail("Selector is too deeply nested or large")
            skipWhitespace()
            val negated = take("!")
            if (negated) skipWhitespace()
            var left = if (take("(")) {
                val inner = pattern(depth = depth + 1)
                expect(")")
                if (negated) SelectorPattern.Negated(inner) else inner
            } else {
                if (negated) fail("Expected a grouped selector after '!'")
                chain()
            }
            while (true) {
                skipWhitespace()
                val and = source.startsWith("&&", offset)
                val precedence = if (and) 2 else if (source.startsWith("||", offset)) 1 else return left
                if (precedence < minPrecedence) return left
                offset += 2
                left = SelectorPattern.Logical(left, and, pattern(precedence + 1, depth + 1))
            }
        }

        private fun chain(): SelectorPattern.Chain {
            val segments = mutableListOf(segment())
            val connections = mutableListOf<SelectorConnection>()
            while (offset < source.length) {
                val whitespace = source[offset - 1].isWhitespace()
                val next = peek()
                val connection = when {
                    next == '>' || next == '<' || next == '+' || next == '-' -> connection()
                    whitespace && (next.isIdentifierStart() || next == '@' || next == '*' || next == '[') ->
                        SelectorConnection(ConnectionOperator.ANCESTOR, SelectorOffsets.All)
                    else -> break
                }
                if (segments.size == MAX_SEGMENTS) fail("Too many selector segments")
                connections += connection
                segments += segment()
            }
            val hints = linkedSetOf<FastQueryHint>()
            for (predicate in segments.last().predicates) collectHints(predicate, hints)
            val targetIndex = segments.indexOfLast { it.target }.takeIf { it >= 0 } ?: segments.lastIndex
            return SelectorPattern.Chain(segments, connections, targetIndex, hints.toList())
        }

        private fun segment(): SelectorSegment {
            skipWhitespace()
            val target = take("@")
            if (target) skipWhitespace()
            val className = when {
                take("*") || peek() == '[' -> null
                else -> buildString {
                    append(identifier())
                    while (take(".")) append('.').append(identifier())
                }
            }
            val predicates = mutableListOf<SelectorExpression>()
            while (take("[")) {
                expressionNodes = 0
                predicates += expression()
                expect("]")
            }
            skipWhitespace()
            return SelectorSegment(className, predicates, target)
        }

        private fun connection(): SelectorConnection {
            val operator = when {
                take(">>") -> return SelectorConnection(ConnectionOperator.ANCESTOR, SelectorOffsets.All)
                take("<<") -> ConnectionOperator.DESCENDANT
                take("->") -> ConnectionOperator.PREVIOUS_MATCH
                take(">") -> ConnectionOperator.ANCESTOR
                take("<") -> ConnectionOperator.CHILD
                take("+") -> ConnectionOperator.PREVIOUS_SIBLING
                take("-") -> ConnectionOperator.NEXT_SIBLING
                else -> fail("Expected a connection operator")
            }
            val immediate = offset
            skipWhitespace()
            val allowNegative = operator == ConnectionOperator.CHILD
            val offsets = when {
                take("(") -> parenthesizedOffsets(allowNegative)
                offset == immediate && peek() == 'n' && source.getOrNull(offset + 1)?.isWhitespace() == true -> {
                    offset++
                    SelectorOffsets.All
                }
                peek().isAsciiDigit() || peek() == '-' && source.getOrNull(offset + 1).isAsciiDigit() -> {
                    val term = offsetTerm()
                    if (term.variable) {
                        return SelectorConnection(operator, SelectorOffsets.Polynomial(checkedCount(term.value, false), 0))
                    }
                    val first = checkedCount(term.value, allowNegative)
                    skipWhitespace()
                    when {
                        take("-") -> SelectorOffsets.Range(first, readCount(allowNegative))
                        take("+") -> {
                            if (first < 1) fail("Open-ended offsets must be positive")
                            SelectorOffsets.From(first)
                        }
                        else -> SelectorOffsets.Exact(first)
                    }
                }
                operator == ConnectionOperator.CHILD || operator == ConnectionOperator.DESCENDANT -> SelectorOffsets.All
                else -> SelectorOffsets.Exact(1)
            }
            return SelectorConnection(operator, offsets)
        }

        private fun parenthesizedOffsets(allowNegative: Boolean): SelectorOffsets {
            val first = offsetTerm()
            skipWhitespace()
            if (!first.variable && take(",")) {
                val values = mutableListOf(checkedCount(first.value, allowNegative))
                do {
                    values += readCount(allowNegative)
                    skipWhitespace()
                } while (take(","))
                expect(")")
                return SelectorOffsets.Tuple(values)
            }
            if (!first.variable && take(")")) return SelectorOffsets.Exact(checkedCount(first.value, allowNegative))

            var coefficient = if (first.variable) first.value else 0
            var constant = if (first.variable) 0 else first.value
            if (peek() == '+' || peek() == '-') {
                val second = offsetTerm()
                if (first.variable == second.variable) fail("Expected one variable and one constant offset")
                if (second.variable) coefficient = second.value else constant = second.value
                skipWhitespace()
            }
            expect(")")
            if (coefficient == 0 || (coefficient < 0 && coefficient.toLong() + constant <= 0)) {
                fail("Polynomial has no positive offsets")
            }
            return SelectorOffsets.Polynomial(coefficient, constant)
        }

        private data class OffsetTerm(val value: Int, val variable: Boolean)

        private fun offsetTerm(): OffsetTerm {
            skipWhitespace()
            val negative = take("-")
            if (!negative) take("+")
            skipWhitespace()
            val start = offset
            readDigits()
            val digits = source.substring(start, offset)
            val variable = take("n")
            if (!variable && digits.isEmpty()) fail("Expected a connection offset")
            val signed = (if (negative) "-" else "") + digits.ifEmpty { "1" }
            return OffsetTerm(signed.toIntOrNull() ?: fail("Invalid connection offset"), variable)
        }

        private fun readCount(allowNegative: Boolean): Int {
            val term = offsetTerm()
            if (term.variable) fail("Expected an integer offset")
            return checkedCount(term.value, allowNegative)
        }

        private fun checkedCount(value: Int, allowNegative: Boolean): Int {
            if (value == 0 || (value < 0 && !allowNegative)) fail("Invalid connection offset")
            return value
        }

        private fun expression(minPrecedence: Int = 1, depth: Int = 0): SelectorExpression {
            var left = operand(depth)
            while (true) {
                skipWhitespace()
                val operator = operators.firstOrNull { source.startsWith(it.token, offset) } ?: return left
                if (operator.precedence < minPrecedence) return left
                offset += operator.token.length
                countExpressionNode()
                val right = expression(operator.precedence + 1, depth + 1)
                left = SelectorExpression.Binary(left, operator.operator, right)
            }
        }

        private fun operand(depth: Int): SelectorExpression {
            if (depth > MAX_EXPRESSION_DEPTH) fail("Expression is nested too deeply")
            countExpressionNode()
            skipWhitespace()
            val unary = when {
                take("!") -> UnaryOperator.NOT
                take("-") -> UnaryOperator.NEGATE
                take("+") -> UnaryOperator.POSITIVE
                else -> null
            }
            if (unary != null) return SelectorExpression.Unary(unary, operand(depth + 1))

            val first = peek()
            var result = when {
                take("(") -> expression(depth = depth + 1).also { expect(")") }
                first == '\'' || first == '"' || first == '`' -> SelectorExpression.Literal(string(first))
                first.isAsciiDigit() || first == '.' -> SelectorExpression.Literal(number())
                else -> when (val name = identifier()) {
                    "true" -> SelectorExpression.Literal(true)
                    "false" -> SelectorExpression.Literal(false)
                    "null" -> SelectorExpression.Literal(null)
                    else -> access(null, name, depth)
                }
            }
            skipWhitespace()
            while (take(".")) {
                countExpressionNode()
                skipWhitespace()
                result = access(result, identifier(), depth)
                skipWhitespace()
            }
            return result
        }

        private fun access(receiver: SelectorExpression?, name: String, depth: Int): SelectorExpression.Access {
            skipWhitespace()
            if (!take("(")) return SelectorExpression.Access(receiver, name)
            val arguments = mutableListOf<SelectorExpression>()
            skipWhitespace()
            if (!take(")")) {
                do arguments += expression(depth = depth + 1) while (take(","))
                expect(")")
            }
            return SelectorExpression.Access(receiver, name, arguments)
        }

        private fun number(): Number {
            val start = offset
            readDigits()
            if (peek() == '.' && !source.getOrNull(offset + 1).isIdentifierStart()) {
                offset++
                readDigits()
            }
            if (offset == start) fail("Expected a number")
            if (take("e") || take("E")) {
                if (!take("+")) take("-")
                val digitsStart = offset
                readDigits()
                if (digitsStart == offset) fail("Expected an exponent")
            }
            val value = source.substring(start, offset)
            return value.toLongOrNull() ?: value.toDoubleOrNull()?.takeIf(Double::isFinite) ?: fail("Invalid number")
        }

        private fun readDigits() {
            while (peek().isAsciiDigit()) offset++
        }

        private fun identifier(): String {
            if (!peek().isIdentifierStart()) fail("Expected an identifier")
            val start = offset++
            while (peek()?.let { it.isLetterOrDigit() || it == '_' || it == '$' } == true) {
                if (source.startsWith("$=", offset)) break
                offset++
            }
            return source.substring(start, offset)
        }

        private fun string(quote: Char): String = buildString {
            offset++
            while (true) {
                val char = peek() ?: fail("Unterminated string")
                offset++
                if (char == quote) break
                if (char != '\\') {
                    append(char)
                    continue
                }
                val escape = peek() ?: fail("Unterminated escape")
                offset++
                when (escape) {
                    '\\', '"', '\'', '`', '/' -> append(escape)
                    'n' -> append('\n')
                    'r' -> append('\r')
                    't' -> append('\t')
                    'b' -> append('\b')
                    'f' -> append('\u000c')
                    'u' -> append(hexEscape(4))
                    'x' -> append(hexEscape(2))
                    else -> append('\\').append(escape)
                }
            }
        }

        private fun hexEscape(length: Int): Char {
            val end = offset + length
            if (end > source.length) fail("Incomplete hexadecimal escape")
            val value = source.substring(offset, end).toIntOrNull(16) ?: fail("Invalid hexadecimal escape")
            offset = end
            return value.toChar()
        }

        private fun countExpressionNode() {
            if (++expressionNodes > MAX_EXPRESSION_NODES) fail("Expression is too large")
        }

        private fun skipWhitespace() {
            while (peek()?.isWhitespace() == true) offset++
        }

        private fun peek(): Char? = source.getOrNull(offset)

        private fun take(token: String): Boolean {
            if (!source.startsWith(token, offset)) return false
            offset += token.length
            return true
        }

        private fun expect(token: String) {
            if (!take(token)) fail("Expected '$token'")
        }

        private fun fail(message: String): Nothing = throw IllegalArgumentException("$message at offset $offset")
    }

    private fun collectHints(expression: SelectorExpression, hints: MutableSet<FastQueryHint>) {
        if (expression !is SelectorExpression.Binary) return
        if (expression.operator == BinaryOperator.AND) {
            collectHints(expression.left, hints)
            collectHints(expression.right, hints)
            return
        }
        val property = expression.left as? SelectorExpression.Access ?: return
        if (property.receiver != null || property.arguments != null) return
        val value = (expression.right as? SelectorExpression.Literal)?.value as? String ?: return
        if (value.isEmpty()) return
        when (expression.operator) {
            BinaryOperator.EQUAL -> when (property.name) {
                "id" -> hints += FastQueryHint.ById(value)
                "vid" -> hints += FastQueryHint.ByVid(value)
                "text" -> hints += FastQueryHint.ByText(value)
            }
            BinaryOperator.STARTS_WITH, BinaryOperator.CONTAINS, BinaryOperator.ENDS_WITH -> {
                if (property.name == "text") hints += FastQueryHint.ByText(value)
            }
            else -> Unit
        }
    }

    private data class Operator(val token: String, val operator: BinaryOperator, val precedence: Int)

    private val operators = listOf(
        Operator("!~=", BinaryOperator.NOT_REGEX, 3),
        Operator("!^=", BinaryOperator.NOT_STARTS_WITH, 3),
        Operator("!*=", BinaryOperator.NOT_CONTAINS, 3),
        Operator("!$=", BinaryOperator.NOT_ENDS_WITH, 3),
        Operator("||", BinaryOperator.OR, 1),
        Operator("&&", BinaryOperator.AND, 2),
        Operator("!=", BinaryOperator.NOT_EQUAL, 3),
        Operator("<=", BinaryOperator.LESS_OR_EQUAL, 3),
        Operator(">=", BinaryOperator.GREATER_OR_EQUAL, 3),
        Operator("^=", BinaryOperator.STARTS_WITH, 3),
        Operator("*=", BinaryOperator.CONTAINS, 3),
        Operator("$=", BinaryOperator.ENDS_WITH, 3),
        Operator("~=", BinaryOperator.REGEX, 3),
        Operator("=", BinaryOperator.EQUAL, 3),
        Operator("<", BinaryOperator.LESS, 3),
        Operator(">", BinaryOperator.GREATER, 3),
        Operator("+", BinaryOperator.ADD, 4),
        Operator("-", BinaryOperator.SUBTRACT, 4),
        Operator("*", BinaryOperator.MULTIPLY, 5),
        Operator("/", BinaryOperator.DIVIDE, 5),
        Operator("%", BinaryOperator.REMAINDER, 5),
    )

    private fun Char?.isAsciiDigit(): Boolean = this != null && this in '0'..'9'

    private fun Char?.isIdentifierStart(): Boolean = this != null && (isLetter() || this == '_' || this == '$')

    private const val MAX_SEGMENTS = 128
    private const val MAX_EXPRESSION_DEPTH = 64
    private const val MAX_EXPRESSION_NODES = 512
}
