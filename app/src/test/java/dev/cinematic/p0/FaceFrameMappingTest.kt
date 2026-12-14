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

    private fun state(faces: List<DetectedFace>, target: DetectedFace?, basis: AeRectangle? = active,
        activeArray: AeRectangle? = active) =
        FaceDetectionState(faces, target, userSelected = false, basis = basis, crop = null, observedAt = 0L, epoch = 1,
            active = activeArray)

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

    @Test fun preCorrectionFacesAreShiftedIntoTheActiveArray() {
        val pixelActive = AeRectangle(50, 40, 4050, 3040)
        val preCorrection = AeRectangle(0, 0, 4100, 3080)
        // The same physical face reported relative to the pre-correction array.
        val shifted = DetectedFace(AeRectangle(450, 340, 850, 740))
        val boxes = FaceFrameMapping.boxes(state(listOf(shifted), shifted, preCorrection, pixelActive), scale, 1000f, 750f, 0f)
        assertEquals(listOf(FaceFrameBox(100f, 75f, 200f, 175f, selected = true)), boxes)
        // Without the active array no shift is possible; the basis is used as is.
        val unshifted = FaceFrameMapping.boxes(state(listOf(shifted), shifted, preCorrection, null), scale, 1000f, 750f, 0f)
        assertEquals(listOf(FaceFrameBox(112.5f, 85f, 212.5f, 185f, selected = true)), unshifted)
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
}
