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
    private fun scene(w: Int, h: Int, kind: String, level: Float) = object : OriginalRaster {
        override val width = w
        override val height = h
        override fun rows(stop: () -> Boolean, consume: (Int, FloatArray) -> Unit) {
            val row = FloatArray(w * 3)
            repeat(h) { y ->
                row.fill(.18f)
                val v = (y + .5) / h
                if (v >= .25 && v < .75) {
                    for (x in 0 until w / 4) {
                        val u = (x + .5) / w
                        val value = when (kind) {
                            "gradient" -> (.045 + 2.7 * u).toFloat()
                            "spot" -> if (kotlin.math.hypot(u - .125, v - .5) < .015) 1f else level
                            else -> level
                        }
                        row.fill(value, x * 3, x * 3 + 3)
                    }
                    if (kind == "multiple") row.fill(.72f, 3 * (w - w / 4), row.size)
                }
                consume(y, row)
            }
        }
    }

    @Test fun compareMeteringOnOffCentreFace() {
        for (level in listOf(.045f, .18f, .72f)) compare("square", 2048, 2048, level)
    }

    @Test fun compareOtherScenes() {
        compare("4x3", 2048, 1536)
        compare("odd", 2051, 1539)
        compare("gradient", 2051, 1539)
        compare("spot", 2051, 1539)
        compare("multiple", 2048, 1536)
    }

    private fun compare(kind: String, w: Int, h: Int, level: Float = .045f) {
        val key = FaceAnalysisBindingKey(
            OriginalFingerprint(24000000L, "a".repeat(64)),
            Original24PreflightGeometry(w, h, w, h, 1, w, h, 0, 0),
            PreviewRasterMode.FULL.scope,
        )
        val boxes = mutableListOf(NormalizedFaceBox(.05f, .4f, .2f, .6f))
        if (kind == "multiple") boxes.add(NormalizedFaceBox(.8f, .4f, .95f, .6f))
        val faces = FaceAcceptancePolicy.toVerifiedResult(boxes, key)
        assertEquals(boxes.size, faces.boxes.size)
        fun reduce(width: Int, height: Int, tw: Int, th: Int) =
            OriginalFields.reduce(scene(width, height, kind, level), tw, th, 3, { false }) { row, out ->
                row.copyInto(out)
            }.reducedRgb()
        val full = reduce(w, h, 1024, (h * (1024.0 / w)).toInt())
        val save = FaceMetering.baseEv(full, faces, 0.0) { false }
        assertEquals(BaseEvSource.FACE, save.baseEvSource)
        for (mode in listOf("FULL", "HALF")) {
            val width = if (mode == "FULL") w else (w + 1) / 2
            val height = if (mode == "FULL") h else (h + 1) / 2
            val size = GpuPreviewInputSize.fit(width, height)
            val preview = reduce(width, height, size.width, size.height)
            val current = StageClearPreviewInput.analyze(preview) { false }
            val actual = StageClearPreviewInput.analyze(preview, { false }, faces)
            val candidate = FaceMetering.baseEv(preview, faces, 0.0) { false }
            assertEquals(candidate.baseEvSource, actual.baseEvSource)
            assertEquals(candidate.baseEv, actual.meteredBaseEv, 0.0)
            assertEquals("$mode $kind", save.baseEv, actual.meteredBaseEv, .05)
            assertEquals(BaseEvSource.FACE, candidate.baseEvSource)
            if (kind == "square") assertEquals(save.baseEv, candidate.baseEv, 1e-6)
            val shared = FaceMetering.baseEv(full, faces, 0.0) { false }
            assertEquals(save, shared)
            println("source=$mode case=$kind level=$level preview=${current.meteredBaseEv} " +
                "save=${save.baseEv} candidate=${candidate.baseEv} " +
                "preview-save=${current.meteredBaseEv - save.baseEv} " +
                "candidate-save=${actual.meteredBaseEv - save.baseEv} shared-save=${shared.baseEv - save.baseEv}")
        }
    }
}
