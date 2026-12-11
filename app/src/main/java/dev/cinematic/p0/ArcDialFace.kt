package dev.cinematic.p0

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.sin

private fun arcPoint(center: Offset, radius: Float, degrees: Float): Offset {
    val radians = Math.toRadians(degrees.toDouble())
    return center + Offset(radius * sin(radians).toFloat(), -radius * cos(radians).toFloat())
}

internal fun arcDialRotatedLabelHeightPx(bandHeightPx: Int, centerYPx: Float): Int {
    // Allow for rounding the touch target placement and centering the rotated text.
    val halfHeight = minOf(centerYPx, bandHeightPx - centerYPx)
    return (floor(2 * halfHeight).toInt() - 4).coerceAtLeast(0)
}

internal fun arcDialLabelSize(size: TextUnit, labels: ArcDialSpec.Labels, text: String): TextUnit {
    val fit = if (labels == ArcDialSpec.Labels.Standard && text.length >= 5)
        ArcDialSpec.LongLabelFactor / text.length else 1f
    return size * fit
}

internal fun arcDialRotatedLabelSize(
    size: TextUnit,
    labels: ArcDialSpec.Labels,
    text: String,
    availableHeightPx: Int,
    measureWidthPx: (Float) -> Int,
): TextUnit {
    val preferred = arcDialLabelSize(size, labels, text)
    return controlValueFontSize(preferred.value) { candidate ->
        measureWidthPx(candidate) <= availableHeightPx
    }.sp
}

@Composable
internal fun ArcDialFace(
    position: Float,
    labels: List<String>,
    index: Int,
    isMajor: (Int) -> Boolean,
    arcLabels: ArcDialSpec.Labels,
    valueColor: Color,
    active: Boolean,
    rotation: Float,
    horizontal: Boolean,
    modifier: Modifier = Modifier,
    topInset: Dp = 0.dp,
    labelModifier: (Int) -> Modifier = { Modifier },
) {
    val detentDegrees = arcLabels.detentDegrees
    BoxWithConstraints(modifier.clipToBounds()) {
        val density = LocalDensity.current
        val bandHeightPx = constraints.maxHeight
        val textMeasurer = if (horizontal) rememberTextMeasurer() else null
        Canvas(Modifier.fillMaxSize()) {
            val radius = ArcDialSpec.Radius.toPx()
            val center = Offset(size.width / 2, radius + topInset.toPx())
            val degrees = position * detentDegrees
            if (index in labels.indices) {
                val first = ceil(degrees - ArcDialSpec.VisibleDegrees).toInt().coerceAtLeast(0)
                val last = floor(degrees + ArcDialSpec.VisibleDegrees).toInt()
                    .coerceAtMost(labels.lastIndex * detentDegrees)
                for (tick in first..last) {
                    val detent = tick % detentDegrees == 0
                    val major = detent && isMajor(tick / detentDegrees)
                    val length = when {
                        major -> ArcDialSpec.MajorTick
                        detent -> ArcDialSpec.DetentTick
                        else -> ArcDialSpec.MinorTick
                    }
                    val color = when {
                        major && active -> CaptureDesign.Muted
                        major || detent -> CaptureDesign.Border
                        else -> CaptureDesign.Line
                    }
                    drawLine(color, arcPoint(center, radius, tick - degrees),
                        arcPoint(center, radius - length.toPx(), tick - degrees), ArcDialSpec.TickWidth.toPx())
                }
            }
            val top = (ArcDialSpec.PointerTop + topInset).toPx()
            val halfWidth = ArcDialSpec.PointerWidth.toPx() / 2
            drawPath(Path().apply {
                moveTo(center.x - halfWidth, top)
                lineTo(center.x + halfWidth, top)
                lineTo(center.x, top + ArcDialSpec.PointerHeight.toPx())
                close()
            }, if (active) CaptureDesign.Text else CaptureDesign.Muted)
        }
        if (index in labels.indices) {
            val radius = ArcDialSpec.VisibleDegrees.toFloat() / detentDegrees
            val visible = (ceil(position - radius).toInt().coerceAtLeast(0)..
                floor(position + radius).toInt().coerceAtMost(labels.lastIndex)).filter {
                arcLabels == ArcDialSpec.Labels.Standard || abs(it - index) <= arcLabels.neighbors
            }
            Layout(content = {
                visible.forEach { target ->
                    key(target) {
                        val degrees = abs((target - position) * detentDegrees)
                        val opacity = ((ArcDialSpec.VisibleDegrees - degrees) /
                            (ArcDialSpec.VisibleDegrees - ArcDialSpec.FadeStartDegrees)).coerceIn(0f, 1f)
                        val current = target == index
                        val size = when (abs(target - index)) {
                            0 -> arcLabels.centerSize
                            1 -> arcLabels.neighborSize
                            else -> ArcDialSpec.OuterSize
                        }
                        val text = labels[target]
                        val style = CaptureDesign.Value.copy(
                            fontWeight = if (current) FontWeight.SemiBold else FontWeight.Medium,
                        )
                        val fontSize = if (textMeasurer != null) {
                            val centerY = with(density) {
                                arcPoint(Offset(0f, (ArcDialSpec.Radius + topInset).toPx()), ArcDialSpec.ValueRadius.toPx(), degrees).y
                            }
                            val availableHeight = arcDialRotatedLabelHeightPx(bandHeightPx, centerY)
                            remember(text, style, size, arcLabels, availableHeight, textMeasurer) {
                                arcDialRotatedLabelSize(size, arcLabels, text, availableHeight) { candidate ->
                                    // A quarter turn makes the measured text width the vertical footprint.
                                    textMeasurer.measure(text, style.copy(fontSize = candidate.sp),
                                        maxLines = 1, softWrap = false).size.width
                                }
                            }
                        } else {
                            arcDialLabelSize(size, arcLabels, text)
                        }
                        Box(labelModifier(target), contentAlignment = Alignment.Center) {
                            Text(text, Modifier.layoutRotatedValue(horizontal)
                                .graphicsLayer { rotationZ = rotation; alpha = opacity },
                                color = when (abs(target - index)) {
                                    0 -> valueColor
                                    1 -> CaptureDesign.Muted
                                    else -> CaptureDesign.Dim
                                }, style = style.copy(fontSize = fontSize),
                                maxLines = 1, softWrap = false)
                        }
                    }
                }
            }, modifier = Modifier.fillMaxSize()) { measurables, constraints ->
                val width = constraints.maxWidth
                val height = constraints.maxHeight
                val center = Offset(width / 2f, (ArcDialSpec.Radius + topInset).toPx())
                val touch = ArcDialSpec.ValueTarget.roundToPx()
                val children = measurables.map {
                    it.measure(Constraints(maxWidth = touch, minWidth = touch, maxHeight = touch, minHeight = touch))
                }
                layout(width, height) {
                    children.forEachIndexed { child, placeable ->
                        val point = arcPoint(center, ArcDialSpec.ValueRadius.toPx(),
                            (visible[child] - position) * detentDegrees)
                        if (point.x in 0f..width.toFloat() && point.y in 0f..height.toFloat()) {
                            placeable.place((point.x - touch / 2f).roundToInt(), (point.y - touch / 2f).roundToInt())
                        }
                    }
                }
            }
        }
    }
}

private fun Modifier.layoutRotatedValue(horizontal: Boolean): Modifier = layout { measurable, _ ->
    // The 48dp dimension is the touch target. Measure the complete label around its centre.
    val text = measurable.measure(Constraints())
    val footprint = controlScaleTextPlacement(IntSize(text.width, text.height), horizontal)
    layout(footprint.size.width, footprint.size.height) {
        text.place(footprint.offset.x, footprint.offset.y)
    }
}
