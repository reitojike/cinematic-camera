package dev.cinematic.p0.photoroll

import dev.cinematic.p0.CaptureChromeTone
import dev.cinematic.p0.MessageAction
import dev.cinematic.p0.MessageSlot
import dev.cinematic.p0.face.CaptureFaceAnalysis
import dev.cinematic.p0.face.FaceAnalysisBindingKey
import dev.cinematic.p0.face.FaceAnalysisResult
import dev.cinematic.p0.face.FaceAnalysisStatus
import dev.cinematic.p0.face.FaceAnalysisStore
import dev.cinematic.p0.face.NormalizedFaceBox
import dev.cinematic.p0.jpegrender.original.Original24PreflightGeometry
import dev.cinematic.p0.photoedit.saveFaceAnalysisOn
import dev.cinematic.p0.rawcapture.AtomicJournalStorage
import dev.cinematic.p0.rawcapture.OriginalFingerprint
import dev.cinematic.p0.rawcapture.OriginalGrant
import dev.cinematic.p0.rawcapture.SharedOriginalReference
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test

class DevelopFaceFramesTest {
    private val geometry = Original24PreflightGeometry(120, 100, 80, 50, 1, 80, 50)
    private val key = FaceAnalysisBindingKey(OriginalFingerprint(100, "a".repeat(64)), geometry, "FULL")
    private val box = NormalizedFaceBox(.25f, .5f, .5f, 1f)
    private fun faces(vararg boxes: NormalizedFaceBox, detectorId: String = key.detectorId) =
        FaceAnalysisResult(FaceAnalysisStatus.VERIFIED_FACES, key.copy(detectorId = detectorId), boxes.toList())
    private val none = FaceAnalysisResult(FaceAnalysisStatus.VERIFIED_NONE, key, emptyList())
    private val failed = FaceAnalysisResult.failed(key)

    /** Inverse of present.frag: uv = (p - (surface - fitted) / 2) / fitted, rotation 0. */
    private fun presentUv(x: Float, y: Float, imageW: Float, imageH: Float, surfaceW: Float, visibleH: Float): Pair<Float, Float> {
        val scale = minOf(surfaceW / imageW, visibleH / imageH)
        val fw = imageW * scale; val fh = imageH * scale
        return (x - (surfaceW - fw) * .5f) / fw to (y - (visibleH - fh) * .5f) / fh
    }

    @Test fun landscapeImageInPortraitRegionIsLetterboxedLikePresentShader() {
        // 1000x500 image in a 1080x1600 visible region: width-limited, fitted 1080x540, top 530.
        val mapped = DevelopFaceFrameMapping.boxes(DevelopFaceFrames(listOf(box), 1000, 500), 1080f, 1600f).single()
        assertEquals(270f, mapped.left, 1e-3f)
        assertEquals(530f + 270f, mapped.top, 1e-3f)
        assertEquals(540f, mapped.right, 1e-3f)
        assertEquals(530f + 540f, mapped.bottom, 1e-3f)
        val (u0, v0) = presentUv(mapped.left, mapped.top, 1000f, 500f, 1080f, 1600f)
        val (u1, v1) = presentUv(mapped.right, mapped.bottom, 1000f, 500f, 1080f, 1600f)
        assertEquals(box.u0, u0, 1e-5f); assertEquals(box.v0, v0, 1e-5f)
        assertEquals(box.u1, u1, 1e-5f); assertEquals(box.v1, v1, 1e-5f)
    }

    @Test fun portraitImageInShortRegionIsPillarboxed() {
        // 600x800 image in a 1080x1200 visible region: height-limited, fitted 900x1200, left 90.
        val mapped = DevelopFaceFrameMapping.boxes(DevelopFaceFrames(listOf(box), 600, 800), 1080f, 1200f).single()
        assertEquals(90f + 225f, mapped.left, 1e-3f)
        assertEquals(600f, mapped.top, 1e-3f)
        assertEquals(90f + 450f, mapped.right, 1e-3f)
        assertEquals(1200f, mapped.bottom, 1e-3f)
        assertTrue(mapped.selected)
    }

    @Test fun framesOutsideTheImageAreClippedToTheFittedImageOrDropped() {
        val frames = DevelopFaceFrames(listOf(NormalizedFaceBox(-.5f, -.5f, .5f, .5f), NormalizedFaceBox(1.2f, .1f, 1.5f, .2f)), 1000, 500)
        val mapped = DevelopFaceFrameMapping.boxes(frames, 1000f, 1000f)
        assertEquals(1, mapped.size)
        assertEquals(0f, mapped[0].left, 1e-3f)
        assertEquals(250f, mapped[0].top, 1e-3f)
        assertEquals(500f, mapped[0].right, 1e-3f)
        assertEquals(500f, mapped[0].bottom, 1e-3f)
    }

    @Test fun magnifiedFramesFollowThePresentShaderAndAreCutAtTheVisibleRegion() {
        val frames = DevelopFaceFrames(listOf(box), 1000, 500)
        val image = androidx.compose.ui.unit.IntSize(1000, 500)
        val viewport = androidx.compose.ui.geometry.Size(1080f, 1600f)
        // Magnify 2x about the face centre so the box stays in view, then pan a little.
        val zoom = DevelopPreviewZoom.Identity.transform(androidx.compose.ui.geometry.Offset(405f, 530f + 405f),
            androidx.compose.ui.geometry.Offset(-40f, 25f), 2f, viewport, image)
        assertTrue(zoom.zoomed)
        val mapped = DevelopFaceFrameMapping.boxes(frames, 1080f, 1600f, zoom).single()
        // Inverse of present.frag with the view: uv = (p - (surface - fitted × s) / 2 - pan) / (fitted × s).
        val fw = 1080f * zoom.scale; val fh = 540f * zoom.scale
        fun uv(x: Float, y: Float) = (x - (1080f - fw) * .5f - zoom.panX) / fw to (y - (1600f - fh) * .5f - zoom.panY) / fh
        val (u0, v0) = uv(mapped.left, mapped.top)
        val (u1, v1) = uv(mapped.right, mapped.bottom)
        assertEquals(box.u0, u0, 1e-5f); assertEquals(box.v0, v0, 1e-5f)
        assertEquals(box.u1, u1, 1e-5f); assertEquals(box.v1, v1, 1e-5f)
        assertEquals(mapped.right - mapped.left, 2f * 270f, 1e-2f)

        // Panned so the face is partly left of the region: cut at x = 0; wholly outside: dropped.
        // 4x: image 4320 wide, left = -1620 + pan; the box spans pan - 540 .. pan + 540.
        val partly = DevelopPreviewZoom(4f, 300f, 0f).clamped(viewport, image)
        assertEquals(300f, partly.panX, 0f)
        val cut = DevelopFaceFrameMapping.boxes(frames, 1080f, 1600f, partly).single()
        assertEquals(0f, cut.left, 1e-3f)
        assertEquals(840f, cut.right, 1e-2f)
        assertTrue(cut.top >= 0f && cut.bottom <= 1600f)
        val away = DevelopPreviewZoom(4f, -1e5f, 0f).clamped(viewport, image)
        assertTrue("box at u 0.25–0.5 is outside when the right edge is shown",
            DevelopFaceFrameMapping.boxes(frames, 1080f, 1600f, away).isEmpty())
        // Identity is exactly the previous Fit mapping.
        assertEquals(DevelopFaceFrameMapping.boxes(frames, 1080f, 1600f),
            DevelopFaceFrameMapping.boxes(frames, 1080f, 1600f, DevelopPreviewZoom.Identity))
    }

    @Test fun invalidSizesProduceNoFrames() {
        val frames = DevelopFaceFrames(listOf(box), 1000, 500)
        assertTrue(DevelopFaceFrameMapping.boxes(frames, 0f, 100f).isEmpty())
        assertTrue(DevelopFaceFrameMapping.boxes(frames, 100f, 0f).isEmpty())
        assertTrue(DevelopFaceFrameMapping.boxes(frames, Float.NaN, 100f).isEmpty())
        assertTrue(DevelopFaceFrameMapping.boxes(frames.copy(imageWidth = 0), 100f, 100f).isEmpty())
    }

    @Test fun framesFollowTheFaceFocusSettingAndOnlyVerifiedFaces() {
        assertNotNull(developFaceFrames(true, faces(box), 1000, 500))
        assertNull(developFaceFrames(false, faces(box), 1000, 500))
        assertNull(developFaceFrames(true, none, 1000, 500))
        assertNull(developFaceFrames(true, failed, 1000, 500))
        assertNull(developFaceFrames(true, null, 1000, 500))
        // Adopted capture-time faces are shown the same way.
        assertNotNull(developFaceFrames(true, faces(box, detectorId = CaptureFaceAnalysis.DETECTOR_ID), 1000, 500))
    }

    @Test fun redetectIsOfferedOnlyWithTheSettingOnAndForMlKitFaces() {
        val control = checkNotNull(developFaceRedetectControl(true, faces(box), enabled = true))
        assertEquals(MessageAction.REDETECT_FACES, control.action)
        assertEquals("顔を検出し直す", control.label)
        assertTrue(control.enabled)
        assertFalse(checkNotNull(developFaceRedetectControl(true, faces(box), enabled = false)).enabled)
        // Failed or face-less ML Kit results can be re-run.
        assertNotNull(developFaceRedetectControl(true, failed, enabled = true))
        assertNotNull(developFaceRedetectControl(true, none, enabled = true))
        assertNull(developFaceRedetectControl(false, faces(box), enabled = true))
        assertNull(developFaceRedetectControl(true, null, enabled = true))
        assertNull(developFaceRedetectControl(true, faces(box, detectorId = CaptureFaceAnalysis.DETECTOR_ID), enabled = true))
    }

    @Test fun cancelledRedetectNeverReplacesFramesEvenIfItsResultArrivesLater() {
        val initial = DevelopFaceRedetection(faces(box))
        val running = checkNotNull(initial.begin())
        val run = checkNotNull(running.running)
        assertNull("only one run at a time", running.begin())
        val cancelled = running.cancel()
        assertNull(cancelled.running)
        assertEquals(initial.faces, cancelled.faces)
        // The detector finished anyway: the late verified result is discarded.
        assertNull(cancelled.finish(run, faces(NormalizedFaceBox(.1f, .1f, .2f, .2f)), cancelled = false))
        assertEquals(initial.faces, cancelled.faces)
        assertEquals(FaceRedetectOutcome.CANCELLED, developFaceRedetectOutcomeOf(running, run, null, cancelled = true))
    }

    @Test fun supersededRunIsDiscardedAndTheNewRunReplaces() {
        val first = checkNotNull(DevelopFaceRedetection(faces(box)).begin())
        val firstRun = checkNotNull(first.running)
        val second = checkNotNull(first.cancel().begin())
        val secondRun = checkNotNull(second.running)
        assertNotEquals(firstRun, secondRun)
        assertNull(second.finish(firstRun, none, cancelled = false))
        val replacement = faces(NormalizedFaceBox(.1f, .1f, .2f, .2f))
        val (done, outcome) = checkNotNull(second.finish(secondRun, replacement, cancelled = false))
        assertEquals(FaceRedetectOutcome.REPLACED_FACES, outcome)
        assertEquals(replacement, done.faces)
        assertNull(done.running)
    }

    @Test fun failedOrCancelledResultsKeepThePreviousFrames() {
        val initial = DevelopFaceRedetection(faces(box))
        for ((result, expected) in listOf(
            FaceAnalysisResult.failed(key) to FaceRedetectOutcome.FAILED,
            FaceAnalysisResult.notReady(key) to FaceRedetectOutcome.FAILED,
            null to FaceRedetectOutcome.FAILED,
            FaceAnalysisResult.cancelled(key) to FaceRedetectOutcome.CANCELLED,
        )) {
            val running = checkNotNull(initial.begin())
            val (done, outcome) = checkNotNull(running.finish(checkNotNull(running.running), result, cancelled = false))
            assertEquals(expected, outcome)
            assertEquals(initial.faces, done.faces)
            assertNull(done.running)
        }
        val running = checkNotNull(initial.begin())
        val (done, outcome) = checkNotNull(running.finish(checkNotNull(running.running), none, cancelled = false))
        assertEquals(FaceRedetectOutcome.REPLACED_NONE, outcome)
        assertNull("no faces: frames disappear", developFaceFrames(true, done.faces, 1000, 500))
    }

    @Test fun noticesUseTheExistingOperationNoticeTones() {
        for (outcome in FaceRedetectOutcome.entries) {
            val (text, tone) = developFaceRedetectNotice(outcome)
            val message = developOperationNotice(text, tone)
            assertTrue(message.isValid())
            assertEquals(if (outcome == FaceRedetectOutcome.FAILED) MessageSlot.BANNER else MessageSlot.TOAST, message.slot)
        }
        assertEquals(CaptureChromeTone.FAILURE, developFaceRedetectNotice(FaceRedetectOutcome.FAILED).second)
    }

    @Test fun runningRedetectShowsProgressBannerWithCancel() {
        val messages = developMessages(DevelopMessageState(PhotoRollPhase.DISPLAYED, PhotoRollSavePhase.READY, faceRedetecting = true))
        val banner = checkNotNull(messages.banner)
        assertEquals("faces.redetecting", banner.fact)
        assertTrue(banner.inProgress)
        assertEquals(MessageAction.CANCEL_FACE_REDETECT, banner.primary?.action)
        assertTrue(checkNotNull(banner.primary).enabled)
        assertNull(developMessages(DevelopMessageState(PhotoRollPhase.DISPLAYED, PhotoRollSavePhase.READY)).banner)
    }

    @Test fun runningRedetectBlocksStartingAnyRenderingSaveUntilItEnds() {
        val idle = DevelopFaceRedetection(faces(NormalizedFaceBox(.1f, .1f, .2f, .2f)))
        val running = checkNotNull(idle.begin())
        val rendering = listOf(PhotoRollSavePhase.READY, PhotoRollSavePhase.UNCONFIRMED,
            PhotoRollSavePhase.GPU_FAILED, PhotoRollSavePhase.CANCELLED)
        for (phase in rendering) {
            assertTrue("$phase: no save starts while re-detecting",
                gpuSaveBlockedByFaceRedetect(running.running != null, phase))
            assertFalse("$phase: idle saves as before", gpuSaveBlockedByFaceRedetect(idle.running != null, phase))
            assertFalse("$phase: cancel re-enables save",
                gpuSaveBlockedByFaceRedetect(running.cancel().running != null, phase))
            val (done, _) = checkNotNull(running.finish(checkNotNull(running.running),
                faces(NormalizedFaceBox(.3f, .3f, .5f, .5f)), cancelled = false))
            assertFalse("$phase: completion re-enables save", gpuSaveBlockedByFaceRedetect(done.running != null, phase))
        }
        assertFalse("opening a published JPEG renders nothing",
            gpuSaveBlockedByFaceRedetect(true, PhotoRollSavePhase.PUBLISHED))
    }

    private class MemoryStorage : AtomicJournalStorage {
        var bytes: ByteArray? = null
        override fun read(maxBytes: Int): ByteArray? = bytes?.copyOf()
        override fun replace(contents: ByteArray) { bytes = contents.copyOf() }
    }

    private val source = SharedOriginalReference("content://media/external/images/media/7", key.originalFingerprint, OriginalGrant.APP_OWNED)

    /** The persistence queue is busy with earlier recipe IO while the re-detected result waits to be written. */
    private fun <T> withBusyQueue(body: (java.util.concurrent.Executor, release: () -> Unit) -> T): T {
        val executor = Executors.newSingleThreadExecutor()
        val gate = CountDownLatch(1)
        val busy = CountDownLatch(1)
        executor.execute { busy.countDown(); gate.await() }
        assertTrue(busy.await(5, TimeUnit.SECONDS))
        try { return body(executor) { gate.countDown() } } finally { gate.countDown(); executor.shutdown() }
    }

    @Test fun cancelWhileWaitingForPersistenceKeepsTheStoredResult() {
        val storage = MemoryStorage()
        val store = FaceAnalysisStore(source, storage)
        val previous = faces(box)
        store.save(previous)
        val signalled = AtomicInteger()
        val commit = FaceRedetectCommit(onCancel = { signalled.incrementAndGet() })
        val replacement = faces(NormalizedFaceBox(.1f, .1f, .2f, .2f))
        val written = withBusyQueue { executor, release ->
            // Detection finished; the write is queued, then the user cancels before it runs.
            val pending = saveFaceAnalysisOn(executor, { store }, replacement, commit::claimWrite)
            assertTrue("cancel wins before the write", commit.cancel())
            assertEquals(1, signalled.get())
            release()
            pending.get(5, TimeUnit.SECONDS)
        }
        assertFalse(written)
        assertEquals("the cancelled result is never stored", previous, store.read(previous.bindingKey))
        assertTrue("cancel stays idempotent", commit.cancel())
        assertEquals(1, signalled.get())
    }

    @Test fun cancelAfterTheReplacementWasWrittenDoesNotClaimThePreviousFrames() {
        val store = FaceAnalysisStore(source, MemoryStorage())
        store.save(faces(box))
        val commit = FaceRedetectCommit()
        val replacement = faces(NormalizedFaceBox(.1f, .1f, .2f, .2f))
        val executor = Executors.newSingleThreadExecutor()
        try {
            assertTrue(saveFaceAnalysisOn(executor, { store }, replacement, commit::claimWrite).get(5, TimeUnit.SECONDS))
        } finally { executor.shutdown() }
        // Too late to cancel: the screen must report the replacement, not "kept the previous frames".
        assertFalse(commit.cancel())
        assertEquals(replacement, store.read(replacement.bindingKey))
    }

    @Test fun cancelAndWriteClaimAreDecidedOnce() {
        val cancelledFirst = FaceRedetectCommit()
        assertTrue(cancelledFirst.cancel())
        assertFalse(cancelledFirst.claimWrite())
        val committedFirst = FaceRedetectCommit()
        assertTrue(committedFirst.claimWrite())
        assertFalse(committedFirst.claimWrite())
        assertFalse(committedFirst.cancel())
    }

    private fun developFaceRedetectOutcomeOf(state: DevelopFaceRedetection, run: Long, result: FaceAnalysisResult?, cancelled: Boolean) =
        checkNotNull(state.finish(run, result, cancelled)).second
}
