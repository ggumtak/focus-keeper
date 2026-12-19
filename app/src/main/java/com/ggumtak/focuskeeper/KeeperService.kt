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
    @Volatile private var dialog: WindowKey? = null
    @Volatile private var popupUntil = 0L
    @Volatile private var hosted: WindowKey? = null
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
    // One settling check after a transient popup; never reschedule it while blocked.
    private val afterPopup = Runnable {
        guarded {
            val active = shortcutWindow() ?: return@guarded
            accept(active, Change.WINDOW, now())
        }
    }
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
        Diagnostics.host = null
        hosted = null
        packages = emptySet()
        cancelPending()
        configuration.removeCallbacksAndMessages(null)
        configuration.post { applyConfiguration(version) }
    }

    @Suppress("DEPRECATION")
    private fun enabledPackages(): Set<String> {
        if (!settings.getBoolean(MASTER, true)) return emptySet()
        val selected = settings.selected
        if (selected.isEmpty()) return emptySet()
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return packageManager.queryIntentActivities(launcher, 0).asSequence()
            .map { it.activityInfo.packageName }
            .filter { it in selected }
            .toSet()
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
            val subscriptions = if (GEMINI in enabled) enabled + GOOGLE_HOST else enabled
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
                    current = { stamp == session.get() && now() <= deadline && !blockedByDialog(key) },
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

    private fun blockedByDialog(key: WindowKey) = dialog == key && now() < popupUntil

    private fun selected(key: WindowKey): Boolean =
        key.app in packages || (GEMINI in packages && hosted == key)

    private fun wakeForeground() {
        if (packages.isEmpty()) return
        worker.post {
            guarded {
                if (!power.isInteractive || keyguard.isKeyguardLocked) return@guarded
                val root = rootInActiveWindow ?: return@guarded
                try {
                    val app = root.packageName?.toString() ?: return@guarded
                    val key = WindowKey(app, root.windowId)
                    if (selected(key)) accept(key, Change.WINDOW, now())
                } finally {
                    root.release()
                }
            }
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        val app = event.packageName?.toString() ?: return
        val host = app == GOOGLE_HOST && GEMINI in packages && app !in packages
        if (app !in packages && !host) return
        val change = when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> Change.WINDOW
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> Change.CONTENT
            AccessibilityEvent.TYPE_VIEW_FOCUSED -> Change.FOCUS
            else -> return
        }
        val key = WindowKey(app, event.windowId)
        val type = if (change == Change.WINDOW) event.className?.toString().orEmpty() else ""
        if (host) {
            // Some Gemini launchers redirect to the Google app. A general Google
            // window must never inherit permission merely from the launcher package.
            if (change == Change.WINDOW && key.id >= 0) {
                if (isGeminiActivity(type)) hosted = key
                else if (key != hosted || type.endsWith("Activity")) hosted = null
            }
            if (hosted != key) {
                Diagnostics.host = "Google 창 · Gemini 여부 미확인"
                return
            }
            Diagnostics.host = "Gemini 호스트 확인"
        } else Diagnostics.host = null
        Diagnostics.received(app)
        if (keyboardOnly && !attached) {
            Diagnostics.checked("키보드 없음")
            return
        }
        if (key.id < 0) {
            wakeForeground()
            return
        }
        if (change == Change.WINDOW) {
            session.incrementAndGet()
            // A popup can use its host's window ID and disappear without a second
            // state event. Actual overlay windows are independently checked on every pass.
            popupUntil = when {
                type.contains("Dialog", true) -> Long.MAX_VALUE
                type.contains("PopupWindow", true) -> now() + 1_200L
                else -> 0L
            }
            dialog = if (popupUntil == 0L) null else key
        }
        val time = now()
        worker.post { guarded { accept(key, change, time) } }
    }

    private fun accept(key: WindowKey, change: Change, time: Long) {
        if (!selected(key) || !power.isInteractive || keyguard.isKeyguardLocked) return
        if (keyboardOnly && !attached) {
            Diagnostics.checked("키보드 없음")
            return
        }
        if (current != key) pendingVerification = null
        current = key
        scheduledRevision = revision.get()
        cycle.event(key, change, time)
        if (change == Change.FOCUS) rememberFocused(key)
        schedule()
    }

    private fun rememberFocused(key: WindowKey) {
        if (!available(key) || foregroundWidth(key) == null) return
        val node = findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return
        try {
            if (node.windowId == key.id && node.packageName?.toString() == key.app && node.inputCandidate()) {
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
        foreground = !blockedByDialog(key),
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

    private fun inspect(key: WindowKey, ticket: Long) {
        if (!power.isInteractive || keyguard.isKeyguardLocked) return stop("화면 꺼짐 또는 잠김")
        if (!selected(key)) return stop("선택 해제")
        if (keyboardOnly && !attached) return stop("키보드 없음")
        val width = foregroundWidth(key)
        if (width == null || blockedByDialog(key)) {
            // A popup event can outlive the popup. Resolve the actual host once.
            stop(if (blockedByDialog(key)) "대화상자 표시 중" else "다른 창이 위에 있음")
            val active = shortcutWindow()
            if (active != null && active != key) {
                accept(active, Change.WINDOW, now())
            } else if (active == null && selected(key)) {
                val host = rootInActiveWindow ?: return
                try {
                    if (host.packageName?.toString() == key.app && host.windowId == key.id) {
                        worker.removeCallbacks(afterPopup)
                        worker.postDelayed(afterPopup, 1_500L)
                    }
                } finally {
                    host.release()
                }
            }
            return
        }
        worker.removeCallbacks(afterPopup)
        val root = rootInActiveWindow ?: return waitForInput("활성 창 정보 없음")
        val scan = InputScan(key) { ticket == revision.get() }
        try {
            if (root.windowId != key.id || root.packageName?.toString() != key.app) {
                return stop("활성 앱 또는 창 변경")
            }
            if (!root.refresh()) return waitForInput("화면 갱신 중")
            if (scan.checkFocus(root)) return foundFocus(key, scan.remembered)
            if (!Diagnostics.attempts.available(SystemClock.elapsedRealtime())) return waitForInput("분당 시도 제한")
            scan.visit(root)
            if (ticket != revision.get()) return cycle.pause()
            if (scan.textFocused) return foundFocus(key, scan.remembered)
            pendingVerification = null

            val node = scan.best(memory[key], width) ?: return waitForInput(scan.missingReason(), true)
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
                if (foregroundWidth(key) == null || !available(key) || ticket != revision.get()) {
                    return stop("창 또는 설정 변경")
                }
                if (!node.stillInput(key, field)) return waitForInput("입력칸 변경 중", true)
                if (node.isFocused) return foundFocus(key, node.field())
                if (scan.checkFocus(root)) return foundFocus(key, scan.remembered)
                if (action == Action.CLICK && !node.strongInput() && !node.isFocusable) {
                    return waitForInput("입력칸 여부 불확실")
                }
                if (action == Action.PARENT && (parent == null || !parent.refresh() || !parent.isClickable ||
                    !parent.isEnabled || !parent.isVisibleToUser || parent.windowId != key.id ||
                    parent.packageName?.toString() != key.app ||
                    !InputSafety.sameArea(field.bounds, parent.field().bounds))
                ) return waitForInput("상위 입력칸 변경")
                if (action == Action.TAP && (!node.strongInput() || node.isPassword || !canTap ||
                        foregroundWidth(key) == null)
                ) {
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
            val retry = key != null && runCatching { available(key) && foregroundWidth(key) != null }.getOrDefault(false)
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
