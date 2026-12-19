package dev.cinematic.p0.face

import android.content.Context
import com.google.android.gms.common.moduleinstall.ModuleInstallStatusUpdate.InstallState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FaceModelInstallTest {
    /** Records each request's callbacks so the test drives the SDK side explicitly. */
    private class FakeBackend(private val throwOnStart: Boolean = false) : FaceModelInstallBackend {
        val requests = mutableListOf<FaceModelInstallCallbacks>()
        override fun start(context: Context?, callbacks: FaceModelInstallCallbacks) {
            if (throwOnStart) throw IllegalStateException("Play services unavailable")
            requests += callbacks
        }
    }

    private fun FaceModelInstall.phase() = state.value.phase

    @Test fun startsNotRequestedAndRequestMovesToInstalling() {
        val backend = FakeBackend()
        val install = FaceModelInstall(backend)
        assertEquals(FaceModelInstallState(FaceModelInstallPhase.NOT_REQUESTED, null), install.state.value)
        assertTrue(install.request(null))
        assertEquals(FaceModelInstallState(FaceModelInstallPhase.INSTALLING, null), install.state.value)
        assertEquals(1, backend.requests.size)
    }

    @Test fun progressIsReportedWhileInstallingAndCompletionMovesToInstalled() {
        val backend = FakeBackend()
        val install = FaceModelInstall(backend)
        install.request(null)
        backend.requests.single().onProgress(.25f)
        assertEquals(FaceModelInstallState(FaceModelInstallPhase.INSTALLING, .25f), install.state.value)
        backend.requests.single().onProgress(null)
        assertEquals("unknown size is indeterminate", FaceModelInstallState(FaceModelInstallPhase.INSTALLING, null), install.state.value)
        backend.requests.single().onFinished(installed = true)
        assertEquals(FaceModelInstallState(FaceModelInstallPhase.INSTALLED, null), install.state.value)
    }

    @Test fun failureMovesToFailedAndAnExplicitRetryStartsANewRequest() {
        val backend = FakeBackend()
        val install = FaceModelInstall(backend)
        install.request(null)
        backend.requests.single().onFinished(installed = false)
        assertEquals(FaceModelInstallPhase.FAILED, install.phase())
        assertEquals("never retried automatically", 1, backend.requests.size)
        assertTrue(install.request(null))
        assertEquals(FaceModelInstallPhase.INSTALLING, install.phase())
        assertEquals(2, backend.requests.size)
        backend.requests[1].onFinished(installed = true)
        assertEquals(FaceModelInstallPhase.INSTALLED, install.phase())
    }

    @Test fun aSecondRequestWhileInstallingIsIgnored() {
        val backend = FakeBackend()
        val install = FaceModelInstall(backend)
        assertTrue(install.request(null))
        assertFalse(install.request(null))
        assertEquals(1, backend.requests.size)
        assertEquals(FaceModelInstallPhase.INSTALLING, install.phase())
    }

    @Test fun callbacksOfAnOlderRequestAndAfterFinishAreIgnored() {
        val backend = FakeBackend()
        val install = FaceModelInstall(backend)
        install.request(null)
        val first = backend.requests.single()
        first.onFinished(installed = false)
        install.request(null)
        first.onFinished(installed = true)
        first.onProgress(.5f)
        assertEquals("the older request cannot finish the new one",
            FaceModelInstallState(FaceModelInstallPhase.INSTALLING, null), install.state.value)
        val second = backend.requests[1]
        second.onFinished(installed = true)
        second.onFinished(installed = false)
        second.onProgress(.1f)
        assertEquals("a finished request reports nothing more", FaceModelInstallPhase.INSTALLED, install.phase())
    }

    @Test fun aRequestThatCannotStartIsFailedNotInstalling() {
        val install = FaceModelInstall(FakeBackend(throwOnStart = true))
        assertTrue(install.request(null))
        assertEquals(FaceModelInstallPhase.FAILED, install.phase())
    }

    @Test fun notReadyAfterInstalledOffersTheRequestAgainOnlyFromInstalled() {
        val backend = FakeBackend()
        val install = FaceModelInstall(backend)
        install.onDetectorNotReady()
        assertEquals(FaceModelInstallPhase.NOT_REQUESTED, install.phase())
        install.request(null)
        install.onDetectorNotReady()
        assertEquals("a running request is kept", FaceModelInstallPhase.INSTALLING, install.phase())
        backend.requests.single().onFinished(installed = false)
        install.onDetectorNotReady()
        assertEquals("a failure stays visible", FaceModelInstallPhase.FAILED, install.phase())
        install.request(null)
        backend.requests[1].onFinished(installed = true)
        install.onDetectorNotReady()
        assertEquals(FaceModelInstallPhase.NOT_REQUESTED, install.phase())
    }

    @Test fun requestFromInstalledIsAllowedForAnExplicitRecheck() {
        val backend = FakeBackend()
        val install = FaceModelInstall(backend)
        install.request(null)
        backend.requests.single().onFinished(installed = true)
        assertTrue(install.request(null))
        assertEquals(FaceModelInstallPhase.INSTALLING, install.phase())
    }

    @Test fun progressFractionStaysWithinTheProgressContract() {
        assertNull(FaceModelInstall.validFraction(null))
        assertNull(FaceModelInstall.validFraction(Float.NaN))
        assertNull(FaceModelInstall.validFraction(Float.POSITIVE_INFINITY))
        assertNull(FaceModelInstall.validFraction(-.1f))
        assertEquals(0f, FaceModelInstall.validFraction(0f))
        assertEquals(.5f, FaceModelInstall.validFraction(.5f))
        val full = checkNotNull(FaceModelInstall.validFraction(1f))
        assertTrue("completion is reported by the finish event, not by progress", full < 1f)
        assertTrue(checkNotNull(FaceModelInstall.validFraction(3f)) < 1f)
    }

    @Test fun sdkStatusUpdatesMapToRequestEvents() {
        val map = PlayFaceModelInstallBackend::mapUpdate
        assertEquals(FaceModelInstallEvent.Finished(true), map(InstallState.STATE_COMPLETED, null, null))
        assertEquals(FaceModelInstallEvent.Finished(false), map(InstallState.STATE_FAILED, null, null))
        assertEquals(FaceModelInstallEvent.Finished(false), map(InstallState.STATE_CANCELED, null, null))
        assertEquals(FaceModelInstallEvent.Progress(.25f), map(InstallState.STATE_DOWNLOADING, 25L, 100L))
        assertEquals(FaceModelInstallEvent.Progress(null), map(InstallState.STATE_DOWNLOADING, 25L, 0L))
        assertEquals(FaceModelInstallEvent.Progress(null), map(InstallState.STATE_DOWNLOADING, null, null))
        assertEquals(FaceModelInstallEvent.Progress(null), map(InstallState.STATE_PENDING, null, null))
        assertEquals(FaceModelInstallEvent.Progress(null), map(InstallState.STATE_INSTALLING, null, null))
        assertEquals(FaceModelInstallEvent.Progress(null), map(InstallState.STATE_DOWNLOAD_PAUSED, 1L, 2L))
        assertNull(map(InstallState.STATE_UNKNOWN, null, null))
    }
}
