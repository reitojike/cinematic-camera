package dev.cinematic.p0.rawcapture

/** Short identity lock only. Native cancellation runs outside it and never releases admission. */
internal class DevelopStopHook {
    private data class Binding(val attempt: ManualDevelopCoordinator.Attempt, val stop: () -> Unit)
    private var binding: Binding? = null
    @Synchronized fun bind(attempt: ManualDevelopCoordinator.Attempt, stop: () -> Unit) {
        check(binding == null || binding?.attempt === attempt)
        binding = Binding(attempt, stop)
    }
    fun stopIfRequested(coordinator: ManualDevelopCoordinator) {
        val current = synchronized(this) { binding }
        if (current != null && coordinator.shouldStop(current.attempt)) current.stop()
    }
    @Synchronized fun clear(attempt: ManualDevelopCoordinator.Attempt) {
        if (binding?.attempt === attempt) binding = null
    }
}
