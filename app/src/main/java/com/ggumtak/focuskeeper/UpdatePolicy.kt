package com.ggumtak.focuskeeper

import java.net.URI

internal const val APK_NAME = "focus-keeper.apk"
internal const val SUM_NAME = "$APK_NAME.sha256"
internal const val MAX_APK_BYTES = 256L * 1024 * 1024
internal const val DAY_MS = 24L * 60 * 60 * 1000

internal data class Release(val tag: String, val notes: String, val bytes: Long) {
    val code get() = requireNotNull(releaseCode(tag))
    fun url(name: String) = "https://github.com/ggumtak/focus-keeper/releases/download/$tag/$name"
}

internal fun isNewer(tag: String, installed: Int): Boolean {
    val code = releaseCode(tag) ?: throw UpdateFailure(UpdateProblem.RELEASE)
    return code > installed
}

internal fun updateDue(last: Long, now: Long) = last == 0L || now - last >= DAY_MS

internal fun restoredPhase(due: Boolean, newer: Release?, confirmedCode: Int, installed: Int) = when {
    due -> Phase.QUIET
    newer != null -> Phase.AVAILABLE
    confirmedCode == installed -> Phase.CURRENT
    else -> Phase.IDLE
}

/** Android answers "no" at once, showing nothing, when it has stopped asking. */
internal fun notAsked(granted: Boolean, couldExplain: Boolean, canExplain: Boolean) =
    !granted && !couldExplain && !canExplain

internal fun hasStagingSpace(usable: Long, bytes: Long) = usable >= bytes

internal fun shortNotes(body: String): String {
    val text = body.trim().take(4096).replace(Regex("""(?m)^#{1,6}\s+"""), "")
        .replace(Regex("""\[([^\]\n]+)]\([^)]+\)"""), "$1")
        .replace("**", "").trim()
    return if (text.length <= 360) text else text.take(359).trimEnd() + "…"
}

private val assetHosts = setOf(
    "github.com", "release-assets.githubusercontent.com",
    "objects.githubusercontent.com", "github-releases.githubusercontent.com",
)

internal fun trustedAsset(uri: URI): Boolean =
    uri.scheme.equals("https", true) && uri.host?.lowercase()?.let(assetHosts::contains) == true &&
        (uri.port == -1 || uri.port == 443) && uri.rawUserInfo == null && uri.rawFragment == null

// Accept one sha256sum record, optionally binary or digest-only. Reject other files and extra rows.
internal fun parseChecksum(line: String): String? =
    Regex("""([0-9a-fA-F]{64})(?:[ \t]+\*?focus-keeper\.apk)?""")
        .matchEntire(line.trim())?.groupValues?.get(1)?.lowercase()

internal enum class UpdateProblem(val message: String) {
    NETWORK("GitHub에 연결할 수 없어요. 인터넷 연결을 확인해 주세요."),
    LIMIT("GitHub 요청 한도에 도달했어요. 잠시 후 다시 시도해 주세요."),
    RELEASE("릴리스 정보나 업데이트 파일을 찾을 수 없어요."),
    LINK("신뢰할 수 없는 다운로드 주소예요."),
    INTERRUPTED("다운로드가 중단됐어요. 연결 상태를 확인해 주세요."),
    SPACE("저장 공간이 부족해요. 여유 공간을 확보해 주세요."),
    CHECKSUM("설치 파일의 SHA-256 값이 일치하지 않아요."),
    PACKAGE("포커스 키퍼의 설치 파일이 아니에요."),
    VERSION("설치된 버전보다 높지 않거나 릴리스 버전과 달라요."),
    SIGNER("서명이 달라 설치를 중단했어요. 앱을 삭제하지 말고 배포본의 서명을 확인해 주세요."),
    INVALID("설치 파일을 검증할 수 없어요."),
    PERMISSION("설치 권한이 필요해요. ‘이 출처 허용’을 켜 주세요."),
    CANCELLED("업데이트 설치를 취소했어요."),
    BLOCKED("Android에서 설치를 차단했어요. 기기 설정을 확인해 주세요."),
    INSTALL("업데이트를 설치하지 못했어요."),
    ;

    /** The downloaded file itself is wrong, so downloading it again cannot help. */
    val broken get() = this in setOf(CHECKSUM, PACKAGE, VERSION, SIGNER, INVALID)
}

internal class UpdateFailure(val problem: UpdateProblem) : Exception()

internal data class ApkIdentity(val pkg: String, val code: Long, val signers: Set<String>)

internal fun verificationError(
    expectedHash: String?, actualHash: String, expectedCode: Int,
    installed: ApkIdentity, archive: ApkIdentity?,
): UpdateProblem? = when {
    expectedHash == null || expectedHash != actualHash -> UpdateProblem.CHECKSUM
    archive == null -> UpdateProblem.INVALID
    archive.pkg != installed.pkg -> UpdateProblem.PACKAGE
    archive.code <= installed.code || archive.code != expectedCode.toLong() -> UpdateProblem.VERSION
    installed.signers.isEmpty() || installed.signers != archive.signers -> UpdateProblem.SIGNER
    else -> null
}

internal enum class Phase {
    STARTING, IDLE, QUIET, CHECKING, CURRENT, AVAILABLE, DOWNLOADING, PAUSED, VERIFYING,
    PERMISSION, SETTINGS, INSTALLING, SUCCESS, ERROR,
}

/** No Android objects or file handles. Late progress and stale session callbacks are ignored. */
internal data class UpdateState(
    val phase: Phase = Phase.STARTING,
    val release: Release? = null,
    val percent: Int = 0,
    val problem: UpdateProblem? = null,
    val session: Int? = null,
    /** The file is here and was verified once. It is verified again before installing. */
    val ready: Boolean = false,
) {
    fun checked(newer: Release?, ready: Boolean = false): UpdateState = when {
        phase != Phase.QUIET && phase != Phase.CHECKING -> this
        newer != null -> UpdateState(Phase.AVAILABLE, newer, ready = ready)
        else -> UpdateState(Phase.CURRENT)
    }

    fun start(): UpdateState = when {
        phase !in setOf(Phase.AVAILABLE, Phase.ERROR, Phase.PAUSED) -> this
        release == null || problem == UpdateProblem.SIGNER -> UpdateState(Phase.CHECKING)
        ready || problem == UpdateProblem.PERMISSION -> UpdateState(Phase.VERIFYING, release)
        else -> UpdateState(Phase.DOWNLOADING, release)
    }

    fun progress(value: Int) = if (phase == Phase.DOWNLOADING)
        copy(percent = value.coerceIn(percent, 100)) else this

    fun cancel(paused: Boolean = false) = if (phase == Phase.DOWNLOADING)
        UpdateState(if (paused) Phase.PAUSED else Phase.AVAILABLE, release) else this

    fun downloaded() = if (phase == Phase.DOWNLOADING)
        UpdateState(Phase.VERIFYING, release) else this

    fun verified(allowed: Boolean) = if (phase == Phase.VERIFYING)
        copy(phase = if (allowed) Phase.INSTALLING else Phase.PERMISSION, ready = true) else this

    fun postpone() = UpdateState(if (release == null) Phase.IDLE else Phase.AVAILABLE, release, ready = ready)

    /** Coming back to the screen looks for a newer release, unless a failed one still waits for an answer. */
    val rechecks get() = phase == Phase.IDLE || phase == Phase.CURRENT || phase == Phase.AVAILABLE ||
        phase == Phase.SUCCESS || phase == Phase.ERROR && release == null

    fun openSettings() = if (phase == Phase.PERMISSION) copy(phase = Phase.SETTINGS) else this

    fun returned(allowed: Boolean) = when {
        phase != Phase.SETTINGS -> this
        allowed -> copy(phase = Phase.VERIFYING, ready = false)
        else -> failed(UpdateProblem.PERMISSION)
    }

    fun finished(id: Int, error: UpdateProblem?) = when {
        phase != Phase.INSTALLING || session != id -> this
        error == null -> UpdateState(Phase.SUCCESS)
        else -> failed(error)
    }

    fun failed(error: UpdateProblem) = when (phase) {
        Phase.QUIET -> UpdateState(if (release == null) Phase.IDLE else Phase.AVAILABLE, release, ready = ready)
        Phase.CHECKING -> UpdateState(Phase.ERROR, problem = error)
        else -> UpdateState(Phase.ERROR, release, problem = error, ready = ready && !error.broken)
    }
}
