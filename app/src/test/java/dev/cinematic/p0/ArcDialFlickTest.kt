package dev.cinematic.p0

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ArcDialFlickTest {
    @Test fun acceptsAllInclusiveBoundariesInEitherDirection() {
        assertTrue(isArcDialFlick(1100f, 250L, 50L))
        assertTrue(isArcDialFlick(-1100f, 250L, 50L))
    }

    @Test fun rejectsSpeedBelowThresholdEvenForShortDrag() {
        assertFalse(isArcDialFlick(1099.9f, 100L, 10L))
        assertFalse(isArcDialFlick(Float.POSITIVE_INFINITY, 100L, 10L))
    }

    @Test fun rejectsLongDragEvenWithFastRelease() {
        assertFalse(isArcDialFlick(2000f, 251L, 10L))
        assertFalse(isArcDialFlick(2000f, 500L, 10L))
    }

    @Test fun rejectsReleaseAfterFingerHasStopped() {
        assertFalse(isArcDialFlick(2000f, 100L, 51L))
    }
}
