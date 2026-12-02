package dev.cinematic.p0.gpu

import dev.cinematic.p0.gpu.GpuSyncOperations.WaitResult
import java.util.concurrent.CancellationException

internal class GpuFence(
    private val egl: GpuResourceContext,
    private val nanoTime: () -> Long = System::nanoTime,
) : AutoCloseable {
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
        timeoutNanos: Long? = egl.fenceWaitTimeoutNanos,
        stop: () -> Boolean = { false },
    ) {
        val samples = egl.fenceAwaitSamples
        val start = if (samples != null) nanoTime() else 0L
        var timeout: GpuFenceTimeout? = null
        var outcome = GpuFenceOutcome.FAILED
        try {
            timeout = awaitSignal(stop, timeoutNanos)
            if (timeout != null) {
                outcome = GpuFenceOutcome.TIMED_OUT
                error(
                    "GPU fence wait timed out (site=$site, stage=$stage, timeoutNanos=${timeout.timeoutNanos}, " +
                        "lastResult=${timeout.lastResult}, lastElapsedNs=${timeout.lastElapsedNs})",
                )
            }
            outcome = GpuFenceOutcome.SIGNALED
        } catch (cancelled: CancellationException) {
            outcome = GpuFenceOutcome.CANCELLED
            throw cancelled
        } finally {
            samples?.record(site, stage, nanoTime() - start, outcome, timeout)
        }
    }

    private fun awaitSignal(stop: () -> Boolean, timeoutNanos: Long?): GpuFenceTimeout? {
        egl.requireCurrent()
        check(sync != 0L) { "GPU fence is closed" }
        val start = if (timeoutNanos != null) nanoTime() else 0L
        var lastResult: WaitResult? = null
        var lastElapsedNs = 0L
        while (true) {
            if (stop()) throw CancellationException("GPU wait cancelled")
            val elapsed = if (timeoutNanos != null) nanoTime() - start else 0L
            if (timeoutNanos != null && elapsed >= timeoutNanos) {
                return GpuFenceTimeout(timeoutNanos, lastResult, lastElapsedNs.takeIf { lastResult != null })
            }
            val slice = if (timeoutNanos != null) minOf(WAIT_SLICE_NANOS, timeoutNanos - elapsed)
                else WAIT_SLICE_NANOS
            val result = operations.clientWait(sync, slice)
            lastElapsedNs = if (timeoutNanos != null) nanoTime() - start else 0L
            lastResult = result
            when (result) {
                WaitResult.SIGNALED -> {
                    if (timeoutNanos == null || lastElapsedNs < timeoutNanos) return null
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

    companion object {
        const val DEFAULT_TIMEOUT_NANOS = 100_000_000L
        private const val WAIT_SLICE_NANOS = 1_000_000L
    }
}
