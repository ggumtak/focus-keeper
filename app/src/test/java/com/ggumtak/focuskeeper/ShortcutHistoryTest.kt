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

    @Test fun lastFivePerAppAndLauncherCannotOverwriteSend() {
        for (i in 1L..8L) record(instagram, i)
        val ticket = record(instagram, 9)
        record(instagram, 10, down = false)
        for (i in 11L..17L) record(GOOGLE_HOST, i)
        record("launcher", 18, enabled = false)
        record("settings", 19, enabled = false)
        history.update(ticket, "클릭 실패", "후보 1개")
        val rows = history.snapshot()
        assertEquals(11, rows.size)
        assertEquals(listOf(10L, 9L, 8L, 7L, 6L), rows.filter { it.pkg == instagram }.map { it.time })
        assertEquals("클릭 실패", rows.single { it.id == ticket }.outcome)
        assertEquals("후보 1개", rows.single { it.id == ticket }.search)
        history.retain(setOf(GEMINI))
        assertFalse(history.snapshot().any { it.pkg == instagram })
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
