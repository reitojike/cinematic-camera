package dev.cinematic.p0

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
        assertEquals(strength, StageClearCapturePreview.strength(true, true, true, strength), 0f)
        assertEquals(0f, StageClearCapturePreview.strength(false, true, true, strength), 0f)
        assertEquals(0f, StageClearCapturePreview.strength(true, false, true, strength), 0f)
        assertEquals(0f, StageClearCapturePreview.strength(true, true, false, strength), 0f)
        for (value in listOf(-0.01f, 1.01f, Float.NaN, Float.POSITIVE_INFINITY)) {
            val rgb = floatArrayOf(value, 0.5f, 0.5f)
            assertSame(rgb, StageClearCapturePreview.transform(rgb, strength))
        }
    }

    @Test fun zebraThresholdClassifiesHighlightsAndRejectsOutOfRange() {
        assertTrue(StageClearCapturePreview.isZebraClipped(floatArrayOf(1f, 1f, 1f)))
        assertTrue(StageClearCapturePreview.isZebraClipped(floatArrayOf(0.89f, 0.89f, 0.89f)))
        assertFalse(StageClearCapturePreview.isZebraClipped(floatArrayOf(0.88f, 0.88f, 0.88f)))
        assertFalse(StageClearCapturePreview.isZebraClipped(floatArrayOf(0.5f, 0.5f, 0.5f)))
        assertFalse(StageClearCapturePreview.isZebraClipped(floatArrayOf(0f, 0f, 0f)))
        // Rec.709 luma: high green + red exceeds threshold, pure blue does not.
        assertTrue(StageClearCapturePreview.isZebraClipped(floatArrayOf(0.95f, 0.96f, 0.05f)))
        assertFalse(StageClearCapturePreview.isZebraClipped(floatArrayOf(0f, 0f, 1f)))
        for (value in listOf(-0.01f, 1.01f, Float.NaN, Float.POSITIVE_INFINITY)) {
            val rgb = floatArrayOf(value, 1f, 1f)
            assertFalse(StageClearCapturePreview.isZebraClipped(rgb))
            assertSame(rgb, StageClearCapturePreview.transform(rgb, StageClearCapturePreview.STRENGTH, true, 0f, 0f, 16f))
        }
    }

    @Test fun zebraStripeAlternatesDiagonallyAndScalesPeriodWithDensity() {
        val period = 16f
        assertTrue(StageClearCapturePreview.isZebraStripe(0f, 0f, period))
        assertTrue(StageClearCapturePreview.isZebraStripe(7.9f, 0f, period))
        assertFalse(StageClearCapturePreview.isZebraStripe(8f, 0f, period))
        assertFalse(StageClearCapturePreview.isZebraStripe(15.9f, 0f, period))
        assertTrue(StageClearCapturePreview.isZebraStripe(16f, 0f, period))
        // Diagonal invariance along x + y = const.
        for (offset in listOf(0f, 3f, 7.5f, 12f)) {
            assertEquals(
                StageClearCapturePreview.isZebraStripe(offset, 0f, period),
                StageClearCapturePreview.isZebraStripe(offset + 5f, -5f, period),
            )
            assertEquals(
                StageClearCapturePreview.isZebraStripe(offset, 0f, period),
                StageClearCapturePreview.isZebraStripe(0f, offset, period),
            )
        }
        assertFalse(StageClearCapturePreview.isZebraStripe(0f, 0f, 0f))
        assertFalse(StageClearCapturePreview.isZebraStripe(Float.NaN, 0f, period))
        assertEquals(24f, StageClearCapturePreview.zebraPeriodPx(3f), 0f)
        assertEquals(2f, StageClearCapturePreview.zebraPeriodPx(0.1f), 0f)
        assertEquals(StageClearCapturePreview.ZEBRA_PERIOD_DP, StageClearCapturePreview.zebraPeriodPx(0f), 0f)
        assertEquals(StageClearCapturePreview.ZEBRA_PERIOD_DP, StageClearCapturePreview.zebraPeriodPx(Float.NaN), 0f)
    }

    @Test fun zebraCoexistsWithPlainAndStageClearApproximation() {
        val period = 16f
        val stripe = floatArrayOf(
            StageClearCapturePreview.ZEBRA_STRIPE_LINEAR,
            StageClearCapturePreview.ZEBRA_STRIPE_LINEAR,
            StageClearCapturePreview.ZEBRA_STRIPE_LINEAR,
        )
        val clipped = floatArrayOf(1f, 1f, 1f)
        val mid = floatArrayOf(0.5f, 0.5f, 0.5f)
        val stageStrength = StageClearCapturePreview.STRENGTH

        // Plain + zebra OFF: untouched.
        assertSame(clipped, StageClearCapturePreview.transform(clipped, 0f, false, 0f, 0f, period))

        // Plain + zebra ON: dark stripe on clipped stripe pixels, untouched off-stripe and midtones.
        assertArrayEquals(stripe, StageClearCapturePreview.transform(clipped, 0f, true, 2f, 0f, period), 0f)
        assertSame(clipped, StageClearCapturePreview.transform(clipped, 0f, true, 10f, 0f, period))
        assertSame(mid, StageClearCapturePreview.transform(mid, 0f, true, 2f, 0f, period))

        // Stage Clear + zebra OFF: identical to Stage Clear alone.
        val expectedStageClipped = StageClearCapturePreview.transform(clipped, stageStrength)
        val expectedStageMid = StageClearCapturePreview.transform(mid, stageStrength)
        assertArrayEquals(expectedStageClipped, StageClearCapturePreview.transform(clipped, stageStrength, false, 2f, 0f, period), 0f)

        // Stage Clear + zebra ON: clipping is detected before Stage Clear's highlight shoulder reduces 1.0.
        assertTrue(expectedStageClipped[0] < 1f)
        assertArrayEquals(stripe, StageClearCapturePreview.transform(clipped, stageStrength, true, 2f, 0f, period), 0f)
        assertArrayEquals(expectedStageClipped, StageClearCapturePreview.transform(clipped, stageStrength, true, 10f, 0f, period), 0f)
        assertArrayEquals(expectedStageMid, StageClearCapturePreview.transform(mid, stageStrength, true, 2f, 0f, period), 0f)
    }

    @Test fun previewPlanCoversLookAndZebraCombinationsAndFallbacks() {
        val stillStageOff = StageClearCapturePreview.plan(true, true, true, FinderLook.STAGE_CLEAR, FinderZebra.OFF)
        assertTrue(stillStageOff.needsShader)
        assertEquals(StageClearCapturePreview.STRENGTH, stillStageOff.strength, 0f)
        assertFalse(stillStageOff.zebra)
        assertEquals(FinderPreviewState(FinderLook.STAGE_CLEAR, FinderZebra.OFF),
            stillStageOff.state(FinderLook.STAGE_CLEAR, FinderZebra.OFF, shaderReady = true))
        assertEquals(FinderPreviewState(null, null),
            stillStageOff.state(FinderLook.STAGE_CLEAR, FinderZebra.OFF, shaderReady = false))

        val stillStageOn = StageClearCapturePreview.plan(true, true, true, FinderLook.STAGE_CLEAR, FinderZebra.ON)
        assertTrue(stillStageOn.needsShader)
        assertEquals(StageClearCapturePreview.STRENGTH, stillStageOn.strength, 0f)
        assertTrue(stillStageOn.zebra)
        assertEquals(FinderPreviewState(FinderLook.STAGE_CLEAR, FinderZebra.ON),
            stillStageOn.state(FinderLook.STAGE_CLEAR, FinderZebra.ON, shaderReady = true))

        val stillPlainOn = StageClearCapturePreview.plan(true, true, true, FinderLook.PLAIN, FinderZebra.ON)
        assertTrue(stillPlainOn.needsShader)
        assertEquals(0f, stillPlainOn.strength, 0f)
        assertTrue(stillPlainOn.zebra)
        assertEquals(FinderPreviewState(FinderLook.PLAIN, FinderZebra.ON),
            stillPlainOn.state(FinderLook.PLAIN, FinderZebra.ON, shaderReady = true))

        val stillPlainOff = StageClearCapturePreview.plan(true, true, true, FinderLook.PLAIN, FinderZebra.OFF)
        assertFalse(stillPlainOff.needsShader)
        assertEquals(FinderPreviewState(FinderLook.PLAIN, FinderZebra.OFF),
            stillPlainOff.state(FinderLook.PLAIN, FinderZebra.OFF, shaderReady = true))

        // CINE SDR disables LOOK (Stage Clear) while keeping ZEBRA available.
        val cineOff = StageClearCapturePreview.plan(false, true, true, FinderLook.STAGE_CLEAR, FinderZebra.OFF)
        assertFalse(cineOff.lookSupported)
        assertTrue(cineOff.zebraSupported)
        assertFalse(cineOff.needsShader)
        assertEquals(FinderPreviewState(null, FinderZebra.OFF),
            cineOff.state(FinderLook.STAGE_CLEAR, FinderZebra.OFF, shaderReady = true))

        val cineOn = StageClearCapturePreview.plan(false, true, true, FinderLook.STAGE_CLEAR, FinderZebra.ON)
        assertFalse(cineOn.lookSupported)
        assertTrue(cineOn.zebraSupported)
        assertEquals(0f, cineOn.strength, 0f)
        assertTrue(cineOn.zebra)
        assertTrue(cineOn.needsShader)
        assertEquals(FinderPreviewState(null, FinderZebra.ON),
            cineOn.state(FinderLook.STAGE_CLEAR, FinderZebra.ON, shaderReady = true))
        assertEquals(FinderPreviewState(null, null),
            cineOn.state(FinderLook.STAGE_CLEAR, FinderZebra.ON, shaderReady = false))

        // HDR or non-hardware disables both LOOK and ZEBRA.
        for ((sdr, hardware) in listOf(false to true, true to false, false to false)) {
            val unavailable = StageClearCapturePreview.plan(true, sdr, hardware, FinderLook.STAGE_CLEAR, FinderZebra.ON)
            assertFalse(unavailable.needsShader)
            val state = unavailable.state(FinderLook.STAGE_CLEAR, FinderZebra.ON, shaderReady = true)
            assertNull(state.look)
            assertNull(state.zebra)
        }
    }

    @Test fun shaderSourceDeclaresZebraUniformsAndPreservesLookUniform() {
        val source = StageClearCapturePreview.source
        assertTrue(source.contains("uniform shader preview;"))
        assertTrue(source.contains("uniform float strength;"))
        assertTrue(source.contains("uniform float zebra;"))
        assertTrue(source.contains("uniform float zebraPeriod;"))
    }
}
