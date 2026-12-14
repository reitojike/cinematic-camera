package dev.cinematic.p0

import org.junit.Assert.*
import org.junit.Test

class FaceAfRegionTest {
    private val crop = AeRectangle(100, 200, 900, 800)
    private val face = AeRectangle(120, 240, 320, 440)
    private val on = FaceAfConditions(still = true, faceFocus = true, maxRegionsAf = 1,
        autoFocusAvailable = true, manualFocus = false, tapFocusActive = false)

    @Test fun sendsTargetClippedToCropWhenAllowed() {
        assertTrue(FaceAfPolicy.allowed(on))
        assertEquals(face, FaceAfPolicy.region(on, face, crop))
        assertEquals(AeRectangle(100, 200, 150, 300), FaceAfPolicy.region(on, AeRectangle(50, 150, 150, 300), crop))
        assertNull(FaceAfPolicy.region(on, AeRectangle(0, 0, 90, 90), crop))
        assertEquals(face, FaceAfPolicy.region(on, face, null))
    }

    @Test fun settingOffSendsNoRegion() = assertNoRegion(on.copy(faceFocus = false), usable = false)

    @Test fun manualFocusSendsNoRegion() = assertNoRegion(on.copy(manualFocus = true), usable = false)

    @Test fun autoFocusUnavailableSendsNoRegion() = assertNoRegion(on.copy(autoFocusAvailable = false), usable = false)

    @Test fun zeroAfRegionsSendsNoRegion() = assertNoRegion(on.copy(maxRegionsAf = 0), usable = false)

    @Test fun cineSendsNoRegion() = assertNoRegion(on.copy(still = false), usable = false)

    @Test fun tapFocusSuspendsButKeepsFaceAfUsable() = assertNoRegion(on.copy(tapFocusActive = true), usable = true)

    @Test fun noTargetFaceSendsNoRegion() = assertNull(FaceAfPolicy.region(on, null, crop))

    @Test fun manualExposureDoesNotMatter() {
        // Exposure is not an input: the same conditions allow face AF under manual exposure (Q3).
        assertTrue(FaceAfPolicy.allowed(on))
    }

    @Test fun tapSelectsFaceOnlyInsideAFaceWhenUsable() {
        assertTrue(FaceAfPolicy.tapSelectsFace(on, faceHit = true))
        assertFalse(FaceAfPolicy.tapSelectsFace(on, faceHit = false))
        assertTrue(FaceAfPolicy.tapSelectsFace(on.copy(tapFocusActive = true), faceHit = true))
        assertFalse(FaceAfPolicy.tapSelectsFace(on.copy(faceFocus = false), faceHit = true))
        assertFalse(FaceAfPolicy.tapSelectsFace(on.copy(manualFocus = true), faceHit = true))
    }

    @Test fun throttlesAndIgnoresSmallMoves() {
        val af = FaceAfRegion(1)
        val first = requireNotNull(af.update(0, true, face))
        assertEquals(face, first.region)
        af.submitted(0, first.region)
        val moved = AeRectangle(200, 240, 400, 440)
        assertNull(af.update(100, true, moved))
        assertNull(af.update(400, true, AeRectangle(121, 241, 321, 441)))
        assertEquals(moved, af.update(400, true, moved)?.region)
    }

    @Test fun holdsLostFaceForOneSecondThenClears() {
        val af = FaceAfRegion(1)
        af.submitted(0, requireNotNull(af.update(0, true, face)).region)
        assertNull(af.update(500, true, null))
        assertEquals(face, af.observe(999, true, null))
        val cleared = requireNotNull(af.update(1_000, true, null))
        assertNull(cleared.region)
        af.submitted(1_000, null)
        assertNull(af.update(2_000, true, null))
    }

    @Test fun heldSelectedFaceDoesNotRestartTheHold() {
        // A selected face is detected at 0, then only kept by the tracking hold (held) until 999 and dropped at 1_000.
        val af = FaceAfRegion(1)
        af.submitted(0, requireNotNull(af.update(0, true, face)).region)
        assertNull(af.update(500, true, face, held = true))
        assertEquals(face, af.observe(999, true, face, held = true))
        // Cleared about one second after the last actual detection, not one more second after the held target ends.
        val cleared = requireNotNull(af.update(1_000, true, null))
        assertNull(cleared.region)
        af.submitted(1_000, null)
        assertNull(af.update(1_500, true, null))
    }

    @Test fun heldWantedPastTheAfHoldSendsNoRegion() {
        // Even if a held target outlives the AF hold (different clocks), the region is not kept beyond it.
        val af = FaceAfRegion(1)
        af.submitted(0, requireNotNull(af.update(0, true, face)).region)
        val cleared = requireNotNull(af.update(1_000, true, face, held = true))
        assertNull(cleared.region)
        af.submitted(1_000, null)
        // A real detection again restores the region at once.
        assertEquals(face, af.update(1_400, true, face)?.region)
    }

    @Test fun followsSelectedFaceTrackingWithinOneSecondOfLastDetection() {
        // End-to-end through FaceFocusTarget: selected face seen at 0, lost afterwards, no other face.
        val tracker = FaceFocusTarget()
        val af = FaceAfRegion(1)
        val selected = DetectedFace(face, 7)
        tracker.select(0, selected)
        fun step(now: Long, faces: List<DetectedFace>): AeRectangle? {
            val choice = tracker.observe(now, crop, crop, faces)
            val wanted = FaceAfPolicy.region(on, choice.target?.bounds, crop)
            return af.observe(now, true, wanted, choice.held)
        }
        assertEquals(face, step(0, listOf(selected)))
        for (now in 100L..900L step 100) assertEquals(face, step(now, emptyList()))
        assertEquals(face, step(999, emptyList()))
        assertNull(step(1_000, emptyList()))
        assertNull(step(1_500, emptyList()))
    }

    @Test fun disallowedClearsAtOnceAndForgetsTheFace() {
        val af = FaceAfRegion(1)
        af.submitted(0, requireNotNull(af.update(0, true, face)).region)
        val cleared = requireNotNull(af.update(400, false, face))
        assertNull(cleared.region)
        af.submitted(400, null)
        // Re-allowed without a face: the forgotten face is not resent.
        assertNull(af.update(800, true, null))
        assertEquals(face, af.update(800, true, face)?.region)
    }

    private fun assertNoRegion(conditions: FaceAfConditions, usable: Boolean) {
        assertFalse(FaceAfPolicy.allowed(conditions))
        assertEquals(usable, FaceAfPolicy.usable(conditions))
        assertNull(FaceAfPolicy.region(conditions, face, crop))
    }
}
