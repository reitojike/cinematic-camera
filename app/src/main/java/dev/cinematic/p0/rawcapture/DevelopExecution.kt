package dev.cinematic.p0.rawcapture

/** Common process admission; GPU input has a separate bounded owner alongside foreground export.
 * The serial develop queue holds no jobs, so release and stop need not reach it. */
internal object DevelopExecution {
    val coordinator = ManualDevelopCoordinator()
    private val manualStop = DevelopStopHook()
    private val gpuPreviewStop = DevelopStopHook()
    @Volatile private var queue: ManualDevelopQueue? = null
    @Synchronized fun attach(owner: ManualDevelopQueue) {
        check(queue == null || queue === owner) { "Retain the live process queue" }
        queue = owner
    }
    fun updateConditions(observations: ManualDevelopConditions) {
        val owner = queue
        if (owner == null) coordinator.updateConditions(observations) else owner.updateConditions(observations)
        stopRequestedOwners()
    }
    fun tryStartObserved(observations: ManualDevelopConditions) = coordinator.tryStartObserved(observations)
    fun tryStartPreviewObserved(observations: ManualDevelopConditions) = coordinator.tryStartPreviewObserved(observations)
    fun tryStartGpuInputPreviewObserved(observations: ManualDevelopConditions) =
        coordinator.tryStartGpuInputPreviewObserved(observations)
    fun reserveForegroundExport(owner: Any, observations: ManualDevelopConditions) = coordinator.reserveForegroundExport(owner, observations)
    fun tryStartForegroundExport(request: ManualDevelopCoordinator.ForegroundExportRequest, owner: Any,
        observations: ManualDevelopConditions) = coordinator.tryStartForegroundExport(request, owner, observations)
    fun stopForegroundExport(request: ManualDevelopCoordinator.ForegroundExportRequest) = coordinator.stopForegroundExport(request)
    fun abandonForegroundExport(request: ManualDevelopCoordinator.ForegroundExportRequest) {
        coordinator.abandonForegroundExport(request)
    }
    fun updateExportConditions(attempt: ManualDevelopCoordinator.Attempt, observations: ManualDevelopConditions) {
        coordinator.updateExportConditions(attempt, observations)
        manualStop.stopIfRequested(coordinator)
    }
    fun shouldStop(attempt: ManualDevelopCoordinator.Attempt) = coordinator.shouldStop(attempt)
    fun requestStop(attempt: ManualDevelopCoordinator.Attempt) {
        coordinator.requestStop(attempt)
        stopRequestedOwners()
    }
    fun registerStop(attempt: ManualDevelopCoordinator.Attempt, stop: () -> Unit) {
        manualStop.bind(attempt, stop)
        manualStop.stopIfRequested(coordinator) // Includes a capture reserved before registration.
    }
    fun registerGpuPreviewStop(attempt: ManualDevelopCoordinator.Attempt, stop: () -> Unit) {
        gpuPreviewStop.bind(attempt, stop)
        gpuPreviewStop.stopIfRequested(coordinator) // Includes stop/capture before registration.
    }
    fun completeAfterResourcesClosed(attempt: ManualDevelopCoordinator.Attempt): Boolean {
        manualStop.clear(attempt) // Clear before admitting a new identity, after caller's positive close.
        gpuPreviewStop.clear(attempt)
        return coordinator.completeAfterResourcesClosed(attempt)
    }
    fun reserveCapture() = run {
        (queue?.reserveCapture() ?: coordinator.reserveCapture()).also { stopRequestedOwners() }
    }
    /** A failing native cancellation must not prevent requesting stop from the other owner. */
    private fun stopRequestedOwners() {
        var failure: Throwable? = null
        try { manualStop.stopIfRequested(coordinator) } catch (error: Throwable) { failure = error }
        try { gpuPreviewStop.stopIfRequested(coordinator) }
        catch (error: Throwable) {
            val first = failure
            if (first == null) failure = error else if (first !== error) first.addSuppressed(error)
        }
        failure?.let { throw it }
    }
    fun releaseCapture(reservation: ManualDevelopCoordinator.CaptureReservation) {
        val owner = queue
        if (owner == null) coordinator.releaseCapture(reservation) else owner.releaseCapture(reservation)
    }
}
