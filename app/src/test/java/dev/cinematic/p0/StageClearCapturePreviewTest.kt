package dev.cinematic.p0

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class StageClearCapturePreviewTest {
    @Test fun zeroStrengthIsIdentity() {
        val rgb = floatArrayOf(0.2f, 0.5f, 1f)
        assertSame(rgb, StageClearCapturePreview.transform(rgb, 0f))
    }

    @Test fun neutralRampIsMonotonicAndBounded() {
        for (strength in listOf(StageClearCapturePreview.STRENGTH, 1f)) {
            var previous = -1f
            for (step in 0..1024) {
                val x = step / 1024f
                val rgb = StageClearCapturePreview.transform(FloatArray(3) { x }, strength)
                assertTrue(rgb.all { it.isFinite() && it in 0f..1f })
                assertEquals(rgb[0], rgb[1], 0.000001f)
                assertEquals(rgb[0], rgb[2], 0.000001f)
                assertTrue(rgb[0] > previous)
                if (step == 0) assertEquals(0f, rgb[0], 0f)
                if (step == 512) assertTrue(rgb[0] > x)
                if (step == 1024) assertTrue(rgb[0] < x)
                previous = rgb[0]
            }
        }
    }

    @Test fun saturatedEndpointsStayInRange() {
        val rgb = StageClearCapturePreview.transform(floatArrayOf(1f, 0f, 0f), 1f)
        assertTrue(rgb.all { it.isFinite() && it in 0f..1f })
    }

    @Test fun unsupportedInputBypassesCorrection() {
        val strength = StageClearCapturePreview.STRENGTH
        assertEquals(strength, StageClearCapturePreview.strength(33, true, true, true, strength), 0f)
        assertEquals(0f, StageClearCapturePreview.strength(32, true, true, true, strength), 0f)
        assertEquals(0f, StageClearCapturePreview.strength(33, false, true, true, strength), 0f)
        assertEquals(0f, StageClearCapturePreview.strength(33, true, false, true, strength), 0f)
        assertEquals(0f, StageClearCapturePreview.strength(33, true, true, false, strength), 0f)
        for (value in listOf(-0.01f, 1.01f, Float.NaN, Float.POSITIVE_INFINITY)) {
            val rgb = floatArrayOf(value, 0.5f, 0.5f)
            assertSame(rgb, StageClearCapturePreview.transform(rgb, strength))
        }
    }
}
