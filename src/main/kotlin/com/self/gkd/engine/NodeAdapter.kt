package com.self.gkd.engine

interface NodeAdapter {
    val packageName: String?
    val className: String?
    val viewIdResourceName: String?
    val vid: String?
        get() = viewIdResourceName?.substringAfter('/', missingDelimiterValue = "")?.takeIf { it.isNotEmpty() }
    val text: String?
    val desc: String?
    val clickable: Boolean
    val longClickable: Boolean get() = false
    val scrollable: Boolean get() = false
    val selected: Boolean get() = false
    val isIncomplete: Boolean get() = false
    val focusable: Boolean
    val checkable: Boolean
    val checked: Boolean
    val editable: Boolean
    val enabled: Boolean
    val visibleToUser: Boolean
    val childCount: Int
    val index: Int
    val depth: Int
    val left: Int
    val top: Int
    val right: Int
    val bottom: Int
    val width: Int get() = (right - left).coerceAtLeast(0)
    val height: Int get() = (bottom - top).coerceAtLeast(0)
    val parent: NodeAdapter?

    fun sameNode(other: NodeAdapter): Boolean = this === other
    fun childAt(index: Int): NodeAdapter?
    fun children(): List<NodeAdapter>
    fun findByViewId(fullId: String): List<NodeAdapter> = emptyList()
    fun findByText(text: String): List<NodeAdapter> = emptyList()
}
