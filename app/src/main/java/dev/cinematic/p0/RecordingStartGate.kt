package dev.cinematic.p0

/** Main-thread state for one microphone permission round trip. */
internal class RecordingStartGate(
    private val nowMs: () -> Long,
    private val nowNs: () -> Long,
) {
    companion object {
        const val WAIT_MS = 2_000L
    }

    enum class Result { NONE, WAIT, RETRY, START }

    private enum class Host { BEFORE_PAUSE, AWAY, RETURNED }
    private var host = Host.BEFORE_PAUSE
    private var epoch: Int? = null
    private var granted = false
    private var frame = -1L
    private var openedNs = 0L
    private var deadline: Long? = null

    fun request(generation: Int) {
        epoch = generation
        host = Host.BEFORE_PAUSE
        granted = false
        deadline = null
    }

    fun permission(allowed: Boolean, realtime: Boolean, latestFrame: Long): Result {
        if (epoch == null || granted) return Result.NONE
        if (!allowed || !realtime || host == Host.BEFORE_PAUSE) return cancel()
        granted = true
        return open(latestFrame)
    }

    fun foreground(latestFrame: Long): Result {
        if (epoch == null || host != Host.AWAY) return Result.NONE
        host = Host.RETURNED
        return open(latestFrame)
    }

    fun background(): Result {
        if (epoch == null) return Result.NONE
        if (host == Host.RETURNED) return cancel()
        host = Host.AWAY
        return Result.NONE
    }

    private fun open(latestFrame: Long): Result {
        if (!granted || host != Host.RETURNED) return Result.NONE
        frame = latestFrame
        openedNs = nowNs()
        deadline = nowMs() + WAIT_MS
        return Result.WAIT
    }

    fun expire(): Result {
        val limit = deadline ?: return Result.NONE
        return if (nowMs() >= limit) cancel() else Result.NONE
    }

    fun sample(candidate: CaptureSample, canStart: () -> Boolean): Result {
        val expiration = expire()
        if (expiration != Result.NONE) return expiration
        if (deadline == null || candidate.epoch != epoch || candidate.frame <= frame ||
            (candidate.sensorTimestampNs ?: return Result.NONE) <= openedNs) return Result.NONE
        if (!canStart()) return Result.NONE
        cancel()
        return Result.START
    }

    fun cancel(): Result {
        if (epoch == null) return Result.NONE
        epoch = null
        deadline = null
        return Result.RETRY
    }
}
