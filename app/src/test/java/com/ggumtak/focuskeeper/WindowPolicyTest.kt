package com.ggumtak.focuskeeper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WindowPolicyTest {
    private val policy = WindowPolicy(1000, 1800, 120)
    private val instagram = "com.instagram.android"
    private val main = WindowSurface(
        7, 2, SurfaceType.APPLICATION, true, true, BoxBounds(0, 0, 1000, 1800), GOOGLE_HOST,
    )
    private val status = WindowSurface(
        8, 5, SurfaceType.SYSTEM, false, false, BoxBounds(0, 0, 1000, 70), "com.android.systemui",
    )
    private val nav = status.copy(id = 9, bounds = BoxBounds(0, 1750, 1000, 1800))
    private val overlay = status.copy(
        id = 10, type = SurfaceType.ACCESSIBILITY_OVERLAY, bounds = main.bounds, pkg = "reader",
    )
    private val popup = main.copy(
        id = 11, layer = 4, active = false, focused = false, bounds = BoxBounds(320, 1380, 680, 1470),
    )
    private val key = WindowKey(GEMINI, main.id)
    private val allowed = WindowDecision.Allow(key, 1000)

    private fun resolve(
        windows: List<WindowSurface>,
        active: WindowKey? = key,
        hint: WindowKey? = key,
        selected: Set<String> = setOf(GEMINI),
        editor: (WindowSurface) -> Boolean = { false },
    ) = policy.resolve(AppAliases.normalize(selected), windows, active, hint, hasEditor = editor)

    @Test fun bothPackageNamesShareOneSelectionSubscriptionAndNodeOwner() {
        val both = setOf(GEMINI, GOOGLE_HOST)
        for (pkg in both) {
            assertEquals(setOf(GEMINI), AppAliases.normalize(setOf(pkg)))
            assertEquals(both, AppAliases.expand(setOf(pkg)))
            assertTrue(key.owns(pkg, 7))
            assertTrue(AppAliases.matches(GEMINI, pkg))
            assertEquals(allowed, resolve(listOf(main.copy(pkg = pkg)), selected = both - pkg))
        }
        assertEquals(setOf(GEMINI), AppAliases.normalize(both))
        assertFalse(key.owns(instagram, 7))
        assertFalse(key.owns(GOOGLE_HOST, 12))
        assertEquals(setOf(instagram), AppAliases.expand(setOf(instagram)))
    }

    @Test fun streamingGeminiWithGoogleHostBarsOverlayAndPill() {
        val windows = listOf(status, nav, overlay, popup, main)
        assertEquals(allowed, resolve(windows))
        assertEquals(allowed, resolve(windows.reversed(), hint = key.copy(id = popup.id)))
        assertEquals(allowed, resolve(windows, hint = null)) // shortcut, no event
        assertEquals(allowed, resolve(windows.map { it.copy(focused = false) }, active = null))
    }

    @Test fun focusedPopupOnlyBlocksForItsOwnEditor() {
        val dialog = popup.copy(focused = true, active = true, pkg = GEMINI)
        val windows = listOf(main.copy(focused = false, active = false), dialog)
        val popupKey = key.copy(id = dialog.id)
        assertEquals(allowed, resolve(windows, popupKey, popupKey))
        val blocked = resolve(windows, popupKey, popupKey) { it == dialog } as WindowDecision.Block
        assertEquals(dialog, blocked.window)
        assertEquals(allowed, resolve(listOf(main, popup)) { true })
    }

    @Test fun layerOverlapAndScreenCoverageAreNotVetoes() {
        val inset = main.copy(bounds = BoxBounds(0, 70, 1000, 1700), active = false)
        val behind = main.copy(id = 12, layer = 1, pkg = "other", active = false, focused = false)
        val floating = behind.copy(id = 13, layer = 8)
        val pip = floating.copy(id = 14, focused = true, pip = true)
        val surfaces = listOf(inset, behind, floating, pip, status.copy(focused = true), nav)
        for (type in listOf(SurfaceType.ACCESSIBILITY_OVERLAY, SurfaceType.MAGNIFICATION_OVERLAY,
                SurfaceType.SPLIT_SCREEN_DIVIDER, SurfaceType.INPUT_METHOD, SurfaceType.OTHER)) {
            assertEquals(allowed, resolve(surfaces + overlay.copy(type = type, active = true, focused = true)))
        }
        assertEquals(allowed, resolve(surfaces + status.copy(id = 15, active = true, bounds = main.bounds)))
    }

    @Test fun smallerFocusedActivityBesideAnotherWindowIsNotAPopup() {
        val left = main.copy(bounds = BoxBounds(0, 0, 300, 1800))
        val right = main.copy(id = 15, active = false, focused = false, bounds = BoxBounds(300, 0, 1000, 1800))
        assertEquals(WindowDecision.Allow(key, 300), resolve(listOf(left, right)) { true })
    }

    @Test fun foreignFocusedAppBlocksEvenBelowTheEventLayer() {
        val foreign = main.copy(id = 99, layer = 1, pkg = "other")
        val result = resolve(listOf(main, foreign)) as WindowDecision.Block
        assertEquals(foreign, result.window)
        assertEquals(WindowDecision.Allow(WindowKey("other", 99), 1000), resolve(
            listOf(main.copy(focused = false), foreign), selected = setOf(GEMINI, "other"),
        ))
    }

    @Test fun focusedSystemDialogAndExpandedShadeBlockWithCappedDiagnostic() {
        val dialog = status.copy(focused = true, bounds = BoxBounds(80, 500, 920, 1300))
        val windows = listOf(dialog, main) + (20..30).map { overlay.copy(id = it) }
        val result = resolve(windows) as WindowDecision.Block
        assertEquals(dialog, result.window)
        val report = result.report(windows)
        assertTrue(report.contains("com.android.systemui SYSTEM F=1 A=0 L=5"))
        assertEquals(8, report.lines().drop(2).size)
        assertTrue(resolve(listOf(dialog.copy(bounds = main.bounds), main)) is WindowDecision.Block)
        assertTrue(resolve(listOf(dialog.copy(focused = false), main)) is WindowDecision.Allow)
    }

    @Test fun lockScreenBlocksEvenWithNoReportedSystemWindow() {
        val result = policy.resolve(setOf(GEMINI), emptyList(), key, key, locked = true) { false }
        assertTrue(result is WindowDecision.Block)
    }

    @Test fun missingMetadataUsesActiveRootWithoutTrustingAnEventAlone() {
        assertEquals(allowed, resolve(emptyList()))
        assertEquals(allowed, resolve(listOf(status, nav)))
        assertEquals(allowed, resolve(listOf(popup), hint = key.copy(id = popup.id)))
        assertEquals(allowed, resolve(listOf(main.copy(pkg = null))))
        assertEquals(allowed, resolve(listOf(main), active = null))
        assertEquals(WindowDecision.Unavailable, resolve(emptyList(), active = null))
        assertEquals(WindowDecision.Unavailable, resolve(listOf(main.copy(active = false, focused = false)), active = null))
        assertEquals(WindowDecision.Unavailable, resolve(emptyList(), active = WindowKey("other", 8)))
    }

    @Test fun instagramDirectWithHardwareKeyboardNeedsNoImeWindow() {
        val dm = main.copy(pkg = instagram, bounds = BoxBounds(0, 70, 1000, 1750))
        val dmKey = WindowKey(instagram, dm.id)
        assertEquals(WindowDecision.Allow(dmKey, 1000),
            resolve(listOf(status, dm, nav), dmKey, dmKey, setOf(instagram)))
        assertTrue(resolve(listOf(dm), dmKey) is WindowDecision.Block)
    }
}
