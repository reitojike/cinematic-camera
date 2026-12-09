package dev.cinematic.p0.face

import dev.cinematic.p0.raw.FaceMask
import dev.cinematic.p0.raw.LinearSrgbImage
import dev.cinematic.p0.raw.R7PreviewInputs
import dev.cinematic.p0.rawcapture.RenderedFaceState
import java.util.concurrent.CancellationException

internal enum class BaseEvSource { FACE, CENTRAL_P97 }

internal data class BaseExposure(val baseEv: Double, val baseEvSource: BaseEvSource)

internal data class FaceExposureEvidence(
    val face: RenderedFaceState,
    val baseEvSource: BaseEvSource,
    val baseEv: Double,
    val manualEv: Double,
    val guardEv: Double,
) {
    init {
        require(face == RenderedFaceState.VERIFIED_FACES ||
            face == RenderedFaceState.VERIFIED_NONE)
        require(baseEv.isFinite() && manualEv.isFinite() && guardEv in -0.7000000001..0.0)
        if (face == RenderedFaceState.VERIFIED_NONE) {
            require(baseEvSource == BaseEvSource.CENTRAL_P97 && guardEv == 0.0)
        }
    }
}

internal object FaceMetering {
    const val VERSION = "metering-mask-union-p97-v1"

    fun baseEv(
        input: LinearSrgbImage,
        faces: FaceAnalysisResult?,
        centralBaseEv: Double,
        stop: () -> Boolean,
    ): BaseExposure {
        if (faces?.status != FaceAnalysisStatus.VERIFIED_FACES) {
            return BaseExposure(centralBaseEv, BaseEvSource.CENTRAL_P97)
        }
        return baseEvWithMask(input, faces.toFaceMask(input.width, input.height, stop), centralBaseEv, stop)
    }

    fun baseEvWithMask(
        input: LinearSrgbImage,
        mask: FaceMask,
        centralBaseEv: Double,
        stop: () -> Boolean,
    ): BaseExposure {

        // Provisional ROI: union of the adopted face-mask regions, counting overlaps once.
        val luminance = FloatArray(input.pixelCount)
        var count = 0
        fun checkpoint() {
            if (stop()) throw CancellationException("Face metering cancelled")
        }
        for (y in 0 until input.height) {
            checkpoint()
            for (x in 0 until input.width) {
                val pixel = y * input.width + x
                if (mask[pixel] <= .5f) continue
                val rgb = pixel * 3
                val value = input[rgb] * .2126f + input[rgb + 1] * .7152f + input[rgb + 2] * .0722f
                if (value.isFinite()) luminance[count++] = value
            }
        }
        if (count == 0) return BaseExposure(centralBaseEv, BaseEvSource.CENTRAL_P97)
        val exposure = R7PreviewInputs.exposureFromLuminance(
            luminance.copyOf(count),
            R7PreviewInputs.Source.LIBRAW_PRELIMINARY_AS_SHOT,
            ::checkpoint,
        )
        return BaseExposure(exposure.externalBaseEv, BaseEvSource.FACE)
    }
}
