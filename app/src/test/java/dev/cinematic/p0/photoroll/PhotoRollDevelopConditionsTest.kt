package dev.cinematic.p0.photoroll

import android.os.PowerManager
import dev.cinematic.p0.jpegrender.original.Original24Resources
import dev.cinematic.p0.rawcapture.ManualDevelopBlocker
import dev.cinematic.p0.rawcapture.ManualDevelopPolicy
import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

class PhotoRollDevelopConditionsTest {
    private val idle = PhotoRollResources(true, 0, false, 1024L * 1024 * 1024,
        PhotoRollCameraSnapshot(false, false, false, false), true, true)

    @Test fun observedIdleCanStartOnlyWithThisJobsRenderer() {
        assertTrue(ManualDevelopPolicy.blockers(idle.developConditions(true)).isEmpty())
        assertEquals(setOf(ManualDevelopBlocker.RENDERER), ManualDevelopPolicy.blockers(idle.developConditions(false)))
    }

    @Test fun ownerFreeEditorStillNeedsPositiveHardwareAvailability() {
        val restored = idle.copy(camera = PhotoRollCameraOwners().snapshot())
        assertTrue(ManualDevelopPolicy.blockers(restored.developConditions(true)).isEmpty())
        for (hardware in listOf(false, null)) {
            assertEquals(setOf(ManualDevelopBlocker.CAMERA_SESSION),
                ManualDevelopPolicy.blockers(restored.copy(camerasIdle = hardware).developConditions(true)))
        }
    }

    @Test fun hardwareIdleDoesNotEraseFinalizeOrPendingCameraAcquisition() {
        assertTrue(ManualDevelopBlocker.RECORDING_OR_FINALIZING in ManualDevelopPolicy.blockers(
            idle.copy(camera = idle.camera.copy(recordingOrFinalizing = true)).developConditions(true)))
        assertTrue(ManualDevelopBlocker.CAMERA_SESSION in ManualDevelopPolicy.blockers(
            idle.copy(camera = idle.camera.copy(cameraMayStart = true)).developConditions(true)))
        assertTrue(ManualDevelopBlocker.CAMERA_SESSION in ManualDevelopPolicy.blockers(
            idle.copy(camera = idle.camera.copy(captureInProgress = true)).developConditions(true)))
    }

    @Test fun unknownProcessObservationOrBackgroundOrStorageDoesNotStart() {
        val missing = idle.copy(camera = PhotoRollCameraSnapshot()).developConditions(true)
        assertNull(missing.cameraSessionInUse)
        assertNull(missing.recordingOrFinalizing)
        assertNull(missing.rebindInProgress)
        assertFalse(ManualDevelopPolicy.blockers(missing).isEmpty())
        assertEquals(setOf(ManualDevelopBlocker.FOREGROUND), ManualDevelopPolicy.blockers(idle.copy(foreground = false).developConditions(true)))
        assertEquals(setOf(ManualDevelopBlocker.STORAGE), ManualDevelopPolicy.blockers(idle.copy(privateStorageAllowed = null).developConditions(true)))
    }

    @Test fun moderateAllowsDevelopAdmissionAndSaveButSevereStopsBoth() {
        val moderate = PowerManager.THERMAL_STATUS_MODERATE
        val severe = PowerManager.THERMAL_STATUS_SEVERE

        assertTrue(ManualDevelopPolicy.blockers(idle.copy(thermalStatus = moderate).developConditions(true)).isEmpty())
        Original24Resources.requireThermalAvailable(moderate)

        assertEquals(setOf(ManualDevelopBlocker.THERMAL),
            ManualDevelopPolicy.blockers(idle.copy(thermalStatus = severe).developConditions(true)))
        assertThrows(IOException::class.java) { Original24Resources.requireThermalAvailable(severe) }
    }

    @Test fun invalidThermalAndUnknownOrLowMemoryStayBlocked() {
        assertNull(idle.copy(thermalStatus = -1).developConditions(true).thermalAllowed)
        assertEquals(false, idle.copy(thermalStatus = 3).developConditions(true).thermalAllowed)
        assertNull(idle.copy(lowMemory = null).developConditions(true).memoryBudgetConfirmed)
        assertEquals(false, idle.copy(lowMemory = true).developConditions(true).memoryBudgetConfirmed)
        assertEquals(true, idle.copy(availableBytes = 128L * 1024 * 1024).developConditions(true).memoryBudgetConfirmed)
    }
}
