package dev.cinematic.p0.rawcapture

import org.junit.Assert.*
import org.junit.Test

class MemoryContinuationPolicyTest {
    @Test fun memoryBlocksNewWorkButDoesNotRevokeAnAdmittedAttempt() {
        val low = permittedConditions().copy(memoryBudgetConfirmed = false, previewMemoryAvailable = false)
        assertEquals(setOf(ManualDevelopBlocker.MEMORY), ManualDevelopPolicy.blockers(low))
        assertTrue(ManualDevelopPolicy.continuationBlockers(low).isEmpty())
        assertTrue(ManualDevelopPolicy.previewContinuationBlockers(low).isEmpty())
        val coordinator = ManualDevelopCoordinator()
        val good = permittedConditions().copy(previewMemoryAvailable = true)
        coordinator.updateConditions(good)
        val admitted = requireNotNull(coordinator.tryStartObserved(good))
        coordinator.updateConditions(low)
        assertFalse(coordinator.shouldStop(admitted))
        coordinator.updateConditions(low.copy(thermalAllowed = false))
        assertTrue(coordinator.shouldStop(admitted))
    }
    @Test fun gpuAndForegroundExportKeepTheirOwnSlotsAcrossPressure() {
        for (memory in listOf(false, null)) {
            val good = permittedConditions().copy(previewMemoryAvailable = true)
            val coordinator = ManualDevelopCoordinator().apply { updateConditions(good) }
            val owner = Any()
            val request = requireNotNull(coordinator.reserveForegroundExport(owner, good))
            val export = requireNotNull(coordinator.tryStartForegroundExport(request, owner, good))
            val gpu = requireNotNull(coordinator.tryStartGpuInputPreviewObserved(good).attempt)
            val pressure = good.copy(memoryBudgetConfirmed = memory, previewMemoryAvailable = memory)
            coordinator.updateExportConditions(export, pressure)
            coordinator.updateConditions(pressure)
            assertFalse(coordinator.shouldStop(export))
            assertFalse(coordinator.shouldStop(gpu))
            assertNull(coordinator.tryStartGpuInputPreviewObserved(good).attempt)
            coordinator.reserveCapture()
            assertTrue(coordinator.shouldStop(export))
            assertTrue(coordinator.shouldStop(gpu))
        }
    }
    @Test fun unknownAndUnsafeNonMemoryReasonsRemainStoppingConditions() {
        assertEquals(ManualDevelopBlocker.entries.toSet() - ManualDevelopBlocker.MEMORY,
            ManualDevelopPolicy.continuationBlockers(ManualDevelopConditions()))
        val pressure = permittedConditions().copy(memoryBudgetConfirmed = false)
        assertEquals(setOf(ManualDevelopBlocker.CAMERA_SESSION),
            ManualDevelopPolicy.continuationBlockers(pressure.copy(cameraSessionInUse = true)))
        assertEquals(setOf(ManualDevelopBlocker.FOREGROUND),
            ManualDevelopPolicy.continuationBlockers(pressure.copy(foreground = false)))
    }
}
