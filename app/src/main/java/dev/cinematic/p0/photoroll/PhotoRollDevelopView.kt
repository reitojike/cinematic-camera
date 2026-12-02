package dev.cinematic.p0.photoroll

import android.graphics.Bitmap
import dev.cinematic.p0.*
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.draw.alpha
import dev.cinematic.p0.captureChromeColor
import dev.cinematic.p0.CaptureChromeTone
import dev.cinematic.p0.CaptureStatusChip
import dev.cinematic.p0.StatusChip
import dev.cinematic.p0.StatusChipStyle
import dev.cinematic.p0.captureNeedsFullScroll
import dev.cinematic.p0.CaptureDesign
import dev.cinematic.p0.captureControlSurface
import dev.cinematic.p0.CaptureModeSwitchSurface
import dev.cinematic.p0.CaptureModeSwitchSurfacePadding
import dev.cinematic.p0.photoedit.*

private val DevelopSaveRowPadding = 12.dp
private val DevelopCancelWidth = 88.dp
private val DevelopSaveWidth = 76.dp
private val DevelopInlineSwitchWidth = 100.dp
private val DevelopSwitchButtonPadding = 2.dp
private const val DevelopDisplayLabel = "表示"
private const val DevelopCompareLabel = "比較"

internal fun developInlineSwitchWidthPx(
    rowWidthPx: Int,
    rowPaddingPx: Int,
    cancelWidthPx: Int,
    saveWidthPx: Int,
    preferredWidthPx: Int,
): Int = (rowWidthPx - rowPaddingPx * 2 - cancelWidthPx - saveWidthPx)
    .coerceIn(0, preferredWidthPx)

// border は描画のみで幅を消費しない。実際の丸めに合わせて px で計算し、
// Row の配分が 1px 異なる場合に備えて、狭い側の字面幅を使う。
internal fun developSwitchLabelWidthPx(switchWidthPx: Int, surfacePaddingPx: Int, buttonPaddingPx: Int): Int {
    val innerWidthPx = switchWidthPx - surfacePaddingPx * 2
    val buttonWidthPx = innerWidthPx / 2
    return buttonWidthPx - buttonPaddingPx * 2
}

internal fun developSwitchNeedsTwoRows(widestLabelPx: Int, availableLabelWidthPx: Int): Boolean =
    widestLabelPx > availableLabelWidthPx

internal fun developModeColor(mode: PhotoRollPreviewMode) =
    if (mode == PhotoRollPreviewMode.PRIVATE_TRIAL) CaptureDesign.Amber else CaptureDesign.Text

internal fun developShowsFaceWarning(mode: PhotoRollPreviewMode) = mode != PhotoRollPreviewMode.STAGE_CLEAR

internal fun developSaveLabel(mode: PhotoRollPreviewMode, phase: PhotoRollSavePhase?, pending: Boolean, editing: Boolean): String = when {
    mode == PhotoRollPreviewMode.PRIVATE_TRIAL -> "共有保存なし"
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
    var information by remember { mutableStateOf(false) }
    var parameter by remember { mutableStateOf(PhotoEditParameter.STRENGTH) }
    var comparing by remember(preview, comparison, foreground, gpuSession) { mutableStateOf(false) }
    val session = state.session
    val adjustments = mode == PhotoRollPreviewMode.MANUAL_TRIAL
    val compareEnabled = foreground && phase == PhotoRollPhase.DISPLAYED &&
        (gpuReady || (preview != null && comparison != null && comparisonLabel != null))
    val requested = session?.draft ?: state.requestedValues
    val unapplied = mode in setOf(PhotoRollPreviewMode.MANUAL_TRIAL, PhotoRollPreviewMode.STAGE_CLEAR,
        PhotoRollPreviewMode.PRIVATE_TRIAL) && state.displayedValues != requested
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
    BoxWithConstraints(modifier.fillMaxSize()) {
        // Expanded source details must not squeeze the editor or footer out of reach.
        val compact = captureNeedsFullScroll(maxWidth.value, maxHeight.value, LocalDensity.current.fontScale, 560f)
        val problemInEmptyViewport = productMessages?.center?.slot == MessageSlot.PROBLEM &&
            gpuSession == null && preview == null
        Column(Modifier.fillMaxSize().background(CaptureDesign.Ink).then(if (compact) Modifier.verticalScroll(rememberScrollState()) else Modifier)) {
            Row(Modifier.fillMaxWidth().heightIn(min = 44.dp), verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = back, shape = RectangleShape, modifier = Modifier.semantics { contentDescription = "一覧へ戻る" }) { Text("‹") }
                Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                    val modeLabel = if (productMessages != null) "DNG 現像" else when (mode) { PhotoRollPreviewMode.STAGE_CLEAR -> "DNG 現像"; PhotoRollPreviewMode.PRIVATE_TRIAL -> "試験 1024px"
                        PhotoRollPreviewMode.DNG_TRIAL -> "DNG 試験表示"; PhotoRollPreviewMode.STAGE_CLEAR_TRIAL -> "Stage Clear 試験"
                        else -> "DNG 試験現像" }
                    StatusChip(CaptureStatusChip("mode", modeLabel, mode = true,
                        tone = if (mode == PhotoRollPreviewMode.PRIVATE_TRIAL) CaptureChromeTone.WARNING else CaptureChromeTone.NORMAL),
                        style = StatusChipStyle.EDITOR_BADGE)
                    StatusChip(CaptureStatusChip("save", saveLabel, tone = saveTone),
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = StatusChipStyle.EDITOR_BADGE)
                    Text(name, Modifier.weight(1f, fill = false).padding(8.dp),
                        style = CaptureDesign.Label, color = CaptureDesign.Text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (developShowsFaceWarning(mode)) StatusChip(CaptureStatusChip("face-warning", "顔保護なし", tone = CaptureChromeTone.NORMAL),
                        style = StatusChipStyle.EDITOR_LABEL)
                }
                if (productMessages != null) CaptureTextAction(
                    MessageControl(MessageAction.OPEN_INFO, "ⓘ", description = "原本と現像について"),
                    { information = !information })
                else TextButton(onClick = { information = !information }, shape = RectangleShape,
                    modifier = Modifier.semantics { contentDescription = "原本情報と試験品質の注意" }) { Text("ⓘ") }
            }
            Box((if (compact) Modifier.fillMaxWidth().height(260.dp) else Modifier.fillMaxWidth().weight(1f))
                .then(viewportModifier).semantics { contentDescription = "現像画像の表示領域" }, contentAlignment = Alignment.Center) {
                val updating = phase in setOf(PhotoRollPhase.CHECKING, PhotoRollPhase.RENDERING, PhotoRollPhase.PAUSED)
                if (gpuSession != null) GpuPhotoRollImage(gpuSession, requested, comparing && compareEnabled,
                    compareEnabled, { comparing = it }, Modifier.fillMaxSize(), updating = captionUpdating, initialGuide = initialGuide, header = if (productMessages != null) { before ->
                        Column(Modifier.fillMaxWidth()) {
                            DevelopCaption(if (initialGuide != null) initialGuideCaption(initialGuide)
                                else developCaption(before, captionUpdating), Modifier.fillMaxWidth())
                            productMessages.banner?.let { CaptureBanner(it, onProductAction, failureFallback = productFailureFallback) }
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
                if (productMessages == null) Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth().verticalScroll(rememberScrollState()).background(CaptureDesign.Scrim)
                    .pointerInput(Unit) { detectTapGestures(onTap = {}) }) {
                    if (productMessages == null) {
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
                    if (session != null) key(parameter) {
                        Box(Modifier.fillMaxWidth().semantics { contentDescription = "現像調整パネル" }) {
                            DevelopStrengthEditorPane(state, readState, parameter, foreground, phase, change, reset, apply, close)
                        }
                    }
                }
                // This passive notice neither participates in viewport measurement nor intercepts
                // image gestures. Its lifetime and priority remain owned by the existing messages.
                productMessages?.toast?.let { toast ->
                    Box(Modifier.matchParentSize(), contentAlignment = Alignment.BottomCenter) {
                        CaptureToast(developToastPresentation(toast, compact))
                    }
                }
            }
            if (productMessages != null) {
                // With no image, the problem belongs in the empty 260dp viewport; its actions can scroll.
                if (compact && !problemInEmptyViewport) productMessages.center?.let {
                    if (it.slot == MessageSlot.PROBLEM) CaptureProblem(it, onProductAction, failureFallback = productFailureFallback)
                    else CaptureCenter(it, onProductAction)
                }
                productMessages.inline.forEach { CaptureInlineNote(it, onProductAction) }
                if (session != null) key(parameter) {
                    Box(Modifier.fillMaxWidth().semantics { contentDescription = "現像調整パネル" }) {
                        DevelopStrengthEditorPane(state, readState, parameter, foreground, phase, change, reset, apply, close)
                    }
                }
            }
            Row(Modifier.fillMaxWidth().heightIn(min = 72.dp)) {
                PhotoEditParameter.entries.forEach { key ->
                    val supported = mode in setOf(PhotoRollPreviewMode.MANUAL_TRIAL, PhotoRollPreviewMode.STAGE_CLEAR, PhotoRollPreviewMode.PRIVATE_TRIAL) && (key == PhotoEditParameter.STRENGTH || adjustments)
                    val value = when (key) { PhotoEditParameter.STRENGTH -> requested.strength; PhotoEditParameter.TEMPERATURE -> requested.temperature; PhotoEditParameter.BRIGHTNESS -> requested.brightness }
                    val displayed = state.displayedValues?.let { when (key) { PhotoEditParameter.STRENGTH -> it.strength; PhotoEditParameter.TEMPERATURE -> it.temperature; PhotoEditParameter.BRIGHTNESS -> it.brightness } }
                    val dirty = supported && value != displayed
                    val keyEnabled = initialGuide == null && supported && foreground && (session != null || beginEnabled)
                    TextButton(onClick = { parameter = key; if (session == null) begin() }, enabled = keyEnabled,
                        modifier = Modifier.weight(1f).heightIn(min = 72.dp).captureControlSurface(session != null && parameter == key)
                            .semantics { selected = session != null && parameter == key }, shape = RectangleShape, contentPadding = PaddingValues(4.dp),
                        colors = ButtonDefaults.textButtonColors(contentColor = CaptureDesign.Text, disabledContentColor = CaptureDesign.Disabled)) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(when (key) { PhotoEditParameter.STRENGTH -> "強さ"; PhotoEditParameter.TEMPERATURE -> "色温度"; PhotoEditParameter.BRIGHTNESS -> "明るさ" }, style = CaptureDesign.Label)
                            Text(if (supported && value != null) editValueLabel(key, value) else "—", style = CaptureDesign.Value, color = if (!keyEnabled) CaptureDesign.Disabled else if (dirty) CaptureDesign.Amber else CaptureDesign.Text)
                            Text(when { initialGuide != null -> " "; !supported -> "未対応"; dirty -> "指定 · 未反映"; key == PhotoEditParameter.TEMPERATURE -> "相対"; key == PhotoEditParameter.BRIGHTNESS -> "EV"; else -> "表示中" },
                                style = CaptureDesign.Label, color = if (!keyEnabled) CaptureDesign.Disabled else if (dirty) CaptureDesign.Amber else CaptureDesign.Muted)
                            Text(if (initialGuide == null && supported && dirty) displayed?.let { "表示中 ${editValueLabel(key, it)}" } ?: "表示中の値なし" else " ",
                                style = CaptureDesign.Label, color = if (keyEnabled) CaptureDesign.Muted else CaptureDesign.Disabled)
                        }
                    }
                }
                TextButton(onClick = { comparing = !comparing }, enabled = compareEnabled, modifier = Modifier.weight(1f).heightIn(min = 72.dp).captureControlSurface(selected = false), shape = RectangleShape) { Text("比較", style = CaptureDesign.Label) }
            }
            val cancelAndSave: @Composable () -> Unit = {
                TextButton(onClick = { session?.let { cancel(it.inputToken) } }, enabled = foreground && session != null,
                    modifier = Modifier.width(DevelopCancelWidth), shape = RectangleShape) { Text("取消") }
                Column(Modifier.width(DevelopSaveWidth).heightIn(min = 76.dp).semantics(mergeDescendants = true) { contentDescription = productSave?.description ?: when (savePhase) {
                    PhotoRollSavePhase.CANCELLED -> "取り消した保存を同じ設定で再試行"; PhotoRollSavePhase.GPU_FAILED -> "同じ GPU 保存を再試行"; PhotoRollSavePhase.PUBLISHED -> "保存したJPEGを照合して開く"; PhotoRollSavePhase.UNCONFIRMED -> "同じ保存を再照合"; else -> "JPEGを保存" }
                    stateDescription = saveLabel
                    if (!saveEnabled) disabled() }.clickable(enabled = saveEnabled, role = Role.Button, onClick = save), horizontalAlignment = Alignment.CenterHorizontally) {
                    Box(Modifier.size(67.dp), contentAlignment = Alignment.Center) {
                        Canvas(Modifier.fillMaxSize()) {
                            val dashed = savePending || savePhase == PhotoRollSavePhase.SAVING
                            drawCircle(saveColor, radius = size.minDimension / 2 - 2.dp.toPx(), style = Stroke(2.dp.toPx(), pathEffect =
                                if (dashed) PathEffect.dashPathEffect(floatArrayOf(6.dp.toPx(), 4.dp.toPx())) else null))
                            drawCircle(saveColor.copy(alpha = if (saveEnabled) .85f else .15f), radius = size.minDimension / 2 - 8.dp.toPx())
                        }
                        Text(productSave?.icon ?: when (savePhase) { PhotoRollSavePhase.PUBLISHED -> "↗"; PhotoRollSavePhase.GPU_FAILED, PhotoRollSavePhase.CANCELLED -> "↻"; else -> "↓" }, color = if (saveEnabled) CaptureDesign.Ink else saveColor, fontSize = 26.sp)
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
                CaptureModeSwitchSurface(comparing, Modifier.alpha(if (compareEnabled) 1f else .4f), switchWidth = switchWidth) {
                    listOf(false, true).forEach { before -> TextButton(onClick = { comparing = before }, enabled = compareEnabled,
                        modifier = Modifier.weight(1f).fillMaxHeight().semantics { selected = comparing == before },
                        shape = RectangleShape, contentPadding = PaddingValues(DevelopSwitchButtonPadding)) {
                        Text(if (before) DevelopCompareLabel else DevelopDisplayLabel, style = CaptureDesign.Label,
                            color = if (!compareEnabled) CaptureDesign.Disabled else if (comparing == before) CaptureDesign.Ink else CaptureDesign.Muted)
                    } }
                }
            }
            DevelopSaveRow(cancelAndSave, displayCompareSwitch)
        }
    }
    if (information && productMessages != null) CaptureDialog(
        MessageDialog("原本と現像について", "原本は読み取り専用です。コピー・上書き・公開は行いません。",
            MessageControl(MessageAction.CLOSE, "閉じる")),
        onDismissRequest = { information = false }, onAction = { information = false },
    ) {
        Text(name, style = CaptureDesign.Body, color = CaptureDesign.Text)
        Text("画像を長押ししている間だけ基準表示に切り替わります。", style = CaptureDesign.Body, color = CaptureDesign.Muted)
        info()
    }
    if (information && productMessages == null) AlertDialog(onDismissRequest = { information = false },
        containerColor = CaptureDesign.Ink, titleContentColor = CaptureDesign.Text, textContentColor = CaptureDesign.Muted,
        title = { Text("原本情報と試験品質の注意") },
        text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(name, style = CaptureDesign.Explanation)
            Text("原本は読み取り専用です。コピー・上書き・公開は行いません。", style = CaptureDesign.Explanation)
            message?.let { Text(it, style = CaptureDesign.Explanation) }
            info()
        } }, confirmButton = { TextButton(onClick = { information = false }) { Text("閉じる") } })

}

@Composable
internal fun DevelopSaveRow(
    cancelAndSave: @Composable () -> Unit,
    displayCompareSwitch: @Composable (Dp) -> Unit,
) {
    val textMeasurer = rememberTextMeasurer()
    val widestSwitchLabelPx = listOf(DevelopDisplayLabel, DevelopCompareLabel).maxOf { label ->
        textMeasurer.measure(label, style = CaptureDesign.Label, maxLines = 1, softWrap = false).size.width
    }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val density = LocalDensity.current
        val inlineSwitchWidthPx = with(density) {
            developInlineSwitchWidthPx(
                constraints.maxWidth,
                DevelopSaveRowPadding.roundToPx(),
                DevelopCancelWidth.roundToPx(),
                DevelopSaveWidth.roundToPx(),
                DevelopInlineSwitchWidth.roundToPx(),
            )
        }
        val availableSwitchLabelWidthPx = with(density) {
            developSwitchLabelWidthPx(
                inlineSwitchWidthPx,
                CaptureModeSwitchSurfacePadding.roundToPx(),
                DevelopSwitchButtonPadding.roundToPx(),
            )
        }
        if (developSwitchNeedsTwoRows(widestSwitchLabelPx, availableSwitchLabelWidthPx)) {
            Column(Modifier.fillMaxWidth().padding(horizontal = DevelopSaveRowPadding)) {
                Row(Modifier.fillMaxWidth().heightIn(min = 96.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween) {
                    cancelAndSave()
                }
                BoxWithConstraints(Modifier.fillMaxWidth()) {
                    displayCompareSwitch(maxWidth)
                }
            }
        } else {
            Row(Modifier.fillMaxWidth().heightIn(min = 96.dp).padding(horizontal = DevelopSaveRowPadding),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                cancelAndSave()
                displayCompareSwitch(with(density) { inlineSwitchWidthPx.toDp() })
            }
        }
    }
}
