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
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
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

internal data class ControlValueItem<K>(
    val key: K,
    val label: String,
    val value: String,
    val valueColor: Color,
    val enabled: Boolean,
    val description: String,
    val widthSamples: List<String> = listOf(value),
    val unavailableAction: (() -> Unit)? = null,
    val tag: String = "",
    val tagColor: Color = CaptureDesign.Dim,
    val stateDescription: String? = null,
)

@Composable
internal fun <K : Any> ControlValueLine(
    items: List<ControlValueItem<K>>,
    selected: K?,
    onSelect: (K) -> Unit,
    rotation: Float,
    horizontal: Boolean,
    modifier: Modifier = Modifier,
    bottomFirst: Boolean = false,
) {
    val ordered = if (horizontal && bottomFirst) items.asReversed() else items
    Row(modifier.fillMaxWidth().height(ExposureLineSpec.Height), verticalAlignment = Alignment.CenterVertically) {
        ordered.forEach { item ->
            val tap = if (item.enabled) ({ onSelect(item.key) }) else item.unavailableAction
            ControlValueCell(item.label, item.value, item.tag, selected == item.key,
                selected != null && selected != item.key, item.enabled, tap,
                Modifier.weight(1f), rotation, horizontal, item.valueColor, item.description, item.widthSamples, item.tagColor, item.stateDescription)
        }
    }
}

@Composable
internal fun ControlValueCell(
    label: String, value: String, tag: String, open: Boolean, anotherOpen: Boolean, enabled: Boolean,
    onClick: (() -> Unit)?, modifier: Modifier, rotation: Float, horizontal: Boolean,
    valueColor: Color, description: String, widthSamples: List<String>,
    tagColor: Color = CaptureDesign.Dim,
    spokenState: String? = null,
) {
    val density = LocalDensity.current
    val measurer = rememberTextMeasurer()
    val labelColor = when { open -> CaptureDesign.Text; anotherOpen -> CaptureDesign.Dim; else -> CaptureDesign.Muted }
    BoxWithConstraints(modifier.height(ExposureLineSpec.Height)
        .alpha(if (enabled) 1f else .45f)
        .clickable(enabled = onClick != null, role = Role.Button) { onClick?.invoke() }
        .semantics {
            selected = open
            contentDescription = description
            if (spokenState != null) stateDescription = spokenState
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
                if (tag.isNotEmpty()) withStyle(SpanStyle(color = tagColor)) { append(" $tag") }
            }, color = labelColor, style = CaptureDesign.LineLabel.copy(fontSize = sizes.first.sp,
                lineHeight = ExposureLineSpec.LabelLine, lineHeightStyle = trim),
                maxLines = 1, softWrap = false, overflow = TextOverflow.Visible)
            Spacer(Modifier.height(ExposureLineSpec.LabelGap))
            Text(value, color = valueColor, style = CaptureDesign.LineValue.copy(fontSize = sizes.second.sp,
                lineHeight = sizes.second.sp, lineHeightStyle = trim),
                maxLines = 1, softWrap = false, overflow = TextOverflow.Visible)
            Spacer(Modifier.height(ExposureLineSpec.UnderlineGap))
            Box(Modifier.size(ExposureLineSpec.UnderlineWidth, ExposureLineSpec.UnderlineHeight)
                .background(if (open) CaptureDesign.Text else Color.Transparent))
        }
    }
}
