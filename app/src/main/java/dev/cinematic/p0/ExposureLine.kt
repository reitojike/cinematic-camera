package dev.cinematic.p0

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * PR-H4 exposure line and information-row controls (案1B, refs/01・06).
 * Values are transcribed from the instructions §6 and the reference images; keep them in one place.
 */
internal object ExposureLineSpec {
    /** Instructions §6: line height 64dp. */
    val Height = 64.dp
    /** Instructions §6: value 30–32sp. 32sp is preferred; it shrinks only when the cell cannot hold it. */
    val ValueSize = 32.sp
    /** refs/01: item name cap height ≈ 9px at 1px/dp. */
    val LabelSize = 12.sp
    val LabelLine = 14.sp
    val TopPadding = 8.dp
    val LabelGap = 2.dp
    val UnderlineGap = 2.dp
    /** refs/02: the open item's underline is 42dp × 2dp, centred under the value. */
    val UnderlineWidth = 42.dp
    val UnderlineHeight = 2.dp
    val SidePadding = 4.dp
    /** Decision B (2026-12-06): FOCUS / LOOK stay 14sp; only the transparent tap area grows to 48dp. */
    val InfoTextSize = 14.sp
    val InfoTarget = 48.dp
}

@Composable
internal fun ExposureLineValue(
    label: String, value: String, tag: String, open: Boolean, anotherOpen: Boolean, enabled: Boolean,
    onClick: () -> Unit, modifier: Modifier = Modifier, rotation: Float = 0f, horizontal: Boolean = false,
    valueColor: Color = if (anotherOpen) CaptureDesign.Dim else CaptureDesign.Text,
    accessibleLabel: String = label, accessibleValue: String = value,
    statusDescription: String = "", unavailableReason: String? = null, onUnavailable: (() -> Unit)? = null,
    widthSamples: List<String> = listOf(value), accessibleTag: String = tag,
) {
    ControlValueCell(label, value, tag, open, anotherOpen, enabled,
        if (enabled) onClick else onUnavailable, modifier, rotation, horizontal, valueColor,
        exposureLineDescription(accessibleLabel, accessibleValue, accessibleTag, statusDescription,
            enabled, unavailableReason), widthSamples)
}

/**
 * FOCUS / LOOK in the information row. The visible text keeps 14sp and does not change the row's
 * height; a transparent 48dp target is centred over it and may overhang the row.
 */
@Composable
internal fun CaptureInfoControl(
    text: String, open: Boolean, enabled: Boolean, onClick: () -> Unit, description: String,
    modifier: Modifier = Modifier, rotation: Float = 0f, horizontal: Boolean = false,
    color: Color = CaptureDesign.Text, onUnavailable: (() -> Unit)? = null,
    widthSamples: List<String> = listOf(text),
) {
    val style = CaptureDesign.InfoControl.copy(fontSize = ExposureLineSpec.InfoTextSize)
    val density = LocalDensity.current
    val measurer = rememberTextMeasurer()
    val reservedWidthPx = remember(widthSamples, style, density, measurer) {
        widthSamples.maxOfOrNull { sample ->
            measurer.measure(sample, style, maxLines = 1, softWrap = false).size.width
        } ?: 0
    }
    Layout(content = {
        Text(text, Modifier.layout { measurable, constraints ->
            val textConstraints = controlScaleTextConstraints(constraints, horizontal)
            val minWidth = reservedWidthPx.coerceIn(textConstraints.minWidth, textConstraints.maxWidth)
            val content = measurable.measure(textConstraints.copy(minWidth = minWidth))
            val placement = controlScaleTextPlacement(IntSize(content.width, content.height), horizontal)
            layout(placement.size.width, placement.size.height) { content.place(placement.offset.x, placement.offset.y) }
        }.graphicsLayer { rotationZ = rotation }.clearAndSetSemantics {}, color = if (open) CaptureDesign.Text else color,
            style = style, textAlign = TextAlign.Start,
            maxLines = 1, softWrap = false, textDecoration = if (open) androidx.compose.ui.text.style.TextDecoration.Underline else null)
        Box(Modifier.clickable(enabled = enabled || onUnavailable != null, role = Role.Button) {
            if (enabled) onClick() else onUnavailable?.invoke()
        }.semantics { selected = open; contentDescription = description })
    }, modifier = modifier.alpha(if (enabled) 1f else .45f)) { measurables, constraints ->
        val visible = measurables[0].measure(constraints.copy(minWidth = 0, minHeight = 0))
        val target = ExposureLineSpec.InfoTarget.roundToPx()
        val touch = measurables[1].measure(Constraints.fixed(maxOf(target, visible.width), maxOf(target, visible.height)))
        layout(visible.width, visible.height) {
            visible.place(0, 0)
            touch.place((visible.width - touch.width) / 2, (visible.height - touch.height) / 2)
        }
    }
}

/** Another open dial dims SS / ISO just like EV / WB, taking priority over pending/failed feedback colors. */
internal fun exposureLineValueColor(
    anotherOpen: Boolean,
    feedback: ExposureKeyFeedback,
    shown: ExposureValuePresentation,
): Color = when {
    anotherOpen -> CaptureDesign.Dim
    feedback.affected -> sensorControlColor(feedback.tone)
    shown.freshness != ExposureValueFreshness.FRESH -> CaptureDesign.Dim
    shown.source == ExposureValueSource.PREVIEW_ACTUAL -> CaptureDesign.Muted
    else -> CaptureDesign.Text
}

/**
 * Height left for the value line inside one exposure-line cell, measured along the text's own axis
 * (`roomHeight` is the cell height in portrait, the cell width after a quarter turn).
 */
internal fun exposureLineValueHeightBudget(roomHeight: Int, labelHeight: Int, fixedHeight: Int): Int =
    (roomHeight - labelHeight - fixedHeight).coerceAtLeast(0)

internal fun exposureLineLabelText(label: String, tag: String): String = if (tag.isEmpty()) label else "$label $tag"

internal fun exposureLineDescription(label: String, value: String, tag: String, status: String,
    enabled: Boolean, unavailableReason: String?): String =
    "$label $value $tag${if (status.isNotBlank()) " $status" else ""}${if (!enabled) " 無効: ${unavailableReason ?: "操作不可"}" else ""}"

/** Information-row text keeps the AF / MF distinction and approximation tags; units stay in speech. */
internal fun captureInfoFocusText(field: SensorControlValue): String {
    val tag = field.modeTag.ifEmpty { "FOCUS" }
    return if (field.value.isEmpty() || field.value == "AF" || field.value == "?") tag else "$tag ${field.value}"
}

/** Every string `captureInfoFocusText` can show for this camera's focus stops, so FOCUS keeps a stable width. */
internal fun captureInfoFocusWidthSamples(maximum: Float?): List<String> = buildList {
    add("AF")
    add("AF 待機")
    add("AF 候補なし")
    add("FOCUS")
    add("FOCUS —")
    for (label in focusDialLabels(focusControlOptions(maximum, null)).distinct()) {
        add("AF 近似 $label")
        add("MF $label")
    }
}
