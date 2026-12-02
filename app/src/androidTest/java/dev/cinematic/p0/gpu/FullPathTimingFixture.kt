package dev.cinematic.p0.gpu

import dev.cinematic.p0.gpu.experimental.PlanarFinishPrograms
import dev.cinematic.p0.gpu.experimental.PlanarFullPath
import dev.cinematic.p0.gpu.experimental.PlanarGlow
import dev.cinematic.p0.gpu.experimental.PlanarMist
import dev.cinematic.p0.gpu.experimental.PlanarOrton
import dev.cinematic.p0.gpu.experimental.PlanarResample
import dev.cinematic.p0.gpu.experimental.PlanarStagePrograms
import dev.cinematic.p0.gpu.look.StageClearFinishGpu
import dev.cinematic.p0.gpu.look.StageClearGlowGpu
import dev.cinematic.p0.gpu.look.StageClearMistGpu
import dev.cinematic.p0.gpu.resample.GpuResample
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** The same prepared fields and RGB values feed both implementations. */
internal class FullPathTimingFixture(
    private val egl: GpuExecutionContext,
    private val ledger: GpuMemoryLedger,
    private val pool: GpuTexturePool,
    private val width: Int,
    private val height: Int,
) {
    private fun base(pixel: Int, channel: Int): Float =
        ((pixel % width * (23 + channel) + pixel / width * (41 - channel) + channel * 53) % 271 - 24) / 191f

    private fun texture(format: GpuTexture.Format, value: (Int) -> Float): GpuTexture {
        val data = ByteBuffer.allocateDirect(width * height * format.bytesPerPixel)
            .order(ByteOrder.nativeOrder()).asFloatBuffer()
        repeat(data.capacity()) { data.put(value(it)) }
        data.flip()
        val output = GpuTexture.create(egl, ledger, width, height, format, pool)
        try {
            output.upload(data)
            return output
        } catch (failure: Throwable) {
            runCatching { output.close() }.exceptionOrNull()?.let(failure::addSuppressed)
            throw failure
        }
    }

    fun compute(shaders: ShaderSource, block: (() -> PlanarResample.Result) -> Unit) {
        egl.shaders().compute("analysis/count_near_white.comp")
        val planes = mutableListOf<GpuTexture>()
        try {
            repeat(3) { channel -> planes += texture(GpuTexture.Format.R32F) { base(it, channel) } }
            fields { bloom, halation, skin ->
                PlanarFinishPrograms.open(egl, shaders).use { finish ->
                    PlanarStagePrograms(egl, shaders).use { stages ->
                        PlanarResample(egl, ledger, shaders, pool).use { resample ->
                            val path = PlanarFullPath(
                                PlanarGlow(egl, shaders, resample, stages),
                                PlanarMist(egl, shaders, resample, stages),
                                PlanarOrton(egl, shaders, resample, stages),
                                finish,
                            )
                            block { path.render(planes, bloom, halation, skin, STRENGTH) }
                        }
                    }
                }
            }
        } finally {
            planes.asReversed().forEach { it.close() }
        }
    }

    fun fragment(block: (() -> GpuTexture) -> Unit) {
        val shaders = egl.shaders()
        for (name in listOf(
            "glow_compose", "glow_diffusion", "mist_source", "mist_compose",
            "orton_prepare", "orton_mix", "orton_protect", "character", "skin_chroma_cap", "shoulder",
        )) {
            shaders.fragment("look/$name.frag")
        }
        shaders.fragment("common/upsample_axis.frag")
        shaders.compute("analysis/reduce_rgb.comp")
        shaders.compute("analysis/count_near_white.comp")
        texture(GpuTexture.Format.RGBA32F) {
            if (it % 4 == 3) 1f else base(it / 4, it % 4)
        }.use { base ->
            fields { bloom, halation, skin ->
                GpuResample(egl, ledger, pool).use { resample ->
                    StageClearGlowGpu.Prepared(base, resample, skin, bloom, halation) {}.use { prepared ->
                        StageClearFinishGpu(egl, ledger, resample, ownsResample = false).use { finish ->
                            block {
                                val mist = prepared.render(STRENGTH).use { glowed ->
                                    StageClearMistGpu.render(glowed, skin, STRENGTH, resample)
                                }
                                mist.image.use { finish.render(mist, STRENGTH) }
                            }
                        }
                    }
                }
            }
        }
    }

    private inline fun fields(block: (GpuTexture, GpuTexture, GpuTexture) -> Unit) {
        texture(GpuTexture.Format.RGBA32F) {
            val channel = it % 4
            if (channel == 3) 1f else ((it / 4 * (7 + channel) + channel * 3) % 29) / 20f
        }.use { bloom ->
            texture(GpuTexture.Format.R32F) { (it % 13) / 9f }.use { halation ->
                texture(GpuTexture.Format.R32F) { (it % 9) / 8f }.use { skin ->
                    block(bloom, halation, skin)
                }
            }
        }
    }

    private companion object {
        const val STRENGTH = 0.5
    }
}
