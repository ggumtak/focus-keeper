package com.ggumtak.focuskeeper

import android.app.Application
import android.app.NotificationManager
import android.app.job.JobParameters
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.Signature
import android.content.pm.SigningInfo
import android.os.Looper
import androidx.lifecycle.ViewModelProvider
import java.io.ByteArrayInputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLConnection
import java.net.URLStreamHandler
import java.security.MessageDigest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow

/** Answers every https address of this test process, so nothing reaches the real GitHub. */
private object FakeGitHub : URLStreamHandler() {
    const val TAG = "v9.0.0"
    const val CODE = 90000L
    val apk = ByteArray(5_000) { it.toByte() }
    var downloads = 0

    init {
        URL.setURLStreamHandlerFactory { if (it == "https") this else null }
    }

    private fun body(path: String): ByteArray = when {
        path.endsWith("/latest") -> {
            fun asset(name: String, size: Int) = """{"name":"$name","size":$size,
                "browser_download_url":"https://github.com/ggumtak/focus-keeper/releases/download/$TAG/$name"}"""
            """{"tag_name":"$TAG","body":"","assets":[${asset(APK_NAME, apk.size)},${asset(SUM_NAME, 64)}]}""".toByteArray()
        }
        path.endsWith(".sha256") -> MessageDigest.getInstance("SHA-256").digest(apk)
            .joinToString("") { "%02x".format(it) }.toByteArray()
        else -> apk.also { downloads++ }
    }

    override fun openConnection(url: URL): URLConnection = object : HttpURLConnection(url) {
        override fun connect() = Unit
        override fun disconnect() = Unit
        override fun usingProxy() = false
        override fun getResponseCode() = 200
        override fun getInputStream() = ByteArrayInputStream(body(url.path))
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = KeeperApp::class)
class UpdaterTest {
    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val prefs get() = app.updatePrefs
    private val notes get() = shadowOf(app.getSystemService(NotificationManager::class.java))
    private val main get() = shadowOf(Looper.getMainLooper())

    @Before fun prepare() {
        FakeGitHub.downloads = 0
        InstallReceiver.result.value = null
        Diagnostics.connected = false
        archive(FakeGitHub.CODE)
        shadowOf(app.packageManager).setCanRequestPackageInstalls(true)
    }

    /** The lock outlives a test, and what still holds it would wait for a main thread that is gone. */
    @After fun finish() = wait("lock") { !updateLock.isLocked }

    private fun archive(code: Long) {
        val signing = SigningInfo()
        shadowOf(signing).setSignatures(arrayOf(Signature("abcd")))
        val packages = shadowOf(app.packageManager)
        packages.getInternalMutablePackageInfo(app.packageName).apply {
            signingInfo = signing
            longVersionCode = BuildConfig.VERSION_CODE.toLong()
        }
        packages.setPackageArchiveInfo(app.updateFiles.apk.absolutePath, PackageInfo().apply {
            packageName = app.packageName
            longVersionCode = code
            signingInfo = signing
        })
    }

    private fun wait(what: Any, done: () -> Boolean) {
        val end = System.currentTimeMillis() + 10_000
        while (!done()) {
            assertTrue("$what", System.currentTimeMillis() < end)
            main.idle()
            Thread.sleep(5)
        }
    }

    private fun runJob() {
        val job = Robolectric.buildService(UpdateJob::class.java).create().get()
        job.onStartJob(Shadow.newInstanceOf(JobParameters::class.java))
        wait("job") { shadowOf(job).isJobFinished }
    }

    private fun Updater.settled(phase: Phase): UpdateState {
        val shown = object { override fun toString() = "$phase, but $state" }
        wait(shown) { state.phase == phase && !updateLock.isLocked }
        return state
    }

    /** What installing this very version leaves behind, as Android kills the app before it can tidy up. */
    private fun justUpdated() = prefs.edit().putInt("session", 55)
        .putString("tag", "v${BuildConfig.VERSION_NAME}").putLong("bytes", 100).commit()

    @Test fun theLastInstallDoesNotSpoilTheNextDownload() {
        justUpdated()
        runJob()
        assertTrue(app.downloaded(prefs.cachedRelease()!!))
        val updater = Updater(app).apply { visible() }
        assertTrue(updater.settled(Phase.AVAILABLE).ready)
        assertEquals(1, FakeGitHub.downloads)
    }

    @Test fun aScreenLeftOpenOffersTheNextUpdate() {
        justUpdated()
        val updater = Updater(app).apply { visible() }
        updater.settled(Phase.SUCCESS)
        updater.hidden()
        runJob()
        updater.visible()
        assertTrue(updater.settled(Phase.AVAILABLE).ready)
    }

    @Test fun theNotificationReusesTheScreenAndShowsTheOffer() {
        justUpdated()
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup()
        val updater = ViewModelProvider(activity.get())[Updater::class.java]
        updater.settled(Phase.SUCCESS)
        runJob()
        val open = shadowOf(notes.allNotifications.single().contentIntent).savedIntent
        val reuse = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        assertEquals(reuse, open.flags and reuse)
        activity.newIntent(open)
        updater.settled(Phase.AVAILABLE)
    }

    @Test fun allowingNotificationsLaterStillAnnouncesTheUpdate() {
        notes.setNotificationsEnabled(false)
        runJob()
        assertEquals(0, notes.size())
        notes.setNotificationsEnabled(true)
        runJob()
        assertEquals(1, notes.size())
        app.getSystemService(NotificationManager::class.java).cancelAll()
        runJob()
        assertEquals(0, notes.size())
        assertEquals(1, FakeGitHub.downloads)
    }

    @Test fun cancellingTheInstallKeepsTheVerifiedFile() {
        Diagnostics.connected = true
        val updater = Updater(app).apply { visible() }
        updater.settled(Phase.AVAILABLE)
        updater.start()
        wait("session") { updater.state.session != null && !updateLock.isLocked }
        assertTrue(prefs.getBoolean("serviceOn", false))
        updater.finish(updater.state.session!!, UpdateProblem.CANCELLED)
        assertFalse(prefs.contains("session"))
        updater.settled(Phase.ERROR)
        updater.postpone()
        assertTrue(updater.settled(Phase.AVAILABLE).ready)
        updater.start()
        wait("second session") { updater.state.session != null && !updateLock.isLocked }
        assertEquals(1, FakeGitHub.downloads)
        // The process died with Android's question open.
        InstallReceiver.result.value = null
        val later = Updater(app).apply { visible() }
        assertTrue(later.settled(Phase.ERROR).ready)
        assertTrue(app.updateFiles.apk.exists())
    }

    @Test fun postponingThePermissionKeepsTheFileAndDoesNotResumeByItself() {
        shadowOf(app.packageManager).setCanRequestPackageInstalls(false)
        val updater = Updater(app).apply { visible() }
        updater.settled(Phase.AVAILABLE)
        updater.start()
        updater.settled(Phase.PERMISSION)
        updater.postpone()
        assertFalse(prefs.contains("permission"))
        shadowOf(app.packageManager).setCanRequestPackageInstalls(true)
        assertTrue(Updater(app).apply { visible() }.settled(Phase.AVAILABLE).ready)
        assertEquals(1, FakeGitHub.downloads)
    }

    @Test fun aBrokenReleaseIsDownloadedOnlyOnce() {
        archive(FakeGitHub.CODE + 1)
        repeat(3) { runJob() }
        assertEquals(1, FakeGitHub.downloads)
        assertFalse(app.updateFiles.apk.exists())
        assertEquals(0, notes.size())
        // Asking for it by hand still works.
        archive(FakeGitHub.CODE)
        val updater = Updater(app).apply { visible() }
        assertFalse(updater.settled(Phase.AVAILABLE).ready)
        updater.start()
        wait("session") { updater.state.session != null }
    }

    @Test fun aServiceThatWasForceStoppedIsNotBlamedOnTheUpdate() {
        app.serviceChanged(on = true)
        prefs.edit().rememberService().commit()
        assertFalse(prefs.getBoolean("serviceOn", true))
    }

    @Test fun aLateConnectionCorrectsTheDiagnosis() {
        app.serviceChanged(on = true)
        assertNull(Diagnostics.reconnect)
        prefs.edit().putString("reconnect", Reconnect.WAITING.note).commit()
        app.serviceChanged(on = false)
        assertEquals(Reconnect.WAITING.note, prefs.getString("reconnect", null))
        app.serviceChanged(on = true)
        assertEquals(Reconnect.LATE.note, Diagnostics.reconnect)
        assertNotNull(prefs.getString("reconnect", null))
        prefs.edit().putString("reconnect", Reconnect.AUTOMATIC.note).commit()
        app.serviceChanged(on = true)
        assertEquals(Reconnect.AUTOMATIC.note, prefs.getString("reconnect", null))
    }
}
