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
    return Field(
        viewIdResourceName, rect.left, rect.top, rect.right, rect.bottom,
        inputCandidate(), isVisibleToUser, isEnabled, isFocusable,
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

internal fun AccessibilityNodeInfo.stillInput(key: WindowKey, expected: Field): Boolean =
    refresh() && inputCandidate() && isEnabled && isVisibleToUser && windowId == key.id &&
        packageName?.toString() == key.app && expected.matches(field())

/** Returned parent belongs to the caller. Never climb past a different clickable control. */
internal fun AccessibilityNodeInfo.inputParent(key: WindowKey, field: Field): AccessibilityNodeInfo? {
    var ancestor = parent
    repeat(6) {
        val node = ancestor ?: return null
        var keep = false
        try {
            if (node.windowId != key.id || node.packageName?.toString() != key.app) return null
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

/** The caller owns the root. Keep candidates only until this pass ends. */
internal class InputScan(private val key: WindowKey, private val current: () -> Boolean) {
    private val candidates = mutableListOf<Pair<Field, AccessibilityNodeInfo>>()
    private val controls = mutableListOf<BoxBounds>()
    private var remaining = 600
    var complete = true
        private set
    var textFocused = false
        private set
    var remembered: Field? = null
        private set

    fun checkFocus(root: AccessibilityNodeInfo): Boolean {
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return false
        try {
            if (focused.refresh() && focused.isFocused) observe(focused)
            return textFocused
        } finally {
            if (focused !== root) focused.release()
        }
    }

    private fun observe(node: AccessibilityNodeInfo) {
        if (node.acceptsText()) {
            textFocused = true
            if (node.inputCandidate() && node.packageName?.toString() == key.app) remembered = node.field()
        }
    }

    fun visit(node: AccessibilityNodeInfo, depth: Int = 0) {
        if (node.isFocused && node.refresh() && node.isFocused) observe(node)
        if (textFocused) return
        if (depth > 60 || !current()) {
            complete = false
            return
        }
        if (node.inputCandidate() && node.packageName?.toString() == key.app && node.windowId == key.id) {
            if (node.isEnabled && node.isVisibleToUser || node.refresh()) {
                candidates.add(node.field() to node)
            }
        } else if (node.isClickable && node.isVisibleToUser) {
            controls.add(node.field().bounds)
        }
        // Bottom composers are usually late siblings. A disappearing streaming child
        // must not discard a valid input in a different subtree.
        for (i in node.childCount - 1 downTo 0) {
            if (textFocused) return
            if (--remaining < 0 || !current()) {
                complete = false
                return
            }
            val child = node.getChild(i)
            if (child == null) {
                complete = false
                continue
            }
            val firstNew = candidates.size
            try {
                visit(child, depth + 1)
            } finally {
                if (candidates.getOrNull(firstNew)?.second !== child) child.release()
            }
        }
    }

    fun best(previous: Field?, width: Int): AccessibilityNodeInfo? {
        if (textFocused) return null
        val field = FocusPolicy.pick(candidates.map { it.first }, previous, width) ?: return null
        return candidates.first { it.first === field }.second
    }

    fun missingReason(): String = when {
        candidates.any { it.first.visible && !it.first.enabled } -> "입력칸 비활성"
        !complete -> "화면 탐색 미완료"
        else -> "입력칸 없음"
    }

    fun clearCenter(field: Field): Boolean {
        val x = field.left + field.width / 2
        val y = field.bounds.centerY
        return complete && controls.none {
            x in it.left..it.right && y in it.top..it.bottom &&
                (it.left > field.left || it.top > field.top || it.right < field.right || it.bottom < field.bottom)
        }
    }

    fun release(root: AccessibilityNodeInfo) {
        candidates.forEach { if (it.second !== root) it.second.release() }
        candidates.clear()
    }
}
