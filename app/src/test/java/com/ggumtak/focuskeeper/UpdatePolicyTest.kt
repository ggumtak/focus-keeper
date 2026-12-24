package com.ggumtak.focuskeeper

import java.net.URI
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdatePolicyTest {
    private val hash = "01ab".repeat(16)
    private val pkg = "com.ggumtak.focuskeeper"
    private val installed = ApkIdentity(pkg, 10101, setOf("cert-a"))
    private val apk = installed.copy(code = 10200)
    private val release = Release("v1.2.0", "변경 사항", 1024L)
    private val offered = UpdateState(Phase.AVAILABLE, release)

    @Test fun comparesNumericVersionsAndKeepsNotesShortAndPlain() {
        assertTrue(isNewer(release.tag, installed.code.toInt()))
        assertTrue(isNewer("v1.10.0", 10999))
        assertFalse(isNewer("v1.2.0", 10200))
        assertFalse(isNewer("v1.2.0", 10300))
        assertEquals("새 기능\n확인", shortNotes("  ## **새 기능**\n[확인](https://github.com)  "))
        assertEquals(360, shortNotes("가".repeat(400)).length)
        assertEquals("", shortNotes("  \n "))
    }

    @Test fun readsTheReleaseWorkflowChecksumAndRejectsAmbiguity() {
        assertEquals(hash, parseChecksum("$hash  focus-keeper.apk\n"))
        assertEquals(hash, parseChecksum("${hash.uppercase()} *focus-keeper.apk\r\n"))
        assertEquals(hash, parseChecksum(hash))
        for (invalid in listOf("", hash.drop(1), hash + "0", "g".repeat(64),
            "$hash  other.apk", "$hash  focus-keeperXapk", "$hash\n$hash", "$hash  ../focus-keeper.apk")) {
            assertNull(invalid, parseChecksum(invalid))
        }
    }

    @Test fun validatesEachRedirectDestinationIncludingRelativeLocations() {
        val base = URI(release.url(APK_NAME))
        assertTrue(trustedAsset(base.resolve("focus-keeper.apk.sha256")))
        assertTrue(trustedAsset(URI("https://release-assets.githubusercontent.com/a?sig=abc")))
        assertTrue(trustedAsset(URI("https://objects.githubusercontent.com/a")))
        for (unsafe in listOf("http://github.com/a", "//github.com.example.org/a", "https://github.com@somewhere.test",
            "https://somewhere.test@github.com", "https://github.com:8080/a", "file:///tmp",
            "https://raw.githubusercontent.com/a", "https://api.github.com/repos")) {
            assertFalse(unsafe, trustedAsset(base.resolve(unsafe)))
        }
    }

    @Test fun requiresDigestExactPackageNewerTagVersionAndCompleteSignerSet() {
        fun verify(candidate: ApkIdentity?, expected: String? = hash) =
            verificationError(expected, hash, release.code, installed, candidate)
        assertNull(verify(apk))
        assertEquals(UpdateProblem.CHECKSUM, verify(apk, null))
        assertEquals(UpdateProblem.CHECKSUM, verify(apk, "0".repeat(64)))
        assertEquals(UpdateProblem.INVALID, verify(null))
        assertEquals(UpdateProblem.PACKAGE, verify(apk.copy(pkg = "$pkg.other")))
        assertEquals(UpdateProblem.VERSION, verify(installed))
        assertEquals(UpdateProblem.VERSION, verify(apk.copy(code = 10000)))
        assertEquals(UpdateProblem.VERSION, verify(apk.copy(code = 10201)))
        assertEquals(UpdateProblem.VERSION, verificationError(hash, hash, 10101, installed, installed))
        assertEquals(UpdateProblem.SIGNER, verify(apk.copy(signers = emptySet())))
        assertEquals(UpdateProblem.SIGNER, verify(apk.copy(signers = setOf("cert-b"))))
        assertEquals(UpdateProblem.SIGNER, verify(apk.copy(signers = setOf("cert-a", "cert-b"))))
        assertEquals(UpdateProblem.SIGNER, verificationError(hash, hash, release.code,
            installed.copy(signers = emptySet()), apk.copy(signers = emptySet())))
    }

    @Test fun dailyCheckIsSilentAndKeepsPreviouslyDiscoveredReleaseOnFailure() {
        val now = 1700000000000L
        assertTrue(updateDue(0L, now))
        assertFalse(updateDue(now, now + DAY_MS - 1))
        assertTrue(updateDue(now, now + DAY_MS))
        assertFalse(updateDue(now, now - 1))
        val quiet = UpdateState(Phase.QUIET)
        assertEquals(Phase.CURRENT, quiet.checked(null).phase)
        assertEquals(Phase.IDLE, quiet.failed(UpdateProblem.NETWORK).phase)
        assertEquals(offered, quiet.checked(release))
        assertEquals(offered, quiet.copy(release = release).failed(UpdateProblem.LIMIT))
        val manual = UpdateState(Phase.CHECKING)
        assertEquals(Phase.CURRENT, manual.checked(null).phase)
        assertEquals(Phase.CHECKING, manual.failed(UpdateProblem.LIMIT).start().phase)
    }

    @Test fun onlyRestoreCurrentAfterSuccessfulCheckForThisBuild() {
        assertEquals(Phase.CURRENT, restoredPhase(false, null, 10300, 10300))
        assertEquals(Phase.IDLE, restoredPhase(false, null, -1, 10300))
        assertEquals(Phase.IDLE, restoredPhase(false, null, 10202, 10300))
        assertEquals(Phase.QUIET, restoredPhase(true, null, 10300, 10300))
        assertEquals(Phase.AVAILABLE, restoredPhase(false, release, -1, 10000))
    }

    @Test fun installerNeedsAnotherCopyAndBadSignatureRetryFetchesMetadata() {
        assertFalse(hasStagingSpace(999L, 1000L))
        assertTrue(hasStagingSpace(1000L, 1000L))
        assertEquals(Phase.CHECKING, offered.start().downloaded().failed(UpdateProblem.SIGNER).start().phase)
        val denied = offered.start().downloaded().verified(false).openSettings().returned(false)
        assertEquals(denied, denied.openSettings())
        assertEquals(denied, denied.returned(true))
    }

    @Test fun cancellingIgnoresLateProgressAndRestartsCleanlyOnResume() {
        val downloading = offered.start().progress(43)
        assertEquals(43, downloading.progress(8).percent)
        assertEquals(100, downloading.progress(150).percent)
        assertEquals(offered, downloading.cancel().progress(94).downloaded())
        val paused = downloading.cancel(paused = true)
        assertEquals(Phase.PAUSED, paused.phase)
        assertEquals(offered.start(), paused.start())
        assertEquals(offered.start(), downloading.failed(UpdateProblem.INTERRUPTED).start())
        assertEquals(downloading, downloading.verified(true))
    }

    @Test fun permissionRoundTripReverifiesWithoutRedownloading() {
        val verified = offered.start().downloaded()
        val request = verified.verified(false)
        assertEquals(Phase.PERMISSION, request.phase)
        val settings = request.openSettings()
        assertEquals(verified, settings.returned(true))
        val denied = settings.returned(false)
        assertEquals(UpdateProblem.PERMISSION, denied.problem)
        assertEquals(verified, denied.start())
        assertEquals(Phase.INSTALLING, settings.returned(true).verified(true).phase)
        assertEquals(Phase.ERROR, verified.failed(UpdateProblem.SIGNER).verified(true).phase)
    }

    @Test fun acceptsOnlyTheActiveInstallerResult() {
        val installing = offered.start().downloaded().verified(true).copy(session = 42)
        assertEquals(installing, installing.finished(41, null))
        assertEquals(Phase.SUCCESS, installing.finished(42, null).phase)
        val cancelled = installing.finished(42, UpdateProblem.CANCELLED)
        assertEquals(UpdateProblem.CANCELLED, cancelled.problem)
        assertEquals(cancelled, cancelled.finished(42, null))
        assertEquals(Phase.VERIFYING, cancelled.start().phase)
        assertEquals(offered.copy(ready = true), cancelled.postpone())
        assertEquals(offered.start(), installing.finished(42, UpdateProblem.INVALID).start())
    }

    @Test fun aDownloadedUpdateIsVerifiedAgainInsteadOfDownloaded() {
        val ready = UpdateState(Phase.QUIET).checked(release, ready = true)
        assertTrue(ready.ready)
        assertEquals(UpdateState(Phase.VERIFYING, release), ready.start())
        assertTrue(ready.copy(phase = Phase.QUIET).failed(UpdateProblem.NETWORK).ready)
        assertEquals(Phase.DOWNLOADING, ready.start().failed(UpdateProblem.INVALID).start().phase)
        assertFalse(ready.copy(phase = Phase.CHECKING).checked(release.copy(tag = "v1.3.0")).ready)
    }

    @Test fun aFinishedOrFailedCheckLooksAgainButAFailedInstallWaits() {
        assertTrue(UpdateState(Phase.SUCCESS).rechecks)
        assertTrue(UpdateState(Phase.CHECKING).failed(UpdateProblem.NETWORK).rechecks)
        assertFalse(offered.start().failed(UpdateProblem.INTERRUPTED).rechecks)
    }

    @Test fun onlyASilentRefusalOpensTheNotificationSettings() {
        assertTrue(notAsked(granted = false, couldExplain = false, canExplain = false))
        assertFalse(notAsked(granted = false, couldExplain = false, canExplain = true)) // First refusal.
        assertFalse(notAsked(granted = false, couldExplain = true, canExplain = false)) // Second refusal.
        assertFalse(notAsked(granted = true, couldExplain = false, canExplain = false))
    }

    @Test fun onlyAServiceThatWasOnIsReportedAfterAnUpdate() {
        assertEquals(Reconnect.AUTOMATIC, Reconnect.of(connected = true, listed = true, wasOn = false))
        assertTrue(Reconnect.of(connected = false, listed = true, wasOn = false).broken)
        assertTrue(Reconnect.of(connected = false, listed = false, wasOn = true).broken)
        assertFalse(Reconnect.of(connected = false, listed = false, wasOn = false).broken)
    }
}
