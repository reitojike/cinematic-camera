package dev.cinematic.p0

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

internal data class ArcDialRange(val min: String, val max: String, val fraction: Float)

internal class ArcDialOverlayState {
    var touchGeneration = 0
    var safeTopInRoot by mutableFloatStateOf(0f)
    var gridOpen by mutableStateOf(false)
    var range by mutableStateOf<ArcDialRange?>(null)
}

internal val LocalArcDialOverlay = compositionLocalOf<ArcDialOverlayState?> { null }

@Composable
internal fun ArcDialRangeBar(range: ArcDialRange) {
    Row(Modifier.padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        RangeEndpoint(range.min, Modifier.weight(1f, fill = false))
        Canvas(Modifier.width(ArcDialSpec.RangeLength).height(ArcDialSpec.RangeDot)) {
            drawLine(CaptureDesign.Dim, Offset(0f, center.y), Offset(size.width, center.y), ArcDialSpec.RangeStroke.toPx())
            drawCircle(CaptureDesign.Text, ArcDialSpec.RangeDot.toPx() / 2, Offset(size.width * range.fraction, center.y))
        }
        RangeEndpoint(range.max, Modifier.weight(1f, fill = false))
    }
}

@Composable
private fun RangeEndpoint(label: String, modifier: Modifier) {
    Text(label, modifier, color = CaptureDesign.Dim,
        style = CaptureDesign.Value.copy(fontSize = 12.sp), maxLines = 1, softWrap = false)
}

private fun gridColumnBoundary(width: Int, column: Int): Int =
    width * column / ArcDialSpec.GridColumns

internal fun arcDialGridHit(position: Offset, width: Int, height: Int, rowPx: Int, count: Int): Int? {
    val columns = ArcDialSpec.GridColumns
    val top = height - (count + columns - 1) / columns * rowPx
    if (position.x < 0 || position.x >= width || position.y < top || position.y >= height) return null
    val row = ((position.y - top) / rowPx).toInt()
    val column = (0 until columns).first { position.x < gridColumnBoundary(width, it + 1) }
    return (row * columns + column).takeIf { it < count }
}

internal fun arcDialGridCellRoom(cell: IntSize, horizontal: Boolean, sidePaddingPx: Int, underlineSpacePx: Int): IntSize {
    val oriented = if (horizontal) IntSize(cell.height, cell.width) else cell
    return IntSize(
        width = (oriented.width - sidePaddingPx).coerceAtLeast(0),
        height = (oriented.height - underlineSpacePx).coerceAtLeast(0),
    )
}

@Composable
internal fun ArcDialGrid(
    labels: List<String>, current: Int, hovered: Int?, rotation: Float, rowPx: Int,
    availableHeight: Int, modifier: Modifier, horizontal: Boolean = false,
) {
    val density = LocalDensity.current
    val measurer = rememberTextMeasurer()
    val sidePaddingPx = with(density) { (ArcDialSpec.GridCellPadding * 2).roundToPx() }
    val underlineSpacePx = with(density) { (ArcDialSpec.GridUnderlineGap + ArcDialSpec.GridUnderlineHeight).roundToPx() }
    Layout(modifier = modifier, content = {
        Box(contentAlignment = Alignment.Center) {
            Text("指を離した値へ移動。外で離すと取消",
                Modifier.background(CaptureDesign.Scrim).padding(horizontal = 12.dp, vertical = 6.dp),
                color = CaptureDesign.Text, style = CaptureDesign.Explanation.copy(fontSize = 13.sp))
        }
        Column(Modifier.fillMaxWidth().background(CaptureDesign.Black).semantics {
            contentDescription = "全段の一覧"
        }) {
            labels.chunked(ArcDialSpec.GridColumns).forEachIndexed { row, entries ->
                Layout(content = {
                    entries.forEachIndexed { column, text ->
                        val index = row * ArcDialSpec.GridColumns + column
                        val active = current == index
                        val highlighted = hovered == index
                        BoxWithConstraints(Modifier.then(
                            if (highlighted) Modifier.background(CaptureDesign.Inverted) else Modifier
                        ).semantics { selected = active }, contentAlignment = Alignment.Center) {
                            val style = CaptureDesign.Value.copy(
                                fontSize = ArcDialSpec.GridTextSize,
                                fontWeight = if (active || highlighted) FontWeight.SemiBold else FontWeight.Medium,
                            )
                            val room = arcDialGridCellRoom(
                                IntSize(constraints.maxWidth, constraints.maxHeight),
                                horizontal,
                                sidePaddingPx,
                                underlineSpacePx,
                            )
                            val fontSize = remember(text, room, style, density, measurer) {
                                controlValueFontSize(ArcDialSpec.GridTextSize.value) { candidate ->
                                    val measured = measurer.measure(
                                        text,
                                        style.copy(fontSize = candidate.sp),
                                        maxLines = 1,
                                        softWrap = false,
                                    ).size
                                    measured.width <= room.width && measured.height <= room.height
                                }.sp
                            }
                            Column(
                                Modifier.captureRotateInPlace(rotation, horizontal)
                                    .padding(horizontal = ArcDialSpec.GridCellPadding),
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                Text(text,
                                    color = when {
                                        highlighted -> CaptureDesign.Black
                                        active -> CaptureDesign.Text
                                        else -> CaptureDesign.Muted
                                    }, style = style.copy(fontSize = fontSize),
                                    maxLines = 1, softWrap = false, overflow = TextOverflow.Visible)
                                Spacer(Modifier.height(ArcDialSpec.GridUnderlineGap))
                                Box(Modifier.width(ArcDialSpec.GridUnderlineWidth).height(ArcDialSpec.GridUnderlineHeight)
                                    .background(if (!active) Color.Transparent
                                        else if (highlighted) CaptureDesign.Black else CaptureDesign.Text))
                            }
                        }
                    }
                }) { cells, constraints ->
                    val width = constraints.maxWidth
                    val placeables = cells.mapIndexed { column, cell ->
                        val cellWidth = gridColumnBoundary(width, column + 1) - gridColumnBoundary(width, column)
                        cell.measure(Constraints.fixed(cellWidth, rowPx))
                    }
                    layout(width, rowPx) {
                        placeables.forEachIndexed { column, cell ->
                            cell.place(gridColumnBoundary(width, column), 0)
                        }
                    }
                }
            }
        }
    }) { measurables, constraints ->
        val width = constraints.maxWidth
        val height = constraints.maxHeight
        val grid = measurables[1].measure(Constraints.fixedWidth(width))
        val guide = measurables[0].measure(Constraints(maxWidth = width))
        layout(width, height) {
            val top = height - grid.height
            grid.place(0, top)
            if (grid.height + guide.height <= availableHeight) {
                guide.place((width - guide.width) / 2, top - guide.height)
            }
        }
    }
}
