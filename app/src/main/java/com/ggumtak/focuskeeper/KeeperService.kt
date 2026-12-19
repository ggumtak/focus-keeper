package com.ggumtak.focuskeeper

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.GestureDescription
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.res.Configuration
import android.graphics.Path
import android.hardware.input.InputManager
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.core.content.ContextCompat
import java.util.concurrent.atomic.AtomicLong

class KeeperService : AccessibilityService(), InputManager.InputDeviceListener {
    private val thread = HandlerThread("Keeper")
    private lateinit var worker: Handler
    // Share the worker thread but keep configuration independent of focus-task cancellation.
    private lateinit var configuration: Handler
    private val mainHandler = Handler(Looper.getMainLooper())
    private val configVersion = AtomicLong()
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
    private val screen = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_SCREEN_OFF) {
                cancelPending()
            } else {
                wakeForeground()
            }
        }
    }

    // Only the worker touches these. No event or node survives a scan.
    private var current: WindowKey? = null
    private var scheduledRevision = 0L
    private var pendingVerification: Pair<WindowKey, Action>? = null
    private val memory = linkedMapOf<WindowKey, Field>()
    private val cycle = FocusCycle()
    private var retryMissing = true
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
        configuration = Handler(thread.looper)
        ContextCompat.registerReceiver(this, screen, IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }, ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        Diagnostics.connected = true
        if (!connected) {
            connected = true
            settings.registerOnSharedPreferenceChangeListener(listener)
            input.registerInputDeviceListener(this, mainHandler)
        }
        configure()
    }

    private fun configure() {
        // SharedPreferences notifies listeners on the UI thread, including during a tap.
        // Stop acting immediately, then do the package and accessibility IPC off that thread.
        val version = configVersion.incrementAndGet()
        Diagnostics.filter = "설정 중"
        Diagnostics.activeCount = 0
        packages = emptySet()
        cancelPending()
        configuration.removeCallbacksAndMessages(null)
        configuration.post { applyConfiguration(version) }
    }

    @Suppress("DEPRECATION")
    private fun enabledPackages(): Set<String> {
        if (!settings.getBoolean(MASTER, true)) return emptySet()
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val installed = packageManager.queryIntentActivities(launcher, 0)
            .mapTo(mutableSetOf()) { it.activityInfo.packageName }
        return settings.selected(GEMINI in installed).intersect(AppAliases.normalize(installed))
    }

    private fun applyConfiguration(version: Long) {
        try {
            val enabled = enabledPackages()
            val only = settings.getBoolean(KEYBOARD, true)
            val keyboard = runCatching { detectKeyboard().detected }.getOrElse {
                Errors.record("keyboard", it)
                false
            }
            val shortcutsConfig = ShortcutSettings(
                scroll = settings.getBoolean(SCROLL, true),
                send = settings.getBoolean(SEND, true),
                ctrl = settings.getBoolean(USE_CTRL, false),
            )
            if (version != configVersion.get()) return
            val info = requireNotNull(serviceInfo)
            // Null or an empty package filter means "all" on Android.
            val subscriptions = AppAliases.expand(enabled)
            info.packageNames = subscriptions.ifEmpty { setOf(packageName) }.toTypedArray()
            info.flags = info.flags or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
                AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
            info.eventTypes = if (enabled.isEmpty()) 0 else
                AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
                    AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED or AccessibilityEvent.TYPE_VIEW_FOCUSED
            val filter = AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS
            info.flags = if (shortcutsConfig.shouldFilter(enabled.isNotEmpty(), only, keyboard)) {
                info.flags or filter
            } else {
                info.flags and filter.inv()
            }
            setServiceInfo(info)
            val actual = serviceInfo
            val applied = actual != null && actual.eventTypes == info.eventTypes &&
                actual.packageNames?.toSet() == info.packageNames?.toSet() &&
                (actual.flags and AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS) != 0
            if (!applied && enabled.isNotEmpty()) {
                // Some implementations may ignore a package update. Keep the local
                // allowlist authoritative even if we must subscribe without a filter.
                info.packageNames = null
                setServiceInfo(info)
            }
            val fallbackVerified = !applied && enabled.isNotEmpty() && serviceInfo?.let {
                it.packageNames.isNullOrEmpty() && it.eventTypes == info.eventTypes &&
                    (it.flags and AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS) != 0
            } == true
            mainHandler.post {
                if (version == configVersion.get()) {
                    keyboardOnly = only
                    attached = keyboard
                    Diagnostics.serviceKeyboard = keyboard
                    options = shortcutsConfig
                    packages = enabled
                    Diagnostics.activeCount = enabled.size
                    Diagnostics.filter = when {
                        enabled.isEmpty() -> "중지"
                        applied -> "패키지 적용"
                        fallbackVerified -> "앱 내부에서 선별"
                        else -> "설정 확인 실패"
                    }
                    if (enabled.isNotEmpty()) wakeForeground()
                }
            }
        } catch (error: Exception) {
            if (version == configVersion.get()) Diagnostics.filter = "설정 실패"
            Errors.record("settings", error)
        }
    }

    private fun updateKeyboard() {
        if (!connected) return
        configuration.post {
            val detected = runCatching { detectKeyboard().detected }.getOrDefault(false)
            mainHandler.post { if (connected && detected != attached) configure() }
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
    // shortcut candidates reach this check. Resolve again on the worker before acting.
    private fun shortcutWindow(): WindowKey? {
        if (packages.isEmpty() || (keyboardOnly && !attached) || !power.isInteractive ||
            keyguard.isKeyguardLocked
        ) return null
        val front = resolveWindow(packages) ?: return null
        front.root.release()
        return front.key.takeIf { available(it) }
    }

    private fun stillForeground(key: WindowKey, path: BoxBounds? = null): Boolean {
        if (!available(key)) return false
        val front = resolveWindow(packages, key, path, onBlocked = Diagnostics::blocked) ?: return false
        front.root.release()
        return front.key == key && front.pathClear && available(key)
    }

    private fun queueShortcut(key: WindowKey, command: Shortcut) {
        val stamp = session.get()
        val deadline = now() + if (command == Shortcut.SEND) 1_200L else 550L
        worker.post {
            guarded {
                if (stamp != session.get() || now() > deadline || !available(key)) return@guarded
                val front = resolveWindow(packages, key, onBlocked = Diagnostics::blocked) ?: return@guarded
                val root = front.root
                val actions = ChatActions(
                    this, key, root,
                    current = { stamp == session.get() && now() <= deadline },
                    available = { path -> stillForeground(key, path) },
                )
                try {
                    if (front.key != key) return@guarded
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

    private fun selected(key: WindowKey) = key.app in packages

    private fun wakeForeground() {
        if (packages.isEmpty()) return
        worker.post {
            guarded {
                if (!power.isInteractive || keyguard.isKeyguardLocked) return@guarded
                val front = resolveWindow(packages) ?: return@guarded
                front.root.release()
                accept(front.key, Change.WINDOW, now())
            }
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        val app = event.packageName?.toString() ?: return
        val owner = AppAliases.canonical(app)
        if (owner !in packages) return
        val change = when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> Change.WINDOW
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> Change.CONTENT
            AccessibilityEvent.TYPE_VIEW_FOCUSED -> Change.FOCUS
            else -> return
        }
        val key = WindowKey(owner, event.windowId)
        Diagnostics.received(app)
        if (keyboardOnly && !attached) {
            Diagnostics.checked("키보드 없음")
            return
        }
        if (change == Change.WINDOW) session.incrementAndGet()
        val time = now()
        worker.post { guarded { accept(key, change, time) } }
    }

    private fun accept(key: WindowKey, change: Change, time: Long) {
        if (!selected(key) || !power.isInteractive || keyguard.isKeyguardLocked) return
        if (keyboardOnly && !attached) {
            Diagnostics.checked("키보드 없음")
            return
        }
        // Popup and host events may alternate during streaming. Debounce by
        // logical owner and bind to the actual window at inspection time.
        val hint = current?.takeIf { it.app == key.app } ?: key
        if (current != hint) pendingVerification = null
        current = hint
        retryMissing = true
        scheduledRevision = revision.get()
        cycle.event(hint, change, time)
        if (change == Change.FOCUS) rememberFocused(key)
        schedule()
    }

    private fun rememberFocused(key: WindowKey) {
        if (!available(key)) return
        val node = findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return
        try {
            if (key.owns(node) && node.inputCandidate()) {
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
        selected = selected(key),
        keyboardOnly = keyboardOnly,
        keyboard = attached,
        interactive = power.isInteractive,
        locked = keyguard.isKeyguardLocked,
        foreground = true,
        textFocused = focused,
    )

    private fun stop(reason: String) {
        Diagnostics.checked(reason, inApp = false)
        pendingVerification = null
        cycle.pause()
    }

    private fun waitForInput(reason: String, missing: Boolean = false) {
        Diagnostics.checked(reason)
        cycle.recheck(now(), missing)
    }

    private fun foundFocus(key: WindowKey, field: Field?) {
        field?.let { remember(key, it) }
        val pending = pendingVerification
        if (pending != null && pending.first == key) Diagnostics.acted(pending.second, true)
        else Diagnostics.checked("입력칸 포커스 있음")
        pendingVerification = null
        cycle.focused()
    }

    private fun inspect(hint: WindowKey, ticket: Long) {
        if (!power.isInteractive) return stop("화면 꺼짐")
        if (!selected(hint)) return stop("선택 해제")
        if (keyboardOnly && !attached) return stop("키보드 없음")
        var blocked = false
        val front = resolveWindow(packages, hint, locked = keyguard.isKeyguardLocked) {
            blocked = true
            Diagnostics.blocked(it)
        }
        if (front == null) {
            pendingVerification = null
            cycle.pause()
            if (!blocked) {
                Diagnostics.checked("활성 창 정보 없음", inApp = false)
                // A window transition may briefly leave both root sources empty.
                if (retryMissing) {
                    retryMissing = false
                    cycle.recheck(now())
                }
            }
            return
        }
        val key = front.key
        val root = front.root
        val scan = InputScan(key) { ticket == revision.get() }
        try {
            if (key != hint) {
                current = key
                pendingVerification = null
                cycle.reset(key)
                cycle.event(key, Change.WINDOW, now())
                return
            }
            if (!root.refresh()) return waitForInput("화면 갱신 중")
            if (scan.checkFocus(root)) return foundFocus(key, scan.remembered)
            if (!Diagnostics.attempts.available(SystemClock.elapsedRealtime())) return waitForInput("분당 시도 제한")
            scan.visit(root)
            if (ticket != revision.get()) return cycle.pause()
            if (scan.textFocused) return foundFocus(key, scan.remembered)
            pendingVerification = null

            val node = scan.best(memory[key], front.width)
            scan.report(node)
            if (node == null) return waitForInput(scan.missingReason(), true)
            val field = node.field()
            if (!node.stillInput(key, field)) return waitForInput("입력칸 변경 중", true)
            if (node.isFocused) return foundFocus(key, node.field())
            if (scan.checkFocus(root)) return foundFocus(key, scan.remembered)
            val parent = if (cycle.needsParent(field) && node.strongInput()) node.inputParent(key, field) else null
            try {
                val metrics = resources.displayMetrics
                val canTap = node.strongInput() && !node.isPassword && scan.clearCenter(field) &&
                    InputSafety.safeTap(field.bounds, BoxBounds(0, 0, metrics.widthPixels, metrics.heightPixels),
                        (36 * metrics.density).toInt())
                val action = cycle.nextAction(field, now(), parent != null, canTap)
                if (action == null) {
                    Diagnostics.checked("재시도 대기")
                    return
                }
                val path = if (action == Action.TAP) {
                    val x = field.left + field.width / 2
                    val y = field.bounds.centerY
                    BoxBounds(x, y, x + 1, y + 1)
                } else null
                if (ticket != revision.get() || !available(key)) return stop("창 또는 설정 변경")
                val latest = resolveWindow(packages, key, path) {
                    blocked = true
                    Diagnostics.blocked(it)
                }
                if (latest == null) {
                    if (!blocked) return waitForInput("활성 창 정보 없음")
                    pendingVerification = null
                    return cycle.pause()
                }
                latest.root.release()
                if (latest.key != key) return stop("활성 창 변경")
                if (!latest.pathClear) return waitForInput("탭 위치 가려짐")
                if (!node.stillInput(key, field)) return waitForInput("입력칸 변경 중", true)
                if (node.isFocused) return foundFocus(key, node.field())
                if (scan.checkFocus(root)) return foundFocus(key, scan.remembered)
                if (action == Action.CLICK && !node.strongInput() && !node.isFocusable) {
                    return waitForInput("입력칸 여부 불확실")
                }
                if (action == Action.PARENT && (parent == null || !parent.refresh() || !parent.isClickable ||
                    !parent.isEnabled || !parent.isVisibleToUser || !key.owns(parent) ||
                    !InputSafety.sameArea(field.bounds, parent.field().bounds))
                ) return waitForInput("상위 입력칸 변경")
                if (action == Action.TAP && (!node.strongInput() || node.isPassword || !canTap)) {
                    return waitForInput("탭 위치 불확실")
                }
                if (ticket != revision.get() || !available(key)) return stop("창 또는 설정 변경")
                if (!Diagnostics.attempts.reserve(SystemClock.elapsedRealtime())) return waitForInput("분당 시도 제한")
                pendingVerification = key to action
                when (action) {
                    Action.FOCUS -> node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                    Action.CLICK -> node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    Action.PARENT -> parent?.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    Action.TAP -> tap(field)
                }
                // Check both the node and the actual input focus. The next pass also
                // verifies asynchronous transitions before advancing the ladder.
                if (node.refresh() && node.isFocused && node.inputCandidate()) {
                    foundFocus(key, node.field())
                } else if (scan.checkFocus(root)) {
                    foundFocus(key, scan.remembered)
                } else {
                    Diagnostics.acted(action, false)
                }
            } finally {
                parent?.release()
            }
        } finally {
            scan.release(root)
            root.release()
        }
    }

    private fun tap(field: Field) {
        val path = Path().apply {
            moveTo(field.left + field.width / 2f, field.bounds.centerY.toFloat())
        }
        val tap = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, 60L))
            .build()
        dispatchGesture(tap, null, null)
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
            pendingVerification = null
            memory.clear()
            cycle.reset()
        }
    }

    private inline fun guarded(block: () -> Unit) {
        try {
            block()
        } catch (error: Exception) {
            Diagnostics.checked("서비스 오류")
            worker.removeCallbacks(runCheck)
            val key = current
            val retry = key != null && runCatching { stillForeground(key) }.getOrDefault(false)
            if (retry) {
                cycle.recheck(now())
                schedule()
            } else cycle.pause()
            Errors.record("service", error)
        }
    }

    private fun now() = SystemClock.uptimeMillis()

    override fun onInterrupt() {
        cancelPending()
        wakeForeground()
    }

    override fun onUnbind(intent: Intent): Boolean {
        connected = false
        settings.unregisterOnSharedPreferenceChangeListener(listener)
        input.unregisterInputDeviceListener(this)
        Diagnostics.filter = "연결 대기"
        Diagnostics.connected = false
        Diagnostics.activeCount = 0
        configVersion.incrementAndGet()
        packages = emptySet()
        cancelPending()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (connected) {
            settings.unregisterOnSharedPreferenceChangeListener(listener)
            input.unregisterInputDeviceListener(this)
        }
        connected = false
        Diagnostics.connected = false
        Diagnostics.activeCount = 0
        Diagnostics.filter = "연결 대기"
        unregisterReceiver(screen)
        configVersion.incrementAndGet()
        configuration.removeCallbacksAndMessages(null)
        packages = emptySet()
        cancelPending()
        thread.quitSafely()
        super.onDestroy()
    }
}
