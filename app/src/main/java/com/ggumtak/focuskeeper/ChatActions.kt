package com.ggumtak.focuskeeper

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction

private fun AccessibilityNodeInfo.box(): BoxBounds {
    val rect = Rect()
    getBoundsInScreen(rect)
    return BoxBounds(rect.left, rect.top, rect.right, rect.bottom)
}

private fun AccessibilityNodeInfo.offers(action: AccessibilityAction) = actionList.any { it.id == action.id }

/** One bounded worker-thread pass. The caller owns the root and closes this pass in finally. */
internal class ChatActions(
    private val service: AccessibilityService,
    private val key: WindowKey,
    private val root: AccessibilityNodeInfo,
    private val current: () -> Boolean,
    private val available: (BoxBounds?) -> Boolean,
) {
    private val metrics = service.resources.displayMetrics
    private val unit = (48 * metrics.density).toInt().coerceAtLeast(1)
    private val screen = BoxBounds(0, 0, metrics.widthPixels, metrics.heightPixels)
    private val children = mutableListOf<AccessibilityNodeInfo>()
    private val inputs = mutableListOf<AccessibilityNodeInfo>()
    private val avoid = mutableListOf<AccessibilityNodeInfo>()
    private val controls = mutableListOf<AccessibilityNodeInfo>()
    private var foreignFocus = false

    fun scan(sending: Boolean, node: AccessibilityNodeInfo = root, depth: Int = 0): Boolean {
        if (depth > 48 || !current()) return false
        val own = key.owns(node)
        if (node.isFocused && node.acceptsText() && (!own || !node.isEditable)) foreignFocus = true
        if (node.isEditable && own) inputs.add(node)
        if (!sending && node.acceptsText()) avoid.add(node)
        if (own && node.isEnabled && node.isVisibleToUser && !node.isEditable) {
            val wanted = if (sending) node.isClickable && !node.acceptsText() else node.isScrollable
            if (wanted) controls.add(node)
        }
        for (i in 0 until node.childCount) {
            if (children.size >= 400 || !current()) return false
            val child = node.getChild(i) ?: return false
            children.add(child)
            if (!scan(sending, child, depth + 1)) return false
        }
        return true
    }

    fun release() {
        children.forEach { it.release() }
        children.clear()
        inputs.clear()
        avoid.clear()
        controls.clear()
    }

    private fun validWindow(path: BoxBounds? = null) = current() && available(path) && current()

    private fun AccessibilityNodeInfo.usable() = key.owns(this) && isVisibleToUser && isEnabled

    fun focusedField(): Field? = inputs.singleOrNull { it.isFocused }?.field()

    fun scroll(command: Shortcut, previous: Field?): Boolean {
        val fields = inputs.map { it.field() }
        val input = focusedField() ?: FocusPolicy.pick(fields, previous, screen.width)
        val targets = controls.map { ScrollTarget(it.box(), it.isScrollable, it.isVisibleToUser, it.isEnabled) }
        val index = ScrollPolicy.pick(targets, screen, input?.bounds) ?: return false
        val node = controls[index]
        val down = command == Shortcut.STEP_DOWN || command == Shortcut.PAGE_DOWN
        val page = command == Shortcut.PAGE_DOWN || command == Shortcut.PAGE_UP
        if (!node.refresh() || !node.usable() || !node.isScrollable || !validWindow()) return false
        if (page) {
            val directional = if (down) AccessibilityAction.ACTION_SCROLL_DOWN else AccessibilityAction.ACTION_SCROLL_UP
            val standard = if (down) AccessibilityAction.ACTION_SCROLL_FORWARD else AccessibilityAction.ACTION_SCROLL_BACKWARD
            val action = when {
                node.offers(directional) -> directional
                node.offers(standard) -> standard
                else -> null
            }
            if (action != null && node.performAction(action.id)) return true
        }

        if (!node.refresh() || !node.usable() || !node.isScrollable) return false
        val excluded = mutableListOf<BoxBounds>()
        for (field in avoid) {
            if (!field.refresh()) return false
            if (field.isVisibleToUser) excluded.add(field.box())
        }
        val swipe = ScrollPolicy.swipe(node.box(), screen, excluded, unit, down, page) ?: return false
        val path = Path().apply {
            moveTo(swipe.x.toFloat(), swipe.fromY.toFloat())
            lineTo(swipe.x.toFloat(), swipe.toY.toFloat())
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, if (page) 300L else 255L))
            .build()
        val area = BoxBounds(swipe.x, minOf(swipe.fromY, swipe.toY), swipe.x + 1, maxOf(swipe.fromY, swipe.toY) + 1)
        return validWindow(area) && service.dispatchGesture(gesture, null, null)
    }

    private fun button(node: AccessibilityNodeInfo, input: BoxBounds): SendButton? {
        if (!node.usable() || !node.isClickable || node.acceptsText()) return null
        val box = node.box()
        if (!SendPolicy.near(input, box, unit)) return null
        if (!SendPolicy.matches(node.viewIdResourceName, node.contentDescription, node.text)) return null
        return SendButton(box, node.isClickable, node.isVisibleToUser, node.isEnabled, matches = true)
    }

    private fun otherTextFocus(input: AccessibilityNodeInfo): Boolean {
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return false
        try {
            return focused != input && focused.acceptsText()
        } finally {
            if (focused !== root && focused !== input) focused.release()
        }
    }

    private fun nonEmpty(input: AccessibilityNodeInfo): Boolean =
        SendPolicy.hasContent(input.isShowingHintText) { input.text.isNullOrEmpty() }

    // No second send attempt, even if the provider returns false after handling a click.
    fun send(previous: Field?): Field? {
        if (foreignFocus || inputs.count { it.isFocused } > 1) return skip(SendIssue.INPUT)
        val fields = inputs.map { it.field() }
        val focused = inputs.indexOfFirst { it.isFocused }.takeIf { it >= 0 }
        val index = SendPolicy.input(fields, focused, previous) ?: return skip(SendIssue.INPUT)
        val input = inputs[index]
        if (!input.refresh() || !input.usable() || !input.isEditable || input.isPassword ||
            !fields[index].matches(input.field()) || otherTextFocus(input)
        ) return skip(SendIssue.INPUT)
        if (!nonEmpty(input)) return null

        val bounds = input.box()
        val candidates = controls.mapNotNull { node -> button(node, bounds)?.let { it to node } }
        val target: AccessibilityNodeInfo
        val action: Int
        if (candidates.isNotEmpty()) {
            val choice = SendPolicy.pick(bounds, candidates.map { it.first }, unit)
                ?: return skip(SendIssue.AMBIGUOUS)
            val (expected, node) = candidates[choice]
            if (!node.refresh() || button(node, bounds) != expected) return skip(SendIssue.CHANGED)
            target = node
            action = AccessibilityNodeInfo.ACTION_CLICK
        } else if (Build.VERSION.SDK_INT >= 30 && input.isFocused &&
            SendPolicy.imeCandidate(fields[index], screen) && input.offers(AccessibilityAction.ACTION_IME_ENTER)
        ) {
            target = input
            action = AccessibilityAction.ACTION_IME_ENTER.id
        } else {
            return skip(SendIssue.UNAVAILABLE)
        }

        if (!validWindow() || otherTextFocus(input) || !input.refresh() ||
            !input.usable() || !input.isEditable || input.isPassword ||
            !fields[index].matches(input.field()) || (target === input && !input.isFocused)
        ) return skip(SendIssue.CHANGED)
        if (target === input && input.actionList.none { it.id == action }) return skip(SendIssue.CHANGED)
        if (!nonEmpty(input) || !current()) return null
        if (!target.performAction(action)) return skip(SendIssue.REJECTED)
        return fields[index]
    }

    private fun skip(issue: SendIssue): Field? {
        Errors.skipped(issue)
        return null
    }
}
