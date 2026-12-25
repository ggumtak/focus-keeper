package com.ggumtak.focuskeeper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ShortcutTest {
    private val window = WindowKey("selected", 2)
    private val tracker = ShortcutTracker()
    private val actions = mutableListOf<Shortcut>()

    private fun press(
        key: ShortcutKey = ShortcutKey.DOWN, modifiers: Modifiers = Modifiers.ALT,
        down: Boolean = true, repeat: Boolean = false, time: Long = 0,
        device: Int = 1, front: WindowKey? = window, settings: ShortcutSettings = ShortcutSettings(),
    ) = tracker.handle(device, key, modifiers, down, repeat, time, settings, { front }) { _, action ->
        actions.add(action)
    }

    @Test fun requestsFilteringOnlyWhenNeeded() {
        val settings = ShortcutSettings()
        assertTrue(settings.shouldFilter(true, true, true, false))
        assertTrue(settings.shouldFilter(true, false, false, false))
        assertFalse(settings.shouldFilter(false, false, true, true))
        assertFalse(settings.shouldFilter(true, true, false, true))
        val none = settings.copy(scroll = false, send = false)
        assertFalse(none.shouldFilter(true, false, true, false))
        assertTrue(none.shouldFilter(true, false, true, true))
        assertFalse(none.shouldFilter(true, false, false, true))
    }

    @Test fun onlyExactCombinationsMatch() {
        for (ctrl in listOf(false, true)) {
            val step = if (ctrl) Modifiers.CTRL else Modifiers.ALT
            val full = if (ctrl) Modifiers.CTRL_SHIFT else Modifiers.ALT_SHIFT
            val allowed = mapOf(
                (ShortcutKey.UP to step) to Shortcut.STEP_UP,
                (ShortcutKey.DOWN to step) to Shortcut.STEP_DOWN,
                (ShortcutKey.UP to full) to Shortcut.PAGE_UP,
                (ShortcutKey.DOWN to full) to Shortcut.PAGE_DOWN,
                (ShortcutKey.PAGE_UP to Modifiers.NONE) to Shortcut.PAGE_UP,
                (ShortcutKey.PAGE_DOWN to Modifiers.NONE) to Shortcut.PAGE_DOWN,
                (ShortcutKey.ENTER to Modifiers.CTRL) to Shortcut.SEND,
                (ShortcutKey.NUMPAD_ENTER to Modifiers.CTRL) to Shortcut.SEND,
            )
            for (key in ShortcutKey.entries) for (mod in Modifiers.entries) {
                assertEquals(allowed[key to mod], ShortcutSettings(ctrl = ctrl).match(key, mod))
            }
        }
    }

    @Test fun numpadEnterPairsIndependentlyAndSendsOnlyOnce() {
        assertTrue(press(ShortcutKey.NUMPAD_ENTER, Modifiers.CTRL))
        assertFalse(press(ShortcutKey.ENTER, Modifiers.CTRL, down = false))
        assertTrue(press(ShortcutKey.NUMPAD_ENTER, Modifiers.NONE, repeat = true))
        assertTrue(press(ShortcutKey.NUMPAD_ENTER, Modifiers.NONE, down = false))
        assertEquals(listOf(Shortcut.SEND), actions)
    }

    @Test fun directionalCtrlAndAllThreeLocks() {
        val ctrl = CtrlTracker()
        val locks = 0x100000 or 0x200000 or 0x400000
        for (bit in listOf(0x1000, 0x2000, 0x4000)) {
            val flags = ctrl.modifiers(1, bit or locks)
            assertEquals(Modifiers.CTRL, flags.exact)
            assertEquals(Shortcut.SEND, ShortcutSettings().match(ShortcutKey.NUMPAD_ENTER, flags.exact))
        }
        assertEquals(Modifiers.NONE, ctrl.modifiers(1, locks).exact)
        assertEquals(Modifiers.ALT_SHIFT, ctrl.modifiers(1, locks or 0x10 or 0x80).exact)
        for (extra in listOf(1, 2, 4, 8, 0x20000, 0x40000)) {
            assertEquals(null, ShortcutSettings().match(ShortcutKey.ENTER, ctrl.modifiers(1, 0x2000 or extra).exact))
        }
    }

    @Test fun tracksBothCtrlKeysPerDeviceWhenMetaStateIsMissing() {
        val ctrl = CtrlTracker()
        ctrl.change(1, right = false, down = true)
        assertTrue(press(ShortcutKey.ENTER, ctrl.modifiers(1, 0).exact))
        assertFalse(ctrl.modifiers(2, 0).ctrl)
        ctrl.change(1, right = true, down = true)
        ctrl.change(1, right = false, down = false)
        assertTrue(ctrl.modifiers(1, 0).ctrl)
        ctrl.change(1, right = true, down = false)
        assertFalse(ctrl.modifiers(1, 0).ctrl)
        assertTrue(press(ShortcutKey.ENTER, ctrl.modifiers(1, 0).exact, down = false))
        ctrl.change(1, right = true, down = true)
        ctrl.releaseDevice(1)
        assertFalse(ctrl.modifiers(1, 0).ctrl)
    }

    @Test fun consumesMatchingReleaseEvenWhenModifierReleasedFirst() {
        assertFalse(press(down = false))
        assertTrue(press())
        assertFalse(press(down = false, device = 2))
        assertFalse(press(ShortcutKey.UP, down = false))
        assertTrue(press(modifiers = Modifiers.NONE, down = false, front = null))
        assertFalse(press(down = false))
        assertEquals(listOf(Shortcut.STEP_DOWN), actions)
    }

    @Test fun missedDownOrUnselectedWindowCannotStartOnRepeat() {
        assertFalse(press(front = null))
        assertFalse(press(repeat = true, time = 500))
        assertFalse(press(down = false))
        assertFalse(press(modifiers = Modifiers.NONE))
        assertFalse(press(repeat = true, time = 900))
        assertTrue(actions.isEmpty())
    }

    @Test fun heldScrollingIsThrottledAndStaysInOriginalWindow() {
        assertTrue(press())
        assertTrue(press(repeat = true, time = 100))
        assertFalse(press(repeat = true, time = 150, front = null))
        assertTrue(press(repeat = true, time = 350))
        assertFalse(press(repeat = true, time = 700, front = window.copy(id = 5)))
        assertTrue(press(down = false))
        assertEquals(listOf(Shortcut.STEP_DOWN, Shortcut.STEP_DOWN), actions)
    }

    @Test fun sendNeverRepeatsAndSwitchesAreIndependent() {
        val sendOnly = ShortcutSettings(scroll = false, ctrl = true)
        assertFalse(press(ShortcutKey.PAGE_DOWN, Modifiers.NONE, settings = sendOnly))
        assertFalse(press(ShortcutKey.ENTER, Modifiers.CTRL, settings = ShortcutSettings(send = false)))
        assertTrue(press(ShortcutKey.ENTER, Modifiers.CTRL, settings = sendOnly))
        assertTrue(press(ShortcutKey.ENTER, Modifiers.CTRL, repeat = true, time = 1500))
        assertTrue(press(ShortcutKey.ENTER, Modifiers.NONE, down = false))
        assertEquals(listOf(Shortcut.SEND), actions)
    }

    @Test fun onePressDispatchesOnceEvenIfTheDriverKeepsReportingZeroRepeats() {
        for (key in listOf(ShortcutKey.ENTER, ShortcutKey.NUMPAD_ENTER)) {
            actions.clear()
            assertTrue(press(key, Modifiers.CTRL))
            repeat(26) { i ->
                assertTrue(press(key, Modifiers.CTRL, repeat = i % 2 == 0, time = 1000L * i))
            }
            assertEquals(listOf(Shortcut.SEND), actions)
            assertTrue(press(key, Modifiers.NONE, down = false))
            assertTrue(press(key, Modifiers.CTRL, time = 27_000L))
            assertEquals(listOf(Shortcut.SEND, Shortcut.SEND), actions)
            assertTrue(press(key, Modifiers.CTRL, down = false))
        }
    }

    @Test fun disconnectAndServiceShutdownClearPairing() {
        assertTrue(press())
        tracker.releaseDevice(1)
        assertFalse(press(down = false))
        assertTrue(press())
        tracker.clear()
        assertFalse(press(repeat = true, time = 800))
    }

    @Test fun unrelatedKeysDoNotEvenInspectTheForeground() {
        assertFalse(tracker.handle(1, ShortcutKey.OTHER, Modifiers.CTRL, true, false, 0,
            ShortcutSettings(), { error("unexpected inspection") }, { _, _ -> error("unexpected action") }))
    }
}
