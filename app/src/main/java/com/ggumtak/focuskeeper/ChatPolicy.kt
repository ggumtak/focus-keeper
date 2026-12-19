package com.ggumtak.focuskeeper

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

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

    fun swipe(
        container: BoxBounds, screen: BoxBounds, fields: List<BoxBounds>, edge: Int,
        down: Boolean, page: Boolean,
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
        val distance = if (page) room * 9 / 10 else min(screen.height / 3, room * 2 / 3)
        val start = top + (room - distance) / 2
        return if (down) Swipe(x, start + distance, start) else Swipe(x, start, start + distance)
    }
}

internal enum class SendMatch(val label: String) {
    NONE("없음"), ID("ID"), LABEL("라벨"), POSITION("위치"), BLOCKED("제외"), IME("입력기");

    fun merge(other: SendMatch): SendMatch = when {
        this == BLOCKED || other == BLOCKED -> BLOCKED
        this == ID || other == ID -> ID
        this == LABEL || other == LABEL -> LABEL
        else -> NONE
    }
}

internal data class SendButton(
    val box: BoxBounds, val clickable: Boolean, val visible: Boolean, val enabled: Boolean,
    val match: SendMatch,
)

internal data class SendChoice(val index: Int, val method: SendMatch)

internal data class SendTarget(val method: SendMatch, val box: BoxBounds, val type: String) {
    fun summary() = "${method.label} $type [${box.left},${box.top}][${box.right},${box.bottom}]"
}

internal data class SendAttempt(
    val field: Field, val target: SendTarget, val clickAccepted: Boolean, val tapped: Boolean = false,
) {
    val canTap get() = !tapped && target.method != SendMatch.IME
    fun canRetry(current: Field, choice: SendTarget) = canTap && field.matches(current) && target == choice
}

internal object SendPolicy {
    inline fun hasContent(showingHint: Boolean, empty: () -> Boolean) = !showingHint && !empty()

    fun imeCandidate(field: Field, screen: BoxBounds, actionLabel: CharSequence?): Boolean {
        val id = field.viewId.orEmpty().substringAfterLast('/').lowercase()
        return field.bounds.centerY >= screen.centerY && "search" !in id && "query" !in id &&
            actionLabel?.toString()?.trim()?.lowercase().orEmpty() in labels
    }

    fun input(fields: List<Field>, focused: Int?, remembered: Field?): Int? {
        val usable = fields.indices.filter { i ->
            val f = fields[i]
            f.editable && f.enabled && f.visible && f.bounds.valid
        }
        if (focused != null) return focused.takeIf { it in usable }
        remembered ?: return null
        return usable.singleOrNull { fields[it].matches(remembered) }
            ?: remembered.viewId?.let { id -> usable.singleOrNull { fields[it].viewId == id } }
    }

    private val labels = setOf(
        "보내기", "전송", "메시지 보내기", "메시지 전송", "보내기 버튼", "전송 버튼", "프롬프트 전송",
        "send", "send message", "send button", "send prompt",
    )
    private val decoy = Regex(
        "mic|voice|audio|camera|gallery|photo|image_picker|like|heart|sticker|emoji|attach|reaction|" +
            "gift|gif_button|record|cancel|stop|delete|clear_text|unsend|resend|sender|send_later|send_to|" +
            "음성|마이크|카메라|사진|갤러리|좋아요|하트|스티커|이모지|이모티콘|첨부|녹음|취소|중지|삭제|선물",
    )

    // Read labels only on the control and its non-editor descendants, never retain them.
    fun evidence(id: String?, description: CharSequence?, label: CharSequence?): SendMatch {
        val name = id.orEmpty().substringAfterLast('/').lowercase()
        val spoken = description?.toString()?.trim()?.lowercase().orEmpty()
        val printed = label?.toString()?.trim()?.lowercase().orEmpty()
        if (decoy.containsMatchIn(name) || decoy.containsMatchIn(spoken) || decoy.containsMatchIn(printed))
            return SendMatch.BLOCKED
        if ("send" in name) return SendMatch.ID
        if (spoken in labels || printed in labels) return SendMatch.LABEL
        return SendMatch.NONE
    }

    fun near(input: BoxBounds, button: BoxBounds, unit: Int): Boolean {
        if (!input.valid || !button.valid || button.width > unit * 3 || button.height > unit * 2) return false
        val gap = max(input.left - button.right, button.left - input.right)
        return gap <= unit * 2 && button.top < input.bottom && button.bottom > input.top
    }

    fun toRight(input: BoxBounds, box: BoxBounds) = box.left + box.width / 2 >= input.right

    fun pick(
        input: BoxBounds, buttons: List<SendButton>, unit: Int, hasText: Boolean, complete: Boolean = true,
    ): SendChoice? {
        if (!hasText) return null
        val usable = buttons.indices.filter { i ->
            val b = buttons[i]
            b.clickable && b.visible && b.enabled && b.match != SendMatch.BLOCKED && near(input, b.box, unit)
        }
        val known = usable.filter { buttons[it].match == SendMatch.ID || buttons[it].match == SendMatch.LABEL }
        if (known.isEmpty()) {
            if (!complete) return null
            val index = usable.singleOrNull { toRight(input, buttons[it].box) } ?: return null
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
