package dev.cinematic.p0

import androidx.compose.foundation.background
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

/** Shared paint only; callers retain click, selection semantics and disabled behavior. */
internal fun Modifier.captureControlSurface(selected: Boolean, decorationAlpha: Float = 1f,
    divider: Boolean = true, roundTopLineToPixels: Boolean = false): Modifier =
    background(if (selected) CaptureDesign.Selected else Color.Transparent).drawWithContent {
        drawContent()
        if (selected) {
            // Diagnostic tabs previously used a measured 3.dp Box; preserve its pixel rounding.
            val topLineHeight = if (roundTopLineToPixels) 3.dp.roundToPx().toFloat() else 3.dp.toPx()
            drawRect(CaptureDesign.Text.copy(alpha = decorationAlpha), size = Size(size.width, topLineHeight))
        }
        if (divider) drawRect(Color.White.copy(alpha = .1f * decorationAlpha), topLeft = Offset(size.width - 1.dp.toPx(), 0f),
            size = Size(1.dp.toPx(), size.height))
    }

internal fun Modifier.captureOutline(pending: Boolean = false): Modifier = drawBehind {
    val width = 1.dp.toPx()
    drawRect(if (pending) CaptureDesign.Amber else CaptureDesign.Border,
        topLeft = Offset(width / 2, width / 2), size = Size((size.width - width).coerceAtLeast(0f), (size.height - width).coerceAtLeast(0f)),
        style = Stroke(width, pathEffect = if (pending) PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 3.dp.toPx())) else null))
}

/** Inverted-choice paint only; input, disabled foreground and semantics stay with the caller. */
internal fun Modifier.captureChoiceSurface(selected: Boolean, pending: Boolean = false,
    unselectedBackground: Color = Color.Transparent): Modifier =
    background(captureChoiceBackground(selected, pending, unselectedBackground))

/** Shared fill also serves Material buttons without changing their internal paint order. */
internal fun captureChoiceBackground(selected: Boolean, pending: Boolean = false,
    unselectedBackground: Color = Color.Transparent): Color = when {
    pending -> CaptureDesign.Amber.copy(alpha = .12f)
    selected -> CaptureDesign.Inverted
    else -> unselectedBackground
}
