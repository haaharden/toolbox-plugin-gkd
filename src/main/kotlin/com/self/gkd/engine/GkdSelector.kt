package com.self.gkd.engine

sealed class FastQueryHint {
    data class ById(val fullId: String) : FastQueryHint()
    data class ByVid(val vid: String) : FastQueryHint()
    data class ByText(val text: String) : FastQueryHint()
}

class GkdSelector internal constructor(val source: String, internal val pattern: SelectorPattern) {
    val fastQueryHints: List<FastQueryHint> get() = pattern.fastQueryHints

    fun canFastQuery(): Boolean = fastQueryHints.isNotEmpty()
}

internal sealed interface SelectorPattern {
    val fastQueryHints: List<FastQueryHint>

    data class Chain(
        val segments: List<SelectorSegment>,
        val connections: List<SelectorConnection>,
        val targetIndex: Int,
        override val fastQueryHints: List<FastQueryHint>,
    ) : SelectorPattern

    data class Logical(val left: SelectorPattern, val and: Boolean, val right: SelectorPattern) : SelectorPattern {
        override val fastQueryHints: List<FastQueryHint> =
            if (and || (left.fastQueryHints.isNotEmpty() && right.fastQueryHints.isNotEmpty())) {
                (left.fastQueryHints + right.fastQueryHints).distinct()
            } else {
                emptyList()
            }
    }

    data class Negated(val operand: SelectorPattern) : SelectorPattern {
        override val fastQueryHints: List<FastQueryHint> = emptyList()
    }
}

internal data class SelectorSegment(val className: String?, val predicates: List<SelectorExpression>, val target: Boolean)

internal enum class ConnectionOperator { ANCESTOR, CHILD, DESCENDANT, PREVIOUS_SIBLING, NEXT_SIBLING, PREVIOUS_MATCH }

internal data class SelectorConnection(val operator: ConnectionOperator, val offsets: SelectorOffsets)

internal sealed interface SelectorOffsets {
    fun positions(count: Int): Sequence<Int>

    data object All : SelectorOffsets {
        override fun positions(count: Int): Sequence<Int> = (1..count).asSequence()
    }

    data class Exact(val value: Int) : SelectorOffsets {
        override fun positions(count: Int): Sequence<Int> = sequenceOf(resolve(value, count)).filter { it in 1..count }
    }

    data class Range(val first: Int, val last: Int) : SelectorOffsets {
        override fun positions(count: Int): Sequence<Int> =
            (resolve(first, count).coerceAtLeast(1)..resolve(last, count).coerceAtMost(count)).asSequence()
    }

    data class Tuple(val values: List<Int>) : SelectorOffsets {
        override fun positions(count: Int): Sequence<Int> = values.map { resolve(it, count) }
            .filter { it in 1..count }
            .distinct()
            .sorted()
            .asSequence()
    }

    data class From(val first: Int) : SelectorOffsets {
        override fun positions(count: Int): Sequence<Int> = (first..count).asSequence()
    }

    data class Polynomial(val coefficient: Int, val constant: Int) : SelectorOffsets {
        override fun positions(count: Int): Sequence<Int> {
            if (coefficient == 0) return Exact(constant).positions(count)
            val stride = kotlin.math.abs(coefficient.toLong())
            val firstTerm = coefficient.toLong() + constant
            val first = when {
                coefficient < 0 -> (firstTerm - 1) % stride + 1
                firstTerm > 0 -> firstTerm
                else -> stride - (-firstTerm % stride)
            }
            val end = if (coefficient < 0) minOf(firstTerm, count.toLong()) else count.toLong()
            return generateSequence(first) { it + stride }.takeWhile { it <= end }.map(Long::toInt)
        }
    }

    companion object {
        private fun resolve(offset: Int, count: Int): Int = if (offset < 0) count + (offset + 1) else offset
    }
}

internal enum class UnaryOperator { NOT, NEGATE, POSITIVE }

internal enum class BinaryOperator {
    OR, AND,
    EQUAL, NOT_EQUAL, LESS, LESS_OR_EQUAL, GREATER, GREATER_OR_EQUAL,
    STARTS_WITH, CONTAINS, ENDS_WITH, NOT_STARTS_WITH, NOT_CONTAINS, NOT_ENDS_WITH, REGEX, NOT_REGEX,
    ADD, SUBTRACT, MULTIPLY, DIVIDE, REMAINDER,
}

internal sealed interface SelectorExpression {
    data class Literal(val value: Any?) : SelectorExpression

    data class Access(
        val receiver: SelectorExpression?,
        val name: String,
        val arguments: List<SelectorExpression>? = null,
    ) : SelectorExpression

    data class Unary(val operator: UnaryOperator, val operand: SelectorExpression) : SelectorExpression

    class Binary(val left: SelectorExpression, val operator: BinaryOperator, val right: SelectorExpression) :
        SelectorExpression {
        private val literalRegex = if (operator == BinaryOperator.REGEX || operator == BinaryOperator.NOT_REGEX) {
            ((right as? Literal)?.value as? String)?.let(::Regex)
        } else {
            null
        }

        // An expression-valued pattern can change between nodes. Keep only the last compiled pattern.
        @Volatile private var lastRegex: Pair<String, Regex?>? = null

        fun regex(pattern: String): Regex? {
            literalRegex?.let { return it }
            lastRegex?.let { if (it.first == pattern) return it.second }
            val compiled = try {
                Regex(pattern)
            } catch (_: IllegalArgumentException) {
                null
            }
            lastRegex = pattern to compiled
            return compiled
        }
    }
}
