package com.ggumtak.focuskeeper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WindowPolicyTest {
    private val policy = WindowPolicy(1000, 1800, 120)
    private val app = WindowSurface(7, 2, SurfaceType.APP, true, true, 0, 0, 1000, 1800)
    private val status = WindowSurface(8, 5, SurfaceType.SYSTEM, false, false, 0, 0, 1000, 70)
    private val nav = status.copy(id = 9, layer = 4, top = 1730, bottom = 1800)

    @Test fun passiveBarsAreSafeButImeShadeAndOverlaysBlock() {
        assertEquals(1000, policy.foregroundWidth(7, listOf(status, nav, app)))
        assertNull(policy.foregroundWidth(7, listOf(app, nav.copy(type = SurfaceType.OTHER))))
        assertNull(policy.foregroundWidth(7, listOf(app, status.copy(bottom = 1200))))
        assertNull(policy.foregroundWidth(7, listOf(app, status.copy(active = true))))
        assertNull(policy.foregroundWidth(7, listOf(app, status.copy(top = 500, bottom = 570))))
        assertNull(policy.foregroundWidth(7, listOf(app, app.copy(id = 10, layer = 3))))
    }

    @Test fun rejectsDialogsAndAmbiguousWindows() {
        val behind = app.copy(id = 2, layer = 1, active = false, focused = false)
        assertEquals(1000, policy.foregroundWidth(7, listOf(behind, app)))
        assertNull(policy.foregroundWidth(7, listOf(behind, app.copy(top = 100))))
        assertEquals(1000, policy.foregroundWidth(7, listOf(app, status.copy(left = 300, right = 700))))
        assertEquals(1000, policy.foregroundWidth(7, listOf(app, nav.copy(type = SurfaceType.OTHER, top = 1800))))
        assertNull(policy.foregroundWidth(7, listOf(app.copy(left = 200, right = 800))))
        assertNull(policy.foregroundWidth(7, listOf(app.copy(active = false))))
        assertNull(policy.foregroundWidth(7, listOf(app.copy(focused = false))))
        assertNull(policy.foregroundWidth(7, listOf(app.copy(type = SurfaceType.SYSTEM))))
        assertNull(policy.foregroundWidth(7, listOf(status, nav)))
    }
}
