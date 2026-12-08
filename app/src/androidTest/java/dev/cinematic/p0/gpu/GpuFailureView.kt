package dev.cinematic.p0.gpu

import android.content.Context
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.compose.ui.graphics.toArgb
import dev.cinematic.p0.CaptureDesign

/** 合成 GPU 障害試験の再試行 UI。 */
internal class GpuFailureView(context: Context, handling: GpuFailureHandling, retry: () -> Unit) : LinearLayout(context) {
    init {
        orientation = VERTICAL
        setBackgroundColor(CaptureDesign.Panel.toArgb())
        addView(TextView(context).apply { text = handling.title; setTextColor(CaptureDesign.Text.toArgb()) })
        addView(TextView(context).apply { text = handling.reason; setTextColor(CaptureDesign.Muted.toArgb()) })
        addView(Button(context).apply {
            text = "再試行"
            setOnClickListener { isEnabled = false; retry() }
        })
    }
}
