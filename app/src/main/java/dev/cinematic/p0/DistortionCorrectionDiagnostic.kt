package dev.cinematic.p0

/**
 * Debug-only verification path for requesting DISTORTION_CORRECTION_MODE_OFF.
 * Product default stays untouched (null = do not send CaptureRequest.DISTORTION_CORRECTION_MODE).
 */
internal object DistortionCorrectionDiagnostic {
    const val MODE_OFF = 0
    const val MODE_FAST = 1
    const val MODE_HIGH_QUALITY = 2

    /** Returns DISTORTION_CORRECTION_MODE_OFF only in debug builds when explicitly requested and supported. */
    fun requestedMode(
        offRequested: Boolean,
        supported: Boolean,
        diagnosticsAvailable: Boolean = CAPTURE_DIAGNOSTICS_AVAILABLE,
    ): Int? = if (diagnosticsAvailable && offRequested && supported) MODE_OFF else null

    /** Whether switching the verification-only distortion correction override is currently permitted. */
    fun canToggle(
        targetOff: Boolean,
        currentOff: Boolean,
        supported: Boolean,
        bound: Boolean,
        controlReady: Boolean,
        busy: Boolean,
        recordingBusy: Boolean,
        ownsCapture: Boolean,
        diagnosticsAvailable: Boolean = CAPTURE_DIAGNOSTICS_AVAILABLE,
    ): Boolean {
        if (!diagnosticsAvailable || !bound || !controlReady || busy || recordingBusy || ownsCapture) return false
        if (targetOff == currentOff) return false
        return !targetOff || supported
    }

    fun modeLabel(mode: Int?): String = when (mode) {
        null -> "—"
        MODE_OFF -> "OFF (0)"
        MODE_FAST -> "FAST (1)"
        MODE_HIGH_QUALITY -> "HIGH_QUALITY (2)"
        else -> "UNKNOWN ($mode)"
    }

    fun basisLabel(
        distortionSupported: Boolean,
        observedMode: Int?,
        activeArray: AeRectangle?,
        preCorrectionArray: AeRectangle?,
    ): String {
        val distortionOff = observedMode?.let { it == MODE_OFF }
        val (kind, rect) = when {
            distortionSupported && distortionOff == true && preCorrectionArray != null -> "pre-correction" to preCorrectionArray
            activeArray != null -> "active" to activeArray
            else -> return "—"
        }
        return "$kind (${rect.left},${rect.top})-(${rect.right},${rect.bottom})"
    }
}
