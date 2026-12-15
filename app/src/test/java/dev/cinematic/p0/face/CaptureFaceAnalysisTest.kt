package dev.cinematic.p0.face

import dev.cinematic.p0.AeRectangle
import dev.cinematic.p0.DetectedFace
import dev.cinematic.p0.jpegrender.original.Original24PreflightGeometry
import dev.cinematic.p0.rawcapture.JournalEnvelope
import dev.cinematic.p0.rawcapture.OriginalFingerprint
import java.nio.ByteBuffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class CaptureFaceAnalysisTest {
    private val fingerprint = OriginalFingerprint(100, "a".repeat(64))
    private val active = AeRectangle(12, 16, 112, 96)
    private val record = CaptureFaceRecord(
        fingerprint, CaptureFaceSource.STILL_CAPTURE,
        listOf(DetectedFace(AeRectangle(20, 20, 40, 30), null)),
        active, null, 0, 10, 10,
    )

    private fun geometry(orientation: Int = 1) = Original24PreflightGeometry(
        120, 100, 80, 50, orientation,
        if (orientation >= 5) 50 else 80, if (orientation >= 5) 80 else 50,
        16, 26, active,
    )

    private fun key(geometry: Original24PreflightGeometry) =
        FaceAnalysisBindingKey(fingerprint, geometry.copy(activeArea = null), "FULL")

    @Test fun appliesActiveOriginDefaultCropAndAllExifOrientations() {
        val expected = listOf(
            NormalizedFaceBox(.2f, .2f, .45f, .4f),
            NormalizedFaceBox(.55f, .2f, .8f, .4f),
            NormalizedFaceBox(.55f, .6f, .8f, .8f),
            NormalizedFaceBox(.2f, .6f, .45f, .8f),
            NormalizedFaceBox(.2f, .2f, .4f, .45f),
            NormalizedFaceBox(.6f, .2f, .8f, .45f),
            NormalizedFaceBox(.6f, .55f, .8f, .8f),
            NormalizedFaceBox(.2f, .55f, .4f, .8f),
        )
        for (orientation in 1..8) {
            val geometry = geometry(orientation)
            val key = key(geometry)
            val result = requireNotNull(CaptureFaceAnalysis.resolve(key, geometry) {
                assertEquals(fingerprint, it)
                CaptureFaceCodec.decode(CaptureFaceCodec.encode(record))
            })
            assertEquals(expected[orientation - 1], result.boxes.single())
            assertFalse(result.isPersistable)
            assertFalse(result.resolveFor(key).isVerified)
        }
    }

    @Test fun zeroOriginIsVerifiableWhenRawContainsPixelsOutsideTheActiveArea() {
        val area = AeRectangle(0, 0, 100, 80)
        val geometry = geometry().copy(activeArea = area, cropLeft = 4, cropTop = 10)
        val chosen = CaptureFaceAnalysis.resolve(key(geometry), geometry) { record.copy(basis = area) }
        assertEquals(NormalizedFaceBox(.2f, .2f, .45f, .4f), chosen?.boxes?.single())
    }

    @Test fun unavailableOrAmbiguousCaptureAnalysisLeavesMlKitEligible() {
        val geometry = geometry()
        val key = key(geometry)
        val mlKit = FaceAnalysisResult(FaceAnalysisStatus.VERIFIED_NONE, key, emptyList())
        val rejected = listOf(
            null, record.copy(basis = AeRectangle(13, 16, 113, 96)),
            record.copy(basis = null), record.copy(distortionMode = 1),
            record.copy(source = CaptureFaceSource.PREVIEW_FALLBACK),
        )
        for (candidate in rejected) {
            assertEquals(mlKit, CaptureFaceAnalysis.resolve(key, geometry) { candidate } ?: mlKit.resolveFor(key))
        }
        val missingOrigin = AeRectangle(0, 0, 100, 80)
        assertNull(CaptureFaceAnalysis.resolve(key, geometry.copy(rawWidth = 100, rawHeight = 80, activeArea = missingOrigin)) {
            record.copy(basis = missingOrigin)
        })
        assertNull(CaptureFaceAnalysis.resolve(key, geometry.copy(activeArea = null)) { record })
        val encoded = CaptureFaceCodec.encode(record)
        val damaged = encoded.copyOf().also { it[0] = 0 }
        val futurePayload = encoded.copyOf(encoded.size - 32)
        ByteBuffer.wrap(futurePayload).putInt(4, 2)
        for (bytes in listOf(damaged, JournalEnvelope.seal(futurePayload))) {
            val selected = CaptureFaceAnalysis.resolve(key, geometry) { CaptureFaceCodec.decode(bytes) }
            assertEquals(mlKit, selected ?: mlKit.resolveFor(key))
        }
    }
}
