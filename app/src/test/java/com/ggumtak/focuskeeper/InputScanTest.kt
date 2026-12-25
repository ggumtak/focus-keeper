package com.ggumtak.focuskeeper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private class Node(
    val box: BoxBounds, val type: String = "android.view.View", val id: String? = null, val edit: Boolean = false,
    val shown: Boolean = true, val scrolls: Boolean = false, val clicks: Boolean = false, val focus: Boolean = false,
    val password: Boolean = false, val hint: String? = null, val children: List<Node?> = emptyList(),
    val drawn: Int = 0,
)

private object PlainTree : NodeTree<Node> {
    override fun childCount(node: Node) = node.children.size
    override fun child(node: Node, index: Int) = node.children[index]
    override fun findFocus(root: Node): Node? =
        if (root.focus) root else root.children.firstNotNullOfOrNull { it?.let(::findFocus) }
    override fun refresh(node: Node) = true
    override fun focused(node: Node) = node.focus
    override fun visible(node: Node) = node.shown
    override fun drawingOrder(node: Node) = node.drawn
    override fun clickable(node: Node) = node.clicks
    override fun scrollable(node: Node) = node.scrolls
    override fun acceptsText(node: Node) = node.edit
    override fun candidate(node: Node) = node.edit
    override fun field(node: Node) = with(node) {
        Field(id, box.left, box.top, box.right, box.bottom, edit, shown, type = type, password = password,
            search = edit && FocusPolicy.searchBox(id, type, hint), pkg = "a.b")
    }
    override fun release(node: Node) = Unit
}

class InputScanTest {
    private val screen = BoxBounds(0, 0, 1000, 2000)
    private fun box(top: Int, bottom: Int, left: Int = 40, right: Int = 800) = BoxBounds(left, top, right, bottom)
    private fun edit(top: Int, bottom: Int, id: String? = null, hint: String? = null, focus: Boolean = false) =
        Node(box(top, bottom), "android.widget.EditText", id, edit = true, hint = hint, focus = focus)
    private fun chat(count: Int, shown: Int = 8) = Node(BoxBounds(0, 100, 1000, 1700), scrolls = true,
        children = List(count) { i ->
            val visible = i >= count - shown
            Node(box(200 + i % 8 * 150, 300 + i % 8 * 150), shown = visible,
                children = List(4) { Node(box(210, 290), "android.widget.TextView", shown = visible) })
        })
    private fun window(vararg children: Node?) = Node(screen, children = children.toList())
    private fun scan(root: Node, limit: Int = 1500) = InputScan(PlainTree, root, limit) { true }.apply { run() }
    private fun InputScan<Node>.choose(previous: Field? = null) = FocusPolicy.choose(fields, previous, 1000, 2000)

    @Test fun aLongChatCannotHideTheBoxWhereverItSits() {
        val composer = edit(1800, 1900)
        for (root in listOf(window(composer, chat(700)), window(chat(700), composer),
            window(Node(screen, children = listOf(Node(screen, children = listOf(composer)), chat(5000)))))) {
            val result = scan(root)
            assertEquals(1800, result.choose()?.field?.top)
        }
        val partial = scan(window(composer, chat(5000)))
        assertFalse(partial.complete)
        assertTrue(scan(window(composer, chat(700, shown = 0)), limit = 5000).complete)
    }

    @Test fun webPagesWithOneScrollingRootAndDeepWrappersAreRead() {
        var form = edit(1750, 1900, id = "prompt")
        repeat(90) { form = Node(BoxBounds(0, 1700, 1000, 1950), children = listOf(form)) }
        val page = Node(screen, "android.webkit.WebView", scrolls = true, children = listOf(form, chat(5000)))
        val result = scan(window(page))
        assertEquals("prompt", result.choose()?.field?.viewId)
        assertFalse(result.complete)
        assertFalse(result.clearCenter(result.fields.single()))
    }

    @Test fun aBoxInsideAZeroSizeWrapperIsStillFound() {
        val wrapper = Node(BoxBounds(0, 0, 0, 0), shown = false, children = listOf(edit(1800, 1900)))
        val result = scan(window(wrapper, chat(20)))
        assertTrue(result.complete)
        assertEquals(1800, result.choose()?.field?.top)
    }

    @Test fun movedAndGrownBoxWithoutIdBeatsALowerBox() {
        val previous = PlainTree.field(edit(1500, 1600))
        val comment = Node(box(1850, 1950, 0, 1000), "android.widget.EditText", edit = true)
        for (now in listOf(edit(1300, 1600), edit(900, 1000), edit(1520, 1720))) {
            val choice = scan(window(chat(10), now, comment)).choose(previous)
            assertEquals(now.box.top, choice?.field?.top)
            assertEquals("기억한 모양", choice?.reason)
        }
    }

    @Test fun searchAndPasswordBoxesAreNeverGuessed() {
        val search = edit(60, 160, hint = "Search chats")
        assertNull(scan(window(search, chat(10))).choose())
        assertEquals("검색칸·비밀번호칸만 있음", scan(window(search)).missingReason())
        val low = edit(1850, 1950, id = "app:id/search_box")
        assertEquals(1600, scan(window(edit(1600, 1700), low)).choose()?.field?.top)
        val secret = Node(box(1800, 1900), "android.widget.EditText", edit = true, password = true)
        assertNull(scan(window(secret)).choose(PlainTree.field(secret)))
        // A remembered message box never turns into a search box in the same place.
        assertNull(scan(window(search)).choose(PlainTree.field(edit(60, 160))))
    }

    @Test fun hintsMarkOnlyRealSearchBoxes() {
        for (hint in listOf("Search", "search messages", "Find", "검색", "메시지 검색", "앱 이름 검색…"))
            assertTrue(hint, FocusPolicy.searchBox(null, null, hint))
        for (hint in listOf(null, "Ask, search, or chat", "메시지를 입력하세요", "Message"))
            assertFalse(hint.orEmpty(), FocusPolicy.searchBox(null, null, hint))
        assertTrue(FocusPolicy.searchBox("a:id/query_text", null, null))
        assertFalse(FocusPolicy.searchBox("com.google.android.googlequicksearchbox:id/input", null, null))
    }

    @Test fun twoCandidatesPreferTheLowerWideOneAndFocusStopsTheSearch() {
        val result = scan(window(edit(300, 400), chat(10), edit(1800, 1900)))
        assertEquals(1800, result.choose()?.field?.top)
        assertEquals(2, result.fields.size)
        val busy = scan(window(edit(300, 400, focus = true), chat(10), edit(1800, 1900)))
        assertTrue(busy.textFocused)
        assertEquals(300, busy.remembered?.top)
    }

    @Test fun aPointIsReadForWhatLiesOnTop() {
        fun at(x: Int, y: Int, vararg children: Node?, limit: Int = 1500) =
            InputScan(PlainTree, window(*children), limit, x to y) { true }.apply { run() }
        fun button(top: Int, bottom: Int, left: Int = 40, right: Int = 800, vararg inner: Node) =
            Node(box(top, bottom, left, right), "Button", clicks = true, children = inner.toList())
        val composer = edit(1800, 1900, focus = true)
        // A long chat elsewhere is not read, and the focused box does not end the search.
        val plain = at(400, 1850, chat(3000), composer)
        assertTrue(plain.complete)
        assertTrue(plain.isBox(plain.topmost()!!))
        // Behind it, around it, over it, inside it.
        assertTrue(at(400, 1850, button(1700, 1950), composer).run { isBox(topmost()!!) })
        assertTrue(at(400, 1850, button(1700, 1950, inner = arrayOf(composer))).run { isBox(topmost()!!) })
        assertFalse(at(400, 1850, composer, button(1700, 1950)).run { isBox(topmost()!!) })
        val inside = Node(composer.box, "android.widget.EditText", edit = true, children = listOf(button(1800, 1900, 700, 800)))
        assertFalse(at(750, 1850, inside).run { isBox(topmost()!!) })
        assertTrue(at(400, 1850, inside).run { isBox(topmost()!!) })
        // The drawing order wins over the order in the tree.
        val raised = Node(composer.box, "android.widget.EditText", edit = true, drawn = 5)
        assertTrue(at(400, 1850, raised, button(1700, 1950)).run { isBox(topmost()!!) })
        // Another box has the focus and nothing is here.
        val away = at(400, 1850, edit(100, 160, focus = true))
        assertTrue(away.textFocused)
        assertNull(away.topmost())
        assertFalse(at(400, 1850, null, composer).complete)
    }

    @Test fun missingChildrenKeepTheSearchIncomplete() {
        val result = scan(window(null, edit(1800, 1900)))
        assertFalse(result.complete)
        assertFalse(result.screenComplete)
        assertEquals(1800, result.choose()?.field?.top)
    }

    @Test fun reportsNamesAndPlacesButNoText() {
        val result = scan(window(edit(60, 160, hint = "Search private words"), edit(1800, 1900, id = "private tag"),
            edit(1500, 1600, id = "a.b:id/composer")))
        val report = result.report("a.b", null, result.choose())
        assertFalse(report.contains("private"))
        assertTrue(report.contains("후보 3개"))
        assertTrue(report.contains("EditText #composer [40,1500][800,1600]"))
        val none = scan(window(chat(3), Node(box(1800, 1900), "android.widget.Button", clicks = true)))
        assertTrue(none.report("a.b", null, null).contains("아래쪽 버튼 Button #- [40,1800][800,1900]"))
    }
}
