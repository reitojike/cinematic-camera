package dev.cinematic.p0

import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.IntSize
import kotlin.math.abs

/** Measure the content in its reading direction and report the footprint in Activity coordinates. */
internal fun Modifier.captureRotatedContent(angle: Float, horizontal: Boolean): Modifier =
    layout { measurable, constraints ->
        val content = measurable.measure(controlScaleTextConstraints(constraints, horizontal))
        val placement = controlScaleTextPlacement(IntSize(content.width, content.height), horizontal)
        layout(placement.size.width, placement.size.height) { content.place(placement.offset.x, placement.offset.y) }
    }.graphicsLayer { rotationZ = angle }

internal val LocalCaptureAngle = staticCompositionLocalOf { 0f }
internal val LocalCaptureHorizontal = staticCompositionLocalOf { false }

/** Sensor degrees are clockwise device orientation, not Surface rotation constants. */
data class CaptureOrientation(val sensorQuarter: Int = 0, val uiAngle: Float = 0f) {
    val surfaceRotation: Int get() = when (sensorQuarter) { 90 -> 3; 180 -> 2; 270 -> 1; else -> 0 }
    val horizontal get() = sensorQuarter == 90 || sensorQuarter == 270
    fun observe(sensorDegrees: Int): CaptureOrientation {
        if (sensorDegrees !in 0..359) return this // ORIENTATION_UNKNOWN preserves last reliable orientation.
        val distance = abs(((sensorDegrees - sensorQuarter + 540) % 360) - 180)
        if (distance <= 57) return this // 45 degree boundary + 12 degree hysteresis.
        val quarter = ((sensorDegrees + 45) / 90 * 90) % 360
        return rotateTo(quarter)
    }

    /** The Activity stays portrait; only UI elements honor the user's auto-rotate setting. */
    fun forUi(autoRotateEnabled: Boolean, previousUi: CaptureOrientation): CaptureOrientation =
        previousUi.rotateTo(if (autoRotateEnabled) sensorQuarter else 0)

    private fun rotateTo(quarter: Int): CaptureOrientation {
        val target = ((360 - quarter) % 360).toFloat()
        val delta = ((target - (uiAngle % 360) + 540) % 360) - 180
        return CaptureOrientation(quarter, uiAngle + delta)
    }
}

/** Compute a proposed update; caller commits applied only after both public setters succeed. */
data class OutputOrientation(val latest: Int = 0, val applied: Int? = null) {
    fun observe(rotation: Int): OutputOrientation {
        require(rotation in 0..3)
        return copy(latest = rotation)
    }
    fun target(photoActive: Boolean, recordingActive: Boolean): Int? =
        if (photoActive || recordingActive) null else latest
}
