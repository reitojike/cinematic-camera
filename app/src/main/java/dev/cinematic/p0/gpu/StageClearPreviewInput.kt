package dev.cinematic.p0.gpu

import android.content.Context
import dev.cinematic.p0.face.FaceAnalysisStatus
import dev.cinematic.p0.face.FaceMetering
import dev.cinematic.p0.face.FaceAnalysisBindingKey
import dev.cinematic.p0.face.FaceAnalysisResult
import dev.cinematic.p0.face.FaceDetectorConfig
import dev.cinematic.p0.face.FaceDetectorOwner
import dev.cinematic.p0.raw.LinearSrgbImage
import dev.cinematic.p0.raw.R7PreviewInputs
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/** CPU-side AS_SHOT preparation; the caller owns cancellation timing and the GL upload. */
internal object StageClearPreviewInput {
    internal data class PreviewFaceAnalysis(
        val analysis: GpuPhotoAnalysis,
        val faceAnalysis: FaceAnalysisResult,
        val shouldPersist: Boolean,
    )

    fun analyze(input: LinearSrgbImage, stop: () -> Boolean): GpuPhotoAnalysis =
        analyze(input, stop, faceAnalysis = null)

    fun analyze(input: LinearSrgbImage, stop: () -> Boolean, faceAnalysis: FaceAnalysisResult?): GpuPhotoAnalysis {
        val prepared = R7PreviewInputs.prepare(R7PreviewInputs.AsShotInput(input,
            R7PreviewInputs.Source.LIBRAW_PRELIMINARY_AS_SHOT), emptyList(), stop)
        return meter(input, prepared.exposure, faceAnalysis, stop)
    }

    private fun meter(input: LinearSrgbImage, central: R7PreviewInputs.DiagnosticExposure,
        faces: FaceAnalysisResult?, stop: () -> Boolean): GpuPhotoAnalysis {
        if (faces?.status != FaceAnalysisStatus.VERIFIED_FACES) {
            return GpuPhotoAnalysis(central.externalBaseEv, central.centralP97, faces)
        }
        val mask = faces.toFaceMask(input.width, input.height, stop)
        val exposure = FaceMetering.baseEvWithMask(input, mask, central.externalBaseEv, stop)
        return GpuPhotoAnalysis(exposure.baseEv, central.centralP97, faces, exposure.baseEvSource, mask)
    }

    /**
     * Per-photo initial analysis combining central-p97 metering with face detection (design §1.2, §2.2, §5.4).
     * Reuses a matching verified persisted FaceAnalysisResult unless forceRedetect is requested.
     * Never auto-redetects when a valid verified persisted result matches bindingKey.
     */
    fun analyzeWithFaceDetection(
        context: Context?,
        input: LinearSrgbImage,
        bindingKey: FaceAnalysisBindingKey,
        persisted: FaceAnalysisResult?,
        detector: FaceDetectorOwner = FaceDetectorOwner.shared,
        config: FaceDetectorConfig = FaceDetectorConfig.DEFAULT,
        forceRedetect: Boolean = false,
        stop: () -> Boolean = { false },
    ): PreviewFaceAnalysis {
        val prepared = R7PreviewInputs.prepare(
            R7PreviewInputs.AsShotInput(input, R7PreviewInputs.Source.LIBRAW_PRELIMINARY_AS_SHOT),
            emptyList(),
            stop,
        )
        if (!forceRedetect && persisted != null) {
            val resolved = persisted.resolveFor(bindingKey)
            if (resolved.isVerified) {
                val analysis = meter(input, prepared.exposure, resolved, stop)
                return PreviewFaceAnalysis(analysis, resolved, shouldPersist = false)
            }
        }
        val detected = detector.detect(
            context = context,
            input = input,
            meteredBaseEv = prepared.exposure.externalBaseEv,
            bindingKey = bindingKey,
            config = config,
            shouldStop = stop,
        )
        val analysis = meter(input, prepared.exposure, detected, stop)
        return PreviewFaceAnalysis(analysis, detected, shouldPersist = detected.isPersistable)
    }

    fun packRgba(input: LinearSrgbImage, checkpoint: () -> Unit): FloatBuffer {
        val rgba = ByteBuffer.allocateDirect(Math.multiplyExact(input.pixelCount, 16))
            .order(ByteOrder.nativeOrder()).asFloatBuffer()
        for (y in 0 until input.height) {
            checkpoint()
            for (x in 0 until input.width) {
                val i = (y * input.width + x) * 3
                rgba.put(input[i]); rgba.put(input[i + 1]); rgba.put(input[i + 2]); rgba.put(1f)
            }
        }
        rgba.flip()
        return rgba
    }
}
