package com.ggumtak.focuskeeper

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.content.SharedPreferences
import android.content.res.Configuration
import android.hardware.input.InputManager
import android.os.Handler
import android.os.HandlerThread
import android.os.PowerManager
import android.os.SystemClock
import android.view.InputDevice
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.util.concurrent.atomic.AtomicLong

class KeeperService : AccessibilityService(), InputManager.InputDeviceListener {
    private val thread = HandlerThread("Keeper")
    private lateinit var worker: Handler
    private val input by lazy { requireNotNull(getSystemService(InputManager::class.java)) }
    private val power by lazy { requireNotNull(getSystemService(PowerManager::class.java)) }
    private val keyguard by lazy { requireNotNull(getSystemService(KeyguardManager::class.java)) }
    private val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> configure() }
    private val revision = AtomicLong()
    @Volatile private var packages = emptySet<String>()
    @Volatile private var keyboardOnly = true
    @Volatile private var attached = false
    private var connected = false

    // Only the worker touches these. No event or node survives a scan.
    private var current: WindowKey? = null
    private var scheduledRevision = 0L
    private var dialog: WindowKey? = null
    private val memory = linkedMapOf<WindowKey, Field>()
    private val cycle = FocusCycle()
    private val runCheck = Runnable {
        guarded {
            val key = current ?: return@guarded
            if (scheduledRevision != revision.get()) return@guarded
            if (cycle.ready(now())) inspect(key, scheduledRevision)
            schedule()
        }
    }

    override fun onCreate() {
        super.onCreate()
        thread.start()
        worker = Handler(thread.looper)
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        if (!connected) {
            connected = true
            settings.registerOnSharedPreferenceChangeListener(listener)
            input.registerInputDeviceListener(this, Handler(mainLooper))
        }
        configure()
    }

    private fun configure() {
        try {
            keyboardOnly = settings.getBoolean(KEYBOARD, true)
            attached = hasKeyboard()
            packages = if (settings.getBoolean(MASTER, true)) settings.selected else emptySet()
            cancelPending()
            val info = requireNotNull(serviceInfo)
            // Null or an empty package filter means "all" on Android.
            info.packageNames = packages.ifEmpty { setOf(packageName) }.toTypedArray()
            info.eventTypes = if (packages.isEmpty()) 0 else
                AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
                    AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED or AccessibilityEvent.TYPE_VIEW_FOCUSED
            setServiceInfo(info)
        } catch (error: Exception) {
            packages = emptySet()
            cancelPending()
            Errors.record("settings", error)
        }
    }

    private fun hasKeyboard(): Boolean {
        val config = resources.configuration
        return (config.keyboard == Configuration.KEYBOARD_QWERTY &&
            config.hardKeyboardHidden != Configuration.HARDKEYBOARDHIDDEN_YES) ||
            input.inputDeviceIds.any { id ->
                val device = input.getInputDevice(id)
                device != null && !device.isVirtual &&
                    device.supportsSource(InputDevice.SOURCE_KEYBOARD) &&
                    device.keyboardType == InputDevice.KEYBOARD_TYPE_ALPHABETIC
            }
    }

    private fun updateKeyboard() {
        if (!connected) return
        try {
            attached = hasKeyboard()
            if (keyboardOnly && !attached) cancelPending()
        } catch (error: Exception) {
            attached = false
            Errors.record("keyboard", error)
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        updateKeyboard()
    }

    override fun onInputDeviceAdded(deviceId: Int) = updateKeyboard()
    override fun onInputDeviceRemoved(deviceId: Int) = updateKeyboard()
    override fun onInputDeviceChanged(deviceId: Int) = updateKeyboard()

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        val app = event.packageName?.toString() ?: return
        if (app !in packages || (keyboardOnly && !attached) || event.windowId < 0) return
        val change = when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> Change.WINDOW
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> Change.CONTENT
            AccessibilityEvent.TYPE_VIEW_FOCUSED -> Change.FOCUS
            else -> return
        }
        val key = WindowKey(app, event.windowId)
        val isDialog = change == Change.WINDOW && event.className?.toString()?.let {
            it.contains("Dialog", ignoreCase = true) || it.contains("PopupWindow")
        } == true
        val time = now()
        val ticket = revision.incrementAndGet()
        worker.post {
            guarded {
                if (isDialog) dialog = key
                if (key != dialog && change == Change.WINDOW) dialog = null
                scheduledRevision = ticket
                current = key
                cycle.event(key, change, time)
                if (change == Change.FOCUS && ticket == revision.get()) {
                    rememberFocused(key)
                }
                schedule()
            }
        }
    }

    private fun rememberFocused(key: WindowKey) {
        if (!available(key) || foregroundWidth(key) == null) return
        val node = findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return
        try {
            if (node.windowId == key.id && node.packageName?.toString() == key.app && node.isEditable) {
                remember(key, node.field())
            }
        } finally {
            node.release()
        }
    }

    private fun remember(key: WindowKey, field: Field) {
        memory.remove(key)
        memory[key] = field
        if (memory.size > 8) memory.remove(memory.keys.first())
    }

    private fun available(key: WindowKey, focused: Boolean = false) = FocusPolicy.allowed(
        selected = key.app in packages,
        keyboardOnly = keyboardOnly,
        keyboard = attached,
        interactive = power.isInteractive,
        locked = keyguard.isKeyguardLocked,
        foreground = key != dialog,
        textFocused = focused,
    )

    private fun inspect(key: WindowKey, ticket: Long) {
        if (!available(key)) return cycle.pause()
        val width = foregroundWidth(key) ?: return cycle.pause()
        val root = rootInActiveWindow ?: return cycle.pause()
        val scan = InputScan(key) { revision.get() == ticket }
        try {
            if (root.windowId != key.id || root.packageName?.toString() != key.app) return cycle.pause()
            if (!scan.checkFocus(root)) scan.visit(root)
            if (revision.get() != ticket) return
            if (scan.textFocused) {
                scan.remembered?.let { remember(key, it) }
                return cycle.focused(now())
            }

            val node = scan.best(memory[key], width) ?: return cycle.pause()
            if (!node.refresh() || !node.isEditable ||
                !node.isEnabled || !node.isVisibleToUser || node.windowId != key.id ||
                node.packageName?.toString() != key.app || node.isFocused || scan.checkFocus(root) ||
                !available(key, scan.textFocused) || foregroundWidth(key) == null
            ) return cycle.pause()
            if (revision.get() != ticket) return

            val field = node.field()
            val action = when (cycle.takeAction(field, now())) {
                Action.FOCUS -> AccessibilityNodeInfo.ACTION_FOCUS
                Action.CLICK -> AccessibilityNodeInfo.ACTION_CLICK
                null -> return
            }
            node.performAction(action)
            // Some providers report success without moving input focus (and vice versa).
            // A failed focus is followed by a fresh, debounced scan before any click.
            if (node.refresh() && node.isFocused) {
                remember(key, field)
                cycle.focused(now())
            }
        } finally {
            scan.release(root)
            root.release()
        }
    }

    private fun schedule() {
        worker.removeCallbacks(runCheck)
        cycle.due?.let { worker.postAtTime(runCheck, it) }
    }

    private fun cancelPending() {
        revision.incrementAndGet()
        worker.removeCallbacksAndMessages(null)
        worker.post {
            current = null
            memory.clear()
            cycle.reset()
        }
    }

    private inline fun guarded(block: () -> Unit) {
        try {
            block()
        } catch (error: Exception) {
            cycle.pause()
            worker.removeCallbacks(runCheck)
            Errors.record("service", error)
        }
    }

    private fun now() = SystemClock.uptimeMillis()

    override fun onInterrupt() = cancelPending()

    override fun onDestroy() {
        connected = false
        packages = emptySet()
        settings.unregisterOnSharedPreferenceChangeListener(listener)
        input.unregisterInputDeviceListener(this)
        cancelPending()
        thread.quitSafely()
        super.onDestroy()
    }
}
