package dev.cinematic.p0.gpu.experimental

import dev.cinematic.p0.gpu.ComputePass
import dev.cinematic.p0.gpu.GPU_SHADER_IMAGE_ACCESS_BARRIER_BIT
import dev.cinematic.p0.gpu.GpuExecutionContext
import dev.cinematic.p0.gpu.GpuTexture
import dev.cinematic.p0.gpu.ShaderSource
import dev.cinematic.p0.gpu.TextureInput
import dev.cinematic.p0.gpu.constants.StageClearOrtonV1

/** MIST と skinWeight を借用する。resample は呼出側が同じ context・台帳で用意する。 */
internal class PlanarOrton(
    private val egl: GpuExecutionContext,
    private val shaders: ShaderSource,
    private val resample: PlanarResample,
    private val programs: PlanarStagePrograms? = null,
) {
    /** amount が 0 の場合は MIST を借用し、それ以外は新しい3面を返す。 */
    fun render(mist: List<GpuTexture>, skinWeight: GpuTexture, amount: Double): PlanarResample.Result {
        egl.requireCurrent()
        require(amount.isFinite() && amount in 0.0..1.0)
        require(mist.size == 3)
        val source = mist.first()
        (mist + skinWeight).forEach { texture ->
            texture.requireContext(egl)
            require(texture.memoryLedger === source.memoryLedger && texture.format == GpuTexture.Format.R32F)
            require(texture.width == source.width && texture.height == source.height)
        }
        if (amount == 0.0) return PlanarResample.Result(mist, ownsPlanes = false)

        val mistInputs = rgbInputs("s_mist", mist, 0)
        val mixed = blurBright(source, mistInputs).use { soft ->
            pass("orton_mix", source, mistInputs + rgbInputs("s_soft", soft.planes, 3))
        }
        return mixed.use {
            pass(
                "orton_protect", source,
                mistInputs + rgbInputs("s_mixed", it.planes, 3) + TextureInput("s_skinWeight", skinWeight, 6),
                amount.toFloat(),
            )
        }
    }

    private fun blurBright(source: GpuTexture, mistInputs: List<TextureInput>): PlanarResample.Result {
        val bright = pass("orton_prepare", source, mistInputs)
        try {
            val soft = resample.blur(bright.planes, StageClearOrtonV1.RADIUS)
            // 全軸が同寸なら bright が soft の実体なので、mix まで保持する。
            if (!soft.ownsPlanes) return bright
            try {
                bright.close()
            } catch (failure: Throwable) {
                runCatching { soft.close() }.exceptionOrNull()?.let(failure::addSuppressed)
                throw failure
            }
            return soft
        } catch (failure: Throwable) {
            runCatching { bright.close() }.exceptionOrNull()?.let(failure::addSuppressed)
            throw failure
        }
    }

    private fun pass(
        name: String,
        source: GpuTexture,
        inputs: List<TextureInput>,
        amount: Float? = null,
    ): PlanarResample.Result {
        val path = "experimental/compute/$name.comp"
        val outputs = mutableListOf<GpuTexture>()
        val commands = egl.passOperations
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
                            amount?.let { commands.uniform1f(program.uniformLocation("u_amount"), it) }
                        },
                        bindResources = {
                            outputs.forEachIndexed { unit, plane ->
                                commands.bindWriteImage2d(unit, plane.textureId, plane.format.internalFormat)
                            }
                        },
                        // 既定の barrier で次の sampler / image / FBO 読み取りに公開する。
                    ),
                )
            }
            return PlanarResample.Result(outputs, ownsPlanes = true)
        } catch (failure: Throwable) {
            outputs.asReversed().forEach { runCatching { it.close() }.exceptionOrNull()?.let(failure::addSuppressed) }
            throw failure
        }
    }

    private fun rgbInputs(prefix: String, planes: List<GpuTexture>, firstUnit: Int): List<TextureInput> =
        listOf("Red", "Green", "Blue").mapIndexed { channel, suffix ->
            TextureInput(prefix + suffix, planes[channel], firstUnit + channel)
        }
}
