package com.ggumtak.focuskeeper

internal enum class SurfaceType { APP, SYSTEM, OTHER }

internal data class WindowSurface(
    val id: Int,
    val layer: Int,
    val type: SurfaceType,
    val active: Boolean,
    val focused: Boolean,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
) {
    val width get() = right - left
    val height get() = bottom - top

    fun overlaps(other: WindowSurface): Boolean =
        left < other.right && right > other.left && top < other.bottom && bottom > other.top
}

/** Conservative default-display policy. Missing, floating and ambiguous windows are unsafe. */
internal class WindowPolicy(private val width: Int, private val height: Int, private val edge: Int) {
    fun foregroundWidth(targetId: Int, windows: List<WindowSurface>): Int? {
        val front = windows.singleOrNull { it.id == targetId } ?: return null
        if (front.type != SurfaceType.APP || !front.active || !front.focused ||
            front.width < width * 0.85 || front.height < height * 0.75
        ) return null
        for (other in windows) {
            if (other.id == targetId) continue
            if (other.layer >= front.layer && !isBar(other)) return null
            // A full-screen dialog can have the same package and size as its host.
            if (other.type == SurfaceType.APP && front.overlaps(other)) return null
        }
        return front.width
    }

    // Passive status/navigation bars are normally above every app.
    private fun isBar(window: WindowSurface): Boolean = with(window) {
        type == SurfaceType.SYSTEM && !active && !focused && (
            (width >= this@WindowPolicy.width * 0.9 && height <= edge &&
                (top <= 0 || bottom >= this@WindowPolicy.height)) ||
                (height >= this@WindowPolicy.height * 0.9 && width <= edge &&
                    (left <= 0 || right >= this@WindowPolicy.width))
            )
    }
}
