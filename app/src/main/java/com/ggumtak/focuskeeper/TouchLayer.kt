package com.ggumtak.focuskeeper

import android.accessibilityservice.AccessibilityService
import android.annotation.SuppressLint
import android.graphics.PixelFormat
import android.graphics.Region
import android.os.Build
import android.view.Gravity
import android.view.InputDevice
import android.view.MotionEvent
import android.view.PointerIcon
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import kotlin.math.abs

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

    @Volatile var state = State.FREE
        private set
    private var openedAt = 0L
    /** The keyboard of the last touch was on screen. */
    var seen = false
        private set
    /** The keyboard was closed. Giving the box the focus back would bring it up again in many apps, so
     * the box rests until a finger or a key asks for it. */
    @Volatile var resting = false
        private set
    private var goneAt = 0L
    private var refocused = false

    fun free() {
        state = State.FREE
        resting = false
    }
    /** [unwatched] without the option that only a touch opens the keyboard. */
    fun rest(unwatched: Boolean = false) { resting = state == if (unwatched) State.FREE else State.HELD }
    fun wake() { resting = false }
    fun hold() { state = State.HELD }
    fun open(now: Long) {
        state = State.OPEN
        openedAt = now
        seen = false
        resting = false
        goneAt = 0L
        refocused = false
    }

    /** True until the keyboard of the last touch has had time to appear. */
    fun rising(now: Long) = state == State.OPEN && !seen && now - openedAt < RISE

    /** Two looks, as a window list read in the middle of a change may miss the keyboard. */
    fun closed(now: Long, showing: Boolean): Boolean {
        if (state != State.OPEN) return false
        // Closed, and the app opened it again together with the focus, all between two looks.
        if (showing && goneAt != 0L && refocused) return true
        if (showing) seen = true
        if (showing || rising(now)) goneAt = 0L
        else if (goneAt == 0L) goneAt = now
        if (goneAt == 0L) refocused = false
        return goneAt != 0L && now - goneAt >= GONE
    }

    /** A box of the app just got the focus. */
    fun focused(now: Long, showing: Boolean) {
        if (state != State.OPEN || !seen || showing && goneAt == 0L) return
        if (goneAt == 0L) goneAt = now
        refocused = true
    }

    val leaving get() = state == State.OPEN && goneAt != 0L

    companion object {
        const val RISE = 4_000L // A slow phone on a long page has needed more than 3 s.
        const val GONE = 150L
    }
}

/**
 * Android tells no service which finger touched what without also taking every touch on the
 * screen. This transparent window covers only the message box, only while the keyboard is
 * down, and hands each touch back to be repeated in the app. A mouse or a pen cannot be repeated,
 * so the window leaves a small hole under the mouse, and the owner takes it away while a pen is
 * near. Use from one Looper thread.
 */
internal class TouchLayer(
    private val service: AccessibilityService, private val pointer: () -> Unit, private val touched: (BoxTouch) -> Unit,
) {
    private val manager by lazy { requireNotNull(service.getSystemService(WindowManager::class.java)) }
    private var view: View? = null
    private var area: BoxBounds? = null
    private val hole by lazy { (8 * service.resources.displayMetrics.density).toInt() }
    // Where the mouse was last seen on the box. It tells nothing while it rests, so its next click must get through.
    private var mouse: Pair<Int, Int>? = null
    val placed get() = view != null

    fun place(box: BoxBounds) {
        if (area == box) return
        val params = WindowManager.LayoutParams(
            box.width, box.height, box.left, box.top,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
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
        makeHole()
    }

    fun remove() {
        val old = view ?: return
        view = null
        area = null
        manager.removeViewImmediate(old)
    }

    /** True if the mouse now has its place in the window. */
    private fun mouseAt(event: MotionEvent): Boolean {
        if (Build.VERSION.SDK_INT < 33 || !event.isFromSource(InputDevice.SOURCE_MOUSE)) return false
        val x = event.rawX.toInt()
        val y = event.rawY.toInt()
        // The pointer may already be in the hole when this event arrives.
        if (mouse?.let { maxOf(abs(it.first - x), abs(it.second - y)) < hole } == true) return true
        mouse = x to y
        makeHole()
        return true
    }

    private fun makeHole() {
        val box = area ?: return
        if (Build.VERSION.SDK_INT < 33) return
        val region = mouse?.let { (x, y) ->
            Region(0, 0, box.width, box.height).apply {
                val left = x - box.left
                val top = y - box.top
                op(left - hole, top - hole, left + hole, top + hole, Region.Op.DIFFERENCE)
            }
        }
        view?.rootSurfaceControl?.setTouchableRegion(region)
    }

    private fun byFinger(event: MotionEvent) = event.getToolType(0) == MotionEvent.TOOL_TYPE_FINGER &&
        event.isFromSource(InputDevice.SOURCE_TOUCHSCREEN)

    @SuppressLint("ClickableViewAccessibility") // Not a control: accessibility tools reach the box itself.
    private fun create() = View(service).apply {
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        pointerIcon = PointerIcon.getSystemIcon(service, PointerIcon.TYPE_TEXT) // Like the box around the hole.
        addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) = makeHole()
            override fun onViewDetachedFromWindow(v: View) = Unit
        })
        val slop = ViewConfiguration.get(service).scaledTouchSlop
        var x = 0f
        var y = 0f
        var single = false
        var moved = false
        var finger = false
        setOnHoverListener { view, event ->
            if (event.actionMasked != MotionEvent.ACTION_HOVER_EXIT) {
                if (!mouseAt(event)) pointer()
            } else if (event.x !in 0f..view.width.toFloat() || event.y !in 0f..view.height.toFloat()) {
                mouse = null
                makeHole()
            }
            true
        }
        setOnGenericMotionListener { _, event ->
            // A click also reports its button here, while it is still going on.
            if (event.actionMasked == MotionEvent.ACTION_SCROLL && !mouseAt(event)) pointer()
            true
        }
        setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    x = event.rawX
                    y = event.rawY
                    single = true
                    // A touchpad also reports a finger, but as a mouse.
                    finger = byFinger(event)
                    if (finger && mouse != null) {
                        mouse = null
                        makeHole()
                    }
                    val near = mouseAt(event)
                    // Repeating this as a touch would do something else.
                    if (event.buttonState and (MotionEvent.BUTTON_SECONDARY or MotionEvent.BUTTON_TERTIARY) != 0) {
                        single = false
                        if (!near) pointer()
                    }
                    moved = false
                }
                // The mouse may have left through its hole, which this window cannot see. A finger closes the hole.
                MotionEvent.ACTION_OUTSIDE -> if (mouse != null && byFinger(event)) {
                    mouse = null
                    makeHole()
                }
                MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_CANCEL -> single = false
                MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP -> {
                    if (maxOf(abs(event.rawX - x), abs(event.rawY - y)) > slop) moved = true
                    if (event.actionMasked == MotionEvent.ACTION_UP && single)
                        touched(BoxTouch(x, y, event.rawX, event.rawY, event.eventTime - event.downTime, moved, finger))
                }
            }
            true
        }
    }
}
