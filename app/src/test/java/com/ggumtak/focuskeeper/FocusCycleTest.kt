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

    private fun act(time: Long, field: Field = input, parent: Boolean = true, tap: Boolean = true) =
        cycle.nextAction(field, time, parent, tap)

    @Test fun settlesBurstsButContinuousStreamingCannotStarveChecks() {
        cycle.event(window, Change.WINDOW, 0)
        cycle.event(window, Change.CONTENT, 320)
        assertFalse(cycle.ready(719))
        assertTrue(cycle.ready(720))
        cycle.reset()
        for (time in 0L..1500L step 50) cycle.event(window, Change.CONTENT, time)
        assertTrue(cycle.ready(1500))
        assertEquals(Action.FOCUS, act(1500))
        for (time in 1550L..3000L step 50) cycle.event(window, Change.CONTENT, time)
        assertEquals(Action.CLICK, act(3000))
    }

    @Test fun missingComposerGetsTwoSettlingChecksThenWaitsForARealEvent() {
        cycle.event(window, Change.CONTENT, 0)
        for (time in listOf(400L, 1900L, 3400L)) {
            assertTrue(cycle.ready(time))
            cycle.recheck(time, missing = true)
        }
        assertNull(cycle.due)
        cycle.event(window, Change.CONTENT, 40_000)
        assertEquals(Action.FOCUS, act(40_400))
    }

    @Test fun rejectedLadderStopsIdleWorkAndResumesOnContent() {
        cycle.event(window, Change.WINDOW, 0)
        assertEquals(Action.FOCUS, act(400))
        assertEquals(Action.CLICK, act(800))
        assertEquals(Action.PARENT, act(1200))
        assertEquals(Action.TAP, act(1600))
        for (time in listOf(3100L, 4600L, 6100L)) assertNull(act(time))
        assertNull(cycle.due)
        cycle.event(window, Change.CONTENT, 17_000)
        assertEquals(Action.FOCUS, act(17_400))
    }

    @Test fun unsafeFallbacksAreSkipped() {
        cycle.event(window, Change.WINDOW, 0)
        assertEquals(Action.FOCUS, act(400))
        assertEquals(Action.CLICK, act(800))
        assertNull(act(1200, parent = false, tap = false))
        assertTrue(cycle.ready(2700))
        cycle.reset()
        cycle.event(window, Change.WINDOW, 3000)
        assertEquals(Action.FOCUS, act(3400))
        assertEquals(Action.CLICK, act(3800))
        assertEquals(Action.TAP, act(4200, parent = false))
    }

    @Test fun replacingInputOrWindowNeverInheritsClickOrTap() {
        cycle.event(window, Change.WINDOW, 0)
        assertEquals(Action.FOCUS, act(400))
        assertEquals(Action.CLICK, act(800))
        assertEquals(Action.FOCUS, act(1200, input.copy(left = 100)))
        cycle.event(window.copy(id = 11), Change.WINDOW, 1250)
        assertEquals(Action.FOCUS, act(1650))
        cycle.event(window.copy(app = "other"), Change.WINDOW, 1700)
        assertEquals(Action.FOCUS, act(2100))
    }

    @Test fun missingThenReenabledFieldEndsBackoff() {
        cycle.event(window, Change.CONTENT, 0)
        act(400)
        act(800)
        act(1200, parent = false)
        cycle.recheck(2700, missing = true)
        cycle.event(window, Change.CONTENT, 2750)
        assertEquals(Action.FOCUS, act(3150))
    }

    @Test fun becomingFocusableRestartsAtFocusInsteadOfClicking() {
        cycle.event(window, Change.CONTENT, 0)
        assertEquals(Action.FOCUS, act(400, input.copy(focusable = false)))
        assertEquals(Action.FOCUS, act(800, input))
    }

    @Test fun focusOrLossOfForegroundStopsAllScheduledWork() {
        cycle.event(window, Change.CONTENT, 0)
        act(400)
        cycle.focused()
        assertNull(cycle.due)
        cycle.event(window, Change.CONTENT, 900)
        assertEquals(Action.FOCUS, act(1300))
        cycle.pause()
        assertNull(act(3000))
        assertNull(cycle.due)
    }

    @Test fun scrollCancelsPendingClickAndRestoresWithFocusOnly() {
        cycle.event(window, Change.WINDOW, 0)
        act(400)
        cycle.afterScroll(window, 500)
        cycle.event(window, Change.CONTENT, 750)
        assertEquals(Action.FOCUS, act(950))
        assertNull(cycle.due)
        cycle.event(window, Change.CONTENT, 1200)
        assertNull(act(1700))
        cycle.event(window, Change.CONTENT, 3000)
        assertEquals(Action.FOCUS, act(3400))
    }

    @Test fun fingerScrollWithoutAKeyboardNeverTakesFocusBack() {
        cycle.event(window, Change.CONTENT, 0)
        cycle.moved(window, 100, raisesKeyboard = true)
        assertNull(cycle.due)
        for (time in 200L..20_000L step 300) cycle.event(window, Change.CONTENT, time)
        cycle.event(window, Change.FOCUS, 20_100)
        assertNull(cycle.due)
        cycle.typing()
        cycle.event(window, Change.KEY, 20_200)
        assertEquals(Action.FOCUS, act(20_200))
        cycle.moved(window, 21_000, raisesKeyboard = true)
        cycle.event(window, Change.WINDOW, 22_000)
        assertEquals(Action.FOCUS, act(22_400))
    }

    @Test fun checksWaitForTheChatToRestButStreamingCannotHoldThem() {
        cycle.event(window, Change.CONTENT, 0)
        cycle.moved(window, 300, raisesKeyboard = false)
        cycle.event(window, Change.CONTENT, 310)
        assertFalse(cycle.ready(799))
        assertTrue(cycle.ready(800))
        cycle.reset()
        for (time in 1000L..2500L step 100) {
            cycle.moved(window, time, raisesKeyboard = false)
            cycle.event(window, Change.CONTENT, time)
        }
        assertEquals(Action.FOCUS, act(2500))
    }

    @Test fun noGestureLandsUnderAScrollingFinger() {
        cycle.event(window, Change.WINDOW, 0)
        act(400)
        act(800)
        act(1200)
        cycle.moved(window, 1500, raisesKeyboard = false)
        assertNull(act(2000 - 1))
        assertEquals(Action.TAP, act(cycle.due!!))
    }

    @Test fun typingAfterAShortcutScrollRestoresFocusAtOnce() {
        cycle.afterScroll(window, 1000)
        cycle.event(window, Change.KEY, 1100)
        assertEquals(Action.FOCUS, act(1100))
    }

    @Test fun rollingLimitSurvivesWindowAndFocusResetsAndExpires() {
        val budget = AttemptBudget(3)
        for (time in listOf(0L, 1000L, 2000L)) {
            cycle.reset(window)
            assertTrue(budget.reserve(time))
        }
        assertFalse(budget.reserve(59_999))
        assertEquals(3, budget.count(59_999))
        assertTrue(budget.reserve(60_000))
        assertFalse(budget.reserve(60_001))
        assertEquals(1, budget.count(62_000))
        assertEquals(0, budget.count(120_000))
    }

    @Test fun onlyNearIdenticalParentsAndSafeTapAreasQualify() {
        val screen = BoxBounds(0, 0, 1000, 1800)
        val composer = BoxBounds(100, 1520, 900, 1640)
        assertTrue(InputSafety.sameArea(composer, composer.copy(left = 99, top = 1516)))
        assertFalse(InputSafety.sameArea(composer, screen))
        assertFalse(InputSafety.sameArea(composer, composer.copy(right = 1000)))
        assertTrue(InputSafety.safeTap(composer, screen, 60))
        assertFalse(InputSafety.safeTap(composer.copy(right = 180), screen, 60))
        assertFalse(InputSafety.safeTap(composer.copy(top = 1770, bottom = 1820), screen, 60))
        assertFalse(InputSafety.safeTap(screen, screen, 60))
    }

    @Test fun aRaisedKeyboardStaysUntilItIsClosed() {
        val gate = KeyboardGate()
        assertFalse(gate.closed(0, showing = false))
        gate.hold()
        assertFalse(gate.closed(0, showing = false))
        gate.open(1000)
        assertTrue(gate.rising(1100))
        assertFalse(gate.closed(1100, showing = false))
        assertFalse(gate.closed(1500, showing = true))
        assertFalse(gate.closed(60_000, showing = true))
        assertFalse(gate.closed(60_100, showing = false)) // One look may miss it.
        assertFalse(gate.closed(60_300, showing = true))
        assertFalse(gate.closed(60_600, showing = false))
        assertTrue(gate.leaving)
        assertTrue(gate.closed(60_750, showing = false))
        gate.open(70_000)
        assertTrue(gate.rising(73_900))
        assertFalse(gate.closed(73_900, showing = false))
        assertFalse(gate.closed(74_000, showing = false))
        assertTrue(gate.closed(74_400, showing = false))
    }

    @Test fun aKeyboardThatTheAppOpensAgainAtOnceWasClosed() {
        val gate = KeyboardGate()
        gate.open(1_000)
        gate.focused(1_100, showing = false) // The focus of the touch itself.
        assertFalse(gate.closed(1_200, showing = true))
        gate.focused(1_300, showing = true)
        assertFalse(gate.closed(1_400, showing = true))
        assertFalse(gate.closed(5_000, showing = false)) // One look missed it.
        assertFalse(gate.closed(5_100, showing = true))
        gate.focused(5_200, showing = true)
        assertFalse(gate.closed(5_300, showing = true))
        assertFalse(gate.closed(6_000, showing = false))
        gate.focused(6_050, showing = true)
        assertTrue(gate.closed(6_100, showing = true))
        gate.open(7_000)
        assertFalse(gate.closed(7_500, showing = true))
        gate.focused(8_000, showing = false) // Seen only together with the focus.
        assertTrue(gate.closed(8_100, showing = true))
    }

    @Test fun theBoxRestsOnlyUntilTheNextTouch() {
        val gate = KeyboardGate()
        gate.rest()
        assertFalse(gate.resting) // Nothing is kept down.
        gate.hold()
        gate.rest()
        assertTrue(gate.resting)
        gate.open(1_000)
        assertFalse(gate.resting)
        gate.rest()
        assertFalse(gate.resting)
        gate.hold()
        gate.rest()
        gate.wake()
        assertFalse(gate.resting)
        gate.rest()
        gate.free() // Another app is in front.
        gate.hold()
        assertFalse(gate.resting)
    }

    @Test fun anAppWithoutABoxIsNotReadAgainAndAgain() {
        fun blank(time: Long) {
            assertTrue(cycle.ready(time))
            cycle.blank(time)
            cycle.recheck(time, missing = true)
        }
        cycle.event(window, Change.WINDOW, 0)
        // The box of an app that is still opening is found as soon as before.
        blank(400)
        blank(1900)
        cycle.event(window, Change.CONTENT, 2_000)
        blank(cycle.due!!.also { assertEquals(2_400, it) })
        cycle.event(window, Change.CONTENT, 2_500)
        cycle.event(window, Change.CONTENT, 3_000)
        assertEquals(4_400L, cycle.due)
        cycle.event(window, Change.KEY, 5_100)
        assertTrue(cycle.ready(5_100))
        blank(5_100)
        cycle.event(window, Change.CONTENT, 5_200)
        assertTrue(cycle.ready(6_600))
    }
}
