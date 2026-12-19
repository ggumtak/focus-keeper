package com.ggumtak.focuskeeper

import android.content.Context
import android.content.res.Configuration
import android.hardware.input.InputManager
import android.os.Build
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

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
    @Volatile var connected = false
    @Volatile var filter = "연결 대기"
    @Volatile var activeCount = 0
    @Volatile var serviceKeyboard = false
    @Volatile private var lastBlock: Note? = null
    @Volatile private var search: Note? = null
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

    fun acted(action: Action, success: Boolean) {
        val note = Note(action.label + if (success) " 성공" else " 실패")
        check = note
        result = note
        lastInApp = note
    }

    private val clock = DateTimeFormatter.ofPattern("HH:mm:ss")
    private fun display(note: Note?): String = if (note == null) "없음" else
        clock.format(Instant.ofEpochMilli(note.time).atZone(ZoneId.systemDefault())) + "  " + note.value

    fun report(master: Boolean, keyboard: KeyboardStatus, selected: Int): String = listOfNotNull(
        "서비스 연결  " + if (connected) "예" else "아니요",
        "전체 스위치  " + if (master) "켜짐" else "꺼짐",
        "키보드 감지  " + (if (keyboard.detected) "예" else "아니요") + " · " + keyboard.reason,
        if (connected && keyboard.detected != serviceKeyboard) "서비스 키보드 감지 상태 불일치" else null,
        "선택한 앱  ${selected}개 · 적용 ${activeCount}개",
        "이벤트 필터  $filter",
        "마지막 이벤트  " + display(event),
        "마지막 확인  " + display(check),
        lastInApp?.takeIf { it != check && it != result }?.let { "앱에서 확인  " + display(it) },
        search?.let { "입력란 탐색  " + display(it) },
        lastBlock?.let { "최근 차단  " + display(it) },
        "마지막 동작  " + display(result),
        "최근 1분 시도  ${attempts.count(SystemClock.elapsedRealtime())}회",
    ).joinToString("\n")
}
