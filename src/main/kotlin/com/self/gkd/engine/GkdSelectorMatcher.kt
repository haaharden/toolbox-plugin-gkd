package com.self.gkd.engine

sealed class QueryResult {
    data class Matched(val node: NodeAdapter) : QueryResult()
    data object NotMatched : QueryResult()
    data object Incomplete : QueryResult()
}

object GkdSelectorMatcher {
    fun match(
        root: NodeAdapter,
        selector: GkdSelector,
        fastQuery: Boolean = false,
        matchRoot: Boolean = false,
        packageName: String? = root.packageName,
    ): NodeAdapter? = (matchDetailed(root, selector, fastQuery, matchRoot, packageName) as? QueryResult.Matched)?.node

    fun matchDetailed(
        root: NodeAdapter,
        selector: GkdSelector,
        fastQuery: Boolean = false,
        matchRoot: Boolean = false,
        packageName: String? = root.packageName,
    ): QueryResult {
        if (root.isIncomplete) return QueryResult.Incomplete
        val budget = SearchBudget()
        val missingPackage = packageName == null && selector.fastQueryHints.any { it is FastQueryHint.ByVid }
        val result = when {
            matchRoot -> matchPattern(root, selector.pattern, budget)
            fastQuery && selector.canFastQuery() && !missingPackage ->
                matchCandidates(fastCandidates(root, selector, packageName, budget), selector.pattern, budget)
            else -> matchCandidates(walkTree(root, includeRoot = true, budget), selector.pattern, budget)
        }
        return if (root.isIncomplete || budget.readFailed) QueryResult.Incomplete else result
    }

    fun matchesNode(node: NodeAdapter, selector: GkdSelector): NodeAdapter? =
        match(node, selector, matchRoot = true, packageName = null)

    private fun fastCandidates(
        root: NodeAdapter,
        selector: GkdSelector,
        packageName: String?,
        budget: SearchBudget,
    ): Sequence<NodeAdapter> = sequence {
        val idHints = selector.fastQueryHints.mapNotNull { hint ->
            when (hint) {
                is FastQueryHint.ById -> hint.fullId
                is FastQueryHint.ByVid -> "$packageName:id/${hint.vid}"
                is FastQueryHint.ByText -> null
            }
        }.distinct()
        for (id in idHints) yieldAll(budget.read(root) { root.findByViewId(id) } ?: return@sequence)
        for (hint in selector.fastQueryHints.filterIsInstance<FastQueryHint.ByText>()) {
            yieldAll(budget.read(root) { root.findByText(hint.text) } ?: return@sequence)
        }
    }

    private fun matchCandidates(
        candidates: Sequence<NodeAdapter>,
        pattern: SelectorPattern,
        budget: SearchBudget,
    ): QueryResult {
        var incomplete = false
        var visited = 0
        for (candidate in candidates) {
            if (++visited > MAX_VISITS) return QueryResult.Incomplete
            when (val result = matchPattern(candidate, pattern, budget)) {
                is QueryResult.Matched -> return result
                QueryResult.NotMatched -> Unit
                QueryResult.Incomplete -> incomplete = true
            }
            if (budget.readFailed || budget.workLimitReached) return QueryResult.Incomplete
        }
        return if (incomplete || budget.truncations > 0) QueryResult.Incomplete else QueryResult.NotMatched
    }

    private fun matchPattern(node: NodeAdapter, pattern: SelectorPattern, budget: SearchBudget): QueryResult =
        when (pattern) {
            is SelectorPattern.Chain -> matchSegment(MatchPath(node), pattern, pattern.segments.lastIndex, null, budget)
            is SelectorPattern.Negated -> when (matchPattern(node, pattern.operand, budget)) {
                is QueryResult.Matched -> QueryResult.NotMatched
                QueryResult.NotMatched -> QueryResult.Matched(node)
                QueryResult.Incomplete -> QueryResult.Incomplete
            }
            is SelectorPattern.Logical -> {
                val left = matchPattern(node, pattern.left, budget)
                when {
                    pattern.and && left == QueryResult.NotMatched -> left
                    !pattern.and && left is QueryResult.Matched -> left
                    else -> {
                        val right = matchPattern(node, pattern.right, budget)
                        when {
                            pattern.and && right == QueryResult.NotMatched -> right
                            !pattern.and && right is QueryResult.Matched -> right
                            left == QueryResult.Incomplete -> left
                            else -> right
                        }
                    }
                }
            }
        }

    private class MatchPath(val node: NodeAdapter, val previous: MatchPath? = null, val depth: Int = 0)

    private fun matchSegment(
        path: MatchPath,
        chain: SelectorPattern.Chain,
        segmentIndex: Int,
        target: NodeAdapter?,
        budget: SearchBudget,
    ): QueryResult {
        val node = path.node
        if (!budget.spend()) return QueryResult.Incomplete
        when (budget.read(node) { matchesSegment(node, chain.segments[segmentIndex], budget) }) {
            false -> return QueryResult.NotMatched
            null -> return QueryResult.Incomplete
            true -> Unit
        }
        val nextTarget = if (segmentIndex == chain.targetIndex) node else target
        if (segmentIndex == 0) return QueryResult.Matched(checkNotNull(nextTarget))
        val connection = chain.connections[segmentIndex - 1]
        val startTruncations = budget.truncations
        var incomplete = false
        for (related in navigate(path, connection, budget)) {
            val next = MatchPath(related, path, path.depth + 1)
            when (val result = matchSegment(next, chain, segmentIndex - 1, nextTarget, budget)) {
                is QueryResult.Matched -> return result
                QueryResult.NotMatched -> Unit
                QueryResult.Incomplete -> incomplete = true
            }
            if (budget.readFailed || budget.workLimitReached) return QueryResult.Incomplete
        }
        return if (incomplete || budget.readFailed || budget.truncations != startTruncations) {
            QueryResult.Incomplete
        } else {
            QueryResult.NotMatched
        }
    }

    private fun matchesSegment(node: NodeAdapter, segment: SelectorSegment, budget: SearchBudget): Boolean? {
        val className = segment.className
        if (className != null) {
            val actual = node.className ?: return false
            if (className != actual && ('.' in className || className != actual.substringAfterLast('.'))) return false
        }
        var unknown = false
        for (predicate in segment.predicates) {
            when (evaluate(predicate, node, budget) as? Boolean) {
                false -> return false
                null -> unknown = true
                true -> Unit
            }
        }
        return if (unknown) null else true
    }

    private fun navigate(
        path: MatchPath,
        connection: SelectorConnection,
        budget: SearchBudget,
    ): Sequence<NodeAdapter> {
        val node = path.node
        return when (connection.operator) {
            ConnectionOperator.PREVIOUS_MATCH -> {
                val previous = generateSequence(path.previous) { it.previous }.map { it.node }
                selectPositions(previous, connection.offsets.positions(path.depth))
            }
            ConnectionOperator.ANCESTOR ->
                selectPositions(ancestors(node, budget), connection.offsets.positions(Int.MAX_VALUE))
            ConnectionOperator.CHILD -> {
                val count = budget.read(node) { node.childCount } ?: return emptySequence()
                nodesAt(node, connection.offsets.positions(count), budget) { it - 1 }
            }
            ConnectionOperator.DESCENDANT -> {
                val descendants = walkTree(node, includeRoot = false, budget)
                selectPositions(descendants, connection.offsets.positions(Int.MAX_VALUE))
            }
            ConnectionOperator.PREVIOUS_SIBLING, ConnectionOperator.NEXT_SIBLING -> {
                val parent = budget.read(node) { node.parent } ?: return emptySequence()
                val index = budget.read(node) { node.index } ?: return emptySequence()
                val count = budget.read(parent) { parent.childCount } ?: return emptySequence()
                if (index !in 0 until count) {
                    budget.failRead()
                    return emptySequence()
                }
                if (connection.operator == ConnectionOperator.PREVIOUS_SIBLING) {
                    nodesAt(parent, connection.offsets.positions(index), budget) { index - it }
                } else {
                    nodesAt(parent, connection.offsets.positions(count - index - 1), budget) { index + it }
                }
            }
        }
    }

    private fun ancestors(node: NodeAdapter, budget: SearchBudget): Sequence<NodeAdapter> = sequence {
        var current = node
        repeat(MAX_DEPTH) {
            if (!budget.spend()) return@sequence
            val parent = budget.read(current) { current.parent } ?: return@sequence
            if (!budget.observe(parent)) return@sequence
            yield(parent)
            current = parent
        }
        if (budget.read(current) { current.parent } != null) budget.truncate()
    }

    private fun nodesAt(
        parent: NodeAdapter,
        positions: Sequence<Int>,
        budget: SearchBudget,
        indexOf: (Int) -> Int,
    ): Sequence<NodeAdapter> = sequence {
        var visited = 0
        for (position in positions) {
            if (++visited > MAX_VISITS) {
                budget.truncate()
                return@sequence
            }
            if (!budget.spend()) return@sequence
            val child = budget.read(parent) { parent.childAt(indexOf(position)) }
            if (child == null) {
                budget.failRead()
                return@sequence
            }
            if (!budget.observe(child)) return@sequence
            yield(child)
        }
    }

    private fun selectPositions(nodes: Sequence<NodeAdapter>, positions: Sequence<Int>): Sequence<NodeAdapter> = sequence {
        val iterator = nodes.iterator()
        var currentPosition = 0
        for (position in positions) {
            while (currentPosition < position) {
                if (!iterator.hasNext()) return@sequence
                val node = iterator.next()
                if (++currentPosition == position) yield(node)
            }
        }
    }

    private fun walkTree(root: NodeAdapter, includeRoot: Boolean, budget: SearchBudget): Sequence<NodeAdapter> = sequence {
        var visited = if (includeRoot) 1 else 0
        if (includeRoot) yield(root)
        val stack = ArrayDeque<ChildFrame>()
        val rootChildCount = budget.read(root) { root.childCount } ?: return@sequence
        stack.addLast(ChildFrame(root, rootChildCount))
        while (stack.isNotEmpty()) {
            val frame = stack.last()
            if (frame.nextChild >= frame.childCount) {
                stack.removeLast()
                continue
            }
            if (++visited > MAX_VISITS) {
                budget.truncate()
                return@sequence
            }
            if (!budget.spend()) return@sequence
            val child = budget.read(frame.node) { frame.node.childAt(frame.nextChild++) }
            if (child == null) {
                budget.failRead()
                return@sequence
            }
            if (!budget.observe(child)) return@sequence
            yield(child)
            val childCount = budget.read(child) { child.childCount } ?: return@sequence
            if (childCount == 0) continue
            if (stack.size == MAX_DEPTH) {
                // Skipping this subtree would change the preorder offsets of the remaining nodes.
                budget.truncate()
                return@sequence
            }
            stack.addLast(ChildFrame(child, childCount))
        }
    }

    private class ChildFrame(val node: NodeAdapter, val childCount: Int) {
        var nextChild = 0
    }

    private class SearchBudget {
        private var remaining = MAX_WORK
        var workLimitReached = false
            private set
        var readFailed = false
            private set
        var truncations = 0
            private set

        fun spend(): Boolean {
            if (readFailed) return false
            if (remaining > 0) {
                remaining--
                return true
            }
            workLimitReached = true
            truncate()
            return false
        }

        fun truncate() { truncations++ }

        fun failRead() { readFailed = true }

        fun observe(node: NodeAdapter): Boolean {
            if (node.isIncomplete) failRead()
            return !readFailed
        }

        inline fun <T> read(node: NodeAdapter, operation: () -> T): T? {
            if (!observe(node)) return null
            val result = operation()
            return result.takeIf { observe(node) }
        }
    }

    private enum class AttrValue { Null, NullNode, NullString, NullNumber, Unknown }

    private fun Any.isNullValue(): Boolean = this is AttrValue && this != AttrValue.Unknown

    private fun evaluate(expression: SelectorExpression, node: NodeAdapter, budget: SearchBudget): Any = when (expression) {
        is SelectorExpression.Literal -> expression.value ?: AttrValue.Null
        is SelectorExpression.Access -> access(expression, node, budget)
        is SelectorExpression.Unary -> {
            val operand = evaluate(expression.operand, node, budget)
            when (expression.operator) {
                UnaryOperator.NOT -> (operand as? Boolean)?.not() ?: AttrValue.Unknown
                UnaryOperator.NEGATE -> (operand as? Number)?.toDouble()?.unaryMinus() ?: AttrValue.Unknown
                UnaryOperator.POSITIVE -> operand as? Number ?: AttrValue.Unknown
            }
        }
        is SelectorExpression.Binary -> binary(expression, node, budget)
    }

    private fun access(access: SelectorExpression.Access, node: NodeAdapter, budget: SearchBudget): Any {
        val receiver = if (access.receiver == null) node else evaluate(access.receiver, node, budget)
        val arguments = access.arguments
        val result = if (arguments != null) {
            val values = arguments.map { evaluate(it, node, budget) }
            if (AttrValue.Unknown in values) return AttrValue.Unknown
            when (receiver) {
                is NodeAdapter -> nodeMethod(receiver, access.name, values, budget)
                is Number -> receiver.asInt()?.let { integerMethod(it, access.name, values) } ?: AttrValue.Unknown
                is String -> stringMethod(receiver, access.name, values)
                AttrValue.NullNode -> nodeMethod(null, access.name, values, budget)
                AttrValue.NullNumber -> integerMethod(null, access.name, values)
                AttrValue.NullString -> stringMethod(null, access.name, values)
                else -> AttrValue.Unknown
            }
        } else {
            when (receiver) {
                is NodeAdapter -> budget.read(receiver) { attribute(receiver, access.name) } ?: AttrValue.Unknown
                is String -> if (access.name == "length") receiver.length else AttrValue.Unknown
                AttrValue.NullNode -> attribute(null, access.name)
                AttrValue.NullString -> if (access.name == "length") AttrValue.NullNumber else AttrValue.Unknown
                else -> AttrValue.Unknown
            }
        }
        return if (result is NodeAdapter && !budget.observe(result)) AttrValue.Unknown else result
    }

    private fun nodeMethod(node: NodeAdapter?, name: String, arguments: List<Any>, budget: SearchBudget): Any {
        if (name != "getChild") return AttrValue.Unknown
        val index = arguments.singleOrNull().asInt() ?: return AttrValue.Unknown
        if (node == null) return AttrValue.NullNode
        val childCount = budget.read(node) { node.childCount } ?: return AttrValue.Unknown
        if (index !in 0 until childCount) return AttrValue.NullNode
        val child = budget.read(node) { node.childAt(index) }
        if (child == null) budget.failRead()
        return child ?: AttrValue.Unknown
    }

    private fun Any?.asInt(): Int? {
        val value = (this as? Number)?.toDouble() ?: return null
        return value.toInt().takeIf { it.toDouble() == value }
    }

    private fun integerMethod(value: Int?, name: String, arguments: List<Any>): Any {
        if (name == "toString" && arguments.isEmpty()) return value?.toString() ?: AttrValue.NullString
        val other = arguments.singleOrNull().asInt() ?: return AttrValue.Unknown
        return when (name) {
            "plus" -> value?.plus(other) ?: AttrValue.NullNumber
            "minus" -> value?.minus(other) ?: AttrValue.NullNumber
            "times" -> value?.times(other) ?: AttrValue.NullNumber
            "div" -> if (other != 0) value?.div(other) ?: AttrValue.NullNumber else AttrValue.NullNumber
            "rem" -> if (other != 0) value?.rem(other) ?: AttrValue.NullNumber else AttrValue.NullNumber
            "more" -> value?.let { it > other } ?: AttrValue.Null
            "moreEqual" -> value?.let { it >= other } ?: AttrValue.Null
            "less" -> value?.let { it < other } ?: AttrValue.Null
            "lessEqual" -> value?.let { it <= other } ?: AttrValue.Null
            "toString" -> if (other in 2..36) value?.toString(other) ?: AttrValue.NullString else AttrValue.NullString
            else -> AttrValue.Unknown
        }
    }

    private fun stringMethod(value: String?, name: String, arguments: List<Any>): Any {
        val start = arguments.firstOrNull().asInt()
        return when (name) {
            "get", "at" -> {
                if (arguments.size != 1 || start == null) return AttrValue.Unknown
                if (value == null) return AttrValue.NullString
                val index = if (name == "at" && start < 0) value.length + start else start
                value.getOrNull(index)?.toString() ?: AttrValue.NullString
            }
            "substring" -> {
                val end = if (arguments.size == 1) value?.length ?: 0 else arguments.getOrNull(1).asInt()
                if (arguments.size !in 1..2 || start == null || end == null) AttrValue.Unknown
                else if (value == null || start < 0) AttrValue.NullString
                else if (start >= value.length) ""
                else if (end < start) AttrValue.NullString
                else value.substring(start, end.coerceAtMost(value.length))
            }
            "toInt" -> {
                val radix = if (arguments.isEmpty()) 10 else start
                if (arguments.size > 1 || radix == null) return AttrValue.Unknown
                if (radix !in 2..36) return AttrValue.NullNumber
                value?.toIntOrNull(radix) ?: AttrValue.NullNumber
            }
            "indexOf" -> {
                val needle = arguments.firstOrNull() as? String
                val from = if (arguments.size == 1) 0 else arguments.getOrNull(1).asInt()
                if (arguments.size !in 1..2 || needle == null || from == null) return AttrValue.Unknown
                value?.indexOf(needle, from) ?: AttrValue.NullNumber
            }
            else -> AttrValue.Unknown
        }
    }

    private fun attribute(node: NodeAdapter?, name: String): Any = when (name) {
        "id" -> node?.viewIdResourceName ?: AttrValue.NullString
        "vid" -> node?.vid ?: AttrValue.NullString
        "name" -> node?.className ?: AttrValue.NullString
        "text" -> node?.text ?: AttrValue.NullString
        "desc" -> node?.desc ?: AttrValue.NullString
        "clickable" -> node?.clickable ?: AttrValue.Null
        "longClickable" -> node?.longClickable ?: AttrValue.Null
        "scrollable" -> node?.scrollable ?: AttrValue.Null
        "selected" -> node?.selected ?: AttrValue.Null
        "focusable" -> node?.focusable ?: AttrValue.Null
        "checkable" -> node?.checkable ?: AttrValue.Null
        "checked" -> node?.checked ?: AttrValue.Null
        "editable" -> node?.editable ?: AttrValue.Null
        "enabled" -> node?.enabled ?: AttrValue.Null
        "visibleToUser" -> node?.visibleToUser ?: AttrValue.Null
        "childCount" -> node?.childCount ?: AttrValue.NullNumber
        "index" -> node?.index ?: AttrValue.NullNumber
        "depth" -> node?.depth ?: AttrValue.NullNumber
        "left" -> node?.left ?: AttrValue.NullNumber
        "top" -> node?.top ?: AttrValue.NullNumber
        "right" -> node?.right ?: AttrValue.NullNumber
        "bottom" -> node?.bottom ?: AttrValue.NullNumber
        "width" -> node?.width ?: AttrValue.NullNumber
        "height" -> node?.height ?: AttrValue.NullNumber
        "parent" -> node?.parent ?: AttrValue.NullNode
        else -> AttrValue.Unknown
    }

    private fun binary(expression: SelectorExpression.Binary, node: NodeAdapter, budget: SearchBudget): Any {
        val left = evaluate(expression.left, node, budget)
        val shortCircuit = when (expression.operator) {
            BinaryOperator.OR -> true
            BinaryOperator.AND -> false
            else -> null
        }
        if (shortCircuit != null && left == shortCircuit) return shortCircuit
        val right = evaluate(expression.right, node, budget)
        if (shortCircuit != null) {
            if (right == shortCircuit) return shortCircuit
            return if (left is Boolean && right is Boolean) !shortCircuit else AttrValue.Unknown
        }
        if (left === AttrValue.Unknown || right === AttrValue.Unknown) return AttrValue.Unknown
        return when (expression.operator) {
            BinaryOperator.EQUAL -> equal(left, right, budget)
            BinaryOperator.NOT_EQUAL -> !equal(left, right, budget)
            BinaryOperator.LESS -> compareNumbers(left, right)?.let { it < 0 } ?: AttrValue.Unknown
            BinaryOperator.LESS_OR_EQUAL -> compareNumbers(left, right)?.let { it <= 0 } ?: AttrValue.Unknown
            BinaryOperator.GREATER -> compareNumbers(left, right)?.let { it > 0 } ?: AttrValue.Unknown
            BinaryOperator.GREATER_OR_EQUAL -> compareNumbers(left, right)?.let { it >= 0 } ?: AttrValue.Unknown
            BinaryOperator.STARTS_WITH -> left is String && right is String && left.startsWith(right)
            BinaryOperator.CONTAINS -> left is String && right is String && left.contains(right)
            BinaryOperator.ENDS_WITH -> left is String && right is String && left.endsWith(right)
            BinaryOperator.NOT_STARTS_WITH -> left is String && right is String && !left.startsWith(right)
            BinaryOperator.NOT_CONTAINS -> left is String && right is String && !left.contains(right)
            BinaryOperator.NOT_ENDS_WITH -> left is String && right is String && !left.endsWith(right)
            BinaryOperator.REGEX, BinaryOperator.NOT_REGEX -> {
                if (left !is String || right !is String) return false
                val regex = expression.regex(right) ?: return AttrValue.Unknown
                val matched = regex.matches(left)
                if (expression.operator == BinaryOperator.NOT_REGEX) !matched else matched
            }
            BinaryOperator.ADD -> arithmetic(left, right) { a, b -> a + b }
            BinaryOperator.SUBTRACT -> arithmetic(left, right) { a, b -> a - b }
            BinaryOperator.MULTIPLY -> arithmetic(left, right) { a, b -> a * b }
            BinaryOperator.DIVIDE -> arithmetic(left, right) { a, b -> a / b }
            BinaryOperator.REMAINDER -> arithmetic(left, right) { a, b -> a % b }
            BinaryOperator.AND, BinaryOperator.OR -> error("Logical operator must short circuit")
        }
    }

    private fun equal(left: Any, right: Any, budget: SearchBudget): Boolean = when {
        left.isNullValue() || right.isNullValue() -> left.isNullValue() && right.isNullValue()
        left is Number && right is Number -> compareNumbers(left, right) == 0
        left is NodeAdapter && right is NodeAdapter -> {
            val same = budget.read(left) { left.sameNode(right) }
            budget.observe(right)
            same == true
        }
        else -> left == right
    }

    private fun compareNumbers(left: Any, right: Any): Int? = when {
        left is Number && right is Number -> {
            if (left is Double || right is Double) {
                val first = left.toDouble()
                val second = right.toDouble()
                if (first == second) 0 else first.compareTo(second)
            } else {
                left.toLong().compareTo(right.toLong())
            }
        }
        else -> null
    }

    private inline fun arithmetic(left: Any, right: Any, operation: (Double, Double) -> Double): Any =
        if (left is Number && right is Number) {
            operation(left.toDouble(), right.toDouble()).takeIf(Double::isFinite) ?: AttrValue.NullNumber
        } else if ((left is Number || left === AttrValue.NullNumber) && (right is Number || right === AttrValue.NullNumber)) {
            AttrValue.NullNumber
        } else {
            AttrValue.Unknown
        }

    private const val MAX_DEPTH = 256
    private const val MAX_VISITS = 2000
    private const val MAX_WORK = 20_000
}
