package dev.cinematic.p0

import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.sp

/** Equal side slots keep the title centered and the close button at the right edge. */
@Composable
internal fun ArcDialHeading(
    title: String,
    description: String,
    range: ArcDialRange?,
    onClose: () -> Unit,
    closeEnabled: Boolean,
    rotation: Float,
    horizontal: Boolean,
    modifier: Modifier = Modifier,
    action: @Composable BoxScope.() -> Unit = {},
) {
    Box(modifier.fillMaxWidth().height(ArcDialSpec.HeadingTarget)) {
        if (horizontal && range == null && title.isNotEmpty()) {
            // In the rotated view, put the description beside the dial on the viewfinder edge.
            Layout(content = {
                ArcDialHeadingTitle(title, description, rotation, horizontal)
            }, modifier = Modifier.matchParentSize()) { measurables, constraints ->
                val title = measurables.single().measure(Constraints(
                    maxWidth = ArcDialSpec.HeadingHeight.roundToPx(),
                    maxHeight = ArcDialSpec.DescriptionLength.roundToPx(),
                ))
                val inset = ArcDialSpec.DescriptionInset.roundToPx()
                val rotationClockwise = kotlin.math.sin(Math.toRadians(rotation.toDouble())) > 0
                val x = if (rotationClockwise) inset else constraints.maxWidth - title.width - inset
                val y = -(ArcDialSpec.Height - ArcDialSpec.HeadingTarget).roundToPx() - title.height - inset
                layout(constraints.maxWidth, constraints.maxHeight) { title.place(x, y) }
            }
        }
        Row(Modifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically) {
            val side = if (range == null) Modifier.weight(1f) else Modifier.width(ArcDialSpec.RangeHeadingSide)
            Box(side.fillMaxHeight(), contentAlignment = Alignment.CenterStart) { action() }
            Box(Modifier.weight(2f).height(ArcDialSpec.HeadingHeight), contentAlignment = Alignment.Center) {
                if (range != null) ArcDialRangeBar(range, rotation)
                else if (!horizontal && title.isNotEmpty()) ArcDialHeadingTitle(title, description, rotation, horizontal)
            }
            Box(side.fillMaxHeight(), contentAlignment = Alignment.CenterEnd) {
                TextButton(onClick = onClose, enabled = closeEnabled, modifier = Modifier.size(ArcDialSpec.HeadingTarget).semantics {
                    contentDescription = "目盛りを閉じる"
                }, contentPadding = PaddingValues(0.dp)) {
                    Text("×", Modifier.graphicsLayer { rotationZ = rotation }, style = CaptureDesign.Value.copy(fontSize = ArcDialSpec.CloseSize),
                        color = if (closeEnabled) CaptureDesign.Text else CaptureDesign.Disabled)
                }
            }
        }
    }
}

@Composable
private fun ArcDialHeadingTitle(title: String, description: String, rotation: Float, horizontal: Boolean) {
    BoxWithConstraints(contentAlignment = Alignment.Center) {
        val density = LocalDensity.current
        val measurer = rememberTextMeasurer()
        val room = with(density) { captureModeLabelRoom(IntSize(maxWidth.roundToPx(), maxHeight.roundToPx()), horizontal) }
        val style = CaptureDesign.Label
        val size = remember(title, room, density, measurer) {
            controlValueFontSize(ArcDialSpec.HeadingSize.value) { candidate ->
                val text = measurer.measure(title, style.copy(fontSize = candidate.sp), maxLines = 1, softWrap = false).size
                text.width <= room.width && text.height <= room.height
            }
        }
        Text(title, Modifier.layout { measurable, constraints ->
            val text = measurable.measure(controlScaleTextConstraints(constraints, horizontal))
            val placement = controlScaleTextPlacement(IntSize(text.width, text.height), horizontal)
            layout(placement.size.width, placement.size.height) { text.place(placement.offset.x, placement.offset.y) }
        }.graphicsLayer { rotationZ = rotation }.semantics {
            contentDescription = description
        }, style = style.copy(fontSize = size.sp), color = CaptureDesign.Text, maxLines = 1, softWrap = false,
            textAlign = TextAlign.Center)
    }
}
