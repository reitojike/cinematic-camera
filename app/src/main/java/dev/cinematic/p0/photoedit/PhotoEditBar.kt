package dev.cinematic.p0.photoedit

import android.view.HapticFeedbackConstants
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.graphics.Color
import dev.cinematic.p0.ArcDialFace
import dev.cinematic.p0.ArcDialFlingConfig
import dev.cinematic.p0.ArcDialGrid
import dev.cinematic.p0.ArcDialGridConfig
import dev.cinematic.p0.ArcDialRange
import dev.cinematic.p0.ArcDialSlopMode
import dev.cinematic.p0.ArcDialSpec
import dev.cinematic.p0.LocalArcDialOverlay
import dev.cinematic.p0.LocalCaptureAngle
import dev.cinematic.p0.LocalCaptureHorizontal
import dev.cinematic.p0.CaptureDesign
import dev.cinematic.p0.arcDialDetentSteps
import dev.cinematic.p0.arcDialGridHit
import dev.cinematic.p0.arcDialLabelSize
import dev.cinematic.p0.trackArcDial
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.roundToInt
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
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

internal fun photoEditMajorGridIndices(scale: PhotoEditScale): List<Int> =
    (0..scale.lastDetent).filter { it % 5 == 0 }

internal fun photoEditCurrentGridIndex(scale: PhotoEditScale, value: Double, gridIndices: List<Int>): Int {
    if (!scale.contains(value)) return -1
    val pos = scale.detentPosition(value)
    val nearest = pos.roundToInt()
    if (abs(pos - nearest) > 1e-9) return -1
    return gridIndices.indexOf(nearest)
}

internal fun photoEditGridScrollAnchor(scale: PhotoEditScale, value: Double, gridIndices: List<Int>): Int {
    if (gridIndices.isEmpty() || !scale.contains(value)) return 0
    val exact = photoEditCurrentGridIndex(scale, value, gridIndices)
    if (exact >= 0) return exact
    val pos = scale.detentPosition(value)
    return gridIndices.indices.minByOrNull { abs(gridIndices[it] - pos) } ?: 0
}

internal fun photoEditFlingAtEnd(scale: PhotoEditScale, value: Double, direction: Float): Boolean =
    !scale.contains(value) || when {
        direction > 0f -> value >= scale.maximum
        direction < 0f -> value <= scale.minimum
        else -> false
    }

internal fun photoEditRange(scale: PhotoEditScale, value: Double, formatValue: (Double) -> String): ArcDialRange? =
    if (scale.lastDetent > 0 && scale.contains(value)) {
        ArcDialRange(
            min = formatValue(scale.minimum),
            max = formatValue(scale.maximum),
            fraction = scale.fraction(value).toFloat(),
        )
    } else null

internal fun photoEditCommitGridSelection(
    scale: PhotoEditScale,
    gridIndices: List<Int>,
    target: Int?,
    expectedKey: Any,
    currentKey: Any,
    enabled: Boolean,
    valueNow: () -> Double,
    onValueChange: (Double) -> Unit,
    onFinished: () -> Unit,
): Boolean {
    val detent = target?.let { gridIndices.getOrNull(it) } ?: return false
    if (!enabled || expectedKey != currentKey || !scale.contains(valueNow())) return false
    val selected = scale.detentValue(detent)
    if (!scale.contains(selected)) return false
    // Changing the value and finishing are separate: releasing on the current value's cell must still
    // finish a draft left unfinished by an interrupted fling (the owner ignores a finish with no draft).
    dispatchPhotoEditBarInput(
        scale = scale,
        expectedKey = expectedKey,
        currentKey = currentKey,
        enabled = enabled,
        valueNow = valueNow,
        input = PhotoEditBarInput.SetValue(selected),
        onValueChange = onValueChange,
    )
    onFinished()
    return true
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
    val overlay = LocalArcDialOverlay.current
    val rotation = LocalCaptureAngle.current
    val horizontal = LocalCaptureHorizontal.current
    val arcLabels = ArcDialSpec.Labels.Standard
    val rowPx = with(density) { ArcDialSpec.GridRowHeight.roundToPx() }
    val edgePx = with(density) { ArcDialSpec.GridScrollEdge.toPx() }
    val gridIndices = remember(scale) { photoEditMajorGridIndices(scale) }
    val gridLabels = remember(scale, formatValue, gridIndices) {
        gridIndices.map { formatValue(scale.detentValue(it)) }
    }
    val columns = ArcDialSpec.GridColumns
    val gridRows = (gridLabels.size + columns - 1) / columns
    var dialBottomInRoot by remember { mutableFloatStateOf(0f) }
    val availableHeight = (dialBottomInRoot - (overlay?.safeTopInRoot ?: 0f)).toInt().coerceAtLeast(0)
    val visibleRows = if (rowPx > 0) minOf(gridRows, ArcDialSpec.GridVisibleRows, availableHeight / rowPx) else 0
    val lastFirstRow = (gridRows - visibleRows).coerceAtLeast(0)
    val currentVisibleRows by rememberUpdatedState(visibleRows)
    val currentLastFirstRow by rememberUpdatedState(lastFirstRow)
    var firstRow by remember(interactionKey, scale) { mutableIntStateOf(0) }
    var gridOpen by remember(interactionKey, scale) { mutableStateOf(false) }
    var hovered by remember(interactionKey, scale) { mutableStateOf<Int?>(null) }
    var flinging by remember(interactionKey, scale) { mutableStateOf(false) }
    val currentGridIndex = photoEditCurrentGridIndex(scale, value, gridIndices)
    val latestScrollAnchor by rememberUpdatedState(photoEditGridScrollAnchor(scale, value, gridIndices))
    val hasGrid = visibleRows > 0 && gridLabels.isNotEmpty()
    SideEffect {
        overlay?.gridOpen = gridOpen && enabled
        overlay?.range = if (flinging && enabled) photoEditRange(scale, value, formatValue) else null
    }
    DisposableEffect(overlay, interactionKey, scale) {
        onDispose {
            overlay?.gridOpen = false
            overlay?.range = null
        }
    }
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
    Box(modifier.fillMaxWidth().height(dialSize.height)
        .onGloballyPositioned { dialBottomInRoot = it.positionInRoot().y + it.size.height }) {
        ArcDialFace(position, labels, index, { it % 5 == 0 }, arcLabels,
            color, enabled, rotation = rotation, horizontal = horizontal,
            topInset = dialSize.topInset,
            modifier = Modifier.matchParentSize()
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
                .pointerInput(interactionKey, scale, enabled, overlay, hasGrid) {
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
                        fling = ArcDialFlingConfig(
                            enabled = true,
                            touchGeneration = { overlay?.touchGeneration ?: 0 },
                            atEnd = { photoEditFlingAtEnd(scale, currentReadValue(), it) },
                            setFling = { flinging = it },
                        ),
                        grid = ArcDialGridConfig(
                            enabled = hasGrid,
                            open = {
                                val rows = currentVisibleRows
                                if (rows > 0) {
                                    firstRow = (latestScrollAnchor / columns - rows / 2).coerceIn(0, currentLastFirstRow)
                                    gridOpen = true
                                    view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS, 0)
                                }
                            },
                            hover = { position, width, height ->
                                val rows = currentVisibleRows
                                val start = firstRow.coerceAtMost(currentLastFirstRow) * columns
                                val count = minOf(gridLabels.size - start, rows * columns)
                                val target = if (count > 0) {
                                    arcDialGridHit(position, width, height, rowPx, count)?.plus(start)
                                } else null
                                if (target != hovered && target != null) {
                                    view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK, 0)
                                }
                                hovered = target
                            },
                            scrollDirection = { position, width, height ->
                                val rows = currentVisibleRows
                                val top = height - rows * rowPx
                                if (rows <= 0 || position.x < 0 || position.x >= width || position.y < top || position.y >= height) 0
                                else when {
                                    position.y < top + edgePx && firstRow > 0 -> -1
                                    position.y >= height - edgePx && firstRow < currentLastFirstRow -> 1
                                    else -> 0
                                }
                            },
                            scroll = { firstRow = (firstRow + it).coerceIn(0, currentLastFirstRow) },
                            close = { apply ->
                                val target = hovered
                                hovered = null
                                gridOpen = false
                                if (apply) {
                                    photoEditCommitGridSelection(
                                        scale = scale,
                                        gridIndices = gridIndices,
                                        target = target,
                                        expectedKey = key,
                                        currentKey = currentKey,
                                        enabled = enabled && currentEnabled,
                                        valueNow = currentReadValue,
                                        onValueChange = currentOnValueChange,
                                        onFinished = { finish(key) },
                                    )
                                }
                            },
                        ),
                        wrapEvent = { uptimeMillis, released, block ->
                            dev.cinematic.p0.diagnostics.PreviewPresentationTrace.input(uptimeMillis, released, block)
                        },
                    )
                },
            labelModifier = { Modifier.clearAndSetSemantics {} })
        if (gridOpen && enabled && visibleRows > 0) {
            val start = firstRow.coerceAtMost(lastFirstRow) * columns
            val visible = gridLabels.drop(start).take(visibleRows * columns)
            ArcDialGrid(
                visible,
                currentGridIndex - start,
                hovered?.minus(start),
                rotation,
                rowPx,
                availableHeight,
                Modifier.matchParentSize(),
                horizontal = horizontal,
            )
        }
    }
}
