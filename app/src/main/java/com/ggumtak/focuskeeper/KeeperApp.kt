package com.ggumtak.focuskeeper

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import java.io.File
import java.time.Instant

internal const val MASTER = "master"
internal const val KEYBOARD = "keyboard"
internal const val APPS = "apps"
internal const val SCROLL = "scroll"
internal const val SEND = "send"
internal const val USE_CTRL = "scroll_ctrl"
internal const val SCROLL_SIZE = "scroll_size"
internal const val TOUCH_KEYBOARD = "touch_keyboard"

internal enum class SendIssue(val reason: String) {
    INPUT("입력란을 확인할 수 없음"),
    GENERATING("응답 생성 중"),
    AMBIGUOUS("전송 버튼을 구분할 수 없음"),
    UNAVAILABLE("보내기 버튼 못 찾음"),
    CHANGED("전송 전에 화면이 바뀜"),
    REJECTED("클릭 및 탭 실패"),
    UNCONFIRMED("전송 확인 실패 · 입력칸에 내용 남음"),
}

internal val Context.settings: SharedPreferences
    get() = getSharedPreferences("settings", Context.MODE_PRIVATE)

internal fun SharedPreferences.scrollSize(): Int =
    getInt(SCROLL_SIZE, ScrollPolicy.DEFAULT_SIZE).coerceIn(ScrollPolicy.SIZES)

internal fun SharedPreferences.selected(geminiInstalled: Boolean): Set<String> =
    getStringSet(APPS, null)?.let(AppAliases::normalize)
        ?: if (geminiInstalled) setOf(GEMINI) else emptySet()

class KeeperApp : Application() {
    override fun onCreate() {
        super.onCreate()
        Errors.init(this)
        runCatching { loadReconnect() }
        runCatching { scheduleUpdates() }
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            try {
                Errors.record("crash", error)
            } finally {
                previous?.uncaughtException(thread, error)
            }
        }
    }
}

// Never serialize exceptions, messages, event objects or node values.
internal object Errors {
    private lateinit var file: File
    private val skipLimit = SkipLogLimit()

    fun init(context: Context) {
        file = File(context.noBackupFilesDir, "errors.log")
    }

    @Synchronized
    fun record(area: String, error: Throwable) {
        runCatching {
            val frame = error.stackTrace.firstOrNull {
                it.className.startsWith("com.ggumtak.focuskeeper.")
            }
            val location = frame?.let { "${it.className}.${it.methodName}:${it.lineNumber}" }.orEmpty()
            append("$area ${error.javaClass.name} $location")
        }
    }

    @Synchronized
    fun skipped(issue: SendIssue) {
        if (skipLimit.allow(issue.reason, SystemClock.elapsedRealtime())) {
            runCatching { append("전송 생략 · ${issue.reason}") }
        }
    }

    private fun append(detail: String) {
        val line = "${Instant.now()} $detail\n"
        if (file.length() > 32_768) file.writeText(line) else file.appendText(line)
    }

    @Synchronized
    fun read(): String = runCatching { file.readText() }.getOrDefault("")
}
