package com.ggumtak.focuskeeper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ShortcutHistoryTest {
    private val history = ShortcutHistory()
    private val ctrl = CtrlTracker().modifiers(1, 0x1000)
    private val instagram = "com.instagram.android"

    private fun record(pkg: String, time: Long, down: Boolean = true, enabled: Boolean = true) =
        history.record(pkg, enabled, ShortcutKey.ENTER, ctrl, down, false, "처리 대기", time)

    @Test fun lastTwelvePerAppAndLauncherCannotOverwriteSend() {
        for (i in 1L..16L) record(instagram, i)
        val ticket = record(instagram, 17)
        record(instagram, 18, down = false)
        for (i in 19L..34L) record(GOOGLE_HOST, i)
        record("launcher", 35, enabled = false)
        record("settings", 36, enabled = false)
        history.update(ticket, "클릭 실패", "후보 1개")
        val rows = history.snapshot()
        assertEquals(25, rows.size)
        assertEquals((18L downTo 7L).toList(), rows.filter { it.pkg == instagram }.map { it.time })
        assertEquals("클릭 실패", rows.single { it.id == ticket?.id }.outcome)
        assertEquals("후보 1개", rows.single { it.id == ticket?.id }.search)
        history.retain(setOf(GEMINI))
        assertFalse(history.snapshot().any { it.pkg == instagram })
    }

    @Test fun scrollingDoesNotEvictTheMostRecentFailedSends() {
        for (i in 1L..6L) {
            history.update(record(GOOGLE_HOST, i), "실패", "후보 $i", failedSend = true)
        }
        repeat(30) {
            history.record(GOOGLE_HOST, true, ShortcutKey.DOWN, ctrl, true, false, "스크롤")
        }
        assertEquals(12, history.snapshot().size)
        assertTrue(history.snapshot().all { it.outcome == "스크롤" })
        assertEquals(listOf(6L, 5L, 4L, 3L), history.failedSends().map { it.time })
        assertEquals("후보 6", history.failedSends().first().search)
        history.retain(setOf(instagram))
        assertTrue(history.failedSends().isEmpty())
    }

    @Test fun aLateResultSurvivesEvictionBeforeVerificationFinishes() {
        val ticket = record(GOOGLE_HOST, 0L)
        repeat(20) {
            history.record(GOOGLE_HOST, true, ShortcutKey.UP, ctrl, true, true, "스크롤")
        }
        history.update(ticket, "실패", "주변 버튼 없음", failedSend = true)
        assertEquals("주변 버튼 없음", history.failedSends().single().search)
        history.update(ticket, "확인")
        assertTrue(history.failedSends().isEmpty())
    }

    @Test fun ignoresUnmodifiedAndUnrelatedKeys() {
        assertNull(history.record(instagram, true, ShortcutKey.OTHER, ctrl, true, false, ""))
        assertNull(history.record(instagram, true, ShortcutKey.ENTER, ctrl.copy(ctrl = false), true, false, ""))
        assertTrue(history.snapshot().isEmpty())
    }

    @Test fun restartHintRequiresAnActiveRequest() {
        assertFalse(KeyDelivery().needsRestart)
        assertTrue(KeyDelivery(true, false, true, true).needsRestart)
        assertTrue(KeyDelivery(true, true, false, true).needsRestart)
        assertTrue(KeyDelivery(true, true, true, false).needsRestart)
        assertFalse(KeyDelivery(true, true, true, true).needsRestart)
    }
}
