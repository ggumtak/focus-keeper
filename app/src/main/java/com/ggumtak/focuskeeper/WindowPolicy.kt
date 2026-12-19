package com.ggumtak.focuskeeper

internal enum class SurfaceType {
    APPLICATION, SYSTEM, INPUT_METHOD, ACCESSIBILITY_OVERLAY, SPLIT_SCREEN_DIVIDER,
    MAGNIFICATION_OVERLAY, OTHER,
}

internal data class WindowSurface(
    val id: Int,
    val layer: Int,
    val type: SurfaceType,
    val active: Boolean,
    val focused: Boolean,
    val bounds: BoxBounds,
    val pkg: String?,
    val pip: Boolean = false,
) {
    val owner get() = pkg?.let(AppAliases::canonical)
    val application get() = type == SurfaceType.APPLICATION && !pip
    val area get() = if (bounds.valid) bounds.width.toLong() * bounds.height else 0L

    fun summary(): String = "${pkg ?: "?"} ${type.name}${if (pip) "(PiP)" else ""} " +
        "F=${if (focused) 1 else 0} A=${if (active) 1 else 0}"
}

internal sealed interface WindowDecision {
    data class Allow(val key: WindowKey, val width: Int) : WindowDecision
    data class Block(val reason: String, val window: WindowSurface?) : WindowDecision {
        fun report(windows: List<WindowSurface>): String =
            "$reason · " + (window?.let { "${it.summary()} L=${it.layer}" } ?: "창 정보 없음") + "\n" +
                "창 목록 (F=포커스 A=활성)\n" + windows.take(8).joinToString("\n") { it.summary() }
    }
    data object Unavailable : WindowDecision
}

/** Only input focus gives a window veto power. Z order alone says nothing about attention. */
internal class WindowPolicy(private val width: Int, private val height: Int, private val edge: Int) {
    fun resolve(
        selected: Set<String>,
        windows: List<WindowSurface>,
        activeRoot: WindowKey?,
        hint: WindowKey?,
        locked: Boolean = false,
        hasEditor: (WindowSurface) -> Boolean,
    ): WindowDecision {
        if (locked) {
            val lock = windows.firstOrNull { it.type == SurfaceType.SYSTEM && it.focused && !isBar(it) }
            return WindowDecision.Block("잠금 화면", lock)
        }
        windows.firstOrNull { it.focused && it.type == SurfaceType.SYSTEM && !isBar(it) }?.let {
            return WindowDecision.Block("시스템 창에 포커스", it)
        }
        val apps = windows.filter { it.application }
        val fallback = activeRoot?.takeIf { key -> windows.none { it.id == key.id && !it.application } }
        fun owner(w: WindowSurface) = w.owner ?: fallback?.takeIf { it.id == w.id }?.app
        apps.firstOrNull { it.focused && owner(it)?.let { app -> app !in selected } == true }?.let {
            return WindowDecision.Block("미선택 앱에 포커스", it)
        }

        // Prefer the real foreground app over a late event from a different selected app.
        // A missing window/root can still have a usable rootInActiveWindow.
        val focused = apps.firstOrNull { it.focused && owner(it) != null }
        val active = apps.firstOrNull { it.active && owner(it)?.let(selected::contains) == true }
        val app = focused?.let(::owner) ?: active?.let(::owner) ?: fallback?.app
            ?: hint?.app ?: return WindowDecision.Unavailable
        if (app !in selected) return WindowDecision.Unavailable
        val owned = apps.filter { owner(it) == app }
        if (focused == null && active == null && fallback != null && owned.none { it.id == fallback.id }) {
            return WindowDecision.Allow(fallback, width)
        }
        val primary = focused ?: active ?: owned.firstOrNull { it.id == fallback?.id }
            ?: owned.firstOrNull { it.id == hint?.id }
        val largest = owned.maxByOrNull { it.area } ?: return WindowDecision.Unavailable
        // A small focused popup can own the event AND the active root while the
        // composer still lives in the main window. Inspect only that popup for editors.
        // A smaller side-by-side activity is a real target in its own right.
        val popup = primary != null && primary.area < largest.area * 0.75 &&
            primary.bounds.clip(largest.bounds).valid
        val main = if (primary == null || popup) largest else primary
        if (popup && primary != null && primary.focused && hasEditor(primary)) {
            return WindowDecision.Block("입력란이 있는 팝업에 포커스", primary)
        }
        return WindowDecision.Allow(WindowKey(app, main.id), main.bounds.width.takeIf { it > 0 } ?: width)
    }

    private fun isBar(window: WindowSurface): Boolean = with(window.bounds) {
        valid && ((height <= edge && (top <= 0 || bottom >= this@WindowPolicy.height)) ||
            (width <= edge && (left <= 0 || right >= this@WindowPolicy.width)))
    }
}
