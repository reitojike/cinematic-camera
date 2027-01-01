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

    @Test fun failureNoticeRetainsModelGuidanceAndRecoveryActionForNotReadyPhotos() {
        val (failText, failTone) = developFaceRedetectNotice(FaceRedetectOutcome.FAILED)
        val failNotice = developOperationNotice(failText, failTone)
        assertNull("face focus off offers no info-dialog re-detect control",
            developFaceRedetectControl(faceFocus = false, notReady, enabled = true))

        // After NOT_READY re-detection failure, install state returns to NOT_REQUESTED: keep failure + install action.
        val notRequestedGuidance = checkNotNull(message(notReady, state(FaceModelInstallPhase.NOT_REQUESTED)))
        val notRequestedBanner = checkNotNull(developMessages(
            DevelopMessageState(PhotoRollPhase.DISPLAYED, PhotoRollSavePhase.READY),
            developNoticeWithFaceModelInstall(failNotice, notRequestedGuidance),
        ).banner)
        assertTrue(notRequestedBanner.isValid())
        assertEquals(CaptureChromeTone.FAILURE, notRequestedBanner.tone)
        assertEquals(failText, notRequestedBanner.body)
        assertEquals(notRequestedGuidance.body, notRequestedBanner.note)
        assertEquals(MessageAction.INSTALL_FACE_MODEL, notRequestedBanner.primary?.action)
        assertEquals("モデルを取得", notRequestedBanner.primary?.label)
        assertTrue(checkNotNull(notRequestedBanner.primary).enabled)

        // After exception/FAILED re-detection failure with model already INSTALLED: keep failure + redetect action.
        val installedGuidance = checkNotNull(message(notReady, state(FaceModelInstallPhase.INSTALLED)))
        val installedBanner = checkNotNull(developMessages(
            DevelopMessageState(PhotoRollPhase.DISPLAYED, PhotoRollSavePhase.READY),
            developNoticeWithFaceModelInstall(failNotice, installedGuidance),
        ).banner)
        assertTrue(installedBanner.isValid())
        assertEquals(CaptureChromeTone.FAILURE, installedBanner.tone)
        assertEquals(failText, installedBanner.body)
        assertEquals(installedGuidance.body, installedBanner.note)
        assertEquals(MessageAction.REDETECT_FACES, installedBanner.primary?.action)
        assertEquals("顔を検出し直す", installedBanner.primary?.label)
        assertTrue(checkNotNull(installedBanner.primary).enabled)

        // With FAILED install phase + failure notice: keep failure + retry install action.
        val failedGuidance = checkNotNull(message(notReady, state(FaceModelInstallPhase.FAILED)))
        val failedBanner = checkNotNull(developMessages(
            DevelopMessageState(PhotoRollPhase.DISPLAYED, PhotoRollSavePhase.READY),
            developNoticeWithFaceModelInstall(failNotice, failedGuidance),
        ).banner)
        assertTrue(failedBanner.isValid())
        assertEquals(CaptureChromeTone.FAILURE, failedBanner.tone)
        assertEquals(failText, failedBanner.body)
        assertEquals(failedGuidance.body, failedBanner.note)
        assertEquals(MessageAction.INSTALL_FACE_MODEL, failedBanner.primary?.action)
        assertEquals("再試行", failedBanner.primary?.label)

        // While INSTALLING + failure notice: remain a valid FAILURE banner with progress note and no action.
        val installingGuidance = checkNotNull(message(notReady, state(FaceModelInstallPhase.INSTALLING, .5f)))
        val installingBanner = checkNotNull(developMessages(
            DevelopMessageState(PhotoRollPhase.DISPLAYED, PhotoRollSavePhase.READY),
            developNoticeWithFaceModelInstall(failNotice, installingGuidance),
        ).banner)
        assertTrue(installingBanner.isValid())
        assertEquals(CaptureChromeTone.FAILURE, installingBanner.tone)
        assertEquals(failText, installingBanner.body)
        assertEquals(installingGuidance.body, installingBanner.note)
        assertNull(installingBanner.primary)
        assertFalse(installingBanner.inProgress)
        assertNull(installingBanner.progress)

        // Uncertain save still outranks the merged failure banner.
        val uncertain = developMessages(
            DevelopMessageState(PhotoRollPhase.DISPLAYED, PhotoRollSavePhase.UNCONFIRMED),
            developNoticeWithFaceModelInstall(failNotice, notRequestedGuidance),
        )
        assertEquals("save.uncertain", uncertain.banner?.fact)

        // Non-FAILURE notices and non-NOT_READY photos keep their original messages unchanged.
        val toastNotice = developOperationNotice("顔の検出し直しを取り消しました。枠は前のままです。", CaptureChromeTone.NORMAL)
        assertEquals(listOf(toastNotice, installedGuidance),
            developNoticeWithFaceModelInstall(toastNotice, installedGuidance))
        assertEquals(listOf(failNotice), developNoticeWithFaceModelInstall(failNotice, null))
    }
}
