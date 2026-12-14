package dev.cinematic.p0

import org.junit.Assert.*
import org.junit.Test

class FaceFocusTargetTest {
    private val active = AeRectangle(0, 0, 1200, 900)
    private val preCorrection = AeRectangle(0, 0, 1400, 1000)
    private val crop = AeRectangle(100, 200, 900, 800)
    private val small = AeRectangle(120, 240, 220, 340)
    private val large = AeRectangle(500, 300, 800, 600)

    @Test fun defaultIsLargestCropIntersection() {
        val target = FaceFocusTarget()
        // Largest raw face lies mostly outside the crop; ranking uses the crop intersection like FaceAeMetering.
        val mostlyOutside = AeRectangle(0, 0, 110, 900)
        val outside = AeRectangle(901, 0, 1200, 900)
        val choice = target.observe(0, active, crop,
            listOf(DetectedFace(mostlyOutside), DetectedFace(outside), DetectedFace(small), DetectedFace(large)))
        assertEquals(FaceFocusTarget.Choice(DetectedFace(large), userSelected = false), choice)
        assertEquals(FaceFocusTarget.Choice(null, userSelected = false), target.observe(100, active, crop, emptyList()))
    }

    @Test fun agreesWithFaceAeMeteringOnTheDefaultFace() {
        val ae = FaceAeMetering(1, active, preCorrection, true)
        val target = FaceFocusTarget()
        val faces = listOf(AeRectangle(0, 0, 110, 800), small, large)
        val region = requireNotNull(ae.observe(0, false, crop, faces))
        val choice = target.observe(0, active, crop, faces.map { DetectedFace(it) })
        assertEquals(region.rectangle, choice.target?.bounds?.intersect(crop))
    }

    @Test fun tracksSelectedFaceByIdInFullMode() {
        val target = FaceFocusTarget()
        target.observe(0, active, crop, listOf(DetectedFace(small, 1), DetectedFace(large, 2)))
        assertTrue(target.select(10, DetectedFace(small, 1)))
        // The selected face moves far (no overlap) and grows; the id keeps it selected.
        val moved = AeRectangle(600, 500, 880, 780)
        val choice = target.observe(300, active, crop, listOf(DetectedFace(large, 2), DetectedFace(moved, 1)))
        assertEquals(FaceFocusTarget.Choice(DetectedFace(moved, 1), userSelected = true), choice)
        // A different face overlapping the old position but with another id is not taken over.
        val impostor = DetectedFace(AeRectangle(590, 490, 870, 770), 3)
        val held = target.observe(400, active, crop, listOf(DetectedFace(large, 2), impostor))
        assertEquals(FaceFocusTarget.Choice(DetectedFace(moved, 1), userSelected = true, held = true), held)
    }

    @Test fun tracksSelectedFaceByIouInSimpleMode() {
        val target = FaceFocusTarget()
        target.observe(0, active, crop, listOf(DetectedFace(small), DetectedFace(large)))
        target.select(0, DetectedFace(small))
        val shifted = AeRectangle(140, 250, 240, 350)
        val choice = target.observe(200, active, crop, listOf(DetectedFace(large), DetectedFace(shifted)))
        assertEquals(FaceFocusTarget.Choice(DetectedFace(shifted), userSelected = true), choice)
        // Best IoU among several overlapping candidates wins.
        val near = AeRectangle(150, 255, 250, 355)
        val far = AeRectangle(200, 300, 300, 400)
        assertEquals(DetectedFace(near),
            target.observe(400, active, crop, listOf(DetectedFace(far), DetectedFace(large), DetectedFace(near))).target)
    }

    @Test fun returnsToLargestAfterAboutOneSecondLost() {
        val target = FaceFocusTarget()
        target.observe(0, active, crop, listOf(DetectedFace(small), DetectedFace(large)))
        target.select(0, DetectedFace(small))
        assertEquals(DetectedFace(small), target.observe(100, active, crop, listOf(DetectedFace(small), DetectedFace(large))).target)
        // Lost from 100 ms: held until just under one second, then the largest face again.
        val held = target.observe(500, active, crop, listOf(DetectedFace(large)))
        assertEquals(FaceFocusTarget.Choice(DetectedFace(small), userSelected = true, held = true), held)
        assertEquals(DetectedFace(small), target.observe(1_099, active, crop, listOf(DetectedFace(large))).target)
        assertEquals(FaceFocusTarget.Choice(DetectedFace(large), userSelected = false),
            target.observe(1_100, active, crop, listOf(DetectedFace(large))))
        assertFalse(target.hasSelection)
        // The old face reappearing does not restore the dropped selection.
        assertEquals(DetectedFace(large),
            target.observe(1_200, active, crop, listOf(DetectedFace(small), DetectedFace(large))).target)
    }

    @Test fun reacquiredSelectionRestartsTheLossTimer() {
        val target = FaceFocusTarget()
        target.select(0, DetectedFace(small, 7))
        target.observe(900, active, crop, listOf(DetectedFace(large, 8)))
        assertEquals(DetectedFace(small, 7), target.observe(950, active, crop, listOf(DetectedFace(small, 7))).target)
        assertTrue(target.observe(1_900, active, crop, listOf(DetectedFace(large, 8))).held)
        assertFalse(target.observe(1_950, active, crop, listOf(DetectedFace(large, 8))).userSelected)
    }

    @Test fun selectAtPicksTheSmallestContainingLatestFace() {
        val target = FaceFocusTarget()
        val inner = AeRectangle(550, 350, 650, 450)
        target.observe(0, active, crop, listOf(DetectedFace(large, 1), DetectedFace(inner, 2)))
        assertNull(target.selectAt(10, 110, 210))
        assertFalse(target.hasSelection)
        assertEquals(DetectedFace(inner, 2), target.selectAt(10, 600, 400))
        assertEquals(DetectedFace(large, 1), target.selectAt(20, 520, 320))
        assertEquals(FaceFocusTarget.Choice(DetectedFace(large, 1), userSelected = true),
            target.observe(100, active, crop, listOf(DetectedFace(large, 1), DetectedFace(inner, 2))))
        target.clearSelection()
        assertFalse(target.observe(200, active, crop, listOf(DetectedFace(inner, 2))).userSelected)
    }

    @Test fun basisChangeDropsSelection() {
        val target = FaceFocusTarget()
        target.observe(0, active, crop, listOf(DetectedFace(small), DetectedFace(large)))
        target.select(0, DetectedFace(small))
        val choice = target.observe(100, preCorrection, crop, listOf(DetectedFace(small), DetectedFace(large)))
        assertEquals(FaceFocusTarget.Choice(DetectedFace(large), userSelected = false), choice)
    }

    @Test fun keepsFacesPartlyOutsideTheSensorAndRejectsEmptyOnes() {
        val target = FaceFocusTarget()
        val edge = AeRectangle(-50, 300, 400, 700)
        assertEquals(DetectedFace(edge), target.observe(0, active, crop, listOf(DetectedFace(edge), DetectedFace(small))).target)
        assertFalse(target.select(0, DetectedFace(AeRectangle(10, 10, 10, 20))))
        assertNull(target.observe(10, active, crop, listOf(DetectedFace(AeRectangle(10, 10, 10, 20)))).target)
    }

    @Test fun iouIsSymmetricAndZeroWithoutOverlap() {
        val a = AeRectangle(0, 0, 100, 100)
        val b = AeRectangle(50, 0, 150, 100)
        assertEquals(1.0 / 3.0, FaceFocusTarget.iou(a, b), 1e-9)
        assertEquals(FaceFocusTarget.iou(b, a), FaceFocusTarget.iou(a, b), 1e-12)
        assertEquals(0.0, FaceFocusTarget.iou(a, AeRectangle(100, 0, 200, 100)), 0.0)
    }

    @Test fun detectionPolicySeparatesFocusFromAe() {
        fun enabled(still: Boolean = true, faceFocus: Boolean = true, af: Boolean = true, aeRegions: Boolean = true, auto: Boolean = true) =
            FaceDetectionPolicy.enabled(still, faceFocus, af, aeRegions, auto)
        assertFalse(enabled(still = false))
        assertFalse(enabled(still = false, faceFocus = false))
        // Manual exposure: detection stays on for face focus when AF or AE regions exist.
        assertTrue(enabled(auto = false))
        assertTrue(enabled(auto = false, aeRegions = false))
        assertTrue(enabled(auto = false, af = false))
        assertFalse(enabled(auto = false, af = false, aeRegions = false))
        assertFalse(enabled(faceFocus = false, auto = false))
        // Existing face AE condition is unchanged by the setting.
        assertTrue(enabled(faceFocus = false, af = false))
        assertFalse(enabled(faceFocus = false, aeRegions = false))
    }

    @Test fun stateContentIgnoresObservationTime() {
        val state = FaceDetectionState(listOf(DetectedFace(small, 1)), DetectedFace(small, 1), false, active, crop, 100, 3)
        assertTrue(state.sameContentAs(state.copy(observedAt = 900)))
        assertFalse(state.sameContentAs(null))
        assertFalse(state.sameContentAs(state.copy(userSelected = true)))
        assertFalse(state.sameContentAs(state.copy(faces = emptyList())))
        assertFalse(state.sameContentAs(state.copy(epoch = 4)))
        assertFalse(state.sameContentAs(state.copy(targetHeld = true)))
    }
}
