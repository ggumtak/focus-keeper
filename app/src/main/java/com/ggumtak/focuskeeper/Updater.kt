package com.ggumtak.focuskeeper

import android.app.Application
import android.content.Context
import android.system.ErrnoException
import android.system.OsConstants
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.net.UnknownHostException

// Serialize cleanup and retries, even if the activity was closed during a blocking network read.
private val updateLock = Mutex()

private fun Exception.problem(phase: Phase): UpdateProblem {
    if (this is UpdateFailure) return problem
    if (generateSequence<Throwable>(this) { it.cause }.take(8).any {
            (it is ErrnoException && it.errno == OsConstants.ENOSPC) ||
                it.message?.contains("ENOSPC") == true || it.message?.contains("No space left") == true
        }) return UpdateProblem.SPACE
    if (this is UnknownHostException) return UpdateProblem.NETWORK
    return when (phase) {
        Phase.DOWNLOADING -> UpdateProblem.INTERRUPTED
        Phase.VERIFYING -> UpdateProblem.INVALID
        Phase.INSTALLING -> UpdateProblem.INSTALL
        Phase.SETTINGS, Phase.PERMISSION -> UpdateProblem.PERMISSION
        else -> if (this is IOException) UpdateProblem.NETWORK else UpdateProblem.RELEASE
    }
}

internal class Updater(private val app: Application) : AndroidViewModel(app) {
    var state by mutableStateOf(UpdateState())
        private set
    // Separate preferences so update bookkeeping never reconfigures the accessibility service.
    private val prefs by lazy { app.getSharedPreferences("updates", Context.MODE_PRIVATE) }
    private val files by lazy { UpdateFiles(File(app.cacheDir, "updates")) }
    private var task: Job? = null

    private fun runTask(block: suspend () -> Unit) {
        task?.cancel()
        task = viewModelScope.launch {
            try {
                updateLock.withLock { withContext(Dispatchers.IO) { block() } }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (isActive) state = state.failed(e.problem(state.phase))
            }
        }
    }

    private suspend fun change(transform: (UpdateState) -> UpdateState) =
        withContext(Dispatchers.Main.immediate) { state = transform(state) }

    fun visible() {
        when (state.phase) {
            Phase.STARTING -> runTask { restore() }
            Phase.IDLE, Phase.CURRENT, Phase.AVAILABLE -> check(quiet = true)
            Phase.PAUSED -> start()
            else -> Unit
        }
    }

    fun hidden() {
        when (state.phase) {
            Phase.QUIET -> {
                task?.cancel()
                state = state.failed(UpdateProblem.NETWORK)
            }
            Phase.STARTING, Phase.IDLE, Phase.CURRENT, Phase.AVAILABLE -> task?.cancel()
            Phase.CHECKING -> {
                task?.cancel()
                state = UpdateState(Phase.IDLE)
            }
            Phase.DOWNLOADING -> cancel(paused = true)
            else -> Unit
        }
    }

    private fun cachedRelease(): Release? {
        val tag = prefs.getString("tag", null) ?: return null
        val bytes = prefs.getLong("bytes", 0)
        if (releaseCode(tag) == null || bytes !in 1..MAX_APK_BYTES) return null
        return Release(tag, prefs.getString("notes", "").orEmpty(), bytes)
    }

    private suspend fun restore() {
        val cached = cachedRelease()
        val next = cached?.takeIf { isNewer(it.tag, BuildConfig.VERSION_CODE) }
        val session = prefs.getInt("session", -1)
        // Changing unknown-source access may kill the process. This is the sole
        // exception to startup cleanup, and the retained files are always reverified.
        if (next != null && prefs.getString("permission", null) == next.tag &&
            !updateDue(prefs.getLong("savedAt", 0L), System.currentTimeMillis()) &&
            files.apk.length() == next.bytes && files.checksum() != null &&
            app.packageManager.canRequestPackageInstalls()
        ) {
            change { UpdateState(Phase.SETTINGS, next) }
            continueAfterSettings(next)
            return
        }
        files.clean()
        prefs.edit().remove("permission").apply()
        if (session >= 0) {
            if (cached != null && cached.code <= BuildConfig.VERSION_CODE) {
                prefs.edit().remove("session").apply()
                change { UpdateState(Phase.SUCCESS) }
                return
            }
            if (InstallReceiver.result.value?.id == session) {
                change { UpdateState(Phase.INSTALLING, next, session = session) }
                return
            }
            // A killed process may have lost the pending confirmation intent.
            abandon(session)
            prefs.edit().remove("session").apply()
            change { UpdateState(Phase.ERROR, next, problem = UpdateProblem.INSTALL) }
            return
        }
        val due = updateDue(prefs.getLong("last", 0L), System.currentTimeMillis())
        val phase = restoredPhase(due, next, prefs.getInt("confirmedCode", -1), BuildConfig.VERSION_CODE)
        change { UpdateState(phase, next) }
        if (due) fetch()
    }

    fun check(quiet: Boolean = false) {
        if (state.phase !in setOf(Phase.IDLE, Phase.CURRENT, Phase.SUCCESS, Phase.AVAILABLE, Phase.ERROR, Phase.QUIET))
            return
        if (!quiet) state = UpdateState(Phase.CHECKING)
        runTask {
            if (quiet) {
                if (!updateDue(prefs.getLong("last", 0L), System.currentTimeMillis())) return@runTask
                change { it.copy(phase = Phase.QUIET) }
            }
            fetch()
        }
    }

    private suspend fun fetch() {
        // Count attempts too, so repeated opens during an outage don't hammer GitHub.
        if (!prefs.edit().remove("confirmedCode").putLong("last", System.currentTimeMillis()).commit())
            throw UpdateFailure(UpdateProblem.SPACE)
        val next = checkUpdate()
        val editor = prefs.edit().putString("tag", next?.tag).putString("notes", next?.notes)
            .putLong("bytes", next?.bytes ?: 0L)
            .putInt("confirmedCode", if (next == null) BuildConfig.VERSION_CODE else -1)
        if (!editor.commit()) throw UpdateFailure(UpdateProblem.SPACE)
        change { it.checked(next) }
    }

    fun start() {
        val next = state.start()
        if (state == next) return
        if (next.phase == Phase.CHECKING) return check()
        val release = next.release ?: return
        state = next
        runTask {
            if (next.phase == Phase.DOWNLOADING) {
                files.download(release) { percent -> change { it.progress(percent) } }
                change { it.downloaded() }
            }
            verifyAndInstall(release)
        }
    }

    fun cancel(paused: Boolean = false) {
        if (state.phase != Phase.DOWNLOADING) return
        state = state.cancel(paused)
        runTask { files.clean() }
    }

    fun postpone() {
        if (state.phase != Phase.PERMISSION && state.phase != Phase.ERROR) return
        state = UpdateState(if (state.release == null) Phase.IDLE else Phase.AVAILABLE, state.release)
        runTask {
            prefs.edit().remove("permission").apply()
            files.clean()
        }
    }

    fun openingSettings() {
        val next = state.openSettings()
        if (next == state) return
        // Only an explicit trip to Settings can resume an install after process death.
        // Preferences are already loaded. apply queues the write before Activity.onStop.
        prefs.edit().putString("permission", next.release?.tag)
            .putLong("savedAt", System.currentTimeMillis()).apply()
        state = next
    }

    fun settingsReturned() {
        if (state.phase != Phase.SETTINGS) return
        val release = state.release ?: return
        runTask { continueAfterSettings(release) }
    }

    private suspend fun continueAfterSettings(release: Release) {
        val allowed = app.packageManager.canRequestPackageInstalls()
        prefs.edit().remove("permission").apply()
        change { it.returned(allowed) }
        if (allowed) verifyAndInstall(release)
    }

    private suspend fun verifyAndInstall(release: Release) {
        var retain = false
        var committed = false
        try {
            app.verifyDownload(files, release)
            val allowed = app.packageManager.canRequestPackageInstalls()
            if (!allowed) {
                retain = true
                change { it.verified(false) }
                return
            }
            // PackageInstaller stages its own copy while the verified APK still exists.
            if (!hasStagingSpace(files.apk.usableSpace, release.bytes)) throw UpdateFailure(UpdateProblem.SPACE)
            change { it.verified(true) }
            val id = app.installDownload(files) { session ->
                if (!prefs.edit().remove("permission").putInt("session", session).commit())
                    throw UpdateFailure(UpdateProblem.SPACE)
            }
            committed = true
            change { it.copy(session = id) }
        } catch (e: Exception) {
            if (!committed) prefs.edit().remove("permission").remove("session").apply()
            throw e
        } finally {
            // Once committed, Android owns a separate copy in its installer session.
            if (!retain) files.clean()
        }
    }

    private fun abandon(id: Int) {
        runCatching { app.packageManager.packageInstaller.abandonSession(id) }
    }

    fun finish(id: Int, error: UpdateProblem?) {
        if (state.phase != Phase.INSTALLING || state.session != id) return
        state = state.finished(id, error)
        runTask {
            if (error != null) abandon(id)
            prefs.edit().remove("session").apply()
            files.clean()
        }
    }
}
