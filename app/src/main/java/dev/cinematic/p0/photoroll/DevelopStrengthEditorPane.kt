package dev.cinematic.p0.photoroll

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.cinematic.p0.ArcDialHeading
import dev.cinematic.p0.ArcDialPanel
import dev.cinematic.p0.CaptureDesign
import dev.cinematic.p0.ArcDialSpec
import dev.cinematic.p0.SensorShortcutText
import dev.cinematic.p0.LocalCaptureAngle
import dev.cinematic.p0.LocalCaptureHorizontal
import dev.cinematic.p0.captureRotatedContent
import dev.cinematic.p0.photoedit.*
import java.util.Locale

internal fun trialStrengthLabel(value: Double) = String.format(Locale.ROOT, "%.0f", value * 100)
internal fun editValueLabel(parameter: PhotoEditParameter, value: Double): String = when (parameter) {
    PhotoEditParameter.STRENGTH -> trialStrengthLabel(value)
    PhotoEditParameter.TEMPERATURE -> String.format(Locale.ROOT, "%+.0f", value)
    PhotoEditParameter.BRIGHTNESS -> String.format(Locale.ROOT, "%+.1f", value)
}

/** Only presentation changes; session token, current draft reader and release-to-apply stay caller-owned. */
@Composable internal fun DevelopStrengthEditorPane(state: DevelopStrengthEditor, readState: () -> DevelopStrengthEditor,
    parameter: PhotoEditParameter, foreground: Boolean, phase: PhotoRollPhase,
    change: (PhotoEditInputToken, PhotoEditParameter, Double) -> Unit, reset: (PhotoEditInputToken) -> Unit,
    apply: (PhotoEditInputToken) -> Unit, close: (PhotoEditInputToken) -> Unit, modifier: Modifier = Modifier) {
    val session = state.session ?: return
    val token = session.inputToken
    val value = when (parameter) { PhotoEditParameter.STRENGTH -> session.draft.strength
        PhotoEditParameter.TEMPERATURE -> session.draft.temperature; PhotoEditParameter.BRIGHTNESS -> session.draft.brightness } ?: return
    val scale = when (parameter) { PhotoEditParameter.STRENGTH -> session.scales.strength
        PhotoEditParameter.TEMPERATURE -> session.scales.temperature; PhotoEditParameter.BRIGHTNESS -> session.scales.brightness } ?: return
    val displayed = state.displayedValues?.let { when (parameter) {
        PhotoEditParameter.STRENGTH -> it.strength
        PhotoEditParameter.TEMPERATURE -> it.temperature
        PhotoEditParameter.BRIGHTNESS -> it.brightness
    } }
    val temperatureTitle = "色温度 · 相対（K値ではありません）"
    val title = when (parameter) { PhotoEditParameter.STRENGTH -> "強さ"
        PhotoEditParameter.TEMPERATURE -> temperatureTitle; PhotoEditParameter.BRIGHTNESS -> "明るさ · EV" }
    val angle = LocalCaptureAngle.current
    val horizontal = LocalCaptureHorizontal.current
    ArcDialPanel(
        heading = {
            ArcDialHeading(title = "", description = "", range = null, onClose = { close(token) },
                closeEnabled = foreground && !state.hasUnappliedChanges && phase == PhotoRollPhase.DISPLAYED &&
                    state.displayedValues == state.requestedValues,
                rotation = angle, horizontal = horizontal) {
                TextButton(onClick = { reset(token) }, enabled = foreground,
                    contentPadding = if (horizontal) PaddingValues(horizontal = ArcDialSpec.DescriptionInset)
                        else ButtonDefaults.TextButtonContentPadding) {
                    if (horizontal) SensorShortcutText("リセット", Modifier.captureRotatedContent(angle, true), true)
                    else Text("リセット", style = CaptureDesign.Label, softWrap = false)
                }
            }
        },
        face = {
            PhotoEditBar(title, value,
                valueNow = { readState().session?.draft?.let { when (parameter) { PhotoEditParameter.STRENGTH -> it.strength
                    PhotoEditParameter.TEMPERATURE -> it.temperature; PhotoEditParameter.BRIGHTNESS -> it.brightness } } ?: Double.NaN },
                scale = scale, interactionKey = token to parameter, enabled = foreground, formatValue = { editValueLabel(parameter, it) },
                onValueChange = { change(token, parameter, it) }, onValueChangeFinished = { apply(token) },
                valueColor = if (value != displayed) CaptureDesign.Amber else CaptureDesign.Text)
        },
        modifier = modifier.fillMaxWidth().background(CaptureDesign.Ruler).border(1.dp, CaptureDesign.Line),
    )
}
