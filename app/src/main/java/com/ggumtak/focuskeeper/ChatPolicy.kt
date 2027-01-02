package com.ggumtak.focuskeeper

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToLong

internal data class BoxBounds(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width get() = right - left
    val height get() = bottom - top
    val centerY get() = top + height / 2
    val valid get() = width > 0 && height > 0

    fun clip(other: BoxBounds) = BoxBounds(
        max(left, other.left), max(top, other.top), min(right, other.right), min(bottom, other.bottom),
    )
}

internal val Field.bounds get() = BoxBounds(left, top, right, bottom)
internal data class Swipe(val x: Int, val fromY: Int, val toY: Int)
internal data class ScrollTarget(
    val box: BoxBounds, val scrollable: Boolean, val visible: Boolean, val enabled: Boolean,
)

internal object ScrollPolicy {
    /** How far one step goes, in percent of the distance used up to 1.4.2. */
    val SIZES = 5..100
    const val DEFAULT_SIZE = 50

    /** Below this the swipe stops before it lets go, so the list does not roll on. How far it would
     * roll depends on the app, and a quick short swipe rolls further than it moves. */
    private const val ROLLS_FROM = 20
    const val HOLD = 120L
    fun holds(page: Boolean, size: Int) = !page && size < ROLLS_FROM

    fun pick(targets: List<ScrollTarget>, screen: BoxBounds, input: BoxBounds?): Int? {
        val boxes = targets.map { it.box.clip(screen) }
        return targets.indices.filter { i ->
            val t = targets[i]
            t.visible && t.enabled && t.scrollable && boxes[i].valid
        }.maxByOrNull { i ->
            val box = boxes[i]
            // Favor a list ending at the composer without promoting a tiny header carousel.
            val above = input != null && box.bottom <= input.centerY
            box.width.toLong() * box.height * (if (above) 3 else 2)
        }
    }

    // A native page action addresses the node itself. A swipe needs the entire
    // input exclusion list, and neither should use a target that has moved.
    fun validTarget(expected: BoxBounds, actual: BoxBounds, complete: Boolean, gesture: Boolean) =
        expected == actual && (complete || !gesture)

    fun swipe(
        container: BoxBounds, screen: BoxBounds, fields: List<BoxBounds>, edge: Int,
        down: Boolean, page: Boolean, size: Int = DEFAULT_SIZE, slop: Int = 0,
    ): Swipe? {
        val safe = container.clip(BoxBounds(
            screen.left + edge, screen.top + edge, screen.right - edge, screen.bottom - edge,
        ))
        if (!safe.valid) return null
        val x = safe.left + safe.width / 2
        var top = safe.top + edge / 3
        var bottom = safe.bottom - edge / 3
        for (field in fields) {
            if (x !in field.left..field.right || field.bottom <= top || field.top >= bottom) continue
            // Stay on the larger side of an overlapping input, including floating search fields.
            if (field.top - top >= bottom - field.bottom) bottom = field.top - edge / 3
            else top = field.bottom + edge / 3
        }
        val room = bottom - top
        if (room < 2 * edge) return null
        val step = min(screen.height / 3, room * 2 / 3) * size / 100
        val distance = when {
            page -> room * 9 / 10
            // Rolling adds about three quarters to a swipe, and the first bit of any swipe moves nothing.
            holds(page, size) -> min(step * 7 / 4 + slop, room * 9 / 10)
            else -> step
        }
        val start = top + (room - distance) / 2
        return if (down) Swipe(x, start + distance, start) else Swipe(x, start, start + distance)
    }

    // The list keeps rolling after the swipe, by about speed^1.74 on Android. A shorter swipe has to be
    // quicker too, or the rolling shrinks more than the swipe and half the size goes less than half as far.
    fun duration(page: Boolean, size: Int): Long =
        if (page) 300L else if (holds(page, size)) 120L else (255 * (size / 100.0).pow(0.424)).roundToLong()
}

internal enum class SendMatch(val label: String) {
    NONE("없음"), ID("ID"), LABEL("라벨"), POSITION("위치"), BLOCKED("제외"), STOP("응답 생성 중"), IME("입력기");

    fun merge(other: SendMatch): SendMatch = when {
        this == STOP || other == STOP -> STOP
        this == BLOCKED || other == BLOCKED -> BLOCKED
        this == ID || other == ID -> ID
        this == LABEL || other == LABEL -> LABEL
        else -> NONE
    }
}

internal data class SendButton(
    val box: BoxBounds, val clickable: Boolean, val visible: Boolean, val enabled: Boolean,
    val match: SendMatch, val viewId: String? = null,
)

internal data class SendChoice(val index: Int, val method: SendMatch)

internal data class SendTarget(
    val method: SendMatch, val box: BoxBounds, val type: String, val viewId: String? = null,
    val pkg: String? = null,
) {
    fun summary() = "${method.label} ${SendDiagnostics.className(type)} #${SendDiagnostics.idName(viewId, pkg)} [${box.left},${box.top}][${box.right},${box.bottom}]"
}

internal data class SendAttempt(
    val field: Field, val target: SendTarget, val clickAccepted: Boolean, val tapped: Boolean = false,
    /** Only tells an untouched draft from a later one. Never the text itself. */
    val draft: Int = 0,
    /** The button took the focus, and this app gave it back to the box at once. */
    val refocused: Boolean = false,
) {
    /** Something was pressed and may have been sent, so it is never pressed again. */
    val pressed get() = clickAccepted || tapped
    val canTap get() = !clickAccepted && !tapped && target.method != SendMatch.IME

    fun revalidate(current: Field, buttons: List<SendButton>, complete: Boolean): SendChoice? {
        if (!canTap || !field.matches(current) || buttons.any { it.match == SendMatch.STOP }) return null
        val positional = target.method == SendMatch.POSITION
        if (positional && (!complete || buttons.any { it.match == SendMatch.ID || it.match == SendMatch.LABEL }))
            return null
        val expected = if (positional) SendMatch.NONE else target.method
        val index = buttons.indices.singleOrNull { i ->
            val button = buttons[i]
            button.enabled && button.visible && button.clickable && button.box == target.box &&
                button.match == expected && button.viewId == target.viewId
        } ?: return null
        return SendChoice(index, target.method)
    }

    fun canRetry(current: Field, choice: SendTarget) = canTap && field.matches(current) && target == choice
}

internal object SendPolicy {
    inline fun hasContent(showingHint: Boolean, empty: () -> Boolean) = !showingHint && !empty()

    fun composerField(field: Field, screen: BoxBounds): Boolean {
        val id = field.viewId.orEmpty().substringAfterLast('/').lowercase()
        return field.bounds.centerY >= screen.centerY && "search" !in id && "query" !in id
    }

    fun allowFallback(buttons: List<SendButton>, complete: Boolean) = complete && buttons.none {
        it.visible && (it.match == SendMatch.ID || it.match == SendMatch.LABEL || it.match == SendMatch.STOP)
    }

    // ACTION_IME_ENTER is often advertised without a label. An explicit
    // unrelated action (Search, Next, etc.) must still be left alone.
    fun imeCandidate(field: Field, screen: BoxBounds, advertised: Boolean, actionLabel: CharSequence?): Boolean {
        val label = actionLabel?.toString()?.trim()?.lowercase().orEmpty()
        return advertised && composerField(field, screen) &&
            (label.isEmpty() || label in labels)
    }

    fun input(fields: List<Field>, focused: Int?, remembered: Field?): Int? {
        val usable = fields.indices.filter { i ->
            val f = fields[i]
            f.editable && f.enabled && f.visible && f.bounds.valid
        }
        if (focused != null) return focused.takeIf { it in usable }
        return find(fields, usable, remembered ?: return null)
    }

    /** Without the focus the keyboard leaves, and until the page is laid out again the box has no place. */
    fun settling(fields: List<Field>, focused: Int?, remembered: Field?): Int? {
        if (focused != null || remembered == null || input(fields, null, remembered) != null) return null
        return fields.indices.singleOrNull { i ->
            val f = fields[i]
            f.editable && f.enabled && (!f.visible || !f.bounds.valid) && f.node == remembered.node && f.resembles(remembered)
        }
    }

    /** The box a message was sent from, which may be disabled during the answer or made anew. */
    fun sentBox(fields: List<Field>, sent: Field): Int? {
        val shown = fields.indices.filter { fields[it].run { editable && visible && bounds.valid } }
        return find(fields, shown, sent) ?: shown.singleOrNull { fields[it].resembles(sent) }
    }

    // Losing the focus also takes away the keyboard, or its thin bar, and then the box comes down.
    // Another box may look the same or share the ID, and holds another draft.
    private fun find(fields: List<Field>, usable: List<Int>, box: Field): Int? =
        usable.singleOrNull { fields[it].matches(box) }
            ?: usable.singleOrNull { fields[it].run { node == box.node && resembles(box) && bottom >= box.bottom } }
            ?: box.viewId?.let { id -> usable.singleOrNull { fields[it].viewId == id } }?.takeIf { fields[it].node == box.node }

    /** Letters typed just before the press may still arrive, and the last syllable may still change.
     * Anything else is another draft. */
    fun sameDraft(seen: CharSequence?, now: CharSequence?): Boolean {
        val before = seen?.toString().orEmpty()
        val after = now?.toString().orEmpty()
        return before == after || before.isNotEmpty() && after.startsWith(before.dropLast(1)) &&
            after.length - before.length in -1..2
    }

    private val labels = setOf(
        "보내기", "전송", "메시지 보내기", "메시지 전송", "보내기 버튼", "전송 버튼", "프롬프트 전송",
        "제출", "프롬프트 보내기", "프롬프트 제출", "제출 버튼",
        "send", "send message", "send button", "send prompt", "submit", "submit prompt", "submit button",
    )
    private val stop = Regex("stop|cancel|abort|중지|취소|중단|정지|멈추")
    private val decoy = Regex(
        "(?<!dyna)mic|voice|audio|camera|gallery|photo|image_picker|like|heart|sticker|emoji|attach|reaction|" +
            "live|plus|more|menu|file_picker|upload|options|expand|gift|gif_button|record|delete|clear_text|" +
            "unsend|resend|sender|send_later|send_to|라이브|파일|추가|더보기|더 보기|메뉴|플러스|" +
            "음성|마이크|카메라|사진|갤러리|좋아요|하트|스티커|이모지|이모티콘|첨부|녹음|취소|중지|삭제|선물",
    )

    // Read labels only on the control and its non-editor descendants, never retain them.
    fun evidence(id: String?, description: CharSequence?, label: CharSequence?): SendMatch {
        val name = id.orEmpty().substringAfterLast('/').lowercase()
        val spoken = description?.toString()?.trim()?.lowercase().orEmpty()
        val printed = label?.toString()?.trim()?.lowercase().orEmpty()
        if (stop.containsMatchIn(name) || stop.containsMatchIn(spoken) || stop.containsMatchIn(printed))
            return SendMatch.STOP
        if (decoy.containsMatchIn(name) || decoy.containsMatchIn(spoken) || decoy.containsMatchIn(printed))
            return SendMatch.BLOCKED
        if ("send" in name || "submit" in name) return SendMatch.ID
        if (spoken in labels || printed in labels) return SendMatch.LABEL
        return SendMatch.NONE
    }

    /** A web page may place a box of the chat behind the message box, so the nearest one counts. */
    fun beside(button: BoxBounds, other: BoxBounds, input: BoxBounds): Boolean {
        // While the page moves a box may have its new top and its old bottom.
        val box = if (other.valid) other else other.copy(bottom = other.top + input.height)
        return button.centerY in box.top until box.bottom &&
            abs(box.centerY - button.centerY) < abs(input.centerY - button.centerY)
    }

    // Compose may place the action toolbar in a sibling subtree one row away.
    fun inBand(input: BoxBounds, box: BoxBounds, unit: Int): Boolean =
        box.bottom >= input.top - unit && box.top <= input.bottom + unit

    fun nearbyControl(input: BoxBounds, button: BoxBounds, unit: Int): Boolean {
        if (!input.valid || !button.valid || !inBand(input, button, unit)) return false
        val gap = max(input.left - button.right, button.left - input.right)
        return gap <= unit * 2
    }

    fun near(input: BoxBounds, button: BoxBounds, unit: Int): Boolean =
        nearbyControl(input, button, unit) && button.width <= unit * 3 && button.height <= unit * 2

    fun generating(input: BoxBounds, buttons: List<SendButton>, unit: Int) =
        buttons.any { it.visible && it.match == SendMatch.STOP && near(input, it.box, unit) }

    // Use a compact composer ancestor when exposed. Flattened Gemini trees
    // can instead expose the editor and toolbar as separate window children.
    fun composerArea(input: BoxBounds, ancestors: List<BoxBounds>, screen: BoxBounds, unit: Int): BoxBounds {
        val area = ancestors.lastOrNull { box ->
            box.left <= input.left && box.right >= input.right && box.top <= input.top &&
                box.bottom >= input.bottom && box.height <= input.height + 3 * unit &&
                box.height >= input.height + unit / 2 && box.width >= screen.width / 2
        }
        return area?.clip(screen) ?: BoxBounds(
            screen.left, input.top - unit, screen.right, input.bottom + unit,
        ).clip(screen)
    }

    private fun corner(input: BoxBounds, box: BoxBounds, container: BoxBounds, unit: Int): Boolean {
        val x = box.left + box.width / 2
        return x >= input.left + input.width * 2 / 3 && x in (container.right - unit)..container.right &&
            box.centerY in (container.bottom - unit)..container.bottom
    }

    private fun positional(
        input: BoxBounds, box: BoxBounds, unit: Int, container: BoxBounds?,
    ): Boolean {
        val across = box.left + box.width / 2 >= input.right
        // The editor's nearest ancestor may not contain the sibling toolbar.
        // Gemini's extra row is bounded by near(), not by that ancestor.
        if (across) return container != null || (box.top < input.bottom && box.bottom > input.top)
        return container != null && corner(input, box, container, unit)
    }

    fun pick(
        input: BoxBounds, buttons: List<SendButton>, unit: Int, hasText: Boolean, complete: Boolean = true,
        container: BoxBounds? = null, allowPosition: Boolean = true,
    ): SendChoice? {
        if (!hasText || generating(input, buttons, unit)) return null
        val usable = buttons.indices.filter { i ->
            val b = buttons[i]
            b.clickable && b.visible && b.enabled && b.match != SendMatch.BLOCKED && near(input, b.box, unit)
        }
        val known = usable.filter { buttons[it].match == SendMatch.ID || buttons[it].match == SendMatch.LABEL }
        if (known.isEmpty()) {
            if (!allowPosition || !allowFallback(buttons, complete)) return null
            val right = usable.filter { positional(input, buttons[it].box, unit, container) }
            val index = right.singleOrNull() ?: container?.let { area ->
                right.singleOrNull { corner(input, buttons[it].box, area, unit) }
                    ?: right.singleOrNull {
                        val box = buttons[it].box
                        box.left + box.width / 2 in (area.right - unit)..area.right
                    }
            } ?: return null
            return SendChoice(index, SendMatch.POSITION)
        }
        val scores = known.associateWith { i ->
            val box = buttons[i].box
            val gap = max(0, max(input.left - box.right, box.left - input.right))
            gap + abs(box.centerY - input.centerY) + if (box.right <= input.left) unit else 0
        }
        val best = scores.values.minOrNull() ?: return null
        val index = known.singleOrNull { scores[it] == best } ?: return null
        return SendChoice(index, buttons[index].match)
    }
}
