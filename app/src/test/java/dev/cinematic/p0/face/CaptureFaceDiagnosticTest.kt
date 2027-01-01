package dev.cinematic.p0.face

import dev.cinematic.p0.AeRectangle
import dev.cinematic.p0.DetectedFace
import dev.cinematic.p0.face.CaptureFaceAnalysis.Rejection
import dev.cinematic.p0.jpegrender.original.Original24PreflightGeometry
import dev.cinematic.p0.rawcapture.OriginalFingerprint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CaptureFaceDiagnosticTest {
    private val original = OriginalFingerprint(100, "a".repeat(64))
    private val area = AeRectangle(12, 16, 112, 96)
    private val geometry = Original24PreflightGeometry(120, 100, 80, 50, 1, 80, 50, 16, 26, area)
    private val key = FaceAnalysisBindingKey(original, geometry.copy(activeArea = null), "FULL")
    private val record = CaptureFaceRecord(
        original, CaptureFaceSource.STILL_CAPTURE,
        listOf(DetectedFace(AeRectangle(20, 20, 40, 30), null)), area, null, 1, 10, 10,
    )

    @Test fun onlyDiagnosticAcceptsBothOnModes() {
        val expected = CaptureFaceAnalysis.resolve(key, geometry) { record.copy(distortionMode = 0) }
        for (mode in 1..2) {
            val on = record.copy(distortionMode = mode)
            assertNull(CaptureFaceAnalysis.resolve(key, geometry) { on })
            val result = CaptureFaceAnalysis.diagnosticResolve(key, geometry) { on }
            assertNull(result.rejection)
            assertEquals(on, result.record)
            assertEquals(listOf(NormalizedFaceBox(.2f, .2f, .45f, .4f)), result.mapped)
            assertEquals(expected, result.accepted)
        }
    }

    @Test fun keepsMappedBoxesEvenWhenPolicyRejectsThem() {
        val outside = record.copy(faces = listOf(DetectedFace(AeRectangle(90, 20, 95, 30), null)))
        val result = CaptureFaceAnalysis.diagnosticResolve(key, geometry) { outside }
        assertEquals(1, result.mapped.size)
        assertEquals(0, result.accepted?.boxes?.size)
        assertEquals(Rejection.NONE_ACCEPTED, result.rejection)
        assertNull(CaptureFaceAnalysis.resolve(key, geometry) { outside.copy(distortionMode = 0) })
    }

    @Test fun remainingGatesAreDistinct() {
        fun reason(candidate: CaptureFaceRecord?, g: Original24PreflightGeometry = geometry) =
            CaptureFaceAnalysis.diagnosticResolve(key, g) { candidate }.rejection
        assertEquals(Rejection.NO_RECORD, reason(null))
        assertEquals(Rejection.NO_ACTIVE_AREA, reason(record, geometry.copy(activeArea = null)))
        assertEquals(Rejection.FULL_RASTER, reason(record, geometry.copy(activeArea = AeRectangle(0, 0, 120, 100))))
        assertEquals(Rejection.BASIS_MISMATCH, reason(record.copy(basis = null)))
        assertEquals(Rejection.NOT_STILL_CAPTURE, reason(record.copy(source = CaptureFaceSource.PREVIEW_FALLBACK)))
        assertEquals(Rejection.FINGERPRINT_MISMATCH, reason(record.copy(original = original.copy(bytes = 101))))
        assertEquals(Rejection.FINGERPRINT_MISMATCH,
            CaptureFaceAnalysis.diagnosticResolve(key, geometry) { throw CaptureFingerprintMismatch() }.rejection)
    }
}
