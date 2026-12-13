package dev.cinematic.p0

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.abs

internal object ArcDialSpec {
    val Height = 129.dp
    val HeadingHeight = 36.dp
    val HeadingTarget = 44.dp
    val HeadingSize = 11.sp
    val CloseSize = 22.sp
    val RangeHeadingSide = 64.dp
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
    val GridTextSize = 18.sp
    val GridCellPadding = 4.dp
    val GridUnderlineWidth = 36.dp
    val GridUnderlineHeight = 2.dp
    val GridUnderlineGap = 2.dp
    val RangeLength = 124.dp
    val RangeStroke = 2.dp
    val RangeDot = 10.dp
}

/** Keeps the heading above the arc face so capture and develop share one vertical order. */
@Composable
internal fun ArcDialPanel(
    heading: @Composable () -> Unit,
    face: @Composable () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier.fillMaxWidth()) {
        Box(Modifier.fillMaxWidth().height(ArcDialSpec.HeadingTarget)) {
            heading()
        }
        face()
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
