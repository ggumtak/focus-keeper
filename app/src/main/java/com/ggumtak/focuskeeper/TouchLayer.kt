package com.ggumtak.focuskeeper

import android.accessibilityservice.AccessibilityService
import android.annotation.SuppressLint
import android.graphics.PixelFormat
import android.os.Build
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager

internal const val TOUCH_LAYER = "FocusKeeperTouch"

/** A finished one-finger touch on the message box. */
internal data class BoxTouch(
    val x: Float, val y: Float, val endX: Float, val endY: Float, val duration: Long, val moved: Boolean,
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

    fun free() { state = State.FREE }
    fun hold() { state = State.HELD }
    fun open(now: Long) {
        state = State.OPEN
        openedAt = now
        seen = false
    }

    /** True until the keyboard of the last touch has had time to appear. */
    fun rising(now: Long) = state == State.OPEN && !seen && now - openedAt < RISE

    fun closed(now: Long, showing: Boolean): Boolean {
        if (state != State.OPEN) return false
        if (showing) seen = true
        return !showing && !rising(now)
    }

    companion object { const val RISE = 2_000L }
}

/**
 * Android tells no service which finger touched what without also taking every touch on the
 * screen. This transparent window covers only the message box, only while the keyboard is held
 * down, and hands each touch back to be repeated in the app. Use from one Looper thread.
 */
internal class TouchLayer(private val service: AccessibilityService, private val touched: (BoxTouch) -> Unit) {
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
        setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    x = event.rawX
                    y = event.rawY
                    single = true
                    moved = false
                }
                MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_CANCEL -> single = false
                MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP -> {
                    if (maxOf(kotlin.math.abs(event.rawX - x), kotlin.math.abs(event.rawY - y)) > slop) moved = true
                    if (event.actionMasked == MotionEvent.ACTION_UP && single)
                        touched(BoxTouch(x, y, event.rawX, event.rawY, event.eventTime - event.downTime, moved))
                }
            }
            true
        }
    }
}
