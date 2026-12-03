package dev.cinematic.p0.face

import dev.cinematic.p0.jpegrender.JpegControls
import dev.cinematic.p0.jpegrender.original.Original24PreflightGeometry
import dev.cinematic.p0.jpegrender.original.PreviewRasterMode
import dev.cinematic.p0.raw.DetectedFaceMasks
import dev.cinematic.p0.raw.FloatPlane
import dev.cinematic.p0.raw.LinearSrgbImage
import dev.cinematic.p0.rawcapture.OriginalFingerprint
import dev.cinematic.p0.rawcapture.RenderRecipeSnapshot
import dev.cinematic.p0.rawcapture.RenderedExposureState
import dev.cinematic.p0.rawcapture.RenderedFaceState
import java.io.IOException
import java.util.concurrent.CancellationException
import org.junit.Assert.*
import org.junit.Test

class FaceAnalysisContractTest {
    private val fingerprint = OriginalFingerprint(24_000_000L, "a".repeat(64))
    private val geometry = Original24PreflightGeometry(6000, 4000, 6000, 4000, 1, 6000, 4000, 0, 0)
    private val key = FaceAnalysisBindingKey(
        originalFingerprint = fingerprint,
        geometry = geometry,
        rasterScope = PreviewRasterMode.FULL.scope,
    )

    @Test fun unverifiedFailedAndNotReadyNeverMapToVerifiedNoneAndFailJpegControlsValidation() {
        assertEquals(RenderedFaceState.VERIFIED_FACES, FaceAnalysisStatus.VERIFIED_FACES.toRenderedFaceState())
        assertEquals(RenderedFaceState.VERIFIED_NONE, FaceAnalysisStatus.VERIFIED_NONE.toRenderedFaceState())
        assertEquals(RenderedFaceState.NOT_RUN, FaceAnalysisStatus.NOT_READY.toRenderedFaceState())
        assertEquals(RenderedFaceState.FAILED, FaceAnalysisStatus.FAILED.toRenderedFaceState())
        assertEquals(RenderedFaceState.NOT_RUN, FaceAnalysisStatus.CANCELLED.toRenderedFaceState())
        assertEquals(RenderedFaceState.NOT_RUN, FaceAnalysisStatus.NOT_RUN.toRenderedFaceState())

        val policy = RenderRecipeSnapshot("test-policy-v1", "strict")
        val image = LinearSrgbImage(32, 24, FloatArray(32 * 24 * 3) { 0.2f })
        val roi = FloatPlane(32, 24, FloatArray(32 * 24))

        // NOT_RUN / NOT_READY / FAILED / CANCELLED all yield an all-zero mask but MUST be rejected by JpegControls.validate.
        for (result in listOf(
            FaceAnalysisResult.notRun(key),
            FaceAnalysisResult.notReady(key),
            FaceAnalysisResult.failed(key),
            FaceAnalysisResult.cancelled(key),
        )) {
            assertNotEquals(RenderedFaceState.VERIFIED_NONE, result.renderedFaceState)
            val mask = result.toFaceMask(32, 24)
            assertTrue(mask.copyWeights().all { it == 0f })
            val controls = JpegControls(policy, 0.0, roi, mask, result.renderedFaceState, RenderedExposureState.SUPPORTED)
            assertThrows(IOException::class.java) { controls.validate(image, policy) }
        }

        // VERIFIED_NONE passes JpegControls.validate with all-zero mask.
        val verifiedNone = FaceAnalysisResult(FaceAnalysisStatus.VERIFIED_NONE, key, emptyList())
        val noneMask = verifiedNone.toFaceMask(32, 24)
        assertTrue(noneMask.copyWeights().all { it == 0f })
        JpegControls(policy, 0.0, roi, noneMask, verifiedNone.renderedFaceState, RenderedExposureState.SUPPORTED)
            .validate(image, policy)

        // VERIFIED_FACES passes JpegControls.validate with aligned protection mask (>0.5 pixel).
        val verifiedFaces = FaceAnalysisResult(
            FaceAnalysisStatus.VERIFIED_FACES,
            key,
            listOf(NormalizedFaceBox(0.25f, 0.25f, 0.75f, 0.75f)),
        )
        val faceMask = verifiedFaces.toFaceMask(32, 24)
        assertTrue(faceMask.copyWeights().any { it > 0.5f })
        JpegControls(policy, 0.0, roi, faceMask, verifiedFaces.renderedFaceState, RenderedExposureState.SUPPORTED)
            .validate(image, policy)
    }

    @Test fun bindingKeyMismatchDiscardsResultAndFallsBackToNotRun() {
        val verified = FaceAnalysisResult(
            FaceAnalysisStatus.VERIFIED_FACES,
            key,
            listOf(NormalizedFaceBox(0.2f, 0.2f, 0.5f, 0.6f)),
        )
        assertSame(verified, verified.resolveFor(key))

        val mismatchedKeys = listOf(
            key.copy(originalFingerprint = fingerprint.copy(bytes = 24_000_001L)),
            key.copy(originalFingerprint = fingerprint.copy(sha256 = "b".repeat(64))),
            key.copy(geometry = Original24PreflightGeometry(6000, 4000, 6000, 4000, 6, 4000, 6000, 0, 0)),
            key.copy(geometry = Original24PreflightGeometry(6000, 4000, 5900, 3900, 1, 5900, 3900, 10, 10)),
            key.copy(rasterScope = PreviewRasterMode.HALF_CANDIDATE.scope),
            key.copy(detectorInputVersion = "box-l2048-v2"),
            key.copy(detectorId = FaceDetectorConfig(FaceDetectorPerformanceMode.ACCURATE, 0.1f).detectorId),
            key.copy(detectorId = FaceDetectorConfig(FaceDetectorPerformanceMode.FAST, 0.05f).detectorId),
            key.copy(acceptancePolicyVersion = "face-acceptance-v2"),
        )
        for (otherKey in mismatchedKeys) {
            val resolved = verified.resolveFor(otherKey)
            assertEquals(FaceAnalysisStatus.NOT_RUN, resolved.status)
            assertEquals(RenderedFaceState.NOT_RUN, resolved.renderedFaceState)
            assertTrue(resolved.boxes.isEmpty())
            assertEquals(otherKey, resolved.bindingKey)
        }

        // CANCELLED is also never reused even when binding key matches.
        val cancelled = FaceAnalysisResult.cancelled(key)
        assertEquals(FaceAnalysisStatus.NOT_RUN, cancelled.resolveFor(key).status)
    }

    @Test fun toFaceMaskMatchesDetectedFaceMasksFromBoxesExactlyIncludingTopSixAndOutOfFrame() {
        val boxes = listOf(
            NormalizedFaceBox(-0.05f, 0.10f, 0.20f, 0.45f), // partially outside left edge
            NormalizedFaceBox(0.25f, 0.15f, 0.55f, 0.55f),
            NormalizedFaceBox(0.60f, 0.20f, 0.85f, 0.60f),
            NormalizedFaceBox(0.10f, 0.60f, 0.28f, 0.90f),
            NormalizedFaceBox(0.35f, 0.62f, 0.50f, 0.88f),
            NormalizedFaceBox(0.55f, 0.65f, 0.72f, 0.92f),
            NormalizedFaceBox(0.80f, 0.80f, 0.86f, 0.86f), // 7th smallest box, dropped by MAX_MASKED=6
        )
        val result = FaceAnalysisResult(FaceAnalysisStatus.VERIFIED_FACES, key, boxes)
        val width = 128
        val height = 96
        val directBoxes = FaceCoordinateMapping.toDetectedFaceBoxes(boxes, width, height)
        val expected = DetectedFaceMasks.fromBoxes(width, height, directBoxes)
        val actual = result.toFaceMask(width, height)
        assertArrayEquals(expected.copyWeights(), actual.copyWeights(), 0f)

        // Cooperative cancellation still works through fromBoxes.
        assertThrows(CancellationException::class.java) {
            result.toFaceMask(width, height) { true }
        }
    }

    @Test fun acceptancePolicyRecordsRejectedCountsAndMarksAllRejectedAsVerifiedNone() {
        val outsideOnly = listOf(
            NormalizedFaceBox(-0.5f, 0.1f, -0.01f, 0.4f),
            NormalizedFaceBox(1.01f, 0.1f, 1.3f, 0.4f),
        )
        val result = FaceAcceptancePolicy.toVerifiedResult(outsideOnly, key)
        assertEquals(FaceAnalysisStatus.VERIFIED_NONE, result.status)
        assertEquals(RenderedFaceState.VERIFIED_NONE, result.renderedFaceState)
        assertTrue(result.boxes.isEmpty())
        assertEquals(2, result.rawDetectedCount)
        assertEquals(2, result.rejectedCount)
    }

    @Test fun detectorConfigIdentifierFormatMatchesEvaluationConvention() {
        assertEquals("mlkit-play-17.1.0-FAST-min0.1-no-tracking", FaceDetectorConfig.DEFAULT.detectorId)
        assertEquals(
            "mlkit-play-17.1.0-ACCURATE-min0.05-no-tracking",
            FaceDetectorConfig(FaceDetectorPerformanceMode.ACCURATE, 0.05f).detectorId,
        )
    }
}
