package com.ggumtak.focuskeeper

internal data class DeviceLimits(
    val restricted: Boolean = false,
    val optimized: Boolean? = null,
    val afterStop: Boolean = false,
)

internal object ServicePolicy {
    fun listening(master: Boolean, hasApps: Boolean, keyboardOnly: Boolean, attached: Boolean) =
        master && hasApps && (!keyboardOnly || attached)

    // A window event may still permit read-only verification of an earlier click.
    // A cancelled service configuration must invalidate even that delayed work.
    fun commandCurrent(
        sameConfiguration: Boolean, sameWindow: Boolean, verifying: Boolean, inputUnchanged: Boolean,
    ) = sameConfiguration && (sameWindow || verifying) && inputUnchanged

    fun accessIssue(
        capabilities: Int, requiredCapabilities: Int, flags: Int, requiredFlags: Int,
        keyFlag: Int, requestKeys: Boolean, eventsApplied: Boolean,
    ): String? = when {
        capabilities and requiredCapabilities != requiredCapabilities -> "서비스 권한 불일치"
        flags and requiredFlags != requiredFlags -> "창 감지 설정 불일치"
        (flags and keyFlag != 0) != requestKeys -> "단축키 필터 불일치"
        !eventsApplied -> "이벤트 설정 불일치"
        else -> null
    }

    fun status(
        enabled: Boolean, connected: Boolean, master: Boolean, count: Int?, keyboardOnly: Boolean,
        keyboard: Boolean, issue: String?, delivery: KeyDelivery, limits: DeviceLimits,
    ): String = when {
        !enabled -> "접근성 설정에서 포커스 키퍼를 선택하고 사용을 허용해 주세요."
        !connected && limits.afterStop -> "강제 종료 후 연결 대기 중이에요. 연결되지 않으면 접근성에서 포커스 키퍼를 껐다 켜 주세요."
        !connected -> "서비스 연결 대기 중이에요. 연결되지 않으면 접근성에서 포커스 키퍼를 껐다 켜 주세요."
        issue != null -> "$issue · 접근성에서 포커스 키퍼를 껐다 켜 주세요."
        !master -> "전체 스위치가 꺼져 있어요. 아래에서 포커스 키퍼 사용을 켜 주세요."
        count == 0 -> "사용할 앱을 하나 이상 선택해 주세요."
        keyboardOnly && !keyboard -> "키보드 연결을 기다리고 있어요. 연결하면 자동으로 시작해요."
        delivery.needsRestart -> "아직 키 입력이 없어요. 단축키가 작동하지 않으면 접근성에서 포커스 키퍼를 껐다 켜 주세요."
        else -> "선택한 앱에서 입력란의 포커스를 자동으로 복원해요."
    }
}

internal fun compactReport(header: String, details: String, limit: Int = 3200): String {
    val text = "$header\n$details"
    if (text.length <= limit) return text
    val suffix = "\n… 나머지는 정보 화면에서 확인하세요."
    return text.take(limit - suffix.length).substringBeforeLast('\n') + suffix
}
