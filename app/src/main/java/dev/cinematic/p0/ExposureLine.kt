package dev.cinematic.p0

import androidx.compose.foundation.background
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
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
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

/**
 * One exposure value: the line stays fixed, only its text rotates with the device.
 * A tap opens this item's dial; the value itself is display-only and never sent from here.
 */
@Composable
internal fun ExposureLineValue(
    label: String, value: String, tag: String, open: Boolean, anotherOpen: Boolean, enabled: Boolean,
    onClick: () -> Unit, modifier: Modifier = Modifier, rotation: Float = 0f, horizontal: Boolean = false,
    valueColor: Color = CaptureDesign.Text, accessibleLabel: String = label, accessibleValue: String = value,
    statusDescription: String = "", unavailableReason: String? = null, onUnavailable: (() -> Unit)? = null,
    widthSamples: List<String> = listOf(value), accessibleTag: String = tag,
) {
    val density = LocalDensity.current
    val measurer = rememberTextMeasurer()
    val labelColor = when { open -> CaptureDesign.Text; anotherOpen -> CaptureDesign.Dim; else -> CaptureDesign.Muted }
    val shownValueColor = if (anotherOpen) CaptureDesign.Dim else valueColor
    BoxWithConstraints(modifier.height(ExposureLineSpec.Height)
        .alpha(if (enabled) 1f else .45f)
        .clickable(enabled = enabled || onUnavailable != null, role = Role.Button) { if (enabled) onClick() else onUnavailable?.invoke() }
        .semantics {
            selected = open
            contentDescription = exposureLineDescription(accessibleLabel, accessibleValue, accessibleTag, statusDescription,
                enabled, unavailableReason)
        }) {
        val cell = with(density) { IntSize(maxWidth.roundToPx(), maxHeight.roundToPx()) }
        val room = if (horizontal) IntSize(cell.height, cell.width) else cell
        val trim = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.Both)
        val sizes = remember(room, label, tag, value, widthSamples, density, measurer) {
            val side = with(density) { (ExposureLineSpec.SidePadding * 2).roundToPx() }
            val width = (room.width - side).coerceAtLeast(0)
            val labelText = exposureLineLabelText(label, tag)
            fun labelStyle(size: Float) = CaptureDesign.LineLabel.copy(fontSize = size.sp,
                lineHeight = ExposureLineSpec.LabelLine, lineHeightStyle = trim)
            fun valueStyle(size: Float) = CaptureDesign.LineValue.copy(fontSize = size.sp,
                lineHeight = size.sp, lineHeightStyle = trim)
            val labelSp = controlValueFontSize(ExposureLineSpec.LabelSize.value) { size ->
                measurer.measure(labelText, labelStyle(size), maxLines = 1, softWrap = false).size.width <= width
            }
            // The value must fit both dimensions of the cell. Under a large
            // fontScale the label line + gaps + value + underline could exceed the fixed cell. At fontScale
            // 1.0 the stack is 14 + 2 + 32 + 2 + 2 = 52dp inside 64dp, so the 32sp value is unchanged.
            val labelHeight = measurer.measure(labelText, labelStyle(labelSp), maxLines = 1, softWrap = false).size.height
            val fixed = with(density) {
                ExposureLineSpec.LabelGap.roundToPx() + ExposureLineSpec.UnderlineGap.roundToPx() +
                    ExposureLineSpec.UnderlineHeight.roundToPx()
            }
            val valueHeightBudget = exposureLineValueHeightBudget(room.height, labelHeight, fixed)
            val valueSp = controlValueFontSize(ExposureLineSpec.ValueSize.value) { size ->
                (widthSamples + value).all {
                    val measured = measurer.measure(it, valueStyle(size), maxLines = 1, softWrap = false).size
                    measured.width <= width && measured.height <= valueHeightBudget
                }
            }
            labelSp to valueSp
        }
        Column(Modifier.align(Alignment.Center).layout { measurable, constraints ->
            val content = measurable.measure(controlScaleTextConstraints(constraints, horizontal))
            val placement = controlScaleTextPlacement(IntSize(content.width, content.height), horizontal)
            layout(placement.size.width, placement.size.height) { content.place(placement.offset.x, placement.offset.y) }
        }.graphicsLayer { rotationZ = rotation }.padding(horizontal = ExposureLineSpec.SidePadding),
            horizontalAlignment = Alignment.CenterHorizontally) {
            Text(buildAnnotatedString {
                append(label)
                if (tag.isNotEmpty()) withStyle(SpanStyle(color = CaptureDesign.Dim)) { append(" $tag") }
            }, color = labelColor, style = CaptureDesign.LineLabel.copy(fontSize = sizes.first.sp,
                lineHeight = ExposureLineSpec.LabelLine, lineHeightStyle = trim),
                maxLines = 1, softWrap = false, overflow = TextOverflow.Visible)
            Spacer(Modifier.height(ExposureLineSpec.LabelGap))
            Text(value, color = shownValueColor, style = CaptureDesign.LineValue.copy(fontSize = sizes.second.sp,
                lineHeight = sizes.second.sp, lineHeightStyle = trim),
                maxLines = 1, softWrap = false, overflow = TextOverflow.Visible)
            Spacer(Modifier.height(ExposureLineSpec.UnderlineGap))
            Box(Modifier.size(ExposureLineSpec.UnderlineWidth, ExposureLineSpec.UnderlineHeight)
                .background(if (open) CaptureDesign.Text else Color.Transparent))
        }
    }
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
) {
    Layout(content = {
        Text(text, Modifier.layout { measurable, constraints ->
            val content = measurable.measure(controlScaleTextConstraints(constraints, horizontal))
            val placement = controlScaleTextPlacement(IntSize(content.width, content.height), horizontal)
            layout(placement.size.width, placement.size.height) { content.place(placement.offset.x, placement.offset.y) }
        }.graphicsLayer { rotationZ = rotation }.clearAndSetSemantics {}, color = if (open) CaptureDesign.Text else color,
            style = CaptureDesign.InfoControl.copy(fontSize = ExposureLineSpec.InfoTextSize),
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
