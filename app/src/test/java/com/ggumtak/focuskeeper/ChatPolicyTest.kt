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
    private val button = SendButton(BoxBounds(810, 1610, 890, 1690), true, true, true, SendMatch.LABEL)

    @Test fun partialScanAllowsOnlyNativePageActionsAndMovedTargetsAreRejected() {
        assertTrue(ScrollPolicy.validTarget(chat, chat, complete = false, gesture = false))
        assertFalse(ScrollPolicy.validTarget(chat, chat, complete = false, gesture = true))
        assertTrue(ScrollPolicy.validTarget(chat, chat, complete = true, gesture = true))
        assertFalse(ScrollPolicy.validTarget(chat, chat.copy(top = 20), complete = true, gesture = false))
    }

    @Test fun noBlindFallbackForSearchOrDisabledSendOrAnIncompleteTree() {
        val unknown = button.copy(match = SendMatch.NONE)
        val disabled = button.copy(enabled = false)
        assertFalse(SendPolicy.composerField(field.copy(viewId = "app:id/query_input"), screen))
        assertFalse(SendPolicy.composerField(field.copy(top = 30, bottom = 110), screen))
        assertTrue(SendPolicy.composerField(field, screen))
        assertNull(SendPolicy.pick(input, listOf(unknown), unit, true, allowPosition = false))
        assertEquals(SendMatch.LABEL, SendPolicy.pick(input, listOf(button), unit, true, allowPosition = false)?.method)
        assertNull(SendPolicy.pick(input, listOf(unknown, disabled), unit, true))
        assertFalse(SendPolicy.allowFallback(listOf(disabled), true))
        assertFalse(SendPolicy.allowFallback(emptyList(), false))
        assertTrue(SendPolicy.allowFallback(emptyList(), true))
    }

    @Test fun fallbackTapRequiresSameViewIdEvenWhenCoordinatesAndClassAreReused() {
        val target = SendTarget(SendMatch.LABEL, button.box, "View", "send")
        val attempt = SendAttempt(field, target, false)
        assertNull(attempt.revalidate(field, listOf(button.copy(viewId = "other")), true))
        assertFalse(attempt.canRetry(field, target.copy(viewId = null)))
        assertTrue(attempt.canRetry(field, target))
    }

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
        assertEquals(300, step.fromY - step.toY)
        assertTrue(step.fromY < input.top && step.toY > unit)
        val page = requireNotNull(ScrollPolicy.swipe(chat, screen, listOf(input), unit, false, true))
        assertTrue(page.toY - page.fromY > 600)
        assertTrue(page.fromY > chat.top && page.toY < chat.bottom)
        assertNull(ScrollPolicy.swipe(chat, screen, listOf(chat), unit, false, true))
        assertNull(ScrollPolicy.swipe(BoxBounds(0, 0, 40, 1000), screen, emptyList(), unit, true, false))
    }

    @Test fun theSettingScalesAStepButNotAPage() {
        fun swipe(size: Int, page: Boolean = false, box: BoxBounds = screen) =
            requireNotNull(ScrollPolicy.swipe(box, screen, listOf(input), unit, true, page, size))
        fun length(size: Int, page: Boolean = false) = swipe(size, page).run { fromY - toY }
        assertEquals(listOf(120, 300, 600), listOf(20, ScrollPolicy.DEFAULT_SIZE, 100).map { length(it) })
        assertEquals(length(100, page = true), length(20, page = true))
        assertEquals(listOf(129L, 190L, 255L), listOf(20, 50, 100).map { ScrollPolicy.duration(false, it) })
        assertEquals(300L, ScrollPolicy.duration(true, 20))
        // Speed^1.74, the rolling after the swipe, shrinks as much as the swipe itself.
        for (size in 20..100 step 10) {
            val speed = size / 100.0 * 255 / ScrollPolicy.duration(false, size)
            assertEquals(size / 100.0, Math.pow(speed, 1.736), 0.01)
        }
    }

    @Test fun aShortStepStopsBeforeItLetsGo() {
        fun length(size: Int, slop: Int) =
            requireNotNull(ScrollPolicy.swipe(screen, screen, listOf(input), unit, true, false, size, slop)).run { fromY - toY }
        assertEquals(5, ScrollPolicy.SIZES.first)
        assertEquals(listOf(true, true, true, false, false), listOf(5, 10, 15, 20, 100).map { ScrollPolicy.holds(false, it) })
        assertFalse(ScrollPolicy.holds(true, 5))
        // What the list moves is the swipe without its first bit, a quarter of what 20% moves with the rolling.
        assertEquals(listOf(52, 105, 157), listOf(5, 10, 15).map { length(it, 20) - 20 })
        // Together with the rest it ends before the next repeat of a held key.
        assertTrue(ScrollPolicy.duration(false, 5) + ScrollPolicy.HOLD < 340)
        // From 20% on nothing has changed.
        assertEquals(length(20, 0), length(20, 20))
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
        // Without the focus the keyboard went away and the box came down. Another one may look the same.
        val used = field.copy().apply { node = 7 }
        fun down(node: Int, id: String? = null, enabled: Boolean = true) =
            field.copy(viewId = id, top = 1700, bottom = 1780, enabled = enabled).also { it.node = node }
        assertEquals(1, SendPolicy.input(listOf(down(8), down(7)), null, used))
        assertNull(SendPolicy.input(listOf(down(8)), null, used))
        assertNull(SendPolicy.input(listOf(down(7, enabled = false)), null, used))
        assertNull(SendPolicy.input(listOf(down(8, "id")), null, used.copy(viewId = "id").apply { node = 7 }))
        assertEquals(0, SendPolicy.sentBox(listOf(down(7, enabled = false)), used))
        assertEquals(0, SendPolicy.sentBox(listOf(down(8)), used))
    }

    @Test fun onlyTheLastLettersOfADraftMayStillChange() {
        for ((seen, now) in listOf("abc" to "abc", "ab" to "abcd", "안녀" to "안녕", "ㅇ" to "안녕", "abcd" to "abc", "" to "", null to ""))
            assertTrue("$seen $now", SendPolicy.sameDraft(seen, now))
        for ((seen, now) in listOf("abc" to "other", "a" to "other", "" to "other", null to "o", "abc" to "", "abcdef" to "ab"))
            assertFalse("$seen $now", SendPolicy.sameDraft(seen, now))
    }

    private fun matches(id: String?, description: String?, label: String?) =
        SendPolicy.evidence(id, description, label) in setOf(SendMatch.ID, SendMatch.LABEL)

    @Test fun acceptsExactLabelsAndComposerIds() {
        for (label in listOf("보내기", "전송", "Send", "send", "Send message", "메시지 보내기")) {
            assertTrue(matches(null, label, null))
            assertTrue(matches(null, null, label))
        }
        for (id in listOf("send", "composer_send", "btn_send", "chat:id/sendButton", "direct_send_button_container",
            "com.instagram.android:id/row_thread_composer_button_send")) {
            assertTrue(id, matches(id, null, null))
        }
    }

    @Test fun rejectsDecoysAndConflictingEvidence() {
        for (id in listOf("attach", "mic", "emoji", "like", "send_like", "send_voice",
            "resend", "sender", "unsend", "emoji_send")) {
            assertFalse(id, matches(id, null, null))
        }
        assertFalse(matches("btn_send", "Like", null))
        assertFalse(matches("mic", "Send", null))
        assertFalse(matches(null, "Send a gift", null))
        assertFalse(matches(null, null, "전송 취소"))
    }

    @Test fun choosesNearestUsableSendAndRejectsTies() {
        val wrongRow = button.copy(box = BoxBounds(810, 1400, 890, 1480))
        val left = button.copy(box = BoxBounds(10, 1610, 90, 1690))
        val farther = button.copy(box = BoxBounds(900, 1610, 980, 1690))
        val rejected = listOf(button.copy(clickable = false), button.copy(enabled = false),
            button.copy(visible = false), button.copy(match = SendMatch.BLOCKED), wrongRow)
        assertNull(SendPolicy.pick(input, rejected, unit, true))
        assertEquals(2, SendPolicy.pick(input, listOf(left, farther, button) + rejected, unit, true)?.index)
        assertNull(SendPolicy.pick(input, listOf(button, button), unit, true))
    }

    @Test fun instagramComposerChildEvidenceAndUnlabelledPosition() {
        val dm = BoxBounds(180, 2121, 879, 2271)
        val right = button.copy(box = BoxBounds(884, 2120, 1064, 2270), match = SendMatch.NONE)
        val child = SendPolicy.evidence(null, null, "보내기")
        val parent = right.copy(match = right.match.merge(child))
        assertEquals(SendChoice(0, SendMatch.LABEL), SendPolicy.pick(dm, listOf(parent), 144, true))
        val id = right.copy(match = SendPolicy.evidence("row_thread_send_button_view", null, null))
        assertEquals(SendChoice(0, SendMatch.ID), SendPolicy.pick(dm, listOf(id), 144, true))
        assertEquals(SendChoice(0, SendMatch.POSITION), SendPolicy.pick(dm, listOf(right), 144, true))
        assertNull(SendPolicy.pick(dm, listOf(right), 144, false))
        assertNull(SendPolicy.pick(dm, listOf(parent), 144, false))
        assertNull(SendPolicy.pick(dm, listOf(right), 144, true, complete = false))
        assertNull(SendPolicy.pick(dm, listOf(right, right), 144, true))
        assertNull(SendPolicy.pick(dm, listOf(right.copy(box = BoxBounds(900, 1900, 1000, 2100))), 144, true))
    }

    @Test fun emptyRowIconsAreExcludedEvenWhenAParentLooksLikeSend() {
        val blocked = listOf("mic", "voice", "camera", "gallery", "like", "heart", "sticker",
            "음성", "카메라", "사진", "좋아요", "스티커", "send a voice message", "emoji", "attach")
        val icons = blocked.map { label ->
            val child = SendPolicy.evidence(null, label, null)
            assertEquals(SendMatch.BLOCKED, child)
            assertEquals(SendMatch.BLOCKED, SendPolicy.evidence("send_$label", null, null))
            button.copy(match = SendMatch.ID.merge(child))
        }
        assertNull(SendPolicy.pick(input, icons, unit, false))
        assertNull(SendPolicy.pick(input, icons, unit, true))
        assertEquals(SendChoice(icons.size, SendMatch.LABEL), SendPolicy.pick(input, icons + button, unit, true))
    }

    @Test fun chatGptClaudeAndGeminiStyleComposerLayouts() {
        val inside = button.copy(box = BoxBounds(704, 1610, 790, 1690))
        for (control in listOf(inside, button, inside.copy(box = BoxBounds(712, 1580, 790, 1650)))) {
            assertEquals(SendChoice(0, SendMatch.LABEL), SendPolicy.pick(input, listOf(control), unit, true))
        }
        assertNull(SendPolicy.pick(input, listOf(inside.copy(match = SendMatch.NONE)), unit, true))
    }

    @Test fun imeRequiresAnAdvertisedActionAndRejectsExplicitOtherActions() {
        assertTrue(SendPolicy.imeCandidate(field, screen, true, "Send"))
        assertTrue(SendPolicy.imeCandidate(field, screen, true, "전송"))
        assertTrue(SendPolicy.imeCandidate(field, screen, true, null))
        assertTrue(SendPolicy.imeCandidate(field, screen, true, ""))
        assertFalse(SendPolicy.imeCandidate(field, screen, false, "Send"))
        for (label in listOf("Search", "Next", "Done", "Enter"))
            assertFalse(SendPolicy.imeCandidate(field, screen, true, label))
        assertFalse(SendPolicy.imeCandidate(field.copy(viewId = "id/search_box"), screen, true, "Send"))
        assertFalse(SendPolicy.imeCandidate(field.copy(top = 50, bottom = 100), screen, true, "Send"))
    }

    @Test fun onlyOneFailedClickCanRetryItsOriginalControl() {
        val target = SendTarget(SendMatch.LABEL, button.box, "android.widget.Button")
        val first = SendAttempt(field, target, clickAccepted = false)
        val choice = SendChoice(0, SendMatch.LABEL)
        assertEquals(choice, first.revalidate(field, listOf(button), true))
        assertTrue(first.canRetry(field, target))
        assertFalse(first.canRetry(field.copy(left = 150), target))
        assertFalse(first.canRetry(field, target.copy(method = SendMatch.POSITION)))
        assertFalse(first.canRetry(field, target.copy(box = target.box.copy(right = 920))))
        assertNull(first.revalidate(field, listOf(button.copy(match = SendMatch.BLOCKED)), true))
        assertNull(first.revalidate(field, listOf(button, button.copy(match = SendMatch.STOP)), true))
        assertNull(first.copy(tapped = true).revalidate(field, listOf(button), true))
        assertFalse(first.copy(clickAccepted = true).canTap)
        assertFalse(first.copy(target = target.copy(method = SendMatch.IME)).canTap)
    }

    @Test fun hintsAndMissingOrEmptyTextNeverSend() {
        assertFalse(SendPolicy.hasContent(showingHint = true) { error("do not inspect hint text") })
        assertFalse(SendPolicy.hasContent(showingHint = false) { true })
        assertTrue(SendPolicy.hasContent(showingHint = false) { false })
    }
}
