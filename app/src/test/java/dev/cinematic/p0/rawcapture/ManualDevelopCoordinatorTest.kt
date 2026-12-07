package dev.cinematic.p0.rawcapture

import java.io.IOException
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

/** Admission is always observed: the unobserved automatic start was removed with automatic develop. */
class ManualDevelopCoordinatorTest {
    private fun ready() = ManualDevelopCoordinator().apply { updateConditions(permittedConditions()) }

    @Test fun defaultBlocksAndOnlyOneAttemptCanOwnTheSlot() {
        val coordinator = ManualDevelopCoordinator()
        assertNull(coordinator.tryStartObserved(ManualDevelopConditions())) // Unknown observations never admit.
        coordinator.updateConditions(permittedConditions())
        val attempt = requireNotNull(coordinator.tryStartObserved(permittedConditions()))
        assertFalse(coordinator.shouldStop(attempt))
        assertNull(coordinator.tryStartObserved(permittedConditions()))
    }

    @Test fun captureReservationWinsBeforeStartAndDuplicateReleaseDoesNotOpenAnotherReservation() {
        val coordinator = ready()
        val first = coordinator.reserveCapture()
        val second = coordinator.reserveCapture()
        assertNull(coordinator.tryStartObserved(permittedConditions()))
        assertTrue(coordinator.releaseCapture(first))
        assertFalse(coordinator.releaseCapture(first))
        assertNull(coordinator.tryStartObserved(permittedConditions()))
        assertTrue(coordinator.releaseCapture(second))
        assertNotNull(coordinator.tryStartObserved(permittedConditions()))
    }

    @Test fun captureAfterAdmissionRequestsStopButDoesNotPretendResourcesAreReleased() {
        val coordinator = ready()
        val attempt = requireNotNull(coordinator.tryStartObserved(permittedConditions()))
        val capture = coordinator.reserveCapture() // Does not wait for worker completion.
        assertTrue(coordinator.shouldStop(attempt))
        assertTrue(coordinator.releaseCapture(capture))
        assertNull(coordinator.tryStartObserved(permittedConditions()))
        assertTrue(coordinator.completeAfterResourcesClosed(attempt))
        assertNotNull(coordinator.tryStartObserved(permittedConditions()))
    }

    @Test fun unsafeOrUnknownUpdateLatchesStopEvenIfConditionsRecover() {
        val conditions = listOf(
            permittedConditions().copy(foreground = false),
            permittedConditions().copy(cameraSessionInUse = true),
            permittedConditions().copy(recordingOrFinalizing = true),
            permittedConditions().copy(rebindInProgress = true),
            permittedConditions().copy(thermalAllowed = null),
            permittedConditions().copy(storageAllowed = false),
            // Renderer capability is job-local for observed starts, so a global renderer update is not listed.
            permittedConditions().copy(cameraSessionInUse = null),
        )
        conditions.forEach { blocked ->
            val coordinator = ready()
            val attempt = requireNotNull(coordinator.tryStartObserved(permittedConditions()))
            coordinator.updateConditions(blocked)
            assertTrue(coordinator.shouldStop(attempt))
            coordinator.updateConditions(permittedConditions())
            assertTrue(coordinator.shouldStop(attempt))
            assertNull(coordinator.tryStartObserved(permittedConditions()))
            assertTrue(coordinator.completeAfterResourcesClosed(attempt))
            assertNotNull(coordinator.tryStartObserved(permittedConditions()))
        }
    }

    @Test fun explicitStopIsIdempotentAndLateCompletionCannotReleaseNewAttempt() {
        val coordinator = ready()
        coordinator.requestStop()
        val old = requireNotNull(coordinator.tryStartObserved(permittedConditions()))
        coordinator.requestStop()
        coordinator.requestStop()
        assertTrue(coordinator.shouldStop(old))
        assertNull(coordinator.tryStartObserved(permittedConditions()))
        assertTrue(coordinator.completeAfterResourcesClosed(old))
        val current = requireNotNull(coordinator.tryStartObserved(permittedConditions()))
        assertFalse(coordinator.completeAfterResourcesClosed(old))
        assertTrue(coordinator.shouldStop(old))
        assertFalse(coordinator.shouldStop(current))
        assertNull(coordinator.tryStartObserved(permittedConditions()))
    }

    @Test fun foreignTicketsAndReservationsCannotReleaseCurrentOwners() {
        val coordinator = ready()
        val other = ready()
        val current = requireNotNull(coordinator.tryStartObserved(permittedConditions()))
        val foreignAttempt = requireNotNull(other.tryStartObserved(permittedConditions()))
        val ownCapture = coordinator.reserveCapture()
        assertFalse(coordinator.releaseCapture(other.reserveCapture()))
        assertFalse(coordinator.completeAfterResourcesClosed(foreignAttempt))
        assertTrue(coordinator.shouldStop(foreignAttempt))
        assertNull(coordinator.tryStartObserved(permittedConditions()))
        assertTrue(coordinator.completeAfterResourcesClosed(current))
        assertNull(coordinator.tryStartObserved(permittedConditions())) // Own capture still blocks.
        coordinator.releaseCapture(ownCapture)
        assertNotNull(coordinator.tryStartObserved(permittedConditions()))
    }

    @Test fun workerFailureDoesNotOpenSlotUntilResourceOwnerReportsClosure() {
        val coordinator = ready()
        val attempt = requireNotNull(coordinator.tryStartObserved(permittedConditions()))
        assertThrows(IOException::class.java) {
            try { throw IOException("Injected worker failure before resource closure") }
            finally { coordinator.requestStop() }
        }
        val capture = coordinator.reserveCapture()
        assertTrue(coordinator.shouldStop(attempt))
        assertNull(coordinator.tryStartObserved(permittedConditions()))
        assertTrue(coordinator.releaseCapture(capture))
        assertNull(coordinator.tryStartObserved(permittedConditions()))
        assertTrue(coordinator.completeAfterResourcesClosed(attempt))
        assertNotNull(coordinator.tryStartObserved(permittedConditions()))
    }

    @Test fun recreatedCoordinatorDoesNotRestoreLeasesOrTrustOldConditionsAndTickets() {
        val beforeDeath = ready()
        val old = requireNotNull(beforeDeath.tryStartObserved(permittedConditions()))
        val oldCapture = beforeDeath.reserveCapture()
        val afterDeath = ManualDevelopCoordinator()
        assertTrue(afterDeath.shouldStop(old))
        assertFalse(afterDeath.completeAfterResourcesClosed(old))
        assertFalse(afterDeath.releaseCapture(oldCapture))
        assertNull(afterDeath.tryStartObserved(ManualDevelopConditions()))
        afterDeath.updateConditions(permittedConditions())
        assertNotNull(afterDeath.tryStartObserved(permittedConditions()))
    }

    @Test fun concurrentStartRequestsAdmitExactlyOneOwner() {
        val coordinator = ready()
        val executor = Executors.newFixedThreadPool(4)
        val go = CountDownLatch(1)
        try {
            val futures = List(32) { executor.submit(Callable { go.await(); coordinator.tryStartObserved(permittedConditions()) }) }
            go.countDown()
            val attempts = futures.mapNotNull { it.get(5, TimeUnit.SECONDS) }
            assertEquals(1, attempts.size)
            assertFalse(coordinator.shouldStop(attempts.single()))
        } finally { executor.shutdownNow() }
    }

    @Test fun startAndCaptureRaceEitherBlocksAdmissionOrCancelsTheAdmittedOwner() {
        val executor = Executors.newFixedThreadPool(2)
        try {
            repeat(50) {
                val coordinator = ready()
                val go = CountDownLatch(1)
                val start = executor.submit(Callable { go.await(); coordinator.tryStartObserved(permittedConditions()) })
                val reserve = executor.submit(Callable { go.await(); coordinator.reserveCapture() })
                go.countDown()
                val attempt = start.get(5, TimeUnit.SECONDS)
                val capture = reserve.get(5, TimeUnit.SECONDS)
                assertNull(coordinator.tryStartObserved(permittedConditions()))
                if (attempt != null) {
                    assertTrue(coordinator.shouldStop(attempt))
                    assertTrue(coordinator.completeAfterResourcesClosed(attempt))
                }
                assertTrue(coordinator.releaseCapture(capture))
                assertNotNull(coordinator.tryStartObserved(permittedConditions()))
            }
        } finally { executor.shutdownNow() }
    }
}
