package dev.cinematic.p0.photoroll

import androidx.compose.runtime.Immutable
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.unit.IntSize
import dev.cinematic.p0.gpu.GpuPresentView
import java.util.Locale

/**
 * Display-only magnification of the develop preview (the GPU input of at most 1024 px on the long side,
 * never the full-resolution original). [scale] is relative to Fit; [panX]/[panY] move the image centre
 * away from the visible region's centre, in visible-region pixels (portrait screen coordinates).
 * It never changes saved output, committed values or the "未反映" judgement.
 */
@Immutable
internal data class DevelopPreviewZoom(val scale: Float = 1f, val panX: Float = 0f, val panY: Float = 0f) {
    val zoomed: Boolean get() = scale > 1f + ZoomedEpsilon

    /**
     * Zooms by [zoomChange] about [centroid] (visible-region px) so the image point under it stays put,
     * then moves by [panChange] and keeps the magnified image covering the visible region.
     */
    fun transform(centroid: Offset, panChange: Offset, zoomChange: Float, viewport: Size, image: IntSize): DevelopPreviewZoom {
        if (!validGeometry(viewport, image) || !centroid.finite() || !panChange.finite() || !zoomChange.isFinite() ||
            zoomChange <= 0f) return clamped(viewport, image)
        val current = clamped(viewport, image)
        val nextScale = (current.scale * zoomChange).coerceIn(1f, MaxScale)
        val applied = nextScale / current.scale
        val cx = centroid.x - viewport.width * .5f
        val cy = centroid.y - viewport.height * .5f
        return DevelopPreviewZoom(nextScale,
            cx + (current.panX - cx) * applied + panChange.x,
            cy + (current.panY - cy) * applied + panChange.y).clamped(viewport, image)
    }

    /** Scale in [1, MaxScale]; on each axis the magnified image covers the region, or is centred when smaller. */
    fun clamped(viewport: Size, image: IntSize): DevelopPreviewZoom {
        if (!validGeometry(viewport, image) || !(scale.isFinite() && panX.isFinite() && panY.isFinite())) return Identity
        val nextScale = scale.coerceIn(1f, MaxScale)
        if (nextScale <= 1f + ZoomedEpsilon) return Identity
        val fitted = developFittedSize(image, viewport.width, viewport.height)
        val limitX = ((fitted.width * nextScale - viewport.width) * .5f).coerceAtLeast(0f)
        val limitY = ((fitted.height * nextScale - viewport.height) * .5f).coerceAtLeast(0f)
        val next = DevelopPreviewZoom(nextScale, panX.coerceIn(-limitX, limitX), panY.coerceIn(-limitY, limitY))
        return if (next == this) this else next
    }

    /** Double tap: back to Fit when magnified, otherwise [DoubleTapScale] about the tapped point. */
    fun toggled(at: Offset, viewport: Size, image: IntSize): DevelopPreviewZoom =
        if (zoomed) Identity else Identity.transform(at, Offset.Zero, DoubleTapScale, viewport, image)

    fun toPresentView(): GpuPresentView = if (zoomed) GpuPresentView(scale, panX, panY) else GpuPresentView.Identity

    companion object {
        val Identity = DevelopPreviewZoom()
        /** Fit × 4, fixed (decided 2026-12-20). */
        const val MaxScale = 4f
        const val DoubleTapScale = 2f
        private const val ZoomedEpsilon = 1e-3f

        private fun validGeometry(viewport: Size, image: IntSize): Boolean =
            image.width > 0 && image.height > 0 && viewport.width.isFinite() && viewport.height.isFinite() &&
                viewport.width > 0f && viewport.height > 0f
    }
}

private fun Offset.finite(): Boolean = x.isFinite() && y.isFinite()

/** Fit of `display/present.frag` (rotation 0): `imageSize × min(surfaceW/imageW, visibleH/imageH)`. */
internal fun developFittedSize(image: IntSize, surfaceWidth: Float, visibleHeight: Float): Size {
    val scale = minOf(surfaceWidth / image.width, visibleHeight / image.height)
    return Size(image.width * scale, image.height * scale)
}

/**
 * The magnified image rectangle in visible-region px, the same mapping as `display/present.frag`:
 * `origin = (viewport - fitted × scale) / 2 + pan`. With [DevelopPreviewZoom.Identity] this is the Fit rectangle.
 */
internal fun developZoomedImageRect(image: IntSize, surfaceWidth: Float, visibleHeight: Float, zoom: DevelopPreviewZoom): Rect {
    val fitted = developFittedSize(image, surfaceWidth, visibleHeight)
    val width = fitted.width * zoom.scale
    val height = fitted.height * zoom.scale
    val left = (surfaceWidth - width) * .5f + zoom.panX
    val top = (visibleHeight - height) * .5f + zoom.panY
    return Rect(left, top, left + width, top + height)
}

/** Zoom gestures need a known image and the live GPU preview; the initial guide image is a different (Compose) image. */
internal fun developZoomEnabled(compareEnabled: Boolean, showingInitialGuide: Boolean, image: IntSize?): Boolean =
    compareEnabled && !showingInitialGuide && image != null && image.width > 0 && image.height > 0

/** On-screen label while magnified; null at Fit. Says it is the preview, not the original at 100 %. */
internal fun developZoomLabel(zoom: DevelopPreviewZoom): String? =
    if (zoom.zoomed) "プレビュー ×${developZoomFactor(zoom)} · 原寸ではありません" else null

/** Spoken state while magnified; null at Fit. */
internal fun developZoomSpoken(zoom: DevelopPreviewZoom): String? =
    if (zoom.zoomed) "プレビューを${developZoomFactor(zoom)}倍に拡大中（原寸ではありません）" else null

private fun developZoomFactor(zoom: DevelopPreviewZoom): String = String.format(Locale.ROOT, "%.1f", zoom.scale)
