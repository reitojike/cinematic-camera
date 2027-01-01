package dev.cinematic.p0

/** Display information carries its tone at the producing event, never inferred from wording. */
data class CaptureNotice(val text: String, val tone: CaptureChromeTone = CaptureChromeTone.NORMAL)

data class EditorReceiptFeedback(val editor: CaptureEditor, val notice: CaptureNotice?)

internal fun captureRotationNotice(recording: Boolean) = CaptureNotice(
    if (recording) "画面の向きに合わせて文字だけ回転します。録画は続いています。"
    else "画面の向きに合わせて文字だけ回転します。",
)

internal fun captureChangingMessage(keys: List<String>): String = when (keys.size) {
    0 -> "設定を変更しています。"
    1 -> "${keys.single()} を変更しています。"
    else -> "${keys.dropLast(1).joinToString("、")} と ${keys.last()} を変更しています。"
}

internal fun captureWaitingNotice(recoveryRequired: Boolean): CaptureNotice? =
    if (recoveryRequired) null // The recovery problem already owns this fact.
    else CaptureNotice("撮影とプレビューの復帰を待っています。完了後に操作できます。")

/** A guard/no-op must not turn the last successful request into this edit's receipt. */
fun beginEditorReceipt(editor: CaptureEditor, before: ControlReceipt, after: ControlReceipt,
    hasDiagnostics: Boolean = CAPTURE_DIAGNOSTICS_AVAILABLE): EditorReceiptFeedback {
    if (before.epoch != after.epoch || editor.epoch != after.epoch || after.sequence <= before.sequence)
        return EditorReceiptFeedback(editor, CaptureNotice("新しい設定要求は未送信です。編集は保持しています。"))
    return completeEditorReceipt(editor.sent(after.sequence), after, hasDiagnostics)
}

/** One matched MF submission may announce API completion; duplicate or old receipts cannot. */
fun completeEditorReceipt(editor: CaptureEditor, receipt: ControlReceipt,
    hasDiagnostics: Boolean = CAPTURE_DIAGNOSTICS_AVAILABLE): EditorReceiptFeedback {
    val accepted = editor.submitting != null && editor.epoch == receipt.epoch &&
        editor.submitting == receipt.sequence && receipt.phase == ControlPhase.ACCEPTED
    val completed = editor.complete(receipt)
    return if (accepted) EditorReceiptFeedback(completed.copy(note = null), CaptureNotice(
        if (hasDiagnostics) "設定を受け付けました。実測値は診断で確認できます。" else "設定を受け付けました。",
        CaptureChromeTone.ACCEPTED))
        else EditorReceiptFeedback(completed, null)
}

internal enum class FinderLook(val text: String, val description: String, val strength: Float) {
    PLAIN("LOOK STD 素表示", "LOOK、素表示、色処理なし", 0f),
    STAGE_CLEAR("LOOK SC 近似", "LOOK、Stage Clear 近似、強さ0.25", StageClearCapturePreview.STRENGTH);

    fun toggle() = if (this == PLAIN) STAGE_CLEAR else PLAIN
}

internal enum class FinderZebra(val text: String, val description: String, val enabled: Boolean) {
    OFF("ZEBRA OFF", "ゼブラ、オフ、白飛び警告なし", false),
    ON("ZEBRA ON", "ゼブラ、オン、白飛び警告表示", true);

    fun toggle() = if (this == OFF) ON else OFF
}

data class CaptureAccess(
    val bound: Boolean, val busy: Boolean, val recording: Boolean, val ownsCapture: Boolean,
    val ready: Boolean, val exposurePending: Boolean, val manualExposure: Boolean,
    val manualBlockReason: String? = null, val evSupported: Boolean = false, val focusSupported: Boolean = false,
    val liveSelectable: Boolean = false,
    val exposureSelectable: Boolean? = null,
    val finderLookSupported: Boolean = false,
    val finderZebraSupported: Boolean = false,
)
data class ControlAvailability(val enabled: Boolean, val reason: String? = null)

fun finderZebraAvailability(access: CaptureAccess,
    hasDiagnostics: Boolean = CAPTURE_DIAGNOSTICS_AVAILABLE): ControlAvailability {
    val unconfirmed = if (hasDiagnostics) "設定状態が未確認です・診断で確認または復旧してください" else "設定状態が未確認です"
    val reason = when {
        !access.finderZebraSupported -> "このプレビューではゼブラを切り替えられません"
        access.recording -> "録画・停止処理中は設定を変更できません"
        access.ownsCapture -> "撮影・保存・プレビュー復帰の完了を待ってください"
        !access.bound -> if (hasDiagnostics) "カメラの接続を待つか、設定の診断からPreviewを開始してください"
            else "カメラの接続を待ってください"
        access.busy && !access.liveSelectable -> "設定処理中です・完了を待ってください"
        !access.ready && !access.liveSelectable -> unconfirmed
        else -> null
    }
    return ControlAvailability(reason == null, reason)
}

/** Disabled keys may explain their reason, but must never dispatch a camera mutation.
 *  Reasons mention diagnostics only when the diagnostics screen exists in this build. */
fun controlAvailability(key: CaptureKey, access: CaptureAccess,
    hasDiagnostics: Boolean = CAPTURE_DIAGNOSTICS_AVAILABLE): ControlAvailability {
    val unconfirmed = if (hasDiagnostics) "設定状態が未確認です・診断で確認または復旧してください" else "設定状態が未確認です"
    val reason = when {
        key == CaptureKey.LOOK && !access.finderLookSupported -> "このプレビューではLOOKを切り替えられません"
        access.recording -> "録画・停止処理中は設定を変更できません"
        access.ownsCapture -> "撮影・保存・プレビュー復帰の完了を待ってください"
        !access.bound -> if (hasDiagnostics) "カメラの接続を待つか、設定の診断からPreviewを開始してください"
            else "カメラの接続を待ってください"
        access.busy && !access.liveSelectable && !(key.group == CaptureKey.ISO && access.exposurePending) -> "設定処理中です・完了を待ってください"
        key.group == CaptureKey.ISO && access.manualBlockReason != null -> access.manualBlockReason
        key.group == CaptureKey.ISO && access.exposureSelectable == false -> unconfirmed
        key.group != CaptureKey.ISO && !access.ready && !access.liveSelectable -> unconfirmed
        key == CaptureKey.EV && access.manualExposure -> "EVは露出AUTO時のみ操作できます"
        key == CaptureKey.EV && !access.evSupported -> "このカメラではEV補正に対応していません"
        key == CaptureKey.FOCUS && !access.focusSupported -> "このカメラではMFに対応していません"
        else -> null
    }
    return ControlAvailability(reason == null, reason)
}

data class DiagnosticControlRow(val label: String, val requested: String, val acceptedHistory: String, val observed: String)
data class ControlDiagnosticTable(val rows: List<DiagnosticControlRow>, val sampleCurrent: Boolean,
    val corresponds: Boolean, val receiptCurrent: Boolean)

fun controlDiagnosticTable(receipt: ControlReceipt, sample: CaptureSample?, epoch: Int): ControlDiagnosticTable {
    val current = receipt.takeIf { it.epoch == epoch }
    val requested = current?.requested
    val accepted = current?.accepted
    val observation = sample?.takeIf { it.epoch == epoch && it.intent in setOf(CaptureSampleIntent.PREVIEW, CaptureSampleIntent.VIDEO_RECORD) }
    val actual = observation?.actual
    fun exposure(snapshot: ControlSnapshot?, iso: Boolean): String = if (snapshot == null) "—"
        else snapshot.exposure?.let { if (iso) it.iso.toString() else ExposureStops.label(it.exposureNs) } ?: "AUTO"
    fun focus(snapshot: ControlSnapshot?): String = if (snapshot == null) "—" else snapshot.overrides.focusDistance?.let { "$it LU" } ?: "AF/既定"
    fun wb(snapshot: ControlSnapshot?): String = if (snapshot == null) "—" else snapshot.overrides.whiteBalance?.let(SensorModeNames::whiteBalance) ?: "既定"
    fun band(snapshot: ControlSnapshot?): String = if (snapshot == null) "—" else snapshot.overrides.antiBanding?.let(SensorModeNames::antiBanding) ?: "既定"
    val rows = listOf(
        DiagnosticControlRow("ISO", exposure(requested, true), exposure(accepted, true), actual?.iso?.toString() ?: "—"),
        DiagnosticControlRow("SHUTTER", exposure(requested, false), exposure(accepted, false), ExposureStops.label(actual?.exposureNs)),
        DiagnosticControlRow("MF / LU", focus(requested), focus(accepted), actual?.focus?.let { "$it LU" } ?: "—"),
        DiagnosticControlRow("WB", wb(requested), wb(accepted), actual?.wbMode?.let(SensorModeNames::whiteBalance) ?: "—"),
        DiagnosticControlRow("EV index（MAN中は無効）", requested?.evIndex?.toString() ?: "—", accepted?.evIndex?.toString() ?: "—", actual?.evIndex?.toString() ?: "—"),
        DiagnosticControlRow("照明対策", band(requested), band(accepted), actual?.antiBanding?.let(SensorModeNames::antiBanding) ?: "—"),
        DiagnosticControlRow("AE / WB LOCK", requested?.locks?.let { "${it.exposure} / ${it.whiteBalance}" } ?: "—",
            accepted?.locks?.let { "${it.exposure} / ${it.whiteBalance}" } ?: "—", actual?.let { "${it.aeLock ?: "—"} / ${it.wbLock ?: "—"}" } ?: "—"),
    )
    return ControlDiagnosticTable(rows, observation != null, current != null && observation?.corresponds(current) == true, current != null)
}
