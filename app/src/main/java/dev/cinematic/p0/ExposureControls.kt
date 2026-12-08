package dev.cinematic.p0

import android.view.HapticFeedbackConstants
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.sp

/** Equal side slots keep every title centered and place close at the same right edge. */
@Composable
fun CaptureRulerHeading(
    label: String, onClose: () -> Unit, closeEnabled: Boolean,
    modifier: Modifier = Modifier, rotation: Float = 0f, horizontal: Boolean = false, waiting: Boolean = false,
    displayLabel: String = label,
    action: @Composable BoxScope.() -> Unit = {},
) {
    val overlay = LocalArcDialOverlay.current
    if (overlay?.gridOpen == true) return
    val range = overlay?.range
    val title = captureRulerTitle(displayLabel, waiting)
    val heading = if (range == null && title.isEmpty()) {
        modifier.semantics { contentDescription = captureRulerDescription(label, waiting) }
    } else modifier
    Box(heading.fillMaxWidth().height(ArcDialSpec.HeadingTarget)) {
        if (horizontal && range == null && title.isNotEmpty()) {
            // In the rotated view, put the description beside the dial on the viewfinder edge.
            Layout(content = {
                CaptureRulerTitle(label, displayLabel, waiting, rotation, horizontal)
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
            val side = if (range == null) Modifier.weight(1f) else Modifier.width(64.dp)
            Box(side.fillMaxHeight(), contentAlignment = Alignment.CenterStart) { action() }
            Box(Modifier.weight(2f).height(ArcDialSpec.HeadingHeight), contentAlignment = Alignment.Center) {
                if (range != null) ArcDialRangeBar(range, rotation)
                else if (!horizontal && title.isNotEmpty()) CaptureRulerTitle(label, displayLabel, waiting, rotation, horizontal)
            }
            Box(side.fillMaxHeight(), contentAlignment = Alignment.CenterEnd) {
                TextButton(onClick = onClose, enabled = closeEnabled, modifier = Modifier.size(ArcDialSpec.HeadingTarget).semantics {
                    contentDescription = "目盛りを閉じる"
                }, contentPadding = PaddingValues(0.dp)) {
                    Text("×", Modifier.graphicsLayer { rotationZ = rotation }, style = CaptureDesign.Value.copy(fontSize = 22.sp),
                        color = if (closeEnabled) CaptureDesign.Text else CaptureDesign.Disabled)
                }
            }
        }
    }
}

@Composable
private fun CaptureRulerTitle(label: String, displayLabel: String, waiting: Boolean, rotation: Float, horizontal: Boolean) {
    BoxWithConstraints(contentAlignment = Alignment.Center) {
        val density = LocalDensity.current
        val measurer = rememberTextMeasurer()
        val title = captureRulerTitle(displayLabel, waiting)
        val room = with(density) { captureModeLabelRoom(IntSize(maxWidth.roundToPx(), maxHeight.roundToPx()), horizontal) }
        val style = CaptureDesign.Label
        val size = remember(title, room, density, measurer) {
            controlValueFontSize(11f) { candidate ->
                val text = measurer.measure(title, style.copy(fontSize = candidate.sp), maxLines = 1, softWrap = false).size
                text.width <= room.width && text.height <= room.height
            }
        }
        Text(title, Modifier.layout { measurable, constraints ->
            val text = measurable.measure(controlScaleTextConstraints(constraints, horizontal))
            val placement = controlScaleTextPlacement(IntSize(text.width, text.height), horizontal)
            layout(placement.size.width, placement.size.height) { text.place(placement.offset.x, placement.offset.y) }
        }.graphicsLayer { rotationZ = rotation }.semantics {
            contentDescription = captureRulerDescription(label, waiting)
        }, style = style.copy(fontSize = size.sp), color = CaptureDesign.Text, maxLines = 1, softWrap = false,
            textAlign = TextAlign.Center)
    }
}

/** Presentation only: callers own camera requirements, queueing, and acceptance. */
@Composable
internal fun ExposureSelectionScale(
    label: String,
    labels: List<String>,
    selectedIndex: Int,
    enabled: Boolean,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
    rotation: Float = 0f,
    horizontal: Boolean = false,
    valueColor: Color = CaptureDesign.Text,
    canSelect: () -> Boolean = { true },
    descriptions: List<String> = labels,
    allowCurrentSelection: Boolean = false,
    allowCurrentSelectionNow: () -> Boolean = { true },
    isMajor: (Int) -> Boolean = { false },
    majorGridOnly: Boolean = false,
    gridLabelOverrides: Map<Int, String> = emptyMap(),
    autoLabel: String? = null,
    autoSelected: Boolean = false,
    onAuto: () -> Unit = {},
    arcLabels: ArcDialSpec.Labels = ArcDialSpec.Labels.Standard,
) {
    val interactive = enabled && selectedIndex in labels.indices
    val currentIndex by rememberUpdatedState(selectedIndex)
    val currentCount by rememberUpdatedState(labels.size)
    val currentSelect by rememberUpdatedState(onSelect)
    val currentCanSelect by rememberUpdatedState(canSelect)
    val currentAllowSelection by rememberUpdatedState(allowCurrentSelection)
    val currentAllowSelectionNow by rememberUpdatedState(allowCurrentSelectionNow)
    val interactiveNow by rememberUpdatedState(interactive)
    val view = LocalView.current
    val overlay = LocalArcDialOverlay.current
    val density = LocalDensity.current
    val stepPx = with(density) { ArcDialSpec.DetentDistance.toPx() }
    val rowPx = with(density) { ArcDialSpec.GridRowHeight.roundToPx() }
    val gridIndices = labels.indices.filter { !majorGridOnly || isMajor(it) }
    val gridLabels = gridIndices.map { gridLabelOverrides[it] ?: labels[it] } + listOfNotNull(autoLabel)
    val columns = ArcDialSpec.GridColumns
    val gridRows = (gridLabels.size + columns - 1) / columns
    var dialBottomInRoot by remember { mutableFloatStateOf(0f) }
    val availableHeight = (dialBottomInRoot - (overlay?.safeTopInRoot ?: 0f)).toInt().coerceAtLeast(0)
    val visibleRows = minOf(gridRows, ArcDialSpec.GridVisibleRows, availableHeight / rowPx)
    val lastFirstRow = gridRows - visibleRows
    val edgePx = with(density) { ArcDialSpec.GridScrollEdge.toPx() }
    var firstRow by remember(label, labels) { mutableIntStateOf(0) }
    val currentAuto by rememberUpdatedState(onAuto)
    var gridOpen by remember(label, labels) { mutableStateOf(false) }
    var hovered by remember(label, labels) { mutableStateOf<Int?>(null) }
    var flinging by remember(label, labels) { mutableStateOf(false) }
    var detent by remember(label, labels) { mutableStateOf(ControlDetentState(selectedIndex)) }
    var dispatchedIndex by remember(label, labels) { mutableIntStateOf(selectedIndex) }
    var dragging by remember(label, labels) { mutableStateOf(false) }
    val currentGridIndex = if (autoLabel != null && autoSelected) gridIndices.size else gridIndices.indexOf(dispatchedIndex)
    val latestGridIndex by rememberUpdatedState(currentGridIndex)
    LaunchedEffect(selectedIndex, label, labels) {
        if (!dragging) { dispatchedIndex = selectedIndex; detent = ControlDetentState(selectedIndex) }
    }
    fun dispatch(target: Int): Boolean {
        val next = dispatchControlScaleSelection(currentCount, dispatchedIndex, target, interactiveNow,
            currentCanSelect, currentAllowSelection && (target != dispatchedIndex || currentAllowSelectionNow()), currentSelect) ?: return false
        dispatchedIndex = next
        // Flags 0 preserve both the View's and the user's haptic settings.
        view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK, 0)
        return true
    }
    fun advance(distance: Float): Boolean {
        val update = controlDetentDrag(currentCount, detent, distance, stepPx)
        detent = update.state
        for (next in update.selections) if (!dispatch(next)) {
            detent = ControlDetentState(dispatchedIndex)
            return false
        }
        return true
    }
    fun canInteract() = interactiveNow && currentCanSelect()
    SideEffect {
        overlay?.gridOpen = gridOpen
        overlay?.range = if (flinging && labels.size > 1) {
            ArcDialRange(labels.first(), labels.last(), dispatchedIndex.toFloat() / labels.lastIndex)
        } else null
    }
    DisposableEffect(overlay, label, labels) {
        onDispose {
            overlay?.gridOpen = false
            overlay?.range = null
        }
    }
    Box(modifier.fillMaxWidth().height(ArcDialSpec.Height).alpha(if (interactive) 1f else .45f)
        .onGloballyPositioned { dialBottomInRoot = it.positionInRoot().y + it.size.height }) {
        ArcDial(
            labels, dispatchedIndex, interactive, rotation, horizontal,
            if (dragging && valueColor == CaptureDesign.Text) CaptureDesign.Inverted else valueColor, isMajor,
            description = { "$label ${descriptions.getOrElse(it) { labels[it] }}" },
            select = { dispatch(it) }, arcLabels = arcLabels,
            modifier = Modifier.matchParentSize()
                .then(if (interactive) Modifier.pointerInput(overlay, label, labels, gridIndices, autoLabel, stepPx, rowPx, visibleRows) {
                    trackArcDial(
                        canInteract = ::canInteract,
                        touchGeneration = { overlay?.touchGeneration ?: 0 },
                        startDrag = {
                            dragging = true
                            dispatchedIndex = currentIndex
                            detent = ControlDetentState(currentIndex)
                        },
                        advance = ::advance,
                        atEnd = { if (it > 0f) dispatchedIndex >= currentCount - 1 else dispatchedIndex <= 0 },
                        finishDrag = { dragging = false; detent = ControlDetentState(dispatchedIndex) },
                        setFling = { flinging = it },
                        hasGrid = visibleRows > 0,
                        openGrid = {
                            firstRow = (latestGridIndex / columns - visibleRows / 2).coerceIn(0, lastFirstRow)
                            gridOpen = true
                            view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS, 0)
                        },
                        hoverGrid = { position, width, height ->
                            val start = firstRow * columns
                            val count = minOf(gridLabels.size - start, visibleRows * columns)
                            val target = arcDialGridHit(position, width, height, rowPx, count)?.plus(start)
                            if (target != hovered && target != null) {
                                view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK, 0)
                            }
                            hovered = target
                        },
                        gridScrollDirection = { position, width, height ->
                            val top = height - visibleRows * rowPx
                            if (position.x < 0 || position.x >= width || position.y < top || position.y >= height) 0
                            else when {
                                position.y < top + edgePx && firstRow > 0 -> -1
                                position.y >= height - edgePx && firstRow < lastFirstRow -> 1
                                else -> 0
                            }
                        },
                        scrollGrid = { firstRow += it },
                        closeGrid = { apply ->
                            val target = hovered
                            hovered = null
                            gridOpen = false
                            if (apply && target != null && canInteract()) {
                                val index = gridIndices.getOrNull(target)
                                if (index != null) dispatch(index) else currentAuto()
                            }
                        },
                    )
                } else Modifier)
                .semantics {
                    if (interactive && labels.size > 1) {
                        progressBarRangeInfo = ProgressBarRangeInfo(selectedIndex.toFloat(), 0f..(labels.size - 1).toFloat(), labels.size - 2)
                        setProgress { position ->
                            if (!interactiveNow || currentCount <= 0 || !position.isFinite()) false else {
                                dispatch(kotlin.math.round(position).toInt().coerceIn(0, currentCount - 1))
                            }
                        }
                    }
                },
        )
        if (gridOpen && interactive && visibleRows > 0) {
            val start = firstRow.coerceAtMost(lastFirstRow) * columns
            val visible = gridLabels.drop(start).take(visibleRows * columns)
            ArcDialGrid(visible, currentGridIndex - start, hovered?.minus(start), rotation, rowPx, availableHeight, Modifier.matchParentSize())
        }
    }
}
