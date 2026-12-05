package dev.cinematic.p0

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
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
internal fun ArcDialRangeBar(range: ArcDialRange, rotation: Float) {
    Row(Modifier.padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        RangeEndpoint(range.min, rotation, Modifier.weight(1f, fill = false))
        Canvas(Modifier.width(ArcDialSpec.RangeLength).height(ArcDialSpec.RangeDot)) {
            drawLine(CaptureDesign.Dim, Offset(0f, center.y), Offset(size.width, center.y), ArcDialSpec.RangeStroke.toPx())
            drawCircle(CaptureDesign.Text, ArcDialSpec.RangeDot.toPx() / 2, Offset(size.width * range.fraction, center.y))
        }
        RangeEndpoint(range.max, rotation, Modifier.weight(1f, fill = false))
    }
}

@Composable
private fun RangeEndpoint(label: String, rotation: Float, modifier: Modifier) {
    Text(label, modifier.graphicsLayer { rotationZ = rotation }, color = CaptureDesign.Dim,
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

@Composable
internal fun ArcDialGrid(
    labels: List<String>, current: Int, hovered: Int?, rotation: Float, rowPx: Int,
    availableHeight: Int, modifier: Modifier,
) {
    Layout(modifier = modifier, content = {
        Box(contentAlignment = Alignment.Center) {
            Text("指を離した値へ移動。外で離すと取消",
                Modifier.background(CaptureDesign.Scrim).padding(horizontal = 12.dp, vertical = 6.dp)
                    .graphicsLayer { rotationZ = rotation },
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
                        Box(Modifier.then(
                            if (highlighted) Modifier.background(CaptureDesign.Inverted) else Modifier
                        ).semantics { selected = active }, contentAlignment = Alignment.Center) {
                            Text(text, Modifier.graphicsLayer { rotationZ = rotation },
                                color = when {
                                    highlighted -> CaptureDesign.Black
                                    active -> CaptureDesign.Text
                                    else -> CaptureDesign.Muted
                                }, style = CaptureDesign.Value.copy(fontSize = 18.sp,
                                    fontWeight = if (active || highlighted) FontWeight.SemiBold else FontWeight.Medium),
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (active) Box(Modifier.align(Alignment.BottomCenter).padding(bottom = 6.dp)
                                .width(36.dp).height(2.dp)
                                .background(if (highlighted) CaptureDesign.Black else CaptureDesign.Text))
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
