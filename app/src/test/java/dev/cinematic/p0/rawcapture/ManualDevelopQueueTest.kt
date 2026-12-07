package dev.cinematic.p0.rawcapture

import java.io.IOException
import java.util.ArrayDeque
import java.util.concurrent.Executor
import org.junit.Assert.*
import org.junit.Test

/** Serial IO owner and its startup task. There are no develop jobs to submit, restore or render. */
class ManualDevelopQueueTest {
    private val allowed = ManualDevelopConditions(true, false, false, false, true, true, true, true)

    @Test fun startupTaskRunsOnIoBeforeLaterManualOriginalIoAndOnlyOnce() {
        val f = Fixture()
        val order = mutableListOf<String>()
        val restored = f.queue.restore { order += "startup" }
        assertTrue(order.isEmpty())
        val io = f.queue.manualOriginalIo { order += "manual-original"; "saved" }
        f.io.drain()
        assertEquals(listOf("startup", "manual-original"), order)
        assertFalse(restored.isCompletedExceptionally)
        assertEquals("saved", io.join())
        val second = f.queue.restore { error("A live owner must not rerun startup") }
        f.io.drain()
        assertTrue(second.isCompletedExceptionally)
    }

    @Test fun startupFailureKeepsLaterManualOriginalIoHeld() {
        val f = Fixture()
        val restored = f.queue.restore { throw IOException("Synthetic startup failure") }
        var ran = false
        val io = f.queue.manualOriginalIo { ran = true }
        f.queue.updateConditions(allowed)
        f.io.drain()
        assertTrue(restored.isCompletedExceptionally)
        assertTrue(io.isCompletedExceptionally)
        assertFalse(ran)
    }

    @Test fun captureReservationAndStopReachTheCoordinatorWithoutTheIoOwner() {
        val f = Fixture()
        f.queue.updateConditions(allowed)
        val attempt = requireNotNull(f.coordinator.tryStartObserved(allowed))
        val reservation = f.queue.reserveCapture()
        assertTrue(f.coordinator.shouldStop(attempt))
        f.queue.releaseCapture(reservation)
        assertTrue("Capture stop stays requested on the admitted attempt", f.coordinator.shouldStop(attempt))
        assertTrue(f.coordinator.completeAfterResourcesClosed(attempt))
        val next = requireNotNull(f.coordinator.tryStartObserved(allowed))
        assertFalse(f.coordinator.shouldStop(next))
        f.queue.requestStop()
        assertTrue(f.coordinator.shouldStop(next))
        assertTrue("No IO task is needed for reservation or stop", f.io.isEmpty())
    }

    private class ManualExecutor : Executor {
        private val tasks = ArrayDeque<Runnable>()
        override fun execute(command: Runnable) { tasks.addLast(command) }
        fun isEmpty() = tasks.isEmpty()
        fun drain() {
            var count = 0
            while (tasks.isNotEmpty()) { check(++count < 100) { "Unexpected automatic retry loop" }; tasks.removeFirst().run() }
        }
    }
    private class Fixture {
        val io = ManualExecutor()
        val coordinator = ManualDevelopCoordinator()
        val queue = ManualDevelopQueue(io, coordinator)
    }
}
