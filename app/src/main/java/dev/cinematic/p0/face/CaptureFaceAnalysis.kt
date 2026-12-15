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
    ): FaceAnalysisResult? {
        val active = geometry.activeArea ?: return null
        // DngCreator may rebase a pre-correction-only RAW buffer to (0, 0).
        // If the area fills the raster, its sensor origin cannot be checked independently.
        if (active.width == geometry.rawWidth && active.height == geometry.rawHeight) return null
        val record = try {
            readRecord(key.originalFingerprint)
        } catch (_: IOException) {
            return null
        }
        if (record == null || record.original != key.originalFingerprint ||
            record.source != CaptureFaceSource.STILL_CAPTURE ||
            record.distortionMode != CaptureResult.DISTORTION_CORRECTION_MODE_OFF ||
            record.basis != active) return null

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
            return null
        }
        val captureKey = key.copy(geometry = geometry, detectorId = DETECTOR_ID)
        return FaceAcceptancePolicy.toVerifiedResult(boxes, captureKey).takeIf { it.boxes.isNotEmpty() }
    }
}

internal object AndroidCaptureFaceAnalysis {
    fun read(
        context: Context,
        key: FaceAnalysisBindingKey,
        geometry: Original24PreflightGeometry,
    ): FaceAnalysisResult? = CaptureFaceAnalysis.resolve(key, geometry) { fingerprint ->
        try {
            AndroidCaptureFaceRecords.read(context, fingerprint)
        } catch (error: ExecutionException) {
            when (error.cause) {
                is IOException, is SecurityException -> null
                else -> throw error
            }
        }
    }
}
