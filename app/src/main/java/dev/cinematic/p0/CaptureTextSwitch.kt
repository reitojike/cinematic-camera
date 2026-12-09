package dev.cinematic.p0

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

internal object CaptureTextSwitchSpec {
    val Target = 48.dp
    val LabelSize = 15.sp
    val UnderlineWidth = 24.dp
    val UnderlineHeight = 2.dp
    val UnderlineGap = 2.dp
    const val DisabledAlpha = .45f
}

@Composable
internal fun CaptureTextSwitch(
    firstLabel: String,
    secondLabel: String,
    secondSelected: Boolean,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    width: Dp = CaptureTextSwitchSpec.Target * 2,
    horizontal: Boolean = false,
    labelModifier: Modifier = Modifier,
    contentRotation: Float? = null,
    choiceModifier: (Boolean) -> Modifier = { Modifier },
) {
    val spec = CaptureTextSwitchSpec
    Row(modifier.size(width = width, height = spec.Target)
        .alpha(if (enabled) 1f else spec.DisabledAlpha)) {
        listOf(firstLabel, secondLabel).forEachIndexed { index, label ->
            val second = index == 1
            val selected = secondSelected == second
            BoxWithConstraints(Modifier.weight(1f).fillMaxHeight().then(choiceModifier(second)), contentAlignment = Alignment.Center) {
                val measurer = rememberTextMeasurer()
                val style = captureTextSwitchLabelStyle(selected)
                val underlineSpace = with(LocalDensity.current) { (spec.UnderlineHeight + spec.UnderlineGap).roundToPx() }
                val room = if (contentRotation != null && horizontal) {
                    IntSize(constraints.maxHeight, (constraints.maxWidth - underlineSpace).coerceAtLeast(0))
                } else {
                    val labelHeight = (constraints.maxHeight - underlineSpace).coerceAtLeast(0)
                    captureModeLabelRoom(IntSize(constraints.maxWidth, labelHeight), horizontal)
                }
                val fontSize = remember(label, room, style, measurer) {
                    controlValueFontSize(spec.LabelSize.value) { candidate ->
                        val measured = measurer.measure(label, style.copy(fontSize = candidate.sp),
                            maxLines = 1, softWrap = false).size
                        measured.width <= room.width && measured.height <= room.height
                    }.sp
                }
                Column(
                    modifier = if (contentRotation == null) Modifier else Modifier.captureRotatedContent(contentRotation, horizontal),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    val textLayout = if (contentRotation != null) Modifier else Modifier.layout { measurable, constraints ->
                        val text = measurable.measure(controlScaleTextConstraints(constraints, horizontal))
                        val placement = controlScaleTextPlacement(IntSize(text.width, text.height), horizontal)
                        layout(placement.size.width, placement.size.height) { text.place(placement.offset.x, placement.offset.y) }
                    }
                    Text(label, textLayout.then(labelModifier), color = if (selected) CaptureDesign.Text else CaptureDesign.Dim,
                        style = style.copy(fontSize = fontSize), maxLines = 1, softWrap = false)
                    Spacer(Modifier.height(spec.UnderlineGap))
                    Box(Modifier.size(spec.UnderlineWidth, spec.UnderlineHeight)
                        .then(if (selected) Modifier.background(CaptureDesign.Text) else Modifier))
                }
            }
        }
    }
}

internal fun captureTextSwitchLabelStyle(selected: Boolean) = CaptureDesign.Label.copy(
    fontSize = CaptureTextSwitchSpec.LabelSize,
    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
)
