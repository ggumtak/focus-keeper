package com.ggumtak.focuskeeper

internal const val GOOGLE_HOST = "com.google.android.googlequicksearchbox"

private val geminiClass = Regex("""(?:^|[.$])(?:bard|gemini)(?:[.$]|[A-Z]|$)""")
internal fun isGeminiActivity(name: String): Boolean = name.endsWith("Activity") &&
    geminiClass.containsMatchIn(name.replace("Gemini", "gemini").replace("Bard", "bard"))

internal data class WindowKey(val app: String, val id: Int)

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
) {
    val width get() = right - left

    fun matches(other: Field): Boolean {
        if (viewId != null && other.viewId != null && viewId != other.viewId) return false
        return left == other.left && right == other.right && top == other.top && bottom == other.bottom
    }
}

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

    fun pick(fields: List<Field>, previous: Field?, windowWidth: Int): Field? {
        val candidates = fields.filter {
            it.editable && it.visible && it.enabled && it.width > 0 && it.bottom > it.top
        }
        if (previous != null) {
            candidates.firstOrNull { it.matches(previous) }?.let { return it }
            previous.viewId?.let { id ->
                candidates.singleOrNull { it.viewId == id }?.let { return it }
            }
        }
        // Avoid preferring a tiny control below a full-width message composer.
        val wide = candidates.filter { it.width >= windowWidth / 3 }
        return wide.ifEmpty { candidates }.maxWithOrNull(compareBy({ it.bottom }, { it.width }))
    }
}

internal enum class Change { WINDOW, CONTENT, FOCUS }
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
    private var window: WindowKey? = null
    private var deadline: Long? = null
    private var nextAllowed = 0L
    private var target: Field? = null
    private var stage = Action.FOCUS
    private var scrolling = false
    private var scrollTime = 0L
    var due: Long? = null
        private set

    // Debounce ordinary bursts, but never let streaming updates move the hard deadline.
    fun event(key: WindowKey, change: Change, now: Long) {
        if (key != window) reset(key)
        if (scrolling) {
            if (now - scrollTime < 1_500) return
            reset(key)
        }
        val end = deadline ?: (now + 1_500).also { deadline = it }
        val settle = if (change == Change.FOCUS) 300L else 400L
        due = minOf(end, maxOf(nextAllowed, now + settle))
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
            due = now + 1_500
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

    // Only called after confirming an unlocked, foreground app without text focus.
    fun recheck(now: Long, missing: Boolean = false) {
        if (scrolling) {
            due = now + 1_500
            return
        }
        if (missing) {
            target = null
            stage = Action.FOCUS
            nextAllowed = 0
        }
        deadline = now + 1_500
        due = deadline
    }

    fun focused() {
        if (scrolling) due = null else pause()
    }

    fun pause() {
        target = null
        stage = Action.FOCUS
        due = null
        deadline = null
        nextAllowed = 0
        scrolling = false
    }

    fun reset(key: WindowKey? = null) {
        pause()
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
