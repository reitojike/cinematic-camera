package dev.cinematic.p0

import androidx.compose.ui.geometry.Offset
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.round
import kotlin.math.sign

/**
 * Shared touch-slop and initial-drag policy for arc dials.
 */
internal enum class ArcDialSlopMode {
    /**
     * Crosses slop when Euclidean distance >= touchSlop (including historical samples).
     * Vertical movement (`abs(x) < abs(y)`) cancels the gesture; horizontal drag starts with
     * over-slop only so the value does not jump. Pre-slop release is left unconsumed for child
     * clickable labels.
     */
    EUCLIDEAN_OVER_SLOP,

    /**
     * Crosses slop per axis (`> touchSlop`). Vertical movement (`abs(dy) > touchSlop && abs(dy) >= abs(dx)`)
     * cancels without consuming so parent scroll containers can handle it. Horizontal drag emits
     * the full displacement from the down point; pre-slop release emits a side tap outside the
     * center dead zone.
     */
    AXIS_FULL_DELTA,
}

/**
 * Evaluates a Euclidean slop crossing for horizontal dial drag.
 * Returns `null` when the crossing is predominantly vertical (`abs(x) < abs(y)`),
 * or the dial drag distance (`-overSlop`, where left drag is positive) otherwise.
 */
internal fun arcDialOverSlopDistance(
    crossing: Offset,
    currentPosition: Offset,
    downPosition: Offset,
    touchSlop: Float,
): Float? {
    if (abs(crossing.x) < abs(crossing.y)) return null
    val distance = crossing.getDistance()
    if (!distance.isFinite() || distance <= 0f) return 0f
    val horizontalSlop = touchSlop * crossing.x / distance
    val horizontal = currentPosition.x - downPosition.x
    val overSlop = if (horizontalSlop > 0f) (horizontal - horizontalSlop).coerceAtLeast(0f)
        else (horizontal - horizontalSlop).coerceAtMost(0f)
    return -overSlop
}

internal data class ArcDialHorizontalStep(
    val dragDistancePx: Double = 0.0,
    val tapDirection: Int = 0,
    val consume: Boolean = false,
    val completed: Boolean = false,
    val dragStarted: Boolean = false,
)

/**
 * Single-pointer horizontal dial tracker with per-axis slop and side-tap discrimination.
 * Left drag yields positive [ArcDialHorizontalStep.dragDistancePx]; vertical scroll cancels without consuming.
 */
internal class ArcDialHorizontalTracker(
    private val downX: Float,
    private val downY: Float,
    private val touchSlop: Float,
    centerX: Float = downX,
    centerDeadZoneRadius: Float = Float.POSITIVE_INFINITY,
) {
    private var dragging = false
    private var previousX = downX
    private val tapDirection: Int
    var ended: Boolean = false
        private set

    init {
        require(downX.isFinite() && downY.isFinite() && touchSlop.isFinite() && touchSlop >= 0f)
        require(centerX.isFinite() && !centerDeadZoneRadius.isNaN() && centerDeadZoneRadius >= 0f)
        tapDirection = when {
            downX < centerX - centerDeadZoneRadius -> -1
            downX > centerX + centerDeadZoneRadius -> 1
            else -> 0
        }
    }

    fun update(x: Float, y: Float, pressed: Boolean, allowed: Boolean): ArcDialHorizontalStep {
        if (ended) return ArcDialHorizontalStep()
        if (!allowed || !x.isFinite() || !y.isFinite()) {
            ended = true
            return ArcDialHorizontalStep()
        }
        val dx = x.toDouble() - downX
        val dy = y.toDouble() - downY
        if (!dragging && abs(dy) > touchSlop && abs(dy) >= abs(dx)) {
            ended = true
            return ArcDialHorizontalStep()
        }
        var started = false
        if (!dragging && abs(dx) > touchSlop) {
            dragging = true
            started = true
        }
        if (!pressed) ended = true
        if (dragging) {
            val distancePx = -(x.toDouble() - previousX)
            previousX = x
            return ArcDialHorizontalStep(
                dragDistancePx = distancePx,
                consume = true,
                completed = !pressed,
                dragStarted = started,
            )
        }
        if (pressed) return ArcDialHorizontalStep()
        return ArcDialHorizontalStep(
            tapDirection = tapDirection,
            consume = true,
            completed = true,
        )
    }
}

internal data class ArcDialDetentSteps(
    val remainderPx: Float,
    val direction: Int,
    val count: Int,
)

/**
 * Converts pixel drag distance on a possibly off-grid continuous detent position into +/-1 steps.
 * Uses the grid point behind [gridPosition] in the direction of travel so the first step crosses the next detent.
 */
internal fun arcDialDetentSteps(
    count: Int,
    gridPosition: Double,
    remainderPx: Float,
    distancePx: Float,
    stepPx: Float,
): ArcDialDetentSteps {
    if (count <= 0 || !gridPosition.isFinite() || !remainderPx.isFinite() ||
        !distancePx.isFinite() || !stepPx.isFinite() || stepPx <= 0f
    ) {
        return ArcDialDetentSteps(0f, 0, 0)
    }
    val startIndex = (if (remainderPx + distancePx >= 0f) floor(gridPosition + 1e-9)
        else ceil(gridPosition - 1e-9)).toInt()
    val detents = controlDetentDrag(count, ControlDetentState(startIndex, remainderPx), distancePx, stepPx)
    val delta = detents.state.index - startIndex
    return ArcDialDetentSteps(
        remainderPx = detents.state.remainderPx,
        direction = delta.compareTo(0),
        count = abs(delta),
    )
}

/** Caller-supplied continuous value bounds and step size for dial drag conversion. */
internal data class ArcDialValueRange(
    val minimum: Double,
    val maximum: Double,
    val step: Double,
) {
    val span: Double get() = maximum - minimum

    init {
        require(minimum.isFinite() && maximum.isFinite() && minimum < maximum && span.isFinite())
        require(step.isFinite() && step > 0.0 && step <= span)
        require(minimum + step > minimum && maximum - step < maximum)
    }

    fun contains(value: Double): Boolean = value.isFinite() && value in minimum..maximum
}

/**
 * Per-gesture continuous/quantized drag accumulator: retains sub-step travel, discards overshoot at bounds,
 * and optionally holds at [baseline] until travel exceeds [baselineHold].
 */
internal class ArcDialRangeDrag(
    private val range: ArcDialValueRange,
    startValue: Double,
    private val baseline: Double? = null,
    private val quantization: Double? = null,
    baselineHold: Double = range.step / 3.0,
) {
    private var raw = startValue
    var lastEmitted: Double = startValue
        private set
    private var held = baseline != null && startValue == baseline
    private var escape = 0.0
    private val hold = baselineHold

    init {
        require(range.contains(startValue))
        require(baseline == null || range.contains(baseline))
        require(quantization == null || (quantization.isFinite() && quantization > 0.0))
        require(hold.isFinite() && hold >= 0.0)
    }

    fun moveByFraction(fractionDelta: Double, ownerValue: Double = lastEmitted): Double {
        require(fractionDelta.isFinite())
        return moveByValue(fractionDelta * range.span, ownerValue)
    }

    fun moveByDistance(distancePx: Float, stepPx: Float, ownerValue: Double = lastEmitted): Double {
        require(distancePx.isFinite() && stepPx.isFinite() && stepPx > 0f)
        return moveByValue((distancePx.toDouble() / stepPx.toDouble()) * range.step, ownerValue)
    }

    fun moveByValue(valueDelta: Double, ownerValue: Double = lastEmitted): Double {
        require(valueDelta.isFinite() && range.contains(ownerValue))
        // Keys or accessibility can change the owner while the pointer is still down.
        if (ownerValue != lastEmitted) {
            raw = ownerValue
            held = baseline != null && ownerValue == baseline
            escape = 0.0
        }
        fun emit(value: Double): Double {
            lastEmitted = value
            return value
        }
        var delta = valueDelta
        if (held) {
            escape += delta
            if (abs(escape) <= hold) return emit(requireNotNull(baseline))
            delta = escape - sign(escape) * hold
            held = false
            escape = 0.0
        }
        val next = (raw + delta).coerceIn(range.minimum, range.maximum)
        val result = quantization?.let { (round(next / it) * it).coerceIn(range.minimum, range.maximum) } ?: next
        if (baseline != null && raw != baseline &&
            ((lastEmitted != baseline && result == baseline) ||
                (raw < baseline && next >= baseline) ||
                (raw > baseline && next <= baseline))
        ) {
            raw = baseline
            held = true
            escape = 0.0
            return emit(baseline)
        }
        raw = next
        return emit(result)
    }

    fun atEnd(direction: Float, value: Double = lastEmitted): Boolean = when {
        direction > 0f -> value >= range.maximum
        direction < 0f -> value <= range.minimum
        else -> false
    }
}
