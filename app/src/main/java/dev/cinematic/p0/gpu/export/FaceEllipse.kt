package dev.cinematic.p0.gpu.export

import dev.cinematic.p0.face.FaceCoordinateMapping
import dev.cinematic.p0.face.NormalizedFaceBox
import dev.cinematic.p0.raw.DetectedFaceMasks

internal data class FaceEllipse(val cx: Float, val cy: Float, val rx: Float, val ry: Float)

/** Same selection and pixel geometry as DetectedFaceMasks, without its diagnostic raster limit. */
internal fun faceEllipses(boxes: List<NormalizedFaceBox>, width: Int, height: Int): List<FaceEllipse> =
    boxes.map { FaceCoordinateMapping.toTargetBox(it, width, height) }
        .sortedByDescending { it.width.toLong() * it.height }
        .take(DetectedFaceMasks.MAX_MASKED)
        .map {
            FaceEllipse(
                (it.x + it.width / 2.0).toFloat(), (it.y + it.height * .62).toFloat(),
                maxOf(it.width * .58, 1.0).toFloat(), maxOf(it.height * .72, 1.0).toFloat(),
            )
        }
