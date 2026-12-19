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
private fun AccessibilityNodeInfo.canClick() = isClickable || offers(AccessibilityAction.ACTION_CLICK)

internal data class SendResult(
    val reason: String, val search: String? = null, val pending: SendAttempt? = null,
)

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
    private class Control(val node: AccessibilityNodeInfo, val parent: Control?) {
        val parts = mutableListOf<AccessibilityNodeInfo>()
        var nested = false
        var incomplete = false
    }

    private val buttons = mutableListOf<Control>()
    private var foreignFocus = false
    private var complete = true
    private var composer: BoxBounds? = null

    fun scan(sending: Boolean): Boolean {
        if (sending) {
            val focus = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            try {
                if (focus != null && focus.usable() && focus.inputCandidate() && focus.isFocused)
                    composer = focus.box().takeIf { it.valid }
            } finally {
                if (focus !== root) focus?.release()
            }
        }
        visit(root, sending, null, 0)
        return current() && (sending || complete)
    }

    private fun visit(node: AccessibilityNodeInfo, sending: Boolean, ancestor: Control?, depth: Int) {
        if (depth > 60 || !current()) {
            complete = false
            ancestor?.incomplete = true
            return
        }
        val row = composer
        if (row != null && depth > 0 && ancestor == null && !node.isFocused) {
            val bounds = node.box()
            if (bounds.valid && (bounds.bottom <= row.top || bounds.top >= row.bottom)) return
        }
        val own = key.owns(node)
        val editor = node.inputCandidate()
        if (node.isFocused && node.acceptsText() && (!own || !editor)) foreignFocus = true
        if (editor && own) inputs.add(node)
        if (!sending && node.acceptsText()) avoid.add(node)
        var button = ancestor
        if (own && node.isVisibleToUser && !editor && !node.isPassword) {
            if (sending) {
                if (node.isEnabled && node.canClick()) {
                    ancestor?.nested = true
                    button = Control(node, ancestor)
                    buttons.add(button)
                }
                button?.parts?.add(node)
            } else if (node.isEnabled && node.isScrollable) controls.add(node)
        } else if (editor || node.isPassword) {
            ancestor?.nested = true
            button = null
        }
        // Visit the bottom bar first. A recycled message elsewhere in a long chat
        // must not discard an explicit send button in an intact composer.
        for (step in 0 until node.childCount) {
            if (children.size >= 600 || !current()) {
                complete = false
                button?.incomplete = true
                return
            }
            val i = if (sending) node.childCount - 1 - step else step
            val child = node.getChild(i)
            if (child == null) {
                complete = false
                button?.incomplete = true
                continue
            }
            children.add(child)
            visit(child, sending, button, depth + 1)
        }
    }

    fun release() {
        children.forEach { it.release() }
        children.clear()
        inputs.clear()
        avoid.clear()
        controls.clear()
        buttons.clear()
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

    private fun candidate(control: Control, input: BoxBounds, refresh: Boolean = false): SendButton? {
        val node = control.node
        if (control.nested || control.incomplete || (refresh && !node.refresh()) ||
            !node.usable() || !node.canClick()) return null
        val box = node.box()
        if (!SendPolicy.near(input, box, unit) || !box.clip(screen).valid) return null
        var match = SendMatch.NONE
        var group: Control? = control
        while (group != null) {
            // Nested touch targets may put an ID (including a disqualifying one)
            // on the outer button. Never climb into a whole row or chat surface.
            val outer = group.node.box()
            if (!SendPolicy.near(input, outer, unit) || !outer.clip(box).valid) break
            for (part in group.parts) {
                if (refresh && part !== node && (!part.refresh() || !key.owns(part) || !part.isVisibleToUser))
                    return null
                if (part.inputCandidate() || part.isPassword) return null
                match = match.merge(SendPolicy.evidence(part.viewIdResourceName, part.contentDescription, part.text))
                if (match == SendMatch.BLOCKED) return null
            }
            group = group.parent
        }
        if (match == SendMatch.NONE && !SendPolicy.toRight(input, box)) return null
        return SendButton(box, true, true, true, match)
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

    private fun imeSend(input: AccessibilityNodeInfo): Boolean =
        Build.VERSION.SDK_INT >= 30 && input.isFocused && input.actionList.any {
            it.id == AccessibilityAction.ACTION_IME_ENTER.id &&
                SendPolicy.imeCandidate(input.field(), screen, it.label)
        }

    // Every invocation uses a fresh tree. Only geometry and classification survive the delay.
    fun send(previous: Field?, prior: SendAttempt?, sameSession: () -> Boolean): SendResult {
        if (foreignFocus || inputs.count { it.isFocused } > 1) return skip(SendIssue.INPUT)
        val fields = inputs.map { it.field() }
        val focused = inputs.indexOfFirst { it.isFocused }.takeIf { it >= 0 }
        val index = SendPolicy.input(fields, focused, prior?.field ?: previous) ?: return skip(SendIssue.INPUT)
        val input = inputs[index]
        val field = fields[index]
        if (!input.refresh() || !input.usable() || !input.inputCandidate() || input.isPassword ||
            !field.matches(input.field()) || otherTextFocus(input)
        ) return skip(SendIssue.INPUT)
        if (prior != null && !prior.field.matches(field) &&
            (prior.field.viewId == null || prior.field.viewId != field.viewId)
        ) return skip(SendIssue.CHANGED)
        if (!nonEmpty(input)) return if (prior == null) SendResult("입력칸 비어 있음", "후보 0개 · 검색 생략")
            else SendResult(if (prior.tapped) "탭 후 입력칸 비움 확인" else "전송 후 입력칸 비움 확인")
        if (prior != null && !prior.canTap)
            return skip(SendIssue.UNCONFIRMED)
        if (!sameSession() || (prior != null && !prior.field.matches(field))) return skip(SendIssue.CHANGED)

        val bounds = field.bounds
        val candidates = buttons.mapNotNull { control -> candidate(control, bounds)?.let { control to it } }
        val choice = SendPolicy.pick(bounds, candidates.map { it.second }, unit, hasText = true, complete = complete)
        val count = "후보 ${candidates.size}개" + if (complete) "" else " (일부 탐색)"
        val target: AccessibilityNodeInfo
        val picked: SendTarget
        if (choice != null) {
            val (control, button) = candidates[choice.index]
            target = control.node
            picked = SendTarget(choice.method, button.box, target.className?.toString() ?: "?")
            if (prior != null && !prior.canRetry(field, picked)) return skip(SendIssue.CHANGED)
        } else if (prior != null) {
            return skip(SendIssue.CHANGED)
        } else if (candidates.isEmpty() && imeSend(input)) {
            target = input
            picked = SendTarget(SendMatch.IME, bounds, input.className?.toString() ?: "?")
        } else {
            return skip(if (candidates.size > 1) SendIssue.AMBIGUOUS else SendIssue.UNAVAILABLE, "$count · 선택 없음")
        }

        val search = "$count · ${picked.summary()}"
        val x = picked.box.left + picked.box.width / 2
        val y = picked.box.centerY
        val point = if (prior == null) null else BoxBounds(x, y, x + 1, y + 1)
        if (!validWindow(point)) return skip(SendIssue.CHANGED, search)
        if (choice != null) {
            val (control, button) = candidates[choice.index]
            if (candidate(control, bounds, refresh = true) != button) return skip(SendIssue.CHANGED, search)
        }
        if (otherTextFocus(input) || !input.refresh() || !input.usable() ||
            !input.inputCandidate() || input.isPassword || !field.matches(input.field()) || !current()
        ) return skip(SendIssue.CHANGED, search)
        if (!nonEmpty(input)) return SendResult(if (prior == null) "입력칸 비어 있음" else "입력칸 비움 확인", search)
        if (prior != null) {
            if (x !in 1 until screen.right - 1 || y !in 1 until screen.bottom - 1)
                return skip(SendIssue.CHANGED, search)
            val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
            val tap = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0L, 60L)).build()
            if (!current() || !sameSession()) return skip(SendIssue.CHANGED, search)
            if (!service.dispatchGesture(tap, null, null)) return skip(SendIssue.REJECTED, search)
            return SendResult("클릭 미확인 · 탭 확인 중", search, prior.copy(tapped = true))
        }
        val accepted = if (target === input) {
            if (Build.VERSION.SDK_INT < 30 || !imeSend(input)) return skip(SendIssue.CHANGED, search)
            target.performAction(AccessibilityAction.ACTION_IME_ENTER.id)
        } else target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        return SendResult(if (accepted) "전송 확인 중" else "클릭 실패 · 입력칸 확인 중",
            search, SendAttempt(field, picked, accepted))
    }

    private fun skip(issue: SendIssue, search: String? = null): SendResult {
        Errors.skipped(issue)
        return SendResult(issue.reason, search)
    }
}
