package com.ggumtak.focuskeeper

/** What the search needs from a node, so its order and limits can be tested on plain trees. */
internal interface NodeTree<N : Any> {
    fun childCount(node: N): Int
    fun child(node: N, index: Int): N?
    fun findFocus(root: N): N?
    fun refresh(node: N): Boolean
    fun focused(node: N): Boolean
    fun visible(node: N): Boolean
    fun clickable(node: N): Boolean
    fun scrollable(node: N): Boolean
    fun acceptsText(node: N): Boolean
    fun candidate(node: N): Boolean
    fun field(node: N): Field
    fun release(node: N)
}

/** The caller owns the root. Every other fetched node is kept only until release(). */
internal class InputScan<N : Any>(
    private val tree: NodeTree<N>, private val root: N, private val limit: Int = 1500,
    private val current: () -> Boolean,
) {
    private class Frame<N>(val node: N, var next: Int)

    private val fetched = mutableListOf<N>()
    private val candidates = mutableListOf<Pair<Field, N>>()
    private val controls = mutableListOf<Field>()
    private val kinds = mutableMapOf<String, Int>()
    val fields get() = candidates.map { it.first }

    /** False while any part of the window is unread. */
    var complete = false
        private set
    /** True once everything on the screen was read, even if parts scrolled away were not. */
    var screenComplete = false
        private set
    var textFocused = false
        private set
    var remembered: Field? = null
        private set

    fun checkFocus(): Boolean {
        val node = tree.findFocus(root) ?: return false
        try {
            if (tree.refresh(node) && tree.focused(node)) observe(node)
            return textFocused
        } finally {
            if (node !== root) tree.release(node)
        }
    }

    private fun observe(node: N) {
        if (!tree.acceptsText(node)) return
        textFocused = true
        if (tree.candidate(node)) {
            val field = tree.field(node)
            remembered = field
            Diagnostics.searched("포커스 유지 · " + field.summary())
        } else Diagnostics.searched("다른 입력란에 포커스 · 선택 없음")
    }

    private fun visit(node: N) {
        if (tree.focused(node) && tree.refresh(node) && tree.focused(node)) observe(node)
        if (textFocused) return
        val field = tree.field(node)
        kinds.merge(field.kind, 1, Int::plus)
        if (tree.candidate(node)) {
            if (field.enabled && field.visible) candidates.add(field to node)
            else if (tree.refresh(node)) candidates.add(tree.field(node) to node)
        } else if (field.visible && tree.clickable(node)) controls.add(field)
    }

    /** A composer sits beside the message list, not in it. Read around the lists first, then
     * inside them, then what is off the screen, so a long chat cannot use up the limit. */
    fun run() {
        val open = ArrayDeque<Frame<N>>()
        val lists = ArrayDeque<Frame<N>>()
        val hidden = ArrayDeque<Frame<N>>()
        var gaps = false
        visit(root)
        open.addLast(Frame(root, tree.childCount(root) - 1))
        while (!textFocused) {
            val frame = open.lastOrNull()
            if (frame == null) {
                val next = lists.removeFirstOrNull() ?: run {
                    screenComplete = !gaps
                    hidden.removeFirstOrNull()
                }
                if (next == null) {
                    complete = !gaps
                    return
                }
                open.addLast(next)
                continue
            }
            if (frame.next < 0) {
                open.removeLast()
                continue
            }
            if (fetched.size >= limit || !current()) return
            // Bottom composers are usually late siblings.
            val child = tree.child(frame.node, frame.next--)
            if (child == null) {
                gaps = true
                continue
            }
            fetched.add(child)
            visit(child)
            val inner = Frame(child, tree.childCount(child) - 1)
            when {
                !tree.visible(child) -> hidden
                tree.scrollable(child) -> lists
                else -> open
            }.addLast(inner)
        }
    }

    fun node(field: Field): N = candidates.first { it.first === field }.second

    fun missingReason(): String = when {
        candidates.any { it.first.visible && !it.first.enabled } -> "입력칸 비활성"
        !screenComplete -> "화면 탐색 미완료"
        candidates.isNotEmpty() -> "검색칸·비밀번호칸만 있음"
        else -> "입력칸 없음"
    }

    fun clearCenter(field: Field): Boolean {
        val x = field.left + field.width / 2
        val y = field.bounds.centerY
        return complete && controls.none {
            x in it.left..it.right && y in it.top..it.bottom &&
                (it.left > field.left || it.top > field.top || it.right < field.right || it.bottom < field.bottom)
        }
    }

    /** Kinds, ID names and positions only. */
    fun report(app: String, previous: Field?, choice: FocusChoice?): String = buildString {
        append("$app · 후보 ${candidates.size}개 · 요소 ${fetched.size + 1}개 · ")
        append(if (complete) "탐색 끝" else if (screenComplete) "보이는 곳 탐색 끝" else "탐색 미완료")
        append("\n  선택 " + (choice?.let { "${fields.indexOfFirst { f -> f === it.field } + 1}번 · ${it.reason}" }
            ?: "없음 · ${missingReason()}"))
        previous?.let { append("\n  기억한 칸 " + it.summary()) }
        fields.take(6).forEachIndexed { i, field -> append("\n  ${i + 1}. ${field.summary()} ${field.flags()}") }
        if (choice == null) {
            append("\n  요소 종류 " + kinds.entries.sortedByDescending { it.value }.take(6)
                .joinToString { "${it.key} ${it.value}" })
            controls.sortedByDescending { it.bottom }.take(5).forEach { append("\n  아래쪽 버튼 " + it.summary()) }
        }
    }

    fun release() {
        fetched.forEach(tree::release)
        fetched.clear()
        candidates.clear()
    }
}
