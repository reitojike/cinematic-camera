package dev.cinematic.p0.face

import dev.cinematic.p0.gpu.GpuPreviewInputSize
import dev.cinematic.p0.gpu.StageClearPreviewInput
import dev.cinematic.p0.jpegrender.original.Original24PreflightGeometry
import dev.cinematic.p0.jpegrender.original.PreviewRasterMode
import dev.cinematic.p0.raw.original.OriginalFields
import dev.cinematic.p0.raw.original.OriginalRaster
import dev.cinematic.p0.rawcapture.OriginalFingerprint
import org.junit.Assert.assertEquals
import org.junit.Test

class FaceExposureComparisonTest {
    // Independent samples of the same continuous scene, excluding native demosaic differences.
    private fun scene(side: Int, level: Float) = object : OriginalRaster {
        override val width = side
        override val height = side
        override fun rows(stop: () -> Boolean, consume: (Int, FloatArray) -> Unit) {
            val row = FloatArray(side * 3)
            repeat(side) { y ->
                row.fill(.18f)
                if (y in side / 4 until 3 * side / 4) row.fill(level, 0, 3 * side / 4)
                consume(y, row)
            }
        }
    }

    @Test fun compareMeteringOnOffCentreFace() {
        val key = FaceAnalysisBindingKey(
            OriginalFingerprint(24000000L, "a".repeat(64)),
            Original24PreflightGeometry(2048, 2048, 2048, 2048, 1, 2048, 2048, 0, 0),
            PreviewRasterMode.FULL.scope,
        )
        val faces = FaceAcceptancePolicy.toVerifiedResult(
            listOf(NormalizedFaceBox(.05f, .4f, .2f, .6f)), key,
        )
        val size = GpuPreviewInputSize.fit(1024, 1024)
        for (level in listOf(.045f, .18f, .72f)) {
            fun reduce(side: Int, target: Int) =
                OriginalFields.reduce(scene(side, level), target, target, 3, { false }) { row, out ->
                    row.copyInto(out)
                }.reducedRgb()
            val preview = reduce(1024, size.width)
            val full = reduce(2048, 1024)
            val current = StageClearPreviewInput.analyze(preview, { false }, faces)
            // Both masks must have usable pixels, so the fallback is never selected.
            val save = FaceMetering.baseEv(full, faces, 0.0) { false }
            val candidate = FaceMetering.baseEv(preview, faces, 0.0) { false }
            assertEquals(BaseEvSource.FACE, save.baseEvSource)
            assertEquals(BaseEvSource.FACE, candidate.baseEvSource)
            assertEquals(save.baseEv, candidate.baseEv, 1e-6)
            println("level=$level preview=${current.meteredBaseEv} save=${save.baseEv} candidate=${candidate.baseEv}")
        }
    }
}
