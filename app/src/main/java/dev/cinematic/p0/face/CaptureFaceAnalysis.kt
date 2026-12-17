package dev.cinematic.p0.face

import android.content.Context
import android.hardware.camera2.CaptureResult
import dev.cinematic.p0.jpegrender.original.Original24PreflightGeometry
import dev.cinematic.p0.rawcapture.OriginalFingerprint
import java.io.IOException
import java.util.concurrent.ExecutionException

internal object CaptureFaceAnalysis {
    const val DETECTOR_ID = "camera2-still-capture-faces-v1"

    fun resolve(
        key: FaceAnalysisBindingKey,
        geometry: Original24PreflightGeometry,
        readRecord: (OriginalFingerprint) -> CaptureFaceRecord?,
    ): FaceAnalysisResult? = evaluate(key, geometry, readRecord, requireOff = true)
        .accepted?.takeIf { it.boxes.isNotEmpty() }

    enum class Rejection {
        NO_ACTIVE_AREA, FULL_RASTER, NO_RECORD, READ_FAILED, FINGERPRINT_MISMATCH,
        NOT_STILL_CAPTURE, DISTORTION_NOT_OFF, BASIS_MISMATCH, MAPPING_FAILED, NONE_ACCEPTED,
    }

    data class Diagnostic(
        val record: CaptureFaceRecord?,
        val rejection: Rejection?,
        val mapped: List<NormalizedFaceBox> = emptyList(),
        val accepted: FaceAnalysisResult? = null,
    )

    fun diagnosticResolve(
        key: FaceAnalysisBindingKey,
        geometry: Original24PreflightGeometry,
        readRecord: (OriginalFingerprint) -> CaptureFaceRecord?,
    ) = evaluate(key, geometry, readRecord, requireOff = false)

    private fun evaluate(
        key: FaceAnalysisBindingKey,
        geometry: Original24PreflightGeometry,
        readRecord: (OriginalFingerprint) -> CaptureFaceRecord?,
        requireOff: Boolean,
    ): Diagnostic {
        val active = geometry.activeArea
        // A full-raster DNG may have been rebased. Only diagnostics read metadata in this case.
        val geometryFailure = when {
            active == null -> Rejection.NO_ACTIVE_AREA
            active.width == geometry.rawWidth && active.height == geometry.rawHeight -> Rejection.FULL_RASTER
            else -> null
        }
        if (requireOff && geometryFailure != null) return Diagnostic(null, geometryFailure)
        val record = try {
            readRecord(key.originalFingerprint)
        } catch (_: CaptureFingerprintMismatch) {
            return Diagnostic(null, Rejection.FINGERPRINT_MISMATCH)
        } catch (_: IOException) {
            return Diagnostic(null, geometryFailure ?: Rejection.READ_FAILED)
        }
        if (geometryFailure != null) return Diagnostic(record, geometryFailure)
        checkNotNull(active)
        when {
            record == null -> return Diagnostic(null, Rejection.NO_RECORD)
            record.original != key.originalFingerprint -> return Diagnostic(record, Rejection.FINGERPRINT_MISMATCH)
            record.source != CaptureFaceSource.STILL_CAPTURE -> return Diagnostic(record, Rejection.NOT_STILL_CAPTURE)
            requireOff && record.distortionMode != CaptureResult.DISTORTION_CORRECTION_MODE_OFF ->
                return Diagnostic(record, Rejection.DISTORTION_NOT_OFF)
            record.basis != active -> return Diagnostic(record, Rejection.BASIS_MISMATCH)
        }

        val boxes = try {
            record.faces.map { face ->
                val box = face.bounds
                FaceCoordinateMapping.rawSensorBoxToNormalized(
                    FaceCoordinateMapping.RawSensorBox(
                        box.left.toDouble() + active.left, box.top.toDouble() + active.top,
                        box.right.toDouble() + active.left, box.bottom.toDouble() + active.top,
                    ),
                    geometry,
                )
            }
        } catch (_: IllegalArgumentException) {
            return Diagnostic(record, Rejection.MAPPING_FAILED)
        }
        val captureKey = key.copy(geometry = geometry, detectorId = DETECTOR_ID)
        val accepted = FaceAcceptancePolicy.toVerifiedResult(boxes, captureKey)
        return Diagnostic(record, Rejection.NONE_ACCEPTED.takeIf { accepted.boxes.isEmpty() }, boxes, accepted)
    }
}

internal object AndroidCaptureFaceAnalysis {
    fun read(
        context: Context,
        key: FaceAnalysisBindingKey,
        geometry: Original24PreflightGeometry,
    ): FaceAnalysisResult? = CaptureFaceAnalysis.resolve(key, geometry) { fingerprint ->
        readRecord(context, fingerprint)
    }

    fun readRecord(context: Context, fingerprint: OriginalFingerprint): CaptureFaceRecord? =
        try {
            AndroidCaptureFaceRecords.read(context, fingerprint)
        } catch (error: ExecutionException) {
            when (val cause = error.cause) {
                is IOException -> throw cause
                is SecurityException -> throw IOException(cause)
                else -> throw error
            }
        }
}
