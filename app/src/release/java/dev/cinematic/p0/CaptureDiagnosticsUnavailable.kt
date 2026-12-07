package dev.cinematic.p0

import androidx.compose.runtime.Composable

internal const val CAPTURE_DIAGNOSTICS_AVAILABLE = false

@Suppress("UNUSED_PARAMETER")
@Composable
internal fun CaptureDiagnosticsSheet(probe: CameraProbe, enabled: Boolean, nowMs: Long, settings: () -> Unit) = Unit
