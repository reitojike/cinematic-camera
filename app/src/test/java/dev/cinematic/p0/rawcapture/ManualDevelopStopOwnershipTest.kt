package dev.cinematic.p0.rawcapture

import org.junit.Assert.*
import org.junit.Test

class ManualDevelopStopOwnershipTest {
    @Test fun aDelayedStopForTheOldOwnerCannotCancelTheNextJob() {
        val coordinator = ManualDevelopCoordinator()
        coordinator.updateConditions(ManualDevelopConditions(true, false, false, false, true, true, true, true))
        val old = coordinator.tryStartObserved(ManualDevelopConditions(true, false, false, false, true, true, true, true))!!
        coordinator.completeAfterResourcesClosed(old)
        val current = coordinator.tryStartObserved(ManualDevelopConditions(true, false, false, false, true, true, true, true))!!
        coordinator.requestStop(old)
        assertFalse(coordinator.shouldStop(current))
        coordinator.requestStop(current)
        assertTrue(coordinator.shouldStop(current))
        coordinator.completeAfterResourcesClosed(current)
    }
}
