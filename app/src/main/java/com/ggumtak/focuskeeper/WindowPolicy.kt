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
            if (other.active || other.focused) return null
            if (other.width <= 0 || other.height <= 0 || !front.overlaps(other)) continue
            if (other.layer >= front.layer && !isBar(other)) return null
            // A covered activity behind an edge-to-edge host is not an overlay.
            if (other.type == SurfaceType.APP && !coversScreen(front)) return null
        }
        return front.width
    }

    private fun coversScreen(front: WindowSurface) =
        front.left <= 0 && front.top <= 0 && front.right >= width && front.bottom >= height

    // Passive status/navigation bars are normally above every app.
    private fun isBar(window: WindowSurface): Boolean = with(window) {
        type == SurfaceType.SYSTEM && !active && !focused && (
            (height <= edge &&
                (top <= 0 || bottom >= this@WindowPolicy.height)) ||
                (width <= edge &&
                    (left <= 0 || right >= this@WindowPolicy.width))
            )
    }
}
