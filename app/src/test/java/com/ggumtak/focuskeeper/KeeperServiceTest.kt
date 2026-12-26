package com.ggumtak.focuskeeper

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityService.SHOW_MODE_AUTO
import android.accessibilityservice.AccessibilityService.SHOW_MODE_HIDDEN
import android.accessibilityservice.AccessibilityService.SHOW_MODE_IGNORE_HARD_KEYBOARD
import android.graphics.Rect
import android.graphics.Region
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.AttachedSurfaceControl
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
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
import org.robolectric.shadows.ShadowAccessibilityNodeInfo
import org.robolectric.shadows.ShadowAccessibilityService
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
    @Implementation fun findFocus(focus: Int): AccessibilityNodeInfo? = FocusShadow.focused?.let { AccessibilityNodeInfo.obtain(it) }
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
@Config(sdk = [35], application = KeeperApp::class, shadows = [FocusShadow::class, NodeShadow::class], qualifiers = "w411dp-h891dp")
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
        setBoundsInScreen(r); className = type; packageName = app; isVisibleToUser = true; isEnabled = true
        isEditable = edit; isClickable = click; isFocused = focus; isFocusable = edit; isPassword = pw
    }
    private fun box() = node(boxRect, "android.widget.EditText", edit = true)
    private fun button(r: Rect) = node(r, "android.widget.Button", click = true)

    private fun window(id: Int, type: Int, r: Rect, layer: Int, content: AccessibilityNodeInfo?, front: Boolean) =
        AccessibilityWindowInfo.obtain().also {
            ReflectionHelpers.callInstanceMethod<Unit>(it, "setRegionInScreen", ClassParameter.from(Region::class.java, Region(r)))
            shadowOf(it).run {
                setId(id); setType(type); setBoundsInScreen(r); setLayer(layer); setRoot(content); setFocused(front); setActive(front)
            }
        }

    private fun show(vararg children: AccessibilityNodeInfo, popup: Rect? = null, keyboard: Int = 0) {
        FocusShadow.focused = null
        if (!::service.isInitialized) {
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
        if (gate.state == KeyboardGate.State.FREE) gate.hold()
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

    @Test fun anAppPanelIsNotClosedByTheGboardWorkaround() {
        val clicks = mutableListOf<Int>()
        fun lowered(top: Int, ime: String): Int {
            clicks.clear()
            Settings.Secure.putString(service.contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD, ime)
            val field = node(Rect(20, top, 380, top + 60), "android.widget.EditText", edit = true, focus = true)
            shadowOf(field).setOnPerformActionListener { action, _ -> clicks += action; true }
            show(field)
            FocusShadow.focused = field
            set("messageBox", key to Field(null, 20, 400, 380, 460))
            set("boxBottom", 460)
            set("typedAt", 0L)
            gate.open(SystemClock.uptimeMillis())
            call("lowerKeyboard")
            later(690)
            return clicks.count { it == AccessibilityNodeInfo.ACTION_CLICK }
        }
        show(box())
        val gboard = "com.google.android.inputmethod.latin/com.android.inputmethod.latin.LatinIME"
        assertEquals(1, lowered(700, gboard)) // The user closed it and the box came down.
        assertEquals(0, lowered(400, gboard)) // The app put a panel in its place.
        assertEquals(0, lowered(700, "com.samsung.android.honeyboard/.service.HoneyBoardService"))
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

    private fun send(focusAfter: Long?): Pair<Int, String> {
        var clicks = 0
        fun chat(top: Int, focus: Boolean, words: String?) {
            val go = button(Rect(320, top, 380, top + 60)).apply { contentDescription = "Send" }
            shadowOf(go).setOnPerformActionListener { action, _ ->
                if (action == AccessibilityNodeInfo.ACTION_CLICK) { clicks++; chat(700, false, null) }
                true
            }
            val field = node(Rect(20, top, 310, top + 60), "android.widget.EditText", edit = true, focus = focus).apply { text = words }
            show(node(Rect(20, 60, 380, 110), "android.widget.EditText", edit = true), field, go)
            FocusShadow.focused = field.takeIf { focus }
        }
        chat(400, focusAfter == 0L, "hi")
        get<MutableMap<*, *>>("memory").clear()
        val ticket = Diagnostics.history.record(app, true, ShortcutKey.ENTER, KeyModifiers(true, false, false, false, false), true, false, "")
        call("queueShortcut", key, Shortcut.SEND, ticket)
        if (focusAfter != null && focusAfter > 0) { later(focusAfter); chat(400, true, "hi") }
        later(3_000)
        return clicks to Diagnostics.history.snapshot().first { it.id == ticket!!.id }.outcome
    }

    @Test fun aSendIsPressedOnceAndNotCalledFailedWhenTheBoxIsGone() {
        assertEquals(1 to "전송 누름 · 결과 확인 못 함", send(0))
        // Never tried again later: by then it could be another conversation with its own draft.
        assertEquals(0, send(200).first)
        assertEquals(0, send(null).first)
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

    @Test fun theLayerIsBackRightAfterASwipe() {
        show(node(boxRect, "android.widget.EditText", edit = true, focus = true))
        FocusShadow.focused = root.getChild(0)
        set("messageBox", key to Field(null, 20, 700, 380, 760))
        call("placeLayer", key)
        assertTrue(layer.placed)
        call("touched", BoxTouch(200f, 730f, 200f, 500f, 300, true))
        later(299)
        assertFalse(layer.placed)
        gestureOver()
        later(1)
        assertTrue(layer.placed)
        assertEquals(KeyboardGate.State.HELD, gate.state)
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
