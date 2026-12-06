package dev.cinematic.p0.face

import dev.cinematic.p0.gpu.GpuPreviewInputSize
import dev.cinematic.p0.jpegrender.original.Original24PreflightGeometry
import dev.cinematic.p0.raw.DetectedFaceBox
import org.junit.Assert.*
import org.junit.Test

class FaceCoordinateMappingTest {
    private fun geometry(orientation: Int): Original24PreflightGeometry {
        val rawW = 6080
        val rawH = 4064
        val cropLeft = 40
        val cropTop = 32
        val srcW = 6000
        val srcH = 4000
        val outW = if (orientation >= 5) srcH else srcW
        val outH = if (orientation >= 5) srcW else srcH
        return Original24PreflightGeometry(rawW, rawH, srcW, srcH, orientation, outW, outH, cropLeft, cropTop)
    }

    @Test fun allEightOrientationsWithCropMatchDihedralTransformAndRoundTrip() {
        // Asymmetric box in raw sensor coordinates so every dihedral symmetry is distinct.
        // Cropped coordinates: cx in [600, 1200], cy in [200, 500] within 6000 x 4000.
        val rawBox = FaceCoordinateMapping.RawSensorBox(
            left = 640.0, top = 232.0, right = 1240.0, bottom = 532.0,
        )
        val expectedVisible = mapOf(
            1 to floatArrayOf(600f / 6000f, 200f / 4000f, 1200f / 6000f, 500f / 4000f),
            2 to floatArrayOf(4800f / 6000f, 200f / 4000f, 5400f / 6000f, 500f / 4000f),
            3 to floatArrayOf(4800f / 6000f, 3500f / 4000f, 5400f / 6000f, 3800f / 4000f),
            4 to floatArrayOf(600f / 6000f, 3500f / 4000f, 1200f / 6000f, 3800f / 4000f),
            5 to floatArrayOf(200f / 4000f, 600f / 6000f, 500f / 4000f, 1200f / 6000f),
            6 to floatArrayOf(3500f / 4000f, 600f / 6000f, 3800f / 4000f, 1200f / 6000f),
            7 to floatArrayOf(3500f / 4000f, 4800f / 6000f, 3800f / 4000f, 5400f / 6000f),
            8 to floatArrayOf(200f / 4000f, 4800f / 6000f, 500f / 4000f, 5400f / 6000f),
        )
        val seenNormalized = mutableSetOf<NormalizedFaceBox>()
        for (orientation in 1..8) {
            val g = geometry(orientation)
            val norm = FaceCoordinateMapping.rawSensorBoxToNormalized(rawBox, g)
            val exp = requireNotNull(expectedVisible[orientation])
            assertEquals("orientation=$orientation u0", exp[0], norm.u0, 1e-6f)
            assertEquals("orientation=$orientation v0", exp[1], norm.v0, 1e-6f)
            assertEquals("orientation=$orientation u1", exp[2], norm.u1, 1e-6f)
            assertEquals("orientation=$orientation v1", exp[3], norm.v1, 1e-6f)
            assertTrue("orientation=$orientation should be distinct", seenNormalized.add(norm))

            val roundTripped = FaceCoordinateMapping.normalizedBoxToRawSensor(norm, g)
            assertEquals("orientation=$orientation left", rawBox.left, roundTripped.left, 1e-3)
            assertEquals("orientation=$orientation top", rawBox.top, roundTripped.top, 1e-3)
            assertEquals("orientation=$orientation right", rawBox.right, roundTripped.right, 1e-3)
            assertEquals("orientation=$orientation bottom", rawBox.bottom, roundTripped.bottom, 1e-3)
        }
    }

    @Test fun roundingRulesUseFloorTopLeftCeilBottomRightMinOneAndKeepOutOfFrame() {
        // Fractional coordinates: x0 = floor(0.1004 * 1000)=100, x1 = ceil(0.2001 * 1000)=201 -> width=101
        val fractional = NormalizedFaceBox(0.1004f, 0.2509f, 0.2001f, 0.3501f)
        val projected = FaceCoordinateMapping.toDetectedFaceBox(fractional, 1000, 1000)
        assertEquals(DetectedFaceBox(100, 250, 101, 101), projected)

        // Sub-pixel tiny box: floor(0.5001 * 10)=5, ceil(0.5002 * 10)=6 -> width=1, height=1
        // Even an ultra-tiny box landing on an exact integer boundary keeps min width/height = 1.
        val exactBoundary = NormalizedFaceBox(0.5f, 0.5f, 0.5000001f, 0.5000001f)
        val minBox = FaceCoordinateMapping.toDetectedFaceBox(exactBoundary, 10, 10)
        assertEquals(5, minBox.x)
        assertEquals(5, minBox.y)
        assertTrue(minBox.width >= 1)
        assertTrue(minBox.height >= 1)

        // Out-of-frame detection rect must NOT be clipped (develop spec "顔保護マスク", design §2.4).
        val outOfFrame = FaceCoordinateMapping.normalizeFromDetectionRect(
            left = -20, top = -10, right = 1044, bottom = 700,
            detWidth = 1024, detHeight = 682,
        )
        assertTrue(outOfFrame.u0 < 0f)
        assertTrue(outOfFrame.v0 < 0f)
        assertTrue(outOfFrame.u1 > 1f)
        assertTrue(outOfFrame.v1 > 1f)
        val target1024 = FaceCoordinateMapping.toDetectedFaceBox(outOfFrame, 1024, 682)
        assertEquals(-20, target1024.x)
        assertEquals(-10, target1024.y)
        assertEquals(1064, target1024.width)
        assertEquals(710, target1024.height)
    }

    @Test fun projectsNormalizedBoxesAcrossDetectionPreview24MpAndBandCoordinates() {
        for (orientation in listOf(1, 6)) {
            val g = geometry(orientation)
            val detSize = GpuPreviewInputSize.fit(g.outputWidth, g.outputHeight)
            val norm = FaceCoordinateMapping.normalizeFromDetectionRect(
                left = detSize.width / 4,
                top = detSize.height / 5,
                right = detSize.width / 2,
                bottom = detSize.height / 2,
                detWidth = detSize.width,
                detHeight = detSize.height,
            )
            // Preview 1024px projection
            val previewBox = FaceCoordinateMapping.toDetectedFaceBox(norm, detSize.width, detSize.height)
            assertEquals(detSize.width / 4, previewBox.x)
            assertEquals(detSize.height / 5, previewBox.y)

            // 24MP full-size projection and band-local coordinates
            val fullBox = FaceCoordinateMapping.toTargetBox(norm, g.outputWidth, g.outputHeight)
            assertTrue(fullBox.x > 0 && fullBox.y > 0)
            assertTrue(fullBox.x + fullBox.width <= g.outputWidth)
            assertTrue(fullBox.y + fullBox.height <= g.outputHeight)
            val bandOriginY = 1024
            val bandBox = fullBox.inBand(bandOriginY)
            assertEquals(fullBox.x, bandBox.x)
            assertEquals(fullBox.y - bandOriginY, bandBox.y)
            assertEquals(fullBox.width, bandBox.width)
            assertEquals(fullBox.height, bandBox.height)
        }
    }
}
