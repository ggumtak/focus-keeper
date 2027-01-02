package com.ggumtak.focuskeeper

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityService.SHOW_MODE_AUTO
import android.accessibilityservice.AccessibilityService.SHOW_MODE_HIDDEN
import android.accessibilityservice.AccessibilityService.SHOW_MODE_IGNORE_HARD_KEYBOARD
import android.graphics.Rect
import android.graphics.Region
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.AttachedSurfaceControl
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import java.time.Duration
import java.util.concurrent.atomic.AtomicLong
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.RealObject
import org.robolectric.shadows.ShadowAccessibilityNodeInfo
import org.robolectric.shadows.ShadowAccessibilityService
import org.robolectric.shadows.ShadowSoftKeyboardController
import org.robolectric.shadows.ShadowView
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter

/** Robolectric's own service knows no input focus, and hands out the same windows again after they
 * were recycled. */
@Implements(AccessibilityService::class)
class FocusShadow : ShadowAccessibilityService() {
    @Implementation fun findFocus(focus: Int) = focused?.let { AccessibilityNodeInfo.obtain(it) }
    @Implementation public override fun getWindows() = shown()
    @Implementation public override fun getRootInActiveWindow() = shown().firstNotNullOfOrNull { it.root }

    companion object {
        var focused: AccessibilityNodeInfo? = null
        var shown: () -> List<AccessibilityWindowInfo> = { emptyList() }
    }
}

@Implements(AccessibilityNodeInfo::class)
class NodeShadow : ShadowAccessibilityNodeInfo() {
    @RealObject private lateinit var node: AccessibilityNodeInfo
    @Implementation fun findFocus(focus: Int): AccessibilityNodeInfo? = FocusShadow.focused?.let { AccessibilityNodeInfo.obtain(it) }
    @Implementation public override fun getChild(index: Int): AccessibilityNodeInfo? = super.getChild(index).also { reads++ }
    @Implementation public override fun refresh(): Boolean {
        onRefresh(node)
        if (node.isEditable) newDraft?.let { node.text = it }
        return super.refresh()
    }

    companion object {
        var reads = 0
        /** What a box holds once it is read again, not when it was first found. */
        var newDraft: String? = null
        var onRefresh: (AccessibilityNodeInfo) -> Unit = {}
    }
}

/** Counts how often the way the keyboard shows is set. */
@Implements(AccessibilityService.SoftKeyboardController::class)
class ModeShadow : ShadowSoftKeyboardController() {
    @Implementation public override fun setShowMode(showMode: Int): Boolean = super.setShowMode(showMode).also {
        changes++
        onChange(showMode)
    }

    companion object {
        var changes = 0
        var onChange: (Int) -> Unit = {}
    }
}

/** Views have no window here, so this takes what the layer tells Android about its hole. */
@Implements(View::class)
class LayerShadow : ShadowView() {
    @Implementation fun getRootSurfaceControl(): AttachedSurfaceControl =
        ReflectionHelpers.createDelegatingProxy(AttachedSurfaceControl::class.java, this)
    fun setTouchableRegion(area: Region?) { region = area }

    companion object { var region: Region? = null }
}

/** The service on a made-up screen: 411 x 891 dp, the chat box near the bottom. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE) // Otherwise regions are always empty.
@Config(sdk = [35], application = KeeperApp::class, shadows = [FocusShadow::class, NodeShadow::class, ModeShadow::class], qualifiers = "w411dp-h891dp")
class KeeperServiceTest {
    private val app = "com.chat"
    private val key = WindowKey(app, -1)
    private val boxRect = Rect(20, 700, 380, 760)
    private val main get() = shadowOf(Looper.getMainLooper())
    private lateinit var service: KeeperService
    private lateinit var root: AccessibilityNodeInfo

    private fun member(name: String) = KeeperService::class.java.getDeclaredField(name).apply { isAccessible = true }
    private fun set(name: String, value: Any?) = member(name).set(service, value)
    private inline fun <reified T> get(name: String) = member(name).get(service) as T
    private fun call(name: String, vararg args: Any?): Any? = KeeperService::class.java.declaredMethods
        .first { it.name == name && it.parameterCount == args.size }.apply { isAccessible = true }.invoke(service, *args)

    private val gate get() = get<KeyboardGate>("gate")
    private val layer get() = get<TouchLayer>("layer")
    private val gestures get() = shadowOf(service).gesturesDispatched.size
    private val mode get() = service.softKeyboardController.showMode
    private fun later(ms: Long) = main.idleFor(Duration.ofMillis(ms))

    private fun node(
        r: Rect, type: String, edit: Boolean = false, click: Boolean = false, focus: Boolean = false, pw: Boolean = false,
    ) = AccessibilityNodeInfo.obtain().apply {
        ReflectionHelpers.setField(this, "mSourceNodeId", ++nodes) // Every view has a number of its own.
        setBoundsInScreen(r); className = type; packageName = app; isVisibleToUser = true; isEnabled = true
        isEditable = edit; isClickable = click; isFocused = focus; isFocusable = edit; isPassword = pw
    }
    private var nodes = 0L
    private fun box() = node(boxRect, "android.widget.EditText", edit = true)
    private fun button(r: Rect) = node(r, "android.widget.Button", click = true)

    private fun window(id: Int, type: Int, r: Rect, layer: Int, content: AccessibilityNodeInfo?, front: Boolean) =
        AccessibilityWindowInfo.obtain().also {
            if (Build.VERSION.SDK_INT >= 30) ReflectionHelpers.callInstanceMethod<Unit>(it, "setRegionInScreen", ClassParameter.from(Region::class.java, Region(r)))
            shadowOf(it).run {
                setId(id); setType(type); setBoundsInScreen(r); setLayer(layer); setRoot(content); setFocused(front); setActive(front)
            }
        }

    private fun show(vararg children: AccessibilityNodeInfo, popup: Rect? = null, keyboard: Int = 0) {
        FocusShadow.focused = null
        if (!::service.isInitialized) {
            ModeShadow.onChange = {}
            service = Robolectric.buildService(KeeperService::class.java).get()
            later(60_000) // The clock starts at zero, where every "last time" would be just now.
        }
        val screen = service.screenBounds()
        val full = Rect(0, 0, screen.width, screen.height)
        root = node(full, "android.widget.FrameLayout")
        children.forEach { shadowOf(root).addChild(it) }
        FocusShadow.shown = { listOfNotNull(
            window(-1, AccessibilityWindowInfo.TYPE_APPLICATION, full, 1, root, true),
            popup?.let { window(7, AccessibilityWindowInfo.TYPE_APPLICATION, it, 2, node(it, "android.widget.LinearLayout"), false) },
            if (keyboard > 0) window(8, AccessibilityWindowInfo.TYPE_INPUT_METHOD,
                Rect(0, screen.height - keyboard, screen.width, screen.height), 3, null, false) else null,
        ) }
        set("worker", Handler(Looper.getMainLooper()))
        set("packages", setOf(app))
        set("attached", true)
        set("current", key)
        if (gate.state == KeyboardGate.State.FREE && get("touchOnly") && service.keyboardShownByAndroid() == false) gate.hold()
    }

    private fun lastTouch() = Diagnostics.javaClass.getDeclaredField("touch").apply { isAccessible = true }.get(Diagnostics).toString()

    /** True if this touch would raise the keyboard. The touch itself always reaches the app. */
    private fun raises(x: Float = 200f, y: Float = 730f, finger: Boolean = true): Boolean {
        val before = gestures
        call("touched", BoxTouch(x, y, x, y, 60, false, finger))
        assertEquals(before + 1, gestures)
        return lastTouch().contains("허용")
    }

    @Test fun onlyTheBoxItselfRaisesTheKeyboard() {
        show(box())
        assertTrue(raises())
        assertFalse(raises(y = 300f))
        assertFalse(raises(finger = false))
    }

    @Test fun aButtonInTheBoxOrAnythingOverItDoesNot() {
        val withSend = box()
        shadowOf(withSend).addChild(button(Rect(320, 700, 380, 760)))
        show(withSend)
        assertFalse(raises(x = 350f))
        assertTrue(raises())
        // A sheet row that covers the whole box, after it in the same window.
        show(box(), button(Rect(0, 690, 411, 770)))
        assertFalse(raises())
        show(box(), popup = Rect(100, 690, 300, 750))
        assertFalse(raises())
        // A list row behind the box, or a clickable frame around it.
        show(button(Rect(0, 690, 411, 770)), box())
        assertTrue(raises())
        val frame = button(Rect(0, 690, 411, 770))
        shadowOf(frame).addChild(box())
        show(frame)
        assertTrue(raises())
    }

    @Test fun aPasswordBoxTakesTheLayerAway() {
        val login = button(boxRect)
        val password = node(Rect(20, 100, 380, 160), "android.widget.EditText", edit = true, focus = true, pw = true)
        show(login, password)
        set("messageBox", key to Field("c", 20, 700, 380, 760))
        assertFalse(raises())
        call("placeLayer", key)
        call("foundFocus", key, Field("pw", 20, 100, 380, 160, password = true))
        assertFalse(layer.placed)
        assertNull(get<Any?>("messageBox"))
    }

    @Test fun aTallBoxIsLeftAlone() {
        show(box())
        fun placed(top: Int): Boolean {
            set("messageBox", key to Field("c", 20, top, 380, 800))
            call("placeLayer", key)
            return layer.placed
        }
        assertTrue(placed(700))
        assertFalse(placed(400))
    }

    @Test fun theSecondTapNeedsAnUntouchedKeyboardAndAClearBox() {
        fun second(): Int {
            set("typedAt", 0L)
            gate.open(SystemClock.uptimeMillis())
            val before = gestures
            call("nudge", key, BoxTouch(200f, 730f, 200f, 730f, 60, false), BoxBounds(20, 700, 380, 760),
                get<AtomicLong>("inputRevision").get(), 3, false)
            return gestures - before
        }
        show(box())
        assertEquals(1, second())
        show(box(), button(Rect(150, 690, 411, 770)))
        assertEquals(0, second())
        show(box(), popup = Rect(100, 690, 300, 750))
        assertEquals(0, second())
        // A key after the touch, or right before it.
        show(box())
        gate.open(SystemClock.uptimeMillis())
        val touch = BoxTouch(200f, 730f, 200f, 730f, 60, false)
        val keys = get<AtomicLong>("inputRevision").getAndIncrement()
        val before = gestures
        call("nudge", key, touch, null, keys, 3, false)
        set("typedAt", SystemClock.uptimeMillis())
        call("nudge", key, touch, null, keys + 1, 3, false)
        assertEquals(before, gestures)
    }

    /** A chat like the one that kept opening the keyboard: its box loses the focus when the keyboard
     * closes, and asks for the keyboard whenever it gets the focus. */
    private inner class LoopingChat {
        var ups = 0
        var asked = 0
        val up get() = FocusShadow.shown().any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }

        init {
            drop()
            set("typedAt", -60_000L)
            ModeShadow.onChange = { if (it == SHOW_MODE_HIDDEN) drop() }
        }

        private fun field(focus: Boolean): AccessibilityNodeInfo = node(boxRect, "android.widget.EditText", edit = true, focus = focus).apply {
            shadowOf(this).setOnPerformActionListener { action, _ ->
                if (action == AccessibilityNodeInfo.ACTION_FOCUS || action == AccessibilityNodeInfo.ACTION_CLICK) { asked++; focus() }
                true
            }
        }

        private fun place(focus: Boolean, keyboard: Int) {
            val box = field(focus)
            show(box, keyboard = keyboard)
            if (focus) FocusShadow.focused = box
            set("messageBox", key to box.field())
            set("lastBox", box)
        }

        fun focus() { if (!up) ups++; place(true, 900) }
        fun drop() = place(false, 0)
        fun noKeyboard() = place(true, 0)

        /** The page changes all the time, as an answer that is being written does. */
        fun run(ms: Long) = repeat((ms / 250).toInt()) {
            Diagnostics.attempts.count(Long.MAX_VALUE) // The limit per minute would hide a loop.
            call("accept", key, Change.CONTENT, SystemClock.uptimeMillis())
            later(250)
        }

        fun touch() {
            assertEquals(true, call("raiseKeyboard"))
            focus()
            run(1_000)
            assertEquals(KeyboardGate.State.OPEN, gate.state)
            assertTrue(up)
        }
    }

    @Test fun aClosedKeyboardStaysClosedInAnAppThatAsksForItOnFocus() {
        show(box())
        val chat = LoopingChat()
        for (round in 1..3) {
            chat.touch()
            chat.ups = 0
            chat.asked = 0
            chat.drop() // The user closes it.
            chat.run(20_000)
            assertEquals("$round", 0, chat.ups)
            assertEquals("$round", 0, chat.asked)
            assertEquals(KeyboardGate.State.HELD, gate.state)
            assertEquals(SHOW_MODE_AUTO, mode)
            assertFalse(service.updatePrefs.contains(RAISED))
        }
    }

    @Test fun aKeyboardThatNobodyTouchedForIsTakenDownOnce() {
        show(box())
        val chat = LoopingChat()
        chat.focus() // By the app itself.
        chat.run(3_000)
        assertFalse(chat.up)
        assertEquals(1, chat.ups)
        assertEquals(SHOW_MODE_AUTO, mode) // Hidden only for a moment, or Gboard would hold back the letters.
        assertFalse(service.updatePrefs.contains(HIDING))
        chat.run(20_000)
        assertEquals(1, chat.ups)
        assertEquals(0, chat.asked)
        // A touch is still followed.
        chat.touch()
    }

    @Test fun theNextKeyGivesTheBoxTheFocusBack() {
        show(box())
        val chat = LoopingChat()
        chat.touch()
        chat.drop()
        chat.run(2_000)
        chat.asked = 0
        // The first key waits. The looper of this test is the one it waits for.
        assertTrue(waited(down(KeyEvent.KEYCODE_A)) in 300..480)
        assertFalse(gate.resting)
        later(1)
        assertEquals(1, chat.asked)
        assertTrue(waited(down(KeyEvent.KEYCODE_B)) < 200)
        // It stays while typing, as the letters would be lost with the focus.
        val before = ModeShadow.changes
        repeat(5) { later(500); set("typedAt", SystemClock.uptimeMillis()) }
        assertTrue(chat.up)
        assertEquals(before, ModeShadow.changes)
        chat.run(4_000)
        assertFalse(chat.up)
        assertEquals(1, chat.asked)
    }

    @Test fun keysThatWriteNothingLeaveTheBoxResting() {
        show(box())
        val chat = LoopingChat()
        chat.touch()
        chat.drop()
        chat.run(2_000)
        assertTrue(gate.resting)
        for (event in listOf(down(KeyEvent.KEYCODE_PAGE_DOWN), down(KeyEvent.KEYCODE_DPAD_UP, KeyEvent.META_ALT_ON or KeyEvent.META_ALT_LEFT_ON),
            down(KeyEvent.KEYCODE_SHIFT_LEFT))) call("handleKey", event)
        assertTrue(gate.resting)
    }

    /** Nothing raises or hides the keyboard with the option for touches off, or Android's own one on. */
    @Test fun aClosedKeyboardStaysClosedWithoutTheOptionForTouches() {
        show(box())
        val chat = LoopingChat()
        for ((touches, android) in listOf(false to 0, true to 1, false to 1)) {
            Settings.Secure.putInt(service.contentResolver, "show_ime_with_hard_keyboard", android)
            set("touchOnly", touches)
            gate.free()
            for (round in 1..3) {
                val name = "$touches $android $round"
                chat.focus()
                chat.run(2_000)
                assertTrue(name, chat.up)
                chat.ups = 0
                chat.asked = 0
                chat.drop()
                chat.run(20_000)
                assertEquals(name, 0, chat.ups)
                assertEquals(name, 0, chat.asked)
                assertEquals(name, KeyboardGate.State.FREE, gate.state)
            }
            // The next letter asks for the box.
            waited(down(KeyEvent.KEYCODE_A))
            later(1)
            assertEquals(1, chat.asked)
        }
    }

    /** Without a keyboard that was closed, the focus comes back by itself as ever. */
    @Test fun aLostFocusComesBackWithoutTheOptionForTouches() {
        show(box())
        val chat = LoopingChat()
        set("touchOnly", false)
        gate.free()
        chat.focus()
        chat.noKeyboard()
        chat.run(2_000)
        chat.asked = 0
        chat.drop()
        chat.run(3_000)
        assertTrue(chat.asked > 0)
    }

    /** The app may drop the focus and the keyboard on sending, or a letter may come right after that. */
    @Test fun sendingAndTypingGiveTheFocusBackWithoutTheOptionForTouches() {
        show(box())
        val chat = LoopingChat()
        set("touchOnly", false)
        gate.free()
        for (time in listOf("sentAt", "typedAt")) {
            chat.focus()
            chat.run(4_000)
            chat.asked = 0
            set(time, SystemClock.uptimeMillis())
            chat.drop()
            chat.run(3_000)
            assertTrue(time, chat.asked > 0)
            assertFalse(time, gate.resting)
        }
    }

    /** Screen off and settings drop all that waits, and so the look at the keyboard too. */
    @Test fun aLookThatWasDroppedIsMadeAgain() {
        show(box())
        val chat = LoopingChat()
        set("touchOnly", false)
        gate.free()
        chat.focus()
        set("lookPending", true)
        call("cancelPending")
        later(50)
        assertFalse(get("lookPending"))
    }

    @Test fun copyingInAnotherAppKeepsTheRest() {
        show(box())
        val chat = LoopingChat()
        chat.touch()
        chat.drop()
        chat.run(2_000)
        val rested = get<Any?>("restedIn")
        assertTrue(rested != null)
        gate.free()
        call("typed", false)
        later(50)
        assertEquals(rested, get<Any?>("restedIn"))
    }

    /** Giving the box the focus would drop what is selected in the chat. */
    @Test fun copyingLeavesTheBoxResting() {
        show(box())
        val chat = LoopingChat()
        chat.touch()
        chat.drop()
        chat.run(2_000)
        val ctrl = KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON
        call("handleKey", down(KeyEvent.KEYCODE_C, ctrl))
        assertTrue(gate.resting)
        call("handleKey", down(KeyEvent.KEYCODE_V, ctrl))
        assertFalse(gate.resting)
    }

    @Test fun aClosedKeyboardStaysClosedAfterALookElsewhere() {
        show(box())
        val chat = LoopingChat()
        for (leave in listOf("releaseKeyboard", "cancelPending")) {
            chat.touch()
            chat.drop()
            chat.run(2_000)
            chat.ups = 0
            call(leave)
            later(1)
            assertEquals(KeyboardGate.State.FREE, gate.state)
            set("current", key)
            call("guardKeyboard")
            assertTrue(leave, gate.resting)
            chat.run(20_000)
            assertEquals(leave, 0, chat.ups)
        }
        // Another window starts as usual.
        call("releaseKeyboard")
        set("current", WindowKey(app, 5))
        call("guardKeyboard")
        assertFalse(gate.resting)
    }

    @Test fun aKeyboardThatAlwaysComesBackIsNotHiddenForever() {
        show(box())
        val chat = LoopingChat()
        ModeShadow.onChange = { if (it == SHOW_MODE_AUTO) chat.focus() else if (it == SHOW_MODE_HIDDEN) chat.drop() }
        chat.focus()
        chat.run(3_000)
        val before = ModeShadow.changes
        chat.run(60_000)
        assertTrue("${ModeShadow.changes - before}", ModeShadow.changes - before <= 6)
        val settled = ModeShadow.changes
        chat.run(30_000)
        assertEquals(settled, ModeShadow.changes)
        assertTrue(chat.up)
    }

    @Test fun deletingCountsAsTyping() {
        show(box())
        val chat = LoopingChat()
        chat.focus()
        repeat(20) {
            call("handleKey", down(KeyEvent.KEYCODE_DEL, repeat = it))
            call("accept", key, Change.CONTENT, SystemClock.uptimeMillis())
            later(250)
        }
        assertTrue(chat.up)
        chat.run(4_000)
        assertFalse(chat.up)
    }

    @Test fun turningThePhoneIsNoClosing() {
        show(box())
        val chat = LoopingChat()
        chat.touch()
        service.onConfigurationChanged(service.resources.configuration)
        screen(0)
        later(500)
        call("accept", key, Change.FOCUS, SystemClock.uptimeMillis()) // The app starts anew.
        later(500)
        assertEquals(KeyboardGate.State.OPEN, gate.state)
        screen(900)
        later(2_000)
        assertEquals(KeyboardGate.State.OPEN, gate.state)
        screen(0)
        later(600)
        assertEquals(KeyboardGate.State.HELD, gate.state)
    }

    @Test fun aKeyGoesToTheSearchBoxTheUserMovedTo() {
        show(box())
        val chat = LoopingChat()
        chat.touch()
        chat.drop()
        chat.run(2_000)
        chat.asked = 0
        FocusShadow.focused = node(Rect(20, 40, 380, 100), "android.widget.EditText", edit = true, focus = true)
        waited(down(KeyEvent.KEYCODE_A))
        later(1)
        assertEquals(0, chat.asked)
    }

    @Test fun aKeyEndsTheHidingAtOnce() {
        show(box())
        val chat = LoopingChat()
        chat.focus()
        for (i in 1..20) { if (mode == SHOW_MODE_HIDDEN) break; call("accept", key, Change.CONTENT, SystemClock.uptimeMillis()); later(50) }
        assertEquals(SHOW_MODE_HIDDEN, mode)
        assertTrue(service.updatePrefs.contains(HIDING))
        waited(down(KeyEvent.KEYCODE_A))
        assertEquals(SHOW_MODE_AUTO, mode)
        assertFalse(service.updatePrefs.contains(HIDING))
    }

    /** The phone restarted while the keyboard was hidden or allowed. */
    @Test fun whatWasSetBeforeARestartIsUndone() {
        show(box())
        for ((mark, before) in listOf(RAISED to SHOW_MODE_IGNORE_HARD_KEYBOARD, HIDING to SHOW_MODE_HIDDEN)) {
            service.updatePrefs.edit().putBoolean(mark, true).commit()
            service.softKeyboardController.setShowMode(before)
            call("undoRaise")
            assertEquals(mark, SHOW_MODE_AUTO, mode)
            assertFalse(mark, service.updatePrefs.contains(mark))
        }
    }

    /** Gboard's round button floats far above its thin bar. */
    @Test @Config(sdk = [30, 35]) fun aFloatingButtonIsNoKeyboard() {
        show(box(), keyboard = 60)
        val shown = FocusShadow.shown
        fun height(vararg more: Rect): Int {
            FocusShadow.shown = { shown().onEach { window ->
                if (window.type != AccessibilityWindowInfo.TYPE_INPUT_METHOD) return@onEach
                val region = Region(0, 831, 411, 891)
                more.forEach { region.op(it, Region.Op.UNION) }
                shadowOf(window).setBoundsInScreen(region.bounds)
                ReflectionHelpers.callInstanceMethod<Unit>(window, "setRegionInScreen", ClassParameter.from(Region::class.java, region))
            } }
            return call("keyboardHeight") as Int
        }
        assertEquals(60, height())
        assertEquals(60, height(Rect(8, 400, 64, 456)))
        assertEquals(360, height(Rect(0, 531, 411, 831)))
        assertEquals(360, height(Rect(0, 531, 411, 831), Rect(8, 400, 64, 456)))
    }

    @Test fun aRefusalIsShownAndLeavesNothingBehind() {
        show(box())
        service.softKeyboardController.setShowMode(SHOW_MODE_HIDDEN)
        assertEquals(false, call("raiseKeyboard"))
        assertFalse(service.updatePrefs.contains(RAISED))
        Diagnostics.raised(false)
        assertTrue(Diagnostics.keyboardRefused)
        assertTrue(lastTouch().contains("허용하지 않음"))
        service.softKeyboardController.setShowMode(SHOW_MODE_AUTO)
        assertEquals(true, call("raiseKeyboard"))
        assertEquals(SHOW_MODE_IGNORE_HARD_KEYBOARD, mode)
        Diagnostics.raised(true)
        assertFalse(Diagnostics.keyboardRefused)
    }

    @Test fun theHintIsNotShownForTheSettingATouchTurnedOn() {
        show(box())
        Settings.Secure.putInt(service.contentResolver, "show_ime_with_hard_keyboard", 1)
        assertEquals(true, service.keyboardShownByAndroid())
        service.updatePrefs.edit().putBoolean(RAISED, true).commit()
        assertEquals(false, service.keyboardShownByAndroid())
    }

    @Test fun theDiagnosisKeepsWhenTouchesWereWatched() {
        fun report() = Diagnostics.report(true, KeyboardStatus(true, ""), 1, "1")
        Diagnostics.watchingTouch = true
        assertFalse(report().contains("마지막 감지"))
        Diagnostics.watchingTouch = false
        assertTrue(Regex("입력란 터치 감지 중 아니오 \\(마지막 감지 [0-9:]{8}~[0-9:]{8}\\)").containsMatchIn(report()))
    }

    @Test fun theTouchWaitsUntilAndroidDroppedTheLayer() {
        for (gone in listOf(100L, null)) {
            show(box())
            val rest = FocusShadow.shown
            FocusShadow.shown = {
                rest() + window(9, AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY, boxRect, 4, null, false)
                    .also { shadowOf(it).setTitle(TOUCH_LAYER) }
            }
            val before = gestures
            call("touched", BoxTouch(200f, 730f, 200f, 730f, 60, false))
            later(gone ?: 350)
            assertEquals(before, gestures)
            if (gone != null) FocusShadow.shown = rest
            later(60)
            assertEquals(before + 1, gestures)
            later(1_000)
            assertEquals(before + 1, gestures)
        }
    }

    @Test fun aTouchIsNotPassedOnToAnotherApp() {
        for (front in listOf("com.other", app, null)) {
            show(box())
            val rest = FocusShadow.shown
            FocusShadow.shown = {
                rest() + window(9, AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY, boxRect, 4, null, false)
                    .also { shadowOf(it).setTitle(TOUCH_LAYER) }
            }
            val before = gestures
            call("touched", BoxTouch(200f, 730f, 200f, 730f, 60, false))
            root.packageName = front
            FocusShadow.shown = rest
            later(1_000)
            assertEquals(if (front == "com.other") before else before + 1, gestures)
        }
    }

    private var clicks = 0

    /** A chat whose box sits at [top]. [sent] is what a click on Send does, and what it reports. */
    private fun chat(top: Int, focus: Boolean, words: String?, vararg more: AccessibilityNodeInfo,
        sent: () -> Boolean = { chat(700, false, null); true }): AccessibilityNodeInfo {
        val go = button(Rect(320, top, 380, top + 60)).apply { contentDescription = "Send" }
        shadowOf(go).setOnPerformActionListener { action, _ ->
            if (action != AccessibilityNodeInfo.ACTION_CLICK) true else { clicks++; sent() }
        }
        val field = node(Rect(20, top, 310, top + 60), "android.widget.EditText", edit = true, focus = focus).apply { text = words }
        show(node(Rect(20, 60, 380, 110), "android.widget.EditText", edit = true), *more, field, go)
        FocusShadow.focused = field.takeIf { focus }
        return field
    }

    private fun press(): ShortcutHistory.Entry {
        val ticket = Diagnostics.history.record(app, true, ShortcutKey.ENTER, KeyModifiers(true, false, false, false, false), true, false, "처리 대기")!!
        get<AtomicLong>("inputRevision").incrementAndGet()
        call("queueShortcut", key, Shortcut.SEND, ticket)
        return ticket
    }

    private fun typeKey() { get<AtomicLong>("inputRevision").incrementAndGet() }

    /** Clicks on Send, the outcome of the press, and whether it is listed as failed. */
    private fun result(ticket: ShortcutHistory.Entry): Triple<Int, String, Boolean> {
        later(3_000)
        return Triple(clicks, Diagnostics.history.snapshot().first { it.id == ticket.id }.outcome,
            Diagnostics.history.failedSends().any { it.id == ticket.id }).also { clicks = 0; NodeShadow.newDraft = null }
    }

    private val emptied = "전송 후 입력칸 비움 확인"
    private val unseen = "전송 누름 · 결과 확인 못 함"
    private fun remember(top: Int?, box: AccessibilityNodeInfo = root.getChild(root.childCount - 2)) {
        get<MutableMap<WindowKey, Field>>("memory").apply {
            clear()
            if (top != null) put(key, Field(box.viewIdResourceName, 20, top, 310, top + 60, type = "android.widget.EditText", pkg = app)
                .also { it.node = box.field().node })
        }
    }

    @Test fun aSendIsPressedOnceAndNeverAgainLater() {
        chat(400, true, "hi")
        assertEquals(Triple(1, emptied, false), result(press()))
        // By then it could be another conversation with its own draft.
        chat(400, false, "hi")
        remember(null)
        val ticket = press()
        later(200)
        chat(400, true, "hi")
        assertEquals(Triple(0, "입력란을 확인할 수 없음", true), result(ticket))
    }

    @Test fun aBoxThatLostTheFocusAndCameDownIsStillSentFrom() {
        chat(700, false, "hi")
        remember(640)
        assertEquals(Triple(1, emptied, false), result(press()))
        // It never goes up by itself, and another box may look just the same.
        chat(700, false, "hi")
        remember(720)
        assertEquals(0, result(press()).first)
        chat(700, false, "hi")
        remember(640, box())
        assertEquals(0, result(press()).first)
    }

    @Test fun theComposerIsNotSentForAnEditBoxInTheChat() {
        var saved = 0
        fun mainSent(now: Int?, last: Int, shown: Boolean, id: String?, scrolls: Boolean, save: Boolean = false): Int {
            val rows = node(Rect(0, 110, 411, 700), "android.widget.ScrollView").apply { isScrollable = scrolls }
            repeat(50) { shadowOf(rows).addChild(node(Rect(0, 110 + it, 411, 130 + it), "android.widget.TextView")) }
            val edit = node(Rect(20, now ?: 0, 310, (now ?: 0) + 60), "android.widget.EditText", edit = true)
                .apply { text = "edit"; isVisibleToUser = shown; viewIdResourceName = id }
            if (now != null) shadowOf(rows).addChild(edit)
            if (save) shadowOf(rows).addChild(button(Rect(320, now!!, 380, now + 60)).apply { contentDescription = "Send" }.also {
                shadowOf(it).setOnPerformActionListener { action, _ -> if (action == AccessibilityNodeInfo.ACTION_CLICK) saved++; true }
            })
            chat(700, false, "main", rows).viewIdResourceName = id
            remember(last, edit)
            return result(press()).first
        }
        for (id in listOf(null, "app:id/box")) for (scrolls in listOf(true, false)) for (last in listOf(300, 600, 640, 690)) {
            assertEquals("gone $id $scrolls $last", 0, mainSent(null, last, false, id, scrolls))
            for (now in listOf(last - 40, last, last + 9))
                assertEquals("in view $id $scrolls $last", 0, mainSent(now, last, true, id, scrolls))
            assertEquals("out of view $id $scrolls $last", 0, mainSent(last - 100, last, false, id, scrolls))
        }
        assertEquals(0, saved)
        assertEquals(0, mainSent(600, 600, true, null, scrolls = true, save = true))
        assertEquals(1, saved)
        // The message box has its new top and its old bottom for a moment.
        val edit = node(Rect(20, 620, 310, 680), "android.widget.EditText", edit = true).apply { text = "edit" }
        chat(700, false, "main", edit).apply { setBoundsInScreen(Rect(20, 700, 310, 660)); isVisibleToUser = false }
        remember(600, edit)
        assertEquals(0, result(press()).first)
        // Only a strip of the box used last still shows, behind the message box.
        for (top in listOf(735, 749, 759)) {
            val strip = node(Rect(20, top, 310, 760), "android.widget.EditText", edit = true).apply { text = "edit" }
            chat(700, false, "main", strip)
            remember(600, strip)
            assertEquals("$top", 0, result(press()).first)
        }
        // Behind the message box in use it is no reason not to send.
        val behind = node(Rect(20, 680, 310, 740), "android.widget.EditText", edit = true).apply { text = "edit" }
        chat(700, true, "main", behind)
        assertEquals(1, result(press()).first)
    }

    @Test fun aBoxFocusedByTheAppAfterThePressIsNotSent() {
        // The press comes right before the focus is given, or while it is.
        var last = 0
        for (same in listOf(false, true)) for (before in listOf(false, true)) {
            Diagnostics.attempts.count(Long.MAX_VALUE) // Forgets the other tests, there is a limit for each minute.
            val field = chat(700, false, "main")
            if (same) remember(700) else remember(300, box())
            var focused = 0
            var looks = 0
            var ticket: ShortcutHistory.Entry? = null
            shadowOf(field).setOnPerformActionListener { action, _ ->
                if (action == AccessibilityNodeInfo.ACTION_FOCUS) {
                    if (focused++ == 0 && !before) last = looks
                    field.isFocused = true
                    FocusShadow.focused = field
                    if (!before && ticket == null) ticket = press()
                }
                true
            }
            get<FocusCycle>("cycle").reset()
            NodeShadow.onRefresh = { if (it.text?.toString() == "main" && ++looks == last && before) ticket = press() }
            call("wakeForeground")
            for (i in 1..100) if (ticket == null) later(20)
            NodeShadow.onRefresh = {}
            assertEquals("$same $before", before, focused == 0)
            assertEquals("$same $before", if (same) 1 else 0, result(ticket!!).first)
        }
    }

    @Test fun aFocusTheAppGaveJustBeforeThePressIsNotFollowed() {
        // A web page takes a moment to follow, so the box may have the focus at once or later.
        for (same in listOf(false, true)) for (atOnce in listOf(true, false)) for (wait in listOf(20L, 300L, 900L, 1_100L)) {
            Diagnostics.attempts.count(Long.MAX_VALUE)
            val field = chat(700, false, "main")
            if (same) remember(700) else remember(300, box())
            fun follow() {
                field.isFocused = true
                FocusShadow.focused = field
            }
            var given = 0L
            shadowOf(field).setOnPerformActionListener { action, _ ->
                if (action == AccessibilityNodeInfo.ACTION_FOCUS && given == 0L) {
                    given = SystemClock.uptimeMillis()
                    if (atOnce) follow()
                }
                true
            }
            get<FocusCycle>("cycle").reset()
            call("wakeForeground")
            for (i in 1..100) if (given == 0L) later(5)
            later(minOf(wait, 100L))
            follow()
            later(given + wait - SystemClock.uptimeMillis())
            assertEquals("$same $atOnce $wait", if (same || wait > 1_000) 1 else 0, result(press()).first)
        }
    }

    @Test fun aCheckThatWasDueLetsThePressGoFirst() {
        for (same in listOf(false, true)) {
            Diagnostics.attempts.count(Long.MAX_VALUE)
            val field = chat(700, false, "main")
            if (same) remember(700) else remember(300, box())
            var asked = false
            shadowOf(field).setOnPerformActionListener { action, _ ->
                if (action == AccessibilityNodeInfo.ACTION_FOCUS) asked = true
                true
            }
            get<FocusCycle>("cycle").apply { reset(); event(key, Change.CONTENT, SystemClock.uptimeMillis()) }
            val ticket = press()
            SystemClock.sleep(500)
            call("inspect", key, get<AtomicLong>("revision").get())
            assertFalse(asked)
            assertEquals("$same", if (same) 1 else 0, result(ticket).first)
        }
    }

    @Test fun aShortcutThatWasDroppedHoldsUpNothing() {
        chat(700, true, "hi")
        press()
        call("cancelPending")
        call("wakeForeground")
        repeat(5) {
            repeat(50) { if (!main.isIdle) main.runOneTask() }
            assertTrue(main.isIdle)
            SystemClock.sleep(500)
        }
        assertEquals(0, clicks)
    }

    @Test fun aHintIsNoDraft() {
        // The hint of an empty box is read as its text, and is then replaced by what was typed.
        chat(700, true, "Ask").apply { isShowingHintText = true }
        assertEquals("입력칸 비어 있음", result(press()).second)
        val field = chat(700, true, "Ask").apply { isShowingHintText = true }
        NodeShadow.onRefresh = { if (it.isEditable && it.text != null) { it.isShowingHintText = false; it.text = "ok" } }
        assertEquals(1, result(press()).first)
        NodeShadow.onRefresh = {}
        assertTrue(field.isEditable)
    }

    @Test fun aWrapperThatLooksLikeABoxDoesNotStopTheSend() {
        // The same size, a little larger, and with the button in a row of its own below the text.
        for ((r, top) in listOf(Rect(20, 700, 310, 760) to 700, Rect(0, 690, 411, 770) to 700, Rect(0, 690, 411, 810) to 760)) {
            for (focus in listOf(true, false)) {
                val go = button(Rect(320, top, 380, top + 40)).apply { contentDescription = "Send" }
                shadowOf(go).setOnPerformActionListener { action, _ -> if (action == AccessibilityNodeInfo.ACTION_CLICK) clicks++; true }
                val field = node(Rect(20, 700, 310, 760), "android.widget.EditText", edit = true, focus = focus).apply { text = "hi" }
                show(node(r, "android.widget.EditText", edit = true).also { shadowOf(it).addChild(field) }, go)
                FocusShadow.focused = field.takeIf { focus }
                remember(700, field)
                assertEquals("$r $focus", 1, result(press()).first)
            }
        }
    }

    @Test fun anOverdueCheckDoesNotHoldUpAPress() {
        Diagnostics.attempts.count(Long.MAX_VALUE)
        chat(700, false, "hi")
        remember(700)
        get<FocusCycle>("cycle").reset()
        call("wakeForeground")
        main.idle()
        SystemClock.sleep(1_700)
        press()
        repeat(50) { main.runOneTask() }
        assertEquals(1, clicks)
        clicks = 0
        later(3_000)
    }

    @Test fun anotherDraftInTheSamePlaceIsNotSent() {
        for (focus in listOf(true, false)) for (now in listOf("other", "", null)) {
            chat(700, focus, "hi there")
            remember(700)
            // It changes right before the last look at it.
            var looks = 0
            NodeShadow.onRefresh = { if (it.text?.toString() == "hi there" && ++looks == 3) NodeShadow.newDraft = now }
            assertEquals("$focus $now", if (now == null) 1 else 0, result(press()).first)
            NodeShadow.onRefresh = {}
        }
        // The first look may be an old one.
        for (old in listOf("", "h", "hi ther")) for (focus in listOf(true, false)) {
            chat(700, focus, old)
            remember(700)
            NodeShadow.newDraft = "hi there"
            assertEquals("$old $focus", 1, result(press()).first)
            chat(700, focus, "other")
            remember(700)
            NodeShadow.newDraft = "hi there"
            assertEquals("$focus", 0, result(press()).first)
        }
    }

    @Test fun aTapIsNeverRepeatedAndItsOutcomeIsUnknownToo() {
        fun tap(after: () -> Unit): Triple<Int, String, Boolean> {
            chat(700, true, "hi", sent = { false })
            val ticket = press()
            later(400)
            val before = gestures
            later(200)
            assertEquals(before + 1, gestures)
            after()
            return result(ticket).also { assertEquals(before + 1, gestures) }
        }
        assertEquals(Triple(1, unseen, false), tap { show() })
        assertEquals(Triple(1, unseen, false), tap { call("cancelPending") })
        assertEquals(Triple(1, unseen, false), tap { typeKey(); chat(700, true, "n") })
        assertEquals(Triple(1, "클릭 실패 응답 · 탭 후 입력칸 비움 확인", false), tap { chat(700, true, null) })
        assertTrue(tap {}.third)
    }

    @Test fun aSentMessageIsNotListedAsFailed() {
        fun outcome(after: () -> Unit): Triple<Int, String, Boolean> {
            chat(700, true, "hi")
            val ticket = press()
            later(100)
            after()
            return result(ticket)
        }
        assertEquals(Triple(1, emptied, false), outcome {})
        assertEquals(Triple(1, unseen, false), outcome { show() }) // The box is gone.
        assertEquals(Triple(1, unseen, false), outcome { FocusShadow.shown = { emptyList() } })
        assertEquals(Triple(1, unseen, false), outcome { root.packageName = "com.other" })
        assertEquals(Triple(1, unseen, false), outcome { set("attached", false) })
        assertEquals(Triple(1, unseen, false), outcome { call("cancelPending") })
        // The next message, and then a box that is still empty.
        assertEquals(Triple(1, unseen, false), outcome { typeKey(); chat(700, true, "n") })
        assertEquals(Triple(1, emptied, false), outcome { typeKey() })
        FocusShadow.shown = { error("unreadable") }
        val ticket = Diagnostics.history.record(app, true, ShortcutKey.ENTER, KeyModifiers(true, false, false, false, false), true, false, "")!!
        call("queueShortcut", key, Shortcut.SEND, ticket)
        assertEquals(Triple(0, "단축키 동작 오류", true), result(ticket))
    }

    /** Hidden keyboard apps hear of the change late, so it is made while the keyboard is still there. */
    @Test fun aSentMessageTakesTheKeyboardDownAtOnce() {
        fun state(accepted: Boolean, up: Boolean = true, typed: Boolean = false, drops: Boolean = true): KeyboardGate.State {
            if (::service.isInitialized) get<MutableSet<String>>("dropsFocus").run { clear(); if (drops) add(app) }
            chat(700, true, "hi", sent = { if (typed) set("typedAt", SystemClock.uptimeMillis()); accepted })
            if (up) screen(keyboard = 900)
            remember(700)
            gate.hold()
            assertEquals(true, call("raiseKeyboard"))
            val ticket = press()
            later(50)
            assertEquals("$accepted $up $typed " + Diagnostics.history.snapshot().first { it.id == ticket.id }.outcome, 1, clicks)
            return gate.state.also { worker().removeCallbacksAndMessages(null); set("pendingSend", null); call("lowerKeyboard"); clicks = 0 }
        }
        show(box())
        assertEquals(KeyboardGate.State.HELD, state(true))
        // The box keeps the focus there, so the next letters may come at once.
        assertEquals(KeyboardGate.State.OPEN, state(true, drops = false))
        assertEquals(KeyboardGate.State.HELD, state(true))
        assertFalse(get<Boolean>("untold"))
        // A tap may follow, and the button must stay where it is.
        assertEquals(KeyboardGate.State.OPEN, state(false))
        // The next message is being typed already, and the change would garble it.
        assertEquals(KeyboardGate.State.OPEN, state(true, typed = true))
        assertEquals(KeyboardGate.State.OPEN, state(true, up = false))
    }

    @Test fun whatAnAppDoesWithTheFocusAfterSendingIsLearned() {
        for (drops in listOf(true, false, true)) {
            chat(700, true, "hi", sent = { chat(700, !drops, null); true })
            remember(700)
            gate.hold()
            assertEquals(1, result(press()).first)
            assertEquals(drops, app in get<MutableSet<String>>("dropsFocus"))
        }
        // This app gave the focus back itself.
        show(box())
        FocusShadow.focused = node(boxRect, "android.widget.EditText", edit = true, focus = true)
        for (refocused in listOf(false, true)) {
            call("learnSend", key, refocused)
            assertEquals(refocused, app in get<MutableSet<String>>("dropsFocus"))
        }
    }

    @Test fun aFingerDuringTheSendCheckKeepsTheKeyboard() {
        show(box())
        for (finger in listOf(true, false)) {
            get<MutableSet<String>>("dropsFocus") += app
            chat(700, true, "hi", sent = { true })
            screen(keyboard = 900)
            remember(700)
            gate.hold()
            assertEquals(true, call("raiseKeyboard"))
            press()
            later(300)
            assertEquals(KeyboardGate.State.HELD, gate.state)
            if (finger) assertEquals(true, call("raiseKeyboard")) else gate.open(0L)
            screen(keyboard = 900)
            later(300)
            assertEquals(if (finger) KeyboardGate.State.OPEN else KeyboardGate.State.HELD, gate.state)
            worker().removeCallbacksAndMessages(null)
            set("pendingSend", null)
            call("lowerKeyboard")
        }
        clicks = 0
    }

    @Test fun theCheckAfterLoweringDoesNotPutOffOneThatIsDue() {
        for (due in listOf(0L, 1_500L, null)) {
            show(box())
            worker().removeCallbacksAndMessages(null)
            val cycle = get<FocusCycle>("cycle")
            gate.hold()
            assertEquals(true, call("raiseKeyboard"))
            call("lowerKeyboard")
            cycle.pause()
            later(690)
            cycle.pause()
            if (due != null) cycle.run { reset(key); ReflectionHelpers.setField(this, "due", SystemClock.uptimeMillis() + 200 + due) }
            val before = cycle.due
            later(20)
            assertEquals("$due", due == 0L, cycle.due == before)
        }
    }

    @Test fun theBoxKeepsTheFocusForTheNextLetters() {
        for (focus in listOf(true, false)) for (accepted in listOf(true, false)) for (open in listOf(false, true)) for (shown in listOf(true, false)) {
            var focused = 0
            var left = false
            val field = chat(700, focus, "hi", sent = { left = true; accepted })
            // The page may also not show where the focus went.
            NodeShadow.onRefresh = { if (left) it.isFocused = shown && it.contentDescription == "Send" }
            shadowOf(field).setOnPerformActionListener { action, _ ->
                if (action == AccessibilityNodeInfo.ACTION_FOCUS) focused += clicks
                true
            }
            remember(700)
            if (open) gate.open(SystemClock.uptimeMillis()) else gate.hold()
            press()
            later(50)
            assertEquals(if (focus && accepted && !open && shown) 1 else 0, focused)
            NodeShadow.onRefresh = {}
            result(press())
        }
        // A login box the app opened keeps it.
        var focused = 0
        val login = node(Rect(20, 300, 310, 360), "android.widget.EditText", edit = true, focus = true)
        NodeShadow.onRefresh = { if (FocusShadow.focused === login && it !== login) it.isFocused = false }
        shadowOf(chat(700, true, "hi", sent = { FocusShadow.focused = login; true })).setOnPerformActionListener { action, _ ->
            if (action == AccessibilityNodeInfo.ACTION_FOCUS) focused++
            true
        }
        gate.hold()
        press()
        later(50)
        assertEquals(0, focused)
    }

    @Test fun aSecondPressIsNotAFailure() {
        // While the first is being checked.
        chat(700, true, "hi")
        val first = press()
        later(100)
        val second = press()
        assertEquals(Triple(1, "이전 전송 확인 중", false), result(second))
        assertEquals(Triple(0, emptied, false), result(first))
        // Before the first did anything.
        chat(700, true, "hi")
        val early = press()
        val late = press()
        assertEquals(Triple(1, emptied, false), result(late))
        assertFalse(result(early).third)
    }

    @Test fun aPressThatSentNothingIsListedAsFailed() {
        chat(700, true, "hi", sent = { true })
        assertEquals(Triple(1, "전송 확인 실패 · 입력칸에 내용 남음", true), result(press()))
        chat(700, true, "hi", sent = { true })
        val pressed = press()
        later(100)
        press()
        assertEquals(Triple(1, "전송 확인 실패 · 입력칸에 내용 남음", true), result(pressed))
        // A refused click is tapped once more, unless anything happened since.
        fun taps(change: () -> Unit): Int {
            chat(700, true, "hi", sent = { false })
            val ticket = press()
            later(100)
            val before = gestures
            change()
            assertTrue(result(ticket).third)
            return gestures - before
        }
        assertEquals(1, taps {})
        assertEquals(0, taps { typeKey() })
        assertEquals(0, taps { NodeShadow.newDraft = "other" })
        assertEquals(0, taps { call("cancelPending") })
    }

    @Test fun aLongChatIsNotReadBeforeSending() {
        for (scrolls in listOf(true, false)) for (focus in listOf(true, false)) {
            val rows = node(Rect(0, 110, 411, 690), "android.widget.ScrollView").apply { isScrollable = scrolls }
            repeat(900) { shadowOf(rows).addChild(node(Rect(0, 110 + it, 411, 130 + it), "android.widget.TextView")) }
            var reads = 0
            chat(700, focus, "hi", rows, sent = { reads = NodeShadow.reads; true })
            remember(640)
            NodeShadow.reads = 0
            assertTrue(result(press()).third)
            assertTrue("$scrolls $focus $reads", reads in 1 until 100)
        }
    }

    @Test fun aPageThatIsStillMovingIsReadAgainBeforeTheOnlyClick() {
        fun moving(draft: String, settle: () -> Unit): Triple<Int, String, Boolean> {
            val field = chat(700, false, "hi")
            remember(640)
            // The box has its new top and its old bottom, and is not shown for now.
            field.setBoundsInScreen(Rect(20, 700, 310, 640))
            field.isVisibleToUser = false
            var looks = 0
            NodeShadow.onRefresh = {
                if (it.className == root.className && ++looks == 3) {
                    field.setBoundsInScreen(Rect(20, 700, 310, 760))
                    field.isVisibleToUser = true
                    field.text = draft
                    settle()
                }
            }
            return result(press()).also { NodeShadow.onRefresh = {} }
        }
        assertEquals(Triple(1, emptied, false), moving("hi") {})
        // Another conversation, a key or another window in between.
        assertEquals(0, moving("other") {}.first)
        assertEquals(0, moving("hi") { typeKey() }.first)
        assertEquals(0, moving("hi") { set("attached", false); get<AtomicLong>("session").incrementAndGet() }.first)
    }

    @Test fun theKeyboardStaysUpWhileAPageLeavesTheBoxOut() {
        fun lost(ago: Long): KeyboardGate.State {
            gate.open(SystemClock.uptimeMillis())
            gate.closed(SystemClock.uptimeMillis(), showing = true)
            set("lostAt", SystemClock.uptimeMillis() - ago)
            call("inspect", key, get<AtomicLong>("revision").get())
            return gate.state
        }
        show(keyboard = 300)
        assertEquals(KeyboardGate.State.OPEN, lost(1_000))
        assertEquals(KeyboardGate.State.HELD, lost(2_000))
        // The box is there and really lost the focus.
        show(box(), keyboard = 300)
        assertEquals(KeyboardGate.State.OPEN, lost(200))
        assertEquals(KeyboardGate.State.HELD, lost(300))
        // The box is back, and only the whole read shows it.
        show(node(boxRect, "android.widget.EditText", edit = true, focus = true), keyboard = 300)
        assertEquals(KeyboardGate.State.OPEN, lost(3_000))
        assertEquals(0L, get<Long>("lostAt"))
    }

    @Test fun aPageThatLeavesTheBoxOutIsNotReadNonstop() {
        show(keyboard = 300)
        var asked = 0
        val cycle = get<FocusCycle>("cycle")
        for ((ago, state) in listOf(100L to KeyboardGate.State.OPEN, 1_000L to KeyboardGate.State.OPEN, 2_000L to KeyboardGate.State.HELD)) {
            cycle.reset(key)
            cycle.event(key, Change.CONTENT, SystemClock.uptimeMillis() - 5_000) // Its deadline is long over.
            gate.open(SystemClock.uptimeMillis())
            gate.closed(SystemClock.uptimeMillis(), showing = true)
            set("lostAt", SystemClock.uptimeMillis() - ago)
            // By then the box is there again, only without the focus. It must not get it in the same moment.
            if (state == KeyboardGate.State.HELD) shadowOf(root).addChild(
                box().apply { shadowOf(this).setOnPerformActionListener { _, _ -> asked++; true } })
            call("inspect", key, get<AtomicLong>("revision").get())
            assertEquals(state, gate.state)
            assertEquals(0, asked)
            assertTrue(cycle.due!! >= SystemClock.uptimeMillis() + 400)
        }
    }

    @Test fun theKeyboardStaysDownIfAnotherAppCameUp() {
        fun other(front: Boolean = true) = listOf(window(9, AccessibilityWindowInfo.TYPE_APPLICATION, Rect(0, 0, 411, 891), 5,
            node(Rect(0, 0, 411, 891), "android.widget.FrameLayout").apply { packageName = "com.other" }, front))
        fun touch() = call("touched", BoxTouch(200f, 730f, 200f, 730f, 60, false))
        // Between the touch and the keyboard.
        show(box())
        touch()
        gestureOver()
        later(50)
        FocusShadow.shown = ::other
        Diagnostics.raised(false)
        later(60)
        assertEquals(SHOW_MODE_AUTO, mode)
        // Not even tried, or this would be false again.
        assertTrue(Diagnostics.keyboardRefused)
        Diagnostics.raised(true)
        // Right after it was allowed.
        show(box())
        touch()
        gestureOver()
        later(100)
        assertEquals(SHOW_MODE_IGNORE_HARD_KEYBOARD, mode)
        FocusShadow.shown = ::other
        later(20)
        assertEquals(SHOW_MODE_AUTO, mode)
        // Before the touch was passed on: it goes nowhere, and no key waits for it.
        show(box())
        val chat = FocusShadow.shown
        FocusShadow.shown = { chat() + window(10, AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY, boxRect, 6, null, false)
            .apply { shadowOf(this).setTitle(TOUCH_LAYER) } }
        val before = gestures
        touch()
        FocusShadow.shown = ::other
        later(20)
        assertEquals(before, gestures)
        assertTrue(waited(down(KeyEvent.KEYCODE_A)) < 200)
    }

    private fun gestureOver() {
        val last = shadowOf(service).gesturesDispatched.last()
        last.callback().onCompleted(last.description())
    }

    @Test fun aBoxThatMovesDuringTheLookIsStillSentFromOnce() {
        // Its last step comes at any of the looks at it.
        for (step in 1..6) {
            val field = chat(700, false, "hi")
            remember(640)
            field.setBoundsInScreen(Rect(20, 690, 310, 750))
            var looks = 0
            NodeShadow.onRefresh = {
                if (it.text?.toString() == "hi" && ++looks == step) it.setBoundsInScreen(Rect(20, 700, 310, 760))
            }
            val sent = result(press())
            NodeShadow.onRefresh = {}
            assertEquals("$step", Triple(1, emptied, false), sent)
        }
        // Another draft came with it, or a key.
        for (key in listOf(true, false)) for (step in 2..3) {
            val field = chat(700, false, "hi")
            remember(640)
            field.setBoundsInScreen(Rect(20, 690, 310, 750))
            var looks = 0
            NodeShadow.onRefresh = {
                if (it.isEditable && it.text != null && ++looks == step) {
                    it.setBoundsInScreen(Rect(20, 700, 310, 760))
                    if (key) typeKey() else NodeShadow.newDraft = "other"
                }
            }
            val sent = result(press())
            NodeShadow.onRefresh = {}
            assertEquals("$key $step", 0, sent.first)
        }
        // Only the box was read anew, and its button seems to be where it was.
        val rows = node(Rect(0, 110, 411, 690), "android.widget.ScrollView").apply { isScrollable = true }
        repeat(900) { shadowOf(rows).addChild(node(Rect(0, 110 + it, 411, 130 + it), "android.widget.TextView")) }
        var reads = 0
        val go = button(Rect(320, 400, 380, 460)).apply { contentDescription = "Send" }
        shadowOf(go).setOnPerformActionListener { action, _ ->
            if (action == AccessibilityNodeInfo.ACTION_CLICK) { clicks++; reads = NodeShadow.reads; chat(700, false, null) }
            true
        }
        show(rows, node(Rect(20, 700, 310, 760), "android.widget.EditText", edit = true).apply { text = "hi" }, go)
        remember(400)
        NodeShadow.onRefresh = { if (it.contentDescription == "Send") it.setBoundsInScreen(Rect(320, 700, 380, 760)) }
        NodeShadow.reads = 0
        assertEquals(Triple(1, emptied, false), result(press()))
        NodeShadow.onRefresh = {}
        assertTrue("$reads", reads in 1 until 100)
        // The button follows a little later.
        chat(700, false, "hi", rows)
        val late = button(Rect(320, 400, 380, 460)).apply { contentDescription = "Send" }
        shadowOf(late).setOnPerformActionListener { action, _ ->
            if (action == AccessibilityNodeInfo.ACTION_CLICK) { clicks++; reads = NodeShadow.reads; chat(700, false, null) }
            true
        }
        show(rows, node(Rect(20, 700, 310, 760), "android.widget.EditText", edit = true).apply { text = "hi" }, late)
        remember(400)
        var roots = 0
        NodeShadow.onRefresh = { if (it.className == root.className && ++roots == 3) late.setBoundsInScreen(Rect(320, 700, 380, 760)) }
        NodeShadow.reads = 0
        assertEquals(Triple(1, emptied, false), result(press()))
        NodeShadow.onRefresh = {}
        assertTrue("$reads", reads in 1 until 100)
    }

    @Test fun theLayerIsBackRightAfterASwipe() {
        show(node(boxRect, "android.widget.EditText", edit = true, focus = true))
        FocusShadow.focused = root.getChild(0)
        set("messageBox", key to Field(null, 20, 700, 380, 760))
        call("placeLayer", key)
        assertTrue(layer.placed)
        call("touched", BoxTouch(200f, 730f, 200f, 500f, 900, true))
        later(59)
        assertFalse(layer.placed)
        // The app has its first part by now, so the rest goes there too. The next touch must not.
        later(1)
        assertTrue(layer.placed)
        gestureOver()
        later(1)
        assertTrue(layer.placed)
        assertEquals(KeyboardGate.State.HELD, gate.state)
        // A tap is over sooner, and nothing may cover it.
        call("touched", BoxTouch(200f, 730f, 200f, 730f, 60, false))
        later(99)
        assertFalse(layer.placed)
    }

    @Test fun theLayerFollowsABoxThatLostTheFocusToAScroll() {
        for (page in listOf(false, true)) {
            val field = node(Rect(20, 640, 380, 700), "android.widget.EditText", edit = true, focus = true)
            show(field, node(Rect(0, 0, 400, 600), "android.webkit.WebView"), keyboard = 60)
            FocusShadow.focused = root.getChild(0)
            call("refreshBox", key)
            assertEquals(640, get<Pair<WindowKey, Field>>("messageBox").second.top)
            // The scroll takes the focus, the bar closes and the box comes down.
            FocusShadow.focused = if (page) root.getChild(1) else null
            NodeShadow.onRefresh = {
                if (it.className.contains("EditText")) {
                    it.setBoundsInScreen(boxRect)
                    it.isFocused = false
                }
            }
            call("refreshBox", key)
            call("placeLayer", key)
            NodeShadow.onRefresh = {}
            assertEquals(boxRect.top, get<Pair<WindowKey, Field>>("messageBox").second.top)
            assertTrue(layer.placed)
            assertEquals(KeyboardGate.State.HELD, gate.state)
            // One that is hidden or not the message box any more says nothing.
            val here = get<Pair<WindowKey, Field>>("messageBox")
            for (gone in listOf(true, false)) {
                set("messageBox", if (gone) here else key to Field(null, 20, 300, 380, 360).also { it.node = 7 })
                NodeShadow.onRefresh = {
                    if (it.className.contains("EditText")) {
                        it.setBoundsInScreen(Rect(20, 500, 380, 560))
                        it.isVisibleToUser = !gone
                    }
                }
                call("refreshBox", key)
                NodeShadow.onRefresh = {}
                assertEquals("$gone", if (gone) boxRect.top else 300, get<Pair<WindowKey, Field>>("messageBox").second.top)
            }
            // Once the box is gone, its old node counts no more.
            set("messageBox", null)
            call("refreshBox", key)
            assertNull(get<Any?>("messageBox"))
        }
    }

    @Test fun theLayerStaysWhileALongPageIsOnlyPartlyRead() {
        // The last ones are read first, and the box comes after more than one look reads.
        for ((rows, hidden, stays) in listOf(Triple(1_600, false, true), Triple(1_600, true, false), Triple(10, false, false))) {
            show(node(boxRect, "android.widget.EditText", edit = true, focus = true))
            val field = root.getChild(0)
            FocusShadow.focused = field
            call("refreshBox", key)
            call("placeLayer", key)
            assertTrue(layer.placed)
            val left = Array(rows) { node(Rect(0, 100, 411, 120), "android.widget.TextView") }
            if (rows > 1_000) show(field, *left) else show(*left)
            NodeShadow.onRefresh = {
                if (it.isEditable) { it.isFocused = false; it.isVisibleToUser = !hidden; it.setBoundsInScreen(Rect(20, 500, 380, 560)) }
            }
            set("typedAt", -60_000L)
            get<FocusCycle>("cycle").apply {
                reset(key)
                event(key, Change.CONTENT, SystemClock.uptimeMillis() - 5_000)
            }
            Diagnostics.attempts.count(Long.MAX_VALUE)
            call("inspect", key, get<AtomicLong>("revision").get())
            NodeShadow.onRefresh = {}
            assertEquals("$rows $hidden", stays, layer.placed)
            assertEquals("$rows $hidden", if (stays) 500 else null, get<Pair<WindowKey, Field>?>("messageBox")?.second?.top)
        }
    }

    @Test fun aScrollMakesTheServiceFollowTheBox() {
        for (state in listOf(KeyboardGate.State.HELD, KeyboardGate.State.OPEN)) {
            show(box())
            if (state == KeyboardGate.State.OPEN) call("raiseKeyboard")
            set("followUntil", 0L)
            call("scrolled", AccessibilityEvent.obtain(AccessibilityEvent.TYPE_VIEW_SCROLLED), key)
            main.runOneTask()
            assertEquals(state == KeyboardGate.State.HELD, get<Long>("followUntil") > SystemClock.uptimeMillis())
        }
    }

    /** How often the change is repeated when the box gets the focus back [wait] ms after it was made. */
    private fun repeats(wait: Long, keyboard: Int = 0, reset: Boolean = false, tap: Boolean = false): Int {
        Diagnostics.attempts.count(Long.MAX_VALUE)
        show(box())
        set("typedAt", -60_000L)
        assertEquals(true, call("raiseKeyboard"))
        call("lowerKeyboard")
        if (reset) call("cancelPending")
        later(wait)
        val field = box()
        shadowOf(field).setOnPerformActionListener { _, _ -> true }
        show(field, keyboard = keyboard)
        set("typedAt", -60_000L)
        worker().removeCallbacksAndMessages(null)
        get<FocusCycle>("cycle").apply {
            reset(key)
            event(key, Change.CONTENT, SystemClock.uptimeMillis() - 5_000)
            if (tap) {
                ReflectionHelpers.setField(this, "target", field.field())
                ReflectionHelpers.setField(this, "stage", Action.TAP)
            }
        }
        val before = ModeShadow.changes
        val taps = gestures
        call("inspect", key, get<AtomicLong>("revision").get())
        assertEquals(if (tap) 1 else 0, gestures - taps)
        later(if (tap) 169 else 49)
        assertEquals(0, ModeShadow.changes - before)
        later(1)
        assertEquals(SHOW_MODE_AUTO, mode)
        assertEquals(KeyboardGate.State.HELD, gate.state)
        return (ModeShadow.changes - before) / 2
    }
    private fun worker() = get<Handler>("worker")
    private val gboard = "com.google.android.inputmethod.latin/com.android.inputmethod.latin.LatinIME"

    @Test fun theChangeIsRepeatedWhenTheBoxGetsTheFocusBack() {
        assertEquals(1, repeats(3_000))
        assertTrue(get("untold"))
        assertEquals(1, repeats(3_000, keyboard = 60)) // The bar is there, so the keyboard app was told.
        assertFalse(get("untold"))
        for (reset in listOf(false, true)) {
            assertEquals("$reset", 1, repeats(3_000, reset = reset))
            assertEquals("$reset", 0, repeats(13_000, reset = reset))
        }
    }

    private fun screen(keyboard: Int) {
        val rest = FocusShadow.shown
        val size = service.screenBounds()
        FocusShadow.shown = { rest().filter { it.type != AccessibilityWindowInfo.TYPE_INPUT_METHOD } + listOfNotNull(if (keyboard > 0) window(8, AccessibilityWindowInfo.TYPE_INPUT_METHOD,
            Rect(0, size.height - keyboard, size.width, size.height), 3, null, false) else null) }
    }

    /** The app may hide the keyboard right after sending, before the keyboard app hears of the change. */
    @Test fun aKeyboardThatComesBackAfterLoweringIsTakenDown() {
        fun look(keyboard: Int) { screen(keyboard); set("typedAt", -60_000L); call("follow"); later(1_300) }
        show(box())
        for (ime in listOf(gboard, "com.other/.Keyboard")) for (gone in listOf(true, false)) {
            val field = node(boxRect, "android.widget.EditText", edit = true, focus = true)
            show(field)
            FocusShadow.focused = field
            set("messageBox", key to field.field())
            Settings.Secure.putString(service.contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD, ime)
            worker().removeCallbacksAndMessages(null)
            gate.hold()
            set("typedAt", -60_000L)
            assertEquals(true, call("raiseKeyboard"))
            screen(900)
            call("lowerKeyboard")
            val before = ModeShadow.changes
            call("putDown")
            assertEquals(before, ModeShadow.changes) // It is still on its way down.
            if (gone) look(0)
            look(60) // Its bar, which is no keyboard.
            assertEquals("$ime $gone", before, ModeShadow.changes)
            screen(900)
            call("follow")
            later(300)
            assertEquals("$ime $gone", SHOW_MODE_HIDDEN, mode)
            look(0)
            assertEquals("$ime $gone", SHOW_MODE_AUTO, mode)
            assertTrue(gate.resting)
        }
    }

    @Test fun aTapTakesLongerToReachTheBox() = assertEquals(1, repeats(3_000, tap = true))

    @Test @Config(sdk = [29]) fun android10TellsEveryKeyboardAppAtOnce() {
        show(box())
        for (ime in listOf(gboard, "com.other/.Keyboard")) {
            Settings.Secure.putString(service.contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD, ime)
            assertEquals(ime, 0, repeats(3_000))
            assertEquals(ime, ime == gboard, get("mayReturn"))
        }
    }

    @Test fun aKeyboardThatWasNotToldYetGoesAgainWithEveryKeyboardApp() {
        for (ime in listOf(gboard, "com.other/.Keyboard")) for (wait in listOf(3_000L, 13_000L)) {
            show(box())
            Settings.Secure.putString(service.contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD, ime)
            set("typedAt", 0L)
            assertEquals(true, call("raiseKeyboard"))
            call("lowerKeyboard") // It is hidden by now.
            later(wait)
            assertEquals("$ime $wait", ime == gboard || wait < 12_000, get<Boolean>("mayReturn"))
            show(box(), keyboard = 900)
            set("typedAt", 0L)
            call("putDown")
            assertFalse(get<Boolean>("mayReturn"))
            assertEquals(SHOW_MODE_HIDDEN, mode)
            later(1_000)
            assertEquals(SHOW_MODE_AUTO, mode)
            assertEquals(KeyboardGate.State.HELD, gate.state)
        }
    }

    private fun down(code: Int, meta: Int = 0, repeat: Int = 0) =
        KeyEvent(SystemClock.uptimeMillis(), SystemClock.uptimeMillis(), KeyEvent.ACTION_DOWN, code, repeat, meta)
    private fun up(code: Int) = KeyEvent(0, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, code, 0)

    /** How long a key was held back. The clock of the service stands still meanwhile. */
    private fun waited(event: KeyEvent): Long {
        val start = System.nanoTime()
        assertFalse(call("onKeyEvent", event) as Boolean)
        return (System.nanoTime() - start) / 1_000_000
    }

    /** Gboard opens fully when Alt seems to be pressed alone. */
    @Test fun theAltOfAScrollShortcutNeverSeemsToBePressedAlone() {
        show(box())
        fun taken(event: KeyEvent) = call("onKeyEvent", event) as Boolean
        fun altDown(more: Int = 0) = taken(down(KeyEvent.KEYCODE_ALT_LEFT, KeyEvent.META_ALT_ON or KeyEvent.META_ALT_LEFT_ON or more))
        assertTrue(altDown())
        assertTrue(taken(down(KeyEvent.KEYCODE_DPAD_UP, KeyEvent.META_ALT_ON)))
        assertTrue(taken(up(KeyEvent.KEYCODE_DPAD_UP)))
        // Every other key goes through, and says itself that Alt is held.
        assertFalse(taken(down(KeyEvent.KEYCODE_TAB, KeyEvent.META_ALT_ON)))
        assertFalse(taken(up(KeyEvent.KEYCODE_TAB)))
        // Android waits for the release after Alt+Tab, and nothing may think that Alt is still held.
        assertFalse(taken(up(KeyEvent.KEYCODE_ALT_LEFT)))
        // The right one may switch the language, but not in Gboard.
        for (gboard in listOf(false, true)) {
            Settings.Secure.putString(service.contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD,
                if (gboard) "com.google.android.inputmethod.latin/.Ime" else "com.other/.Ime")
            assertEquals(gboard, taken(down(KeyEvent.KEYCODE_ALT_RIGHT, KeyEvent.META_ALT_ON or KeyEvent.META_ALT_RIGHT_ON)))
            assertFalse(taken(up(KeyEvent.KEYCODE_ALT_RIGHT)))
        }
        // Only for a shortcut that needs it, and only in a chosen app.
        assertFalse(altDown(KeyEvent.META_CTRL_ON))
        assertFalse(altDown(KeyEvent.META_META_ON))
        for (other in listOf(ShortcutSettings(scroll = false), ShortcutSettings(ctrl = true))) {
            set("options", other)
            assertFalse(altDown())
        }
        set("options", ShortcutSettings())
        set("touchOnly", false)
        assertFalse(altDown())
        set("touchOnly", true)
        set("packages", setOf("com.other"))
        assertFalse(altDown())
    }

    @Test fun theFirstLettersWaitForTheTouch() {
        show(box())
        assertTrue(waited(down(KeyEvent.KEYCODE_A)) < 200)
        waited(up(KeyEvent.KEYCODE_A))
        call("touched", BoxTouch(200f, 730f, 200f, 730f, 60, false))
        assertTrue(waited(down(KeyEvent.KEYCODE_C, KeyEvent.META_CTRL_ON)) < 200)
        assertTrue(waited(down(KeyEvent.KEYCODE_DPAD_LEFT)) < 200)
        // Android would let it go after 500 ms and repeat it after 400.
        assertTrue(waited(down(KeyEvent.KEYCODE_A)) in 290..390)
        assertTrue(waited(down(KeyEvent.KEYCODE_A, repeat = 1)) < 200)
        assertTrue(waited(up(KeyEvent.KEYCODE_A)) < 200)
        // The callback waits for the same thread as the key.
        later(100)
        assertTrue(waited(down(KeyEvent.KEYCODE_B)) < 200)
        later(1_000)
        assertEquals(SHOW_MODE_AUTO, mode) // Raising it now would lose letters.
        assertEquals(KeyboardGate.State.HELD, gate.state)
    }

    @Test fun aKeyStillDownFromBeforeShortensTheWait() {
        show(box())
        val held = down(KeyEvent.KEYCODE_A)
        waited(held)
        later(200)
        call("touched", BoxTouch(200f, 730f, 200f, 730f, 60, false))
        // Its release must come through before Android repeats it.
        assertTrue(waited(down(KeyEvent.KEYCODE_B)) in 40..200)
    }

    @Test @Config(sdk = [32]) fun olderAndroidHoldsNoKeyBack() {
        show(box())
        call("touched", BoxTouch(200f, 730f, 200f, 730f, 60, false))
        assertTrue(waited(down(KeyEvent.KEYCODE_A)) < 200)
        gestureOver()
        later(1)
        assertEquals(SHOW_MODE_IGNORE_HARD_KEYBOARD, mode)
    }

    @Test fun lettersAlsoWaitWhileTheKeyboardStartsAgain() {
        show(box())
        call("touched", BoxTouch(200f, 730f, 200f, 730f, 60, false))
        gestureOver()
        later(99)
        assertEquals(SHOW_MODE_AUTO, mode)
        later(1)
        assertEquals(SHOW_MODE_IGNORE_HARD_KEYBOARD, mode)
        assertTrue(waited(down(KeyEvent.KEYCODE_A)) >= 290)
        waited(up(KeyEvent.KEYCODE_A))
        show(box(), keyboard = 300)
        later(30)
        assertTrue(waited(down(KeyEvent.KEYCODE_B)) < 200)
    }

    @Test fun aLetterRightAfterTheTouchKeepsTheKeyboardDown() {
        show(box())
        call("touched", BoxTouch(200f, 730f, 200f, 730f, 60, false))
        gestureOver()
        assertTrue(waited(down(KeyEvent.KEYCODE_A)) < 200)
        later(1_000)
        assertEquals(SHOW_MODE_AUTO, mode)
        // The next touch raises it as usual.
        call("touched", BoxTouch(200f, 730f, 200f, 730f, 60, false))
        gestureOver()
        later(100)
        assertEquals(SHOW_MODE_IGNORE_HARD_KEYBOARD, mode)
    }

    @Test fun aSwipeOrAStaleTouchHoldsNoKeyBack() {
        show(box())
        call("touched", BoxTouch(200f, 730f, 200f, 500f, 60, true))
        assertTrue(waited(down(KeyEvent.KEYCODE_A)) < 200)
        waited(up(KeyEvent.KEYCODE_A))
        call("touched", BoxTouch(200f, 730f, 200f, 730f, 60, false))
        call("cancelPending") // Nothing is left that would end the wait.
        later(1_001)
        assertTrue(waited(down(KeyEvent.KEYCODE_A)) < 200)
    }

    @Test @Config(shadows = [LayerShadow::class]) fun aMouseOrPenGetsTheBoxToItself() {
        show()
        var pointer = 0
        val got = mutableListOf<BoxTouch>()
        val own = TouchLayer(service, { pointer++ }) { got += it }
        own.place(BoxBounds(20, 700, 380, 760))
        val view = TouchLayer::class.java.getDeclaredField("view").apply { isAccessible = true }.get(own) as View
        fun event(action: Int, tool: Int, source: Int, buttons: Int = 0) = MotionEvent.obtain(0, 50, action, 1,
            arrayOf(MotionEvent.PointerProperties().apply { id = 0; toolType = tool }),
            arrayOf(MotionEvent.PointerCoords().apply { x = 50f; y = 10f; pressure = 1f }), 0, buttons, 1f, 1f, 0, 0, source, 0)
        fun press(tool: Int, source: Int, buttons: Int = 0): BoxTouch? {
            got.clear()
            view.dispatchTouchEvent(event(MotionEvent.ACTION_DOWN, tool, source, buttons))
            if (buttons != 0) view.dispatchGenericMotionEvent(event(MotionEvent.ACTION_BUTTON_PRESS, tool, source, buttons))
            view.dispatchTouchEvent(event(MotionEvent.ACTION_UP, tool, source))
            return got.singleOrNull()
        }
        val mouse = InputDevice.SOURCE_MOUSE
        assertTrue(press(MotionEvent.TOOL_TYPE_FINGER, InputDevice.SOURCE_TOUCHSCREEN)!!.finger)
        assertFalse(press(MotionEvent.TOOL_TYPE_MOUSE, mouse, MotionEvent.BUTTON_PRIMARY)!!.finger)
        assertFalse(press(MotionEvent.TOOL_TYPE_FINGER, mouse, MotionEvent.BUTTON_PRIMARY)!!.finger) // Touchpad.
        assertFalse(press(MotionEvent.TOOL_TYPE_STYLUS, InputDevice.SOURCE_STYLUS)!!.finger)
        assertEquals(0, pointer)
        view.dispatchGenericMotionEvent(event(MotionEvent.ACTION_HOVER_ENTER, MotionEvent.TOOL_TYPE_STYLUS, InputDevice.SOURCE_STYLUS))
        assertEquals(1, pointer)
        // The window stays, open only where the mouse is.
        fun hole(): Any? {
            val mouse = TouchLayer::class.java.getDeclaredField("mouse").apply { isAccessible = true }.get(own)
            // What Android was told.
            assertEquals(mouse != null, LayerShadow.region != null)
            return mouse
        }
        press(MotionEvent.TOOL_TYPE_FINGER, InputDevice.SOURCE_TOUCHSCREEN)
        assertNull(hole())
        assertNull(press(MotionEvent.TOOL_TYPE_MOUSE, mouse, MotionEvent.BUTTON_SECONDARY))
        assertEquals(50 to 10, hole())
        press(MotionEvent.TOOL_TYPE_FINGER, InputDevice.SOURCE_TOUCHSCREEN)
        view.dispatchGenericMotionEvent(event(MotionEvent.ACTION_HOVER_ENTER, MotionEvent.TOOL_TYPE_MOUSE, mouse))
        assertEquals(50 to 10, hole())
        assertEquals(1, pointer)
        // A finger on the box closes the hole, even if it does not end as a tap.
        view.dispatchTouchEvent(event(MotionEvent.ACTION_DOWN, MotionEvent.TOOL_TYPE_FINGER, InputDevice.SOURCE_TOUCHSCREEN))
        view.dispatchTouchEvent(event(MotionEvent.ACTION_CANCEL, MotionEvent.TOOL_TYPE_FINGER, InputDevice.SOURCE_TOUCHSCREEN))
        assertNull(hole())
        view.dispatchGenericMotionEvent(event(MotionEvent.ACTION_HOVER_ENTER, MotionEvent.TOOL_TYPE_MOUSE, mouse))
        // A click in the hole leaves it, a finger elsewhere closes it.
        view.dispatchTouchEvent(event(MotionEvent.ACTION_OUTSIDE, MotionEvent.TOOL_TYPE_MOUSE, mouse))
        assertEquals(50 to 10, hole())
        view.dispatchTouchEvent(event(MotionEvent.ACTION_OUTSIDE, MotionEvent.TOOL_TYPE_FINGER, InputDevice.SOURCE_TOUCHSCREEN))
        assertNull(hole())
        assertTrue(own.placed)
    }
}
