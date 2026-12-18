package dev.cinematic.p0.gpu.export

import dev.cinematic.p0.face.FaceCoordinateMapping
import dev.cinematic.p0.face.NormalizedFaceBox
import dev.cinematic.p0.raw.DetectedFaceMasks
import dev.cinematic.p0.raw.FaceMask
import dev.cinematic.p0.raw.LinearSrgbImage
import dev.cinematic.p0.raw.StageClearProtections
import kotlin.math.abs
import kotlin.math.sqrt
import org.junit.Assert.*
import org.junit.Test

class FaceEllipseTest {
    private val w = 257
    private val h = 319
    private val rgb = floatArrayOf(.52f, .13f, .14f)
    private val image = LinearSrgbImage(w, h, FloatArray(w * h * 3) { rgb[it % 3] })

    private fun preview(boxes: List<NormalizedFaceBox>) = DetectedFaceMasks.fromBoxes(
        w, h, FaceCoordinateMapping.toDetectedFaceBoxes(boxes, w, h))

    // JVM model of highp length(vec2) at band-local fragment centers.
    private fun export(boxes: List<NormalizedFaceBox>, rows: Int): FaceMask {
        val faces = faceEllipses(boxes, w, h)
        val weights = FloatArray(w * h)
        for (origin in 0 until h step rows) {
            for (y in 0 until minOf(rows, h - origin)) for (x in 0 until w) {
                weights[(origin + y) * w + x] = faces.maxOfOrNull {
                    val dx = (x + .5f - it.cx) / it.rx
                    val dy = (origin + y + .5f - it.cy) / it.ry
                    ((1.25f - sqrt(dx * dx + dy * dy)) / .35f).coerceIn(0f, 1f)
                } ?: 0f
            }
        }
        return FaceMask(w, h, weights)
    }

    private fun cap(mask: FaceMask) = StageClearProtections.skinChromaCap(image, mask).copyPixels()

    @Test fun overlappingFacesMatchReferenceIncludingFeatherAndPartialLastBand() {
        val boxes = listOf(NormalizedFaceBox(-.1f, .05f, .45f, .52f),
            NormalizedFaceBox(.29f, .33f, .8f, .95f))
        val mask = preview(boxes)
        val reference = cap(mask)
        val zero = cap(preview(emptyList()))
        val effect = reference.indices.maxOf { abs(reference[it] - zero[it]) }
        assertTrue(effect > .001f)
        for (rows in listOf(64, 256)) {
            val analytic = export(boxes, rows)
            val actual = cap(analytic)
            val maskError = (0 until w * h).maxOf { abs(mask[it] - analytic[it]) }
            val error = reference.indices.maxOf { abs(reference[it] - actual[it]) }
            println("rows=$rows maxMask=$maskError maxLinearRgb=$error maxEffect=$effect")
            assertTrue(maskError <= 2e-6f)
            assertTrue(error <= 2e-6f)
        }
    }

    @Test fun noFacesPreserveExistingZeroMaskRoundTrip() {
        val baseline = cap(FaceMask(w, h, FloatArray(w * h)))
        assertArrayEquals(baseline, cap(preview(emptyList())), 0f)
        assertArrayEquals(baseline, cap(export(emptyList(), 64)), 0f)
    }

    @Test fun fullSizeUsesLargestSixWithoutDiagnosticClipping() {
        val small = NormalizedFaceBox(0f, 0f, .01f, .01f)
        val large = NormalizedFaceBox(.75f, .25f, 1.125f, .75f)
        val faces = faceEllipses(listOf(small) + List(6) { large }, 6000, 4000)
        assertEquals(List(6) { FaceEllipse(5625f, 2240f, 1305f, 1440f) }, faces)
    }
}
