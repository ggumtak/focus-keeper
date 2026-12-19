package com.ggumtak.focuskeeper

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.os.Build
import android.text.InputType
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo

@Suppress("DEPRECATION")
internal fun AccessibilityNodeInfo.release() {
    if (Build.VERSION.SDK_INT < 33) recycle()
}

internal fun AccessibilityNodeInfo.acceptsText(): Boolean =
    isEditable || isPassword || inputType != InputType.TYPE_NULL ||
        className?.toString() in textClasses ||
        actionList.any { it.id == AccessibilityNodeInfo.ACTION_SET_TEXT }

private val textClasses = setOf(
    "android.widget.EditText", "android.widget.AutoCompleteTextView",
    "android.widget.MultiAutoCompleteTextView",
)

internal fun AccessibilityNodeInfo.field(): Field {
    val rect = Rect()
    getBoundsInScreen(rect)
    return Field(
        viewIdResourceName, rect.left, rect.top, rect.right, rect.bottom,
        isEditable, isVisibleToUser, isEnabled,
    )
}

@Suppress("DEPRECATION")
internal fun AccessibilityService.foregroundWidth(key: WindowKey): Int? {
    val list = windows ?: return null
    try {
        val front = list.firstOrNull { it.id == key.id } ?: return null
        if (front.hasParentWindow() || front.isInPictureInPictureMode) return null
        val metrics = resources.displayMetrics
        val policy = WindowPolicy(metrics.widthPixels, metrics.heightPixels, (64 * metrics.density).toInt())
        return policy.foregroundWidth(key.id, list.map { window ->
            val type = when (window.type) {
                AccessibilityWindowInfo.TYPE_APPLICATION -> SurfaceType.APP
                AccessibilityWindowInfo.TYPE_SYSTEM -> SurfaceType.SYSTEM
                else -> SurfaceType.OTHER
            }
            val bounds = Rect()
            window.getBoundsInScreen(bounds)
            WindowSurface(
                window.id, window.layer, type, window.isActive, window.isFocused,
                bounds.left, bounds.top, bounds.right, bounds.bottom,
            )
        })
    } finally {
        list.forEach { it.recycle() }
    }
}

@Suppress("DEPRECATION")
private fun AccessibilityWindowInfo.hasParentWindow(): Boolean {
    val window = parent ?: return false
    window.recycle()
    return true
}

/** The root is owned by the caller. Keep candidate nodes only until this pass ends. */
internal class InputScan(private val key: WindowKey, private val current: () -> Boolean) {
    private val candidates = mutableListOf<Pair<Field, AccessibilityNodeInfo>>()
    private var remaining = 400
    private var complete = true
    var textFocused = false
        private set
    var remembered: Field? = null
        private set

    fun checkFocus(root: AccessibilityNodeInfo): Boolean {
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return false
        try {
            observe(focused)
            return textFocused
        } finally {
            if (focused !== root) focused.release()
        }
    }

    private fun observe(node: AccessibilityNodeInfo) {
        if (node.acceptsText()) {
            textFocused = true
            if (node.isEditable && node.packageName?.toString() == key.app) remembered = node.field()
        }
    }

    fun visit(node: AccessibilityNodeInfo, depth: Int = 0) {
        if (node.isFocused) observe(node)
        if (textFocused) return
        if (depth > 48 || !current()) {
            complete = false
            return
        }
        if (node.isEditable && node.packageName?.toString() == key.app) {
            candidates.add(node.field() to node)
        }
        for (i in 0 until node.childCount) {
            if (!complete || textFocused) return
            if (--remaining < 0 || !current()) {
                complete = false
                return
            }
            val child = node.getChild(i)
            if (child == null) {
                // Inconsistent tree during a transition. Wait for the next event.
                complete = false
                return
            }
            // An editable child becomes the first candidate added by its subtree.
            val firstNew = candidates.size
            try {
                visit(child, depth + 1)
            } finally {
                if (candidates.getOrNull(firstNew)?.second !== child) child.release()
            }
        }
    }

    fun best(previous: Field?, width: Int): AccessibilityNodeInfo? {
        if (!complete || textFocused) return null
        val field = FocusPolicy.pick(candidates.map { it.first }, previous, width) ?: return null
        return candidates.first { it.first === field }.second
    }

    fun release(root: AccessibilityNodeInfo) {
        candidates.forEach { if (it.second !== root) it.second.release() }
        candidates.clear()
    }
}
