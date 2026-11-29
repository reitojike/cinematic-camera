package dev.cinematic.p0.gpu

import dev.cinematic.p0.gpu.GpuFenceOutcome.*
import dev.cinematic.p0.gpu.GpuSyncOperations.WaitResult
import java.util.concurrent.CancellationException
import org.junit.Assert.assertEquals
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

            GpuFence(context).use { it.await(GpuFenceSite.EXPORT_STAGE, "TEST") }
            assertThrows(CancellationException::class.java) {
                GpuFence(context).use { it.await(GpuFenceSite.EXPORT_SCAN_BAND) { true } }
            }
            assertSame(context.glFailure, assertThrows(IllegalStateException::class.java) {
                GpuFence(context).use { it.await(GpuFenceSite.EXPORT_READBACK_BAND) }
            })
            assertThrows(CancellationException::class.java) {
                GpuFence(context).use { it.await(GpuFenceSite.EXPORT_SCAN_BAND) { true } }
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

    private class FenceContext(override val fenceAwaitSamples: GpuFenceAwaitSamples?) : GpuResourceContext {
        val glFailure = IllegalStateException("fake GL failure")
        val waitTimeouts = mutableListOf<Long>()
        var deletions = 0
        var flushes = 0
        private val results = ArrayDeque(listOf(WaitResult.TIMEOUT, WaitResult.SIGNALED, WaitResult.FAILED))

        override val syncOperations = object : GpuSyncOperations {
            override fun createFence() = 1L
            override fun flush() { flushes++ }
            override fun clientWait(sync: Long, timeoutNanos: Long): WaitResult {
                waitTimeouts.add(timeoutNanos)
                return results.removeFirst()
            }
            override fun deleteFence(sync: Long) { deletions++ }
        }

        override fun requireOwnerThread() = Unit
        override fun requireCurrent() = Unit
        override fun checkGl(operation: String) { throw glFailure }
        override fun releaseResource(block: () -> Unit) = block()
    }
}
