package dev.cinematic.p0

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

internal object CompositionGridMapping {
    fun visible(permission: Boolean, enabled: Boolean, bound: Boolean, panel: CapturePanel) =
        permission && enabled && bound && panel == CapturePanel.NONE

    fun aspect(width: Int, height: Int, rotation: Int): Pair<Int, Int>? = when {
        width <= 0 || height <= 0 -> null
        rotation == 90 || rotation == 270 -> height to width
        rotation == 0 || rotation == 180 -> width to height
        else -> null
    }

    fun bounds(width: Float, height: Float, crop: Pair<Int, Int>?, previewTop: Float): Rect? {
        if (crop == null || crop.first <= 0 || crop.second <= 0 ||
            !width.isFinite() || width <= 0 || !height.isFinite() || height <= 0 ||
            !previewTop.isFinite() || previewTop < 0) return null
        val (w, h) = CaptureLayout.fit(width, height, crop.first.toFloat(), crop.second.toFloat())
        val left = (width - w) / 2
        val top = previewTop + (height - h) / 2
        return Rect(left, top, left + w, top + h)
    }

    fun division(rect: Rect, index: Int) =
        Offset(rect.left + rect.width * index / 3, rect.top + rect.height * index / 3)
}

@Composable
internal fun CompositionGridOverlay(crop: Pair<Int, Int>?, previewTop: Dp, modifier: Modifier) {
    Canvas(modifier) {
        // Match the integer padding applied to the sibling AndroidView.
        val top = previewTop.roundToPx().toFloat()
        val rect = CompositionGridMapping.bounds(size.width, size.height - top, crop, top) ?: return@Canvas
        val color = CaptureDesign.Text.copy(alpha = 0.35f)
        val stroke = 1.dp.toPx()
        for (index in 1..2) {
            val point = CompositionGridMapping.division(rect, index)
            drawLine(color, Offset(point.x, rect.top), Offset(point.x, rect.bottom), stroke)
            drawLine(color, Offset(rect.left, point.y), Offset(rect.right, point.y), stroke)
        }
    }
}
