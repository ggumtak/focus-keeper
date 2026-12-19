package com.ggumtak.focuskeeper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ServicePolicyTest {
    @Test fun noSubscriptionsUntilEligibleAndReconnectRearmsThem() {
        assertFalse(ServicePolicy.listening(false, true, true, true))
        assertFalse(ServicePolicy.listening(true, false, false, true))
        assertFalse(ServicePolicy.listening(true, true, true, false))
        assertTrue(ServicePolicy.listening(true, true, true, true))
        assertTrue(ServicePolicy.listening(true, true, false, false))
    }

    @Test fun aLateSendCheckCannotOutliveDisconnectOrNewTyping() {
        assertTrue(ServicePolicy.commandCurrent(true, true, false, true))
        assertTrue(ServicePolicy.commandCurrent(true, false, true, true))
        assertFalse(ServicePolicy.commandCurrent(true, false, false, true))
        assertFalse(ServicePolicy.commandCurrent(false, true, true, true))
        assertFalse(ServicePolicy.commandCurrent(true, true, true, false))
    }

    @Test fun compareAllRequiredBitsIncludingUnwantedKeyFilter() {
        fun issue(caps: Int = 7, flags: Int = 7, keys: Boolean = true, applied: Boolean = true) =
            ServicePolicy.accessIssue(caps, 7, flags, 3, 4, keys, applied)
        assertNull(issue(15, 15))
        assertNull(issue(flags = 3, keys = false))
        for (bit in listOf(1, 2, 4)) {
            assertNotNull(issue(caps = 7 xor bit))
            assertNotNull(issue(flags = 7 xor bit))
        }
        assertNotNull(issue(keys = false))
        assertNotNull(issue(applied = false))
    }

    @Test fun explainTheActualBlockerBeforeSuggestingShortcutTroubleshooting() {
        fun status(connected: Boolean = true, master: Boolean = true, count: Int = 1,
            keyboard: Boolean = true, issue: String? = null, stopped: Boolean = false) =
            ServicePolicy.status(true, connected, master, count, true, keyboard, issue,
                KeyDelivery(true, true, true, false), DeviceLimits(afterStop = stopped))
        assertTrue("연결 대기" in status(connected = false))
        assertTrue("강제 종료" in status(connected = false, stopped = true))
        assertTrue("껐다 켜" in status(issue = "권한 불일치"))
        assertTrue("전체 스위치" in status(master = false))
        assertTrue("선택" in status(count = 0))
        assertTrue("키보드 연결" in status(keyboard = false))
        assertTrue("키 입력" in status())
        assertTrue("사용을 허용" in ServicePolicy.status(false, false, true, 1, true,
            true, null, KeyDelivery(), DeviceLimits()))
    }

    @Test fun copyKeepsHeaderAndWholeLinesUnderBudget() {
        assertEquals("상태\n최근", compactReport("상태", "최근"))
        val result = compactReport("상태", "최근\n" + "x".repeat(5000))
        assertTrue(result.startsWith("상태\n최근\n…"))
        assertTrue(result.length <= 3200)
        assertFalse("x" in result)
    }
}
