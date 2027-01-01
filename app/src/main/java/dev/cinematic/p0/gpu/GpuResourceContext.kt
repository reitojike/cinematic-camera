package dev.cinematic.p0.gpu

/** Ownership and current-context checks used by context-owned GPU programs and fences. */
internal interface GpuResourceContext {
    val fenceWaitTimeoutNanos: Long? get() = GpuFence.DEFAULT_TIMEOUT_NANOS
    val fenceAwaitSamples: GpuFenceAwaitSamples? get() = null
    val syncOperations: GpuSyncOperations
    fun requireOwnerThread()
    fun requireCurrent()
    fun checkGl(operation: String)

    /** Run explicit deletion only while a live context still owns its GL names. */
    fun releaseResource(block: () -> Unit)
}

/** Limits read once while the newly created GL context is current. */
internal data class GpuLimits(
    val maxTextureSize: Int,
    val maxTextureUnits: Int,
    val maxFragmentOutputs: Int,
    val maxComputeGroupsX: Int,
    val maxComputeGroupsY: Int,
    val maxComputeGroupsZ: Int,
)

/** Execution services borrowed from the same owner as textures and programs. */
internal interface GpuExecutionContext : GpuResourceContext {
    val limits: GpuLimits
    val passOperations: GpuPassOperations
    val textureOperations: GpuTextureOperations
    val pixelTransferOperations: GpuPixelTransferOperations
    val ssboOperations: GpuSsboOperations
    fun capabilities(): GlCapabilities.Result

    // These services are closed by the context owner.
    fun shaders(): ShaderLibrary
    fun passes(): PassGraph
}
