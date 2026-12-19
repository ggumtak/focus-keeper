package com.ggumtak.focuskeeper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FocusPolicyTest {
    private val search = Field("search", 0, 40, 750, 100)
    private val chat = Field(null, 10, 800, 900, 880)
    private val tiny = Field("small", 100, 900, 160, 960)

    @Test fun prefersLowWideEditableEvenWithoutId() {
        val fields = listOf(tiny, chat, search)
        assertEquals(chat, FocusPolicy.pick(fields, null, 1000))
        assertEquals(chat, FocusPolicy.pick(fields.reversed(), null, 1000))
        assertEquals(tiny, FocusPolicy.pick(listOf(tiny), null, 1000))
    }

    @Test fun priorIdSurvivesMovementAndIdlessBoundsSurviveRecreation() {
        val moved = search.copy(top = 120, bottom = 200)
        assertEquals(moved, FocusPolicy.pick(listOf(moved, chat), search, 1000))
        val anonymous = search.copy(viewId = null)
        assertEquals(anonymous, FocusPolicy.pick(listOf(chat, anonymous), anonymous.copy(), 1000))
        assertEquals(tiny, FocusPolicy.pick(listOf(chat, tiny), tiny, 1000))
    }

    @Test fun repeatedIdsUseGeometry() {
        val duplicate = chat.copy(viewId = search.viewId)
        assertEquals(search, FocusPolicy.pick(listOf(duplicate, search), search, 1000))
        assertEquals(duplicate, FocusPolicy.pick(listOf(duplicate, search), search.copy(left = 2), 1000))
    }

    @Test fun staleOrUnusableMatchesAreIgnored() {
        val invalid = listOf(
            chat.copy(editable = false), chat.copy(enabled = false), chat.copy(visible = false),
            chat.copy(right = chat.left), chat.copy(bottom = chat.top),
        )
        assertNull(FocusPolicy.pick(invalid, chat, 1000))
        assertNull(FocusPolicy.pick(emptyList(), null, 1000))
        assertEquals(search, FocusPolicy.pick(invalid + search, chat, 1000))
    }

    @Test fun everyGateMustPass() {
        fun allowed(
            selected: Boolean = true, keyboardOnly: Boolean = true, keyboard: Boolean = true,
            interactive: Boolean = true, locked: Boolean = false, foreground: Boolean = true,
            textFocused: Boolean = false,
        ) = FocusPolicy.allowed(selected, keyboardOnly, keyboard, interactive, locked, foreground, textFocused)

        assertTrue(allowed())
        assertTrue(allowed(keyboardOnly = false, keyboard = false))
        assertFalse(allowed(selected = false))
        assertFalse(allowed(keyboard = false))
        assertFalse(allowed(interactive = false))
        assertFalse(allowed(locked = true))
        assertFalse(allowed(foreground = false))
        assertFalse(allowed(textFocused = true))
        assertFalse(allowed(keyboardOnly = false, textFocused = true))
    }
}
