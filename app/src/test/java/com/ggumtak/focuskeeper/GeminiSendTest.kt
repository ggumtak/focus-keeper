package com.ggumtak.focuskeeper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GeminiSendTest {
    private val screen = BoxBounds(0, 0, 1080, 2400)
    private val editor = BoxBounds(288, 2115, 816, 2235)
    private val toolbar = BoxBounds(24, 2070, 1056, 2380)
    private val unit = 144
    private val area = SendPolicy.composerArea(editor, listOf(screen, toolbar, editor), screen, unit)
    private val attach = SendButton(BoxBounds(36, 2110, 160, 2238), true, true, true,
        SendPolicy.evidence("composer_plus", "파일 추가", null))
    private val mic = attach.copy(box = BoxBounds(818, 2120, 925, 2230),
        match = SendPolicy.evidence(null, "마이크", null))
    private val sibling = BoxBounds(926, 2250, 1040, 2370)
    private val send = SendButton(sibling, true, true, true, SendMatch.NONE)

    private fun choose(buttons: List<SendButton>, text: Boolean = true) =
        SendPolicy.pick(editor, buttons, unit, text, container = area)

    @Test fun differentToolbarParentIsInRangeEvenWithoutVerticalOverlap() {
        assertEquals(toolbar, area)
        assertTrue(SendPolicy.inBand(editor, sibling, unit))
        assertTrue(SendPolicy.inBand(editor, BoxBounds(825, 1980, 950, 2100), unit))
        assertFalse(SendPolicy.inBand(editor, BoxBounds(825, 1700, 950, 1860), unit))
        val empty = listOf(attach, mic)
        assertNull(choose(empty, false))
        assertNull(choose(empty))
        assertNull(choose(empty + send, false))
        assertEquals(SendChoice(2, SendMatch.POSITION), choose(empty + send))
        val flattened = SendPolicy.composerArea(editor, listOf(screen), screen, unit)
        assertEquals(SendChoice(2, SendMatch.POSITION),
            SendPolicy.pick(editor, empty + send, unit, true, container = flattened))
    }

    @Test fun explicitSubmitOrSendOutranksAnAnonymousRightSideButton() {
        val anonymous = mic.copy(match = SendMatch.NONE)
        for (label in listOf("보내기", "메시지 보내기", "제출", "전송", "프롬프트 보내기",
            "Send", "Send message", "Submit", "SUBMIT")) {
            val explicit = send.copy(match = SendMatch.NONE.merge(SendPolicy.evidence(null, label, null)))
            assertEquals(label, SendChoice(2, SendMatch.LABEL), choose(listOf(attach, anonymous, explicit)))
        }
        assertEquals(SendMatch.ID, SendPolicy.evidence("dynamic_submit_button", null, null))
        val id = SendPolicy.evidence("com.google.android.googlequicksearchbox:id/submit_prompt", null, null)
        assertEquals(SendChoice(1, SendMatch.ID), choose(listOf(anonymous, send.copy(match = id))))
        assertEquals(SendChoice(1, SendMatch.POSITION), choose(listOf(anonymous, send)))
        assertNull(choose(listOf(send, send)))
    }

    @Test fun aSingleRightEdgeControlCanWinAmongAnonymousButtons() {
        val inner = mic.copy(match = SendMatch.NONE)
        val outer = send.copy(box = BoxBounds(940, 2110, 1050, 2230))
        assertEquals(SendChoice(1, SendMatch.POSITION), choose(listOf(inner, outer)))
        assertNull(choose(listOf(outer, outer)))
        assertTrue(SendPolicy.nearbyControl(editor, toolbar, unit))
        assertFalse(SendPolicy.near(editor, toolbar, unit))
    }

    @Test fun onlyARealLowerCornerCanQualifyInsideTheEditorWidth() {
        val narrow = BoxBounds(180, 2100, 840, 2380)
        val lower = send.copy(box = BoxBounds(690, 2250, 810, 2370))
        assertEquals(SendChoice(0, SendMatch.POSITION),
            SendPolicy.pick(editor, listOf(lower), unit, true, container = narrow))
        assertNull(choose(listOf(lower)))
    }

    @Test fun stopVetoesTheWholeComposerEvenWithStaleSendEvidence() {
        for (word in listOf("Stop", "Stop generating", "Cancel", "응답 생성 중지", "취소", "생성 중단")) {
            val stop = SendPolicy.evidence("submit", word, null)
            assertEquals(SendMatch.STOP, SendMatch.ID.merge(stop))
            val row = listOf(attach, mic, send.copy(match = stop), send.copy(match = SendMatch.ID))
            assertTrue(SendPolicy.generating(editor, row, unit))
            assertNull(choose(row))
        }
    }

    @Test fun neverPicksComposerUtilities() {
        for (word in listOf("mic", "voice", "live", "camera", "gallery", "attach", "plus", "more",
            "menu", "음성", "마이크", "라이브", "카메라", "사진", "파일", "추가", "더보기")) {
            val match = SendPolicy.evidence("submit", word, null)
            assertEquals(word, SendMatch.BLOCKED, match)
            assertNull(choose(listOf(send.copy(match = match))))
        }
        assertNull(choose(listOf(send.copy(enabled = false))))
    }
}
