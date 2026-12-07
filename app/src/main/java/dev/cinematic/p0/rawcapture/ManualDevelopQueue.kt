package dev.cinematic.p0.rawcapture

import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor

/**
 * One process owner and one serial IO executor for the cold-process startup task and manual-original saves.
 * No UI/capture-thread IO and no implicit retry loop. requestStop/reserveCapture bypass this executor and
 * touch only the coordinator's short lock. There are no develop jobs: the automatic path and the retired
 * 1024 manual/private-trial jobs were removed, so this owner never renders or publishes by itself.
 */
internal class ManualDevelopQueue(
    private val io: Executor,
    private val admission: ManualDevelopCoordinator,
) {
    private var restoreStarted = false // IO owner only.
    private var initializationHeld = false // A failed startup task must not admit later IO.

    fun reserveCapture(): ManualDevelopCoordinator.CaptureReservation = admission.reserveCapture()
    fun releaseCapture(reservation: ManualDevelopCoordinator.CaptureReservation) = admission.releaseCapture(reservation)
    fun requestStop() = admission.requestStop()
    fun updateConditions(conditions: ManualDevelopConditions) = admission.updateConditions(conditions)

    /**
     * Enqueue before exposing the owner: the first IO task, ahead of every later IO, and other IO is refused
     * while it runs. A failure keeps the owner held, so later manual-original IO is refused.
     */
    fun restore(startup: () -> Unit): CompletableFuture<Unit> = onIo {
        check(!restoreStarted) { "Develop owner already initialized" }
        restoreStarted = true
        initializationHeld = true
        startup()
        initializationHeld = false
    }

    /** Manual-original saves share this serial owner. */
    internal fun <T> manualOriginalIo(action: () -> T): CompletableFuture<T> = onIo {
        check(!initializationHeld) { "Develop startup is held" }
        action()
    }

    private fun <T> onIo(action: () -> T): CompletableFuture<T> {
        val future = CompletableFuture<T>()
        try { io.execute { try {
            val value = action()
            if (!future.complete(value) && value is java.io.Closeable) value.close()
        } catch (t: Throwable) { future.completeExceptionally(t) } } }
        catch (t: Throwable) { future.completeExceptionally(t) }
        return future
    }
}
