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
import android.graphics.Rect
import android.graphics.Region
import android.graphics.RegionIterator
import android.hardware.input.InputManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.core.content.ContextCompat
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

private const val EVENTS = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
    AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED or AccessibilityEvent.TYPE_VIEW_FOCUSED or
    AccessibilityEvent.TYPE_VIEW_SCROLLED

internal const val GESTURE_WAIT = 60L
/** The longest wait for Android to drop the touch layer, see whenClear. */
private const val LAYER_WAIT = 400L
/** The longest time keys may wait for one touch, and for the keyboard app to start again after it. */
private const val PASS_LIMIT = 1_000L
private const val RESTART_WAIT = 500L
/** Time after the touch for a first letter to show that the on-screen keyboard is not wanted. */
private const val QUIET = 100L
/** Older Android cannot read the window list afresh, so a key that waits would hold up the touch too. */
private val keysCanWait = Build.VERSION.SDK_INT >= 33
/** Android lets a key go by itself after 500 ms, but repeats one that is 400 ms old. */
private const val KEY_WAIT = 300L
internal const val RAISED = "raised"
internal const val HIDING = "hiding"
/** Shorter than this, Android brings the keyboard back as soon as it may. */
private const val HIDE = 1_000L
/** A key that ends the hiding waits for the keyboard app, which would hold it back otherwise. */
private const val UNHIDE_WAIT = 100L
/** The same for one that gives the box the focus back. */
private const val WAKE_WAIT = 350L
private const val FOLLOW = 200L
/** An app that opens the closed keyboard again leaves it away for only about 0.1 s. */
private const val OPEN_LOOK = 100L
private const val POINTER_REST = 3_000L
/** Since version 11 Android tells hidden apps of a changed setting only after 10 s. */
private const val NEWS_WAIT = 12_000L
private const val CLOSING = 1_200L // By then a keyboard that was told to go is gone, even on a slow phone.
private const val BEGUN = 60L // By then the app has the first part of a repeated touch.

/** Older versions cannot raise the keyboard beside a physical one. */
internal val touchKeyboardSupported = Build.VERSION.SDK_INT >= 29

class KeeperService : AccessibilityService(), InputManager.InputDeviceListener {
    private val thread = HandlerThread("Keeper")
    private lateinit var worker: Handler
    // Share the worker thread but keep configuration independent of focus-task cancellation.
    private lateinit var configuration: Handler
    private val mainHandler = Handler(Looper.getMainLooper())
    private val configVersion = AtomicLong()
    private val input by lazy { requireNotNull(getSystemService(InputManager::class.java)) }
    private val power by lazy { requireNotNull(getSystemService(PowerManager::class.java)) }
    private val accessibility by lazy { requireNotNull(getSystemService(AccessibilityManager::class.java)) }
    private val keyguard by lazy { requireNotNull(getSystemService(KeyguardManager::class.java)) }
    private val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        // The scroll distance is read at each key press.
        if (key != SCROLL_SIZE) protect("설정 변경") { if (connected) configure() }
    }
    private val revision = AtomicLong()
    @Volatile private var packages = emptySet<String>()
    @Volatile private var keyboardOnly = true
    @Volatile private var attached = false
    @Volatile private var touchOnly = true
    private var lastTyped = 0L
    @Volatile private var typedAt = 0L
    private var sent = false
    private var connected = false
    private val shortcuts = ShortcutTracker()
    private val ctrlKeys = CtrlTracker()
    private val inputRevision = AtomicLong()
    private val shortcutRevision = AtomicLong()
    private var shortcutsRun = 0L // The last shortcut the worker got to.
    private val sendRevision = AtomicLong()
    private var pendingSend: ShortcutHistory.Entry? = null
    private var pendingPressed = false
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

    /** A finger touch on its way to the app. */
    private inner class Passing {
        private val until = now() + PASS_LIMIT
        @Volatile private var gate = CountDownLatch(1)
        @Volatile var typed = false
            private set

        fun hold() { gate = CountDownLatch(1) }
        fun over() = gate.countDown()
        fun await(end: Long) {
            typed = true // First, so that the keyboard is not raised between the two.
            gate.await(minOf(end, until) - now(), TimeUnit.MILLISECONDS)
        }
    }

    @Volatile private var passing: Passing? = null
    private val keysDown = mutableMapOf<Pair<Int, Int>, Long>() // Only the main thread touches this.

    // Only the worker touches these. No event or node survives a scan.
    private var current: WindowKey? = null
    private var scheduledRevision = 0L
    private var pendingVerification: Pair<WindowKey, Action>? = null
    private var focusMoved = -1_000L // When this app last gave the focus to another box than the one used before.
    private val memory = linkedMapOf<WindowKey, Field>()
    // A restarted app gets a new window ID. Never holds search or password boxes.
    private val appMemory = mutableMapOf<String, Field>()
    private var misses = 0
    private var lostAt = 0L
    private val gate = KeyboardGate()
    private val layer = TouchLayer(this, { lowerLayer(POINTER_REST) }, ::touched)
    private var layerRest = 0L
    private var followUntil = 0L
    // The keyboard app was hidden when it was told to stay down, so it may come back once.
    @Volatile private var mayReturn = false
    // It was on screen then, but the app may have hidden it before it heard of that.
    private var unsure = false
    private var raisedAt = 0L
    private var loweredAt = 0L
    private var loweredUp = false // It was still on screen then, and needs a moment to go.
    private var lookedAt = 0L
    private var hidAt = 0L
    @Volatile private var hides = 0
    private var restedIn: WindowKey? = null // The box rests there, also after a look at another app.
    private var wasUp: WindowKey? = null // The keyboard was up there, see unwatched().
    private var goneSince = 0L
    private var sentAt = -3_000L
    private var lookPending = false
    @Volatile private var turnedAt = -2_000L
    @Volatile private var hiding = false
    private val modeLock = Any() // A key press changes the mode from the main thread.
    private var seenWindows: List<WindowMark>? = null
    private var skipped = 0
    private var messageBox: Pair<WindowKey, Field>? = null
    private var lastBox: AccessibilityNodeInfo? = null // The same box, to ask it where it is.
    private val cycle = FocusCycle()
    private var retryMissing = true
    private val runCheck = Runnable(::check)
    private fun check() {
        guarded {
            val key = current ?: return@guarded
            if (scheduledRevision != revision.get()) return@guarded
            // A check that is overdue would run ahead of a waiting shortcut, over and over.
            if (shortcutsRun != shortcutRevision.get()) {
                worker.post(runCheck)
                return@guarded
            }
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
        protect("화면 키보드") { undoRaise() }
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
            val hide = touchKeyboardSupported && settings.getBoolean(TOUCH_KEYBOARD, true)
            if (version != configVersion.get()) return
            val info = requireNotNull(serviceInfo)
            // Null or an empty package filter means "all" on Android.
            val subscriptions = AppAliases.expand(enabled)
            info.packageNames = subscriptions.ifEmpty { setOf(packageName) }.toTypedArray()
            info.eventTypes = if (enabled.isEmpty()) 0 else EVENTS
            val filter = AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS
            val requested = shortcutsConfig.shouldFilter(enabled.isNotEmpty(), only, keyboard, hide)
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
                    if (keyboard && !attached) worker.post { restedIn = null } // The box had its focus meanwhile.
                    attached = keyboard
                    touchOnly = hide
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
        turnedAt = now()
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
        waitForTouch(event, down)
        if (down && event.repeatCount == 0) {
            if (wantsBox(event) && stopHiding() && keysCanWait) Passing().await(event.eventTime + UNHIDE_WAIT)
            if (gate.resting && wantsBox(event)) wakeBox(event.eventTime + WAKE_WAIT, presses = event.keyCode in pressingKeys)
        }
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
        if (down && event.keyCode in writingKeys && !event.isCtrlPressed && !event.isAltPressed) {
            typedAt = now()
            hides = 0
        }
        // Fold repeats and the paired UP into the original send entry before
        // touching the input revision, querying the window, or recording a key.
        if (shortcuts.finishHeldSend(device, key, down)) return true
        if (down && event.repeatCount == 0) inputRevision.incrementAndGet()
        if (key == ShortcutKey.OTHER) {
            if (down && event.repeatCount == 0 && event.isPrintingKey) typed(wantsBox(event))
            return down && hidesAlt(event)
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

    /** The arrow of a scroll shortcut never reaches the app, so its Alt would seem to be pressed alone,
     * and Gboard opens fully on that. Other keys still say that Alt is held. Its release does go
     * through, as Android waits for it after Alt+Tab. The right one may switch the language in other
     * keyboard apps. */
    private fun hidesAlt(event: KeyEvent): Boolean {
        val right = event.keyCode == KeyEvent.KEYCODE_ALT_RIGHT
        if (!right && event.keyCode != KeyEvent.KEYCODE_ALT_LEFT) return false
        if (!touchOnly || !attached || !options.scroll || options.ctrl || event.isCtrlPressed || event.isMetaPressed ||
            !power.isInteractive || keyguard.isKeyguardLocked || right && !usesGboard()) return false
        val front = resolveWindow(packages) ?: return false
        front.root.release()
        return available(front.key)
    }

    /** The first keys after a touch would overtake it and land at the old cursor, or get lost while
     * the keyboard app starts again. Android waits for this answer, and holding back the main thread
     * keeps all keys in order. A key still down from before would repeat if its release came late. */
    private fun waitForTouch(event: KeyEvent, down: Boolean) {
        val code = event.deviceId to event.keyCode
        if (!down) keysDown.remove(code)
        if (!down || event.repeatCount > 0 || event.isCtrlPressed || event.isAltPressed || event.isMetaPressed) return
        if (!event.isPrintingKey && event.keyCode !in editingKeys) return
        keysDown[code] = event.eventTime
        passing?.await(keysDown.values.min() + KEY_WAIT)
    }

    /** These write too, but Android does not count them as printing. */
    private val writingKeys = setOf(KeyEvent.KEYCODE_SPACE, KeyEvent.KEYCODE_DEL, KeyEvent.KEYCODE_FORWARD_DEL)
    private val pressingKeys = setOf(KeyEvent.KEYCODE_SPACE, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER)
    private val editingKeys = setOf(KeyEvent.KEYCODE_SPACE, KeyEvent.KEYCODE_DEL, KeyEvent.KEYCODE_FORWARD_DEL,
        KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER)

    /** Not Ctrl + C, which copies what is selected in the chat. */
    private fun wantsBox(event: KeyEvent) = !event.isAltPressed && !event.isMetaPressed &&
        if (event.isCtrlPressed) event.keyCode == KeyEvent.KEYCODE_V else event.isPrintingKey || event.keyCode in editingKeys

    /** The box rests without the focus since the keyboard was closed. The first key wants it back, and
     * waits for it, so that the letter is not lost. */
    private fun wakeBox(end: Long, presses: Boolean) {
        gate.wake()
        typedAt = now()
        val pass = Passing()
        worker.post {
            guarded {
                val front = if (power.isInteractive && !keyguard.isKeyguardLocked) resolveWindow(packages) else null
                front?.root?.release()
                if (front == null || !available(front.key)) return@guarded pass.over()
                restedIn = null
                // The user may have moved on to a search box meanwhile.
                if (boxFocused(front.key, orButton = presses)) return@guarded pass.over()
                cycle.reset(front.key)
                cycle.typing()
                // A key may not wait for the whole window to be read, so that comes later.
                val given = boxRemains(front.key) && lastBox?.performAction(AccessibilityNodeInfo.ACTION_FOCUS) == true
                if (!given) {
                    accept(front.key, Change.KEY, now())
                    current?.let { inspect(it, revision.get()) }
                    schedule()
                } else worker.postDelayed({ guarded { accept(front.key, Change.KEY, now()) } }, WAKE_WAIT)
                whenFocused(front.key, pass, end)
            }
        }
        if (keysCanWait) pass.await(end)
    }

    /** With [orButton] also true for a button reached with Tab, which Enter and Space press. */
    private fun boxFocused(key: WindowKey, orButton: Boolean = false): Boolean {
        readAfresh()
        val node = findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return false
        return (key.owns(node) && (node.acceptsText() || orButton && node.isClickable)).also { node.release() }
    }

    /** The app may ask for the keyboard again here. It stays until the typing rests, as the box may
     * lose the focus, and the next letter, when it goes. */
    private fun whenFocused(key: WindowKey, pass: Passing, end: Long) {
        // A web page tells of its focus late, and the keyboard may come first.
        if (boxFocused(key) || showing() || now() >= end) pass.over()
        else worker.postDelayed({ guarded { whenFocused(key, pass, end) } }, 20L)
    }

    /** Typing with no box focused is the clearest sign of a missed change. */
    private fun typed(writes: Boolean) {
        val time = now()
        typedAt = time
        hides = 0
        if (time - lastTyped < 2_000) return
        lastTyped = time
        worker.post {
            // The first key may bring up a thin bar that pushes the box up.
            if (gate.state == KeyboardGate.State.HELD) follow()
            guarded {
                if (!power.isInteractive || keyguard.isKeyguardLocked) return@guarded
                val front = resolveWindow(packages) ?: return@guarded
                front.root.release()
                if (writes && gate.state == KeyboardGate.State.FREE) restedIn = null
                cycle.typing()
                accept(front.key, Change.KEY, time)
            }
        }
    }

    // Events from other apps are filtered out by Android, so a light check notices when the user leaves.
    private val watchKeyboard: Runnable = Runnable {
        protect("화면 키보드") {
            if (gate.state == KeyboardGate.State.FREE) return@protect
            val following = now() < followUntil
            val open = gate.state == KeyboardGate.State.OPEN
            // A keyboard that the user closed must not be allowed any longer than it takes to see that.
            watch(if (open) OPEN_LOOK else if (following) FOLLOW else 1_000L) // First, so an error below cannot end the watch with the keyboard still allowed.
            // Leaving the app or moving the box changes the window list. Reading the apps can wait until then.
            val marks = windowMarks()
            if (!following && misses == 0 && marks == seenWindows && (open || !unsure && !showing()) && ++skipped < if (open) 50 else 5) {
                closeIfDone()
                if (sent) lowerSent()
                return@protect
            }
            seenWindows = marks
            skipped = 0
            var owner: String? = null
            val front = resolveWindow(packages, locked = keyguard.isKeyguardLocked, observed = { pkg, _ ->
                owner = pkg?.let(AppAliases::canonical)
            })
            front?.root?.release()
            // A window change may briefly leave no owner.
            if (owner != null) misses = 0 else if (!following) misses++
            if (!attached || misses >= 2 || owner != null && owner !in packages)
                return@protect releaseKeyboard()
            closeIfDone()
            if (sent) lowerSent()
            checkTold()
            if (owner != null) putDown()
            if (gate.state == KeyboardGate.State.HELD &&
                (keyboardShownByAndroid() != false || accessibility.isTouchExplorationEnabled)
            ) return@protect releaseKeyboard()
            if (front == null) removeLayer() else {
                refreshBox(front.key)
                placeLayer(front.key)
            }
        }
    }

    private data class WindowMark(val id: Int, val type: Int, val focused: Boolean, val active: Boolean, val bounds: Rect)

    @Suppress("DEPRECATION")
    private fun windowMarks() = windows.orEmpty().mapNotNull {
        val mark = WindowMark(it.id, it.type, it.isFocused, it.isActive, Rect().also(it::getBoundsInScreen))
            .takeUnless { _ -> it.title?.toString() == TOUCH_LAYER }
        if (Build.VERSION.SDK_INT < 33) runCatching { it.recycle() }
        mark
    }

    private val restoreLayer = Runnable {
        seenWindows = null
        if (gate.state == KeyboardGate.State.HELD) watch(0)
    }

    private fun watch(delay: Long = 1_000L) {
        worker.removeCallbacks(watchKeyboard)
        worker.postDelayed(watchKeyboard, delay)
    }

    /** The box is about to move, so check often for a moment. */
    private fun follow() {
        followUntil = now() + 1_500L
        watch(FOLLOW)
    }

    /** The keyboard moves the box without telling this service, so follow the focused box. A scroll
     * often takes the focus and the keyboard away, and then the same box comes down on its own. */
    private fun refreshBox(key: WindowKey) {
        val focused = findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (focused != null && key.owns(focused) && focused.refresh() && focused.acceptsText()) {
            if (focused.inputCandidate()) aim(key, focused.field()) else messageBox = null
            lastBox?.release()
            lastBox = focused.takeIf { messageBox != null }
            return if (lastBox == null) focused.release() else Unit
        }
        focused?.release() // A web page has the focus itself once its box lost it.
        val box = lastBox?.takeIf { it.hashCode() == messageBox?.second?.node && key.owns(it) } ?: return
        if (box.refresh() && box.isVisibleToUser && box.inputCandidate()) aim(key, box.field())
    }

    /**
     * Android itself keeps the on-screen keyboard down beside a physical one while its own setting is
     * off. SHOW_MODE_HIDDEN would do so too, but Gboard then holds back physical typing until the
     * keyboard is shown. So this only watches for a touch. Call after checking that a chosen app is in front.
     */
    private fun guardKeyboard() {
        if (!touchOnly || !attached || gate.state != KeyboardGate.State.FREE) return
        // Touches mean something else while a screen reader explores by touch.
        if (keyboardShownByAndroid() != false || accessibility.isTouchExplorationEnabled) return
        misses = 0
        seenWindows = null
        gate.hold()
        // A closed keyboard stays closed after a look at another app or the notifications.
        if (current != null && current == restedIn) gate.rest()
        watch()
    }

    /** Without the round button that Gboard floats far above its thin bar. */
    private fun keyboardHeight(): Int = windows.orEmpty().filter { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
        .maxOfOrNull { window ->
            val bounds = Rect().also(window::getBoundsInScreen)
            if (Build.VERSION.SDK_INT < 30) return@maxOfOrNull bounds.height()
            val parts = RegionIterator(Region().also(window::getRegionInScreen))
            val part = Rect()
            val wide = Rect()
            while (parts.next(part)) if (part.width() >= minOf(bounds.width(), fullHeight())) wide.union(part)
            wide.height()
        } ?: 0

    /** A thin bar takes up to a sixth of a phone held sideways. */
    private fun fullHeight(): Int {
        val dp = resources.displayMetrics.density
        return (screenBounds().height / 6).coerceIn((90 * dp).toInt(), (120 * dp).toInt())
    }

    /** Beside a physical keyboard some leave only a thin bar, which does not count. */
    private fun showing() = keyboardHeight() >= fullHeight()

    /** Android undoes this by itself if the service disconnects or dies. */
    private fun raiseKeyboard(): Boolean = synchronized(modeLock) {
        stopHiding()
        if (softKeyboardController.showMode != SHOW_MODE_AUTO) return@synchronized false
        // First, as the change also turns on the Android setting that the app shows a hint about.
        updatePrefs.edit().putBoolean(RAISED, true).apply()
        if (!softKeyboardController.setShowMode(SHOW_MODE_IGNORE_HARD_KEYBOARD)) {
            updatePrefs.edit().remove(RAISED).apply()
            return@synchronized false
        }
        hides = 0
        restedIn = null
        mayReturn = false
        unsure = false
        sent = false
        lostAt = 0L
        raisedAt = now()
        gate.open(raisedAt)
        follow()
        true
    }

    private fun lowerKeyboard() {
        if (gate.state != KeyboardGate.State.OPEN) return
        val up = showing()
        // Closed already, by the user or the app. Its app does not know yet that it must stay down.
        val closed = gate.seen && !up
        gate.hold()
        if (closed) restBox()
        sent = false
        loweredUp = up
        mayReturn = !up && (Build.VERSION.SDK_INT >= 30 || usesGboard())
        loweredAt = now()
        unsure = up && (Build.VERSION.SDK_INT >= 30 || usesGboard())
        if (softKeyboardController.showMode == SHOW_MODE_IGNORE_HARD_KEYBOARD)
            softKeyboardController.setShowMode(SHOW_MODE_AUTO)
        updatePrefs.edit().remove(RAISED).apply()
        untold = mayReturn && Build.VERSION.SDK_INT >= 30
        worker.removeCallbacks(settled)
        worker.postDelayed(settled, NEWS_WAIT)
        follow()
        // The page changes size, which may drop the focus. A check that is due soon would only move back.
        worker.postDelayed({ if (cycle.due.let { it == null || it > now() + 400 }) wakeForeground() }, 700L)
    }

    /** Changing the mode restarts the keyboard app, which garbles a syllable being typed. */
    private fun typing() = now() - typedAt < 1_500L

    /** The message was sent, unless the next one is already being typed. */
    private fun lowerSent() {
        sent = gate.state == KeyboardGate.State.OPEN && typing()
        if (!sent) lowerKeyboard()
    }

    /** Android undoes a raise by itself, except when the phone restarts during one. */
    private fun undoRaise() {
        for ((mark, mode) in listOf(RAISED to SHOW_MODE_IGNORE_HARD_KEYBOARD, HIDING to SHOW_MODE_HIDDEN)) {
            if (!updatePrefs.getBoolean(mark, false)) continue
            // Setting it again first makes Android restore the user's own choice, not the changed one.
            softKeyboardController.setShowMode(mode)
            if (softKeyboardController.setShowMode(SHOW_MODE_AUTO)) updatePrefs.edit().remove(mark).apply()
        }
    }

    private fun usesGboard() = Settings.Secure.getString(contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)
        ?.startsWith("com.google.android.inputmethod.latin/") == true

    private var untold = false
    private val settled = Runnable {
        untold = false
        if (!usesGboard()) {
            mayReturn = false
            unsure = false
        }
    }

    /** Only a keyboard app that heard of the change shows its small form. The app may also hide it and
     * bring it back between two looks, so one that has not gone after a while did not hear either. */
    private fun checkTold() {
        if (!unsure || gate.state != KeyboardGate.State.HELD) return
        val height = keyboardHeight()
        if (height == 0) {
            mayReturn = true
        } else if (height < fullHeight()) {
            unsure = false
            mayReturn = false
        } else if (now() - loweredAt in CLOSING..NEWS_WAIT) mayReturn = true // Later on the user opened it.
    }

    /** Android tells a keyboard app of the change at once while it is on screen, but up to 10 s later
     * while it is hidden. Until then it would still come up fully as soon as the box has the focus
     * again, and Gboard also later. Repeating the change once it is asked to come up stops that. */
    private fun tellAgain() = protect("화면 키보드") {
        synchronized(modeLock) {
            if (mayReturn && gate.state == KeyboardGate.State.HELD && !hiding && !typing()) {
                if (keyboardHeight() > 0) untold = false // It hears of this one at once.
                softKeyboardController.setShowMode(SHOW_MODE_IGNORE_HARD_KEYBOARD)
                softKeyboardController.setShowMode(SHOW_MODE_AUTO)
            }
        }
    }

    /** It came up although no finger asked for it. Android's own setting does not stop every keyboard
     * app: Gboard opens fully until the first physical key, and one that was not told yet does too.
     * Hiding it for a moment works with all of them. It must not last, as Gboard holds back physical
     * typing meanwhile. The box then rests, or giving it the focus back would start all over. */
    private fun putDown() = synchronized(modeLock) {
        if (gate.state != KeyboardGate.State.HELD || hiding || !showing()) return@synchronized
        if (typing()) return@synchronized follow()
        if (loweredUp && now() - loweredAt < CLOSING) return@synchronized // On its way down.
        // If it comes back every time, it would only flicker. Then it may stay until the next touch or key.
        if (now() - hidAt >= 10_000L) hides = 0
        hidAt = now()
        if (hides == 2) return@synchronized
        tellAgain()
        mayReturn = false
        unsure = false
        if (softKeyboardController.showMode != SHOW_MODE_AUTO) return@synchronized
        updatePrefs.edit().putBoolean(HIDING, true).apply()
        hiding = true
        follow()
        // A key that came just now did not see that, and the keyboard app would hold it back.
        if (typing() || !softKeyboardController.setShowMode(SHOW_MODE_HIDDEN)) {
            stopHiding()
            return@synchronized
        }
        hides++
        restBox()
        worker.postDelayed(unhide, HIDE)
    }

    private fun restBox() {
        gate.rest()
        restedIn = messageBox?.first ?: current
    }

    private val unhide = Runnable { stopHiding() }

    /** True if the keyboard was being hidden. A key press also calls this, from the main thread. */
    private fun stopHiding(): Boolean {
        if (!hiding) return false
        synchronized(modeLock) {
            if (!hiding) return false
            protect("화면 키보드") {
                if (softKeyboardController.showMode == SHOW_MODE_HIDDEN) softKeyboardController.setShowMode(SHOW_MODE_AUTO)
                if (softKeyboardController.showMode != SHOW_MODE_HIDDEN) updatePrefs.edit().remove(HIDING).apply()
            }
            hiding = false
        }
        worker.removeCallbacks(unhide)
        return true
    }

    /** The keyboard raised by a touch was closed, by the user or by the app. */
    private fun closeIfDone() {
        if (gate.state != KeyboardGate.State.OPEN || typing()) return
        readAfresh()
        val up = showing()
        if (!up && now() - turnedAt < 1_500L) return // Turning the phone takes it away for a moment.
        if (gate.closed(now(), up)) {
            lowerKeyboard()
            loweredUp = false // If it is up, then not on its way down.
        } else if (gate.leaving) watch(KeyboardGate.GONE)
    }

    private fun releaseKeyboard() {
        stopHiding()
        protect("화면 키보드") { lowerKeyboard() }
        hides = 0
        gate.free()
        worker.removeCallbacks(watchKeyboard)
        removeLayer()
    }

    private fun placeLayer(key: WindowKey) = protect("터치 감지") {
        val screen = screenBounds()
        val box = messageBox?.takeIf { it.first == key }?.second?.bounds?.clip(screen)
        // A box this tall is a page to read and scroll. Holding back its touches would only be in the way.
        if (gate.state != KeyboardGate.State.HELD || box?.valid != true || box.height > screen.height * 2 / 5)
            return@protect removeLayer()
        if (now() >= layerRest) layer.place(box)
        Diagnostics.watchingTouch = layer.placed
    }

    /** Clears the way for a gesture. Android needs a moment to apply the change, see whenClear. */
    private fun lowerLayer(time: Long = 0L) {
        layerRest = maxOf(layerRest, now() + GESTURE_WAIT + time + 400L)
        removeLayer()
        worker.removeCallbacks(restoreLayer)
        worker.postAtTime(restoreLayer, layerRest)
    }

    /** For a moment Android still sends touches to the removed layer, and they are lost. The list of
     * windows comes from the same place, so act once the layer is gone from it. */
    private fun whenClear(end: Long = now() + LAYER_WAIT, act: () -> Unit) {
        val clear = now() >= end || try {
            readAfresh()
            windows.orEmpty().none { it.title?.toString() == TOUCH_LAYER }
        } catch (_: Exception) {
            true
        }
        if (clear) act() else worker.postDelayed({ guarded { whenClear(end, act) } }, 20L)
    }

    /** Android tells of a change in the window list only 80 ms later, and not while a key waits. */
    private fun readAfresh() {
        if (Build.VERSION.SDK_INT >= 33) clearCache()
    }

    private fun removeLayer() = protect("터치 감지") {
        Diagnostics.watchingTouch = false
        layer.remove()
    }

    private fun aim(key: WindowKey, field: Field) {
        // Another box has the focus, and the old one may be gone from its place.
        if (field.search || field.password || !field.strong) {
            messageBox = null
            return
        }
        // It may still be moving.
        if (gate.state == KeyboardGate.State.HELD && messageBox?.second?.bounds.let { it != null && it != field.bounds }) follow()
        messageBox = key to field
    }

    /** Asks the box itself, for a look that did not get as far as the box. */
    private fun boxRemains(key: WindowKey): Boolean {
        val (owner, field) = messageBox ?: return false
        val box = lastBox?.takeIf { it.hashCode() == field.node } ?: return false
        return owner == key && key.owns(box) && box.refresh() && box.isVisibleToUser && box.inputCandidate()
    }

    /** True if a touch at this point reaches the message box, not another window or a button inside
     * or over the box. A web page may leave the box out for a moment while it updates, and then the
     * last known place counts, but there is no node to use. The last value given to [use] is false
     * if part of the window is unread, so that something else might still be there. */
    private fun boxAt(key: WindowKey, x: Int, y: Int, use: (AccessibilityNodeInfo, Field, Boolean) -> Unit): Boolean {
        val front = resolveWindow(packages, key, BoxBounds(x, y, x + 1, y + 1)) ?: return false
        val end = now() + 500
        val scan = InputScan(AndroidTree(front.key), front.root, point = x to y) { now() < end }
        try {
            if (front.key != key || !front.pathClear) return false
            scan.run()
            val top = scan.topmost() ?: return !scan.complete && !scan.textFocused &&
                messageBox?.let { it.first == key && it.second.at(x, y) } == true
            if (!scan.isBox(top) || top.search || top.password) return false
            use(scan.node(top), top, scan.complete)
            return true
        } finally {
            try { scan.release() } finally { front.root.release() }
        }
    }

    /** Repeats the touch in the app first, so it can never land on a key, then brings the keyboard up. */
    private fun touched(touch: BoxTouch) = guarded {
        val pass = Passing()
        if (touch.finger && !touch.moved && keysCanWait) passing = pass
        val stamp = revision.get()
        val keys = inputRevision.get()
        val key = current
        // First, so that the search below is part of the wait. The layer stays away until the touch
        // was passed on, and from then on only as long as that takes.
        val rest = layerRest
        lowerLayer(LAYER_WAIT + 500L)
        val app = frontApp()
        val onBox = touch.finger && !touch.moved && key != null && gate.state == KeyboardGate.State.HELD &&
            available(key) && try {
                boxAt(key, touch.x.toInt(), touch.y.toInt()) { _, field, _ -> aim(key, field) }
            } catch (error: Exception) {
                // The app must still get the touch.
                Errors.record("touch", error)
                false
            }
        if (onBox) focusMoved = -1_000L
        val from = messageBox?.second?.bounds
        val time = if (touch.long || touch.moved) touch.duration.coerceAtMost(3_000L) else 40L
        val path = Path().apply {
            moveTo(touch.x, touch.y)
            if (touch.moved) lineTo(touch.endX, touch.endY)
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, time)).build()
        Diagnostics.touched(onBox)
        var passed = false
        var away = 0L
        // Watch again at once, unless something else needs the way clear.
        fun watchAgain() {
            if (!touch.finger || layerRest != away) return
            layerRest = now()
            worker.removeCallbacks(restoreLayer)
            worker.post(restoreLayer)
        }
        fun raise() = guarded {
            pass.hold()
            // Whoever already writes on the physical keyboard would only lose letters to the change.
            val raised = onBox && !pass.typed && key != null && stamp == revision.get() &&
                gate.state == KeyboardGate.State.HELD && inFront(key) && raiseKeyboard().also(Diagnostics::raised)
            if (raised && !touch.long) worker.postDelayed({ guarded { nudge(key!!, touch, from, keys) } }, 250L)
            if (raised) return@guarded letKeysGo(pass, app)
            pass.over()
            watchAgain()
        }
        fun done() {
            if (passed) return
            passed = true
            pass.over()
            if (!onBox) return watchAgain()
            cycle.typing()
            worker.postDelayed(::raise, if (keysCanWait) QUIET else 0L)
        }
        val callback = object : GestureResultCallback() {
            override fun onCompleted(description: GestureDescription?) = done()
            override fun onCancelled(description: GestureDescription?) = done()
        }
        whenClear {
            layerRest = rest
            // Another app came up meanwhile. The touch was not meant for it.
            val front = frontApp()
            if (app != null && front != null && front != app) {
                pass.over()
                return@whenClear lowerLayer()
            }
            lowerLayer(if (touch.finger) time else POINTER_REST)
            away = layerRest
            if (!dispatchGesture(gesture, callback, worker)) done()
            // A key that waits holds up the callback too.
            else worker.postDelayed({ if (pass.typed) done() }, time + 40L)
            // A swipe is repeated as slowly as it was made, and the next touch may come before it ends.
            // Android sends the rest of a touch where it began, so the layer need not stay away for it.
            if (touch.moved) worker.postDelayed(::watchAgain, BEGUN)
        }
    }

    /** The keyboard would come up in whatever is in front by now. */
    private fun inFront(key: WindowKey): Boolean {
        readAfresh()
        val front = resolveWindow(packages, key) ?: return false
        front.root.release()
        return front.key == key && available(key)
    }

    /** While the keyboard comes up, the keys wait and leaving the app takes it back at once. */
    private fun letKeysGo(pass: Passing, app: String?, end: Long = now() + RESTART_WAIT) {
        readAfresh()
        if (now() >= end || showing()) pass.over()
        val front = frontApp()
        if (app != null && front != null && front != app) {
            pass.over()
            return releaseKeyboard()
        }
        if (now() < end) worker.postDelayed({ guarded { letKeysGo(pass, app, end) } }, 20L)
    }

    /** Null while Android cannot say. */
    private fun frontApp(): String? = try {
        rootInActiveWindow?.let { root ->
            try { root.packageName?.toString()?.let(AppAliases::canonical) } finally { root.release() }
        }
    } catch (_: Exception) {
        null
    }

    /** Some apps drop a request made before the keyboard was allowed, so ask again. Web pages
     * answer only a real tap. By then nothing has come up, so it cannot land on a key, and it is
     * left out unless the box is surely what lies there. It would also move the cursor, so no key
     * may have been pressed since the touch. */
    private fun nudge(key: WindowKey, touch: BoxTouch, from: BoxBounds?, keys: Long, step: Int = 0, tapped: Boolean = false) {
        val up = showing()
        gate.closed(now(), up) // Once seen, a keyboard that goes was closed, and is not asked for again.
        if (up || !gate.rising(now()) || !available(key)) return
        var done = tapped
        if (step > 0 && keyboardHeight() > 0) {
            // Gboard settled on its thin bar before it was allowed more. Repeating the change
            // while it is visible makes it look again.
            if (step != 2 && !typing()) {
                softKeyboardController.setShowMode(SHOW_MODE_AUTO)
                softKeyboardController.setShowMode(SHOW_MODE_IGNORE_HARD_KEYBOARD)
            }
        } else if (!done && !typing() && keys == inputRevision.get()) {
            done = ask(key, touch, from, tap = step > 0)
        }
        if (step < 3) worker.postDelayed({ guarded { nudge(key, touch, from, keys, step + 1, done) } }, 450L)
    }

    /** Clicks the touched box, or taps it where it was touched. True once it was tapped. */
    private fun ask(key: WindowKey, touch: BoxTouch, from: BoxBounds?, tap: Boolean): Boolean {
        var x = touch.x.toInt()
        var y = touch.y.toInt()
        val node = findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        try {
            if (node != null && key.owns(node) && node.refresh() && node.inputCandidate()) {
                val field = node.field()
                if (!field.bounds.valid || field.search || field.password) return false
                if (!tap) {
                    node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    return false
                }
                // A thin bar may have moved the box since the touch.
                x = x.coerceIn(field.left, field.right - 1)
                y = (y + field.top - (from?.top ?: field.top)).coerceIn(field.top, field.bottom - 1)
            }
        } finally {
            node?.release()
        }
        var tapped = false
        boxAt(key, x, y) { box, field, sure ->
            if (!tap) box.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            else if (field.strong && sure) {
                tap(x.toFloat(), y.toFloat())
                tapped = true
            }
        }
        return tapped
    }

    private fun stillForeground(key: WindowKey, path: BoxBounds? = null): Boolean {
        if (!available(key)) return false
        val front = resolveWindow(packages, key, path, onBlocked = Diagnostics::blocked) ?: return false
        front.root.release()
        return front.key == key && front.pathClear && available(key)
    }

    private data class Command(
        val key: WindowKey, val shortcut: Shortcut, val ticket: ShortcutHistory.Entry?, val stamp: Long,
        val inputStamp: Long, val configurationStamp: Long, val deadline: Long, val sendStamp: Long, val number: Long,
        val time: Long,
    )

    private fun queueShortcut(key: WindowKey, shortcut: Shortcut, ticket: ShortcutHistory.Entry?) {
        if (shortcut == Shortcut.SEND) typedAt = 0L // Ctrl+Enter ends the word.
        val number = shortcutRevision.incrementAndGet()
        val time = now()
        val command = Command(key, shortcut, ticket, session.get(), inputRevision.get(), revision.get(),
            time + if (shortcut == Shortcut.SEND) 2_000L else 550L,
            if (shortcut == Shortcut.SEND) sendRevision.incrementAndGet() else 0L, number, time)
        worker.post { protect("단축키") { execute(command) } }
    }

    private fun execute(command: Command, prior: SendAttempt? = null) {
        val key = command.key
        if (prior == null) shortcutsRun = command.number
        val sending = command.shortcut == Shortcut.SEND
        val ticket = command.ticket
        // From an accepted click or a tap on only the outcome is unknown, and the rest just reads it.
        var pressed = prior?.pressed == true
        fun report(reason: String, search: String? = null, failed: Boolean = sending) {
            // A newer press took over before this one clicked anything, and tells how it went.
            val replaced = prior == null && !pressed && command.sendStamp != sendRevision.get()
            Diagnostics.history.update(ticket, reason, search, failedSend = failed && !replaced)
        }
        fun stopped(reason: String) = if (pressed) report(SENT_UNSEEN, failed = false) else report(reason)
        fun valid() = now() <= command.deadline && ServicePolicy.commandCurrent(
            command.configurationStamp == revision.get(), session.get() == command.stamp,
            prior != null, !sending || pressed || command.inputStamp == inputRevision.get(),
        )
        if (command.configurationStamp != revision.get()) return stopped("화면 또는 설정 변경")
        if (sending && pendingSend != null && ticket != pendingSend) return report("이전 전송 확인 중", failed = false)
        if (prior != null) pendingSend = null
        try {
            // Right after this app moved the focus, the press was still meant for the box before.
            val misled = sending && prior == null && command.time < focusMoved + 1_000
            if (misled || !valid() || !available(key)) return stopped("창·입력 변경 또는 시간 초과")
            val front = resolveWindow(packages, key, onBlocked = Diagnostics::blocked)
                ?: return stopped("대상 창 확인 실패")
            val root = front.root
            val actions = try {
                ChatActions(this, key, root, ::valid, { lowerLayer() }, { gate.state == KeyboardGate.State.HELD }) { path -> stillForeground(key, path) }
            } catch (error: Exception) {
                root.release()
                throw error
            }
            try {
                if (front.key != key) return stopped("활성 창 변경")
                guardKeyboard()
                if (!actions.scan(sending, if (pressed) prior?.field else memory[key], pressed) || !valid() || !available(key))
                    return stopped("화면 탐색 중 변경")
                actions.focusedField()?.let { remember(key, it) }
                if (sending) {
                    sentAt = now()
                    val result = if (prior != null && pressed) actions.outcome(prior)
                        else actions.send(memory[key], prior) { session.get() == command.stamp }
                    val failure = prior != null && !prior.clickAccepted && prior.target.method != SendMatch.IME
                    val detail = if (prior != null && result.failed) {
                        listOfNotNull(prior.target.summary(), result.search).joinToString("\n")
                    } else result.search
                    report(if (failure && result.reason != SENT_UNSEEN) "클릭 실패 응답 · ${result.reason}" else result.reason, detail, result.failed)
                    val next = result.pending
                    if (prior?.pressed == true) learnSend(key, prior.refocused)
                    // While the keyboard is still there, its app hears of the change at once. Where the box
                    // loses the focus, the keyboard would come up again once the box gets it back. Elsewhere
                    // the next letters may come right now, and the change would be in their way.
                    // A tap may not have reached the button yet, which moves with the keyboard.
                    if (key.app in dropsFocus && next?.clickAccepted == true && prior?.pressed != true && showing())
                        protect("화면 키보드") { lowerSent() }
                    if (next != null) {
                        pressed = next.pressed
                        remember(key, next.field)
                        pendingSend = ticket
                        pendingPressed = pressed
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
            stopped("단축키 동작 오류")
            Diagnostics.failure("단축키", error)
            Errors.record("shortcut", error)
        } finally {
            // Sent from the physical keyboard, so the on-screen one is no longer needed, unless a finger asked for it since.
            if (prior != null && pendingSend == null && raisedAt <= command.time) protect("화면 키보드") { lowerSent() }
        }
    }

    // The apps whose box lost the focus the last time a message was sent.
    private val dropsFocus = mutableSetOf<String>()

    /** Half a second after sending, before this app gives the focus back. */
    private fun learnSend(key: WindowKey, refocused: Boolean) {
        val node = findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        val kept = node != null && key.owns(node) && node.refresh() && node.isFocused && node.inputCandidate()
        node?.release()
        if (kept && !refocused) dropsFocus -= key.app else dropsFocus += key.app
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
                if (gate.state == KeyboardGate.State.HELD && now() >= followUntil) follow()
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
        // A keyboard that comes up pushes the app about, which is the first sign of it.
        if (gate.state == KeyboardGate.State.HELD && now() - lookedAt >= FOLLOW) {
            lookedAt = now()
            if (showing()) watch(0)
        }
        // Turning the phone or raising the keyboard may take both away for a moment.
        if (change == Change.FOCUS && gate.state == KeyboardGate.State.OPEN && now() - turnedAt >= 1_500L && now() - raisedAt >= 1_000L) {
            readAfresh()
            gate.focused(now(), showing())
        }
        if (change == Change.FOCUS || change == Change.KEY) rememberFocused(key)
        // Content events reach the same call in inspect().
        if (change != Change.CONTENT && touchOnly && attached && gate.state == KeyboardGate.State.FREE) {
            resolveWindow(packages, hint)?.let {
                it.root.release()
                guardKeyboard()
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

    /** Without this the deadline of an earlier change could already be over, and the page be read nonstop. */
    private fun lookAgain(key: WindowKey) {
        cycle.pause()
        cycle.event(key, Change.CONTENT, now())
    }

    private fun waitForInput(reason: String, missing: Boolean = false) {
        Diagnostics.checked(reason)
        cycle.recheck(now(), missing)
    }

    private fun foundFocus(key: WindowKey, field: Field?) {
        if (field == null) messageBox = null else {
            remember(key, field)
            aim(key, field)
        }
        val pending = pendingVerification
        if (pending != null && pending.first == key) Diagnostics.acted(pending.second, true)
        else Diagnostics.checked("입력칸 포커스 있음")
        pendingVerification = null
        lostAt = 0L
        placeLayer(key)
        cycle.focused()
        if (unwatched()) {
            gate.wake()
            restedIn = null
            lookForKeyboard()
            // It may also still come up. A page that changes all the time must not put this off.
            if (!lookPending) lookPending = worker.postDelayed(lookUp, 600L)
        }
    }

    /** Nothing is raised or hidden here, as the option for touches is off, or Android's own setting
     * for the on-screen keyboard is on. Yet a closed keyboard must not come back by itself. Only the
     * keys give the box its focus back. */
    private fun unwatched() = gate.state == KeyboardGate.State.FREE && attached &&
        options.shouldFilter(packages.isNotEmpty(), keyboardOnly, attached, touchOnly)

    private val lookUp: Runnable = Runnable {
        lookPending = false
        guarded {
            val front = (if (unwatched()) current?.let { resolveWindow(packages, it) } else null) ?: return@guarded
            front.root.release()
            if (front.key != current) return@guarded
            lookForKeyboard()
            if (wasUp != null && goneSince != 0L && !lookPending) lookPending = worker.postDelayed(lookUp, 3_000L)
        }
    }

    private fun lookForKeyboard() {
        if (showing()) {
            wasUp = current
            goneSince = 0L
        } else if (goneSince == 0L) goneSince = now()
        else if (now() - goneSince >= 2_500) wasUp = null // Closed, and the box kept the focus.
    }

    /** True if the keyboard may be on its way down. */
    private fun restUnwatched(key: WindowKey): Boolean {
        if (!unwatched()) return false
        if (key == restedIn) gate.rest(unwatched = true)
        if (wasUp != key) return false
        // Sending may take the focus and the keyboard away, and letters need the box at once.
        if (now() - sentAt < 2_500 || typing()) {
            wasUp = null
            return false
        }
        if (showing()) {
            if (lostAt == 0L) lostAt = now()
            return now() - lostAt < 600
        }
        if (now() - turnedAt < 1_500L) return true
        wasUp = null
        gate.rest(unwatched = true)
        restedIn = key
        return false
    }

    /** A touch must still find the box. */
    private fun leaveResting(key: WindowKey) {
        lastBox?.let { aim(key, it.field()) }
        placeLayer(key)
        pendingVerification = null
        Diagnostics.checked("화면 키보드를 닫아 입력칸을 쉬게 둠")
        cycle.pause()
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
        val asked = shortcutsRun // A shortcut waits for this scan and has a deadline of its own.
        val scan = InputScan(AndroidTree(key), root) {
            ticket == revision.get() && asked == shortcutRevision.get() && now() < scanEnd
        }
        try {
            if (key != hint) {
                current = key
                pendingVerification = null
                cycle.reset(key)
                cycle.event(key, Change.WINDOW, now())
                return
            }
            guardKeyboard()
            closeIfDone()
            if (!root.refresh()) return waitForInput("화면 갱신 중")
            if (scan.checkFocus()) return foundFocus(key, scan.remembered)
            if (gate.rising(now())) return waitForInput("입력란 터치 후 대기 중")
            if (restUnwatched(key)) return lookAgain(key)
            val rests = gate.resting && key == restedIn
            if (rests && boxRemains(key)) return leaveResting(key)
            var read = false
            if (gate.state == KeyboardGate.State.OPEN) {
                // A web page may report no focus for a moment while the keyboard resizes it.
                if (lostAt == 0L) lostAt = now()
                if (now() - lostAt < 300) return lookAgain(key)
                read = true
                readAfresh()
                scan.run()
                if (ticket != revision.get()) return cycle.pause()
                if (scan.textFocused) return foundFocus(key, scan.remembered)
                // A long page is read again piece by piece, and the box may be missing for longer than that.
                if (scan.fields.none { !it.search } && now() - lostAt < 2_000) return lookAgain(key)
                // Focus left the box, so what follows is this app's doing, not the user's finger.
                if (!typing()) {
                    lowerKeyboard()
                    // The box gets the focus back only once the keyboard may not follow it any more.
                    return lookAgain(key)
                }
            }
            if (!Diagnostics.attempts.available(SystemClock.elapsedRealtime())) return waitForInput("분당 시도 제한")
            if (!read) scan.run()
            if (ticket != revision.get()) return cycle.pause()
            if (scan.textFocused) return foundFocus(key, scan.remembered)
            if (asked != shortcutRevision.get()) return cycle.event(key, Change.CONTENT, now())
            pendingVerification = null

            val previous = memory[key] ?: appMemory[key.app]
            val choice = FocusPolicy.choose(scan.fields, previous, front.width, screenBounds().height)
            Diagnostics.scanned(scan.report(key.app, previous, choice))
            if (choice == null) {
                // A long page is not read to its end, where the box is, and a touch may come right now.
                if (!scan.complete && boxRemains(key)) {
                    lastBox?.let { aim(key, it.field()) } // It may have moved.
                    placeLayer(key)
                } else {
                    messageBox = null
                    removeLayer()
                }
                if (scan.complete && scan.fields.isEmpty() && memory[key] == null) cycle.blank(now())
                return waitForInput(scan.missingReason(), true)
            }
            aim(key, choice.field)
            val node = scan.node(choice.field)
            lastBox?.release()
            lastBox = AccessibilityNodeInfo.obtain(node)
            val field = node.field()
            if (!node.stillInput(key, field)) return waitForInput("입력칸 변경 중", true)
            if (node.isFocused) return foundFocus(key, node.field())
            if (scan.checkFocus()) return foundFocus(key, scan.remembered)
            if (rests) return leaveResting(key)
            val parent = if (cycle.needsParent(field) && node.strongInput()) node.inputParent(key, field) else null
            try {
                val canTap = node.strongInput() && !node.isPassword && scan.clearCenter(field) &&
                    InputSafety.safeTap(field.bounds, screenBounds(),
                        (36 * resources.displayMetrics.density).toInt())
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
                if (asked != shortcutRevision.get()) return cycle.event(key, Change.CONTENT, now())
                if (!Diagnostics.attempts.reserve(SystemClock.elapsedRealtime())) return waitForInput("분당 시도 제한")
                pendingVerification = key to action
                if (memory[key]?.let { it.node != field.node && !it.matches(field) } == true) focusMoved = now()
                when (action) {
                    Action.FOCUS -> node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                    Action.CLICK -> node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    Action.PARENT -> parent?.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    Action.TAP -> tap(field.left + field.width / 2f, field.bounds.centerY.toFloat())
                }
                if (untold) {
                    // The page has asked for the keyboard by then. A tap takes 120 ms itself.
                    worker.postDelayed(::tellAgain, if (action == Action.TAP) 170L else 50L)
                }
                if (untold || mayReturn) follow()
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

    private fun tap(x: Float, y: Float) {
        val path = Path().apply { moveTo(x, y) }
        val tap = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, GESTURE_WAIT, 60L))
            .build()
        lowerLayer()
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
        keysDown.clear()
        revision.incrementAndGet()
        if (!::worker.isInitialized) return
        worker.removeCallbacksAndMessages(null)
        val number = shortcutRevision.get()
        worker.post {
            shortcutsRun = number
            protect("예약 작업 취소") {
                current = null
                Diagnostics.history.update(pendingSend, if (pendingPressed) SENT_UNSEEN else "화면 또는 설정 변경",
                    failedSend = !pendingPressed)
                pendingSend = null
                pendingVerification = null
                memory.clear()
                messageBox = null
                wasUp = null
                lookPending = false
                lastBox?.release()
                lastBox = null
                if (untold || unsure) worker.postDelayed(settled, NEWS_WAIT)
                releaseKeyboard()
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
