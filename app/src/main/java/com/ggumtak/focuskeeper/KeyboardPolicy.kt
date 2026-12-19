package com.ggumtak.focuskeeper

internal data class KeyboardDevice(
    val virtual: Boolean, val keyboardSource: Boolean, val external: Boolean?,
    val alphabetic: Boolean, val letters: Int?,
)

internal data class KeyboardStatus(val detected: Boolean, val reason: String)

internal object KeyboardPolicy {
    fun detect(devices: List<KeyboardDevice>, qwerty: Boolean, hidden: Boolean): KeyboardStatus {
        val physical = devices.filter { !it.virtual && it.keyboardSource }
        val matches = physical.count { device ->
            device.external != false && (device.letters?.let { it >= 2 } ?: device.alphabetic)
        }
        if (matches > 0) return KeyboardStatus(true, "외부 문자 키보드 ${matches}대")
        if (qwerty && !hidden) return KeyboardStatus(true, "기기 설정 QWERTY")
        val internal = physical.any { it.external == false && it.alphabetic && !hidden && (it.letters ?: 2) >= 2 }
        if (internal) return KeyboardStatus(true, "내장 문자 키보드")
        return KeyboardStatus(false, "물리 장치 ${physical.size}대 · 문자 키 미확인")
    }
}
