package dev.cinematic.p0.gpu.experimental

import dev.cinematic.p0.gpu.GpuTexture

/** Starting at prepared Glow input, with preparation outside the frame. */
internal class PlanarFullPath(
    private val glow: PlanarGlow,
    private val mist: PlanarMist,
    private val orton: PlanarOrton,
    private val finishPrograms: PlanarFinishPrograms,
) {
    fun render(
        base: List<GpuTexture>,
        bloom: GpuTexture,
        halation: GpuTexture,
        skin: GpuTexture,
        strength: Double,
    ): PlanarResample.Result {
        require(strength > 0.0)
        val rgbaGlow = glow.render(base, bloom, halation, skin, strength).use { result ->
            PlanarFinishExperiment.borrow(result, finishPrograms).use { it.export() }
        }
        val mistResult = rgbaGlow.use { mist.render(it, skin, strength) }
        val output = mistResult.use { orton.render(checkNotNull(it.planar).planes, skin, it.amount) }
        try {
            PlanarFinishExperiment.borrow(output, finishPrograms).use { it.render(strength) }
            return output
        } catch (failure: Throwable) {
            runCatching { output.close() }.exceptionOrNull()?.let(failure::addSuppressed)
            throw failure
        }
    }
}
