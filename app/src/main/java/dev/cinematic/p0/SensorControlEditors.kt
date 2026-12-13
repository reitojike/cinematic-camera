package dev.cinematic.p0

import androidx.compose.foundation.layout.*
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

fun sensorControlColor(tone: SensorControlTone): Color = when (tone) {
    SensorControlTone.NORMAL -> CaptureDesign.Text
    SensorControlTone.MUTED -> CaptureDesign.Muted
    SensorControlTone.EDITING, SensorControlTone.PENDING -> CaptureDesign.Amber
    SensorControlTone.ACCEPTED -> CaptureDesign.Accepted
    SensorControlTone.FAILED, SensorControlTone.UNKNOWN -> CaptureDesign.Failed
}

internal fun evZeroShortcutSupported(range: IntRange?, step: Double?): Boolean =
    range != null && 0 in range && step != null && step.isFinite() && step > 0.0

/** Recheck session/capture ownership at the click, including changes since the last composition. */
internal fun dispatchSensorShortcut(enabled: Boolean, canSelect: () -> Boolean, select: () -> Unit): Boolean {
    if (!enabled || !canSelect()) return false
    select()
    return true
}

internal fun dispatchFocusAuto(enabled: Boolean, canSelect: () -> Boolean, manualNow: () -> Boolean,
    onAutofocus: () -> Unit): Boolean = dispatchSensorShortcut(enabled, canSelect) {
    if (manualNow()) onAutofocus()
}

/** A rotated word occupies the header's height; fit measured glyphs without changing the tap target. */
@Composable
internal fun SensorShortcutText(
    label: String,
    modifier: Modifier,
    horizontal: Boolean,
    rotation: Float? = null,
) {
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val style = CaptureDesign.Label
    BoxWithConstraints {
        if (rotation != null) {
            val portraitSize = remember(label, constraints, style, measurer) {
                controlValueFontSize(12f) { candidate ->
                    val measured = measurer.measure(label, style.copy(fontSize = candidate.sp), softWrap = false, maxLines = 1).size
                    (!constraints.hasBoundedWidth || measured.width <= constraints.maxWidth) &&
                        (!constraints.hasBoundedHeight || measured.height <= constraints.maxHeight)
                }
            }
            val portraitMeasured = remember(label, portraitSize, style, measurer) {
                measurer.measure(label, style.copy(fontSize = portraitSize.sp), softWrap = false, maxLines = 1).size
            }
            val minFrameWidth = with(density) { (ButtonDefaults.MinWidth - ArcDialSpec.DescriptionInset * 2).roundToPx().coerceAtLeast(0) }
            val frameWidth = maxOf(portraitMeasured.width, minFrameWidth).let {
                if (constraints.hasBoundedWidth) it.coerceAtMost(constraints.maxWidth) else it
            }
            val frameHeight = if (constraints.hasBoundedHeight) constraints.maxHeight else portraitMeasured.height
            val room = if (horizontal) IntSize(frameHeight, frameWidth) else IntSize(frameWidth, frameHeight)
            val size = remember(label, room, style, measurer) {
                controlValueFontSize(12f) { candidate ->
                    val measured = measurer.measure(label, style.copy(fontSize = candidate.sp), softWrap = false, maxLines = 1).size
                    measured.width <= room.width && measured.height <= room.height
                }
            }
            val frameModifier = with(density) { Modifier.size(frameWidth.toDp(), frameHeight.toDp()) }
            Text(
                label,
                modifier.then(frameModifier).captureRotateInPlace(rotation, horizontal),
                style = style.copy(fontSize = size.sp),
                maxLines = 1,
                softWrap = false,
            )
        } else {
            val size = if (horizontal) controlValueFontSize(12f) { candidate ->
                val measured = measurer.measure(label, style.copy(fontSize = candidate.sp), softWrap = false, maxLines = 1).size
                measured.width <= constraints.maxHeight && measured.height <= constraints.maxWidth
            } else 12f
            Text(label, modifier, style = style.copy(fontSize = size.sp), maxLines = 1, softWrap = false)
        }
    }
}

/** Direct index 0 request through the same live path as the ruler; no detent iteration. */
@Composable
fun ExposureZeroAction(
    selectedIndex: Int?, range: IntRange?, step: Double?, enabled: Boolean, onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier, textModifier: Modifier = Modifier, horizontal: Boolean = false,
    rotation: Float? = null,
    canSelect: () -> Boolean = { true },
) {
    val supported = evZeroShortcutSupported(range, step)
    val available = enabled && supported && selectedIndex != 0
    TextButton(onClick = { dispatchSensorShortcut(available, canSelect) { onSelect(0) } },
        enabled = available, modifier = modifier.heightIn(min = 44.dp).semantics {
            contentDescription = if (supported) "EVを0に戻す。実測は診断で確認" else "EV 0への復帰非対応"
        }, contentPadding = PaddingValues(horizontal = 8.dp)) {
        SensorShortcutText(if (supported) "±0" else "EV非対応", textModifier, horizontal, rotation)
    }
}

/** Null releases the MF override; this requests autofocus without claiming that focus was reached. */
@Composable
fun FocusAutofocusAction(
    selectedFocus: Float?, autofocusSupported: Boolean, enabled: Boolean, onAutofocus: () -> Unit,
    modifier: Modifier = Modifier, textModifier: Modifier = Modifier, horizontal: Boolean = false,
    rotation: Float? = null,
    canSelect: () -> Boolean = { true },
    manualNow: () -> Boolean = { selectedFocus != null },
) {
    val available = enabled && autofocusSupported
    TextButton(onClick = { dispatchFocusAuto(available, canSelect, manualNow, onAutofocus) },
        enabled = available, modifier = modifier.heightIn(min = 44.dp).semantics {
            contentDescription = if (autofocusSupported) "AFに戻す。合焦の実測結果とは別" else "AF非対応"
        }, contentPadding = PaddingValues(horizontal = 8.dp)) {
        SensorShortcutText(if (autofocusSupported) "AF" else "AF非対応", textModifier, horizontal, rotation)
    }
}

/** AF observation seeds the numeric ruler; only an explicit selection requests MF. */
@Composable
fun FocusControlEditor(
    selectedFocus: Float?, maximum: Float?, enabled: Boolean,
    observedAutoFocus: Float?, onSelect: (Float) -> Unit,
    modifier: Modifier = Modifier, valueModifier: Modifier = Modifier,
    rotation: Float = 0f, horizontal: Boolean = false,
    epoch: Int = 0, canSelect: () -> Boolean = { true }, autoCanSelect: () -> Boolean = { true },
    autoStillActive: () -> Boolean = { true },
    onAutofocus: (() -> Unit)? = null,
) {
    val legalMaximum = maximum?.takeIf { it.isFinite() && it > 0f }
    // ACKs and actual AF motion cannot insert/remove stops while a gesture uses their indices.
    val options = remember(epoch, legalMaximum) { focusControlOptions(legalMaximum, selectedFocus) }
    var autoSeed by remember(epoch, legalMaximum, selectedFocus == null) { androidx.compose.runtime.mutableStateOf<Float?>(null) }
    if (selectedFocus == null && autoSeed == null && observedAutoFocus != null) autoSeed = focusAutoSeed(autoSeed, observedAutoFocus)
    val selected = focusDialIndex(options, selectedFocus, autoSeed)
    if (options.isEmpty()) {
        Box(modifier.fillMaxWidth().height(ArcDialSpec.FaceHeight), contentAlignment = Alignment.Center) {
            Text("MF非対応", Modifier.padding(horizontal = 14.dp), color = CaptureDesign.Muted, style = CaptureDesign.Explanation)
        }
    } else if (selected < 0) {
        Box(modifier.fillMaxWidth().height(ArcDialSpec.FaceHeight), contentAlignment = Alignment.Center) {
            Text(if (selectedFocus == null) "AF実測待ち・値は未確認" else "MF指定値を確認できません",
                Modifier.padding(horizontal = 14.dp), color = CaptureDesign.Muted, style = CaptureDesign.Explanation)
        }
    } else {
        ExposureSelectionScale("FOCUS", focusDialLabels(options),
            selected, enabled && (selectedFocus != null || observedAutoFocus != null), { onSelect(options[it]) },
            modifier = modifier.then(valueModifier), rotation = rotation, horizontal = horizontal,
            canSelect = { canSelect() && autoCanSelect() },
            allowCurrentSelection = selectedFocus == null, allowCurrentSelectionNow = autoStillActive,
            autoLabel = if (onAutofocus != null) "AF" else null,
            autoSelected = selectedFocus == null,
            onAuto = { onAutofocus?.invoke() },
            descriptions = options.mapIndexed { index, value ->
                val candidate = if (value == 0f) "無限遠 0 LU" else "${focusDistanceText(value)} LU"
                when {
                    selectedFocus == null && index == selected && observedAutoFocus == null ->
                        "AF実測待ち、前回の候補 $candidate。選択一時停止"
                    selectedFocus == null && index == selected ->
                        "AF開始時の近似候補 $candidate。選択するとMFに指定"
                    else -> "MF $candidate 指定。実際は診断で確認"
                }
            })
    }
}

/** Only supported Camera2 presets and removal of the override are selectable. No Kelvin mode. */
@Composable
fun WhiteBalanceControlEditor(
    modes: Set<Int>, presentation: WhiteBalancePresentation, enabled: Boolean, onSelect: (Int?) -> Unit,
    modifier: Modifier = Modifier, itemModifier: Modifier = Modifier,
    rotation: Float = 0f, horizontal: Boolean = false,
    canSelect: () -> Boolean = { true },
) {
    val options = whiteBalanceOptions(modes)
    val mode = presentation.selectedMode
    val selected = if (presentation.hasSelection) options.indexOfFirst { it.mode == mode.takeUnless { it == 1 } } else -1
    ExposureSelectionScale("WB", whiteBalanceRangeLabels(options), selected, enabled,
        { onSelect(options[it].mode) }, modifier.then(itemModifier), rotation, horizontal,
        sensorControlColor(presentation.tone), canSelect,
        gridLabelOverrides = options.mapIndexed { index, option -> index to option.shortLabel }.toMap(),
        descriptions = options.mapIndexed { index, option ->
            if (index != selected) option.fullLabel else {
                val fullLabel = if (mode == 1) SensorModeNames.whiteBalance(mode) else option.fullLabel
                "$fullLabel 選択 ${presentation.stateTag}"
            }
        },
        arcLabels = ArcDialSpec.Labels.WhiteBalance,
        dialLabels = whiteBalanceDialLabels(options, horizontal))
}

/** Reported EV indices remain immediate selections; MANUAL does not gain EV support. */
@Composable
fun ExposureCompensationControlEditor(
    acceptedIndex: Int?, range: IntRange?, step: Double?, enabled: Boolean, onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier, rotation: Float = 0f, horizontal: Boolean = false,
    canSelect: () -> Boolean = { true },
) {
    val options = exposureCompensationOptions(range, step)
    ExposureSelectionScale("EV", options.map { it.label }, options.indexOfFirst { it.index == acceptedIndex },
        enabled, { onSelect(options[it].index) }, modifier, rotation, horizontal, canSelect = canSelect,
        isMajor = { isMajorEvStop(options[it].index, step) }, majorGridOnly = true,
        gridLabelOverrides = options.indexOfFirst { it.index == 0 }.takeIf { it >= 0 }
            ?.let { mapOf(it to "±0") }.orEmpty())
}
