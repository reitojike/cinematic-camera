package dev.cinematic.p0

import android.view.KeyEvent

internal fun canUseVolumeShutter(input: CaptureChromeInput, enabled: Boolean, panel: CapturePanel,
    confirming: Boolean): Boolean =
    enabled && panel == CapturePanel.NONE && !confirming && input.mode == CaptureMode.STILL &&
        input.recordingStage == RecordingStage.IDLE && captureShutterModel(input).enabled

internal class VolumeShutter {
    var press: (() -> Boolean)? = null
    private val consumed = mutableSetOf<Int>()

    fun handle(key: Int, action: Int, repeat: Int, foreground: Boolean): Boolean {
        if (key != KeyEvent.KEYCODE_VOLUME_UP && key != KeyEvent.KEYCODE_VOLUME_DOWN) return false
        if (!foreground || action == KeyEvent.ACTION_UP) return consumed.remove(key) && foreground
        if (action != KeyEvent.ACTION_DOWN) return false
        // Keep ownership of an accepted press while the shutter becomes busy.
        if (repeat != 0) return key in consumed
        consumed.remove(key)
        if (press?.invoke() != true) return false
        consumed.add(key)
        return true
    }
}
