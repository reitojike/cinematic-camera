package dev.cinematic.p0.photoedit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PhotoAdjustmentDetentTest {
    private val scales = PhotoAdjustmentPolicy.scales
    private val strength = scales.strength
    private val temperature = requireNotNull(scales.temperature)
    private val brightness = requireNotNull(scales.brightness)

    @Test fun policyGridsContainBothEndpointsAndTheBaseline() {
        checkGrid(strength, .02, 50, .5)
        checkGrid(temperature, 5.0, 40, 0.0)
        checkGrid(brightness, .1, 40, 0.0)
    }

    @Test fun directValueRequestsRoundToTheNearestDetent() {
        assertEquals(.62, strength.quantize(.629), 1e-12)
        assertEquals(.64, strength.quantize(.631), 1e-12)
        assertEquals(-15.0, temperature.quantize(-17.0), 1e-12)
        assertEquals(.3, brightness.quantize(.26), 1e-12)
    }

    @Test fun firstStepFromLegacyValueMovesToTheNextDetentInItsDirection() {
        checkStep(strength, .63, .62, .64)
        checkStep(temperature, -13.0, -15.0, -10.0)
        checkStep(brightness, .23, .2, .3)
        checkStep(brightness, .3, .2, .4)
    }

    private fun checkGrid(scale: PhotoEditScale, step: Double, count: Int, baseline: Double) {
        assertEquals(step, scale.tapStep, 0.0)
        assertEquals(count, scale.lastDetent)
        assertEquals(scale.minimum, scale.detentValue(0), 0.0)
        assertEquals(scale.maximum, scale.detentValue(count), 0.0)
        assertEquals(baseline, scale.quantize(baseline), 0.0)
        assertNull(scale.detentStep(scale.minimum, -1))
        assertNull(scale.detentStep(scale.maximum, 1))
    }

    private fun checkStep(scale: PhotoEditScale, value: Double, down: Double, up: Double) {
        assertEquals(down, requireNotNull(scale.detentStep(value, -1)), 1e-12)
        assertEquals(up, requireNotNull(scale.detentStep(value, 1)), 1e-12)
    }
}
