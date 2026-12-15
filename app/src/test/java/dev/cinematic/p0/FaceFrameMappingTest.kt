package dev.cinematic.p0

import org.junit.Assert.*
import org.junit.Test

class FaceFrameMappingTest {
    private val active = AeRectangle(0, 0, 4000, 3000)
    private val face = DetectedFace(AeRectangle(400, 300, 800, 700), id = 1)
    private val other = DetectedFace(AeRectangle(2000, 1000, 2400, 1400), id = 2)
    /** Landscape sensor shown unrotated at 1/4 scale. */
    private val scale = floatArrayOf(.25f, 0f, 0f, 0f, .25f, 0f, 0f, 0f, 1f)
    /** Portrait display: sensor rotated 90 degrees clockwise into a 750x1000 view at 1/4 scale. */
    private val portrait = floatArrayOf(0f, -.25f, 750f, .25f, 0f, 0f, 0f, 0f, 1f)

    private fun state(faces: List<DetectedFace>, target: DetectedFace?, basis: AeRectangle? = active) =
        FaceDetectionState(faces, target, userSelected = false, basis = basis, crop = null, observedAt = 0L, epoch = 1)

    @Test fun scalesAndAddsPreviewTop() {
        val boxes = FaceFrameMapping.boxes(state(listOf(face), face), scale, 1000f, 750f, previewTop = 50f)
        assertEquals(listOf(FaceFrameBox(100f, 125f, 200f, 225f, selected = true)), boxes)
    }

    @Test fun rotatedSensorStillGivesAnAxisAlignedFrame() {
        val boxes = FaceFrameMapping.boxes(state(listOf(face), face), portrait, 750f, 1000f, previewTop = 0f)
        assertEquals(listOf(FaceFrameBox(575f, 100f, 675f, 200f, selected = true)), boxes)
    }

    @Test fun targetIsEmphasizedAndDrawnLast() {
        val boxes = FaceFrameMapping.boxes(state(listOf(face, other), face), scale, 1000f, 750f, previewTop = 0f)
        assertEquals(listOf(false, true), boxes.map { it.selected })
        assertEquals(FaceFrameBox(500f, 250f, 600f, 350f, selected = false), boxes[0])
        assertEquals(FaceFrameBox(100f, 75f, 200f, 175f, selected = true), boxes[1])
    }

    @Test fun noTargetDrawsAllFacesQuietly() {
        val boxes = FaceFrameMapping.boxes(state(listOf(face, other), null), scale, 1000f, 750f, previewTop = 0f)
        assertEquals(2, boxes.size)
        assertTrue(boxes.none { it.selected })
    }

    @Test fun heldTargetMissingFromTheFacesIsStillDrawn() {
        val boxes = FaceFrameMapping.boxes(state(listOf(other), face), scale, 1000f, 750f, previewTop = 0f)
        assertEquals(listOf(false, true), boxes.map { it.selected })
    }

    @Test fun nonZeroActiveArrayOriginAlignsBasisIntoSensorToViewMatrix() {
        val pixelActive = AeRectangle(50, 40, 4050, 3040)
        // CameraX builds sensorToView from RectF(active), so (50, 40)..(4050, 3040) maps to (0, 0)..(1000, 750).
        val offsetScale = floatArrayOf(.25f, 0f, -12.5f, 0f, .25f, -10f, 0f, 0f, 1f)
        val expected = listOf(FaceFrameBox(100f, 75f, 200f, 175f, selected = true))

        // Active-array basis: Face.getBounds() is relative to (50, 40), so the physical face at (450, 340) is (400, 300).
        val activeFace = DetectedFace(AeRectangle(400, 300, 800, 700))
        assertEquals(expected, FaceFrameMapping.boxes(state(listOf(activeFace), activeFace, pixelActive), offsetScale, 1000f, 750f, 0f))

        // Pre-correction basis at (0, 0): the same physical face is reported at (450, 340); the active offset must apply once.
        val zeroOriginPreCorrection = AeRectangle(0, 0, 4100, 3080)
        val preCorrectionFace = DetectedFace(AeRectangle(450, 340, 850, 740))
        assertEquals(expected,
            FaceFrameMapping.boxes(state(listOf(preCorrectionFace), preCorrectionFace, zeroOriginPreCorrection), offsetScale, 1000f, 750f, 0f))

        // Pre-correction basis with its own non-zero origin (10, 20): the same physical face is reported at (440, 320).
        val offsetPreCorrection = AeRectangle(10, 20, 4110, 3100)
        val offsetPreCorrectionFace = DetectedFace(AeRectangle(440, 320, 840, 720))
        assertEquals(expected,
            FaceFrameMapping.boxes(state(listOf(offsetPreCorrectionFace), offsetPreCorrectionFace, offsetPreCorrection), offsetScale, 1000f, 750f, 0f))

        // Without a basis origin, face coordinates are passed to the matrix as is.
        assertEquals(listOf(FaceFrameBox(87.5f, 65f, 187.5f, 165f, selected = true)),
            FaceFrameMapping.boxes(state(listOf(activeFace), activeFace, basis = null), offsetScale, 1000f, 750f, 0f))
    }

    @Test fun nonZeroActiveArrayOriginWithPortraitRotationMapsConsistently() {
        val pixelActive = AeRectangle(50, 40, 4050, 3040)
        val offsetPreCorrection = AeRectangle(10, 20, 4110, 3100)
        // Portrait 90 deg CW at 1/4 scale from RectF(50, 40, 4050, 3040) into 750x1000.
        val offsetPortrait = floatArrayOf(0f, -.25f, 760f, .25f, 0f, -12.5f, 0f, 0f, 1f)
        val expected = listOf(FaceFrameBox(575f, 100f, 675f, 200f, selected = true))

        val activeFace = DetectedFace(AeRectangle(400, 300, 800, 700))
        val preCorrectionFace = DetectedFace(AeRectangle(440, 320, 840, 720))
        assertEquals(expected,
            FaceFrameMapping.boxes(state(listOf(activeFace), activeFace, pixelActive), offsetPortrait, 750f, 1000f, 0f))
        assertEquals(expected,
            FaceFrameMapping.boxes(state(listOf(preCorrectionFace), preCorrectionFace, offsetPreCorrection), offsetPortrait, 750f, 1000f, 0f))
    }

    @Test fun framesAreClippedToTheViewAndDroppedWhenOutside() {
        val edge = DetectedFace(AeRectangle(3800, 2900, 4200, 3200))
        val outside = DetectedFace(AeRectangle(4100, 0, 4400, 300))
        val boxes = FaceFrameMapping.boxes(state(listOf(edge, outside), null), scale, 1000f, 750f, previewTop = 10f)
        assertEquals(listOf(FaceFrameBox(950f, 735f, 1000f, 760f, selected = false)), boxes)
    }

    @Test fun nothingIsDrawnWithoutStateMatrixOrSize() {
        val s = state(listOf(face), face)
        assertTrue(FaceFrameMapping.boxes(null, scale, 1000f, 750f, 0f).isEmpty())
        assertTrue(FaceFrameMapping.boxes(s, null, 1000f, 750f, 0f).isEmpty())
        assertTrue(FaceFrameMapping.boxes(s, FloatArray(6), 1000f, 750f, 0f).isEmpty())
        assertTrue(FaceFrameMapping.boxes(s, scale, 0f, 750f, 0f).isEmpty())
        assertTrue(FaceFrameMapping.boxes(s, scale.copyOf().also { it[0] = Float.NaN }, 1000f, 750f, 0f).isEmpty())
        val empty = DetectedFace(AeRectangle(10, 10, 10, 20))
        assertTrue(FaceFrameMapping.boxes(state(listOf(empty), null), scale, 1000f, 750f, 0f).isEmpty())
    }

    @Test fun visibleOnlyForStillWithTheSettingOnAndNoPanelOrRecording() {
        assertTrue(FaceFrameMapping.visible(CaptureMode.STILL, true, true, CapturePanel.NONE, false))
        assertFalse(FaceFrameMapping.visible(CaptureMode.CINE, true, true, CapturePanel.NONE, false))
        assertFalse(FaceFrameMapping.visible(CaptureMode.STILL, false, true, CapturePanel.NONE, false))
        assertFalse(FaceFrameMapping.visible(CaptureMode.STILL, true, false, CapturePanel.NONE, false))
        assertFalse(FaceFrameMapping.visible(CaptureMode.STILL, true, true, CapturePanel.NONE, true))
        for (panel in CapturePanel.entries.filter { it != CapturePanel.NONE })
            assertFalse(FaceFrameMapping.visible(CaptureMode.STILL, true, true, panel, false))
    }

    @Test fun sensorPointToBasisMatchesBoxesOriginForPreCorrectionTapHitTesting() {
        val offsetPreCorrection = AeRectangle(10, 20, 4110, 3100)
        // Face reported relative to pre-correction origin (10, 20): physical sensor coords are (450, 340)..(850, 740).
        val preCorrectionFace = DetectedFace(AeRectangle(440, 320, 840, 720), id = 3)
        val tracker = FaceFocusTarget()
        tracker.observe(0, offsetPreCorrection, offsetPreCorrection, listOf(preCorrectionFace))

        // Inside the physical box (near right/bottom edge) maps back inside the basis-relative face.
        val inside = requireNotNull(FaceFrameMapping.sensorPointToBasis(849.5f, 739.5f, offsetPreCorrection))
        assertEquals(839 to 719, inside)
        assertEquals(preCorrectionFace, tracker.selectAt(10, inside.first, inside.second))

        // Just outside the physical left/top edge maps outside even near zero (floor, not truncating toward zero).
        val outsideLeft = requireNotNull(FaceFrameMapping.sensorPointToBasis(449.5f, 500f, offsetPreCorrection))
        assertEquals(439 to 480, outsideLeft)
        assertNull(tracker.selectAt(20, outsideLeft.first, outsideLeft.second))

        // Negative delta floors to -1 rather than truncating to 0.
        assertEquals(-1 to -1, FaceFrameMapping.sensorPointToBasis(9.5f, 19.5f, offsetPreCorrection))
        // Null basis keeps zero shift; non-finite coordinates are rejected.
        assertEquals(100 to 200, FaceFrameMapping.sensorPointToBasis(100.9f, 200.1f, null))
        assertNull(FaceFrameMapping.sensorPointToBasis(Float.NaN, 100f, offsetPreCorrection))
        assertNull(FaceFrameMapping.sensorPointToBasis(100f, Float.POSITIVE_INFINITY, offsetPreCorrection))
    }
}
