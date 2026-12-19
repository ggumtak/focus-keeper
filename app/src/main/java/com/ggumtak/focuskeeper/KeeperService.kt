package com.ggumtak.focuskeeper

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.KeyguardManager
import android.content.SharedPreferences
import android.content.res.Configuration
import android.hardware.input.InputManager
import android.os.Handler
import android.os.HandlerThread
import android.os.PowerManager
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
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
    private val shortcuts = ShortcutTracker()
    private var options = ShortcutSettings()
    private val session = AtomicLong()
    @Volatile private var dialog: WindowKey? = null

    // Only the worker touches these. No event or node survives a scan.
    private var current: WindowKey? = null
    private var scheduledRevision = 0L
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
            packages = if (settings.getBoolean(MASTER, true)) {
                settings.selected.filterTo(mutableSetOf()) {
                    packageManager.getLaunchIntentForPackage(it) != null
                }
            } else emptySet()
            options = ShortcutSettings(
                scroll = settings.getBoolean(SCROLL, true),
                send = settings.getBoolean(SEND, true),
                ctrl = settings.getBoolean(USE_CTRL, false),
            )
            cancelPending()
            val info = requireNotNull(serviceInfo)
            // Null or an empty package filter means "all" on Android.
            info.packageNames = packages.ifEmpty { setOf(packageName) }.toTypedArray()
            info.eventTypes = if (packages.isEmpty()) 0 else
                AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
                    AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED or AccessibilityEvent.TYPE_VIEW_FOCUSED
            val filter = AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS
            info.flags = if (options.shouldFilter(packages.isNotEmpty(), keyboardOnly, attached)) {
                info.flags or filter
            } else {
                info.flags and filter.inv()
            }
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
            if (attached != hasKeyboard()) configure()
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
    override fun onInputDeviceRemoved(deviceId: Int) {
        shortcuts.releaseDevice(deviceId)
        updateKeyboard()
    }
    override fun onInputDeviceChanged(deviceId: Int) = updateKeyboard()

    override fun onKeyEvent(event: KeyEvent): Boolean {
        if (event.action != KeyEvent.ACTION_DOWN && event.action != KeyEvent.ACTION_UP) return false
        val key = when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_UP -> ShortcutKey.UP
            KeyEvent.KEYCODE_DPAD_DOWN -> ShortcutKey.DOWN
            KeyEvent.KEYCODE_PAGE_UP -> ShortcutKey.PAGE_UP
            KeyEvent.KEYCODE_PAGE_DOWN -> ShortcutKey.PAGE_DOWN
            KeyEvent.KEYCODE_ENTER -> ShortcutKey.ENTER
            else -> return false
        }
        val modifiers = when {
            event.hasNoModifiers() -> Modifiers.NONE
            event.hasModifiers(KeyEvent.META_ALT_ON) -> Modifiers.ALT
            event.hasModifiers(KeyEvent.META_ALT_ON or KeyEvent.META_SHIFT_ON) -> Modifiers.ALT_SHIFT
            event.hasModifiers(KeyEvent.META_CTRL_ON) -> Modifiers.CTRL
            event.hasModifiers(KeyEvent.META_CTRL_ON or KeyEvent.META_SHIFT_ON) -> Modifiers.CTRL_SHIFT
            else -> Modifiers.OTHER
        }
        return try {
            shortcuts.handle(
                event.deviceId, key, modifiers, event.action == KeyEvent.ACTION_DOWN,
                event.repeatCount > 0, now(), options,
                foreground = {
                    if (event.isCanceled || (keyboardOnly && event.device?.isVirtual != false)) null
                    else shortcutWindow()
                },
                dispatch = ::queueShortcut,
            )
        } catch (error: Exception) {
            worker.post { Errors.record("filter", error) }
            false
        }
    }

    // Package filters restrict accessibility events, not global key callbacks. Only exact
    // shortcut candidates reach this synchronous check. Tree traversal stays on the worker.
    private fun shortcutWindow(): WindowKey? {
        if (packages.isEmpty() || (keyboardOnly && !attached) || !power.isInteractive ||
            keyguard.isKeyguardLocked
        ) return null
        val root = rootInActiveWindow ?: return null
        try {
            val app = root.packageName?.toString() ?: return null
            val key = WindowKey(app, root.windowId)
            return key.takeIf { available(it) && foregroundWidth(it) != null }
        } finally {
            root.release()
        }
    }

    private fun queueShortcut(key: WindowKey, command: Shortcut) {
        val stamp = session.get()
        val deadline = now() + if (command == Shortcut.SEND) 1_200L else 550L
        worker.post {
            guarded {
                if (stamp != session.get() || now() > deadline || !available(key) ||
                    foregroundWidth(key) == null
                ) return@guarded
                val root = rootInActiveWindow ?: return@guarded
                val actions = ChatActions(
                    this, key, root,
                    current = { stamp == session.get() && now() <= deadline && key != dialog },
                    available = { available(key) },
                )
                try {
                    if (root.windowId != key.id || root.packageName?.toString() != key.app) return@guarded
                    val sending = command == Shortcut.SEND
                    if (!actions.scan(sending)) {
                        if (sending) Errors.skipped(SendIssue.CHANGED)
                        return@guarded
                    }
                    if (!available(key)) return@guarded
                    actions.focusedField()?.let { remember(key, it) }
                    if (sending) {
                        val field = actions.send(memory[key]) ?: return@guarded
                        remember(key, field)
                        cycle.reset(key)
                        cycle.event(key, Change.CONTENT, now())
                    } else {
                        if (!actions.scroll(command, memory[key])) return@guarded
                        cycle.afterScroll(key, now())
                    }
                    current = key
                    scheduledRevision = revision.get()
                    schedule()
                } finally {
                    actions.release()
                    root.release()
                }
            }
        }
    }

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
        if (change == Change.WINDOW) session.incrementAndGet()
        if (isDialog) dialog = key
        if (key != dialog && change == Change.WINDOW) dialog = null
        val time = now()
        val ticket = revision.incrementAndGet()
        worker.post {
            guarded {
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
        session.incrementAndGet()
        shortcuts.clear()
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
