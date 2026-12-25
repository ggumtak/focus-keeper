package com.ggumtak.focuskeeper

import android.accessibilityservice.AccessibilityService
import android.annotation.SuppressLint
import android.graphics.PixelFormat
import android.os.Build
import android.view.Gravity
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager

internal const val TOUCH_LAYER = "FocusKeeperTouch"

/** A finished one-finger touch on the message box. */
internal data class BoxTouch(
    val x: Float, val y: Float, val endX: Float, val endY: Float, val duration: Long, val moved: Boolean,
    val finger: Boolean = true,
) {
    val long get() = duration >= 400L
}

/** Decides whether the on-screen keyboard may be up: only after a finger touched the message box. */
internal class KeyboardGate {
    enum class State { FREE, HELD, OPEN }

    var state = State.FREE
        private set
    private var openedAt = 0L
    private var seen = false
    private var goneAt = 0L

    fun free() { state = State.FREE }
    fun hold() { state = State.HELD }
    fun open(now: Long) {
        state = State.OPEN
        openedAt = now
        seen = false
        goneAt = 0L
    }

    /** True until the keyboard of the last touch has had time to appear. */
    fun rising(now: Long) = state == State.OPEN && !seen && now - openedAt < RISE

    /** Two looks, as a window list read in the middle of a change may miss the keyboard. */
    fun closed(now: Long, showing: Boolean): Boolean {
        if (state != State.OPEN) return false
        if (showing) seen = true
        if (showing || rising(now)) goneAt = 0L
        else if (goneAt == 0L) goneAt = now
        return goneAt != 0L && now - goneAt >= GONE
    }

    val leaving get() = state == State.OPEN && goneAt != 0L

    companion object {
        const val RISE = 2_000L
        const val GONE = 400L
    }
}

/**
 * Android tells no service which finger touched what without also taking every touch on the
 * screen. This transparent window covers only the message box, only while the keyboard is
 * down, and hands each touch back to be repeated in the app. A mouse or a pen cannot be repeated,
 * so the owner takes the window away while one is near. Use from one Looper thread.
 */
internal class TouchLayer(
    private val service: AccessibilityService, private val pointer: () -> Unit, private val touched: (BoxTouch) -> Unit,
) {
    private val manager by lazy { requireNotNull(service.getSystemService(WindowManager::class.java)) }
    private var view: View? = null
    private var area: BoxBounds? = null
    val placed get() = view != null

    fun place(box: BoxBounds) {
        if (area == box) return
        val params = WindowManager.LayoutParams(
            box.width, box.height, box.left, box.top,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            title = TOUCH_LAYER
            if (Build.VERSION.SDK_INT >= 30) {
                fitInsetsTypes = 0
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            } else if (Build.VERSION.SDK_INT >= 28) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        val old = view
        if (old != null) manager.updateViewLayout(old, params)
        else view = create().also { manager.addView(it, params) }
        area = box
    }

    fun remove() {
        val old = view ?: return
        view = null
        area = null
        manager.removeViewImmediate(old)
    }

    @SuppressLint("ClickableViewAccessibility") // Not a control: accessibility tools reach the box itself.
    private fun create() = View(service).apply {
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        val slop = ViewConfiguration.get(service).scaledTouchSlop
        var x = 0f
        var y = 0f
        var single = false
        var moved = false
        var finger = false
        setOnHoverListener { _, event ->
            if (event.actionMasked != MotionEvent.ACTION_HOVER_EXIT) pointer()
            true
        }
        setOnGenericMotionListener { _, event ->
            // A click also reports its button here, while it is still going on.
            if (event.actionMasked == MotionEvent.ACTION_SCROLL) pointer()
            true
        }
        setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    x = event.rawX
                    y = event.rawY
                    single = true
                    // A touchpad also reports a finger, but as a mouse.
                    finger = event.getToolType(0) == MotionEvent.TOOL_TYPE_FINGER &&
                        event.isFromSource(InputDevice.SOURCE_TOUCHSCREEN)
                    // Repeating this as a touch would do something else.
                    if (event.buttonState and (MotionEvent.BUTTON_SECONDARY or MotionEvent.BUTTON_TERTIARY) != 0) {
                        single = false
                        pointer()
                    }
                    moved = false
                }
                MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_CANCEL -> single = false
                MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP -> {
                    if (maxOf(kotlin.math.abs(event.rawX - x), kotlin.math.abs(event.rawY - y)) > slop) moved = true
                    if (event.actionMasked == MotionEvent.ACTION_UP && single)
                        touched(BoxTouch(x, y, event.rawX, event.rawY, event.eventTime - event.downTime, moved, finger))
                }
            }
            true
        }
    }
}
