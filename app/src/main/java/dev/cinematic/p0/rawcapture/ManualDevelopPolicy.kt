package dev.cinematic.p0.rawcapture

/** Caller-supplied observations; null means unconfirmed, never permission to start. */
internal data class ManualDevelopConditions(
    val foreground: Boolean? = null,
    val cameraSessionInUse: Boolean? = null,
    val recordingOrFinalizing: Boolean? = null,
    val rebindInProgress: Boolean? = null,
    val thermalAllowed: Boolean? = null,
    val storageAllowed: Boolean? = null,
    val rendererAvailable: Boolean? = null,
    val memoryBudgetConfirmed: Boolean? = null,
    // Separate OS-pressure observation for preview work. Full decode still has its own gate.
    val previewMemoryAvailable: Boolean? = null,
)

internal enum class ManualDevelopBlocker {
    FOREGROUND, CAMERA_SESSION, RECORDING_OR_FINALIZING, REBIND, THERMAL, STORAGE, RENDERER, MEMORY,
}

/** Admission only. This does not measure resources, run a renderer, or publish images. */
internal object ManualDevelopPolicy {
    fun previewConditions(conditions: ManualDevelopConditions) =
        conditions.copy(memoryBudgetConfirmed = conditions.previewMemoryAvailable)

    fun previewBlockers(conditions: ManualDevelopConditions) = blockers(previewConditions(conditions))

    /** A memory-pressure fluctuation cannot retroactively revoke an admitted attempt.
     * All other stop reasons, including unknown lifecycle/camera/thermal facts, remain active. */
    fun continuationBlockers(conditions: ManualDevelopConditions) = blockers(conditions) - ManualDevelopBlocker.MEMORY
    fun previewContinuationBlockers(conditions: ManualDevelopConditions) =
        continuationBlockers(previewConditions(conditions))
    fun blockers(conditions: ManualDevelopConditions): Set<ManualDevelopBlocker> = buildSet {
        if (conditions.foreground != true) add(ManualDevelopBlocker.FOREGROUND)
        if (conditions.cameraSessionInUse != false) add(ManualDevelopBlocker.CAMERA_SESSION)
        if (conditions.recordingOrFinalizing != false) add(ManualDevelopBlocker.RECORDING_OR_FINALIZING)
        if (conditions.rebindInProgress != false) add(ManualDevelopBlocker.REBIND)
        if (conditions.thermalAllowed != true) add(ManualDevelopBlocker.THERMAL)
        if (conditions.storageAllowed != true) add(ManualDevelopBlocker.STORAGE)
        if (conditions.rendererAvailable != true) add(ManualDevelopBlocker.RENDERER)
        if (conditions.memoryBudgetConfirmed != true) add(ManualDevelopBlocker.MEMORY)
    }
}
