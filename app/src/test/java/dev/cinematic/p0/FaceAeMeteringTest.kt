package dev.cinematic.p0

import org.junit.Assert.*
import org.junit.Test

class FaceAeMeteringTest {
    private val active = AeRectangle(0, 0, 1200, 900)
    private val preCorrection = AeRectangle(0, 0, 1400, 1000)
    private val crop = AeRectangle(100, 200, 900, 800)
    private val face = AeRectangle(120, 240, 320, 440)

    @Test fun preservesSensorCoordinatesAndClipsBeforeRanking() {
        val ae = FaceAeMetering(1, active, preCorrection, true)
        val outside = AeRectangle(901, 0, 2000, 1900)
        val mostlyOutside = AeRectangle(0, 0, 110, 800)
        assertEquals(FaceAeMetering.Region(face, true),
            ae.observe(0, false, crop, listOf(outside, mostlyOutside, face)))
        assertEquals(FaceAeMetering.Region(AeRectangle(100, 200, 110, 800), true),
            ae.observe(300, false, crop, listOf(mostlyOutside)))
    }

    @Test fun noRegionsMeansNoFaceOrCenter() {
        val ae = FaceAeMetering(0, active, preCorrection, true)
        assertNull(ae.observe(0, false, crop, listOf(face)))
        assertNull(ae.observe(1000, false, crop, emptyList()))
    }

    @Test fun choosesBasisForMissingCrop() {
        val ae = FaceAeMetering(1, active, preCorrection, true)
        assertEquals(preCorrection, ae.basis(true))
        assertEquals(active, ae.basis(false))
        assertEquals(active, ae.basis(null))
        assertEquals(active, FaceAeMetering(1, active, preCorrection, false).basis(true))
        assertEquals(AeRectangle(350, 250, 1050, 750), ae.observe(0, true, null, emptyList())?.rectangle)
    }

    @Test fun holdsFreshFaceThenSubmitsCenterOnce() {
        val ae = FaceAeMetering(1, active, preCorrection, true)
        val initial = requireNotNull(ae.observe(0, false, crop, listOf(face)))
        assertTrue(ae.shouldSubmit(0, initial))
        ae.submitted(0, initial)
        val moved = initial.copy(rectangle = AeRectangle(160, 240, 360, 440))
        assertFalse(ae.shouldSubmit(299, moved))
        assertTrue(ae.shouldSubmit(300, moved))
        assertFalse(ae.shouldSubmit(300, initial.copy(rectangle = AeRectangle(123, 242, 323, 442))))
        assertEquals(initial, ae.observe(999, false, crop, emptyList()))
        val center = requireNotNull(ae.observe(1000, false, crop, emptyList()))
        assertEquals(FaceAeMetering.Region(AeRectangle(300, 350, 700, 650), false), center)
        assertTrue(ae.shouldSubmit(1000, center))
        ae.submitted(1000, center)
        assertFalse(ae.shouldSubmit(1400, center))
    }

    @Test fun modeChangeDropsFaceInPreviousBasis() {
        val ae = FaceAeMetering(1, active, preCorrection, true)
        ae.observe(0, true, null, listOf(face))
        assertEquals(FaceAeMetering.Region(active.center(), false),
            ae.observe(100, false, null, emptyList()))
    }
}
