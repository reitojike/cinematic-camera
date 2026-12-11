package dev.cinematic.p0

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.constrainWidth
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.abs

internal object ArcDialSpec {
    val Height = 115.dp
    val HeadingHeight = 36.dp
    val HeadingTarget = 44.dp
    val HeadingSize = 11.sp
    val CloseSize = 22.sp
    val RangeHeadingSide = 64.dp
    val DescriptionLength = 160.dp
    val DescriptionInset = 8.dp
    val Radius = 700.dp
    val ValueRadius = Radius - 48.dp
    val FaceHeight = Height - HeadingTarget
    enum class Labels(val detentDegrees: Int, val neighbors: Int, val centerSize: TextUnit, val neighborSize: TextUnit) {
        Standard(6, 2, 30.sp, 18.sp),
        WhiteBalance(11, 1, 24.sp, 15.sp),
    }
    const val VisibleDegrees = 17
    const val FadeStartDegrees = 13
    val TickWidth = 1.dp
    val MinorTick = 5.dp
    val DetentTick = 8.dp
    val MajorTick = 12.dp
    val PointerWidth = 10.dp
    val PointerHeight = 7.dp
    val PointerTop = 3.dp
    val ValueTarget = 48.dp
    val OuterSize = 15.sp
    const val LongLabelFactor = 4.4f
    const val SettleMillis = 35
    val DetentDistance = 24.dp
    const val FlickSpeedDpPerSecond = 1100f
    const val FlickDurationMillis = 250L
    const val VelocityWindowMillis = 50L
    // 指を離した直後の慣性を抑え、段の進み方を追いやすくする。
    const val FlingInitialSpeedScale = 0.5f
    // 減衰を早め、離した後に進む距離を短くする。
    const val FlingTimeConstantSeconds = 0.12f
    const val FlingStopSpeedDpPerSecond = 80f
    const val LongPressMillis = 450L
    const val GridColumns = 5
    val GridRowHeight = 50.dp
    const val GridVisibleRows = 5
    val GridScrollEdge = 18.dp
    const val GridScrollMillis = 180L
    val RangeLength = 124.dp
    val RangeStroke = 2.dp
    val RangeDot = 10.dp
}

/** Portrait capture stacks the 71dp face below the heading; landscape temporarily keeps the v0.1.9 115dp full band. */
internal fun captureDialFaceHeight(horizontal: Boolean): Dp =
    if (horizontal) ArcDialSpec.Height else ArcDialSpec.FaceHeight

/**
 * Places the heading above the arc face by default so portrait capture and develop share one vertical order.
 * When [overlayHeading] is true (temporary capture landscape fallback), the face spans the full dial height
 * and the heading is overlaid at the bottom edge while keeping child state intact across orientation changes.
 */
@Composable
internal fun ArcDialPanel(
    heading: @Composable () -> Unit,
    face: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    overlayHeading: Boolean = false,
) {
    Layout(
        content = {
            Box(Modifier.fillMaxWidth().height(ArcDialSpec.HeadingTarget)) { heading() }
            Box(Modifier.fillMaxWidth()) { face() }
        },
        modifier = modifier.fillMaxWidth(),
    ) { measurables, constraints ->
        val loose = constraints.copy(minHeight = 0)
        val headingPlaceable = measurables[0].measure(loose)
        if (overlayHeading) {
            val facePlaceable = measurables[1].measure(loose)
            val width = constraints.constrainWidth(maxOf(facePlaceable.width, headingPlaceable.width))
            val height = constraints.constrainHeight(maxOf(facePlaceable.height, headingPlaceable.height))
            layout(width, height) {
                facePlaceable.placeRelative(0, 0)
                headingPlaceable.placeRelative(0, height - headingPlaceable.height)
            }
        } else {
            val remainingMax = if (constraints.hasBoundedHeight) {
                (constraints.maxHeight - headingPlaceable.height).coerceAtLeast(0)
            } else {
                Constraints.Infinity
            }
            val facePlaceable = measurables[1].measure(loose.copy(maxHeight = remainingMax))
            val width = constraints.constrainWidth(maxOf(facePlaceable.width, headingPlaceable.width))
            val height = constraints.constrainHeight(headingPlaceable.height + facePlaceable.height)
            layout(width, height) {
                headingPlaceable.placeRelative(0, 0)
                facePlaceable.placeRelative(0, headingPlaceable.height)
            }
        }
    }
}

@Composable
internal fun ArcDial(
    labels: List<String>, index: Int, interactive: Boolean, rotation: Float, horizontal: Boolean,
    valueColor: Color, isMajor: (Int) -> Boolean, description: (Int) -> String,
    select: (Int) -> Unit, modifier: Modifier = Modifier,
    arcLabels: ArcDialSpec.Labels = ArcDialSpec.Labels.Standard,
) {
    val position by key(labels, index in labels.indices) {
        animateFloatAsState(index.toFloat(), tween(ArcDialSpec.SettleMillis), label = "Arc dial detent")
    }
    ArcDialFace(
        position, labels, index, isMajor, arcLabels, valueColor, interactive, rotation, horizontal,
        modifier = modifier,
        labelModifier = { target ->
            Modifier.clickable(enabled = interactive && abs(target - index) <= arcLabels.neighbors,
                role = Role.RadioButton) { select(target) }.semantics {
                selected = target == index
                contentDescription = description(target)
            }
        },
    )
}
