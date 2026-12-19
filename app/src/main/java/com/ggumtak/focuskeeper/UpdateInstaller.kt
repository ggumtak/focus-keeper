package com.ggumtak.focuskeeper

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Build
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import java.security.MessageDigest
import kotlin.coroutines.coroutineContext

private fun ByteArray.hex(): String = joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }

@Suppress("DEPRECATION")
private fun PackageInfo.identity(): ApkIdentity {
    // Compare the entire current signer set, never a single common or historical certificate.
    val certs = if (Build.VERSION.SDK_INT >= 28) signingInfo?.apkContentsSigners else signatures
    val digests = certs.orEmpty().mapTo(mutableSetOf()) {
        MessageDigest.getInstance("SHA-256").digest(it.toByteArray()).hex()
    }
    val code = if (Build.VERSION.SDK_INT >= 28) longVersionCode else versionCode.toLong()
    return ApkIdentity(packageName, code, digests)
}

@Suppress("DEPRECATION")
internal suspend fun Context.verifyDownload(files: UpdateFiles, release: Release) {
    if (files.apk.length() != release.bytes) throw UpdateFailure(UpdateProblem.INTERRUPTED)
    val expected = files.checksum() ?: throw UpdateFailure(UpdateProblem.CHECKSUM)
    val digest = MessageDigest.getInstance("SHA-256")
    files.apk.inputStream().use { input ->
        val buffer = ByteArray(64 * 1024)
        while (true) {
            coroutineContext.ensureActive()
            val count = input.read(buffer)
            if (count < 0) break
            digest.update(buffer, 0, count)
        }
    }
    val actual = digest.digest().hex()
    if (actual != expected) throw UpdateFailure(UpdateProblem.CHECKSUM)
    val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES
        else PackageManager.GET_SIGNATURES
    val installed = packageManager.getPackageInfo(packageName, flags).identity()
    val archive = packageManager.getPackageArchiveInfo(files.apk.absolutePath, flags)?.identity()
    verificationError(expected, actual, release.code, installed, archive)?.let { throw UpdateFailure(it) }
}

internal data class InstallResult(val id: Int, val confirm: Intent? = null, val error: UpdateProblem? = null)

// An explicit non-exported receiver survives activity recreation. Never launch UI from
// the receiver. The resumed activity consumes only the result for its own session.
class InstallReceiver : BroadcastReceiver() {
    internal companion object {
        const val SESSION = "keeper_session"
        val result = MutableStateFlow<InstallResult?>(null)
    }

    @Suppress("DEPRECATION")
    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getIntExtra(SESSION, -1)
        if (id < 0 || id != intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, id)) return
        result.value = try {
            when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
                PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                    val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                    if (confirm != null) InstallResult(id, confirm)
                    else InstallResult(id, error = UpdateProblem.INSTALL)
                }
                PackageInstaller.STATUS_SUCCESS -> InstallResult(id)
                PackageInstaller.STATUS_FAILURE_ABORTED -> InstallResult(id, error = UpdateProblem.CANCELLED)
                PackageInstaller.STATUS_FAILURE_STORAGE -> InstallResult(id, error = UpdateProblem.SPACE)
                PackageInstaller.STATUS_FAILURE_BLOCKED -> InstallResult(id, error = UpdateProblem.BLOCKED)
                PackageInstaller.STATUS_FAILURE_INVALID -> InstallResult(id, error = UpdateProblem.INVALID)
                else -> InstallResult(id, error = UpdateProblem.INSTALL)
            }
        } catch (_: RuntimeException) {
            InstallResult(id, error = UpdateProblem.INSTALL)
        }
    }
}

internal suspend fun Context.installDownload(files: UpdateFiles, beforeCommit: (Int) -> Unit): Int {
    val installer = packageManager.packageInstaller
    val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
        setAppPackageName(packageName)
        setSize(files.apk.length())
        if (Build.VERSION.SDK_INT >= 31) setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_REQUIRED)
    }
    val id = installer.createSession(params)
    var committed = false
    try {
        installer.openSession(id).use { session ->
            session.openWrite("base.apk", 0, files.apk.length()).use { out ->
                files.apk.inputStream().use { it.copyTo(out) }
                session.fsync(out)
            }
            coroutineContext.ensureActive()
            val callback = Intent(this, InstallReceiver::class.java).putExtra(InstallReceiver.SESSION, id)
            // PackageInstaller fills status and confirmation extras into this explicit intent.
            val flags = if (Build.VERSION.SDK_INT >= 31) {
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            } else PendingIntent.FLAG_UPDATE_CURRENT
            val sender = PendingIntent.getBroadcast(this, id, callback, flags)
            beforeCommit(id)
            session.commit(sender.intentSender)
            committed = true
        }
        return id
    } finally {
        if (!committed) runCatching { installer.abandonSession(id) }
    }
}
