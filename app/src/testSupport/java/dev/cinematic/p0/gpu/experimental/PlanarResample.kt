package dev.cinematic.p0.gpu.experimental

import dev.cinematic.p0.gpu.ComputePass
import dev.cinematic.p0.gpu.GPU_SHADER_IMAGE_ACCESS_BARRIER_BIT
import dev.cinematic.p0.gpu.GpuExecutionContext
import dev.cinematic.p0.gpu.GpuMemoryLedger
import dev.cinematic.p0.gpu.GpuProgram
import dev.cinematic.p0.gpu.GpuTexture
import dev.cinematic.p0.gpu.GpuTexturePool
import dev.cinematic.p0.gpu.ShaderSource
import dev.cinematic.p0.gpu.TextureInput
import dev.cinematic.p0.gpu.resample.GpuResample
import dev.cinematic.p0.gpu.resample.GpuResampleFilter
import dev.cinematic.p0.raw.StageClearBlur

/** 同じ GL context で使い、写真を閉じる際に係数表とプログラムを解放する。 */
internal class PlanarResample(
    private val egl: GpuExecutionContext,
    private val ledger: GpuMemoryLedger,
    shaderSource: ShaderSource,
    private val pool: GpuTexturePool? = null,
) : AutoCloseable {
    private val program: GpuProgram = egl.shaders().computeSource(SHADER, shaderSource.expand(SHADER))
    private val coefficients = GpuResample(egl, ledger, pool)
    private var closed = false

    /** [planes] は RGB 順。借用結果の close は入力を解放しない。 */
    class Result internal constructor(val planes: List<GpuTexture>, val ownsPlanes: Boolean) : AutoCloseable {
        override fun close() {
            if (ownsPlanes) closePlanes(planes)
        }
    }

    fun reduce(input: List<GpuTexture>, width: Int, height: Int): Result {
        requireInput(input)
        return resize(input, width, height, GpuResampleFilter.BOX)
    }

    fun upsample(input: List<GpuTexture>, width: Int, height: Int): Result {
        requireInput(input)
        return resize(input, width, height, GpuResampleFilter.BILINEAR)
    }

    /** 縦軸を合成内で評価するパスへ、キャッシュが所有する係数を貸し出す。 */
    fun bilinearWeights(input: Int, output: Int): GpuResample.Weights {
        egl.requireCurrent()
        check(!closed) { "Planar resampler is closed" }
        return coefficients.weights(input, output, GpuResampleFilter.BILINEAR)
    }

    fun blur(input: List<GpuTexture>, radiusFraction: Double): Result {
        requireInput(input)
        val source = input.first()
        val (width, height) = StageClearBlur.reducedSize(source.width, source.height, radiusFraction)
        return resize(input, width, height, GpuResampleFilter.BOX).use { reduced ->
            resize(reduced.planes, source.width, source.height, GpuResampleFilter.BILINEAR)
        }
    }

    private fun requireInput(input: List<GpuTexture>) {
        egl.requireCurrent()
        check(!closed) { "Planar resampler is closed" }
        require(input.size == 3)
        val source = input.first()
        input.forEach {
            it.requireContext(egl)
            require(it.memoryLedger === ledger && it.format == GpuTexture.Format.R32F)
            require(it.width == source.width && it.height == source.height)
        }
    }

    private fun resize(input: List<GpuTexture>, width: Int, height: Int, filter: GpuResampleFilter): Result {
        require(width > 0 && height > 0 && width.toLong() * height <= Int.MAX_VALUE)
        val source = input.first()
        val heightCut = source.height.toLong() - height
        val widthCut = source.width.toLong() - width
        val verticalFirst = heightCut > 0 && heightCut > 2 * widthCut
        val intermediate = axis(input, if (verticalFirst) height else width, !verticalFirst, filter)
        val output = try {
            axis(intermediate, if (verticalFirst) width else height, verticalFirst, filter)
        } catch (failure: Throwable) {
            if (intermediate !== input) closePlanes(intermediate, failure)
            throw failure
        }
        if (intermediate !== input && intermediate !== output) {
            try {
                closePlanes(intermediate)
            } catch (failure: Throwable) {
                closePlanes(output, failure)
                throw failure
            }
        }
        return Result(output, output !== input)
    }

    private fun axis(
        input: List<GpuTexture>,
        size: Int,
        horizontal: Boolean,
        filter: GpuResampleFilter,
    ): List<GpuTexture> {
        val source = input.first()
        val oldSize = if (horizontal) source.width else source.height
        if (oldSize == size) return input
        val width = if (horizontal) size else source.width
        val height = if (horizontal) source.height else size
        val weights = coefficients.weights(oldSize, size, filter)
        val output = mutableListOf<GpuTexture>()
        val commands = egl.passOperations
        try {
            repeat(3) { output += GpuTexture.create(egl, ledger, width, height, GpuTexture.Format.R32F, pool) }
            // プールから戻った画像を前のパスが読んでいる場合に備える。
            if (pool != null) commands.memoryBarrier(GPU_SHADER_IMAGE_ACCESS_BARRIER_BIT)
            egl.passes().run(
                ComputePass(
                    program,
                    listOf(
                        TextureInput("s_red", input[0], 0),
                        TextureInput("s_green", input[1], 1),
                        TextureInput("s_blue", input[2], 2),
                        TextureInput("s_weights", weights.values, 3),
                        TextureInput("s_first", weights.first, 4),
                    ),
                    groupsX = if (horizontal) height else width,
                    uniforms = {
                        commands.uniform1i(program.uniformLocation("u_horizontal"), if (horizontal) 1 else 0)
                        commands.uniform2i(program.uniformLocation("u_outputSize"), width, height)
                    },
                    bindResources = {
                        output.forEachIndexed { unit, plane ->
                            commands.bindWriteImage2d(unit, plane.textureId, plane.format.internalFormat)
                        }
                    },
                    // ComputePass の既定 barrier は次の軸と合成の sampler・image 読み取りを含む。
                ),
            )
            return output
        } catch (failure: Throwable) {
            closePlanes(output, failure)
            throw failure
        }
    }

    override fun close() {
        egl.requireOwnerThread()
        if (closed) return
        closed = true
        try {
            coefficients.close()
        } finally {
            program.close()
        }
    }

    private companion object {
        const val SHADER = "experimental/compute/resample_planes.comp"

        fun closePlanes(planes: List<GpuTexture>, cause: Throwable? = null) {
            var failure = cause
            for (plane in planes.asReversed()) {
                try {
                    plane.close()
                } catch (error: Throwable) {
                    val previous = failure
                    if (previous == null) failure = error else previous.addSuppressed(error)
                }
            }
            if (cause == null) failure?.let { throw it }
        }
    }
}
