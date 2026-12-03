package com.self.gkd.runtime

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import com.self.gkd.engine.NodeAdapter

internal class AccessibilityNodeAdapter private constructor(
    val rawNode: AccessibilityNodeInfo,
    private val knownParent: AccessibilityNodeAdapter?,
    private val knownIndex: Int?,
    private val root: AccessibilityNodeAdapter?,
) : NodeAdapter {
    constructor(node: AccessibilityNodeInfo) : this(node, null, null, null)

    private val snapshotRoot: AccessibilityNodeAdapter get() = root ?: this
    private var incompleteFlag = false
    override val isIncomplete: Boolean get() = incompleteFlag
    private val bounds by snapshot { Rect().also(rawNode::getBoundsInScreen) }
    private val ancestry by lazy(LazyThreadSafetyMode.NONE) { resolveAncestry() }
    private val childNodes = mutableMapOf<Int, AccessibilityNodeAdapter?>()
    private val byViewId = mutableMapOf<String, List<AccessibilityNodeAdapter>>()
    private val byText = mutableMapOf<String, List<AccessibilityNodeAdapter>>()
    private val snapshotChildren by lazy(LazyThreadSafetyMode.NONE) {
        (0 until childCount).mapNotNull(::childAt)
    }

    override val packageName: String? by snapshot { rawNode.packageName?.toString() }
    override val className: String? by snapshot { rawNode.className?.toString() }
    override val viewIdResourceName: String? by snapshot { rawNode.viewIdResourceName }
    override val vid: String? by lazy(LazyThreadSafetyMode.NONE) {
        viewIdResourceName?.substringAfter('/', missingDelimiterValue = "")?.takeIf { it.isNotEmpty() }
    }
    override val text: String? by snapshot { rawNode.text?.toString() }
    override val desc: String? by snapshot { rawNode.contentDescription?.toString() }
    override val clickable: Boolean by snapshot(false) { rawNode.isClickable }
    override val longClickable: Boolean by snapshot(false) { rawNode.isLongClickable }
    override val scrollable: Boolean by snapshot(false) { rawNode.isScrollable }
    override val selected: Boolean by snapshot(false) { rawNode.isSelected }
    override val focusable: Boolean by snapshot(false) { rawNode.isFocusable }
    override val checkable: Boolean by snapshot(false) { rawNode.isCheckable }
    @Suppress("DEPRECATION")
    override val checked: Boolean by snapshot(false) { rawNode.isChecked }
    override val editable: Boolean by snapshot(false) { rawNode.isEditable }
    override val enabled: Boolean by snapshot(false) { rawNode.isEnabled }
    override val visibleToUser: Boolean by snapshot(false) { rawNode.isVisibleToUser }
    override val childCount: Int by snapshot(0) { rawNode.childCount.coerceAtLeast(0) }
    override val index: Int by lazy(LazyThreadSafetyMode.NONE) {
        knownIndex ?: parent?.indexOfChild(rawNode) ?: 0
    }
    override val depth: Int get() = ancestry?.depth ?: MAX_DEPTH
    override val parent: AccessibilityNodeAdapter? get() = ancestry?.parent
    override val left: Int get() = bounds?.left ?: 0
    override val top: Int get() = bounds?.top ?: 0
    override val right: Int get() = bounds?.right ?: 0
    override val bottom: Int get() = bounds?.bottom ?: 0

    override fun childAt(index: Int): AccessibilityNodeAdapter? {
        if (index !in 0 until childCount) return null
        if (index !in childNodes) {
            childNodes[index] = readSafely { rawNode.getChild(index) }?.let {
                AccessibilityNodeAdapter(it, this, index, snapshotRoot)
            }.also { if (it == null) markIncomplete() }
        }
        return childNodes[index]
    }

    override fun children(): List<AccessibilityNodeAdapter> = snapshotChildren

    override fun sameNode(other: NodeAdapter): Boolean =
        other is AccessibilityNodeAdapter && sameRawNode(rawNode, other.rawNode)

    private fun sameRawNode(first: AccessibilityNodeInfo, second: AccessibilityNodeInfo): Boolean =
        readSafely { first == second } == true

    private fun indexOfChild(node: AccessibilityNodeInfo): Int =
        (0 until childCount).firstOrNull { childAt(it)?.let { child -> sameRawNode(child.rawNode, node) } == true }
            ?: -1.also { markIncomplete() }

    override fun findByViewId(fullId: String): List<AccessibilityNodeAdapter> = byViewId.getOrPut(fullId) {
        findNodes { rawNode.findAccessibilityNodeInfosByViewId(fullId) }
    }

    override fun findByText(text: String): List<AccessibilityNodeAdapter> = byText.getOrPut(text) {
        findNodes { rawNode.findAccessibilityNodeInfosByText(text) }
    }

    private fun findNodes(query: () -> List<AccessibilityNodeInfo>?): List<AccessibilityNodeAdapter> {
        val nodes = readSafely(query)
        if (nodes == null) {
            markIncomplete()
            return emptyList()
        }
        return nodes.map { node ->
            if (sameRawNode(node, rawNode)) this else AccessibilityNodeAdapter(node, null, null, snapshotRoot)
        }
    }

    private fun resolveAncestry(): Ancestry? {
        if (root == null || sameRawNode(rawNode, root.rawNode)) return Ancestry(null, 0)
        if (knownParent != null) {
            var ancestor: AccessibilityNodeAdapter = knownParent
            var depth = 1
            while (depth < MAX_DEPTH) {
                ancestor = ancestor.knownParent ?: break
                depth++
            }
            if (depth == MAX_DEPTH) return incompleteAncestry()
            val totalDepth = depth + ancestor.depth
            return if (totalDepth < MAX_DEPTH) Ancestry(knownParent, totalDepth) else incompleteAncestry()
        }

        // Fast queries return bare nodes. Anchor the parent chain to this snapshot's root.
        val nodes = ArrayList<AccessibilityNodeInfo>()
        var current = rawNode
        repeat(MAX_DEPTH) {
            if (nodes.any { sameRawNode(it, current) }) return incompleteAncestry()
            nodes.add(current)
            current = readSafely { current.parent } ?: return incompleteAncestry()
            if (sameRawNode(current, root.rawNode)) {
                if (nodes.size >= MAX_DEPTH) return incompleteAncestry()
                var ancestor = root
                for (index in nodes.lastIndex downTo 1) {
                    ancestor = AccessibilityNodeAdapter(nodes[index], ancestor, null, root)
                }
                return Ancestry(ancestor, nodes.size)
            }
        }
        return incompleteAncestry()
    }

    private fun incompleteAncestry(): Ancestry? {
        markIncomplete()
        return null
    }

    private fun markIncomplete() {
        incompleteFlag = true
        snapshotRoot.incompleteFlag = true
    }

    private fun <T> readSafely(read: () -> T): T? =
        runCatching(read).onFailure { markIncomplete() }.getOrNull()

    private fun <T> snapshot(fallback: T, read: () -> T): Lazy<T> = lazy(LazyThreadSafetyMode.NONE) {
        readSafely(read) ?: fallback
    }

    private fun <T> snapshot(read: () -> T?): Lazy<T?> = snapshot(null, read)

    private data class Ancestry(val parent: AccessibilityNodeAdapter?, val depth: Int)

    private companion object {
        const val MAX_DEPTH = 64
    }
}
