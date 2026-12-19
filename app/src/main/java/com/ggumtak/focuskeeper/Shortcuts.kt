package com.ggumtak.focuskeeper

internal enum class ShortcutKey { UP, DOWN, PAGE_UP, PAGE_DOWN, ENTER, OTHER }
internal enum class Modifiers { NONE, ALT, ALT_SHIFT, CTRL, CTRL_SHIFT, OTHER }
internal enum class Shortcut { STEP_UP, STEP_DOWN, PAGE_UP, PAGE_DOWN, SEND }

internal data class ShortcutSettings(
    val scroll: Boolean = true,
    val send: Boolean = true,
    val ctrl: Boolean = false,
) {
    fun shouldFilter(hasEnabledApps: Boolean, keyboardOnly: Boolean, attached: Boolean) =
        hasEnabledApps && (scroll || send) && (!keyboardOnly || attached)

    fun match(key: ShortcutKey, modifiers: Modifiers): Shortcut? {
        if (key == ShortcutKey.ENTER) {
            return if (send && modifiers == Modifiers.CTRL) Shortcut.SEND else null
        }
        if (!scroll) return null
        if (modifiers == Modifiers.NONE) {
            return when (key) {
                ShortcutKey.PAGE_UP -> Shortcut.PAGE_UP
                ShortcutKey.PAGE_DOWN -> Shortcut.PAGE_DOWN
                else -> null
            }
        }
        val step = if (ctrl) Modifiers.CTRL else Modifiers.ALT
        val page = if (ctrl) Modifiers.CTRL_SHIFT else Modifiers.ALT_SHIFT
        if (modifiers != step && modifiers != page) return null
        return when (key) {
            ShortcutKey.UP -> if (modifiers == step) Shortcut.STEP_UP else Shortcut.PAGE_UP
            ShortcutKey.DOWN -> if (modifiers == step) Shortcut.STEP_DOWN else Shortcut.PAGE_DOWN
            else -> null
        }
    }
}

/** Only consumed shortcuts need transient pairing state. Never retain a platform event. */
internal class ShortcutTracker {
    private data class Held(val window: WindowKey, val shortcut: Shortcut, var next: Long)
    private val held = mutableMapOf<Pair<Int, ShortcutKey>, Held>()

    fun handle(
        device: Int, key: ShortcutKey, modifiers: Modifiers, down: Boolean, repeat: Boolean,
        now: Long, settings: ShortcutSettings, foreground: () -> WindowKey?,
        dispatch: (WindowKey, Shortcut) -> Unit,
    ): Boolean {
        if (key == ShortcutKey.OTHER) return false
        val slot = device to key
        // The modifier can be released before the main key.
        if (!down) return held.remove(slot) != null
        if (!repeat) held.remove(slot)
        val action = settings.match(key, modifiers) ?: return false
        if (repeat) {
            val press = held[slot] ?: return false
            if (action != press.shortcut) return false
            if (foreground() != press.window) return false
            if (action == Shortcut.SEND || now < press.next) return true
            press.next = now + 340
            dispatch(press.window, action)
        } else {
            val window = foreground() ?: return false
            held[slot] = Held(window, action, now + 340)
            dispatch(window, action)
        }
        return true
    }

    fun releaseDevice(device: Int) {
        held.keys.removeAll { it.first == device }
    }

    fun clear() = held.clear()
}
