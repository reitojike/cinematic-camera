package dev.cinematic.p0.photoedit

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

/** UI coordinates only. The caller supplies the agreed range/step; this is not a render recipe. */
internal data class PhotoEditScale(val minimum: Double, val maximum: Double, val tapStep: Double) {
    val span get() = maximum - minimum

    init {
        require(minimum.isFinite() && maximum.isFinite() && minimum < maximum && span.isFinite())
        require(tapStep.isFinite() && tapStep > 0.0 && tapStep <= span)
        require(minimum + tapStep > minimum && maximum - tapStep < maximum)
    }

    fun contains(value: Double) = value.isFinite() && value in minimum..maximum

    val lastDetent get() = ceil(detentPosition(maximum) - 1e-9).toInt()

    fun detentPosition(value: Double) = (value - minimum) / tapStep

    fun detentValue(index: Int): Double {
        // Anchor the grid at zero when the minimum is an integral number of steps from it.
        val offset = (minimum / tapStep).roundToInt()
        val value = if (abs(minimum / tapStep - offset) <= 1e-9) {
            (index + offset).toDouble() / (1.0 / tapStep)
        } else {
            minimum + index * tapStep
        }
        return value.coerceIn(minimum, maximum)
    }

    fun quantize(value: Double) = detentValue(detentPosition(value).roundToInt())

    fun step(value: Double, direction: Int): Double? {
        if (!contains(value) || direction != -1 && direction != 1) return null
        val next = (value + direction * tapStep).coerceIn(minimum, maximum)
        return next.takeIf { it != value }
    }

    fun detentStep(value: Double, direction: Int): Double? {
        if (!contains(value) || direction != -1 && direction != 1) return null
        val position = detentPosition(value)
        val nearest = position.roundToInt()
        val onGrid = abs(position - nearest) <= 1e-9
        val index = when {
            onGrid -> nearest + direction
            direction > 0 -> ceil(position).toInt()
            else -> floor(position).toInt()
        }
        if (index !in 0..lastDetent || direction > 0 && value == maximum ||
            direction < 0 && value == minimum) return null
        return detentValue(index)
    }

    fun fraction(value: Double): Double {
        require(contains(value))
        return ((value - minimum) / span).coerceIn(0.0, 1.0)
    }

    fun atFraction(fraction: Double): Double {
        require(fraction.isFinite())
        if (fraction <= 0.0) return minimum
        if (fraction >= 1.0) return maximum
        return (minimum + fraction.coerceIn(0.0, 1.0) * span).coerceIn(minimum, maximum)
    }
}

internal sealed interface PhotoEditBarInput {
    data class RelativeDrag(val fractionDelta: Double) : PhotoEditBarInput
    data class Step(val direction: Int) : PhotoEditBarInput
    data class DetentStep(val direction: Int) : PhotoEditBarInput
    data class SetValue(val value: Double) : PhotoEditBarInput
}

internal data class PhotoEditBarUpdate(val input: PhotoEditBarInput? = null, val consume: Boolean = false, val completed: Boolean = false)

/**
 * One pointer, relative horizontal drag, or a single +/- tap beside the thumb. A tap never seeks.
 * A vertical scroll, consumed event, extra pointer or caller invalidation cancels the gesture.
 * Shared by the Compose adapter and pure input tests; it owns no photo, job or persistent state.
 */
internal class PhotoEditBarGesture(
    scale: PhotoEditScale,
    startValue: Double,
    private val downX: Float,
    private val downY: Float,
    trackLeft: Float,
    private val trackWidth: Float,
    private val touchSlop: Float,
    thumbRadius: Float,
) {
    private var dragging = false
    private var previousX = downX
    private val tapDirection: Int
    var ended = false
        private set

    init {
        require(scale.contains(startValue))
        require(listOf(downX, downY, trackLeft, trackWidth, touchSlop, thumbRadius).all { it.isFinite() })
        require(trackWidth > 0f && touchSlop >= 0f && thumbRadius >= 0f)
        val thumbX = trackLeft + trackWidth / 2
        tapDirection = when {
            downX < thumbX - thumbRadius -> -1
            downX > thumbX + thumbRadius -> 1
            else -> 0
        }
    }

    fun update(x: Float, y: Float, pressed: Boolean, allowed: Boolean): PhotoEditBarUpdate {
        if (ended) return PhotoEditBarUpdate()
        if (!allowed || !x.isFinite() || !y.isFinite()) {
            ended = true
            return PhotoEditBarUpdate()
        }
        val dx = x.toDouble() - downX
        val dy = y.toDouble() - downY
        if (!dragging && abs(dy) > touchSlop && abs(dy) >= abs(dx)) {
            ended = true
            return PhotoEditBarUpdate()
        }
        if (!dragging && abs(dx) > touchSlop) dragging = true
        if (!pressed) ended = true
        if (dragging) {
            // Only pointer motion is retained. The dispatcher applies each delta to the actual owner's draft.
            // Advance even at an endpoint, so outward motion is discarded rather than retraced on reversal.
            val fractionDelta = -(x.toDouble() - previousX) / trackWidth
            previousX = x
            val input = fractionDelta.takeIf { it != 0.0 }?.let { PhotoEditBarInput.RelativeDrag(it) }
            return PhotoEditBarUpdate(input, consume = true, completed = !pressed)
        }
        if (pressed) return PhotoEditBarUpdate()
        return PhotoEditBarUpdate(tapDirection.takeIf { it != 0 }?.let { PhotoEditBarInput.Step(it) }, consume = true, completed = true)
    }
}

/** Neighbour values stay centred on the continuous draft; endpoints have empty slots. */
internal fun photoEditRulerValues(scale: PhotoEditScale, value: Double, visibleCount: Int): List<Double?> {
    require(scale.contains(value) && visibleCount in listOf(1, 3, 5))
    return (-(visibleCount / 2)..(visibleCount / 2)).map { offset ->
        val candidate = value + offset * scale.tapStep
        candidate.takeIf { scale.contains(it) }
    }
}
