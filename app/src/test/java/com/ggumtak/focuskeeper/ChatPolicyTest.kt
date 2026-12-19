package com.ggumtak.focuskeeper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatPolicyTest {
    private val screen = BoxBounds(0, 0, 1000, 1800)
    private val chat = BoxBounds(20, 100, 980, 1600)
    private val field = Field(null, 100, 1610, 800, 1690)
    private val input = field.bounds
    private val unit = 80
    private val button = SendButton(BoxBounds(810, 1610, 890, 1690), true, true, true, true)

    @Test fun prefersLargeVisibleChatAboveComposer() {
        val list = ScrollTarget(chat, true, true, true)
        val parent = list.copy(box = screen)
        val header = list.copy(box = BoxBounds(0, 0, 1000, 90))
        val targets = listOf(parent, header, list)
        assertEquals(2, ScrollPolicy.pick(targets, screen, input))
        assertEquals(0, ScrollPolicy.pick(targets, screen, null))
        assertEquals(0, ScrollPolicy.pick(listOf(parent, header), screen, input))
        assertNull(ScrollPolicy.pick(listOf(
            list.copy(scrollable = false), list.copy(enabled = false), list.copy(visible = false),
            list.copy(box = BoxBounds(1010, 0, 1200, 1000)),
        ), screen, input))
    }

    @Test fun swipeRespectsEdgesDirectionDistanceAndInput() {
        val step = requireNotNull(ScrollPolicy.swipe(screen, screen, listOf(input), unit, true, false))
        assertEquals(500, step.x)
        assertEquals(600, step.fromY - step.toY)
        assertTrue(step.fromY < input.top && step.toY > unit)
        val page = requireNotNull(ScrollPolicy.swipe(chat, screen, listOf(input), unit, false, true))
        assertTrue(page.toY - page.fromY > 600)
        assertTrue(page.fromY > chat.top && page.toY < chat.bottom)
        assertNull(ScrollPolicy.swipe(chat, screen, listOf(chat), unit, false, true))
        assertNull(ScrollPolicy.swipe(BoxBounds(0, 0, 40, 1000), screen, emptyList(), unit, true, false))
    }

    @Test fun neverGuessesAnUnrememberedInput() {
        val other = Field("other", 0, 0, 100, 60)
        val fields = listOf(field, other)
        assertEquals(1, SendPolicy.input(fields, 1, field))
        assertEquals(0, SendPolicy.input(fields, null, field.copy()))
        assertEquals(1, SendPolicy.input(fields, null, other.copy(top = 10)))
        assertNull(SendPolicy.input(fields, null, null))
        assertNull(SendPolicy.input(fields, null, field.copy(left = 150)))
        assertNull(SendPolicy.input(listOf(field, field), null, field))
        assertNull(SendPolicy.input(listOf(field.copy(enabled = false), other), 0, other))
    }

    @Test fun acceptsExactLabelsAndComposerIds() {
        for (label in listOf("보내기", "전송", "Send", "send", "Send message", "메시지 보내기")) {
            assertTrue(SendPolicy.matches(null, label, null))
            assertTrue(SendPolicy.matches(null, null, label))
        }
        for (id in listOf("send", "composer_send", "btn_send", "chat:id/sendButton",
            "com.instagram.android:id/row_thread_composer_button_send")) {
            assertTrue(id, SendPolicy.matches(id, null, null))
        }
    }

    @Test fun rejectsDecoysAndConflictingEvidence() {
        for (id in listOf("attach", "mic", "emoji", "like", "send_like", "send_voice",
            "resend", "sender", "unsend", "emoji_send")) {
            assertFalse(id, SendPolicy.matches(id, null, null))
        }
        assertFalse(SendPolicy.matches("btn_send", "Like", null))
        assertFalse(SendPolicy.matches("mic", "Send", null))
        assertFalse(SendPolicy.matches(null, "Send a gift", null))
        assertFalse(SendPolicy.matches(null, null, "전송 취소"))
    }

    @Test fun choosesNearestUsableSendAndRejectsTies() {
        val wrongRow = button.copy(box = BoxBounds(810, 1400, 890, 1480))
        val left = button.copy(box = BoxBounds(10, 1610, 90, 1690))
        val farther = button.copy(box = BoxBounds(900, 1610, 980, 1690))
        val rejected = listOf(button.copy(clickable = false), button.copy(enabled = false),
            button.copy(visible = false), button.copy(matches = false), wrongRow)
        assertNull(SendPolicy.pick(input, rejected, unit))
        assertEquals(2, SendPolicy.pick(input, listOf(left, farther, button) + rejected, unit))
        assertNull(SendPolicy.pick(input, listOf(button, button), unit))
    }

    @Test fun imeFallbackAvoidsSearchAndTopFields() {
        assertTrue(SendPolicy.imeCandidate(field, screen))
        assertFalse(SendPolicy.imeCandidate(field.copy(viewId = "id/search_box"), screen))
        assertFalse(SendPolicy.imeCandidate(field.copy(top = 50, bottom = 100), screen))
    }

    @Test fun hintsAndMissingOrEmptyTextNeverSend() {
        assertFalse(SendPolicy.hasContent(showingHint = true) { error("do not inspect hint text") })
        assertFalse(SendPolicy.hasContent(showingHint = false) { true })
        assertTrue(SendPolicy.hasContent(showingHint = false) { false })
    }
}
