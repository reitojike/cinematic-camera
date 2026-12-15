package dev.cinematic.p0

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp

/** One face frame in the coordinates of the preview container (pixels, previewTop already added). */
internal data class FaceFrameBox(val left: Float, val top: Float, val right: Float, val bottom: Float, val selected: Boolean)

/**
 * Maps preview faces from sensor coordinates to the preview container.
 *
 * The matrix is `PreviewView.getSensorToViewTransform()` read as `Matrix.getValues` (row-major 3x3).
 * CameraX builds that matrix from `SENSOR_INFO_ACTIVE_ARRAY_SIZE` as a `Rect`, so its source is the
 * full pixel array coordinate space (any non-zero active array top-left offset is already handled by
 * the matrix). `Face.getBounds()` is reported relative to the top-left of [FaceDetectionState.basis]
 * (the active array, or the pre-correction array when distortion correction is off), so adding
 * `(basis.left, basis.top)` aligns faces to the matrix's sensor origin (distortion itself is not
 * undone). The result is in PreviewView pixels; [previewTop] is the PreviewView's top padding inside
 * the container, added like the tap focus frame does. Frames are display elements: they are never
 * rotated.
 */
internal object FaceFrameMapping {
    fun visible(mode: CaptureMode, faceFocus: Boolean, bound: Boolean, panel: CapturePanel, recordingBusy: Boolean): Boolean =
        mode == CaptureMode.STILL && faceFocus && bound && panel == CapturePanel.NONE && !recordingBusy

    fun boxes(
        state: FaceDetectionState?,
        sensorToView: FloatArray?,
        viewWidth: Float,
        viewHeight: Float,
        previewTop: Float,
    ): List<FaceFrameBox> {
        if (state == null || sensorToView == null || sensorToView.size != 9 || sensorToView.any { !it.isFinite() }) return emptyList()
        if (!(viewWidth > 0f && viewHeight > 0f && previewTop.isFinite())) return emptyList()
        val shiftX = state.basis?.left ?: 0
        val shiftY = state.basis?.top ?: 0
        val target = state.target
        // The target is drawn last (on top) and also while it is briefly held after being lost.
        val ordered = state.faces.filter { it != target }.map { it to false } + listOfNotNull(target?.let { it to true })
        return ordered.mapNotNull { (face, selected) ->
            map(face.bounds, shiftX, shiftY, sensorToView, viewWidth, viewHeight)?.let { (l, t, r, b) ->
                FaceFrameBox(l, t + previewTop, r, b + previewTop, selected)
            }
        }
    }

    /** Maps the four corners and returns the axis-aligned bounds clipped to the view, or null when nothing is visible. */
    private fun map(rect: AeRectangle, shiftX: Int, shiftY: Int, m: FloatArray, width: Float, height: Float): List<Float>? {
        if (rect.width <= 0 || rect.height <= 0) return null
        val xs = FloatArray(4)
        val ys = FloatArray(4)
        val left = (rect.left + shiftX).toFloat()
        val top = (rect.top + shiftY).toFloat()
        val right = (rect.right + shiftX).toFloat()
        val bottom = (rect.bottom + shiftY).toFloat()
        listOf(left to top, right to top, right to bottom, left to bottom).forEachIndexed { i, (x, y) ->
            val w = m[6] * x + m[7] * y + m[8]
            if (!(w.isFinite() && w != 0f)) return null
            xs[i] = (m[0] * x + m[1] * y + m[2]) / w
            ys[i] = (m[3] * x + m[4] * y + m[5]) / w
        }
        val l = xs.min().coerceAtLeast(0f)
        val t = ys.min().coerceAtLeast(0f)
        val r = xs.max().coerceAtMost(width)
        val b = ys.max().coerceAtMost(height)
        if (!(l < r && t < b)) return null
        return listOf(l, t, r, b)
    }

    /**
     * Converts a sensor-space point (from inverting `PreviewView.getSensorToViewTransform()`) into
     * coordinates relative to [basis] so it aligns with `Face.getBounds()` (inverse of [boxes]).
     */
    fun sensorPointToBasis(sensorX: Float, sensorY: Float, basis: AeRectangle?): Pair<Int, Int>? {
        if (!sensorX.isFinite() || !sensorY.isFinite()) return null
        val shiftX = basis?.left ?: 0
        val shiftY = basis?.top ?: 0
        return kotlin.math.floor((sensorX - shiftX).toDouble()).toInt() to
            kotlin.math.floor((sensorY - shiftY).toDouble()).toInt()
    }
}

/** Draws face frames; the target is emphasized and the other faces are drawn quietly. */
@Composable
internal fun FaceFrameOverlay(boxes: List<FaceFrameBox>, modifier: Modifier = Modifier) {
    Canvas(modifier) {
        val selectedStroke = Stroke(1.5.dp.toPx())
        val otherStroke = Stroke(1.dp.toPx())
        for (box in boxes) {
            drawRect(
                color = if (box.selected) CaptureDesign.Text else CaptureDesign.Muted.copy(alpha = .7f),
                topLeft = Offset(box.left, box.top),
                size = Size(box.right - box.left, box.bottom - box.top),
                style = if (box.selected) selectedStroke else otherStroke,
            )
        }
    }
}
