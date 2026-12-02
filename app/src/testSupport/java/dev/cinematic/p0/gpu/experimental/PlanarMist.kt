package dev.cinematic.p0.gpu.experimental

import dev.cinematic.p0.gpu.ComputePass
import dev.cinematic.p0.gpu.GPU_SHADER_IMAGE_ACCESS_BARRIER_BIT
import dev.cinematic.p0.gpu.GpuExecutionContext
import dev.cinematic.p0.gpu.GpuTexture
import dev.cinematic.p0.gpu.ShaderSource
import dev.cinematic.p0.gpu.TextureInput
import dev.cinematic.p0.gpu.constants.StageClearMistV1
import dev.cinematic.p0.gpu.look.StageClearMistGpu
import dev.cinematic.p0.gpu.resample.GpuResample
import dev.cinematic.p0.raw.StageClearBlur

/** Glow と skinWeight を借用し、非ゼロ強度のときだけ Orton 用の3面を所有する。 */
internal class PlanarMist(
    private val egl: GpuExecutionContext,
    private val shaders: ShaderSource,
    private val resample: PlanarResample,
    private val programs: PlanarStagePrograms? = null,
) {
    class Result internal constructor(
        val glowed: GpuTexture,
        val amount: Double,
        val skinWeight: GpuTexture,
        val planar: PlanarResample.Result?,
    ) : AutoCloseable {
        // planar が null のとき出力画像は借用した glowed そのもの。
        override fun close() { planar?.close() }
    }

    fun render(
        glowed: GpuTexture,
        skinWeight: GpuTexture,
        strength: Double,
        autoStrength: Double = StageClearMistGpu.autoStrength(glowed),
    ): Result {
        glowed.requireContext(egl)
        skinWeight.requireContext(egl)
        require(glowed.format == GpuTexture.Format.RGBA32F && skinWeight.format == GpuTexture.Format.R32F)
        require(skinWeight.width == glowed.width && skinWeight.height == glowed.height)
        require(skinWeight.memoryLedger === glowed.memoryLedger)
        require(strength.isFinite() && strength in 0.0..1.0)
        require(autoStrength.isFinite() && autoStrength in 0.0..1.0)
        val amount = autoStrength * strength
        if (strength == 0.0) return Result(glowed, amount, skinWeight, null)

        val glowInput = TextureInput("s_glowed", glowed, 0)
        val kernels = StageClearMistV1.KERNELS
        check(kernels.size == 2) { "Mist shader must match every declared kernel" }
        val output = pass("mist_source", glowed, listOf(glowInput)).use { source ->
            horizontalHalo(source.planes, kernels[0].first).use { first ->
                horizontalHalo(source.planes, kernels[1].first).use { second ->
                    // 両方が別画像なら合成前に source を返却できる。同寸の halo は source を借用する。
                    if (first.ownsPlanes && second.ownsPlanes) source.close()
                    val inputs = listOf(glowInput, TextureInput("s_skinWeight", skinWeight, 1)) +
                        haloInputs(first.planes, 0, glowed.height) + haloInputs(second.planes, 1, glowed.height)
                    pass("mist_compose", glowed, inputs, amount.toFloat())
                }
            }
        }
        return Result(glowed, amount, skinWeight, output)
    }

    private fun horizontalHalo(source: List<GpuTexture>, radius: Double): PlanarResample.Result {
        val image = source.first()
        val (width, height) = StageClearBlur.reducedSize(image.width, image.height, radius)
        val reduced = resample.reduce(source, width, height)
        val horizontal = try {
            resample.upsample(reduced.planes, image.width, height)
        } catch (failure: Throwable) {
            runCatching { reduced.close() }.exceptionOrNull()?.let(failure::addSuppressed)
            throw failure
        }
        // 横軸が同寸なら縮小結果の所有権をそのまま引き継ぐ。
        if (!horizontal.ownsPlanes) return reduced
        try {
            reduced.close()
        } catch (failure: Throwable) {
            runCatching { horizontal.close() }.exceptionOrNull()?.let(failure::addSuppressed)
            throw failure
        }
        return horizontal
    }

    private fun haloInputs(planes: List<GpuTexture>, index: Int, outputHeight: Int): List<TextureInput> {
        val weights: GpuResample.Weights = resample.bilinearWeights(planes.first().height, outputHeight)
        val unit = 2 + index * 5
        return listOf("Red", "Green", "Blue").mapIndexed { channel, suffix ->
            TextureInput("s_halo$index$suffix", planes[channel], unit + channel)
        } + listOf(
            TextureInput("s_weights$index", weights.values, unit + 3),
            TextureInput("s_first$index", weights.first, unit + 4),
        )
    }

    private fun pass(
        name: String,
        source: GpuTexture,
        inputs: List<TextureInput>,
        amount: Float? = null,
    ): PlanarResample.Result {
        val outputs = mutableListOf<GpuTexture>()
        val commands = egl.passOperations
        val path = "experimental/compute/$name.comp"
        try {
            repeat(3) { outputs += source.createSibling(format = GpuTexture.Format.R32F) }
            withPlanarStageProgram(egl, shaders, programs, path) { program ->
                if (source.pool != null) commands.memoryBarrier(GPU_SHADER_IMAGE_ACCESS_BARRIER_BIT)
                egl.passes().run(
                    ComputePass(
                        program,
                        inputs,
                        groupsX = (source.width + 7) / 8,
                        groupsY = (source.height + 7) / 8,
                        uniforms = { amount?.let { commands.uniform1f(program.uniformLocation("u_amount"), it) } },
                        bindResources = {
                            outputs.forEachIndexed { unit, plane ->
                                commands.bindWriteImage2d(unit, plane.textureId, plane.format.internalFormat)
                            }
                        },
                        // 既定 barrier で次の sampler / image / FBO 読み取りに公開する。
                    ),
                )
            }
            return PlanarResample.Result(outputs, ownsPlanes = true)
        } catch (failure: Throwable) {
            outputs.asReversed().forEach { runCatching { it.close() }.exceptionOrNull()?.let(failure::addSuppressed) }
            throw failure
        }
    }
}
