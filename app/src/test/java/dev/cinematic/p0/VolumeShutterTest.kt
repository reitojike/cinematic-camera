package dev.cinematic.p0

import android.view.KeyEvent.*
import org.junit.Assert.*
import org.junit.Test

class VolumeShutterTest {
    private val ready = CaptureChromeInput(CaptureMode.STILL, bound = true, captureReady = true)

    @Test fun requiresUnobstructedReadyStill() {
        fun accepts(input: CaptureChromeInput = ready, enabled: Boolean = true,
            panel: CapturePanel = CapturePanel.NONE, confirming: Boolean = false) =
            canUseVolumeShutter(input, enabled, panel, confirming)
        assertTrue(accepts())
        assertFalse(accepts(enabled = false))
        assertFalse(accepts(panel = CapturePanel.SETTINGS))
        assertFalse(accepts(panel = CapturePanel.DIAGNOSTICS))
        assertFalse(accepts(confirming = true))
        assertFalse(accepts(ready.copy(interactable = false)))
        assertFalse(accepts(ready.copy(captureReady = false)))
        assertFalse(accepts(ready.copy(photoStage = PhotoStage.SAVING)))
        RecordingStage.values().forEach {
            assertFalse(accepts(ready.copy(mode = CaptureMode.CINE, recordingStage = it)))
        }
    }

    @Test fun onlyAcceptedPressOwnsRepeatsAndRelease() {
        val keys = VolumeShutter()
        var count = 0
        keys.press = { count++; true }
        assertFalse(keys.handle(KEYCODE_VOLUME_UP, ACTION_DOWN, 0, false))
        assertFalse(keys.handle(KEYCODE_VOLUME_MUTE, ACTION_DOWN, 0, true))
        for (key in listOf(KEYCODE_VOLUME_UP, KEYCODE_VOLUME_DOWN)) {
            assertTrue(keys.handle(key, ACTION_DOWN, 0, true))
            assertTrue(keys.handle(key, ACTION_DOWN, 1, true))
            assertTrue(keys.handle(key, ACTION_UP, 0, true))
        }
        assertEquals(2, count)
        keys.press = { false }
        assertFalse(keys.handle(KEYCODE_VOLUME_DOWN, ACTION_DOWN, 0, true))
        assertFalse(keys.handle(KEYCODE_VOLUME_DOWN, ACTION_DOWN, 1, true))
        assertFalse(keys.handle(KEYCODE_VOLUME_DOWN, ACTION_UP, 0, true))
    }
}
