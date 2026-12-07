package dev.cinematic.p0.photoroll

import dev.cinematic.p0.rawcapture.ManualDevelopConditions
import dev.cinematic.p0.rawcapture.ManualDevelopCoordinator
import dev.cinematic.p0.rawcapture.DevelopExecution

/** Main-thread camera owner. Reserve before CameraX lifecycle resumes; never wait for a worker. */
internal class PhotoRollCameraPriority(
    private val reserve: () -> ManualDevelopCoordinator.CaptureReservation = DevelopExecution::reserveCapture,
    private val release: (ManualDevelopCoordinator.CaptureReservation) -> Unit = DevelopExecution::releaseCapture,
    private val invalidate: () -> Unit = { DevelopExecution.updateConditions(ManualDevelopConditions()) },
) {
    private var reservation: ManualDevelopCoordinator.CaptureReservation? = null
    fun starting() { if (reservation == null) reservation = reserve() }
    fun background() {
        val owned = reservation ?: return
        // Drop the old allowed snapshot BEFORE removing this priority window.
        invalidate()
        release(owned)
        reservation = null
    }
}
