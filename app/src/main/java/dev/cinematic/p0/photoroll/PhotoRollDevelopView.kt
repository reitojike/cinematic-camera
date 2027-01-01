package dev.cinematic.p0.photoroll

import dev.cinematic.p0.*
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.changedToDownIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.cinematic.p0.captureChromeColor
import dev.cinematic.p0.CaptureChromeTone
import dev.cinematic.p0.CaptureStatusChip
import dev.cinematic.p0.StatusChip
import dev.cinematic.p0.StatusChipStyle
import dev.cinematic.p0.captureNeedsFullScroll
import dev.cinematic.p0.CaptureDesign
import dev.cinematic.p0.photoedit.*

private val DevelopCompareGuidePadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
private val DevelopCompactViewportHeight = 260.dp
private const val DevelopDisplayLabel = "表示"
private const val DevelopCompareLabel = "比較"
internal const val DevelopZoomInfo = "ピンチで最大4倍まで拡大でき、ダブルタップで等倍と2倍を切り替えます。拡大は長辺1024pxのプレビューを引き伸ばした表示で、原寸の等倍ではありません。ピントの最終確認は保存したJPEGで行ってください。"

@Composable
private fun DevelopCompareGuide(modifier: Modifier = Modifier) {
    Text(
        "画像を長押しすると基準表示",
        modifier.background(CaptureDesign.Scrim).padding(DevelopCompareGuidePadding),
        style = CaptureDesign.Explanation,
        color = CaptureDesign.Text,
    )
}

@Composable
private fun DevelopCompareGuideAndPanel(showGuide: Boolean, panel: @Composable () -> Unit) {
    Layout(content = {
        if (showGuide) DevelopCompareGuide() else Box(Modifier)
        panel()
    }) { (guideMeasurable, panelMeasurable), constraints ->
        val guide = guideMeasurable.measure(constraints.copy(minWidth = 0, minHeight = 0))
        val dial = panelMeasurable.measure(
            constraints.copy(minHeight = 0, maxHeight = (constraints.maxHeight - guide.height).coerceAtLeast(0)),
        )
        layout(dial.width, guide.height + dial.height) {
            dial.place(0, guide.height)
            if (showGuide) guide.place((dial.width - guide.width) / 2, 0)
        }
    }
}

/** Controls keep their portrait footprint; only the drawn content turns about its centre. */
private fun Modifier.developRotateInPlace(angle: Float): Modifier = graphicsLayer { rotationZ = angle }

internal fun developInlineSwitchWidthPx(rowWidthPx: Int, sidePaddingPx: Int, centerWidthPx: Int, preferredWidthPx: Int): Int =
    ((rowWidthPx - sidePaddingPx * 2 - centerWidthPx) / 2).coerceIn(0, preferredWidthPx)

internal fun developSwitchNeedsTwoRows(widestLabelPx: Int, switchWidthPx: Int, minChoiceWidthPx: Int): Boolean =
    maxOf(widestLabelPx, minChoiceWidthPx) > switchWidthPx / 2

internal fun developSaveLabel(mode: PhotoRollPreviewMode, phase: PhotoRollSavePhase?, pending: Boolean, editing: Boolean): String = when {
    pending || phase == PhotoRollSavePhase.SAVING -> "保存確認中"
    editing -> "調整中 · ×で保存へ"
    phase == PhotoRollSavePhase.READY -> "保存前"
    phase == PhotoRollSavePhase.PUBLISHED -> "公開確認済み · 開く前に照合"
    phase == PhotoRollSavePhase.UNCONFIRMED -> "保存未確認 · 再照合"
    phase == PhotoRollSavePhase.GPU_FAILED -> "GPU 保存失敗 · 再試行"
    phase == PhotoRollSavePhase.CANCELLED -> "保存取消済み · 再試行"
    phase == PhotoRollSavePhase.HOLD -> "保存保留"
    else -> "保存準備未確認"
}

/** Legacy 31-argument compatibility adapter for existing androidTest callers. */
@Composable internal fun PhotoRollDevelopView(name: String, mode: PhotoRollPreviewMode, state: DevelopStrengthEditor,
    readState: () -> DevelopStrengthEditor, phase: PhotoRollPhase,
    foreground: Boolean,
    savePhase: PhotoRollSavePhase?, savePending: Boolean, saveEnabled: Boolean, beginEnabled: Boolean,
    save: () -> Unit, begin: () -> Unit, back: () -> Unit,
    change: (PhotoEditInputToken, PhotoEditParameter, Double) -> Unit, reset: (PhotoEditInputToken) -> Unit,
    apply: (PhotoEditInputToken) -> Unit, cancel: (PhotoEditInputToken) -> Unit, close: (PhotoEditInputToken) -> Unit,
    modifier: Modifier = Modifier, viewportModifier: Modifier = Modifier,
    gpuSession: GpuPhotoRollSession? = null, gpuReady: Boolean = false,
    gpuPresentedValues: PhotoEditValues? = state.displayedValues,
    initialGuide: InitialPreviewFrame? = null,
    productMessages: ScreenMessages = ScreenMessages(), productFailureFallback: UiMessage? = null, productSave: DevelopSavePresentation? = null,
    onProductAction: (MessageAction) -> Unit = {},
    faceFrames: DevelopFaceFrames? = null, faceRedetect: MessageControl? = null,
    previewImageSize: androidx.compose.ui.unit.IntSize? = faceFrames?.let { androidx.compose.ui.unit.IntSize(it.imageWidth, it.imageHeight) },
    info: @Composable () -> Unit) {
    var chrome by remember { mutableStateOf(DevelopChromeState()) }
    // Same reset as the product holder: a new GPU session starts at Fit.
    var zoom by remember(gpuSession) { mutableStateOf(DevelopPreviewZoom.Identity) }
    val previewScopeToken = remember(foreground, gpuSession) { Any() }
    var comparingToken by remember { mutableStateOf<Any?>(null) }
    PhotoRollDevelopView(
        uiState = DevelopScreenState(
            name = name,
            mode = mode,
            editor = state,
            phase = phase,
            foreground = foreground,
            save = DevelopSaveUiState(
                savePhase = savePhase,
                savePending = savePending,
                saveEnabled = saveEnabled,
                beginEnabled = beginEnabled,
                presentation = productSave,
            ),
            preview = DevelopPreviewUiState(
                gpuSession = gpuSession,
                gpuReady = gpuReady,
                gpuPresentedValues = gpuPresentedValues,
                initialGuide = initialGuide,
                faceFrames = faceFrames,
                faceRedetect = faceRedetect,
                imageSize = previewImageSize,
                zoom = zoom,
            ),
            messages = DevelopMessagesUiState(
                productMessages = productMessages,
                productFailureFallback = productFailureFallback,
            ),
            chrome = chrome,
            comparingScopeMatches = comparingToken === previewScopeToken,
        ),
        actions = DevelopActions(
            readEditor = readState,
            onBack = back,
            onSave = save,
            onBeginEdit = begin,
            onChange = change,
            onReset = reset,
            onApply = apply,
            onCancel = cancel,
            onCloseEdit = close,
            onProductAction = onProductAction,
            onToggleInfo = { chrome = chrome.toggleInfo() },
            onDismissInfo = { chrome = chrome.dismissInfo() },
            onSelectParameter = { chrome = chrome.selectParameter(it) },
            onSetComparing = { before ->
                chrome = chrome.setComparing(before)
                comparingToken = if (before) previewScopeToken else null
            },
            onZoomChange = { zoom = it },
        ),
        modifier = modifier,
        viewportModifier = viewportModifier,
        info = info,
    )
}

@Composable internal fun PhotoRollDevelopView(
    uiState: DevelopScreenState,
    actions: DevelopActions,
    modifier: Modifier = Modifier,
    viewportModifier: Modifier = Modifier,
    info: @Composable () -> Unit,
) {
    // Landscape keeps the portrait layout: display text stays put, controls turn in place.
    val angle = LocalCaptureAngle.current
    val horizontal = LocalCaptureHorizontal.current
    val rotatedControl = Modifier.developRotateInPlace(angle)
    val session = uiState.session
    val adjustments = uiState.adjustments
    val compareEnabled = uiState.compareEnabled
    val requested = uiState.requestedValues
    val captionUpdating = uiState.captionUpdating
    val comparing = uiState.effectiveComparing
    val saveLabel = uiState.saveLabel
    val saveTone = uiState.saveTone
    val saveColor = captureChromeColor(saveTone)
    val save = uiState.save
    val preview = uiState.preview
    val productMessages = uiState.messages.productMessages
    val productFailureFallback = uiState.messages.productFailureFallback
    val dialOverlay = remember(session?.inputToken, uiState.chrome.selectedParameter) { ArcDialOverlayState() }
    CompositionLocalProvider(LocalArcDialOverlay provides dialOverlay) {
    BoxWithConstraints(modifier.fillMaxSize().background(CaptureDesign.Ink)
        .pointerInput(dialOverlay) {
            awaitPointerEventScope {
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    if (event.changes.any { it.changedToDownIgnoreConsumed() }) dialOverlay.touchGeneration++
                }
            }
        }) {
        val fontScale = LocalDensity.current.fontScale
        // Inline notes and enlarged dials use scrollable space beyond the fixed image viewport.
        val compact = captureNeedsFullScroll(maxWidth.value, maxHeight.value, fontScale, 560f)
        val editorPanel: @Composable () -> Unit = {
            if (session != null) key(uiState.chrome.selectedParameter) {
                DevelopCompareGuideAndPanel(showGuide = !dialOverlay.gridOpen) {
                    Box(Modifier.fillMaxWidth()
                        .pointerInput(Unit) { detectTapGestures(onTap = {}) }
                        .semantics { contentDescription = "現像調整パネル" }) {
                        DevelopStrengthEditorPane(
                            uiState.editor, actions.readEditor, uiState.chrome.selectedParameter,
                            uiState.foreground, uiState.phase,
                            actions.onChange, actions.onReset, actions.onApply, actions.onCloseEdit,
                        )
                    }
                }
            }
        }
        val problemInEmptyViewport = uiState.problemInEmptyViewport
        Column(
            Modifier.fillMaxSize().then(if (compact) Modifier.verticalScroll(rememberScrollState()) else Modifier),
        ) {
            Row(Modifier.fillMaxWidth().heightIn(min = 44.dp), verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = actions.onBack, shape = RectangleShape, modifier = Modifier.semantics { contentDescription = "一覧へ戻る" }) { Text("‹", rotatedControl, style = CaptureDesign.Label) }
                // File name and badges are display-only: same place and reading direction as portrait.
                Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                    StatusChip(CaptureStatusChip("mode", "DNG 現像", mode = true, tone = CaptureChromeTone.NORMAL),
                        style = StatusChipStyle.EDITOR_BADGE)
                    StatusChip(CaptureStatusChip("save", saveLabel, tone = saveTone),
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = StatusChipStyle.EDITOR_BADGE)
                    Text(uiState.name, Modifier.weight(1f, fill = false).padding(8.dp),
                        style = CaptureDesign.Label, color = CaptureDesign.Text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                // Previous/next sit between the name and ⓘ; they turn in place like the other controls.
                uiState.step?.let { step ->
                    CaptureTextAction(
                        MessageControl(MessageAction.PREVIOUS_PHOTO, "前", enabled = step.previousEnabled, description = "前の DNG"),
                        { actions.onPrevious() }, labelModifier = rotatedControl)
                    CaptureTextAction(
                        MessageControl(MessageAction.NEXT_PHOTO, "次", enabled = step.nextEnabled, description = "次の DNG"),
                        { actions.onNext() }, labelModifier = rotatedControl)
                }
                CaptureTextAction(
                    MessageControl(MessageAction.OPEN_INFO, "ⓘ", description = "原本と現像について"),
                    { actions.onToggleInfo() }, labelModifier = rotatedControl)
            }
            Box((if (compact) Modifier.fillMaxWidth().height(DevelopCompactViewportHeight) else Modifier.fillMaxWidth().weight(1f))
                .onGloballyPositioned { dialOverlay.safeTopInRoot = it.positionInRoot().y }
                .then(viewportModifier).semantics { contentDescription = "現像画像の表示領域" }, contentAlignment = Alignment.Center) {
                if (preview.gpuSession != null) GpuPhotoRollImage(preview.gpuSession, requested, comparing && compareEnabled,
                    compareEnabled, actions.onSetComparing, Modifier.fillMaxSize(), updating = captionUpdating,
                    initialGuide = preview.initialGuide, faceFrames = preview.faceFrames,
                    imageSize = preview.imageSize, zoom = preview.zoom, onZoomChange = actions.onZoomChange,
                    allowLongPress = !dialOverlay.gridOpen, header = { before ->
                        val caption = preview.initialGuide?.let { initialGuideCaption(it) }
                            ?: developCaption(before, captionUpdating)
                        Column(Modifier.fillMaxWidth()) {
                            DevelopCaption(caption, Modifier.fillMaxWidth())
                            productMessages.banner?.let { CaptureBanner(it, actions.onProductAction, failureFallback = productFailureFallback) }
                        }
                    })
                else Column(Modifier.align(Alignment.TopCenter).fillMaxWidth()
                    .then(if (compact && problemInEmptyViewport) Modifier.fillMaxHeight() else Modifier)) {
                    DevelopCaption(developCaption(false, captionUpdating), Modifier.fillMaxWidth())
                    productMessages.banner?.let { CaptureBanner(it, actions.onProductAction, failureFallback = productFailureFallback) }
                    if (compact && problemInEmptyViewport) productMessages.center?.let { centerProblem ->
                        Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                            CaptureProblem(centerProblem, actions.onProductAction,
                                Modifier.verticalScroll(rememberScrollState()), failureFallback = productFailureFallback)
                        }
                    }
                }
                if (!compact) productMessages.center?.let {
                    if (it.slot == MessageSlot.PROBLEM) CaptureProblem(it, actions.onProductAction, Modifier.align(Alignment.Center).verticalScroll(rememberScrollState()), failureFallback = productFailureFallback)
                    else CaptureCenter(it, actions.onProductAction, Modifier.align(Alignment.Center))
                }
                if (session != null || productMessages.toast != null) {
                    // Only the image determines the viewport size, including in compact mode.
                    Box(Modifier.matchParentSize(), contentAlignment = Alignment.BottomCenter) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            productMessages.toast?.let {
                                Box(Modifier.weight(1f, fill = false)) {
                                    CaptureToast(developToastPresentation(it, compact))
                                }
                            }
                            editorPanel()
                        }
                    }
                }
            }
            // With no image, the problem belongs in the empty 260dp viewport; its actions can scroll.
            if (compact && !problemInEmptyViewport) productMessages.center?.let {
                if (it.slot == MessageSlot.PROBLEM) CaptureProblem(it, actions.onProductAction, failureFallback = productFailureFallback)
                else CaptureCenter(it, actions.onProductAction)
            }
            productMessages.inline.forEach { CaptureInlineNote(it, actions.onProductAction) }
            val selectedParameter = uiState.selectedEditingParameter
            val items = PhotoEditParameter.entries.map { key ->
                val supported = key == PhotoEditParameter.STRENGTH || adjustments
                val value = requested[key]
                val displayed = uiState.editor.displayedValues?.get(key)
                val dirty = supported && value != displayed
                val enabled = preview.initialGuide == null && supported && uiState.foreground && (session != null || save.beginEnabled)
                val label = when (key) {
                    PhotoEditParameter.STRENGTH -> "強さ"
                    PhotoEditParameter.TEMPERATURE -> "色温度"
                    PhotoEditParameter.BRIGHTNESS -> "明るさ"
                }
                val valueLabel = if (supported && value != null) editValueLabel(key, value) else "—"
                val relative = key == PhotoEditParameter.TEMPERATURE && supported
                val tag = when {
                    preview.initialGuide != null -> ""
                    !supported -> "未対応"
                    dirty -> "未反映"
                    relative -> "相対"
                    else -> ""
                }
                val spokenState = buildList {
                    add(valueLabel)
                    if (relative) add("相対")
                    if (preview.initialGuide == null) {
                        add(when {
                            !supported -> "未対応"
                            dirty -> "指定 · 未反映"
                            key == PhotoEditParameter.BRIGHTNESS -> "EV"
                            else -> "表示中"
                        })
                        if (dirty) add(displayed?.let { "表示中 ${editValueLabel(key, it)}" } ?: "表示中の値なし")
                    }
                }.joinToString(" · ")
                ControlValueItem(
                    key, label, valueLabel,
                    valueColor = when {
                        !enabled -> CaptureDesign.Disabled
                        selectedParameter != null && selectedParameter != key -> CaptureDesign.Dim
                        dirty -> CaptureDesign.Amber
                        else -> CaptureDesign.Text
                    },
                    enabled = enabled, description = label, tag = tag,
                    tagColor = if (tag == "未反映") CaptureDesign.Amber else CaptureDesign.Dim,
                    stateDescription = spokenState,
                )
            }
            ControlValueLine(items, selectedParameter, onSelect = {
                actions.onSelectParameter(it)
                if (session == null) actions.onBeginEdit()
            }, rotation = angle, horizontal = horizontal)

            val cancelButton: @Composable () -> Unit = {
                TextButton(onClick = { session?.let { actions.onCancel(it.inputToken) } }, enabled = uiState.foreground && session != null,
                    shape = RectangleShape) { Text("取消", rotatedControl, style = CaptureDesign.Label) }
            }
            val saveButton: @Composable () -> Unit = {
                Column(Modifier.semantics(mergeDescendants = true) { contentDescription = save.presentation?.description ?: when (save.savePhase) {
                    PhotoRollSavePhase.CANCELLED -> "取り消した保存を同じ設定で再試行"; PhotoRollSavePhase.GPU_FAILED -> "同じ GPU 保存を再試行"; PhotoRollSavePhase.PUBLISHED -> "保存したJPEGを照合して開く"; PhotoRollSavePhase.UNCONFIRMED -> "同じ保存を再照合"; else -> "JPEGを保存" }
                    stateDescription = saveLabel
                    if (!save.saveEnabled) disabled() }.clickable(enabled = save.saveEnabled, role = Role.Button, onClick = actions.onSave)
                    .then(rotatedControl).width(ActionRailButtonWidth).heightIn(min = ActionRailButtonWidth), horizontalAlignment = Alignment.CenterHorizontally) {
                    Box(Modifier.size(67.dp), contentAlignment = Alignment.Center) {
                        Canvas(Modifier.fillMaxSize()) {
                            val dashed = save.savePending || save.savePhase == PhotoRollSavePhase.SAVING
                            drawCircle(saveColor, radius = size.minDimension / 2 - 2.dp.toPx(), style = Stroke(2.dp.toPx(), pathEffect =
                                if (dashed) PathEffect.dashPathEffect(floatArrayOf(6.dp.toPx(), 4.dp.toPx())) else null))
                            drawCircle(saveColor.copy(alpha = if (save.saveEnabled) .85f else .15f), radius = size.minDimension / 2 - 8.dp.toPx())
                        }
                        Text(save.presentation?.icon ?: when (save.savePhase) { PhotoRollSavePhase.PUBLISHED -> "↗"; PhotoRollSavePhase.GPU_FAILED, PhotoRollSavePhase.CANCELLED -> "↻"; else -> "↓" }, color = if (save.saveEnabled) CaptureDesign.Ink else saveColor, style = CaptureDesign.Value.copy(fontSize = 26.sp))
                    }
                    Text(save.presentation?.actionLabel ?: when {
                        save.savePending || save.savePhase == PhotoRollSavePhase.SAVING -> "保存中"
                        save.savePhase == PhotoRollSavePhase.PUBLISHED -> "開く"
                        save.savePhase in setOf(PhotoRollSavePhase.CANCELLED, PhotoRollSavePhase.GPU_FAILED) -> "再試行"
                        save.savePhase == PhotoRollSavePhase.UNCONFIRMED -> "確認"
                        else -> "保存"
                    }, style = CaptureDesign.Label, maxLines = 1, softWrap = false,
                        color = when {
                            save.presentation?.actionInProgress == true ||
                                (save.presentation == null && (save.savePending || save.savePhase == PhotoRollSavePhase.SAVING)) -> CaptureDesign.Amber
                            save.saveEnabled -> CaptureDesign.Text
                            else -> CaptureDesign.Disabled
                        })
                }
            }
            val displayCompareSwitch: @Composable (Dp) -> Unit = { switchWidth ->
                CaptureTextSwitch(
                    DevelopDisplayLabel, DevelopCompareLabel, comparing, compareEnabled, width = switchWidth,
                    horizontal = horizontal, contentRotation = angle,
                    choiceModifier = { before ->
                        Modifier.selectable(selected = comparing == before, enabled = compareEnabled, role = Role.Button,
                            onClick = { actions.onSetComparing(before) })
                    },
                )
            }
            DevelopSaveRow(cancelButton, saveButton, displayCompareSwitch)
        }
    }
    }
    if (uiState.chrome.showInfo) CaptureDialog(
        MessageDialog("原本と現像について", "原本は読み取り専用です。コピー・上書き・公開は行いません。",
            MessageControl(MessageAction.CLOSE, "閉じる")),
        onDismissRequest = actions.onDismissInfo, onAction = { actions.onDismissInfo() },
        // The dialog stays centred in its own window and turns there, as before.
        modifier = Modifier.captureRotatedContent(angle, horizontal),
    ) {
        Text(uiState.name, style = CaptureDesign.Body, color = CaptureDesign.Text)
        Text("画像を長押ししている間だけ基準表示に切り替わります。", style = CaptureDesign.Body, color = CaptureDesign.Muted)
        Text(DevelopZoomInfo, style = CaptureDesign.Body, color = CaptureDesign.Muted)
        if (adjustments) Text("色温度は相対調整です（K値ではありません）。", style = CaptureDesign.Explanation)
        info()
        // Shown only with the face focus setting on and ML Kit faces (see developFaceRedetectControl).
        preview.faceRedetect?.let { control ->
            CaptureTextAction(control, { actions.onDismissInfo(); actions.onProductAction(it) })
        }
    }
}

@Composable
internal fun DevelopSaveRow(
    cancelButton: @Composable () -> Unit,
    saveButton: @Composable () -> Unit,
    displayCompareSwitch: @Composable (Dp) -> Unit,
) {
    // Landscape uses the portrait rail unchanged; only the controls' contents turn in place.
    val textMeasurer = rememberTextMeasurer()
    val widestSwitchLabelPx = listOf(DevelopDisplayLabel, DevelopCompareLabel).maxOf { label ->
        textMeasurer.measure(label, style = captureTextSwitchLabelStyle(selected = true),
            maxLines = 1, softWrap = false).size.width
    }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val density = LocalDensity.current
        val target = CaptureTextSwitchSpec.Target
        val inlineSwitchWidthPx = with(density) {
            developInlineSwitchWidthPx(constraints.maxWidth, ActionRailSidePadding.roundToPx(),
                ActionRailButtonWidth.roundToPx(), (target * 2).roundToPx())
        }
        val twoRows = developSwitchNeedsTwoRows(widestSwitchLabelPx, inlineSwitchWidthPx,
            with(density) { target.roundToPx() })
        Column {
            ActionRail(left = { cancelButton() }, center = { saveButton() }, right = {
                if (!twoRows) displayCompareSwitch(with(density) { inlineSwitchWidthPx.toDp() })
            })
            if (twoRows) {
                Box(Modifier.fillMaxWidth().background(CaptureDesign.Black).padding(horizontal = ActionRailSidePadding),
                    contentAlignment = Alignment.CenterEnd) {
                    displayCompareSwitch(this@BoxWithConstraints.maxWidth - ActionRailSidePadding * 2)
                }
            }
        }
    }
}
