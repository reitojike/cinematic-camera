package dev.cinematic.p0.photoroll

import dev.cinematic.p0.rawcapture.ManualOriginal24SavePhase
import dev.cinematic.p0.rawcapture.ManualOriginal24SaveState
import org.junit.Assert.assertEquals
import org.junit.Test

class ManualDevelopJpegSaveOwnerTest {
    @Test fun confirmedCancellationStaysVisibleAndAllowsEditingAfterForegroundWorkStops() {
        val cancelled = ManualOriginal24SaveState(ManualOriginal24SavePhase.CANCELLED)
        assertEquals(PhotoRollSavePhase.CANCELLED, manualSaveSnapshot(cancelled).phase)
        assertEquals(true, canBeginStrengthEdit(PhotoRollPreviewMode.MANUAL_DEVELOP,
            foreground = true, savePending = false, savePhase = PhotoRollSavePhase.CANCELLED))
        for (local in listOf(null, PhotoRollSaveSnapshot(PhotoRollSavePhase.UNCONFIRMED))) {
            val result = manualSaveVisibleSnapshot(cancelled, local)
            assertEquals(PhotoRollSavePhase.CANCELLED, result.phase)
            assertEquals(null, result.uri)
            assertEquals(null, result.gpuFailure)
        }
    }

    @Test fun gpuFailureReasonAndCountStayVisibleWithoutPretendingPublication() {
        val failure = dev.cinematic.p0.rawcapture.GpuSaveFailure(
            dev.cinematic.p0.rawcapture.GpuSaveFailureReason.CONTEXT_LOST, 2)
        for (phase in listOf(ManualOriginal24SavePhase.GPU_FAILED, ManualOriginal24SavePhase.HOLD,
            ManualOriginal24SavePhase.UNCONFIRMED)) {
            val result = manualSaveSnapshot(ManualOriginal24SaveState(phase, gpuFailure = failure))
            assertEquals(failure, result.gpuFailure)
            assertEquals(null, result.uri)
        }
        val result = manualSaveVisibleSnapshot(
            ManualOriginal24SaveState(ManualOriginal24SavePhase.GPU_FAILED, gpuFailure = failure),
            PhotoRollSaveSnapshot(PhotoRollSavePhase.UNCONFIRMED))
        assertEquals(PhotoRollSavePhase.GPU_FAILED, result.phase)
        assertEquals(failure, result.gpuFailure)
    }

    @Test fun onlyPublicationWithAUriCanBePresentedAsSaved() {
        val published = manualSaveSnapshot(ManualOriginal24SaveState(ManualOriginal24SavePhase.PUBLISHED,
            "content://media/external/images/media/1"))
        assertEquals(PhotoRollSavePhase.PUBLISHED, published.phase)
        assertEquals("content://media/external/images/media/1", published.uri)
        assertEquals(PhotoRollSavePhase.HOLD,
            manualSaveSnapshot(ManualOriginal24SaveState(ManualOriginal24SavePhase.PUBLISHED)).phase)
    }

    @Test fun uncertainAndHeldCoreStatesNeverBecomePublicationReceipts() {
        assertEquals(PhotoRollSavePhase.UNCONFIRMED,
            manualSaveSnapshot(ManualOriginal24SaveState(ManualOriginal24SavePhase.UNCONFIRMED)).phase)
        assertEquals(PhotoRollSavePhase.HOLD,
            manualSaveSnapshot(ManualOriginal24SaveState(ManualOriginal24SavePhase.HOLD)).phase)
        assertEquals(PhotoRollSavePhase.HOLD, manualSaveVisibleSnapshot(
            ManualOriginal24SaveState(ManualOriginal24SavePhase.HOLD),
            PhotoRollSaveSnapshot(PhotoRollSavePhase.UNCONFIRMED)).phase)
    }
}
