package dev.cinematic.p0.photoroll

import android.graphics.Bitmap
import dev.cinematic.p0.*
import androidx.compose.foundation.gestures.detectTapGestures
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
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.offset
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
private val DevelopLandscapeHeaderHeight = 76.dp
private val DevelopLandscapeSaveWidth = CaptureLayout.CAPTURE_RAIL.dp
private const val DevelopDisplayLabel = "表示"
private const val DevelopCompareLabel = "比較"

// Keep the center of a fitted image above the dial, even for very wide images.
private val DevelopImageHeightWithDial = DevelopImageReservedHeight + ArcDialSpec.Height * 2

@Composable
private fun DevelopImageHeader(
    caption: UiMessage,
    imageHeight: Dp,
    banner: (@Composable () -> Unit)?,
) {
    Layout(
        modifier = Modifier.fillMaxWidth(),
        content = {
            Box(Modifier.fillMaxWidth()) {
                DevelopCaption(caption, Modifier.fillMaxWidth(), imageReservedHeight = 0.dp)
            }
            if (banner != null) {
                Box(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) { banner() }
            }
        },
    ) { measurables, constraints ->
        val headerHeight = (constraints.maxHeight - imageHeight.roundToPx()).coerceAtLeast(0)
        val bannerPlaceable = measurables.getOrNull(1)?.measure(
            constraints.copy(minHeight = 0, maxHeight = headerHeight),
        )
        val captionPlaceable = measurables.first().measure(
            constraints.copy(minHeight = 0, maxHeight = headerHeight - (bannerPlaceable?.height ?: 0)),
        )
        layout(captionPlaceable.width, captionPlaceable.height + (bannerPlaceable?.height ?: 0)) {
            captionPlaceable.placeRelative(0, 0)
            bannerPlaceable?.placeRelative(0, captionPlaceable.height)
        }
    }
}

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
private fun DevelopCompareGuideAndPanel(panel: @Composable () -> Unit) {
    Layout(content = {
        DevelopCompareGuide()
        panel()
    }) { (guideMeasurable, panelMeasurable), constraints ->
        val guide = guideMeasurable.measure(constraints.copy(minWidth = 0, minHeight = 0))
        val dial = panelMeasurable.measure(
            constraints.copy(minHeight = 0, maxHeight = (constraints.maxHeight - guide.height).coerceAtLeast(0)),
        )
        layout(dial.width, guide.height + dial.height) {
            dial.place(0, guide.height)
            guide.place((dial.width - guide.width) / 2, 0)
        }
    }
}

@Composable
private fun DevelopPage(
    modifier: Modifier,
    landscapeAngle: Float?,
    showGuide: Boolean,
    content: @Composable BoxWithConstraintsScope.() -> Unit,
) {
    SubcomposeLayout(modifier.fillMaxSize().background(CaptureDesign.Ink)) { constraints ->
        // A +90° label is read with the Activity's left edge at the viewer's bottom.
        // At -90° the opposite edge is the bottom. Reserve the same strip in both dial states.
        val bottomIsLeft = landscapeAngle != null &&
            kotlin.math.sin(Math.toRadians(landscapeAngle.toDouble())) > 0
        val guide = landscapeAngle?.let { angle ->
            subcompose("guide") {
                DevelopCompareGuide(Modifier.captureRotatedContent(angle, true))
            }.single().measure(Constraints(maxWidth = constraints.maxWidth / 4, maxHeight = constraints.maxHeight))
        }
        val guideWidth = guide?.width ?: 0
        val page = subcompose("page") {
            BoxWithConstraints(Modifier.fillMaxSize(), content = content)
        }.single().measure(constraints.offset(horizontal = -guideWidth))
        layout(guideWidth + page.width, page.height) {
            page.place(if (bottomIsLeft) guideWidth else 0, 0)
            if (showGuide && guide != null) {
                guide.place(if (bottomIsLeft) 0 else page.width, (page.height - guide.height) / 2)
            }
        }
    }
}

internal fun developInlineSwitchWidthPx(rowWidthPx: Int, sidePaddingPx: Int, centerWidthPx: Int, preferredWidthPx: Int): Int =
    ((rowWidthPx - sidePaddingPx * 2 - centerWidthPx) / 2).coerceIn(0, preferredWidthPx)

internal fun developSwitchNeedsTwoRows(widestLabelPx: Int, switchWidthPx: Int, minChoiceWidthPx: Int): Boolean =
    maxOf(widestLabelPx, minChoiceWidthPx) > switchWidthPx / 2

internal fun developShowsFaceWarning(mode: PhotoRollPreviewMode) = mode != PhotoRollPreviewMode.STAGE_CLEAR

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

@Composable internal fun PhotoRollDevelopView(name: String, mode: PhotoRollPreviewMode, state: DevelopStrengthEditor,
    readState: () -> DevelopStrengthEditor, phase: PhotoRollPhase, stage: PhotoRollRenderStage?, message: String?,
    preview: Bitmap?, comparison: Bitmap?, comparisonLabel: String?, foreground: Boolean,
    savePhase: PhotoRollSavePhase?, savePending: Boolean, saveEnabled: Boolean, beginEnabled: Boolean,
    save: () -> Unit, begin: () -> Unit, back: () -> Unit, retry: () -> Unit,
    change: (PhotoEditInputToken, PhotoEditParameter, Double) -> Unit, reset: (PhotoEditInputToken) -> Unit,
    apply: (PhotoEditInputToken) -> Unit, cancel: (PhotoEditInputToken) -> Unit, close: (PhotoEditInputToken) -> Unit,
    modifier: Modifier = Modifier, statusOverlay: @Composable () -> Unit = {}, fillImageWidth: Boolean = false, viewportModifier: Modifier = Modifier,
    gpuSession: GpuPhotoRollSession? = null, gpuReady: Boolean = false,
    gpuPresentedValues: PhotoEditValues? = state.displayedValues,
    initialGuide: InitialPreviewFrame? = null,
    gpuFailure: dev.cinematic.p0.gpu.GpuFailureHandling? = null,
    productMessages: ScreenMessages? = null, productFailureFallback: UiMessage? = null, productSave: DevelopSavePresentation? = null,
    onProductAction: (MessageAction) -> Unit = {}, memoryProblem: dev.cinematic.p0.UiMessage? = null, info: @Composable () -> Unit) {
    val angle = LocalCaptureAngle.current
    val horizontal = LocalCaptureHorizontal.current
    val rotatedContent = Modifier.captureRotatedContent(angle, horizontal)
    var information by remember { mutableStateOf(false) }
    var parameter by remember { mutableStateOf(PhotoEditParameter.STRENGTH) }
    var comparing by remember(preview, comparison, foreground, gpuSession) { mutableStateOf(false) }
    val session = state.session
    val adjustments = mode == PhotoRollPreviewMode.MANUAL_DEVELOP
    val compareEnabled = foreground && phase == PhotoRollPhase.DISPLAYED &&
        (gpuReady || (preview != null && comparison != null && comparisonLabel != null))
    val requested = session?.draft ?: state.requestedValues
    val unapplied = state.displayedValues != requested
    // A deliberately paused/failed preview is not an update in progress.
    val captionUpdating = gpuSession != null && phase != PhotoRollPhase.BLOCKED &&
        phase != PhotoRollPhase.PAUSED && gpuPresentedValues != requested
    val saveLabel = productSave?.label ?: developSaveLabel(mode, savePhase, savePending, session != null)
    val saveTone = productSave?.tone ?: when {
        savePending || savePhase == PhotoRollSavePhase.SAVING -> CaptureChromeTone.WARNING
        savePhase == PhotoRollSavePhase.PUBLISHED -> CaptureChromeTone.ACCEPTED
        savePhase in setOf(PhotoRollSavePhase.UNCONFIRMED, PhotoRollSavePhase.GPU_FAILED, PhotoRollSavePhase.CANCELLED, PhotoRollSavePhase.HOLD) -> CaptureChromeTone.FAILURE
        saveEnabled -> CaptureChromeTone.READY
        else -> CaptureChromeTone.DISABLED
    }
    val saveColor = captureChromeColor(saveTone)
    DevelopPage(modifier, angle.takeIf { horizontal }, showGuide = session != null) {
        val fontScale = LocalDensity.current.fontScale
        // Inline notes and enlarged dials use scrollable space beyond the fixed image viewport.
        val viewportHeight = maxHeight - DevelopLandscapeHeaderHeight -
            ExposureLineSpec.Height - DevelopLandscapeSaveWidth
        val compact = captureNeedsFullScroll(maxWidth.value, maxHeight.value, fontScale, 560f) ||
            (horizontal && (viewportHeight < DevelopImageHeightWithDial || fontScale > 1f ||
                productMessages?.inline?.isNotEmpty() == true))
        val imageHeight = if (horizontal && !compact) DevelopImageHeightWithDial else DevelopImageReservedHeight
        val panelBelowViewport = compact && horizontal
        val editorPanel: @Composable () -> Unit = {
            if (session != null) key(parameter) {
                val dial: @Composable () -> Unit = {
                    Box(Modifier.fillMaxWidth()
                        .then(if (panelBelowViewport) Modifier.heightIn(max = DevelopCompactViewportHeight) else Modifier)
                        .pointerInput(Unit) { detectTapGestures(onTap = {}) }
                        .semantics { contentDescription = "現像調整パネル" }) {
                        DevelopStrengthEditorPane(state, readState, parameter, foreground, phase, change, reset, apply, close)
                    }
                }
                if (horizontal) dial() else DevelopCompareGuideAndPanel(dial)
            }
        }
        val problemInEmptyViewport = productMessages?.center?.slot == MessageSlot.PROBLEM &&
            gpuSession == null && preview == null
        Column(
            Modifier.fillMaxSize().then(if (compact) Modifier.verticalScroll(rememberScrollState()) else Modifier),
        ) {
            Row(Modifier.fillMaxWidth().heightIn(min = 44.dp)
                .then(if (horizontal) Modifier.heightIn(max = DevelopLandscapeHeaderHeight) else Modifier),
                verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = back, shape = RectangleShape, modifier = Modifier.semantics { contentDescription = "一覧へ戻る" }) { Text("‹", rotatedContent, style = CaptureDesign.Label) }
                Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                    val modeLabel = if (productMessages != null) "DNG 現像" else when (mode) { PhotoRollPreviewMode.STAGE_CLEAR -> "DNG 現像"
                        PhotoRollPreviewMode.MANUAL_DEVELOP -> "DNG 試験現像" }
                    StatusChip(CaptureStatusChip("mode", modeLabel, mode = true, tone = CaptureChromeTone.NORMAL),
                        rotation = angle, horizontal = horizontal, style = StatusChipStyle.EDITOR_BADGE)
                    StatusChip(CaptureStatusChip("save", saveLabel, tone = saveTone),
                        rotation = angle, horizontal = horizontal,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = StatusChipStyle.EDITOR_BADGE)
                    if (!horizontal) Text(name, Modifier.weight(1f, fill = false).padding(8.dp),
                        style = CaptureDesign.Label, color = CaptureDesign.Text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (developShowsFaceWarning(mode)) StatusChip(CaptureStatusChip("face-warning", "顔保護なし", tone = CaptureChromeTone.NORMAL),
                        rotation = angle, horizontal = horizontal, style = StatusChipStyle.EDITOR_LABEL)
                }
                if (productMessages != null) CaptureTextAction(
                    MessageControl(MessageAction.OPEN_INFO, "ⓘ", description = "原本と現像について"),
                    { information = !information }, modifier = rotatedContent)
                else TextButton(onClick = { information = !information }, shape = RectangleShape,
                    modifier = Modifier.semantics { contentDescription = "原本情報と試験品質の注意" }) { Text("ⓘ", rotatedContent, style = CaptureDesign.Label) }
            }
            Box((if (compact) Modifier.fillMaxWidth().height(DevelopCompactViewportHeight) else Modifier.fillMaxWidth().weight(1f))
                .then(viewportModifier).semantics { contentDescription = "現像画像の表示領域" }, contentAlignment = Alignment.Center) {
                val updating = phase in setOf(PhotoRollPhase.CHECKING, PhotoRollPhase.RENDERING, PhotoRollPhase.PAUSED)
                if (gpuSession != null) GpuPhotoRollImage(gpuSession, requested, comparing && compareEnabled,
                    compareEnabled, { comparing = it }, Modifier.fillMaxSize(), updating = captionUpdating,
                    initialGuide = initialGuide, header = if (horizontal || productMessages != null) { before ->
                        val caption = initialGuide?.let { initialGuideCaption(it) }
                            ?: developCaption(before, captionUpdating)
                        val banner = productMessages?.banner
                        if (horizontal) {
                            DevelopImageHeader(caption, imageHeight, banner?.let {
                                { CaptureBanner(it, onProductAction, failureFallback = productFailureFallback) }
                            })
                        } else {
                            Column(Modifier.fillMaxWidth()) {
                                DevelopCaption(caption, Modifier.fillMaxWidth())
                                banner?.let { CaptureBanner(it, onProductAction, failureFallback = productFailureFallback) }
                            }
                        }
                    } else null)
                else if (preview != null && phase != PhotoRollPhase.BLOCKED) PhotoRollComparisonImage(preview,
                    comparison.takeIf { compareEnabled }, foreground, "現像結果（表示用）", comparisonLabel,
                    Modifier.fillMaxSize(), comparing && compareEnabled, { comparing = it }, unapplied || updating,
                    fillImageWidth = fillImageWidth, stableCaption = true)
                else if (productMessages == null && phase != PhotoRollPhase.BLOCKED) Text(if (updating) "画像を準備中…" else "原本の確認待ち", color = CaptureDesign.Muted)
                if (productMessages != null) {
                    if (gpuSession == null) Column(Modifier.align(Alignment.TopCenter).fillMaxWidth()
                        .then(if (compact && problemInEmptyViewport) Modifier.fillMaxHeight() else Modifier)) {
                        DevelopCaption(developCaption(false, captionUpdating), Modifier.fillMaxWidth())
                        productMessages.banner?.let { CaptureBanner(it, onProductAction, failureFallback = productFailureFallback) }
                        if (compact && problemInEmptyViewport) Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                            productMessages.center?.let { CaptureProblem(it, onProductAction,
                                Modifier.verticalScroll(rememberScrollState()), failureFallback = productFailureFallback) }
                        }
                    }
                    if (!compact) productMessages.center?.let {
                        if (it.slot == MessageSlot.PROBLEM) CaptureProblem(it, onProductAction, Modifier.align(Alignment.Center).verticalScroll(rememberScrollState()), failureFallback = productFailureFallback)
                        else CaptureCenter(it, onProductAction, Modifier.align(Alignment.Center))
                    }
                } else Column(Modifier.align(Alignment.TopCenter).fillMaxWidth().background(CaptureDesign.Ink.copy(alpha = .9f))) {
                    statusOverlay()
                }
                if ((session != null && !panelBelowViewport) || productMessages?.toast != null || productMessages == null) {
                    // Only the image determines the viewport size, including in compact mode.
                    Box(Modifier.matchParentSize(), contentAlignment = Alignment.BottomCenter) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            if (productMessages == null) Column(Modifier.fillMaxWidth().weight(1f, fill = false).verticalScroll(rememberScrollState()).background(CaptureDesign.Scrim)
                                .pointerInput(Unit) { detectTapGestures(onTap = {}) }) {
                                if (phase == PhotoRollPhase.BLOCKED && memoryProblem != null) {
                                    dev.cinematic.p0.CaptureProblem(memoryProblem, onAction = { action ->
                                        if (action == dev.cinematic.p0.MessageAction.RETRY) retry()
                                    })
                                } else if (phase == PhotoRollPhase.BLOCKED) {
                                    Text(gpuFailure?.let { "${it.title}\n${it.reason}" } ?: message ?: "現像を開始・完了できません", Modifier.padding(8.dp),
                                        color = CaptureDesign.Failed, style = CaptureDesign.Explanation)
                                    TextButton(onClick = retry, enabled = foreground, shape = RectangleShape) { Text(if (gpuFailure != null) "再試行" else "原本を確認して再試行") }
                                }
                                if (updating) Text(if (preview != null) "更新中 · 直前の表示です" else
                                    if (phase == PhotoRollPhase.CHECKING) "原本を確認中…" else stage?.label ?: "DNGを処理中…",
                                    Modifier.padding(8.dp).semantics { liveRegion = LiveRegionMode.Polite },
                                    color = CaptureDesign.Amber, style = CaptureDesign.Explanation)
                                if (message != null && phase != PhotoRollPhase.BLOCKED && !updating) TextButton(
                                    onClick = { information = true }, shape = RectangleShape) {
                                    Text(message, maxLines = 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                                        color = CaptureDesign.Muted, style = CaptureDesign.Explanation)
                                }
                                if (phase == PhotoRollPhase.PAUSED) TextButton(onClick = retry, enabled = foreground,
                                    shape = RectangleShape) { Text(if (gpuFailure != null) "再試行" else "原本を確認して再試行") }
                            }
                            productMessages?.toast?.let {
                                Box(Modifier.weight(1f, fill = false)) {
                                    CaptureToast(developToastPresentation(it, compact))
                                }
                            }
                            if (!panelBelowViewport) editorPanel()
                        }
                    }
                }
            }
            // The caption already budgets image height inside the compact viewport. Keep the
            // dial outside it so the scrollable page can grow without covering that image.
            if (panelBelowViewport) editorPanel()
            if (productMessages != null) {
                // With no image, the problem belongs in the empty 260dp viewport; its actions can scroll.
                if (compact && !problemInEmptyViewport) productMessages.center?.let {
                    if (it.slot == MessageSlot.PROBLEM) CaptureProblem(it, onProductAction, failureFallback = productFailureFallback)
                    else CaptureCenter(it, onProductAction)
                }
                productMessages.inline.forEach { CaptureInlineNote(it, onProductAction) }
            }
            val selectedParameter = parameter.takeIf { session != null }
            val items = PhotoEditParameter.entries.map { key ->
                val supported = key == PhotoEditParameter.STRENGTH || adjustments
                val value = requested[key]
                val displayed = state.displayedValues?.get(key)
                val dirty = supported && value != displayed
                val enabled = initialGuide == null && supported && foreground && (session != null || beginEnabled)
                val label = when (key) {
                    PhotoEditParameter.STRENGTH -> "強さ"
                    PhotoEditParameter.TEMPERATURE -> "色温度"
                    PhotoEditParameter.BRIGHTNESS -> "明るさ"
                }
                val valueLabel = if (supported && value != null) editValueLabel(key, value) else "—"
                val relative = key == PhotoEditParameter.TEMPERATURE && supported
                val tag = when {
                    initialGuide != null -> ""
                    !supported -> "未対応"
                    dirty -> "未反映"
                    relative -> "相対"
                    else -> ""
                }
                val spokenState = buildList {
                    add(valueLabel)
                    if (relative) add("相対")
                    if (initialGuide == null) {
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
                parameter = it
                if (session == null) begin()
            }, rotation = angle, horizontal = horizontal)

            val cancelButton: @Composable () -> Unit = {
                TextButton(onClick = { session?.let { cancel(it.inputToken) } }, enabled = foreground && session != null,
                    shape = RectangleShape) { Text("取消", rotatedContent, style = CaptureDesign.Label) }
            }
            val saveButton: @Composable () -> Unit = {
                Column(Modifier.semantics(mergeDescendants = true) { contentDescription = productSave?.description ?: when (savePhase) {
                    PhotoRollSavePhase.CANCELLED -> "取り消した保存を同じ設定で再試行"; PhotoRollSavePhase.GPU_FAILED -> "同じ GPU 保存を再試行"; PhotoRollSavePhase.PUBLISHED -> "保存したJPEGを照合して開く"; PhotoRollSavePhase.UNCONFIRMED -> "同じ保存を再照合"; else -> "JPEGを保存" }
                    stateDescription = saveLabel
                    if (!saveEnabled) disabled() }.clickable(enabled = saveEnabled, role = Role.Button, onClick = save)
                    .then(rotatedContent).width(ActionRailButtonWidth).heightIn(min = ActionRailButtonWidth), horizontalAlignment = Alignment.CenterHorizontally) {
                    Box(Modifier.size(67.dp), contentAlignment = Alignment.Center) {
                        Canvas(Modifier.fillMaxSize()) {
                            val dashed = savePending || savePhase == PhotoRollSavePhase.SAVING
                            drawCircle(saveColor, radius = size.minDimension / 2 - 2.dp.toPx(), style = Stroke(2.dp.toPx(), pathEffect =
                                if (dashed) PathEffect.dashPathEffect(floatArrayOf(6.dp.toPx(), 4.dp.toPx())) else null))
                            drawCircle(saveColor.copy(alpha = if (saveEnabled) .85f else .15f), radius = size.minDimension / 2 - 8.dp.toPx())
                        }
                        Text(productSave?.icon ?: when (savePhase) { PhotoRollSavePhase.PUBLISHED -> "↗"; PhotoRollSavePhase.GPU_FAILED, PhotoRollSavePhase.CANCELLED -> "↻"; else -> "↓" }, color = if (saveEnabled) CaptureDesign.Ink else saveColor, style = CaptureDesign.Value.copy(fontSize = 26.sp))
                    }
                    Text(productSave?.actionLabel ?: when {
                        savePending || savePhase == PhotoRollSavePhase.SAVING -> "保存中"
                        savePhase == PhotoRollSavePhase.PUBLISHED -> "開く"
                        savePhase in setOf(PhotoRollSavePhase.CANCELLED, PhotoRollSavePhase.GPU_FAILED) -> "再試行"
                        savePhase == PhotoRollSavePhase.UNCONFIRMED -> "確認"
                        else -> "保存"
                    }, style = CaptureDesign.Label, maxLines = 1, softWrap = false,
                        color = when {
                            productSave?.actionInProgress == true ||
                                (productSave == null && (savePending || savePhase == PhotoRollSavePhase.SAVING)) -> CaptureDesign.Amber
                            saveEnabled -> CaptureDesign.Text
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
                            onClick = { comparing = before })
                    },
                )
            }
            DevelopSaveRow(cancelButton, saveButton, displayCompareSwitch)
        }
    }
    if (information && productMessages != null) CaptureDialog(
        MessageDialog("原本と現像について", "原本は読み取り専用です。コピー・上書き・公開は行いません。",
            MessageControl(MessageAction.CLOSE, "閉じる")),
        onDismissRequest = { information = false }, onAction = { information = false },
        modifier = rotatedContent,
    ) {
        Text(name, style = CaptureDesign.Body, color = CaptureDesign.Text)
        Text("画像を長押ししている間だけ基準表示に切り替わります。", style = CaptureDesign.Body, color = CaptureDesign.Muted)
        if (adjustments) Text("色温度は相対調整です（K値ではありません）。", style = CaptureDesign.Explanation)
        info()
    }
    if (information && productMessages == null) AlertDialog(onDismissRequest = { information = false },
        containerColor = CaptureDesign.Ink, titleContentColor = CaptureDesign.Text, textContentColor = CaptureDesign.Muted,
        title = { Text("原本情報と試験品質の注意") },
        text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(name, style = CaptureDesign.Explanation)
            Text("原本は読み取り専用です。コピー・上書き・公開は行いません。", style = CaptureDesign.Explanation)
            message?.let { Text(it, style = CaptureDesign.Explanation) }
            if (adjustments) Text("色温度は相対調整です（K値ではありません）。", style = CaptureDesign.Explanation)
            info()
        } }, confirmButton = { TextButton(onClick = { information = false }) { Text("閉じる") } })

}

@Composable
internal fun DevelopSaveRow(
    cancelButton: @Composable () -> Unit,
    saveButton: @Composable () -> Unit,
    displayCompareSwitch: @Composable (Dp) -> Unit,
) {
    val horizontal = LocalCaptureHorizontal.current
    if (horizontal) {
        ActionRail(left = { cancelButton() }, center = { saveButton() },
            right = { displayCompareSwitch(CaptureTextSwitchSpec.Target * 2) },
            centerWidth = DevelopLandscapeSaveWidth, sidePadding = 0.dp)
        return
    }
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
