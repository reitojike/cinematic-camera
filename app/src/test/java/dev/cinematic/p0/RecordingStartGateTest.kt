package dev.cinematic.p0

import dev.cinematic.p0.RecordingStartGate.Result.*
import org.junit.Assert.assertEquals
import org.junit.Test

class RecordingStartGateTest {
    private var ms = 100L
    private var ns = 100_000_000L
    private val gate = RecordingStartGate({ ms }, { ns })
    private var starts = 0

    private fun sample(frame: Long = 11, epoch: Int = 3, timestamp: Long? = ns + 1,
        visible: Boolean = true): RecordingStartGate.Result =
        gate.sample(CaptureSample(epoch, frame, ms, SensorValues(), SensorValues(100),
            intent = CaptureSampleIntent.PREVIEW, sensorTimestampNs = timestamp)) { visible }
            .also { if (it == START) starts++ }

    private fun request() {
        gate.request(3)
        assertEquals(NONE, gate.background())
        assertEquals(NONE, gate.background())
    }

    private fun waiting() {
        request()
        assertEquals(NONE, gate.permission(true, true, 10))
        assertEquals(WAIT, gate.foreground(10))
    }

    @Test fun startsOnlyAfterPermissionReturnAndFreshCapture() {
        request()
        assertEquals(0, starts)
        assertEquals(NONE, gate.permission(true, true, 10))
        assertEquals(NONE, sample())
        assertEquals(0, starts)
        assertEquals(WAIT, gate.foreground(10))
        assertEquals(0, starts)
        assertEquals(START, sample())
        assertEquals(1, starts)
        assertEquals(NONE, sample(frame = 12))
        assertEquals(NONE, gate.expire())
        assertEquals(1, starts)
    }

    @Test fun returnBeforePermissionAndRejectIneligibleSamples() {
        request()
        assertEquals(NONE, gate.foreground(10))
        assertEquals(NONE, sample())
        assertEquals(WAIT, gate.permission(true, true, 10))
        assertEquals(NONE, gate.permission(true, true, 11))
        assertEquals(NONE, gate.foreground(11))
        assertEquals(NONE, sample(frame = 9))
        assertEquals(NONE, sample(frame = 10))
        assertEquals(NONE, sample(epoch = 2))
        assertEquals(NONE, sample(timestamp = ns - 1))
        assertEquals(NONE, sample(timestamp = ns))
        assertEquals(NONE, sample(timestamp = null))
        assertEquals(NONE, sample(visible = false))
        assertEquals(START, sample())
        assertEquals(1, starts)
    }

    @Test fun permissionBeforeBackgroundDiscardsPendingStart() {
        gate.request(3)
        assertEquals(NONE, gate.foreground(10))
        assertEquals(RETRY, gate.permission(true, true, 10))
        assertEquals(NONE, gate.background())
        assertEquals(NONE, gate.foreground(10))
        assertEquals(NONE, sample())
        assertEquals(0, starts)
    }

    @Test fun startsJustBeforeDeadline() {
        waiting()
        ms += 1_999
        assertEquals(NONE, gate.expire())
        assertEquals(START, sample())
        ms++
        assertEquals(NONE, gate.expire())
        assertEquals(1, starts)
    }

    @Test fun deadlineAndLaterSampleLoseRegardlessOfTimerOrder() {
        for (delay in listOf(2_000L, 2_001L)) {
            waiting()
            ms += delay
            assertEquals(RETRY, sample())
            assertEquals(NONE, gate.expire())
            waiting()
            ms += delay
            assertEquals(RETRY, gate.expire())
            assertEquals(NONE, sample())
        }
        assertEquals(0, starts)
    }

    @Test fun denialAndUnavailableClockRequireAnotherOperation() {
        for (allowed in listOf(false, true)) {
            request()
            assertEquals(RETRY, gate.permission(allowed, realtime = false, latestFrame = 10))
            assertEquals(NONE, gate.foreground(10))
            assertEquals(NONE, sample())
        }
        assertEquals(0, starts)
    }

    @Test fun explicitInvalidationAndSecondBackgroundDiscardLateEvents() {
        // Leaving the screen, rebinding, manual Record, Stop and close share cancel().
        request()
        assertEquals(RETRY, gate.cancel())
        assertEquals(NONE, gate.permission(true, true, 10))
        assertEquals(NONE, gate.foreground(10))
        waiting()
        assertEquals(RETRY, gate.cancel())
        waiting()
        assertEquals(RETRY, gate.background())
        assertEquals(NONE, gate.background())
        assertEquals(NONE, gate.foreground(10))
        ms += 2_001
        assertEquals(NONE, gate.expire())
        assertEquals(NONE, sample())
        assertEquals(0, starts)
    }
}
