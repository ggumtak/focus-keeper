package com.ggumtak.focuskeeper

import android.accessibilityservice.AccessibilityService
import android.graphics.Point
import android.graphics.Rect
import android.graphics.Region
import android.os.Build
import android.text.InputType
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo

/** Before Android 15 displayMetrics leaves out the system bars, although boxes near the bottom
 * are measured on the whole screen. */
@Suppress("DEPRECATION")
internal fun AccessibilityService.screenBounds(): BoxBounds {
    val manager = requireNotNull(getSystemService(WindowManager::class.java))
    if (Build.VERSION.SDK_INT >= 30) {
        val bounds = manager.maximumWindowMetrics.bounds
        return BoxBounds(0, 0, bounds.width(), bounds.height())
    }
    val size = Point()
    manager.defaultDisplay.getRealSize(size)
    return BoxBounds(0, 0, size.x, size.y)
}

@Suppress("DEPRECATION")
internal fun AccessibilityNodeInfo.release() {
    if (Build.VERSION.SDK_INT < 33) try {
        recycle()
    } catch (error: IllegalStateException) {
        Diagnostics.failure("노드 해제", error)
    }
}

internal fun AccessibilityNodeInfo.strongInput(): Boolean =
    isEditable || className?.toString() in textClasses ||
        actionList.any { it.id == AccessibilityNodeInfo.ACTION_SET_TEXT }

internal fun AccessibilityNodeInfo.inputCandidate(): Boolean =
    strongInput() || actionList.any { it.id == AccessibilityNodeInfo.ACTION_PASTE }

internal fun AccessibilityNodeInfo.acceptsText(): Boolean =
    inputCandidate() || isPassword || inputType != InputType.TYPE_NULL

private val textClasses = setOf(
    "android.widget.EditText", "android.widget.AutoCompleteTextView",
    "android.widget.MultiAutoCompleteTextView",
)

internal fun AccessibilityNodeInfo.field(): Field {
    val rect = Rect()
    getBoundsInScreen(rect)
    val editable = inputCandidate()
    return Field(
        viewIdResourceName, rect.left, rect.top, rect.right, rect.bottom,
        editable, isVisibleToUser, isEnabled, isFocusable,
        className?.toString(), editable && strongInput(), isPassword,
        editable && FocusPolicy.searchBox(viewIdResourceName, className, hintText),
        packageName?.toString(),
    ).also { it.node = hashCode() } // Made from the view and window numbers only.
}

internal fun WindowKey.owns(node: AccessibilityNodeInfo) = owns(node.packageName?.toString(), node.windowId)

/** Caller releases root. Physical gestures also need an unobstructed path, independently
 * of whether accessibility actions can address the underlying window directly. */
internal class Foreground(
    val key: WindowKey,
    val width: Int,
    val root: AccessibilityNodeInfo,
    val pathClear: Boolean,
)

private fun clearPath(
    path: BoxBounds,
    key: WindowKey,
    windows: List<AccessibilityWindowInfo>,
): Boolean {
    // Accessibility actions address a node. A coordinate gesture needs a known surface.
    val layer = windows.firstOrNull { it.id == key.id }?.layer ?: return false
    val rect = Rect(path.left, path.top, path.right, path.bottom)
    // A window's enclosing rectangle can cover the screen while its actual
    // touchable region (e.g. the two system bars) leaves the composer free.
    val region = Region()
    val bounds = Rect()
    return windows.none { window ->
        if (window.id == key.id || window.layer < layer) return@none false
        if (Build.VERSION.SDK_INT >= 30) {
            window.getRegionInScreen(region)
            region.op(rect, Region.Op.INTERSECT)
        } else {
            window.getBoundsInScreen(bounds)
            Rect.intersects(bounds, rect)
        }
    }
}

private fun AccessibilityWindowInfo.kind(): SurfaceType = when (type) {
    AccessibilityWindowInfo.TYPE_APPLICATION -> SurfaceType.APPLICATION
    AccessibilityWindowInfo.TYPE_SYSTEM -> SurfaceType.SYSTEM
    AccessibilityWindowInfo.TYPE_INPUT_METHOD -> SurfaceType.INPUT_METHOD
    AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY -> SurfaceType.ACCESSIBILITY_OVERLAY
    AccessibilityWindowInfo.TYPE_SPLIT_SCREEN_DIVIDER -> SurfaceType.SPLIT_SCREEN_DIVIDER
    else -> if (Build.VERSION.SDK_INT >= 33 && type == AccessibilityWindowInfo.TYPE_MAGNIFICATION_OVERLAY)
        SurfaceType.MAGNIFICATION_OVERLAY else SurfaceType.OTHER
}

private fun AccessibilityNodeInfo.hasPopupEditor(): Boolean {
    var remaining = 160
    fun visit(node: AccessibilityNodeInfo, depth: Int): Boolean {
        if (node.isVisibleToUser && node.isEnabled && (node.isFocusable || node.isFocused) &&
            node.inputCandidate()
        ) return true
        if (depth >= 32) return false
        for (i in node.childCount - 1 downTo 0) {
            if (--remaining < 0) break
            val child = node.getChild(i) ?: continue
            try {
                if (visit(child, depth + 1)) return true
            } finally {
                child.release()
            }
        }
        return false
    }
    return visit(this, 0)
}

@Suppress("DEPRECATION")
internal fun AccessibilityService.resolveWindow(
    selected: Set<String>,
    hint: WindowKey? = null,
    path: BoxBounds? = null,
    locked: Boolean = false,
    observed: ((String?, Boolean) -> Unit)? = null,
    onBlocked: ((String) -> Unit)? = null,
): Foreground? {
    val (own, list) = windows.orEmpty().partition {
        it.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY && it.title?.toString() == TOUCH_LAYER
    }
    val roots = mutableMapOf<Int, AccessibilityNodeInfo?>()
    var retained: AccessibilityNodeInfo? = null
    try {
        // Active may be a popup. Keep the individual application roots available
        // until policy has decided which window actually contains the composer.
        val active = if (locked) null else rootInActiveWindow
        if (active != null) roots[active.windowId] = active
        val fallback = active?.let { node ->
            node.packageName?.toString()?.let { WindowKey(AppAliases.canonical(it), node.windowId) }
        }
        fun readRoot(window: AccessibilityWindowInfo): AccessibilityNodeInfo? {
            if (window.id !in roots) {
                roots[window.id] = if (Build.VERSION.SDK_INT >= 33) window.getRoot(0) else window.root
            }
            return roots[window.id]
        }
        val surfaces = list.map { window ->
            val type = window.kind()
            val rect = Rect()
            window.getBoundsInScreen(rect)
            val pkg = if (!locked && type == SurfaceType.APPLICATION && !window.isInPictureInPictureMode)
                readRoot(window)?.packageName?.toString() else null
            WindowSurface(
                window.id, window.layer, type, window.isActive, window.isFocused,
                BoxBounds(rect.left, rect.top, rect.right, rect.bottom), pkg, window.isInPictureInPictureMode,
            )
        }
        val screen = screenBounds()
        val policy = WindowPolicy(screen.width, screen.height, (64 * resources.displayMetrics.density).toInt())
        val decision = policy.resolve(selected, surfaces, fallback, hint, locked) {
            roots[it.id]?.hasPopupEditor() == true
        }
        if (observed != null) {
            val pkg = when (decision) {
                is WindowDecision.Allow -> roots[decision.key.id]?.packageName?.toString()
                is WindowDecision.Block -> decision.window?.let { blocker ->
                    blocker.pkg ?: list.firstOrNull { it.id == blocker.id }?.let { readRoot(it)?.packageName?.toString() }
                }
                WindowDecision.Unavailable -> active?.packageName?.toString()
            }
            observed(pkg, decision is WindowDecision.Block)
        }
        when (decision) {
            WindowDecision.Unavailable -> return null
            is WindowDecision.Block -> {
                if (onBlocked != null) {
                    // Resolve decoration package names only for an actual blocked report.
                    fun describe(w: WindowSurface): WindowSurface {
                        if (w.pkg != null) return w
                        val window = list.firstOrNull { it.id == w.id } ?: return w
                        return w.copy(pkg = readRoot(window)?.packageName?.toString())
                    }
                    val block = decision.copy(window = decision.window?.let(::describe))
                    onBlocked(block.report(surfaces.take(8).map(::describe)))
                }
                return null
            }
            is WindowDecision.Allow -> {
                val root = roots[decision.key.id] ?: return null
                if (!decision.key.owns(root)) return null
                val clear = path == null || clearPath(path, decision.key, list)
                retained = root
                return Foreground(decision.key, decision.width, root, clear)
            }
        }
    } finally {
        roots.values.forEach { if (it !== retained) it?.release() }
        (own + list).forEach {
            try { it.recycle() } catch (error: IllegalStateException) {
                Diagnostics.failure("창 해제", error)
            }
        }
    }
}

internal fun AccessibilityNodeInfo.stillInput(key: WindowKey, expected: Field): Boolean =
    refresh() && inputCandidate() && isEnabled && isVisibleToUser && key.owns(this) && expected.matches(field())

/** Returned parent belongs to the caller. Never climb past a different clickable control. */
internal fun AccessibilityNodeInfo.inputParent(key: WindowKey, field: Field): AccessibilityNodeInfo? {
    var ancestor = parent
    repeat(6) {
        val node = ancestor ?: return null
        var keep = false
        try {
            if (!key.owns(node)) return null
            if (node.isClickable) {
                keep = node.isEnabled && node.isVisibleToUser &&
                    InputSafety.sameArea(field.bounds, node.field().bounds)
                return if (keep) node else null
            }
            ancestor = node.parent
        } finally {
            if (!keep) node.release()
        }
    }
    ancestor?.release()
    return null
}

internal class AndroidTree(private val key: WindowKey) : NodeTree<AccessibilityNodeInfo> {
    override fun childCount(node: AccessibilityNodeInfo) = node.childCount
    override fun child(node: AccessibilityNodeInfo, index: Int): AccessibilityNodeInfo? = node.getChild(index)
    override fun findFocus(root: AccessibilityNodeInfo): AccessibilityNodeInfo? =
        root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
    override fun refresh(node: AccessibilityNodeInfo) = node.refresh()
    override fun focused(node: AccessibilityNodeInfo) = node.isFocused
    override fun visible(node: AccessibilityNodeInfo) = node.isVisibleToUser
    override fun drawingOrder(node: AccessibilityNodeInfo) = node.drawingOrder
    override fun clickable(node: AccessibilityNodeInfo) = node.isClickable || node.isLongClickable
    override fun scrollable(node: AccessibilityNodeInfo) = node.isScrollable
    override fun acceptsText(node: AccessibilityNodeInfo) = node.acceptsText()
    override fun candidate(node: AccessibilityNodeInfo) = node.inputCandidate() && key.owns(node)
    override fun field(node: AccessibilityNodeInfo) = node.field()
    override fun release(node: AccessibilityNodeInfo) = node.release()
}
