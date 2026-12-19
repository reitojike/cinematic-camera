package dev.cinematic.p0.photoroll

import dev.cinematic.p0.CaptureChromeTone
import dev.cinematic.p0.MessageAction
import dev.cinematic.p0.MessageSlot
import dev.cinematic.p0.face.FaceAnalysisBindingKey
import dev.cinematic.p0.face.FaceAnalysisResult
import dev.cinematic.p0.face.FaceAnalysisStatus
import dev.cinematic.p0.face.FaceModelInstallPhase
import dev.cinematic.p0.face.FaceModelInstallState
import dev.cinematic.p0.face.NormalizedFaceBox
import dev.cinematic.p0.jpegrender.original.Original24PreflightGeometry
import dev.cinematic.p0.rawcapture.OriginalFingerprint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DevelopFaceModelInstallTest {
    private val geometry = Original24PreflightGeometry(120, 100, 80, 50, 1, 80, 50)
    private val key = FaceAnalysisBindingKey(OriginalFingerprint(100, "a".repeat(64)), geometry, "FULL")
    private val notReady = FaceAnalysisResult.notReady(key)
    private fun state(phase: FaceModelInstallPhase, progress: Float? = null) = FaceModelInstallState(phase, progress)
    private fun message(faces: FaceAnalysisResult?, install: FaceModelInstallState,
        requestEnabled: Boolean = true, redetectEnabled: Boolean = true) =
        developFaceModelInstallMessage(faces, install, requestEnabled, redetectEnabled)

    @Test fun onlyNotReadyPhotosShowTheModelGuidance() {
        val others = listOf(null,
            FaceAnalysisResult(FaceAnalysisStatus.VERIFIED_FACES, key, listOf(NormalizedFaceBox(.1f, .1f, .3f, .3f))),
            FaceAnalysisResult(FaceAnalysisStatus.VERIFIED_NONE, key, emptyList()),
            FaceAnalysisResult.failed(key), FaceAnalysisResult.notRun(key), FaceAnalysisResult.cancelled(key))
        for (faces in others) for (phase in FaceModelInstallPhase.entries)
            assertNull("${faces?.status} / $phase", message(faces, state(phase)))
    }

    @Test fun notRequestedOffersTheExplicitModelRequest() {
        val shown = checkNotNull(message(notReady, state(FaceModelInstallPhase.NOT_REQUESTED)))
        assertTrue(shown.isValid())
        assertEquals(MessageSlot.BANNER, shown.slot)
        assertEquals(FaceModelInstallFact, shown.fact)
        assertFalse(shown.inProgress)
        assertEquals(MessageAction.INSTALL_FACE_MODEL, shown.primary?.action)
        assertTrue(checkNotNull(shown.primary).enabled)
        assertTrue("states that saving is blocked", shown.body.contains("保存できません"))
        assertFalse(checkNotNull(message(notReady, state(FaceModelInstallPhase.NOT_REQUESTED),
            requestEnabled = false)?.primary).enabled)
    }

    @Test fun installingShowsProgressWithoutActions() {
        val indeterminate = checkNotNull(message(notReady, state(FaceModelInstallPhase.INSTALLING)))
        assertTrue(indeterminate.isValid())
        assertTrue(indeterminate.inProgress)
        assertNull(indeterminate.progress?.fraction)
        assertNull("a running request cannot be started again", indeterminate.primary)
        val partial = checkNotNull(message(notReady, state(FaceModelInstallPhase.INSTALLING, .4f)))
        assertTrue(partial.isValid())
        assertEquals(.4f, partial.progress?.fraction)
    }

    @Test fun installedOffersTheExplicitRedetectionNotAnAutomaticOne() {
        val shown = checkNotNull(message(notReady, state(FaceModelInstallPhase.INSTALLED)))
        assertTrue(shown.isValid())
        assertEquals(MessageAction.REDETECT_FACES, shown.primary?.action)
        assertTrue(checkNotNull(shown.primary).enabled)
        assertFalse(checkNotNull(message(notReady, state(FaceModelInstallPhase.INSTALLED),
            redetectEnabled = false)?.primary).enabled)
    }

    @Test fun failedIsAFailureBannerWithRetryRequest() {
        val shown = checkNotNull(message(notReady, state(FaceModelInstallPhase.FAILED)))
        assertTrue(shown.isValid())
        assertEquals(CaptureChromeTone.FAILURE, shown.tone)
        assertEquals(MessageSlot.BANNER, shown.slot)
        assertEquals(MessageAction.INSTALL_FACE_MODEL, shown.primary?.action)
    }

    @Test fun guidanceJoinsTheScreenBannerAndYieldsToSaveFailures() {
        val guidance = checkNotNull(message(notReady, state(FaceModelInstallPhase.NOT_REQUESTED)))
        val shown = developMessages(DevelopMessageState(PhotoRollPhase.DISPLAYED, PhotoRollSavePhase.READY), listOf(guidance))
        assertEquals(FaceModelInstallFact, shown.banner?.fact)
        val uncertain = developMessages(DevelopMessageState(PhotoRollPhase.DISPLAYED, PhotoRollSavePhase.UNCONFIRMED),
            listOf(guidance))
        assertEquals("save.uncertain", uncertain.banner?.fact)
        val redetecting = developMessages(DevelopMessageState(PhotoRollPhase.DISPLAYED, PhotoRollSavePhase.READY,
            faceRedetecting = true), listOf(checkNotNull(message(notReady, state(FaceModelInstallPhase.INSTALLED)))))
        assertEquals("the running re-detection keeps its cancel", "faces.redetecting", redetecting.banner?.fact)
    }
}
