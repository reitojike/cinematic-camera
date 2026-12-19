package dev.cinematic.p0.photoedit

import android.view.HapticFeedbackConstants
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.graphics.Color
import dev.cinematic.p0.ArcDialFace
import dev.cinematic.p0.ArcDialSlopMode
import dev.cinematic.p0.ArcDialSpec
import dev.cinematic.p0.LocalCaptureAngle
import dev.cinematic.p0.LocalCaptureHorizontal
import dev.cinematic.p0.CaptureDesign
import dev.cinematic.p0.arcDialDetentSteps
import dev.cinematic.p0.arcDialLabelSize
import dev.cinematic.p0.trackArcDial
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.roundToInt
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription

internal data class PhotoEditDialSize(val height: Dp, val topInset: Dp)

internal fun photoEditDialSize(fontScale: Float, labelHalfHeight: Dp, labelDegrees: Float): PhotoEditDialSize {
    val baseHeight = ArcDialSpec.FaceHeight
    if (fontScale <= 1f) return PhotoEditDialSize(baseHeight, 0.dp)

    val radius = ArcDialSpec.Radius
    val valueRadius = ArcDialSpec.ValueRadius
    val center = radius - valueRadius
    val visibleDegrees = abs(labelDegrees).coerceAtMost(ArcDialSpec.VisibleDegrees.toFloat())
    val movingCenter = radius - valueRadius * cos(Math.toRadians(visibleDegrees.toDouble())).toFloat()
    val topInset = (labelHalfHeight - center).coerceAtLeast(0.dp)
    val bottomInset = (movingCenter + labelHalfHeight - baseHeight).coerceAtLeast(0.dp)
    return PhotoEditDialSize(baseHeight + topInset + bottomInset, topInset)
}

/**
 * Caller-owned editor control: relative detent drag, +/- one supplied step on either side of the fixed centre.
 * [interactionKey] must change on photo/session/reset/exit. The caller owns values and validates input tokens.
 * [value] is display-only; [valueNow] must read the owner's current draft even before recomposition.
 * The callback must update the owner's current Session with its captured input token, synchronously.
 * Do not read a captured display value or write a captured old Session snapshot back into the owner.
 * No default range, step, temperature unit, persistence or render scheduling is selected by this component.
 */
@Composable
internal fun PhotoEditBar(
    label: String,
    value: Double,
    valueNow: () -> Double,
    scale: PhotoEditScale,
    interactionKey: Any,
    enabled: Boolean,
    formatValue: (Double) -> String,
    onValueChange: (Double) -> Unit,
    modifier: Modifier = Modifier,
    onValueChangeFinished: () -> Unit = {},
    valueColor: Color = CaptureDesign.Text,
) {
    require(scale.contains(value))
    val currentReadValue by rememberUpdatedState(valueNow)
    val currentKey by rememberUpdatedState(interactionKey)
    val currentEnabled by rememberUpdatedState(enabled)
    val currentOnValueChange by rememberUpdatedState(onValueChange)
    val currentOnFinished by rememberUpdatedState(onValueChangeFinished)
    val pressedKeys = remember(interactionKey, enabled) { mutableSetOf<Key>() }
    val color = if (enabled) valueColor else CaptureDesign.Disabled
    val view = LocalView.current
    fun dispatch(input: PhotoEditBarInput?, key: Any): Boolean {
        val before = if (input is PhotoEditBarInput.DetentStep && currentEnabled && key == currentKey) currentReadValue() else null
        val changed = dispatchPhotoEditBarInput(scale, key, currentKey,
            currentEnabled, currentReadValue, input, currentOnValueChange)
        if (changed && before != null && before != currentReadValue()) {
            view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK, 0)
        }
        return changed
    }
    fun step(direction: Int) = dispatch(PhotoEditBarInput.DetentStep(direction), interactionKey)
    fun finish(key: Any): Boolean {
        if (!currentEnabled || currentKey != key) return false
        currentOnFinished()
        return true
    }
    fun stepAndFinish(direction: Int): Boolean = step(direction).also { if (it) finish(interactionKey) }

    val index = scale.detentPosition(value).roundToInt()
    val labels = remember(scale, formatValue, index, value) {
        (0..scale.lastDetent).map { formatValue(if (it == index) value else scale.detentValue(it)) }
    }
    val position by key(interactionKey) {
        animateFloatAsState(index.toFloat(), tween(ArcDialSpec.SettleMillis), label = "Photo edit detent")
    }
    val density = LocalDensity.current
    val arcLabels = ArcDialSpec.Labels.Standard
    val labelHalfHeight = if (density.fontScale > 1f) {
        val text = labels[index]
        val style = CaptureDesign.Value.copy(
            fontWeight = FontWeight.SemiBold,
            fontSize = arcDialLabelSize(arcLabels.centerSize, arcLabels, text),
        )
        val measurer = rememberTextMeasurer()
        val heightPx = measurer.measure(text, style, maxLines = 1, softWrap = false).size.height
        // Allow for rounding when placing the measured line around the detent centre.
        with(density) { (ceil(heightPx / 2f) + 1f).toDp() }
    } else 0.dp
    val dialSize = photoEditDialSize(density.fontScale, labelHalfHeight, (index - position) * arcLabels.detentDegrees)
    ArcDialFace(position, labels, index, { it % 5 == 0 }, arcLabels,
        color, enabled, rotation = LocalCaptureAngle.current, horizontal = LocalCaptureHorizontal.current,
        topInset = dialSize.topInset,
        modifier = modifier.fillMaxWidth().height(dialSize.height)
            .semantics {
                contentDescription = label
                stateDescription = formatValue(value)
                // Normalized range avoids inventing physical units for the unagreed temperature policy.
                progressBarRangeInfo = ProgressBarRangeInfo(scale.fraction(value).toFloat(), 0f..1f)
                if (!enabled) disabled()
                else {
                    setProgress { fraction ->
                        (fraction.isFinite() && dispatch(PhotoEditBarInput.SetValue(scale.quantize(scale.atFraction(fraction.toDouble()))), interactionKey))
                            .also { if (it) finish(interactionKey) }
                    }
                    customActions = listOfNotNull(
                        scale.detentStep(value, -1)?.let { CustomAccessibilityAction("$label を1段下げる") { stepAndFinish(-1) } },
                        scale.detentStep(value, 1)?.let { CustomAccessibilityAction("$label を1段上げる") { stepAndFinish(1) } },
                    )
                }
            }
            .onKeyEvent { event ->
                val direction = when (event.key) { Key.DirectionLeft -> -1; Key.DirectionRight -> 1; else -> 0 }
                when {
                    direction == 0 -> false
                    event.type == KeyEventType.KeyDown -> {
                        val changed = step(direction)
                        if (changed) pressedKeys.add(event.key)
                        // A repeat at the endpoint must not move focus before the accepted key's up.
                        changed || event.key in pressedKeys
                    }
                    event.type == KeyEventType.KeyUp && pressedKeys.remove(event.key) -> finish(interactionKey)
                    else -> false
                }
            }
            .onFocusChanged { if (!it.isFocused) pressedKeys.clear() }
            .focusable(enabled)
            .pointerInput(interactionKey, scale, enabled) {
                val key = interactionKey
                val stepPx = ArcDialSpec.DetentDistance.toPx()
                val deadZoneRadiusPx = ArcDialSpec.ValueTarget.toPx() / 2f
                var remainderPx = 0f
                trackArcDial(
                    canInteract = { enabled && currentEnabled && currentKey == key },
                    pass = PointerEventPass.Main,
                    slopMode = ArcDialSlopMode.AXIS_FULL_DELTA,
                    onDown = { _, width, _ ->
                        remainderPx = 0f
                        width > 0 && scale.contains(currentReadValue())
                    },
                    advance = { distance ->
                        val ownerValue = currentReadValue()
                        if (!scale.contains(ownerValue)) return@trackArcDial false
                        val steps = arcDialDetentSteps(
                            count = scale.lastDetent + 1,
                            gridPosition = scale.detentPosition(ownerValue),
                            remainderPx = remainderPx,
                            distancePx = distance,
                            stepPx = stepPx,
                        )
                        remainderPx = steps.remainderPx
                        var accepted = true
                        repeat(steps.count) {
                            if (accepted && !dispatch(PhotoEditBarInput.DetentStep(steps.direction), key)) {
                                accepted = false
                            }
                        }
                        accepted
                    },
                    finishDrag = { remainderPx = 0f },
                    onComplete = { finish(key) },
                    tapDeadZoneRadiusPx = { deadZoneRadiusPx },
                    onTap = { direction -> dispatch(PhotoEditBarInput.DetentStep(direction), key) },
                    wrapEvent = { uptimeMillis, released, block ->
                        dev.cinematic.p0.diagnostics.PreviewPresentationTrace.input(uptimeMillis, released, block)
                    },
                )
            },
        labelModifier = { Modifier.clearAndSetSemantics {} })
}
