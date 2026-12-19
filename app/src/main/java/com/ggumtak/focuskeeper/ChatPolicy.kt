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

internal data class SendButton(
    val box: BoxBounds, val clickable: Boolean, val visible: Boolean, val enabled: Boolean,
    val matches: Boolean,
)

internal object SendPolicy {
    inline fun hasContent(showingHint: Boolean, empty: () -> Boolean) = !showingHint && !empty()

    // An IME action can also mean "search" or "next". Require a bottom composer.
    fun imeCandidate(field: Field, screen: BoxBounds): Boolean {
        val id = field.viewId.orEmpty().substringAfterLast('/').lowercase()
        return field.bounds.centerY >= screen.centerY && "search" !in id && "query" !in id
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

    private val labels = setOf("보내기", "전송", "메시지 보내기", "메시지 전송", "send", "send message")
    private val sendId = Regex("""(?:^|_)send(?:_message)?(?:_button|_btn|_icon|_view)?$""")
    private val decoy = Regex("""(?:^|_)(?:attach\w*|mic\w*|emoji|like|voice|audio|photo|gift|camera|sticker|reaction)(?:_|$)""")

    // Called only for a nearby, non-editable button. No labels leave this function.
    fun matches(id: String?, description: CharSequence?, label: CharSequence?): Boolean {
        val name = id.orEmpty().substringAfterLast('/').replace(Regex("([a-z])([A-Z])"), "$1_$2").lowercase()
        if (decoy.containsMatchIn(name)) return false
        val spoken = description?.toString()?.trim()?.lowercase().orEmpty()
        val printed = label?.toString()?.trim()?.lowercase().orEmpty()
        if (spoken.isNotEmpty() || printed.isNotEmpty()) {
            return (spoken.isEmpty() || spoken in labels) && (printed.isEmpty() || printed in labels)
        }
        return sendId.containsMatchIn(name)
    }

    fun near(input: BoxBounds, button: BoxBounds, unit: Int): Boolean {
        if (!input.valid || !button.valid || button.width > unit * 3 || button.height > unit * 2) return false
        val horizontalGap = max(input.left - button.right, button.left - input.right)
        return horizontalGap <= unit * 2 &&
            button.centerY in (input.top - unit / 3)..(input.bottom + unit / 3)
    }

    // A tied result is ambiguous. The caller distinguishes it from no candidates.
    fun pick(input: BoxBounds, buttons: List<SendButton>, unit: Int): Int? {
        val scores = buttons.indices.filter { i ->
            val b = buttons[i]
            b.clickable && b.visible && b.enabled && b.matches && near(input, b.box, unit)
        }.associateWith { i ->
            val box = buttons[i].box
            val gap = max(0, max(input.left - box.right, box.left - input.right))
            val leftPenalty = if (box.right <= input.left) unit else 0
            gap + abs(box.centerY - input.centerY) + leftPenalty
        }
        val best = scores.values.minOrNull() ?: return null
        return scores.keys.singleOrNull { scores[it] == best }
    }
}
