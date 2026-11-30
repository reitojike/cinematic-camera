package dev.cinematic.p0.gpu

import dev.cinematic.p0.gpu.GpuSyncOperations.WaitResult
import java.util.concurrent.CancellationException

internal class GpuFence(private val egl: GpuResourceContext) : AutoCloseable {
    private val operations = egl.syncOperations
    private var sync: Long
    init {
        egl.requireCurrent()
        sync = operations.createFence()
        check(sync != 0L) { "glFenceSync failed" }
        operations.flush()
    }
    fun await(site: GpuFenceSite, stage: String?, shouldStop: () -> Boolean) =
        await(site, stage, stop = shouldStop)

    fun await(
        site: GpuFenceSite = GpuFenceSite.UNSPECIFIED,
        stage: String? = null,
        timeoutNanos: Long? = DEFAULT_TIMEOUT_NANOS,
        stop: () -> Boolean = { false },
    ) {
        val samples = egl.fenceAwaitSamples
        val start = if (samples != null) System.nanoTime() else 0L
        var outcome = GpuFenceOutcome.FAILED
        try {
            if (!awaitSignal(stop, timeoutNanos)) {
                outcome = GpuFenceOutcome.TIMED_OUT
                error("GPU fence wait timed out (site=$site, stage=$stage, timeoutNanos=$timeoutNanos)")
            }
            outcome = GpuFenceOutcome.SIGNALED
        } catch (cancelled: CancellationException) {
            outcome = GpuFenceOutcome.CANCELLED
            throw cancelled
        } finally {
            samples?.record(site, stage, System.nanoTime() - start, outcome)
        }
    }

    private fun awaitSignal(stop: () -> Boolean, timeoutNanos: Long?): Boolean {
        egl.requireCurrent()
        check(sync != 0L) { "GPU fence is closed" }
        val start = if (timeoutNanos != null) System.nanoTime() else 0L
        while (true) {
            if (stop()) throw CancellationException("GPU wait cancelled")
            val elapsed = if (timeoutNanos != null) System.nanoTime() - start else 0L
            if (timeoutNanos != null && elapsed >= timeoutNanos) return false
            val slice = if (timeoutNanos != null) minOf(WAIT_SLICE_NANOS, timeoutNanos - elapsed)
                else WAIT_SLICE_NANOS
            when (operations.clientWait(sync, slice)) {
                WaitResult.SIGNALED -> {
                    if (timeoutNanos == null || System.nanoTime() - start < timeoutNanos) return true
                    // Check cancellation before reporting that the deadline elapsed.
                }
                WaitResult.TIMEOUT -> Unit
                WaitResult.FAILED -> { egl.checkGl("glClientWaitSync"); error("glClientWaitSync failed") }
            }
        }
    }
    override fun close() {
        egl.requireOwnerThread()
        if (sync == 0L) return
        egl.releaseResource { operations.deleteFence(sync) }; sync = 0
    }

    private companion object {
        const val DEFAULT_TIMEOUT_NANOS = 10_000_000L
        const val WAIT_SLICE_NANOS = 1_000_000L
    }
}
