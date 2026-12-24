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

private const val EVENTS = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
    AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED or AccessibilityEvent.TYPE_VIEW_FOCUSED or
    AccessibilityEvent.TYPE_VIEW_SCROLLED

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
    private val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        protect("설정 변경") { if (connected) configure() }
    }
    private val revision = AtomicLong()
    @Volatile private var packages = emptySet<String>()
    @Volatile private var keyboardOnly = true
    @Volatile private var attached = false
    @Volatile private var hideOption = true
    private var lastTyped = 0L
    private var connected = false
    private val shortcuts = ShortcutTracker()
    private val ctrlKeys = CtrlTracker()
    private val inputRevision = AtomicLong()
    private var pendingSend: ShortcutHistory.Entry? = null
    private var options = ShortcutSettings()
    private val session = AtomicLong()
    private val screen = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = protect("화면 상태") {
            if (!connected) return@protect
            if (intent.action != Intent.ACTION_SCREEN_ON && intent.action != Intent.ACTION_USER_PRESENT) {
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
    // A restarted app gets a new window ID. Never holds search or password boxes.
    private val appMemory = mutableMapOf<String, Field>()
    private var earlierShowMode: Int? = null
    private var misses = 0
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

    private inline fun protect(area: String, block: () -> Unit) {
        try {
            block()
        } catch (error: Exception) {
            Diagnostics.failure(area, error)
        }
    }

    private var receiverRegistered = false

    override fun onCreate() = protect("서비스 시작") {
        super.onCreate()
        thread.start()
        worker = Handler(thread.looper)
        configuration = Handler(thread.looper)
        ContextCompat.registerReceiver(this, screen, IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SHUTDOWN)
            addAction(Intent.ACTION_USER_PRESENT)
        }, ContextCompat.RECEIVER_NOT_EXPORTED)
        receiverRegistered = true
    }

    override fun onServiceConnected() = protect("서비스 연결") {
        super.onServiceConnected()
        if (!::worker.isInitialized || !::configuration.isInitialized) {
            Diagnostics.accessIssue = "서비스 초기화 실패"
            return@protect
        }
        Diagnostics.resetDelivery()
        Diagnostics.connected = true
        if (!connected) {
            connected = true
            protect("연결 기록") { serviceChanged(on = true) }
            protect("설정 감지") { settings.registerOnSharedPreferenceChangeListener(listener) }
            protect("키보드 감지") { input.registerInputDeviceListener(this, mainHandler) }
        }
        worker.post { protect("화면 키보드") { clearStaleShowMode() } }
        configure()
    }

    private fun configure(delay: Long = 0L) {
        // SharedPreferences notifies listeners on the UI thread, including during a tap.
        // Stop acting immediately, then do the package and accessibility IPC off that thread.
        val version = configVersion.incrementAndGet()
        Diagnostics.filter = "설정 중"
        Diagnostics.activeCount = 0
        packages = emptySet()
        cancelPending()
        configuration.removeCallbacksAndMessages(null)
        configuration.postDelayed({ protect("서비스 설정") { applyConfiguration(version) } }, delay)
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
            val master = settings.getBoolean(MASTER, true)
            val only = settings.getBoolean(KEYBOARD, true)
            val keyboard = master && try {
                detectKeyboard().detected
            } catch (error: Exception) {
                Diagnostics.failure("키보드 감지", error)
                false
            }
            val selected = if (master) enabledPackages() else emptySet()
            val enabled = if (ServicePolicy.listening(master, selected.isNotEmpty(), only, keyboard))
                selected else emptySet()
            val shortcutsConfig = ShortcutSettings(
                scroll = settings.getBoolean(SCROLL, true),
                send = settings.getBoolean(SEND, true),
                ctrl = settings.getBoolean(USE_CTRL, false),
            )
            val hide = settings.getBoolean(HIDE_KEYBOARD, true)
            if (version != configVersion.get()) return
            val info = requireNotNull(serviceInfo)
            // Null or an empty package filter means "all" on Android.
            val subscriptions = AppAliases.expand(enabled)
            info.packageNames = subscriptions.ifEmpty { setOf(packageName) }.toTypedArray()
            info.eventTypes = if (enabled.isEmpty()) 0 else EVENTS
            val filter = AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS
            val requested = shortcutsConfig.shouldFilter(enabled.isNotEmpty(), only, keyboard)
            fun applyInfo() {
                val flags = info.flags or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
                    AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
                info.flags = if (requested) flags or filter else flags and filter.inv()
                setServiceInfo(info)
            }
            applyInfo()
            val actual = serviceInfo
            val packageMismatch = actual?.packageNames?.toSet() != info.packageNames?.toSet()
            // Only broaden the event filter when the package list itself failed.
            // A missing capability or flag cannot be repaired by receiving more events.
            val fallback = packageMismatch && enabled.isNotEmpty()
            val baseFlags = AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
                AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
            if (fallback) info.packageNames = null
            if (fallback || actual == null || actual.eventTypes != info.eventTypes ||
                actual.flags and baseFlags != baseFlags || ((actual.flags and filter) != 0) != requested
            ) applyInfo()
            val readBack = serviceInfo
            val caps = readBack?.capabilities ?: 0
            val flags = readBack?.flags ?: 0
            val required = AccessibilityServiceInfo.CAPABILITY_CAN_RETRIEVE_WINDOW_CONTENT or
                AccessibilityServiceInfo.CAPABILITY_CAN_PERFORM_GESTURES or
                AccessibilityServiceInfo.CAPABILITY_CAN_REQUEST_FILTER_KEY_EVENTS
            val capable = caps and AccessibilityServiceInfo.CAPABILITY_CAN_REQUEST_FILTER_KEY_EVENTS != 0
            val filtering = flags and filter != 0
            val applied = readBack != null && readBack.eventTypes == info.eventTypes &&
                (enabled.isEmpty() || readBack.packageNames?.toSet() == subscriptions)
            val fallbackVerified = fallback && readBack != null &&
                readBack.packageNames.isNullOrEmpty() && readBack.eventTypes == info.eventTypes
            val issue = ServicePolicy.accessIssue(caps, required, flags, baseFlags, filter,
                requested, applied || fallbackVerified)
            mainHandler.post {
                protect("서비스 적용") {
                    if (!connected || version != configVersion.get()) return@protect
                    keyboardOnly = only
                    attached = keyboard
                    hideOption = hide
                    Diagnostics.serviceKeyboard = keyboard
                    options = shortcutsConfig
                    packages = enabled
                    Diagnostics.accessIssue = issue
                    Diagnostics.filterState(requested, capable, filtering, selected)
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
            mainHandler.post {
                protect("서비스 설정 실패") {
                    if (version == configVersion.get()) {
                        Diagnostics.filter = "설정 실패"
                        Diagnostics.accessIssue = "서비스 설정 실패"
                        Diagnostics.failure("서비스 설정", error)
                    }
                }
            }
            Errors.record("settings", error)
        }
    }

    private val probeKeyboard = Runnable {
        protect("키보드 재확인") {
            val version = configVersion.get()
            val detected = detectKeyboard().detected
            mainHandler.post {
                protect("키보드 변경 적용") {
                    if (connected && version == configVersion.get() && detected != attached) configure()
                }
            }
        }
    }

    private fun updateKeyboard(removed: Boolean = false) {
        if (!connected || !settings.getBoolean(MASTER, true)) return
        if (removed) {
            // Invalidate pending gestures immediately, before the new device inventory.
            configure(delay = 180L)
        } else {
            // Other configuration changes need not reset held keys or rescan all apps.
            configuration.removeCallbacks(probeKeyboard)
            configuration.postDelayed(probeKeyboard, 180L)
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) = protect("기기 설정") {
        super.onConfigurationChanged(newConfig)
        updateKeyboard()
    }

    override fun onInputDeviceAdded(deviceId: Int) = protect("장치 연결") { updateKeyboard() }

    override fun onInputDeviceRemoved(deviceId: Int) = protect("장치 해제") {
        shortcuts.releaseDevice(deviceId)
        ctrlKeys.releaseDevice(deviceId)
        updateKeyboard(removed = true)
    }

    override fun onInputDeviceChanged(deviceId: Int) = protect("장치 변경") {
        ctrlKeys.releaseDevice(deviceId)
        updateKeyboard()
    }

    override fun onKeyEvent(event: KeyEvent): Boolean {
        if (packages.isEmpty()) return false
        return try {
            handleKey(event)
        } catch (error: Exception) {
            Diagnostics.failure("키 입력", error)
            false
        }
    }

    private fun handleKey(event: KeyEvent): Boolean {
        Diagnostics.keyReceived()
        if (event.action != KeyEvent.ACTION_DOWN && event.action != KeyEvent.ACTION_UP) return false
        val down = event.action == KeyEvent.ACTION_DOWN
        val device = event.deviceId
        if (event.keyCode == KeyEvent.KEYCODE_CTRL_LEFT || event.keyCode == KeyEvent.KEYCODE_CTRL_RIGHT) {
            ctrlKeys.change(device, event.keyCode == KeyEvent.KEYCODE_CTRL_RIGHT, down && !event.isCanceled)
            return false
        }
        val key = when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_UP -> ShortcutKey.UP
            KeyEvent.KEYCODE_DPAD_DOWN -> ShortcutKey.DOWN
            KeyEvent.KEYCODE_PAGE_UP -> ShortcutKey.PAGE_UP
            KeyEvent.KEYCODE_PAGE_DOWN -> ShortcutKey.PAGE_DOWN
            KeyEvent.KEYCODE_ENTER -> ShortcutKey.ENTER
            KeyEvent.KEYCODE_NUMPAD_ENTER -> ShortcutKey.NUMPAD_ENTER
            else -> ShortcutKey.OTHER
        }
        // Fold repeats and the paired UP into the original send entry before
        // touching the input revision, querying the window, or recording a key.
        if (shortcuts.finishHeldSend(device, key, down)) return true
        if (down && event.repeatCount == 0) inputRevision.incrementAndGet()
        if (key == ShortcutKey.OTHER) {
            if (down && event.repeatCount == 0 && event.isPrintingKey) typed()
            return false
        }
        val modifiers = ctrlKeys.modifiers(device, KeyEvent.normalizeMetaState(event.metaState))
        val repeat = event.repeatCount > 0
        var pkg: String? = null
        var blocked = false
        var dispatch: Pair<WindowKey, Shortcut>? = null
        return try {
            val expected = options.match(key, modifiers.exact)
            val allowed = !event.isCanceled && packages.isNotEmpty() && power.isInteractive &&
                !keyguard.isKeyguardLocked && (!keyboardOnly || attached)
            var front: WindowKey? = null
            if (allowed && down && expected != null) {
                val window = resolveWindow(packages, observed = { owner, denied ->
                    pkg = owner
                    blocked = denied
                })
                if (window != null) {
                    window.root.release()
                    front = window.key.takeIf { available(it) }
                }
            } else if (allowed && modifiers.modified) {
                // A disabled shortcut or a key release never needs a tree walk.
                val root = rootInActiveWindow
                try {
                    pkg = root?.packageName?.toString()
                } finally {
                    root?.release()
                }
            }
            val consumed = shortcuts.handle(
                device, key, modifiers.exact, down, repeat, now(), options, { front },
                { window, command -> dispatch = window to command },
            )
            val selected = pkg?.let { AppAliases.canonical(it) in packages } == true
            val reason = when {
                dispatch != null -> "처리 대기"
                consumed -> if (down) "반복 처리됨" else "키 해제 처리됨"
                !allowed -> "키보드 또는 화면 상태 확인 필요"
                pkg != null && !selected -> "앱 미선택"
                blocked -> "다른 창에 포커스"
                pkg == null -> "활성 앱 확인 실패"
                key.enter && !options.send -> "보내기 꺼짐"
                !key.enter && !options.scroll -> "스크롤 꺼짐"
                expected == null -> "조합 키 불일치"
                !down || repeat -> "일치하는 누름 없음"
                else -> "대상 창 확인 실패"
            }
            val ticket = Diagnostics.history.record(pkg ?: "?", selected, key, modifiers, down, repeat, reason)
            dispatch?.let { (window, command) -> queueShortcut(window, command, ticket) }
            consumed
        } catch (error: Exception) {
            Diagnostics.history.record(pkg ?: "?", false, key, modifiers, down, repeat, "키 처리 오류")
            Diagnostics.failure("키 필터", error)
            false
        }
    }

    /** Typing with no box focused is the clearest sign of a missed change. */
    private fun typed() {
        val time = now()
        if (time - lastTyped < 2_000) return
        lastTyped = time
        worker.post {
            guarded {
                if (!power.isInteractive || keyguard.isKeyguardLocked) return@guarded
                val front = resolveWindow(packages) ?: return@guarded
                front.root.release()
                cycle.typing()
                accept(front.key, Change.KEY, time)
            }
        }
    }

    // The mode is global, so hold it only while a chosen app is in front. Events from other
    // apps are filtered out by Android, so a light check notices when the user leaves.
    private val watchKeyboard: Runnable = Runnable {
        protect("화면 키보드") {
            if (earlierShowMode == null) return@protect
            var elsewhere = false
            val front = resolveWindow(packages, locked = keyguard.isKeyguardLocked, observed = { pkg, _ ->
                elsewhere = pkg != null && AppAliases.canonical(pkg) !in packages
            })
            front?.root?.release()
            misses = if (front != null) 0 else misses + 1
            if (elsewhere || misses >= 2 || !attached) restoreKeyboard() else watch()
        }
    }

    private fun watch() {
        worker.removeCallbacks(watchKeyboard)
        worker.postDelayed(watchKeyboard, 1_000L)
    }

    /** Call only after checking that a chosen app is in front. */
    private fun hideKeyboard() {
        if (!hideOption || !attached || earlierShowMode != null) return
        val controller = softKeyboardController
        val mode = controller.showMode
        if (mode == SHOW_MODE_HIDDEN || !controller.setShowMode(SHOW_MODE_HIDDEN)) return
        earlierShowMode = mode
        misses = 0
        Diagnostics.keyboardHidden = true
        watch()
    }

    private fun restoreKeyboard() {
        worker.removeCallbacks(watchKeyboard)
        val mode = earlierShowMode ?: return
        earlierShowMode = null
        Diagnostics.keyboardHidden = false
        // Leave a mode chosen meanwhile by the user or another service alone. Android itself
        // resets ours if this service disconnects or dies.
        if (softKeyboardController.showMode == SHOW_MODE_HIDDEN) softKeyboardController.setShowMode(mode)
    }

    // A reboot while hidden leaves the saved setting behind while Android's own state starts
    // at AUTO, and setting AUTO again would then be ignored.
    private fun clearStaleShowMode() {
        if (earlierShowMode != null || softKeyboardController.showMode != SHOW_MODE_AUTO) return
        if (softKeyboardController.setShowMode(SHOW_MODE_HIDDEN)) softKeyboardController.setShowMode(SHOW_MODE_AUTO)
    }

    private fun stillForeground(key: WindowKey, path: BoxBounds? = null): Boolean {
        if (!available(key)) return false
        val front = resolveWindow(packages, key, path, onBlocked = Diagnostics::blocked) ?: return false
        front.root.release()
        return front.key == key && front.pathClear && available(key)
    }

    private data class Command(
        val key: WindowKey, val shortcut: Shortcut, val ticket: ShortcutHistory.Entry?, val stamp: Long,
        val inputStamp: Long, val configurationStamp: Long, val deadline: Long,
    )

    private fun queueShortcut(key: WindowKey, shortcut: Shortcut, ticket: ShortcutHistory.Entry?) {
        val command = Command(key, shortcut, ticket, session.get(), inputRevision.get(), revision.get(),
            now() + if (shortcut == Shortcut.SEND) 2_000L else 550L)
        worker.post { protect("단축키") { execute(command) } }
    }

    private fun execute(command: Command, prior: SendAttempt? = null) {
        val key = command.key
        val sending = command.shortcut == Shortcut.SEND
        val ticket = command.ticket
        fun report(reason: String, search: String? = null, failed: Boolean = sending) =
            Diagnostics.history.update(ticket, reason, search, failedSend = failed)
        fun valid() = now() <= command.deadline && ServicePolicy.commandCurrent(
            command.configurationStamp == revision.get(), session.get() == command.stamp,
            prior != null, !sending || command.inputStamp == inputRevision.get(),
        )
        if (command.configurationStamp != revision.get()) return report("화면 또는 설정 변경")
        if (sending && pendingSend != null && ticket != pendingSend) return report("이전 전송 확인 중")
        if (prior != null) pendingSend = null
        try {
            if (!valid() || !available(key)) return report("창·입력 변경 또는 시간 초과")
            val front = resolveWindow(packages, key, onBlocked = Diagnostics::blocked)
                ?: return report("대상 창 확인 실패")
            val root = front.root
            val actions = try {
                ChatActions(this, key, root, ::valid) { path -> stillForeground(key, path) }
            } catch (error: Exception) {
                root.release()
                throw error
            }
            try {
                if (front.key != key) return report("활성 창 변경")
                hideKeyboard()
                if (!actions.scan(sending) || !valid() || !available(key)) return report("화면 탐색 중 변경")
                actions.focusedField()?.let { remember(key, it) }
                if (sending) {
                    val result = actions.send(memory[key], prior) { session.get() == command.stamp }
                    val failure = prior != null && !prior.clickAccepted && prior.target.method != SendMatch.IME
                    val detail = if (prior != null && result.failed) {
                        listOfNotNull(prior.target.summary(), result.search).joinToString("\n")
                    } else result.search
                    report(if (failure) "클릭 실패 응답 · ${result.reason}" else result.reason, detail, result.failed)
                    val next = result.pending
                    if (next != null) {
                        remember(key, next.field)
                        pendingSend = ticket
                        // Never keep nodes across a click. A rejected click may still have sent.
                        val followup = command.copy(deadline = now() + 1_700L)
                        worker.postDelayed({ protect("전송 확인") { execute(followup, next) } }, 500L)
                    }
                    if (prior == null && next == null) return
                    cycle.reset(key)
                    cycle.event(key, Change.CONTENT, now())
                } else {
                    if (!actions.scroll(command.shortcut, memory[key])) return report("스크롤 실패")
                    report("스크롤 처리됨")
                    cycle.afterScroll(key, now())
                }
                current = key
                scheduledRevision = revision.get()
                schedule()
            } finally {
                try { actions.release() } finally { root.release() }
            }
        } catch (error: Exception) {
            report("단축키 동작 오류")
            Diagnostics.failure("단축키", error)
            Errors.record("shortcut", error)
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

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = protect("창 이벤트") {
        if (event != null && packages.isNotEmpty()) acceptEvent(event)
    }

    private fun acceptEvent(event: AccessibilityEvent) {
        val app = event.packageName?.toString() ?: return
        val owner = AppAliases.canonical(app)
        if (owner !in packages) return
        val change = when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> Change.WINDOW
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> Change.CONTENT
            AccessibilityEvent.TYPE_VIEW_FOCUSED -> Change.FOCUS
            AccessibilityEvent.TYPE_VIEW_SCROLLED -> return scrolled(event, WindowKey(owner, event.windowId))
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

    private fun scrolled(event: AccessibilityEvent, key: WindowKey) {
        // A long message also scrolls inside its own box.
        if (event.className?.contains("EditText") == true || keyboardOnly && !attached) return
        val time = now()
        worker.post {
            guarded {
                cycle.moved(current?.takeIf { it.app == key.app } ?: key, time, raisesKeyboard = !attached)
                schedule()
            }
        }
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
        if (change == Change.FOCUS || change == Change.KEY) rememberFocused(key)
        // Hide before the app raises the keyboard. Content events reach the same call in inspect().
        if (change != Change.CONTENT && hideOption && attached && earlierShowMode == null) {
            resolveWindow(packages, hint)?.let {
                it.root.release()
                hideKeyboard()
            }
        }
        schedule()
    }

    private fun rememberFocused(key: WindowKey) {
        if (!available(key)) return
        val node = findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return
        try {
            if (key.owns(node) && node.inputCandidate()) {
                remember(key, node.field())
                cycle.typing()
            }
        } finally {
            node.release()
        }
    }

    private fun remember(key: WindowKey, field: Field) {
        memory.remove(key)
        memory[key] = field
        if (memory.size > 8) memory.remove(memory.keys.first())
        if (!field.search && !field.password) appMemory[key.app] = field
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
        if (pendingSend != null) return cycle.recheck(now())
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
            if (blocked) cycle.pause() else {
                Diagnostics.checked("활성 창 정보 없음", inApp = false)
                // A window transition may briefly leave both root sources empty.
                if (retryMissing) {
                    retryMissing = false
                    cycle.recheck(now())
                } else cycle.pause()
            }
            return
        }
        val key = front.key
        val root = front.root
        val scanEnd = now() + 900
        val scan = InputScan(AndroidTree(key), root) { ticket == revision.get() && now() < scanEnd }
        try {
            if (key != hint) {
                current = key
                pendingVerification = null
                cycle.reset(key)
                cycle.event(key, Change.WINDOW, now())
                return
            }
            hideKeyboard()
            if (!root.refresh()) return waitForInput("화면 갱신 중")
            if (scan.checkFocus()) return foundFocus(key, scan.remembered)
            if (!Diagnostics.attempts.available(SystemClock.elapsedRealtime())) return waitForInput("분당 시도 제한")
            scan.run()
            if (ticket != revision.get()) return cycle.pause()
            if (scan.textFocused) return foundFocus(key, scan.remembered)
            pendingVerification = null

            val previous = memory[key] ?: appMemory[key.app]
            val choice = FocusPolicy.choose(scan.fields, previous, front.width, resources.displayMetrics.heightPixels)
            Diagnostics.scanned(scan.report(key.app, previous, choice))
            if (choice == null) return waitForInput(scan.missingReason(), true)
            val node = scan.node(choice.field)
            val field = node.field()
            if (!node.stillInput(key, field)) return waitForInput("입력칸 변경 중", true)
            if (node.isFocused) return foundFocus(key, node.field())
            if (scan.checkFocus()) return foundFocus(key, scan.remembered)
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
                if (scan.checkFocus()) return foundFocus(key, scan.remembered)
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
                } else if (scan.checkFocus()) {
                    foundFocus(key, scan.remembered)
                } else {
                    Diagnostics.acted(action, false)
                }
            } finally {
                parent?.release()
            }
        } finally {
            try { scan.release() } finally { root.release() }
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
        ctrlKeys.clear()
        revision.incrementAndGet()
        if (!::worker.isInitialized) return
        worker.removeCallbacksAndMessages(null)
        worker.post {
            protect("예약 작업 취소") {
                current = null
                Diagnostics.history.update(pendingSend, "화면 또는 설정 변경", failedSend = true)
                pendingSend = null
                pendingVerification = null
                memory.clear()
                restoreKeyboard()
                cycle.reset()
            }
        }
    }

    private inline fun guarded(block: () -> Unit): Unit = protect("포커스 작업") {
        try {
            block()
        } catch (error: Exception) {
            Diagnostics.failure("포커스 확인", error)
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

    override fun onInterrupt() = protect("서비스 중단") {
        cancelPending()
        if (connected) wakeForeground()
    }

    private fun disconnect() {
        val wasConnected = connected
        connected = false
        configVersion.incrementAndGet()
        packages = emptySet()
        Diagnostics.connected = false
        Diagnostics.accessIssue = null
        Diagnostics.resetDelivery()
        Diagnostics.activeCount = 0
        Diagnostics.filter = "연결 대기"
        if (::configuration.isInitialized) configuration.removeCallbacksAndMessages(null)
        protect("작업 정리") { cancelPending() }
        if (wasConnected) {
            protect("설정 감지 종료") { settings.unregisterOnSharedPreferenceChangeListener(listener) }
            protect("장치 감지 종료") { input.unregisterInputDeviceListener(this) }
        }
    }

    override fun onUnbind(intent: Intent): Boolean {
        protect("서비스 연결 해제") { disconnect() }
        // Android calls this when the user turns the service off, not when an update kills it.
        protect("연결 기록") { serviceChanged(on = false) }
        return try {
            super.onUnbind(intent)
        } catch (error: Exception) {
            Diagnostics.failure("서비스 연결 해제", error)
            false
        }
    }

    override fun onDestroy() {
        protect("서비스 종료") { disconnect() }
        if (receiverRegistered) protect("화면 감지 종료") { unregisterReceiver(screen) }
        protect("작업 스레드 종료") { thread.quitSafely() }
        protect("서비스 종료") { super.onDestroy() }
    }
}
