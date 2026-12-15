package dev.cinematic.p0

import org.junit.Assert.*
import org.junit.Test

class DistortionCorrectionDiagnosticTest {
    private val active = AeRectangle(50, 40, 4050, 3040)
    private val preCorrection = AeRectangle(10, 20, 4110, 3100)

    @Test fun defaultLeavesDistortionModeUnset() {
        assertNull(DistortionCorrectionDiagnostic.requestedMode(offRequested = false, supported = true, diagnosticsAvailable = true))
        assertNull(DistortionCorrectionDiagnostic.requestedMode(offRequested = false, supported = false, diagnosticsAvailable = true))
        assertNull(DistortionCorrectionDiagnostic.requestedMode(offRequested = false, supported = true, diagnosticsAvailable = false))
    }

    @Test fun requestsOffOnlyWhenDebugRequestedAndSupported() {
        assertEquals(
            DistortionCorrectionDiagnostic.MODE_OFF,
            DistortionCorrectionDiagnostic.requestedMode(offRequested = true, supported = true, diagnosticsAvailable = true),
        )
        assertNull(DistortionCorrectionDiagnostic.requestedMode(offRequested = true, supported = false, diagnosticsAvailable = true))
        assertNull(DistortionCorrectionDiagnostic.requestedMode(offRequested = true, supported = true, diagnosticsAvailable = false))
    }

    @Test fun toggleRequiresDebugIdleBoundAndSupportForOff() {
        fun canToggle(
            targetOff: Boolean = true,
            currentOff: Boolean = false,
            supported: Boolean = true,
            bound: Boolean = true,
            controlReady: Boolean = true,
            busy: Boolean = false,
            recordingBusy: Boolean = false,
            ownsCapture: Boolean = false,
            diagnosticsAvailable: Boolean = true,
        ) = DistortionCorrectionDiagnostic.canToggle(
            targetOff, currentOff, supported, bound, controlReady, busy, recordingBusy, ownsCapture, diagnosticsAvailable,
        )

        assertTrue(canToggle(targetOff = true, currentOff = false))
        assertTrue(canToggle(targetOff = false, currentOff = true))
        assertFalse(canToggle(targetOff = true, currentOff = true))
        assertFalse(canToggle(targetOff = false, currentOff = false))
        assertFalse(canToggle(targetOff = true, currentOff = false, supported = false))
        // Returning to default remains allowed even after switching to an unsupported camera.
        assertTrue(canToggle(targetOff = false, currentOff = true, supported = false))
        assertFalse(canToggle(bound = false))
        assertFalse(canToggle(controlReady = false))
        assertFalse(canToggle(busy = true))
        assertFalse(canToggle(recordingBusy = true))
        assertFalse(canToggle(ownsCapture = true))
        assertFalse(canToggle(diagnosticsAvailable = false))
        assertFalse(canToggle(targetOff = false, currentOff = true, diagnosticsAvailable = false))
    }

    @Test fun formatsDistortionModesExplicitly() {
        assertEquals("—", DistortionCorrectionDiagnostic.modeLabel(null))
        assertEquals("OFF (0)", DistortionCorrectionDiagnostic.modeLabel(DistortionCorrectionDiagnostic.MODE_OFF))
        assertEquals("FAST (1)", DistortionCorrectionDiagnostic.modeLabel(DistortionCorrectionDiagnostic.MODE_FAST))
        assertEquals("HIGH_QUALITY (2)", DistortionCorrectionDiagnostic.modeLabel(DistortionCorrectionDiagnostic.MODE_HIGH_QUALITY))
        assertEquals("UNKNOWN (9)", DistortionCorrectionDiagnostic.modeLabel(9))
    }

    @Test fun basisLabelMatchesPreCorrectionPolicy() {
        assertEquals(
            "pre-correction (10,20)-(4110,3100)",
            DistortionCorrectionDiagnostic.basisLabel(true, DistortionCorrectionDiagnostic.MODE_OFF, active, preCorrection),
        )
        assertEquals(
            "active (50,40)-(4050,3040)",
            DistortionCorrectionDiagnostic.basisLabel(true, DistortionCorrectionDiagnostic.MODE_FAST, active, preCorrection),
        )
        assertEquals(
            "active (50,40)-(4050,3040)",
            DistortionCorrectionDiagnostic.basisLabel(true, null, active, preCorrection),
        )
        assertEquals(
            "active (50,40)-(4050,3040)",
            DistortionCorrectionDiagnostic.basisLabel(false, DistortionCorrectionDiagnostic.MODE_OFF, active, preCorrection),
        )
        assertEquals(
            "active (50,40)-(4050,3040)",
            DistortionCorrectionDiagnostic.basisLabel(true, DistortionCorrectionDiagnostic.MODE_OFF, active, null),
        )
        assertEquals(
            "—",
            DistortionCorrectionDiagnostic.basisLabel(true, DistortionCorrectionDiagnostic.MODE_OFF, null, null),
        )
    }
}
