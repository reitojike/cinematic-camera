package dev.cinematic.p0.gpu

import dev.cinematic.p0.gpu.GpuFenceOutcome.*
import dev.cinematic.p0.gpu.GpuSyncOperations.WaitResult
import java.util.concurrent.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class GpuFenceAwaitSamplesTest {
    @Test
    fun measurementPreservesPollingCancellationFailureAndDeletion() {
        for (enabled in listOf(false, true)) {
            val samples = if (enabled) GpuFenceAwaitSamples(3) else null
            val context = FenceContext(samples)

            GpuFence(context).use { it.await(GpuFenceSite.EXPORT_STAGE, "TEST", timeoutNanos = 1_000_000_000L) }
            assertThrows(CancellationException::class.java) {
                GpuFence(context).use { it.await(GpuFenceSite.EXPORT_SCAN_BAND, stop = { true }) }
            }
            assertSame(context.glFailure, assertThrows(IllegalStateException::class.java) {
                GpuFence(context).use { it.await(GpuFenceSite.EXPORT_READBACK_BAND, timeoutNanos = 1_000_000_000L) }
            })
            assertThrows(CancellationException::class.java) {
                GpuFence(context).use { it.await(GpuFenceSite.EXPORT_SCAN_BAND, stop = { true }) }
            }

            assertEquals(4, context.flushes)
            assertEquals(4, context.deletions)
            assertEquals(List(3) { 1_000_000L }, context.waitTimeouts)
            if (samples != null) {
                val outcomes = mutableListOf<GpuFenceOutcome>()
                val sites = mutableListOf<GpuFenceSite>()
                val stages = mutableListOf<String?>()
                samples.forEach { index, site, stage, nanos, outcome ->
                    assertEquals(outcomes.size, index)
                    assertNull(samples.timeoutAt(index))
                    assertTrue(nanos >= 0)
                    outcomes.add(outcome)
                    sites.add(site)
                    stages.add(stage)
                }
                assertEquals(listOf(SIGNALED, CANCELLED, FAILED), outcomes)
                assertEquals(listOf(GpuFenceSite.EXPORT_STAGE, GpuFenceSite.EXPORT_SCAN_BAND,
                    GpuFenceSite.EXPORT_READBACK_BAND), sites)
                assertEquals(listOf("TEST", null, null), stages)
                assertEquals(1L, samples.dropped)
            }
        }
    }

    @Test(timeout = 5_000)
    fun repeatedTimeoutsFailAndRecordTimedOut() {
        for (samples in listOf(null, GpuFenceAwaitSamples(1))) {
            var now = 0L
            val context = FenceContext(samples, results = emptyList(), onWait = { now += 100_000L })
            val failure = assertThrows(IllegalStateException::class.java) {
                GpuFence(context) { now }.use {
                    it.await(GpuFenceSite.EXPORT_STAGE, "TEST", timeoutNanos = 500_000L)
                }
            }
            assertEquals(
                "GPU fence wait timed out (site=EXPORT_STAGE, stage=TEST, timeoutNanos=500000, " +
                    "lastResult=TIMEOUT, lastElapsedNs=500000)",
                failure.message,
            )
            assertEquals(1, context.deletions)
            assertEquals(listOf(500_000L, 400_000L, 300_000L, 200_000L, 100_000L), context.waitTimeouts)
            if (samples != null) {
                assertEquals(1, samples.size)
                samples.forEach { _, _, _, nanos, outcome ->
                    assertTrue(nanos >= 500_000L)
                    assertEquals(TIMED_OUT, outcome)
                }
            }
        }
    }

    @Test
    fun cancellationTakesPriorityOverExpiredTimeout() {
        val samples = GpuFenceAwaitSamples(1)
        val context = FenceContext(samples)
        assertThrows(CancellationException::class.java) {
            GpuFence(context).use { it.await(stop = { true }, timeoutNanos = 0L) }
        }
        assertTrue(context.waitTimeouts.isEmpty())
        assertEquals(1, samples.size)
        samples.forEach { _, _, _, _, outcome -> assertEquals(CANCELLED, outcome) }
    }

    @Test
    fun uncappedContextKeepsPollingPastProductDeadline() {
        var now = 0L
        val context = FenceContext(null, fenceWaitTimeoutNanos = null, onWait = {
            now += GpuFence.DEFAULT_TIMEOUT_NANOS
        })

        GpuFence(context) { now }.use { it.await(GpuFenceSite.EXPORT_STAGE, "TEST", { false }) }

        assertEquals(List(2) { 1_000_000L }, context.waitTimeouts)
        assertTrue(now > GpuFence.DEFAULT_TIMEOUT_NANOS)
    }

    @Test
    fun timeoutRecordsLastWaitResultAndInternalElapsedTime() {
        for (result in listOf(WaitResult.SIGNALED, WaitResult.TIMEOUT, null)) {
            val samples = GpuFenceAwaitSamples(1)
            val deadline = if (result == null) 0L else GpuFence.DEFAULT_TIMEOUT_NANOS
            val waitElapsed = deadline + 42L
            var now = 100L
            val context = FenceContext(samples, listOfNotNull(result), onWait = { now += waitElapsed })

            val failure = assertThrows(IllegalStateException::class.java) {
                GpuFence(context) { now }.use {
                    if (result == null) {
                        it.await(GpuFenceSite.EXPORT_STAGE, "TEST", timeoutNanos = deadline)
                    } else {
                        it.await(GpuFenceSite.EXPORT_STAGE, "TEST")
                    }
                }
            }

            val lastElapsedNs = waitElapsed.takeIf { result != null }
            assertEquals(
                "GPU fence wait timed out (site=EXPORT_STAGE, stage=TEST, timeoutNanos=$deadline, " +
                    "lastResult=$result, lastElapsedNs=$lastElapsedNs)",
                failure.message,
            )
            assertEquals(GpuFenceTimeout(deadline, result, lastElapsedNs), samples.timeoutAt(0))
            assertEquals(if (result == null) emptyList() else listOf(1_000_000L), context.waitTimeouts)
            assertEquals(1, samples.size)
            var timeouts = 0
            samples.forEachTimeout { site, stage, timeout ->
                timeouts++
                assertEquals(GpuFenceSite.EXPORT_STAGE, site)
                assertEquals("TEST", stage)
                assertEquals(GpuFenceTimeout(deadline, result, lastElapsedNs), timeout)
            }
            assertEquals(1, timeouts)
        }
    }

    private class FenceContext(
        override val fenceAwaitSamples: GpuFenceAwaitSamples?,
        results: List<WaitResult> = listOf(WaitResult.TIMEOUT, WaitResult.SIGNALED, WaitResult.FAILED),
        override val fenceWaitTimeoutNanos: Long? = GpuFence.DEFAULT_TIMEOUT_NANOS,
        private val onWait: () -> Unit = {},
    ) : GpuResourceContext {
        val glFailure = IllegalStateException("fake GL failure")
        val waitTimeouts = mutableListOf<Long>()
        var deletions = 0
        var flushes = 0
        private val pendingResults = ArrayDeque(results)

        override val syncOperations = object : GpuSyncOperations {
            override fun createFence() = 1L
            override fun flush() { flushes++ }
            override fun clientWait(sync: Long, timeoutNanos: Long): WaitResult {
                waitTimeouts.add(timeoutNanos)
                onWait()
                return pendingResults.removeFirstOrNull() ?: WaitResult.TIMEOUT
            }
            override fun deleteFence(sync: Long) { deletions++ }
        }

        override fun requireOwnerThread() = Unit
        override fun requireCurrent() = Unit
        override fun checkGl(operation: String) { throw glFailure }
        override fun releaseResource(block: () -> Unit) = block()
    }
}
