package dev.cinematic.p0.photoroll

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.unit.IntSize
import dev.cinematic.p0.face.NormalizedFaceBox
import dev.cinematic.p0.gpu.GpuPresentView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class DevelopPreviewZoomTest {
    private val identity = DevelopPreviewZoom.Identity

    /** Inverse of present.frag with the view: uv = (p - (surface - fitted × s) / 2 - pan) / (fitted × s). */
    private fun presentUv(p: Offset, image: IntSize, viewport: Size, zoom: DevelopPreviewZoom): Offset {
        val fit = minOf(viewport.width / image.width, viewport.height / image.height)
        val zw = image.width * fit * zoom.scale; val zh = image.height * fit * zoom.scale
        return Offset((p.x - (viewport.width - zw) * .5f - zoom.panX) / zw, (p.y - (viewport.height - zh) * .5f - zoom.panY) / zh)
    }

    private val images = listOf(IntSize(1024, 768), IntSize(768, 1024), IntSize(886, 886))
    private val viewports = listOf(Size(1080f, 1500f), Size(1080f, 600f))

    @Test fun identityRectIsTheFitRectangleOfTheFaceFrameMapping() {
        for (image in images) for (viewport in viewports) {
            val rect = developZoomedImageRect(image, viewport.width, viewport.height, identity)
            val whole = DevelopFaceFrameMapping.boxes(DevelopFaceFrames(listOf(NormalizedFaceBox(0f, 0f, 1f, 1f)),
                image.width, image.height), viewport.width, viewport.height).single()
            assertEquals(rect.left, whole.left, 1e-3f); assertEquals(rect.top, whole.top, 1e-3f)
            assertEquals(rect.right, whole.right, 1e-3f); assertEquals(rect.bottom, whole.bottom, 1e-3f)
            assertFalse(identity.zoomed)
            assertEquals(GpuPresentView.Identity, identity.toPresentView())
        }
    }

    @Test fun pinchKeepsTheImagePointUnderTheCentroid() {
        for (image in images) for (viewport in viewports) {
            val centroid = Offset(viewport.width * .5f + 20f, viewport.height * .5f - 15f)
            val start = identity.transform(Offset(viewport.width * .5f, viewport.height * .5f), Offset.Zero, 2f, viewport, image)
            val before = presentUv(centroid, image, viewport, start)
            val next = start.transform(centroid, Offset.Zero, 1.25f, viewport, image)
            assertEquals(2.5f, next.scale, 1e-5f)
            val after = presentUv(centroid, image, viewport, next)
            val fit = minOf(viewport.width / image.width, viewport.height / image.height)
            // Same image point within 1e-3 px of the magnified image.
            val zw = image.width * fit * next.scale; val zh = image.height * fit * next.scale
            assertEquals("x $image $viewport", before.x * zw, after.x * zw, 1e-2f)
            assertEquals("y $image $viewport", before.y * zh, after.y * zh, 1e-2f)
        }
    }

    @Test fun panIsLimitedSoTheMagnifiedImageCoversTheRegionOrStaysCentred() {
        for (image in images) for (viewport in viewports) {
            val zoomed = identity.transform(Offset(viewport.width * .5f, viewport.height * .5f), Offset.Zero, 1.5f, viewport, image)
            for (pan in listOf(Offset(1e5f, 1e5f), Offset(-1e5f, -1e5f), Offset(1e5f, -1e5f))) {
                val moved = zoomed.transform(Offset.Zero, pan, 1f, viewport, image)
                val rect = developZoomedImageRect(image, viewport.width, viewport.height, moved)
                if (rect.width >= viewport.width) {
                    assertTrue("left edge stays at or left of region: $rect", rect.left <= 1e-3f)
                    assertTrue("right edge stays at or right of region: $rect", rect.right >= viewport.width - 1e-3f)
                    assertEquals(if (pan.x > 0) 0f else viewport.width - rect.width, rect.left, 1e-2f)
                } else {
                    assertEquals("narrow axis stays centred", 0f, moved.panX, 0f)
                }
                if (rect.height >= viewport.height) {
                    assertTrue(rect.top <= 1e-3f && rect.bottom >= viewport.height - 1e-3f)
                } else {
                    assertEquals(0f, moved.panY, 0f)
                }
            }
        }
    }

    @Test fun scaleStaysWithinFitAndFourTimes() {
        val image = images[0]; val viewport = viewports[0]
        val center = Offset(viewport.width * .5f, viewport.height * .5f)
        assertEquals(4f, DevelopPreviewZoom.MaxScale, 0f)
        val max = identity.transform(center, Offset.Zero, 100f, viewport, image)
        assertEquals(4f, max.scale, 0f)
        assertEquals(4f, max.transform(center, Offset.Zero, 2f, viewport, image).scale, 0f)
        // Pinching back below Fit returns exactly to Identity (no residual pan).
        assertSame(identity, max.transform(Offset(10f, 10f), Offset(30f, 30f), .01f, viewport, image))
        assertEquals(identity, identity.transform(center, Offset(50f, 50f), 1f, viewport, image))
    }

    @Test fun invalidGeometryOrInputFallsBackToIdentity() {
        val zoomed = DevelopPreviewZoom(2f, 10f, 10f)
        val image = images[0]; val viewport = viewports[0]
        assertEquals(identity, zoomed.clamped(Size(0f, 100f), image))
        assertEquals(identity, zoomed.clamped(Size(Float.NaN, 100f), image))
        assertEquals(identity, zoomed.clamped(viewport, IntSize(0, 10)))
        assertEquals(identity, DevelopPreviewZoom(Float.NaN, 0f, 0f).clamped(viewport, image))
        assertEquals(identity, identity.transform(Offset(Float.NaN, 0f), Offset.Zero, 2f, viewport, image))
        assertEquals(zoomed.clamped(viewport, image), zoomed.transform(Offset.Zero, Offset.Zero, Float.NaN, viewport, image))
        assertEquals(zoomed.clamped(viewport, image), zoomed.transform(Offset.Zero, Offset.Zero, 0f, viewport, image))
    }

    @Test fun doubleTapTogglesBetweenFitAndTwoTimesAboutTheTap() {
        val image = images[0]; val viewport = viewports[0]
        val tap = Offset(700f, 800f)
        val two = identity.toggled(tap, viewport, image)
        assertEquals(2f, two.scale, 1e-6f)
        val before = presentUv(tap, image, viewport, identity)
        val after = presentUv(tap, image, viewport, two)
        assertEquals(before.x, after.x, 1e-4f); assertEquals(before.y, after.y, 1e-4f)
        assertEquals(identity, two.toggled(tap, viewport, image))
        assertEquals(GpuPresentView(two.scale, two.panX, two.panY), two.toPresentView())
    }

    @Test fun zoomIsOfferedOnlyForTheLivePreviewWithAKnownImage() {
        assertTrue(developZoomEnabled(true, false, IntSize(1024, 768)))
        assertFalse(developZoomEnabled(false, false, IntSize(1024, 768)))
        assertFalse("initial guide image is not magnified", developZoomEnabled(true, true, IntSize(1024, 768)))
        assertFalse(developZoomEnabled(true, false, null))
        assertFalse(developZoomEnabled(true, false, IntSize(0, 768)))
    }

    @Test fun labelAndSpokenStateSayItIsThePreviewNotTheOriginal() {
        assertNull(developZoomLabel(identity))
        assertNull(developZoomSpoken(identity))
        assertEquals("プレビュー ×2.0 · 原寸ではありません", developZoomLabel(DevelopPreviewZoom(2f)))
        assertEquals("プレビュー ×3.5 · 原寸ではありません", developZoomLabel(DevelopPreviewZoom(3.46f)))
        assertEquals("プレビューを4.0倍に拡大中（原寸ではありません）", developZoomSpoken(DevelopPreviewZoom(4f)))
        assertTrue(DevelopZoomInfo.contains("最大4倍"))
        assertTrue(DevelopZoomInfo.contains("原寸の等倍ではありません"))
    }
}
