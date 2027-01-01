package dev.cinematic.p0.face

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FaceBoxComparisonTest {
    private val box = NormalizedFaceBox(0f, 0f, .5f, .25f)
    private val right = NormalizedFaceBox(.5f, 0f, 1f, .25f)

    @Test fun identical() {
        val result = FaceBoxComparison.compare(listOf(box), listOf(box))
        assertEquals(FaceBoxComparison.Match(0, 0, 1.0, 0.0, 0.0), result.pairs.single())
        assertTrue(result.passed)
    }

    @Test fun translationUsesCaptureDimensions() {
        val shifted = NormalizedFaceBox(.0625f, .015625f, .5625f, .265625f)
        val result = FaceBoxComparison.compare(listOf(box), listOf(shifted))
        val pair = result.pairs.single()
        assertEquals(105.0 / 151, pair.iou, 1e-9)
        assertEquals(.125, pair.dx, 0.0)
        assertEquals(.0625, pair.dy, 0.0)
        assertFalse(result.passed)
    }

    @Test fun inclusiveLimitsAreIndependent() {
        val limit = FaceBoxComparison.Match(0, 0, .75, .10, .10)
        assertTrue(limit.passed)
        assertFalse(limit.copy(iou = .749).passed)
        assertFalse(limit.copy(dx = .101).passed)
        assertFalse(limit.copy(dy = .101).passed)
    }

    @Test fun extraDetectionFails() {
        val result = FaceBoxComparison.compare(listOf(box), listOf(box, right))
        assertFalse(result.countsEqual)
        assertEquals(1, result.unmatchedB)
        assertFalse(result.passed)
    }

    @Test fun highestOverlapWinsBeforeEarlierCandidates() {
        val near = box.copy(u0 = .03125f, u1 = .53125f)
        val result = FaceBoxComparison.compare(listOf(box, near), listOf(near, box))
        assertEquals(listOf(1, 0), result.pairs.map { it.b })
        assertTrue(result.passed)
    }

    @Test fun touchingEdgesDoNotMatchEvenWithEqualCounts() {
        val result = FaceBoxComparison.compare(listOf(box), listOf(right))
        assertTrue(result.pairs.isEmpty())
        assertTrue(result.countsEqual)
        assertEquals(1, result.unmatchedA)
        assertEquals(1, result.unmatchedB)
        assertFalse(result.passed)
        assertFalse(FaceBoxComparison.compare(emptyList(), emptyList()).passed)
    }
}
