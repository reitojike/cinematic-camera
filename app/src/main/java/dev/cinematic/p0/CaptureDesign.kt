package dev.cinematic.p0

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

/** Shared visual vocabulary; contains no camera or photo processing state. */
internal object CaptureDesign {
    val Black = Color.Black
    val Ink = Color(0xFF0A0B0C)
    val Panel = Color(0xFF111315)
    val Ruler = Black
    val Selected = Color(0xFF1E2225)
    val Line = Color(0xFF2C3034)
    val Border = Color(0xFF3A3F44)
    val Text = Color(0xFFECEAE5)
    val Muted = Color(0xFF8E8B85)
    val Dim = Color(0xFF7A7772)
    val Disabled = Color(0xFF70767D)
    val Amber = Color(0xFFE6A35C)
    val Accepted = Color(0xFF7CC4A5)
    val Failed = Color(0xFFFF6B6B)
    val Recording = Color(0xFFE5483B)
    val Inverted = Color(0xFFD9D7D2)
    val SwitchBackground = Color(0xFF0D0F10)
    val SwitchBorder = Color(0xFF5A6066)
    val ShutterInactive = Color(0xFF4A5056)
    val ShutterExposing = Color(0xFF8D9397)
    val RecordingText = Color(0xFFFF7A6E)
    private val Saira = FontFamily(
        Font(R.font.saira_semi_condensed_medium, FontWeight.Medium),
        Font(R.font.saira_semi_condensed_semibold, FontWeight.SemiBold),
    )
    val Label = TextStyle(fontFamily = Saira, fontWeight = FontWeight.Medium, fontSize = 11.sp, letterSpacing = 0.sp)
    val Value = TextStyle(fontFamily = Saira, fontWeight = FontWeight.Medium, fontSize = 16.sp)
    /** Exposure line (PR-H4): item name above, value below; sizes come from ExposureLineSpec. */
    val LineLabel = Label.copy(fontSize = 12.sp)
    val LineValue = TextStyle(fontFamily = Saira, fontWeight = FontWeight.SemiBold, fontSize = 32.sp)
    /** FOCUS / LOOK in the finder's information row. */
    val InfoControl = Label.copy(fontSize = 14.sp)
    val Explanation = TextStyle(fontFamily = FontFamily.SansSerif, fontSize = 12.sp)
    val Data = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 12.sp)
    val Title = TextStyle(fontFamily = FontFamily.SansSerif, fontSize = 16.sp)
    val Body = Explanation
    val Scrim = Ink.copy(alpha = .9f)
    val ScrimLight = Ink.copy(alpha = .7f)
    fun messageTint(tone: CaptureChromeTone) = captureChromeColor(tone).copy(alpha = .08f)
    const val SettingsHeight = 504f
}
