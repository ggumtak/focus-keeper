package com.ggumtak.focuskeeper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FocusCycleTest {
    private val window = WindowKey("chat", 10)
    private val input = Field(null, 0, 300, 400, 350)
    private val cycle = FocusCycle()

    @Test fun waitsAfterLastEventAndDebouncesFallback() {
        cycle.event(window, Change.WINDOW, 0)
        cycle.event(window, Change.CONTENT, 320)
        assertFalse(cycle.ready(719))
        assertEquals(Action.FOCUS, cycle.takeAction(input, 720))
        cycle.event(window, Change.FOCUS, 980)
        assertNull(cycle.takeAction(input, 1379))
        assertEquals(Action.CLICK, cycle.takeAction(input, 1380))
    }

    @Test fun retriesHaveBackoffAndStopEvenWithFeedback() {
        cycle.event(window, Change.CONTENT, 0)
        assertEquals(Action.FOCUS, cycle.takeAction(input, 400))
        assertEquals(Action.CLICK, cycle.takeAction(input, 800))
        cycle.event(window, Change.CONTENT, 810)
        assertFalse(cycle.ready(1399))
        assertEquals(Action.FOCUS, cycle.takeAction(input, 1400))
        assertEquals(Action.CLICK, cycle.takeAction(input, 1800))
        assertFalse(cycle.ready(2999))
        assertEquals(Action.FOCUS, cycle.takeAction(input, 3000))
        assertEquals(Action.CLICK, cycle.takeAction(input, 3400))
        assertNull(cycle.due)
        for (time in 3500L..12000L step 500) {
            cycle.event(window, Change.CONTENT, time)
            assertNull(cycle.due)
        }
        cycle.event(window, Change.FOCUS, 15000)
        assertNull(cycle.due)
        cycle.event(window, Change.CONTENT, 15010)
        assertEquals(Action.FOCUS, cycle.takeAction(input, 15410))
    }

    @Test fun freshWindowNeverInheritsPendingClick() {
        cycle.event(window, Change.WINDOW, 0)
        assertEquals(Action.FOCUS, cycle.takeAction(input, 400))
        cycle.event(window.copy(id = 11), Change.WINDOW, 450)
        assertEquals(Action.FOCUS, cycle.takeAction(input, 850))
        cycle.event(window.copy(app = "other", id = 11), Change.WINDOW, 900)
        assertEquals(Action.FOCUS, cycle.takeAction(input, 1300))
    }

    @Test fun differentNodeNeedsItsOwnFocusAttempt() {
        cycle.event(window, Change.WINDOW, 0)
        assertEquals(Action.FOCUS, cycle.takeAction(input, 400))
        assertEquals(Action.FOCUS, cycle.takeAction(input.copy(left = 100), 800))
    }

    @Test fun stableFocusClearsFallbackAndBudget() {
        cycle.event(window, Change.CONTENT, 0)
        assertEquals(Action.FOCUS, cycle.takeAction(input, 400))
        cycle.focused(405)
        assertFalse(cycle.ready(800))
        assertTrue(cycle.ready(1900))
        cycle.focused(1900)
        assertNull(cycle.due)
        cycle.event(window, Change.CONTENT, 2000)
        assertEquals(Action.FOCUS, cycle.takeAction(input, 2400))
    }

    @Test fun transientGainsCannotCreateAnUnboundedLoop() {
        cycle.event(window, Change.CONTENT, 0)
        for (time in listOf(400L, 1900L, 3400L)) {
            assertEquals(Action.FOCUS, cycle.takeAction(input, time))
            cycle.focused(time + 1)
            cycle.event(window, Change.CONTENT, time + 100)
        }
        assertNull(cycle.takeAction(input, 4900))
        assertNull(cycle.due)
    }

    @Test fun scrollCancelsPendingClickAndRestoresWithFocusOnly() {
        cycle.event(window, Change.WINDOW, 0)
        assertEquals(Action.FOCUS, cycle.takeAction(input, 400))
        cycle.afterScroll(window, 500)
        cycle.event(window, Change.CONTENT, 750)
        assertNull(cycle.takeAction(input, 950))
        assertEquals(Action.FOCUS, cycle.takeAction(input, 1150))
        cycle.event(window, Change.CONTENT, 1200)
        assertNull(cycle.takeAction(input, 1700))
        cycle.event(window, Change.CONTENT, 3000)
        assertEquals(Action.FOCUS, cycle.takeAction(input, 3400))
        assertEquals(Action.CLICK, cycle.takeAction(input, 3800))
    }

    @Test fun pauseAndResetCancelWork() {
        cycle.event(window, Change.CONTENT, 0)
        cycle.takeAction(input, 400)
        cycle.pause()
        assertNull(cycle.takeAction(input, 800))
        cycle.event(window, Change.WINDOW, 1000)
        assertEquals(Action.FOCUS, cycle.takeAction(input, 1400))
        cycle.reset()
        assertNull(cycle.due)
    }
}
