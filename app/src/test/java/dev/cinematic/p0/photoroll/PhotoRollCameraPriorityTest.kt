package dev.cinematic.p0.photoroll

import dev.cinematic.p0.rawcapture.ManualDevelopConditions
import dev.cinematic.p0.rawcapture.ManualDevelopCoordinator
import org.junit.Assert.*
import org.junit.Test

class PhotoRollCameraPriorityTest {
    private val allowed = ManualDevelopConditions(true, false, false, false, true, true, true, true)
    private fun priority(coordinator: ManualDevelopCoordinator) = PhotoRollCameraPriority(
        coordinator::reserveCapture, { coordinator.releaseCapture(it) }, { coordinator.updateConditions(ManualDevelopConditions()) })

    @Test fun cameraResumeStopsWorkerButDoesNotReleaseItsResources() {
        val gate = ManualDevelopCoordinator()
        gate.updateConditions(allowed)
        val worker = requireNotNull(gate.tryStartObserved(allowed))
        val camera = priority(gate)
        camera.starting(); camera.starting()
        assertTrue(gate.shouldStop(worker))
        camera.background()
        assertNull(gate.tryStartObserved(allowed))
        gate.completeAfterResourcesClosed(worker)
        assertNull(gate.tryStartObserved(allowed)) // The old allowed snapshot was invalidated.
        gate.updateConditions(allowed)
        assertNotNull(gate.tryStartObserved(allowed))
    }

    @Test fun lateOldActivityCannotReleaseNewCameraReservation() {
        val gate = ManualDevelopCoordinator()
        val old = priority(gate)
        val newer = priority(gate)
        old.starting(); newer.starting()
        old.background(); old.background()
        gate.updateConditions(allowed)
        assertNull(gate.tryStartObserved(allowed))
        newer.background()
        assertNull(gate.tryStartObserved(allowed))
        gate.updateConditions(allowed)
        assertNotNull(gate.tryStartObserved(allowed))
    }
}
