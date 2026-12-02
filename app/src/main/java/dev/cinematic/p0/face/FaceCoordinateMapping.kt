package dev.cinematic.p0.face

import dev.cinematic.p0.jpegrender.original.Original24PreflightGeometry
import dev.cinematic.p0.raw.DetectedFaceBox
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * Coordinate transformations for face boxes (design §2.1, §2.4).
 * Reference coordinate system: crop-applied, EXIF-oriented visible raster
 * (Original24PreflightGeometry.outputWidth x outputHeight), normalized edge-based coordinates.
 */
internal object FaceCoordinateMapping {

    /**
     * Normalize an integer bounding box from the detection input raster (detWidth x detHeight).
     * Uses separate horizontal and vertical scales to preserve aspect fidelity across floor-reduced
     * dimensions and keeps out-of-frame coordinates unclipped (design §2.2, §2.4).
     */
    fun normalizeFromDetectionRect(
        left: Int,
        top: Int,
        right: Int,
        bottom: Int,
        detWidth: Int,
        detHeight: Int,
    ): NormalizedFaceBox {
        require(detWidth > 0 && detHeight > 0) { "Detection dimensions must be positive" }
        require(right > left && bottom > top) { "Detection rect must have positive extent" }
        return NormalizedFaceBox(
            u0 = left.toFloat() / detWidth.toFloat(),
            v0 = top.toFloat() / detHeight.toFloat(),
            u1 = right.toFloat() / detWidth.toFloat(),
            v1 = bottom.toFloat() / detHeight.toFloat(),
        )
    }

    /**
     * Project a normalized box onto an arbitrary target raster using §2.4 fixed rounding:
     * top-left = floor, bottom-right = ceil, minimum width/height = 1, no frame clipping.
     */
    fun toTargetBox(box: NormalizedFaceBox, targetWidth: Int, targetHeight: Int): TargetFaceBox {
        require(targetWidth > 0 && targetHeight > 0) { "Target dimensions must be positive" }
        val x0 = floor(box.u0.toDouble() * targetWidth).toInt()
        val y0 = floor(box.v0.toDouble() * targetHeight).toInt()
        val x1 = ceil(box.u1.toDouble() * targetWidth).toInt()
        val y1 = ceil(box.v1.toDouble() * targetHeight).toInt()
        val width = max(1, x1 - x0)
        val height = max(1, y1 - y0)
        return TargetFaceBox(x0, y0, width, height)
    }

    /** Project to DetectedFaceBox (validates existing DetectedFaceMasks diagnostic bounds). */
    fun toDetectedFaceBox(box: NormalizedFaceBox, targetWidth: Int, targetHeight: Int): DetectedFaceBox {
        val target = toTargetBox(box, targetWidth, targetHeight)
        return DetectedFaceBox(target.x, target.y, target.width, target.height)
    }

    fun toDetectedFaceBoxes(
        boxes: List<NormalizedFaceBox>,
        targetWidth: Int,
        targetHeight: Int,
    ): List<DetectedFaceBox> = boxes.map { toDetectedFaceBox(it, targetWidth, targetHeight) }

    /** Edge-based box in uncropped, unoriented raw sensor coordinates. */
    data class RawSensorBox(
        val left: Double,
        val top: Double,
        val right: Double,
        val bottom: Double,
    ) {
        init {
            require(left.isFinite() && top.isFinite() && right.isFinite() && bottom.isFinite()) {
                "Raw sensor box coordinates must be finite"
            }
            require(right > left && bottom > top) { "Raw sensor box must have positive extent" }
        }
    }

    /**
     * Transform a box from raw sensor coordinates through crop (cropLeft, cropTop, sourceWidth,
     * sourceHeight) and EXIF orientation 1..8 (matching LibRaw / original_raster_sink.cpp flips)
     * into normalized visible-raster coordinates.
     */
    fun rawSensorBoxToNormalized(
        rawBox: RawSensorBox,
        geometry: Original24PreflightGeometry,
    ): NormalizedFaceBox {
        val cx0 = rawBox.left - geometry.cropLeft
        val cy0 = rawBox.top - geometry.cropTop
        val cx1 = rawBox.right - geometry.cropLeft
        val cy1 = rawBox.bottom - geometry.cropTop
        val p0 = orientPoint(cx0, cy0, geometry.sourceWidth, geometry.sourceHeight, geometry.orientation)
        val p1 = orientPoint(cx1, cy1, geometry.sourceWidth, geometry.sourceHeight, geometry.orientation)
        val vx0 = min(p0.first, p1.first)
        val vy0 = min(p0.second, p1.second)
        val vx1 = max(p0.first, p1.first)
        val vy1 = max(p0.second, p1.second)
        return NormalizedFaceBox(
            u0 = (vx0 / geometry.outputWidth).toFloat(),
            v0 = (vy0 / geometry.outputHeight).toFloat(),
            u1 = (vx1 / geometry.outputWidth).toFloat(),
            v1 = (vy1 / geometry.outputHeight).toFloat(),
        )
    }

    /** Inverse transform from normalized visible-raster coordinates back to raw sensor coordinates. */
    fun normalizedBoxToRawSensor(
        box: NormalizedFaceBox,
        geometry: Original24PreflightGeometry,
    ): RawSensorBox {
        val vx0 = box.u0.toDouble() * geometry.outputWidth
        val vy0 = box.v0.toDouble() * geometry.outputHeight
        val vx1 = box.u1.toDouble() * geometry.outputWidth
        val vy1 = box.v1.toDouble() * geometry.outputHeight
        val p0 = unorientPoint(vx0, vy0, geometry.sourceWidth, geometry.sourceHeight, geometry.orientation)
        val p1 = unorientPoint(vx1, vy1, geometry.sourceWidth, geometry.sourceHeight, geometry.orientation)
        return RawSensorBox(
            left = min(p0.first, p1.first) + geometry.cropLeft,
            top = min(p0.second, p1.second) + geometry.cropTop,
            right = max(p0.first, p1.first) + geometry.cropLeft,
            bottom = max(p0.second, p1.second) + geometry.cropTop,
        )
    }

    /**
     * EXIF Orientation 1..8 mapping from cropped (sourceWidth x sourceHeight) edge coordinates
     * to oriented visible (outputWidth x outputHeight) edge coordinates.
     * Matches LibRaw flip table in original_raster_sink.cpp: {0, 0, 1, 3, 2, 4, 6, 7, 5}.
     */
    internal fun orientPoint(
        cx: Double,
        cy: Double,
        sourceWidth: Int,
        sourceHeight: Int,
        orientation: Int,
    ): Pair<Double, Double> {
        val w = sourceWidth.toDouble()
        val h = sourceHeight.toDouble()
        return when (orientation) {
            1 -> cx to cy                 // Normal
            2 -> (w - cx) to cy           // Flip horizontal
            3 -> (w - cx) to (h - cy)     // Rotate 180
            4 -> cx to (h - cy)           // Flip vertical
            5 -> cy to cx                 // Transpose
            6 -> (h - cy) to cx           // Rotate 90 CW
            7 -> (h - cy) to (w - cx)     // Transverse
            8 -> cy to (w - cx)           // Rotate 270 CW (90 CCW)
            else -> throw IllegalArgumentException("Unsupported EXIF orientation: $orientation")
        }
    }

    internal fun unorientPoint(
        vx: Double,
        vy: Double,
        sourceWidth: Int,
        sourceHeight: Int,
        orientation: Int,
    ): Pair<Double, Double> {
        val w = sourceWidth.toDouble()
        val h = sourceHeight.toDouble()
        return when (orientation) {
            1 -> vx to vy
            2 -> (w - vx) to vy
            3 -> (w - vx) to (h - vy)
            4 -> vx to (h - vy)
            5 -> vy to vx
            6 -> vy to (h - vx)
            7 -> (w - vy) to (h - vx)
            8 -> (w - vy) to vx
            else -> throw IllegalArgumentException("Unsupported EXIF orientation: $orientation")
        }
    }
}
