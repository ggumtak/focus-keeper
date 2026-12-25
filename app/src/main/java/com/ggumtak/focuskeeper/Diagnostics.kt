package com.ggumtak.focuskeeper

import android.content.Context
import android.content.res.Configuration
import android.hardware.input.InputManager
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.view.InputDevice
import android.view.KeyEvent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** Android's own choice to show the on-screen keyboard beside a physical one. Null if unreadable.
 * KeeperService turns it on for as long as a touch keeps the keyboard up. */
internal fun Context.keyboardShownByAndroid(): Boolean? =
    runCatching { Settings.Secure.getInt(contentResolver, "show_ime_with_hard_keyboard", 0) != 0 }.getOrNull()
        // A touch that raised the keyboard also turned it on, for a moment.
        ?.let { it && !updatePrefs.getBoolean(RAISED, false) }
        .also { Diagnostics.androidShows = it }

// The queried codes are a fixed device-capability probe, never keys typed by the user.
internal fun Context.detectKeyboard(): KeyboardStatus {
    val manager = requireNotNull(getSystemService(InputManager::class.java))
    val devices = manager.inputDeviceIds.asSequence().mapNotNull { id ->
        val device = manager.getInputDevice(id) ?: return@mapNotNull null
        if (device.isVirtual || !device.supportsSource(InputDevice.SOURCE_KEYBOARD)) return@mapNotNull null
        val letters = runCatching {
            device.hasKeys(KeyEvent.KEYCODE_A, KeyEvent.KEYCODE_M, KeyEvent.KEYCODE_Q, KeyEvent.KEYCODE_Z)
                .count { it }
        }.getOrNull()
        KeyboardDevice(
            false, true, if (Build.VERSION.SDK_INT >= 29) device.isExternal else null,
            device.keyboardType == InputDevice.KEYBOARD_TYPE_ALPHABETIC, letters,
        )
    }.toList()
    val config = resources.configuration
    return KeyboardPolicy.detect(devices, config.keyboard == Configuration.KEYBOARD_QWERTY,
        config.hardKeyboardHidden == Configuration.HARDKEYBOARDHIDDEN_YES)
}

// Only the latest observations are held in memory. No events, nodes, user text or device names.
internal object Diagnostics {
    private data class Note(val value: String, val time: Long = System.currentTimeMillis())
    val attempts = AttemptBudget()
    val history = ShortcutHistory()
    var delivery by mutableStateOf(KeyDelivery())
        private set
    @Volatile private var keyTime = 0L

    fun resetDelivery() {
        keyTime = 0L
        delivery = KeyDelivery()
    }

    fun filterState(requested: Boolean, capable: Boolean, applied: Boolean, enabled: Set<String>) {
        delivery = KeyDelivery(requested, capable, applied, delivery.seen)
        history.retain(enabled)
    }

    // For ordinary keys only the delivery timestamp changes, never the key value.
    fun keyReceived() {
        keyTime = System.currentTimeMillis()
        if (!delivery.seen) delivery = delivery.copy(seen = true)
    }

    private fun keyReport(compact: Boolean): String {
        val status = delivery
        val time = keyTime
        return buildString {
            append("키 필터  요청 ${yes(status.requested)} · 권한 ${yes(status.capable)} · 적용 ${yes(status.applied)}")
            append("\n키 입력 받음: ${yes(status.seen)} (마지막 시각 ${if (time == 0L) "없음" else format(time)})")
            fun show(entry: ShortcutHistory.Entry) {
                append("\n${format(entry.time)}  ${entry.pkg} · ${entry.key}\n  ${entry.outcome}")
                entry.search?.let { append("\n  전송 탐색  $it") }
            }
            val failures = history.failedSends()
            if (failures.isNotEmpty()) {
                append("\n\n최근 전송 실패")
                if (compact) show(failures.first()) else failures.forEach(::show)
            }
            val recent = history.snapshot().filterNot { entry -> failures.any { it.id == entry.id } }
            if (recent.isNotEmpty()) append("\n\n최근 단축키")
            if (compact) recent.take(6).forEach(::show) else recent.forEach(::show)
        }
    }

    private fun yes(flag: Boolean) = if (flag) "예" else "아니오"
    private fun format(time: Long) = clock.format(Instant.ofEpochMilli(time).atZone(ZoneId.systemDefault()))

    var connected by mutableStateOf(false)
    var accessIssue by mutableStateOf<String?>(null)
    var limits by mutableStateOf(DeviceLimits())
    @Volatile private var fault: Note? = null
    fun failure(area: String, error: Exception) {
        fault = Note("$area · ${error.javaClass.simpleName}")
    }
    @Volatile var filter = "연결 대기"
    @Volatile var activeCount = 0
    @Volatile var serviceKeyboard = false
    @Volatile private var lastBlock: Note? = null
    @Volatile private var search: Note? = null
    @Volatile private var scan: Note? = null
    @Volatile var androidShows: Boolean? = null
    @Volatile var watchingTouch = false
        set(value) {
            if (field == value) return
            field = value
            // This screen itself ends the watching, so keep when it last ran.
            val time = System.currentTimeMillis()
            if (value) watchStart = time else watched = "(마지막 감지 ${format(watchStart)}~${format(time)})"
        }
    private var watchStart = 0L
    @Volatile private var watched: String? = null
    /** Android did not let the last touch bring up the keyboard. */
    var keyboardRefused by mutableStateOf(false)
        private set
    @Volatile private var touch: Note? = null
    @Volatile var reconnect: String? = null
    @Volatile private var event: Note? = null
    @Volatile private var check: Note? = null
    @Volatile private var result: Note? = null
    @Volatile private var lastInApp: Note? = null

    fun received(app: String) { event = Note(app) }
    fun checked(reason: String, inApp: Boolean = true) {
        val note = Note(reason)
        check = note
        if (inApp) lastInApp = note
    }
    fun blocked(detail: String) {
        val note = Note(detail)
        lastBlock = note
        check = Note(detail.substringBefore(" · "), note.time)
    }

    fun searched(detail: String) { search = Note(detail) }
    fun touched(onBox: Boolean) {
        touch = Note(if (onBox) "입력란 터치로 화면 키보드 허용" else
            "밀었거나 버튼·다른 창이 있거나 입력란이 없어 화면 키보드는 열지 않고 터치만 전달")
    }
    fun raised(done: Boolean) {
        keyboardRefused = !done
        if (!done) touch = Note("입력란을 터치했지만 안드로이드가 화면 키보드 열기를 허용하지 않음")
    }
    fun scanned(detail: String) { scan = Note(detail) }

    fun acted(action: Action, success: Boolean) {
        val note = Note(action.label + if (success) " 성공" else " 실패")
        check = note
        result = note
        lastInApp = note
    }

    private val clock = DateTimeFormatter.ofPattern("HH:mm:ss")
    private fun display(note: Note?): String = if (note == null) "없음" else
        format(note.time) + "  " + note.value

    fun report(master: Boolean, keyboard: KeyboardStatus, selected: Int, version: String, compact: Boolean = false): String {
        val header = listOfNotNull(
            "포커스 키퍼 $version · Android ${Build.VERSION.SDK_INT} · ${Build.MANUFACTURER}",
            "서비스 연결 ${yes(connected)} · 전체 ${if (master) "켜짐" else "꺼짐"} · 키보드 ${yes(keyboard.detected)}",
            keyboard.reason,
            if (connected && master && keyboard.detected != serviceKeyboard) "서비스 키보드 감지 상태 불일치" else null,
            "선택 ${selected}개 · 적용 ${activeCount}개 · 이벤트 필터 $filter",
            accessIssue,
            fault?.let { "최근 서비스 오류  " + display(it) },
            reconnect?.let { "업데이트 후 서비스  $it" },
            if (limits.afterStop) "강제 종료 후 첫 실행" else null,
            if (limits.restricted) "백그라운드 사용 제한됨" else null,
            limits.optimized?.let { "배터리 최적화 적용 " + yes(it) },
            "마지막 이벤트  " + display(event),
            "마지막 확인  " + display(check),
            lastInApp?.takeIf { it != check && it != result }?.let { "앱에서 확인  " + display(it) },
            scan?.let { "입력란 탐색  " + display(it) },
            search?.let { "입력란 확인  " + display(it) },
            "안드로이드 화면 키보드 표시 ${when (androidShows) { true -> "켜짐"; false -> "꺼짐"; null -> "알 수 없음" }} · 입력란 터치 감지 중 ${yes(watchingTouch)}" +
                (watched?.takeIf { !watchingTouch }?.let { " $it" } ?: ""),
            touch?.let { "마지막 입력란 터치  " + display(it) },
            "마지막 포커스 동작  " + display(result),
            "최근 1분 시도  ${attempts.count(SystemClock.elapsedRealtime())}회",
            lastBlock?.let { "최근 차단  " + if (compact) display(it).lineSequence().first() else display(it) },
        ).joinToString("\n")
        val details = keyReport(compact)
        return if (compact) compactReport(header, details) else "$header\n$details"
    }
}
