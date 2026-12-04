package dev.cinematic.p0

import org.junit.Assert.*
import org.junit.Test

class ControlOperationTest {
    @Test fun deadlineEndsOwnershipAndRejectsLateAckOrOldNextChain() {
        val gate = ControlOperation()
        val token = gate.begin(2, 100, 3000)
        assertTrue(gate.current(token))
        assertFalse(gate.expire(token, 3099))
        assertTrue(gate.expire(token, 3100))
        assertFalse(gate.current(token))
        assertFalse(gate.expire(token, 4000))
        val next = gate.begin(2, 4000, 3000)
        gate.finish(token) // A stale completion must not finish the new command.
        assertTrue(gate.current(next))
        assertFalse(gate.current(token))
    }
    @Test fun successfulFinishAndLifecycleInvalidationMakeScheduledTimeoutHarmless() {
        val gate = ControlOperation()
        val successful = gate.begin(1, 0, 100)
        gate.finish(successful)
        assertFalse(gate.expire(successful, 1000))
        val background = gate.begin(1, 1000, 100)
        gate.invalidate()
        assertFalse(gate.current(background))
        val rebound = gate.begin(2, 1000, 100)
        assertFalse(gate.current(background)); assertTrue(gate.current(rebound))
    }
    @Test fun bindDeadlineStartsOnceAtCameraStartWithSameBudget() {
        val gate = ControlOperation()
        val token = gate.begin(3, 1_000, 4_640, startOnCameraStart = true)
        assertTrue(gate.awaitingCameraStart)
        assertTrue(gate.cameraStarted(token, 2_200)) // camera OPEN / first result
        assertEquals(6_840L, gate.deadlineMs)
        assertFalse(gate.cameraStarted(token, 3_000)) // later signals do not extend again
        assertEquals(6_840L, gate.deadlineMs)
        assertFalse(gate.expire(token, 5_640))
        assertTrue(gate.expire(token, 6_840))
    }
    @Test fun cameraStartDoesNotReviveElapsedOrForeignOrLiveDeadlines() {
        val gate = ControlOperation()
        val elapsed = gate.begin(1, 0, 3_002, startOnCameraStart = true)
        assertFalse(gate.cameraStarted(elapsed, 3_002))
        assertEquals(3_002L, gate.deadlineMs)
        assertTrue(gate.expire(elapsed, 3_002))
        val live = gate.begin(1, 4_000, 3_002) // live controls keep the begin-time start
        assertFalse(gate.cameraStarted(live, 4_500))
        assertEquals(7_002L, gate.deadlineMs)
        val stale = gate.begin(1, 8_000, 3_002, startOnCameraStart = true)
        val next = gate.begin(2, 8_100, 3_002, startOnCameraStart = true)
        assertFalse(gate.cameraStarted(stale, 9_000))
        assertTrue(gate.cameraStarted(next, 9_000))
        gate.invalidate()
        assertFalse(gate.awaitingCameraStart)
    }
    @Test fun longToShortBudgetAccountsForPreviousExposureAndObservedFramePeriod() {
        assertTrue(controlBudgetMs(8_000_000, 30_000_000_000, 33_333_333) >= 92_000)
        assertTrue(controlBudgetMs(8_000_000, 8_000_000, 2_000_000_000) >= 8_000)
        assertTrue(controlBudgetMs(30_000_000_000, 8_000_000, 33_333_333) >= 92_000)
        assertTrue(controlBudgetMs(null, null, null) >= 3000)
    }
    @Test fun sameCameraRebindRetainsLongDeadlineUntilClearIsAccepted() {
        val history = ExposureDurations()
        history.submitted("wide", 15_000_000_000)
        // No deletion on stop/rebind: the provider may reuse the same CameraControl.
        assertEquals(47_000L, controlBudgetMs(null, history.previous("wide"), null))
        assertNull(history.previous("ultrawide"))
        history.submitted("wide", 8_000_000) // Short submission alone does not prove old long options are gone.
        assertEquals(15_000_000_000, history.previous("wide"))
        history.accepted("wide", null)
        assertNull(history.previous("wide"))
        assertEquals(3_002L, controlBudgetMs(null, history.previous("wide"), null))
        history.submitted("wide", 15_000_000_000)
        history.accepted("wide", 8_000_000)
        assertEquals(8_000_000L, history.previous("wide"))
    }
}
