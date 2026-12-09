package dev.cinematic.p0.photoroll

import android.content.pm.ActivityInfo
import android.view.OrientationEventListener
import androidx.activity.compose.LocalActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import dev.cinematic.p0.CaptureOrientation

@Composable
internal fun rememberDevelopOrientation(foreground: Boolean): CaptureOrientation {
    val activity = LocalActivity.current as? PhotoRollActivity
    var orientation by remember { mutableStateOf(CaptureOrientation()) }
    val previous = rememberSaveable(activity) {
        activity?.requestedOrientation ?: ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
    }
    DisposableEffect(activity, previous) {
        activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        onDispose {
            if (activity != null && !activity.isDestroyed && !activity.isChangingConfigurations) {
                activity.requestedOrientation = previous
            }
        }
    }
    DisposableEffect(activity, foreground) {
        val listener = if (activity != null && foreground) {
            object : OrientationEventListener(activity) {
                override fun onOrientationChanged(degrees: Int) {
                    orientation = orientation.observe(degrees)
                }
            }.also { if (it.canDetectOrientation()) it.enable() }
        } else null
        onDispose { listener?.disable() }
    }
    return orientation
}
