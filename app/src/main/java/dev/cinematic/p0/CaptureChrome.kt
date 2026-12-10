package dev.cinematic.p0

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.layout
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

internal fun captureChromeColor(tone: CaptureChromeTone): Color = when (tone) {
    CaptureChromeTone.NORMAL -> CaptureDesign.Muted
    CaptureChromeTone.WARNING -> CaptureDesign.Amber
    CaptureChromeTone.FAILURE -> CaptureDesign.Failed
    CaptureChromeTone.RECORDING -> CaptureDesign.RecordingText
    CaptureChromeTone.ACCEPTED -> CaptureDesign.Accepted
    CaptureChromeTone.READY -> CaptureDesign.Inverted
    CaptureChromeTone.DISABLED -> CaptureDesign.Disabled
}
private fun ShutterColor.color(): Color = when (this) {
    ShutterColor.CONTROL -> CaptureDesign.Inverted
    ShutterColor.RECORDING -> CaptureDesign.Recording
    ShutterColor.INACTIVE -> CaptureDesign.ShutterInactive
    ShutterColor.EXPOSING -> CaptureDesign.ShutterExposing
}

/** Fixed rail and button centre. Progress is shown in the status bar, never below the button. */
@Composable
fun CaptureShutter(input: CaptureChromeInput, onClick: () -> Unit, modifier: Modifier = Modifier, rotation: Float = 0f) {
    val model = captureShutterModel(input)
    Box(modifier.width(ActionRailButtonWidth).height(CaptureLayout.CAPTURE_RAIL.dp).clipToBounds(), contentAlignment = Alignment.Center) {
        Box(Modifier.size(ActionRailButtonWidth).clip(CircleShape).alpha(model.alpha)
            .border(3.dp, model.ring.color(), CircleShape)
            .clickable(enabled = model.enabled, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = model.actionDescription }, contentAlignment = Alignment.Center) {
            Box(Modifier.size(model.innerDp.dp).background(model.inner.color(), if (model.square) RoundedCornerShape(4.dp) else CircleShape))
        }
    }
}
/** Wrap complete chips before the fixed settings action; never hide a chip under its edge. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun CaptureStatusBar(
    input: CaptureChromeInput,
    settingsEnabled: Boolean,
    settingsSelected: Boolean,
    onSettings: () -> Unit,
    modifier: Modifier = Modifier,
    rotation: Float = 0f,
    horizontal: Boolean = false,
    controls: @Composable () -> Unit = {},
) {
    Row(modifier.fillMaxWidth().heightIn(min = 44.dp).background(CaptureDesign.Black.copy(alpha = .5f)).padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically) {
        FlowRow(Modifier.weight(1f).padding(vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp),
            itemVerticalAlignment = Alignment.CenterVertically) {
            // PR-H4: FOCUS and LOOK live in the information row ahead of the status chips.
            controls()
            captureStatusChips(input).forEach { chip -> StatusChip(chip, rotation, horizontal) }
        }
        TextButton(onClick = onSettings, enabled = settingsEnabled, modifier = Modifier.align(Alignment.Top).size(44.dp), contentPadding = PaddingValues(8.dp)) {
            Icon(painterResource(R.drawable.ic_settings), contentDescription = "撮影設定",
                tint = if (settingsSelected) captureChromeColor(CaptureChromeTone.WARNING) else CaptureDesign.Text,
                modifier = Modifier.size(24.dp).graphicsLayer { rotationZ = rotation })
        }
    }
}

/** All variants share the label typography. The editor label remains borderless. */
internal enum class StatusChipStyle { CAPTURE, EDITOR_BADGE, EDITOR_LABEL }

/** Only recording is filled; failures (including unknown exposure mode) remain outlined. */
internal fun captureChipBackground(tone: CaptureChromeTone): Color =
    if (tone == CaptureChromeTone.RECORDING) CaptureDesign.Recording else Color.Transparent

internal fun captureChipTextColor(chip: CaptureStatusChip): Color = when {
    chip.tone == CaptureChromeTone.RECORDING -> CaptureDesign.Ink
    chip.mode && chip.tone == CaptureChromeTone.NORMAL -> CaptureDesign.Text
    else -> captureChromeColor(chip.tone)
}

@Composable
internal fun StatusChip(chip: CaptureStatusChip, rotation: Float = 0f, horizontal: Boolean = false,
    modifier: Modifier = Modifier, style: StatusChipStyle = StatusChipStyle.CAPTURE) {
    val color = if (chip.mode && chip.tone == CaptureChromeTone.NORMAL) CaptureDesign.Text else captureChromeColor(chip.tone)
    if (style != StatusChipStyle.CAPTURE) {
        val paint = modifier.captureRotatedContent(rotation, horizontal).then(
            if (style == StatusChipStyle.EDITOR_BADGE) Modifier.border(1.dp, color).padding(4.dp)
            else Modifier.padding(8.dp),
        )
        // Keep editor Text semantics; do not add the capture badge's contentDescription.
        Text(chip.text, paint, style = CaptureDesign.Label, color = color)
        return
    }
    val background = captureChipBackground(chip.tone)
    val border = when {
        chip.tone == CaptureChromeTone.RECORDING -> CaptureDesign.Recording
        chip.mode -> color
        chip.tone == CaptureChromeTone.NORMAL -> CaptureDesign.Line
        else -> color
    }
    // Measure and rotate the complete badge, including its border and padding, around one centre.
    Box(modifier.semantics { contentDescription = chip.detail }
        .layout { measurable, constraints ->
            val badge = measurable.measure(controlScaleTextConstraints(constraints, horizontal))
            val placement = controlScaleTextPlacement(androidx.compose.ui.unit.IntSize(badge.width, badge.height), horizontal)
            layout(placement.size.width, placement.size.height) { badge.place(placement.offset.x, placement.offset.y) }
        }.graphicsLayer { rotationZ = rotation }
        .background(background).border(1.dp, border).padding(horizontal = 6.dp, vertical = 3.dp),
        contentAlignment = Alignment.Center) {
        Text(if (horizontal) chip.compact else chip.text,
            color = captureChipTextColor(chip), fontSize = (if (horizontal) 11 else if (chip.mode) 14 else 12).sp,
            style = CaptureDesign.Label, fontWeight = if (chip.mode) FontWeight.SemiBold else FontWeight.Medium,
            maxLines = if (horizontal && chip.compact.contains('\n')) 2 else 1,
            softWrap = false, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
    }
}
