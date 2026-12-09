package dev.cinematic.p0

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

internal val ActionRailButtonWidth = 76.dp
internal val ActionRailSidePadding = 18.dp

@Composable
internal fun ActionRail(
    left: @Composable BoxScope.() -> Unit,
    center: @Composable BoxScope.() -> Unit,
    right: @Composable BoxScope.() -> Unit,
    modifier: Modifier = Modifier,
    centerWidth: Dp = ActionRailButtonWidth,
    sidePadding: Dp = ActionRailSidePadding,
) {
    Row(modifier.fillMaxWidth().height(CaptureLayout.CAPTURE_RAIL.dp)
        .background(CaptureDesign.Black).padding(horizontal = sidePadding),
        verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart, content = left)
        Box(Modifier.width(centerWidth), contentAlignment = Alignment.Center, content = center)
        Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd, content = right)
    }
}
