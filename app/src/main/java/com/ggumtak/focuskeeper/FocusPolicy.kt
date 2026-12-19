package com.ggumtak.focuskeeper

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
internal enum class Action { FOCUS, CLICK }

/** One serial event stream, with times from a monotonic clock. */
internal class FocusCycle {
    private var window: WindowKey? = null
    private var attempts = 0
    private var lastAction: Long? = null
    private var lastChange: Long? = null
    private var nextAllowed = 0L
    private var fallback: Field? = null
    private var scrolling = false
    var due: Long? = null
        private set

    fun event(key: WindowKey, change: Change, now: Long) {
        // Echoes and continuous event streams must not start new retry batches.
        val quiet = lastAction?.let { now - it >= 2_000 } == true &&
            lastChange?.let { now - it >= 2_000 } != false
        if (scrolling && key == window) {
            // A stream of scroll/layout events may extend the no-click period.
            val quietSince = lastChange ?: 0L
            if (now - quietSince < 1_200) {
                if (due != null) {
                    lastChange = now
                    due = maxOf(nextAllowed, now + 400)
                }
                return
            }
            reset(key)
        }
        if (key != window || (attempts >= 3 && fallback == null && quiet && change != Change.FOCUS)) {
            reset(key)
        }
        if (change != Change.FOCUS) lastChange = now
        if (attempts < 3 || fallback != null || due != null) {
            due = maxOf(nextAllowed, now + 400)
        }
    }

    fun afterScroll(key: WindowKey, now: Long) {
        reset(key)
        scrolling = true
        lastChange = now
        nextAllowed = now + 450
        due = nextAllowed
    }

    fun ready(now: Long): Boolean = due?.let { now >= it } == true

    // Called only after the current window and focus have been checked again.
    fun takeAction(field: Field, now: Long): Action? {
        if (!ready(now)) return null
        if (scrolling) {
            // One focus-only restoration. Never turn a swipe into an input click.
            due = null
            return Action.FOCUS
        }
        val pending = fallback
        fallback = null
        lastAction = now
        if (pending != null && pending.matches(field)) {
            nextAllowed = now + 600L * attempts
            due = if (attempts < 3) nextAllowed else null
            return Action.CLICK
        }
        if (attempts >= 3) {
            due = null
            return null
        }
        attempts++
        fallback = field
        nextAllowed = now + 400
        due = nextAllowed
        return Action.FOCUS
    }

    // Re-check a brief focus gain once before considering the loss resolved.
    fun focused(now: Long) {
        if (scrolling) return pause()
        val last = lastAction
        fallback = null
        if (last != null && now - last < 1_500) {
            nextAllowed = last + 1_500
            due = nextAllowed
        } else {
            reset(window)
        }
    }

    fun pause() {
        due = null
        fallback = null
    }

    fun reset(key: WindowKey? = null) {
        pause()
        window = key
        scrolling = false
        attempts = 0
        lastAction = null
        lastChange = null
        nextAllowed = 0
    }
}
