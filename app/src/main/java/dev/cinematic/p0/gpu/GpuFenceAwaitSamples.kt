package dev.cinematic.p0.gpu

/** Names are fixed IDs in the measurement files. */
internal enum class GpuFenceSite {
    UNSPECIFIED,
    EXPORT_STAGE,
    EXPORT_SCAN_BAND,
    EXPORT_TONE_BAND,
    EXPORT_READBACK_BAND,
    EXPORT_QUANTILES,
    DIAGNOSTIC_READ,
    QUANTILE_WORKSPACE,
    NEAR_WHITE_COUNT,
    STAGE_CLEAR_READ,
    MESA_GOLDEN_READBACK,
}

internal enum class GpuFenceOutcome { SIGNALED, CANCELLED, FAILED, TIMED_OUT }

/** One route on the GL owner thread. All storage is allocated before entering that route. */
internal class GpuFenceAwaitSamples(capacity: Int) {
    private val owner = Thread.currentThread()
    private val sites = IntArray(capacity)
    private val stages = arrayOfNulls<String>(capacity)
    private val nanos = LongArray(capacity)
    private val outcomes = IntArray(capacity)
    var size = 0
        private set
    var dropped = 0L
        private set

    fun record(site: GpuFenceSite, stage: String?, elapsedNs: Long, outcome: GpuFenceOutcome) {
        // A wrong-thread await can fail its existing context check. Preserve that failure
        // and leave the owner-thread buffer untouched.
        if (Thread.currentThread() !== owner) return
        if (size == sites.size) {
            dropped++
            return
        }
        sites[size] = site.ordinal
        stages[size] = stage
        nanos[size] = elapsedNs
        outcomes[size] = outcome.ordinal
        size++
    }

    fun forEach(consume: (Int, GpuFenceSite, String?, Long, GpuFenceOutcome) -> Unit) {
        check(Thread.currentThread() === owner)
        repeat(size) { index ->
            consume(index, GpuFenceSite.entries[sites[index]], stages[index], nanos[index],
                GpuFenceOutcome.entries[outcomes[index]])
        }
    }
}
