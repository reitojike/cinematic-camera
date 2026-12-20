package dev.cinematic.p0

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Rear quick lens switch above the exposure line (decided layout: centred two-choice, 48dp high). */
internal object LensSwitchSpec {
    val SegmentWidth = 64.dp
    val Height = CaptureTextSwitchSpec.Target
    val BottomGap = 8.dp
    /** Kept clear on both sides of the segment-width axis so the two labels never touch across the boundary. */
    val LabelInset = 4.dp
    val Dash = 4.dp
    val DashGap = 3.dp
    const val UltraWideLabel = "超広角"
    const val WideLabel = "広角"
}

internal data class RearLensChoice(val id: String, val label: String)

/**
 * The two rear lenses the settings sheet names "超広角" and "広角", in that order. Both must be uniquely named
 * from the full Camera2 list (so labels match the settings sheet) and selectable through CameraX; otherwise
 * the quick switch is hidden.
 */
internal fun rearQuickLensChoices(reports: List<CameraReport>, availableIds: Set<String>): List<RearLensChoice> {
    val names = cameraSettingNames(reports)
    fun pick(label: String) = reports.filter { it.facing == CameraFacing.BACK && names[it.id] == label }
        .singleOrNull()?.takeIf { it.id in availableIds }?.let { RearLensChoice(it.id, label) }
    val ultraWide = pick(LensSwitchSpec.UltraWideLabel) ?: return emptyList()
    val wide = pick(LensSwitchSpec.WideLabel) ?: return emptyList()
    return listOf(ultraWide, wide)
}

/** A front or third rear camera selects neither choice; either tap returns to the rear pair. */
internal fun rearQuickLensSelection(choices: List<RearLensChoice>, selectedId: String?): Int =
    choices.indexOfFirst { it.id == selectedId }

internal data class LensSwitchAccess(
    val bound: Boolean,
    val busy: Boolean,
    val recordingStage: RecordingStage,
    val ownsCapture: Boolean,
    val photoStage: PhotoStage,
    val photosPending: Boolean,
    val recoveryRequired: Boolean,
    val panel: CapturePanel,
    /** Recorder work that the stage alone may not show (e.g. finalizing bookkeeping). */
    val recordingBusy: Boolean = false,
)

/** Same wording family as [controlAvailability]; every disabled state carries a spoken reason. */
internal fun lensSwitchAvailability(access: LensSwitchAccess,
    hasDiagnostics: Boolean = CAPTURE_DIAGNOSTICS_AVAILABLE): ControlAvailability {
    val reason = when {
        access.recordingStage != RecordingStage.IDLE || access.recordingBusy -> "録画・停止処理中はカメラを切り替えられません"
        access.recoveryRequired -> if (hasDiagnostics) "設定状態が未確認です・診断で確認または復旧してください" else "設定状態が未確認です"
        access.ownsCapture || access.photoStage == PhotoStage.CAPTURING || access.photoStage == PhotoStage.SAVING ->
            "撮影・保存・プレビュー復帰の完了を待ってください"
        !access.bound -> if (hasDiagnostics) "カメラの接続を待つか、設定の診断からPreviewを開始してください"
            else "カメラの接続を待ってください"
        access.busy -> "設定処理中です・完了を待ってください"
        access.photosPending -> "写真一覧の表示を待ってください"
        access.panel != CapturePanel.NONE -> "設定・診断を閉じてください"
        else -> null
    }
    return ControlAvailability(reason == null, reason)
}

/** Only shown over the bare finder: an open dial, settings sheet or diagnostics hides it. */
internal fun lensSwitchVisible(permission: Boolean, choices: List<RearLensChoice>, panel: CapturePanel, dialOpen: Boolean): Boolean =
    permission && choices.size == 2 && panel == CapturePanel.NONE && !dialOpen

/** A switch started from the finder; it explains the reconnection only while that bind is in flight. */
internal data class LensSwitchPending(val epoch: Int, val beforeLabel: String, val targetLabel: String, val targetId: String)

internal fun lensSwitchStarted(oldEpoch: Int, newEpoch: Int, busy: Boolean, beforeLabel: String,
    target: RearLensChoice): LensSwitchPending? =
    if (newEpoch != oldEpoch && busy) LensSwitchPending(newEpoch, beforeLabel, target.label, target.id) else null

internal fun LensSwitchPending?.current(epoch: Int, busy: Boolean): LensSwitchPending? =
    this?.takeIf { it.epoch == epoch && busy }

internal fun lensSwitchPendingNotice(pending: LensSwitchPending, bound: Boolean): String =
    "カメラを切り替えています（${pending.beforeLabel} → ${pending.targetLabel}）。" +
        if (bound) "接続後の設定を確認しています。" else "再接続しています。"

internal fun lensSwitchChoiceState(selected: Boolean, pending: Boolean, reason: String?): String = listOfNotNull(
    when { pending -> "適用中"; selected -> "現在"; else -> null }, reason).joinToString("。")

internal fun lensSwitchDescription(choice: RearLensChoice, currentLabel: String?): String =
    "背面レンズ、${choice.label}、ID ${choice.id}" + (currentLabel?.let { "。現在のカメラ $it" } ?: "")

/**
 * Text room inside one segment. A quarter-turned label reads along the segment's height, matching
 * [CaptureTextSwitch]; the underline and its gap are reserved along the reading direction's cross axis.
 * The segment-width axis (shared with the neighbouring choice) always keeps [insetPx] clear on both sides.
 */
internal fun lensSwitchLabelRoom(cell: IntSize, underlinePx: Int, insetPx: Int, horizontal: Boolean): IntSize =
    if (horizontal) IntSize(cell.height, (cell.width - underlinePx - insetPx * 2).coerceAtLeast(0))
    else IntSize((cell.width - insetPx * 2).coerceAtLeast(0), (cell.height - underlinePx).coerceAtLeast(0))

@Composable
internal fun CaptureLensSwitch(
    choices: List<RearLensChoice>,
    selectedId: String?,
    pendingId: String?,
    availability: ControlAvailability,
    currentLabel: String?,
    onSelect: (RearLensChoice) -> Unit,
    onUnavailable: (String) -> Unit,
    modifier: Modifier = Modifier,
    horizontal: Boolean = LocalCaptureHorizontal.current,
    rotation: Float = LocalCaptureAngle.current,
) {
    if (choices.size != 2) return
    val spec = CaptureTextSwitchSpec
    val selectedIndex = rearQuickLensSelection(choices, selectedId)
    // An in-flight switch keeps full contrast so the amber target stays legible, as in the settings sheet.
    val dimmed = !availability.enabled && pendingId == null
    Box(modifier.size(LensSwitchSpec.SegmentWidth * 2, LensSwitchSpec.Height)
        .background(CaptureDesign.Black.copy(alpha = .5f))) {
        // Consume taps on the switch's own area so they never reach the finder's focus tap.
        Box(Modifier.matchParentSize().pointerInput(Unit) {
            awaitPointerEventScope { while (true) awaitPointerEvent().changes.forEach { it.consume() } }
        })
        Row(Modifier.matchParentSize().alpha(if (dimmed) spec.DisabledAlpha else 1f)) {
            choices.forEachIndexed { index, choice ->
                val selected = index == selectedIndex
                val pending = choice.id == pendingId
                val color = when { pending -> CaptureDesign.Amber; selected -> CaptureDesign.Text; else -> CaptureDesign.Dim }
                BoxWithConstraints(Modifier.weight(1f).fillMaxHeight()
                    .clickable(role = Role.Button) {
                        when {
                            !availability.enabled -> availability.reason?.let(onUnavailable)
                            !selected -> onSelect(choice)
                        }
                    }
                    .semantics {
                        this.selected = selected
                        contentDescription = lensSwitchDescription(choice, currentLabel)
                        lensSwitchChoiceState(selected, pending, availability.reason).takeIf { it.isNotEmpty() }
                            ?.let { stateDescription = it }
                    }, contentAlignment = Alignment.Center) {
                    val measurer = rememberTextMeasurer()
                    val style = captureTextSwitchLabelStyle(selected || pending)
                    val density = LocalDensity.current
                    val underlineSpace = with(density) { (spec.UnderlineHeight + spec.UnderlineGap).roundToPx() }
                    val inset = with(density) { LensSwitchSpec.LabelInset.roundToPx() }
                    val room = lensSwitchLabelRoom(IntSize(constraints.maxWidth, constraints.maxHeight), underlineSpace, inset, horizontal)
                    val fontSize = remember(choice.label, room, style, measurer) {
                        controlValueFontSize(spec.LabelSize.value) { candidate ->
                            val measured = measurer.measure(choice.label, style.copy(fontSize = candidate.sp),
                                maxLines = 1, softWrap = false).size
                            measured.width <= room.width && measured.height <= room.height
                        }.sp
                    }
                    Column(Modifier.captureRotateInPlace(rotation, horizontal),
                        horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(choice.label, color = color, style = style.copy(fontSize = fontSize), maxLines = 1, softWrap = false)
                        Spacer(Modifier.height(spec.UnderlineGap))
                        if (selected || pending) Canvas(Modifier.size(spec.UnderlineWidth, spec.UnderlineHeight)) {
                            drawLine(color, Offset(0f, center.y), Offset(size.width, center.y), strokeWidth = size.height,
                                pathEffect = if (pending) PathEffect.dashPathEffect(
                                    floatArrayOf(LensSwitchSpec.Dash.toPx(), LensSwitchSpec.DashGap.toPx())) else null)
                        } else Spacer(Modifier.size(spec.UnderlineWidth, spec.UnderlineHeight))
                    }
                }
            }
        }
    }
}
