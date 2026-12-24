package com.ggumtak.focuskeeper

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import java.io.File

internal const val AUTO_DOWNLOAD = "auto"
private const val SERVICE_ON = "serviceOn"
private const val RECONNECT = "reconnect"
private const val BAD = "bad"
private const val JOB_ID = 1
private const val READY_NOTE = 1
private const val BROKEN_NOTE = 2

// Separate preferences so update bookkeeping never reconfigures the accessibility service.
internal val Context.updatePrefs: SharedPreferences
    get() = getSharedPreferences("updates", Context.MODE_PRIVATE)
internal val Context.updateFiles get() = UpdateFiles(File(cacheDir, "updates"))

internal fun SharedPreferences.cachedRelease(): Release? {
    val tag = getString("tag", null) ?: return null
    val bytes = getLong("bytes", 0)
    if (releaseCode(tag) == null || bytes !in 1..MAX_APK_BYTES) return null
    return Release(tag, getString("notes", "").orEmpty(), bytes)
}

internal suspend fun SharedPreferences.fetchRelease(): Release? {
    // Count attempts too, so repeated opens during an outage don't hammer GitHub.
    if (!edit().remove("confirmedCode").putLong("last", System.currentTimeMillis()).commit())
        throw UpdateFailure(UpdateProblem.SPACE)
    val next = checkUpdate()
    val editor = edit().putString("tag", next?.tag).putString("notes", next?.notes)
        .putLong("bytes", next?.bytes ?: 0L)
        .putInt("confirmedCode", if (next == null) BuildConfig.VERSION_CODE else -1)
    if (!editor.commit()) throw UpdateFailure(UpdateProblem.SPACE)
    return next
}

internal fun Context.downloaded(release: Release) =
    updatePrefs.getString("ready", null) == release.tag && updateFiles.holds(release)

/** Runs from KeeperApp. The accessibility service starts the process after a reboot. */
internal fun Context.scheduleUpdates() {
    val jobs = getSystemService(JobScheduler::class.java) ?: return
    if (!updatePrefs.getBoolean(AUTO_DOWNLOAD, true)) return jobs.cancel(JOB_ID)
    if (jobs.getPendingJob(JOB_ID) != null) return
    jobs.schedule(JobInfo.Builder(JOB_ID, ComponentName(this, UpdateJob::class.java))
        .setPeriodic(DAY_MS).setRequiresDeviceIdle(true)
        .setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED).build())
}

/** Downloads and verifies only. An update kills the accessibility service, and Android does not
 * promise to connect it again on every device, so installing always starts with the user. */
class UpdateJob : JobService() {
    private var task: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        task = CoroutineScope(Dispatchers.IO).launch {
            try {
                updateLock.withLock { downloadAhead() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Errors.record("update", e)
            }
            jobFinished(params, false)
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        task?.cancel()
        return true
    }

    private suspend fun downloadAhead() {
        val prefs = updatePrefs
        val files = updateFiles
        val pending = prefs.cachedRelease()?.takeIf { it.code > BuildConfig.VERSION_CODE }
        // Never touch files while an install waits for the user.
        if (pending != null && (prefs.getInt("session", -1) >= 0 || prefs.contains("permission") &&
                !updateDue(prefs.getLong("savedAt", 0L), System.currentTimeMillis()))) return
        if (pending == null) {
            // Left by the install of this very version. Paired with a newer tag it would look like a failed one.
            if (!prefs.edit().remove("session").commit()) throw UpdateFailure(UpdateProblem.SPACE)
            files.clean()
        }
        val next = prefs.fetchRelease() ?: return
        if (!downloaded(next)) {
            // A broken release stays broken. The user can still try it from the app.
            if (prefs.getString(BAD, null) == next.tag) return
            try {
                files.download(next) {}
                verifyDownload(files, next)
            } catch (e: Exception) {
                files.clean()
                if (e is UpdateFailure && e.problem.broken) prefs.edit().putString(BAD, next.tag).apply()
                throw e
            }
            prefs.edit().putString("ready", next.tag).apply()
        }
        if (prefs.getString("notified", null) == next.tag) return
        // Reuse the open screen instead of stacking a second one with its own update state.
        val open = Intent(this, MainActivity::class.java).addFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        if (note(READY_NOTE, R.string.ready_note_title, R.string.ready_note_text, open))
            prefs.edit().putString("notified", next.tag).apply()
    }
}

/** False while the user has not allowed notifications, so a later one is not lost. */
private fun Context.note(id: Int, title: Int, text: Int, open: Intent): Boolean {
    val manager = getSystemService(NotificationManager::class.java) ?: return false
    manager.createNotificationChannel(
        NotificationChannel("updates", getString(R.string.update_channel), NotificationManager.IMPORTANCE_DEFAULT))
    if (!manager.areNotificationsEnabled() ||
        manager.getNotificationChannel("updates")?.importance == NotificationManager.IMPORTANCE_NONE) return false
    manager.notify(id, Notification.Builder(this, "updates")
        .setSmallIcon(R.drawable.keeper_mark).setContentTitle(getString(title)).setContentText(getString(text))
        .setStyle(Notification.BigTextStyle().bigText(getString(text))).setAutoCancel(true)
        .setContentIntent(PendingIntent.getActivity(this, id, open, PendingIntent.FLAG_IMMUTABLE)).build())
    return true
}

private fun Context.clearNote(id: Int) = getSystemService(NotificationManager::class.java)?.cancel(id)

internal fun Context.serviceChanged(on: Boolean) {
    updatePrefs.edit().putBoolean(SERVICE_ON, on).apply()
    if (!on) return
    clearNote(BROKEN_NOTE)
    val saved = updatePrefs.getString(RECONNECT, null)
    if (Reconnect.entries.any { it.broken && it.note == saved }) saveReconnect(Reconnect.LATE)
}

/** Force stop also turns the service off without a word, so ask right before an update instead. */
internal fun SharedPreferences.Editor.rememberService(): SharedPreferences.Editor =
    putBoolean(SERVICE_ON, Diagnostics.connected)

internal enum class Reconnect(val label: String) {
    AUTOMATIC("자동으로 다시 연결됨"), WAITING("켜져 있지만 연결 안 됨"), TURNED_OFF("꺼짐"), UNUSED("사용 안 함"),
    LATE("연결 안 됐다가 나중에 연결됨");

    val broken get() = this == WAITING || this == TURNED_OFF
    val note get() = "${BuildConfig.VERSION_NAME} $label"

    companion object {
        fun of(connected: Boolean, listed: Boolean, wasOn: Boolean) = when {
            connected -> AUTOMATIC
            listed -> WAITING
            wasOn -> TURNED_OFF
            else -> UNUSED
        }
    }
}

internal fun Context.loadReconnect() {
    Diagnostics.reconnect = updatePrefs.getString(RECONNECT, null)
}

private fun Context.saveReconnect(result: Reconnect) {
    updatePrefs.edit().putString(RECONNECT, result.note).apply()
    loadReconnect()
}

/** The user may not notice a service that stayed off after an update, so check and say so. */
class UpdatedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val app = context.applicationContext
        app.clearNote(READY_NOTE)
        val pending = goAsync()
        Handler(Looper.getMainLooper()).postDelayed({
            try {
                app.checkReconnect()
            } finally {
                pending.finish()
            }
        }, 8_000)
    }

    private fun Context.checkReconnect() {
        val listed = Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
            .orEmpty().split(':').any {
                ComponentName.unflattenFromString(it) == ComponentName(this, KeeperService::class.java)
            }
        val result = Reconnect.of(Diagnostics.connected, listed, updatePrefs.getBoolean(SERVICE_ON, false))
        saveReconnect(result)
        if (result.broken) note(BROKEN_NOTE, R.string.broken_note_title, R.string.broken_note_text,
            Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}
