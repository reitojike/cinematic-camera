package dev.cinematic.p0.photoedit

import dev.cinematic.p0.ArcDialRangeDrag
import dev.cinematic.p0.ArcDialValueRange

/** Per-gesture accumulator: retain sub-integer travel, discard overshoot at bounds and the baseline. */
internal class PhotoEditRulerDrag(
    scale: PhotoEditScale,
    startValue: Double,
    baseline: Double? = null,
    quantization: Double? = null,
) {
    private val drag = ArcDialRangeDrag(
        range = ArcDialValueRange(scale.minimum, scale.maximum, scale.tapStep),
        startValue = startValue,
        baseline = baseline,
        quantization = quantization,
    )

    fun move(fractionDelta: Double, ownerValue: Double = drag.lastEmitted): Double =
        drag.moveByFraction(fractionDelta, ownerValue)
}
