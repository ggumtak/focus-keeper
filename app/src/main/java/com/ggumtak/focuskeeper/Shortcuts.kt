package com.ggumtak.focuskeeper

internal enum class ShortcutKey(val label: String) {
    UP("Up"), DOWN("Down"), PAGE_UP("PageUp"), PAGE_DOWN("PageDown"),
    ENTER("Enter"), NUMPAD_ENTER("NumpadEnter"), OTHER("");

    val enter get() = this == ENTER || this == NUMPAD_ENTER
}

// Android KeyEvent metaState bits. Include both directional bits and the
// aggregate bit for each modifier. Lock states do not change a shortcut.
internal data class KeyModifiers(val ctrl: Boolean, val alt: Boolean, val shift: Boolean,
    val meta: Boolean, val extra: Boolean) {
    val modified get() = ctrl || alt || shift || meta || extra
    val exact get() = when {
        meta || extra || (ctrl && alt) -> Modifiers.OTHER
        ctrl -> if (shift) Modifiers.CTRL_SHIFT else Modifiers.CTRL
        alt -> if (shift) Modifiers.ALT_SHIFT else Modifiers.ALT
        shift -> Modifiers.OTHER
        else -> Modifiers.NONE
    }

    fun summary() = "Ctrl=${bit(ctrl)} Alt=${bit(alt)} Shift=${bit(shift)} Meta=${bit(meta)}"
    private fun bit(set: Boolean) = if (set) 1 else 0
}

internal class CtrlTracker {
    private val held = mutableSetOf<Pair<Int, Boolean>>()

    fun change(device: Int, right: Boolean, down: Boolean) {
        if (down) held.add(device to right) else held.remove(device to right)
    }

    fun modifiers(device: Int, state: Int) = KeyModifiers(
        ctrl = state and 0x7000 != 0 || (device to false) in held || (device to true) in held,
        alt = state and 0x32 != 0,
        shift = state and 0xc1 != 0,
        meta = state and 0x70000 != 0,
        extra = state and 0x0c != 0, // SYM or FUNCTION
    )

    fun releaseDevice(device: Int) { held.removeAll { it.first == device } }
    fun clear() = held.clear()
}

internal enum class Modifiers { NONE, ALT, ALT_SHIFT, CTRL, CTRL_SHIFT, OTHER }
internal enum class Shortcut { STEP_UP, STEP_DOWN, PAGE_UP, PAGE_DOWN, SEND }

internal data class ShortcutSettings(
    val scroll: Boolean = true,
    val send: Boolean = true,
    val ctrl: Boolean = false,
) {
    /** The touch feature needs to know that something is being typed, never what. */
    fun shouldFilter(hasEnabledApps: Boolean, keyboardOnly: Boolean, attached: Boolean, touch: Boolean) =
        hasEnabledApps && (scroll || send || touch && attached) && (!keyboardOnly || attached)

    fun match(key: ShortcutKey, modifiers: Modifiers): Shortcut? {
        if (key.enter) {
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

    // Some drivers emit several DOWNs with repeatCount == 0. Once a send is
    // consumed, only its own UP (or a device/service reset) re-arms that key.
    fun finishHeldSend(device: Int, key: ShortcutKey, down: Boolean): Boolean {
        if (!key.enter) return false
        val slot = device to key
        if (held[slot]?.shortcut != Shortcut.SEND) return false
        if (!down) held.remove(slot)
        return true
    }

    fun handle(
        device: Int, key: ShortcutKey, modifiers: Modifiers, down: Boolean, repeat: Boolean,
        now: Long, settings: ShortcutSettings, foreground: () -> WindowKey?,
        dispatch: (WindowKey, Shortcut) -> Unit,
    ): Boolean {
        if (key == ShortcutKey.OTHER) return false
        if (finishHeldSend(device, key, down)) return true
        val slot = device to key
        // The modifier can be released before the main key.
        if (!down) return held.remove(slot) != null
        if (!repeat) held.remove(slot)
        val action = settings.match(key, modifiers) ?: return false
        if (repeat) {
            val press = held[slot] ?: return false
            if (action != press.shortcut) return false
            if (foreground() != press.window) return false
            if (now < press.next) return true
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
