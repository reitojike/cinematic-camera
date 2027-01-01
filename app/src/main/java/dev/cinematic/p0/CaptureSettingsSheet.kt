package dev.cinematic.p0

import android.text.format.Formatter
import androidx.camera.core.ImageCapture
import androidx.compose.ui.platform.LocalContext
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

private data class SettingsChange(val epoch: Int, val section: String, val target: String, val before: String, val targetKey: String)


private object SettingsLayout {
    val RowHeight = 48.dp
    val CloseSize = 44.dp
    val ChoicePadding = 4.dp
    val Inset = 16.dp
    val Gap = 8.dp
    val UnderlineWidth = 24.dp
    val UnderlineHeight = 2.dp
    val Dash = 4.dp
    val DashGap = 3.dp
}

private data class SettingsOption(
    val label: String,
    val selected: Boolean,
    val enabled: Boolean,
    val unsupportedReason: String? = null,
    val pending: Boolean = false,
    val description: String = label,
    val action: () -> Unit,
) {
    val unsupported: Boolean get() = unsupportedReason != null
}

internal fun SemanticsPropertyReceiver.describeSettingNote(text: String) {
    contentDescription = text
}

internal fun formatUnsupportedReason(unsupported: Boolean): String? =
    if (unsupported) "非対応（CameraX能力）" else null

internal fun lockUnsupportedReason(supported: Boolean?): String? =
    if (supported == true) null else "非対応、または能力未取得"

@Composable private fun SettingNote(text: String) {
    Text(
        text,
        modifier = Modifier.clearAndSetSemantics { describeSettingNote(text) },
        color = CaptureDesign.Muted,
        style = CaptureDesign.Explanation,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

@Composable private fun SettingGroup(label: String, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth().padding(vertical = SettingsLayout.Gap)) {
        Text(label, color = CaptureDesign.Dim, style = CaptureDesign.SettingsHeading)
        content()
    }
}

@Composable private fun SettingRow(
    label: String,
    options: List<SettingsOption>,
    note: String? = null,
    detail: String? = null,
) {
    BoxWithConstraints(Modifier.fillMaxWidth().semantics {
        detail?.let { stateDescription = it }
    }) {
        val measurer = rememberTextMeasurer()
        val density = LocalDensity.current
        val labelWidth = measurer.measure(label, CaptureDesign.SettingsText).size.width
        val gap = with(density) { SettingsLayout.Gap.roundToPx() }
        val choicePadding = with(density) { SettingsLayout.ChoicePadding.roundToPx() }
        val minimum = with(density) { SettingsLayout.RowHeight.roundToPx() }
        val optionsWidth = options.sumOf {
            val width = maxOf(
                measurer.measure(it.label, CaptureDesign.SettingsSelected).size.width,
                measurer.measure(it.label, CaptureDesign.SettingsText).size.width,
            )
            maxOf(minimum, width + choicePadding * 2)
        }
        val vertical = labelWidth + gap + optionsWidth > constraints.maxWidth
        if (vertical) {
            Column {
                SettingLabel(label, Modifier.heightIn(min = SettingsLayout.RowHeight))
                options.forEach { SettingChoice(it, label, vertical = true) }
                note?.let { SettingNote(it) }
            }
        } else {
            Column {
                Row(Modifier.fillMaxWidth().heightIn(min = SettingsLayout.RowHeight),
                    verticalAlignment = Alignment.CenterVertically) {
                    SettingLabel(label, Modifier.weight(1f).padding(end = SettingsLayout.Gap))
                    options.forEach { SettingChoice(it, label, vertical = false) }
                }
                note?.let { SettingNote(it) }
            }
        }
    }
}

@Composable private fun SettingLabel(label: String, modifier: Modifier = Modifier, color: Color = CaptureDesign.Text) {
    Box(modifier, contentAlignment = Alignment.CenterStart) {
        Text(label, color = color, style = CaptureDesign.SettingsText)
    }
}

@Composable private fun SettingChoice(option: SettingsOption, item: String, vertical: Boolean) {
    val foreground = when {
        option.unsupported -> CaptureDesign.Disabled
        option.pending -> CaptureDesign.Amber
        option.selected -> CaptureDesign.Text
        else -> CaptureDesign.Dim
    }
    Row(
        (if (vertical) Modifier.fillMaxWidth() else Modifier)
            .sizeIn(minWidth = SettingsLayout.RowHeight, minHeight = SettingsLayout.RowHeight)
            .clickable(enabled = option.enabled, role = Role.Button, onClick = option.action)
            .semantics {
                selected = option.selected
                contentDescription = if (option.description == option.label) "$item、${option.label}" else option.description
                when {
                    option.unsupportedReason != null -> stateDescription = option.unsupportedReason
                    option.pending -> stateDescription = "適用中"
                    option.selected -> stateDescription = "現在"
                }
            }
            .padding(horizontal = SettingsLayout.ChoicePadding),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        Column(if (vertical) Modifier.weight(1f) else Modifier,
            horizontalAlignment = if (vertical) Alignment.Start else Alignment.CenterHorizontally) {
            Text(option.label, color = foreground, style = if (option.selected) CaptureDesign.SettingsSelected else CaptureDesign.SettingsText,
                textDecoration = if (option.unsupported) TextDecoration.LineThrough else TextDecoration.None)
            if (option.pending || option.selected) {
                Canvas(Modifier.size(SettingsLayout.UnderlineWidth, SettingsLayout.UnderlineHeight)) {
                    drawLine(foreground,
                        Offset(0f, center.y), Offset(size.width, center.y), strokeWidth = size.height,
                        pathEffect = if (option.pending) PathEffect.dashPathEffect(
                            floatArrayOf(SettingsLayout.Dash.toPx(), SettingsLayout.DashGap.toPx())) else null)
                }
            }
        }
        if (vertical && (option.pending || option.selected)) {
            Text(if (option.pending) "適用中" else "現在", Modifier.padding(start = SettingsLayout.Gap),
                color = foreground, style = CaptureDesign.SettingsHeading)
        }
    }
}

@Composable private fun ToggleSetting(
    label: String, value: Boolean, enabled: Boolean, unsupportedReason: String? = null,
    note: String? = null, detail: String? = null, change: (Boolean) -> Unit,
) {
    SettingRow(label, listOf(false, true).map { desired ->
        SettingsOption(if (desired) "オン" else "オフ", value == desired, enabled, unsupportedReason) {
            if (value != desired) change(desired)
        }
    }, note, detail)
}

@Composable private fun SettingsAction(
    label: String, enabled: Boolean, color: Color = CaptureDesign.Text,
    description: String = label, chevron: Boolean = false, action: () -> Unit,
) {
    Row(Modifier.fillMaxWidth().heightIn(min = SettingsLayout.RowHeight)
        .clickable(enabled = enabled, role = Role.Button, onClick = action)
        .semantics { contentDescription = description }, verticalAlignment = Alignment.CenterVertically) {
        SettingLabel(label, Modifier.weight(1f), color = if (enabled) color else CaptureDesign.Disabled)
        if (chevron) Text("›", color = CaptureDesign.Dim, style = CaptureDesign.SettingsText)
    }
}

internal fun cameraSettingNames(reports: List<CameraReport>): Map<String, String> {
    val rear = reports.filter { it.facing == CameraFacing.BACK }
    val sortedRear = rear.sortedByDescending { it.diagonalAngleRadians }
    // A missing angle can change either of the first two ranks.
    val anglesKnown = sortedRear.all { it.diagonalAngleRadians != null }
    val first = sortedRear.getOrNull(0)
    val second = sortedRear.getOrNull(1)
    val third = sortedRear.getOrNull(2)
    val firstIsUnique = anglesKnown && first?.diagonalAngleRadians != second?.diagonalAngleRadians
    val secondIsUnique = firstIsUnique && second?.diagonalAngleRadians != third?.diagonalAngleRadians
    return reports.associate { report ->
        val label = when (report.facing) {
            CameraFacing.BACK -> when {
                rear.size == 1 -> "背面"
                firstIsUnique && report == first -> "超広角"
                secondIsUnique && report == second -> "広角"
                else -> "背面 ${rear.indexOf(report) + 1}"
            }
            CameraFacing.FRONT -> "前面"
            CameraFacing.EXTERNAL -> "外部"
            CameraFacing.UNKNOWN -> "ID ${report.id}"
        }
        report.id to label
    }
}

private fun settingsFormatName(format: Int): String =
    if (format == ImageCapture.OUTPUT_FORMAT_RAW_JPEG) "RAW+J" else CameraProbe.formatName(format)

internal fun videoSettingsNote(hasDiagnostics: Boolean): String =
    if (hasDiagnostics) "実際の解像度とフレームレートは診断で確認できます。"
    else "実際の解像度とフレームレートは保存した動画ファイルで確認できます。"

@Composable internal fun CaptureSettingsSheet(probe: CameraProbe, enabled: Boolean, close: () -> Unit,
    diagnostics: (() -> Unit)?, export: () -> Unit, reportPending: Boolean, reset: () -> Unit) {
    var managing by rememberSaveable { mutableStateOf(false) }
    if (managing) {
        DngExportScreen(probe.dngExports) { managing = false }
        return
    }
    val editable = enabled && probe.stillExposure?.ownsCapture != true
    var change by remember { mutableStateOf<SettingsChange?>(null) }
    // Only an operation started by this sheet can supply a before/after explanation.
    val pending = change?.takeIf { it.epoch == probe.currentEpoch && probe.busy }
    LaunchedEffect(probe.currentEpoch, probe.busy) {
        if (change?.epoch != probe.currentEpoch || !probe.busy) change = null
    }
    fun reconnect(section: String, before: String, target: String, targetKey: String = target, action: () -> Unit) {
        val oldEpoch = probe.currentEpoch
        action()
        change = if (probe.currentEpoch != oldEpoch && probe.busy)
            SettingsChange(probe.currentEpoch, section, target, before, targetKey) else null
    }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val compact = captureNeedsFullScroll(maxWidth.value, maxHeight.value, 1f, 320f, minWidthDp = 0f)
        Column(if (compact) Modifier.fillMaxSize().verticalScroll(rememberScrollState()) else Modifier.fillMaxSize()) {
            Row(Modifier.fillMaxWidth().heightIn(min = SettingsLayout.RowHeight).padding(start = SettingsLayout.Inset), verticalAlignment = Alignment.CenterVertically) {
                Text("撮影設定", Modifier.weight(1f).semantics {
                    val camera = "${probe.mode} ID ${probe.selectedId ?: "—"}"
                    stateDescription = if (probe.mode == CaptureMode.STILL) "$camera。原画角 4:3 を保持。" else camera
                }, color = CaptureDesign.Text, style = CaptureDesign.Title)
                CaptureTextAction(MessageControl(MessageAction.CLOSE, "×", description = "閉じる"),
                    onAction = { close() }, modifier = Modifier.size(SettingsLayout.CloseSize))
            }
            HorizontalDivider(color = CaptureDesign.Line)
            if (!editable && pending == null) captureSettingsMessages(busy = true).inline.firstOrNull()?.let {
                CaptureInlineNote(it, onAction = {}, modifier = Modifier.fillMaxWidth())
            }
            Column((if (compact) Modifier else Modifier.weight(1f).verticalScroll(rememberScrollState()))
                .padding(horizontal = SettingsLayout.Inset)
                .alpha(if (!editable && pending == null) .45f else 1f)) {
                SettingGroup("記録") {
                    if (probe.mode == CaptureMode.STILL) {
                        val formats = listOf(ImageCapture.OUTPUT_FORMAT_JPEG, ImageCapture.OUTPUT_FORMAT_RAW,
                            ImageCapture.OUTPUT_FORMAT_RAW_JPEG)
                        SettingRow("保存形式", formats.map { format ->
                            val label = settingsFormatName(format)
                            SettingsOption(label, probe.format == format, editable && format in probe.formats,
                                unsupportedReason = formatUnsupportedReason(format !in probe.formats && pending == null),
                                pending = pending?.section == "保存形式" && pending.target == label) {
                                reconnect("保存形式", settingsFormatName(probe.format), label) { probe.selectFormat(format) }
                            }
                        }, "RAW は DNG で保存します。",
                            detail = "再接続。RAW は DNG。カメラロールから試験現像できます。")
                        SettingRow("解像度", listOf(false, true).map { high ->
                            val label = if (high) "高画素" else "標準"
                            SettingsOption(label, probe.highResolution == high, editable,
                                pending = pending?.section == "解像度" && pending.target == label) {
                                reconnect("解像度", if (probe.highResolution) "高画素" else "標準", label) { probe.chooseHighResolution(high) }
                            }
                        }, detail = "再接続。API対応の高解像度を優先。公称画素数は保証しません。")
                    } else {
                        SettingRow("動画", probe.videoChoices.map { option ->
                            SettingsOption(option.label, probe.bound && probe.activeVideoChoice?.key == option.key, editable,
                                pending = pending?.section == "動画" && pending.target == option.label) {
                                reconnect("動画", probe.activeVideoChoice?.label ?: "未接続", option.label) { probe.selectVideo(option.key) }
                            }
                        }, videoSettingsNote(diagnostics != null),
                            detail = if (probe.videoChoices.isEmpty()) "対応組合せは未取得です"
                            else "再接続。選択した組合せと接続結果は実ファイルの解像度・fpsとは別です。")
                    }
                    val cameraNames = cameraSettingNames(probe.reports)
                    SettingRow("カメラ", probe.reports.map { report ->
                        val label = cameraNames.getValue(report.id)
                        SettingsOption(label, report.id == probe.selectedId, editable,
                            pending = pending?.section == "カメラ" && pending.targetKey == report.id,
                            description = if (report.facing == CameraFacing.UNKNOWN) label else "$label、ID ${report.id}") {
                            reconnect("カメラ", cameraNames[probe.selectedId] ?: "未接続", label, targetKey = report.id) { probe.selectCamera(report.id) }
                        }
                    }, detail = if (diagnostics != null)
                        "再接続。能力は診断で確認できます。選択と接続成功は別の状態です。"
                    else "再接続。カメラの能力は保存した検証レポートで確認できます。選択と接続成功は別の状態です。")
                    SettingNote("ここまでの項目は、変更するとカメラを再接続します。")
                    if (probe.mode == CaptureMode.CINE) {
                        ToggleSetting("音声", probe.audioWanted, editable,
                            note = "録画の開始時にマイクの許可を求めます。", change = probe::setAudio)
                    }
                }
                SettingGroup("露出の補助") {
                    val modes = probe.selectedReport?.overrides?.antiBandingModes.orEmpty()
                    SettingRow("照明対策", listOf<Int?>(null, 0, 1, 2, 3).map { value ->
                        val supported = value == null || value in modes
                        val label = when (value) { null -> "既定"; 0 -> "オフ"; 1 -> "50"; 2 -> "60"; else -> "自動" }
                        SettingsOption(label, probe.overrides.antiBanding == value, editable && probe.controlReady && supported,
                            unsupportedReason = if (supported) null else "非対応") { probe.selectAntiBanding(value) }
                    }, "露出が AUTO のときだけ効きます。", detail = "即時。LED除去保証なし。")

                    val locks = probe.selectedReport?.locks
                    val awb = probe.overrides.whiteBalance == null || probe.overrides.whiteBalance == 1
                    ToggleSetting("AE ロック", probe.autoLocks.exposure,
                        editable && probe.controlReady && !probe.manualExposure && locks?.exposure == true,
                        unsupportedReason = lockUnsupportedReason(locks?.exposure),
                        note = if (probe.manualExposure) "AE ロックは露出が AUTO のときだけ使えます。" else null,
                        detail = "即時。この接続のみ。") { probe.toggleExposureLock() }
                    ToggleSetting("WB ロック", probe.autoLocks.whiteBalance,
                        editable && probe.controlReady && awb && locks?.whiteBalance == true,
                        unsupportedReason = lockUnsupportedReason(locks?.whiteBalance),
                        note = if (awb) "ロックはこの接続のあいだだけ有効です。" else "WB ロックは WB が AWB のときだけ使えます。",
                        detail = if (diagnostics != null) "即時。この接続のみ。受付と実測は診断で区別します。"
                        else "即時。この接続のみ。ロック要求の受付と実測結果は別の状態です。") { probe.toggleWhiteBalanceLock() }
                }
                SettingGroup("構図の補助") {
                    ToggleSetting("3×3 グリッド", probe.compositionGrid, editable,
                        note = "保存画像には写りません。", detail = "即時。再接続しません。",
                        change = probe::chooseCompositionGrid)
                }
                if (probe.mode == CaptureMode.STILL) {
                    SettingGroup("撮影操作") {
                        ToggleSetting("音量キーで撮影", probe.volumeShutter, editable,
                            detail = "STILL で音量の上・下どちらでも1枚撮影します。", change = probe::chooseVolumeShutter)
                    }
                    SettingGroup("フォーカスの補助") {
                        ToggleSetting("顔フォーカス", probe.faceFocus, editable,
                            detail = "即時。再接続しません。", change = probe::chooseFaceFocus)
                    }
                }
                probe.incompleteRawStorage?.let { storage ->
                    val summary by storage.collectAsState()
                    val context = LocalContext.current
                    SettingGroup("端末内") {
                        val total = summary?.let { "${it.count}件・${Formatter.formatFileSize(context, it.bytes)}" }
                            ?: "集計結果を取得できていません"
                        Row(Modifier.fillMaxWidth().heightIn(min = SettingsLayout.RowHeight).clickable(role = Role.Button) { managing = true }.semantics(mergeDescendants = true) {
                            stateDescription = "集計対象の容量。進行中・未分類の撮影を含みます。"
                        }, verticalAlignment = Alignment.CenterVertically) {
                            SettingLabel("引き渡し未完了の撮影", Modifier.weight(1f).padding(end = SettingsLayout.Gap))
                            Text("$total ›", Modifier.weight(1f, fill = false), color = CaptureDesign.Text,
                                style = CaptureDesign.SettingsText, textAlign = TextAlign.End)
                        }
                        summary?.takeIf { it.unrecoverableCount > 0 }?.let {
                            SettingNote("うち復旧できない撮影 ${it.unrecoverableCount}件・${Formatter.formatFileSize(context, it.unrecoverableBytes)}。" +
                                "端末内に保持し、自動では削除しません")
                        }
                    }
                }
            }
            pending?.let { current ->
                captureSettingsMessages(applying =
                    "適用中：${current.section} ${current.before} → ${current.target}。${if (probe.bound) "接続後の設定を確認しています。" else "再接続しています。"}").inline.firstOrNull()?.let {
                    CaptureInlineNote(it, onAction = {}, modifier = Modifier.fillMaxWidth().captureOutline(true).semantics {
                        if (!probe.bound) stateDescription = "再接続中（プレビュー一時停止・ロック解除）"
                    })
                }
            }
            HorizontalDivider(color = CaptureDesign.Line)
            Column(Modifier.fillMaxWidth().padding(horizontal = SettingsLayout.Inset)) {
                if (diagnostics != null) {
                    SettingsAction("診断と能力", enabled || probe.stillExposure?.presentation()?.recoveryRequired == true,
                        chevron = true, action = diagnostics)
                }
                SettingsAction("検証レポートを保存", enabled && !reportPending && !probe.exportingReport,
                    description = "検証レポートを保存。端末build・設定・ログを含みます。共有前に確認してください。画像・音声本体や自動アップロードはありません。",
                    action = export)
                SettingsAction("撮影制御をリセット", editable && probe.bound, CaptureDesign.Amber, action = reset)
            }
        }
    }
}

internal val captureResetDialogItems = listOf("露出 AUTO", "EV 0.0", "FOCUS AF", "WB AWB", "照明対策 既定", "ロック 解除")

@Composable internal fun CaptureResetDialog(dismiss: () -> Unit, reset: () -> Unit) {
    CaptureDialog(MessageDialog("撮影制御をリセット", "露出だけのAUTOとは別の操作です。",
        close = MessageControl(MessageAction.CLOSE, "取消"),
        confirm = MessageControl(MessageAction.CONFIRM, "全リセット", emphasis = true)),
        onDismissRequest = dismiss,
        onAction = { if (it == MessageAction.CONFIRM) reset() else dismiss() }) {
        captureResetDialogItems.chunked(3).forEach { row ->
            Row(Modifier.fillMaxWidth()) { row.forEach { label ->
                Text(label, Modifier.weight(1f).border(1.dp, CaptureDesign.Border).padding(6.dp),
                    color = CaptureDesign.Text, style = CaptureDesign.Label)
            } }
        }
    }
}
