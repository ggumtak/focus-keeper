package com.ggumtak.focuskeeper

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import java.io.File
import java.time.Instant

internal const val GEMINI = "com.google.android.apps.bard"
internal const val MASTER = "master"
internal const val KEYBOARD = "keyboard"
internal const val APPS = "apps"

internal val Context.settings: SharedPreferences
    get() = getSharedPreferences("settings", Context.MODE_PRIVATE)

internal val SharedPreferences.selected: Set<String>
    get() = getStringSet(APPS, null)?.toSet() ?: setOf(GEMINI)

class KeeperApp : Application() {
    override fun onCreate() {
        super.onCreate()
        Errors.init(this)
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
            val line = "${Instant.now()} $area ${error.javaClass.name} $location\n"
            if (file.length() > 32_768) file.writeText(line) else file.appendText(line)
        }
    }

    @Synchronized
    fun read(): String = runCatching { file.readText() }.getOrDefault("")
}
