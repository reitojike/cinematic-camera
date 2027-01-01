package dev.cinematic.p0.gpu

import dev.cinematic.p0.gpu.constants.StageClearMistV1
import dev.cinematic.p0.gpu.look.StageClearMistGpu
import dev.cinematic.p0.raw.FaceMask
import dev.cinematic.p0.raw.LinearSrgbImage
import dev.cinematic.p0.raw.StageClearFaceGuard
import dev.cinematic.p0.raw.StageClearMist
import org.junit.Assert.*
import org.junit.Test

class GpuFaceGuardTest {
    @Test fun guardedMistAgreesForPreviewAndExportBands() {
        val w = 32
        val h = 19
        val mask = FaceMask(w, h, FloatArray(w * h) { if (it / w in 9..12) 1f else 0f })
        val probe = LinearSrgbImage(w, h, FloatArray(w * h * 3) {
            if (it / 3 / w in 9..12) 1f else .2f
        })
        // Leave a few highlights above the threshold after the cut, inside the automatic ramp.
        val glow = LinearSrgbImage(w, h, FloatArray(w * h * 3) { if (it / 3 < 12) 1.4f else .95f })
        fun evaluate(band: Int): GpuDecisions {
            val guard = GpuFaceGuard(mask, band)
            for (origin in 0 until h step band) {
                val rows = minOf(band, h - origin)
                guard.acceptRows(origin, rows) { rgba ->
                    repeat(rows * w) { p ->
                        repeat(3) { rgba.put(probe[(origin * w + p) * 3 + it]) }
                        rgba.put(1f)
                    }
                }
            }
            val factor = guard.factor()
            val nearWhite = (0 until h step band).sumOf { origin ->
                (origin * w until minOf(h, origin + band) * w).count {
                    glow[it * 3] * factor.toFloat() > StageClearMistV1.NEAR_WHITE
                }.toLong()
            }
            return GpuDecisions(StageClearMistGpu.autoStrength(nearWhite, w.toLong() * h), factor)
        }
        val preview = evaluate(h)
        val export = evaluate(4)
        assertEquals(preview, export)
        assertTrue(preview.faceCutFactor < 1.0)
        assertEquals(StageClearFaceGuard.factor(probe, mask), preview.faceCutFactor, 0.0)
        assertNotEquals(StageClearMist.autoStrength(glow), preview.mistAutoStrength, 0.0)
        assertEquals(StageClearMist.autoStrength(glow.scaled(preview.faceCutFactor)), preview.mistAutoStrength, 0.0)
    }
}
