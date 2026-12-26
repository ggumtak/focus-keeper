package com.ggumtak.focuskeeper

import kotlin.math.abs

internal data class Field(
    val viewId: String?,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
    val editable: Boolean = true,
    val visible: Boolean = true,
    val enabled: Boolean = true,
    val focusable: Boolean = true,
    val type: String? = null,
    val strong: Boolean = editable,
    val password: Boolean = false,
    val search: Boolean = false,
    val pkg: String? = null,
) {
    /** Which box of the window this is, wherever it moves. Not compared, and zero if not known. */
    var node = 0

    val width get() = right - left
    val kind get() = SendDiagnostics.className(type).substringAfterLast('.')

    fun at(x: Int, y: Int) = x in left until right && y in top until bottom

    fun matches(other: Field): Boolean {
        if (viewId != null && other.viewId != null && viewId != other.viewId) return false
        return left == other.left && right == other.right && top == other.top && bottom == other.bottom
    }

    /** The same box after it grew with the text or moved with the layout. */
    fun resembles(other: Field): Boolean {
        val slack = maxOf(8, other.width / 20)
        return viewId == other.viewId && type == other.type && search == other.search &&
            abs(left - other.left) <= slack && abs(right - other.right) <= slack
    }

    fun summary() = "$kind #${SendDiagnostics.idName(viewId, pkg)} [$left,$top][$right,$bottom]"
    fun flags() = listOfNotNull(
        if (strong) null else "붙여넣기만", if (visible) null else "안 보임", if (enabled) null else "비활성",
        if (focusable) null else "포커스 불가", if (search) "검색" else null, if (password) "비밀번호" else null,
    ).joinToString(" · ")
}

internal class FocusChoice(val field: Field, val reason: String)

internal object FocusPolicy {
    fun allowed(
        selected: Boolean,
        keyboardOnly: Boolean,
        keyboard: Boolean,
        interactive: Boolean,
        locked: Boolean,
        foreground: Boolean,
        textFocused: Boolean,
    ): Boolean = selected && (!keyboardOnly || keyboard) && interactive && !locked &&
        foreground && !textFocused

    private val searchId = Regex("search|query")
    private val searchHint = Regex("^(search|find)\\b.*|^검색.*|.*검색(하기|하세요|해 보세요)?[.…]*$")

    fun searchBox(id: String?, type: CharSequence?, hint: CharSequence?): Boolean =
        searchId.containsMatchIn(id.orEmpty().substringAfterLast('/').lowercase()) ||
            type?.contains("Search") == true || hint != null && searchHint.matches(hint.trim().toString().lowercase())

    fun pick(fields: List<Field>, previous: Field?, windowWidth: Int, screenHeight: Int = Int.MAX_VALUE) =
        choose(fields, previous, windowWidth, screenHeight)?.field

    fun choose(fields: List<Field>, previous: Field?, windowWidth: Int, screenHeight: Int): FocusChoice? {
        val candidates = fields.filter {
            it.editable && it.visible && it.enabled && !it.password && it.width > 0 && it.bottom > it.top
        }
        if (previous != null) {
            candidates.firstOrNull { it.matches(previous) && (previous.search || !it.search) }?.let { return FocusChoice(it, "기억한 위치") }
            previous.viewId?.let { id ->
                candidates.singleOrNull { it.viewId == id }?.let { return FocusChoice(it, "기억한 ID") }
            }
            candidates.filter { it.resembles(previous) }.minByOrNull { abs(it.bottom - previous.bottom) }
                ?.let { return FocusChoice(it, "기억한 모양") }
        }
        // Some composers are named like a search box, but those sit in the lower half.
        val usable = candidates.filter { !it.search || it.bounds.centerY >= screenHeight / 2 }
        // Avoid preferring a tiny control below a full-width message composer.
        return usable.maxWithOrNull(compareBy(
            { !it.search }, { it.strong }, { it.width >= windowWidth / 3 }, { it.bottom }, { it.width },
        ))?.let { FocusChoice(it, "아래쪽 넓은 칸") }
    }
}

internal enum class Change { WINDOW, CONTENT, FOCUS, KEY }
internal enum class Action(val label: String) {
    FOCUS("포커스 요청"), CLICK("입력칸 클릭"), PARENT("상위 입력칸 클릭"), TAP("탭"),
}

/** Shared across windows and configuration changes, using elapsed realtime. */
internal class AttemptBudget(private val limit: Int = 16) {
    private val times = ArrayDeque<Long>()

    @Synchronized
    fun count(now: Long): Int {
        while (times.isNotEmpty() && now - times.first() >= 60_000L) times.removeFirst()
        return times.size
    }

    fun available(now: Long): Boolean = count(now) < limit

    @Synchronized
    fun reserve(now: Long): Boolean {
        if (count(now) >= limit) return false
        times.addLast(now)
        return true
    }
}

internal class FocusCycle {
    private companion object { const val MOVING = 500L }
    private var window: WindowKey? = null
    private var deadline: Long? = null
    private var nextAllowed = 0L
    private var target: Field? = null
    private var stage = Action.FOCUS
    private var scrolling = false
    private var scrollTime = 0L
    private var checksLeft = 0
    private var blanks = 0
    private var restUntil = 0L
    private var movingSince = 0L
    private var movedAt = -MOVING
    // Without a physical keyboard, taking focus back would raise the on-screen one over the chat.
    private var reading = false
    var due: Long? = null
        private set

    private fun moving(now: Long) = now - movedAt < MOVING

    /** The chat moved. Checks wait for it to rest, but streaming that keeps scrolling cannot
     * hold them past the usual deadline. */
    fun moved(key: WindowKey, now: Long, raisesKeyboard: Boolean) {
        if (!moving(now)) movingSince = now
        movedAt = now
        if (raisesKeyboard) {
            reset(key)
            reading = true
        } else due = due?.let { maxOf(it, restAt()) }
    }

    private fun restAt() = minOf(movedAt + MOVING, movingSince + 1_500)
    fun typing() { reading = false }

    // Debounce ordinary bursts, but never let streaming updates move the hard deadline.
    fun event(key: WindowKey, change: Change, now: Long) {
        if (key != window) reset(key)
        if (change == Change.WINDOW) reading = false
        if (reading) return
        if (scrolling) {
            if (change != Change.KEY && now - scrollTime < 1_500) return
            reset(key)
        }
        checksLeft = 2
        if (change != Change.CONTENT) blanks = 0
        if (blanks == 0) restUntil = 0
        val end = deadline ?: (now + 1_500).also { deadline = it }
        val settle = when (change) { Change.KEY -> 0L; Change.FOCUS -> 300L; else -> 400L }
        due = minOf(end, maxOf(nextAllowed, now + settle))
        if (change == Change.CONTENT && moving(now)) due = maxOf(due!!, restAt())
        due = maxOf(due!!, restUntil)
    }

    /** The whole window was read and never had a box. An app that keeps changing need not be read
     * again and again, but a new window or a key looks at once. */
    fun blank(now: Long) {
        if (++blanks >= 3) restUntil = now + 2_000
    }

    fun afterScroll(key: WindowKey, now: Long) {
        reset(key)
        scrolling = true
        scrollTime = now
        due = now + 450
    }

    fun ready(now: Long) = due?.let { now >= it } == true

    fun needsParent(field: Field) = stage == Action.PARENT && target?.matches(field) == true

    fun nextAction(field: Field, now: Long, parent: Boolean, tap: Boolean): Action? {
        if (!ready(now)) return null
        if (scrolling) {
            due = null
            return Action.FOCUS
        }
        if (target?.matches(field) != true || target?.focusable != field.focusable) {
            target = field
            stage = Action.FOCUS
            nextAllowed = 0
        }
        if (now < nextAllowed) {
            recheck(now)
            return null
        }
        // A gesture now would take over the finger that is scrolling.
        if (moving(now) && tap && (stage == Action.TAP || stage == Action.PARENT && !parent)) {
            recheck(now)
            return null
        }
        val action = when {
            stage == Action.PARENT && !parent -> if (tap) Action.TAP else null
            stage == Action.TAP && !tap -> null
            else -> stage
        }
        stage = when (action) {
            Action.FOCUS -> Action.CLICK
            Action.CLICK -> Action.PARENT
            Action.PARENT -> Action.TAP
            Action.TAP, null -> Action.FOCUS
        }
        // A complete, rejected ladder backs off. Missing/replaced fields can start fresh.
        val finished = stage == Action.FOCUS
        nextAllowed = now + if (finished) 15_000L else 400L
        deadline = now + 1_500
        due = if (finished) deadline else nextAllowed
        return action
    }

    // Bound settling checks per burst. Streaming content events renew this allowance.
    fun recheck(now: Long, missing: Boolean = false) {
        if (scrolling || checksLeft == 0) {
            due = null
            deadline = null
            return
        }
        checksLeft--
        if (missing) {
            target = null
            stage = Action.FOCUS
            nextAllowed = 0
        }
        deadline = now + 1_500
        due = maxOf(now + 1_500, restUntil)
    }

    fun focused() {
        reading = false
        blanks = 0
        if (scrolling) due = null else pause()
    }

    fun pause() {
        target = null
        stage = Action.FOCUS
        due = null
        deadline = null
        nextAllowed = 0
        scrolling = false
        checksLeft = 0
    }

    fun reset(key: WindowKey? = null) {
        pause()
        reading = false
        blanks = 0
        restUntil = 0
        window = key
    }
}

internal object InputSafety {
    fun sameArea(field: BoxBounds, parent: BoxBounds): Boolean {
        if (!field.valid || !parent.valid) return false
        val dx = maxOf(2, field.width / 12)
        val dy = maxOf(2, field.height / 6)
        return kotlin.math.abs(field.left - parent.left) <= dx &&
            kotlin.math.abs(field.right - parent.right) <= dx &&
            kotlin.math.abs(field.top - parent.top) <= dy &&
            kotlin.math.abs(field.bottom - parent.bottom) <= dy
    }

    fun safeTap(field: BoxBounds, screen: BoxBounds, edge: Int): Boolean {
        if (!field.valid || field.clip(screen) != field) return false
        val x = field.left + field.width / 2
        return field.width >= maxOf(2 * edge, screen.width / 4) &&
            field.height >= edge / 2 && field.height <= screen.height / 3 &&
            x in (screen.left + edge)..(screen.right - edge) &&
            field.centerY in (screen.top + edge)..(screen.bottom - edge)
    }
}
