package com.ggumtak.focuskeeper

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.SystemClock
import android.view.ViewConfiguration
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
    val failed: Boolean = false,
)

/** Not a failure: the click went through, and usually the message was sent. */
internal const val SENT_UNSEEN = "전송 누름 · 결과 확인 못 함"

/** One bounded worker-thread pass. The caller owns the root and closes this pass in finally. */
internal class ChatActions(
    private val service: AccessibilityService,
    private val key: WindowKey,
    private val root: AccessibilityNodeInfo,
    private val current: () -> Boolean,
    private val clearWay: () -> Unit,
    private val keyboardHeld: () -> Boolean,
    private val available: (BoxBounds?) -> Boolean,
) {
    private val metrics = service.resources.displayMetrics
    private val unit = (48 * metrics.density).toInt().coerceAtLeast(1)
    private val slop = ViewConfiguration.get(service).scaledTouchSlop
    private val screen = service.screenBounds()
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
    private var screenComplete = false
    private var scanEnd = 0L
    private var composer: BoxBounds? = null
    private val frames = mutableListOf<BoxBounds>()
    private val containers = mutableMapOf<Field, BoxBounds?>()
    private class Later(val node: AccessibilityNodeInfo, val button: Control?, val depth: Int, val frames: List<BoxBounds>)
    private val lists = ArrayDeque<Later>()
    private val hidden = ArrayDeque<Later>()
    private var known: Field? = null
    private var row: BoxBounds? = null // Of the box to send from, once a button that says it sends was found beside it.
    private var pressing = false // A send that has clicked nothing yet.
    private var pressed = false
    private var draftSeen: CharSequence? = null
    private var buttonsFresh = false
    private var until = 0L
    private var last = false
    private var apart = false // The box moved, and its button is not beside it yet.
    private var placed: Pair<AccessibilityNodeInfo, BoxBounds>? = null
    private var skipped: SendIssue? = null

    /** [known] is the box used last, or once [pressed] the one the message was sent from. */
    fun scan(sending: Boolean, known: Field? = null, pressed: Boolean = false): Boolean {
        this.known = known
        pressing = sending && !pressed
        this.pressed = pressed
        if (until == 0L) until = SystemClock.uptimeMillis() + 400
        while (pass(sending)) {
            // Nothing was clicked yet, so looking again is safe while no key or touch came.
            if (!apart && (settling() == null || SystemClock.uptimeMillis() > until)) {
                placed = SendPolicy.input(inputs.map { it.field() }, focusedIndex(), known)?.let { inputs[it] to inputs[it].box() }
                return true
            }
            release()
            SystemClock.sleep(40)
            if (!root.refresh()) return false
        }
        return false
    }

    /** The draft of the first look is the one that was meant. A node from the cache may only lag
     * behind the last letters, or it shows what was there before another conversation. */
    private fun look(box: AccessibilityNodeInfo) {
        val old = box.words()
        if (!box.refresh() || draftSeen != null) return
        draftSeen = box.words().let { if (it.startsWith(old.dropLast(1))) it else old }
    }

    private fun settling(): AccessibilityNodeInfo? {
        if (!pressing) return null
        return SendPolicy.settling(inputs.map { it.field() }, focusedIndex(), known)?.let { inputs[it] }
    }

    private fun moved() = placed?.let { (box, at) -> box.refresh() && box.box() != at } == true

    /** The box may still move between the look and the click. Then the same box is looked at again. */
    private fun again(): Boolean {
        val box = placed?.first?.hashCode()
        if (!pressing || !moved()) return false
        if (SystemClock.uptimeMillis() > until && last) return false
        last = SystemClock.uptimeMillis() > until
        release()
        return root.refresh() && scan(true, known) && placed?.first?.hashCode() == box
    }

    private fun focusedIndex() = inputs.indexOfFirst { it.isFocused }.takeIf { it >= 0 }

    private fun sentRow() = known?.let { SendPolicy.sentBox(inputs.map { box -> box.field() }, it) }?.let { inputs[it].box() }

    private fun pass(sending: Boolean): Boolean {
        scanEnd = SystemClock.uptimeMillis() + if (sending) 1_200 else 350
        if (sending) {
            val focus = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            try {
                if (focus != null && focus.usable() && focus.inputCandidate() && focus.isFocused &&
                    (!pressed || known?.let { SendPolicy.sentBox(listOf(focus.field()), it) } != null)
                ) {
                    if (pressing) look(focus)
                    composer = focus.box().takeIf { it.valid }
                }
            } finally {
                if (focus !== root) focus?.release()
            }
        }
        visit(root, sending, null, 0)
        // Like InputScan: a long chat must not use up the limit before the message box.
        while (current()) {
            if (pressed && sentRow() != null) break
            val part = lists.removeFirstOrNull() ?: run {
                if (!screenComplete) screenComplete = complete
                hidden.removeFirstOrNull()
            } ?: break
            if (needless(part.node)) continue
            frames.clear()
            frames.addAll(part.frames)
            visitChildren(part.node, sending, part.button, part.depth)
        }
        frames.clear()
        return current()
    }

    /** The chat itself cannot matter once the box and its button were found, and reading it takes
     * so long that the next letter would cancel the send. */
    private fun needless(node: AccessibilityNodeInfo): Boolean {
        if (!pressing && !pressed || inputs.isEmpty() || node.box().height <= (known?.bounds?.height ?: 0) + 3 * unit) return false
        if (row == null) row = if (pressed) sentRow() else namedRow()
        val box = row
        if (box == null && SystemClock.uptimeMillis() <= until && focusedIndex() == null && strayed()) apart = true
        if (if (box == null) settling() == null && !apart else node.box().height <= box.height + 3 * unit) return false
        complete = false
        return true
    }

    private fun strayed() = pressing && known?.let { used ->
        val fields = inputs.map { it.field() }
        SendPolicy.input(fields, null, used)?.let { fields[it].bounds != used.bounds }
    } == true

    private fun namedRow(): BoxBounds? {
        val fields = inputs.map { it.field() }
        val box = SendPolicy.input(fields, focusedIndex(), known)?.let { fields[it].bounds } ?: return null
        fun named() = buttons.any { b ->
            candidate(b, box)?.let { it.enabled && (it.match == SendMatch.ID || it.match == SendMatch.LABEL) } == true
        }
        if (named()) return box
        // The box was read anew, but a button from the cache may still be where it was before.
        if (!pressing || buttonsFresh) return null
        buttonsFresh = true
        buttons.forEach { it.node.refresh() }
        return box.takeIf { named() }
    }

    private fun visit(node: AccessibilityNodeInfo, sending: Boolean, ancestor: Control?, depth: Int) {
        if (depth > 120 || !current()) {
            complete = false
            ancestor?.incomplete = true
            return
        }
        if (pressing && node.isEditable) {
            if (node.hashCode() == known?.node) look(node) else node.refresh()
        }
        val row = composer
        val bounds = if (sending) node.box() else null
        if (bounds != null && row != null && depth > 0 && ancestor == null && !node.isFocused &&
            bounds.valid && !SendPolicy.inBand(row, bounds, unit)
        ) return
        val own = key.owns(node)
        val editor = node.inputCandidate()
        if (node.isFocused && node.acceptsText() && (!own || !editor)) foreignFocus = true
        if (editor && own) {
            inputs.add(node)
            if (sending && key.app == GEMINI) {
                val field = node.field()
                containers[field] = SendPolicy.composerArea(field.bounds, frames, screen, unit)
            }
        }
        if (!sending && node.acceptsText()) avoid.add(node)
        var button = ancestor
        if (own && node.isVisibleToUser && !editor && !node.isPassword) {
            if (sending) {
                if (node.canClick()) {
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
        val later = when {
            depth == 0 -> null
            !node.isVisibleToUser -> hidden
            node.isScrollable && !editor -> lists
            else -> null
        }
        if (later != null) later.addLast(Later(node, button, depth, frames.toList()))
        else visitChildren(node, sending, button, depth)
    }

    private fun visitChildren(node: AccessibilityNodeInfo, sending: Boolean, button: Control?, depth: Int) {
        val bounds = if (sending) node.box() else null
        // Visit the bottom bar first. A recycled message elsewhere in a long chat
        // must not discard an explicit send button in an intact composer.
        for (step in 0 until node.childCount) {
            if (children.size >= 1500 || SystemClock.uptimeMillis() > scanEnd || !current()) {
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
            if (needless(child)) continue
            if (bounds != null) frames.add(bounds)
            visit(child, sending, button, depth + 1)
            if (bounds != null) frames.removeAt(frames.lastIndex)
        }
    }

    fun release() {
        children.forEach { it.release() }
        children.clear()
        inputs.clear()
        avoid.clear()
        controls.clear()
        buttons.clear()
        lists.clear()
        hidden.clear()
        frames.clear()
        containers.clear()
        composer = null
        row = null
        foreignFocus = false
        complete = true
        screenComplete = false
        buttonsFresh = false
        apart = false
        placed = null
    }

    private fun validWindow(path: BoxBounds? = null) = current() && available(path) && current()

    private fun AccessibilityNodeInfo.usable() = key.owns(this) && isVisibleToUser && isEnabled

    fun focusedField(): Field? = inputs.singleOrNull { it.isFocused }?.field()

    fun scroll(command: Shortcut, previous: Field?): Boolean {
        val fields = inputs.map { it.field() }
        val input = focusedField() ?: FocusPolicy.pick(fields, previous, screen.width, screen.height)
        val targets = controls.map { ScrollTarget(it.box(), it.isScrollable, it.isVisibleToUser, it.isEnabled) }
        val index = ScrollPolicy.pick(targets, screen, input?.bounds) ?: return false
        val node = controls[index]
        val down = command == Shortcut.STEP_DOWN || command == Shortcut.PAGE_DOWN
        val page = command == Shortcut.PAGE_DOWN || command == Shortcut.PAGE_UP
        val expected = targets[index].box
        fun fresh(gesture: Boolean) = node.refresh() && node.usable() && node.isScrollable &&
            ScrollPolicy.validTarget(expected, node.box(), screenComplete, gesture) && current()
        if (!validWindow() || !fresh(gesture = !page)) return false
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

        if (!screenComplete) return false
        val excluded = mutableListOf<BoxBounds>()
        for (field in avoid) {
            if (!field.refresh()) return false
            if (field.isVisibleToUser) excluded.add(field.box())
        }
        val size = service.settings.scrollSize()
        val swipe = ScrollPolicy.swipe(expected, screen, excluded, unit, down, page, size, slop) ?: return false
        val path = Path().apply {
            moveTo(swipe.x.toFloat(), swipe.fromY.toFloat())
            lineTo(swipe.x.toFloat(), swipe.toY.toFloat())
        }
        val holds = ScrollPolicy.holds(page, size)
        val stroke = GestureDescription.StrokeDescription(path, 0L, ScrollPolicy.duration(page, size), holds)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        val rest = if (holds) Rest(service, stroke, swipe) else null
        val area = BoxBounds(swipe.x, minOf(swipe.fromY, swipe.toY), swipe.x + 1, maxOf(swipe.fromY, swipe.toY) + 1)
        return validWindow(area) && fresh(gesture = true) && service.dispatchGesture(gesture, rest, null)
    }

    /** Keeps the finger almost still for a moment before lifting it. Android sends nothing for a finger that
     * does not move at all, and some lists then still roll on. Outlives this pass, so it holds no node. */
    private class Rest(
        private val service: AccessibilityService, private val stroke: GestureDescription.StrokeDescription,
        private val swipe: Swipe,
    ) : AccessibilityService.GestureResultCallback() {
        override fun onCompleted(done: GestureDescription?) {
            val end = swipe.toY.toFloat()
            val path = Path().apply {
                moveTo(swipe.x.toFloat(), end)
                lineTo(swipe.x.toFloat(), if (swipe.toY < swipe.fromY) end - 2 else end + 2)
            }
            runCatching {
                val still = stroke.continueStroke(path, 0L, ScrollPolicy.HOLD, false)
                service.dispatchGesture(GestureDescription.Builder().addStroke(still).build(), null, null)
            }.onFailure { Errors.record("scroll", it) }
        }
    }

    private fun candidate(control: Control, input: BoxBounds, refresh: Boolean = false): SendButton? {
        val node = control.node
        if ((refresh && !node.refresh()) || !key.owns(node) || !node.isVisibleToUser ||
            node.inputCandidate() || node.isPassword || !node.canClick()
        ) return null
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
                if (part.canClick()) {
                    for (action in part.actionList) {
                        if (action.id == AccessibilityNodeInfo.ACTION_CLICK && action.label != null)
                            match = match.merge(SendPolicy.evidence(null, action.label, null))
                    }
                }
            }
            group = group.parent
        }
        if (control.nested && match != SendMatch.STOP) return null
        // Beside another box it sends what is in there.
        if (match != SendMatch.STOP &&
            inputs.any { (it.isVisibleToUser || !it.box().valid) && SendPolicy.beside(box, it.box(), input) && !wraps(it) }
        ) return null
        return SendButton(box, !control.incomplete, true, node.isEnabled, match, node.viewIdResourceName)
    }

    /** What wraps the message box is no other box. Going by the place, a box half scrolled away behind
     * the message box would be wrapped too. */
    private fun wraps(other: AccessibilityNodeInfo) =
        generateSequence(placed?.first?.parent) { it.parent }.any { it == other }

    private fun nearby(input: BoxBounds): String {
        val nodes = buttons.asSequence().map { it.node }
            .filter { !it.inputCandidate() && !it.isPassword && it.isVisibleToUser && key.owns(it) }
            .map { it to it.box() }
            // Include disabled and oversized clickable containers in the report
            // even though the picker must not act on them.
            .filter { (_, box) -> SendPolicy.nearbyControl(input, box, unit) && box.clip(screen).valid }
            .sortedBy { (_, box) -> kotlin.math.abs(box.centerY - input.centerY) +
                kotlin.math.abs(box.right - input.right) }
            .map { (node, box) -> SendDiagnostics.control(
                node.className, node.viewIdResourceName, node.packageName, node.contentDescription, box, node.isEnabled,
            ) }
        return SendDiagnostics.nearby(nodes)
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
                SendPolicy.imeCandidate(input.field(), screen, advertised = true, actionLabel = it.label)
        }

    private fun AccessibilityNodeInfo.words() = if (isShowingHintText) "" else text?.toString().orEmpty()
    private fun draft(input: AccessibilityNodeInfo) = input.words().hashCode()

    /** What became of an accepted click or a tap. It only reads: a second click could send something else. */
    fun outcome(prior: SendAttempt): SendResult {
        val unseen = SendResult(SENT_UNSEEN)
        val fields = inputs.map { it.field() }
        val index = SendPolicy.sentBox(fields, prior.field) ?: return unseen
        val input = inputs[index]
        if (!input.refresh() || !key.owns(input) || !input.inputCandidate() || input.isPassword) return unseen
        if (!nonEmpty(input)) return SendResult(if (prior.tapped) "탭 후 입력칸 비움 확인" else "전송 후 입력칸 비움 확인")
        // The next message may already be there, or the app clears the box only after the answer starts.
        val bounds = fields[index].bounds
        val near = buttons.mapNotNull { candidate(it, bounds) }
        if (draft(input) != prior.draft || SendPolicy.generating(bounds, near, unit)) return unseen
        composer = bounds
        return skip(SendIssue.UNCONFIRMED).also { Errors.skipped(SendIssue.UNCONFIRMED) }
    }

    // Every invocation uses a fresh tree. Only geometry and classification survive the delay.
    fun send(previous: Field?, prior: SendAttempt?, sameSession: () -> Boolean): SendResult {
        while (true) {
            skipped = null
            val result = attempt(previous, prior, sameSession)
            // A skipped press has clicked nothing.
            val issue = skipped ?: return result
            if (prior == null && again()) continue
            Errors.skipped(issue)
            return result
        }
    }

    private fun attempt(previous: Field?, prior: SendAttempt?, sameSession: () -> Boolean): SendResult {
        if (foreignFocus || inputs.count { it.isFocused } > 1) return skip(SendIssue.INPUT)
        val fields = inputs.map { it.field() }
        val index = SendPolicy.input(fields, focusedIndex(), prior?.field ?: previous) ?: return skip(SendIssue.INPUT)
        val input = inputs[index]
        val field = fields[index]
        val seen = draftSeen ?: input.words() // From the start of the scan, for sameDraft below.
        draftSeen = seen
        if (!input.refresh() || !input.usable() || !input.inputCandidate() || input.isPassword ||
            !field.matches(input.field()) || otherTextFocus(input)
        ) return skip(SendIssue.INPUT)
        if (prior != null && !prior.field.matches(field) &&
            (prior.field.viewId == null || prior.field.viewId != field.viewId)
        ) return skip(SendIssue.CHANGED)
        val bounds = field.bounds
        composer = bounds
        val hasText = nonEmpty(input)
        if (!hasText && prior != null) return SendResult("전송 후 입력칸 비움 확인")
        if (!sameSession() || (prior != null && !prior.field.matches(field))) return skip(SendIssue.CHANGED)

        val candidates = buttons.mapNotNull { control -> candidate(control, bounds)?.let { control to it } }
        val observed = candidates.map { it.second }
        val count = "후보 ${observed.size}개" + if (complete) "" else " (일부 탐색)"
        if (SendPolicy.generating(bounds, observed, unit)) return skip(SendIssue.GENERATING, count)
        if (!hasText) return SendResult("입력칸 비어 있음", "$count · 선택 없음")
        if (prior != null && !prior.canTap) return skip(SendIssue.UNCONFIRMED, count)
        if (prior != null && draft(input) != prior.draft) return skip(SendIssue.CHANGED, count)

        // Only the initial press ranks candidates. A failed click may revalidate
        // its original target once, never pick a new control or switch to the IME.
        val choice = if (prior == null) {
            SendPolicy.pick(bounds, observed, unit, hasText, complete, containers[field],
                allowPosition = SendPolicy.composerField(field, screen))
        } else {
            prior.revalidate(field, observed, complete) ?: return skip(SendIssue.CHANGED, count)
        }
        val target: AccessibilityNodeInfo
        val picked: SendTarget
        if (choice != null) {
            val (control, button) = candidates[choice.index]
            target = control.node
            picked = SendTarget(choice.method, button.box, target.className?.toString() ?: "?",
                button.viewId, target.packageName?.toString())
            if (prior != null && !prior.canRetry(field, picked)) return skip(SendIssue.CHANGED, count)
        } else if (prior == null && SendPolicy.allowFallback(observed, complete) && imeSend(input)) {
            target = input
            picked = SendTarget(SendMatch.IME, bounds, input.className?.toString() ?: "?")
        } else {
            val eligible = observed.count { it.enabled && it.clickable && it.match != SendMatch.BLOCKED }
            return skip(if (eligible > 1) SendIssue.AMBIGUOUS else SendIssue.UNAVAILABLE, "$count · 선택 없음")
        }

        val search = "$count · ${picked.summary()}"
        val x = picked.box.left + picked.box.width / 2
        val y = picked.box.centerY
        val point = if (prior == null) null else BoxBounds(x, y, x + 1, y + 1)
        if (!validWindow(point)) return skip(SendIssue.CHANGED, search)
        if (choice != null) {
            val (control, button) = candidates[choice.index]
            val refreshed = candidate(control, bounds, refresh = true)
            if (refreshed?.match == SendMatch.STOP) return skip(SendIssue.GENERATING, count)
            if (refreshed != button) return skip(SendIssue.CHANGED, search)
        }
        if (otherTextFocus(input) || !input.refresh() || !input.usable() ||
            !input.inputCandidate() || input.isPassword || !field.matches(input.field()) || !current()
        ) return skip(SendIssue.CHANGED, search)
        if (!nonEmpty(input)) return SendResult(if (prior == null) "입력칸 비어 있음" else "입력칸 비움 확인", search)
        // The app may have opened another conversation in this very place.
        if (!SendPolicy.sameDraft(seen, input.words())) return skip(SendIssue.CHANGED, search)
        if (prior != null) {
            if (x !in 1 until screen.right - 1 || y !in 1 until screen.bottom - 1)
                return skip(SendIssue.CHANGED, search)
            val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
            val tap = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, GESTURE_WAIT, 60L)).build()
            if (!validWindow(point) || !sameSession()) return skip(SendIssue.CHANGED, search)
            clearWay()
            if (!service.dispatchGesture(tap, null, null)) return skip(SendIssue.REJECTED, search)
            return SendResult("클릭 미확인 · 탭 확인 중", search, prior.copy(tapped = true))
        }
        val draft = draft(input)
        val focused = input.isFocused
        val accepted = if (target === input) {
            if (Build.VERSION.SDK_INT < 30 || !imeSend(input)) return skip(SendIssue.CHANGED, search)
            target.performAction(AccessibilityAction.ACTION_IME_ENTER.id)
        } else target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        // This kind of click also moves the focus to the button, and the next letters would go there.
        // An open on-screen keyboard is on its way down now, and this would bring it back.
        // A box the app just opened, such as a login, keeps the focus. Older versions cannot tell so soon.
        val taken = accepted && focused && target !== input && keyboardHeld() && tookFocus(target, input)
        if (taken) input.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        return SendResult(if (accepted) "전송 확인 중" else "클릭 실패 · 입력칸 확인 중",
            search, SendAttempt(field, picked, accepted, draft = draft, refocused = taken))
    }

    /** A web page shows a moment late where the focus went, so only the button itself counts. */
    private fun tookFocus(button: AccessibilityNodeInfo, input: AccessibilityNodeInfo): Boolean {
        if (Build.VERSION.SDK_INT < 33) return false
        val end = SystemClock.uptimeMillis() + 200
        while (SystemClock.uptimeMillis() < end) {
            service.clearCache()
            if (otherTextFocus(input)) return false
            if (button.refresh() && button.isFocused) return true
            SystemClock.sleep(10)
        }
        return false
    }

    private fun skip(issue: SendIssue, search: String? = null): SendResult {
        skipped = issue
        val detail = composer?.let { nearby(it) }
        return SendResult(issue.reason, listOfNotNull(search, detail).joinToString("\n"), failed = true)
    }
}
