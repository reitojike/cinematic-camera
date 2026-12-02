package dev.cinematic.p0.gpu.experimental

import dev.cinematic.p0.gpu.ComputePass
import dev.cinematic.p0.gpu.GPU_SHADER_IMAGE_ACCESS_BARRIER_BIT
import dev.cinematic.p0.gpu.GpuExecutionContext
import dev.cinematic.p0.gpu.GpuTexture
import dev.cinematic.p0.gpu.ShaderSource
import dev.cinematic.p0.gpu.TextureInput
import dev.cinematic.p0.gpu.constants.StageClearGlowV1

/** RGB 順の base 3面と、フレーム間で再利用する prepare の出力を借用する。 */
internal class PlanarGlow(
    private val egl: GpuExecutionContext,
    private val shaders: ShaderSource,
    private val resample: PlanarResample,
    private val programs: PlanarStagePrograms? = null,
) {
    fun render(
        base: List<GpuTexture>,
        bloom: GpuTexture,
        halation: GpuTexture,
        skinWeight: GpuTexture,
        strength: Double,
    ): PlanarResample.Result {
        require(base.size == 3)
        require(strength.isFinite() && strength in 0.0..1.0)
        val source = base.first()
        require(base.all { it.format == GpuTexture.Format.R32F })
        require(bloom.format == GpuTexture.Format.RGBA32F)
        require(halation.format == GpuTexture.Format.R32F && skinWeight.format == GpuTexture.Format.R32F)
        (base + listOf(bloom, halation, skinWeight)).forEach { texture ->
            texture.requireContext(egl)
            require(texture.width == source.width && texture.height == source.height)
            require(texture.memoryLedger === source.memoryLedger)
        }
        if (strength == 0.0) return PlanarResample.Result(base, ownsPlanes = false)

        val inputs = rgbInputs("s_base", base, 0) + listOf(
            TextureInput("s_bloom", bloom, 3),
            TextureInput("s_halation", halation, 4),
            TextureInput("s_skinWeight", skinWeight, 5),
        )
        val composeAmounts = listOf(
            "u_bloomAmount" to (StageClearGlowV1.BLOOM * strength).toFloat(),
            "u_halationAmount" to (StageClearGlowV1.HALATION * strength).toFloat(),
        )
        val diffusionAmount = (StageClearGlowV1.DIFFUSION * strength).toFloat()
        val glowed = pass("glow_compose", source, inputs, composeAmounts)
        if (diffusionAmount == 0f) return glowed
        glowed.use {
            resample.blur(it.planes, StageClearGlowV1.DIFFUSION_RADIUS).use { soft ->
                // 同寸で blur が glowed を借用する場合は diffusion が読み終わるまで保持する。
                if (soft.ownsPlanes) it.close()
                return pass(
                    "glow_diffusion", source, inputs + rgbInputs("s_soft", soft.planes, 6),
                    composeAmounts + ("u_diffusionAmount" to diffusionAmount),
                )
            }
        }
    }

    private fun rgbInputs(prefix: String, planes: List<GpuTexture>, firstUnit: Int): List<TextureInput> =
        listOf("Red", "Green", "Blue").mapIndexed { channel, suffix ->
            TextureInput(prefix + suffix, planes[channel], firstUnit + channel)
        }

    private fun pass(
        name: String,
        source: GpuTexture,
        inputs: List<TextureInput>,
        amounts: List<Pair<String, Float>>,
    ): PlanarResample.Result {
        val outputs = mutableListOf<GpuTexture>()
        val commands = egl.passOperations
        val path = "experimental/compute/$name.comp"
        try {
            repeat(3) { outputs += source.createSibling() }
            withPlanarStageProgram(egl, shaders, programs, path) { program ->
                if (source.pool != null) commands.memoryBarrier(GPU_SHADER_IMAGE_ACCESS_BARRIER_BIT)
                egl.passes().run(
                    ComputePass(
                        program,
                        inputs,
                        groupsX = (source.width + 7) / 8,
                        groupsY = (source.height + 7) / 8,
                        uniforms = {
                            amounts.forEach { (uniform, amount) ->
                                val location = program.uniformLocation(uniform)
                                check(location >= 0) { "Missing Glow uniform $uniform" }
                                commands.uniform1f(location, amount)
                            }
                        },
                        bindResources = {
                            outputs.forEachIndexed { unit, plane ->
                                commands.bindWriteImage2d(unit, plane.textureId, plane.format.internalFormat)
                            }
                        },
                        // 既定 barrier が次の blur 軸や sampler 読み取りに書き込みを公開する。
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
