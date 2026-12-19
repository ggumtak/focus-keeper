package com.ggumtak.focuskeeper

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KeyboardPolicyTest {
    private val external = KeyboardDevice(false, true, true, false, 4)

    @Test fun compositeNonAlphabeticBluetoothDeviceBeatsHiddenOrNoKeysConfiguration() {
        val devices = listOf(external.copy(keyboardSource = false), external.copy(letters = 2))
        assertTrue(KeyboardPolicy.detect(devices, qwerty = false, hidden = true).detected)
        assertTrue(KeyboardPolicy.detect(devices, qwerty = true, hidden = true).detected)
    }

    @Test fun ignoresVirtualDevicesMediaRemotesAndNonKeyboardSources() {
        val devices = listOf(external.copy(virtual = true), external.copy(keyboardSource = false),
            external.copy(letters = 0), external.copy(letters = 1), external.copy(external = false))
        assertFalse(KeyboardPolicy.detect(devices, false, false).detected)
        assertFalse(KeyboardPolicy.detect(emptyList(), false, false).detected)
    }

    @Test fun legacyDevicesAndUnavailableKeyMapsHaveFallbacks() {
        assertTrue(KeyboardPolicy.detect(listOf(external.copy(external = null)), false, true).detected)
        assertTrue(KeyboardPolicy.detect(listOf(external.copy(alphabetic = true, letters = null)), false, true).detected)
        assertFalse(KeyboardPolicy.detect(listOf(external.copy(letters = null)), false, true).detected)
        assertTrue(KeyboardPolicy.detect(emptyList(), true, false).detected)
        assertFalse(KeyboardPolicy.detect(emptyList(), true, true).detected)
    }

    @Test fun removalClearsDetection() {
        assertTrue(KeyboardPolicy.detect(listOf(external), false, false).detected)
        assertFalse(KeyboardPolicy.detect(emptyList(), false, false).detected)
    }
}
