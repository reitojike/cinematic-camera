package dev.cinematic.p0.gpu.experimental

import android.opengl.GLES32
import dev.cinematic.p0.gpu.ComputePass
import dev.cinematic.p0.gpu.GPU_SHADER_IMAGE_ACCESS_BARRIER_BIT
import dev.cinematic.p0.gpu.GpuExecutionContext
import dev.cinematic.p0.gpu.GpuProgram
import dev.cinematic.p0.gpu.GpuStagePoint
import dev.cinematic.p0.gpu.GpuTexture
import dev.cinematic.p0.gpu.GpuTexturePool
import dev.cinematic.p0.gpu.ShaderSource
import dev.cinematic.p0.gpu.TextureInput
import dev.cinematic.p0.gpu.constants.StageClearCharacterV1
import kotlin.math.max
import kotlin.math.min

/**
 * #320 の計時用に、固定 compute shader を一度だけコンパイル・リンクして保持する。
 * fragment 側の `ShaderLibrary.fragment()` キャッシュと条件を揃え、計測区間からコンパイルを外す。
 * 呼出側が所有し、計測が終わったら close する。export は CX を測る場合だけ作る。
 */
internal class PlanarFinishPrograms private constructor(
    private val egl: GpuExecutionContext,
    internal val import: GpuProgram,
    internal val character: GpuProgram,
    internal val skinChromaCap: GpuProgram,
    internal val shoulder: GpuProgram,
    private val exportProgram: GpuProgram?,
) : AutoCloseable {
    private var closed = false
    internal val export: GpuProgram get() = checkNotNull(exportProgram) { "Programs were opened without export" }

    internal fun requireOpen(context: GpuExecutionContext) {
        check(!closed) { "Planar finish programs are closed" }
        check(context === egl) { "Planar finish programs belong to another context" }
    }

    override fun close() {
        egl.requireOwnerThread()
        if (closed) return
        val programs = listOfNotNull(import, character, skinChromaCap, shoulder, exportProgram)
        val failures = programs.mapNotNull { program -> runCatching { program.close() }.exceptionOrNull() }
        if (failures.isNotEmpty()) {
            failures.drop(1).forEach(failures[0]::addSuppressed)
            throw failures[0]
        }
        closed = true
    }

    companion object {
        fun open(egl: GpuExecutionContext, shaderSource: ShaderSource, includeExport: Boolean = true): PlanarFinishPrograms {
            egl.requireCurrent()
            val opened = mutableListOf<GpuProgram>()
            fun compile(shader: String): GpuProgram {
                val path = "experimental/compute/$shader"
                return egl.shaders().computeSource(path, shaderSource.expand(path)).also { opened += it }
            }
            try {
                return PlanarFinishPrograms(
                    egl,
                    compile("import.comp"),
                    compile("character.comp"),
                    compile("skin_chroma_cap.comp"),
                    compile("shoulder.comp"),
                    if (includeExport) compile("export.comp") else null,
                )
            } catch (failure: Throwable) {
                opened.asReversed().forEach { runCatching { it.close() }.exceptionOrNull()?.let(failure::addSuppressed) }
                throw failure
            }
        }
    }
}

/**
 * #320 の限定実験。RGB 3面の ORTON に Character → skin cap → shoulder を適用する。
 * [renderOrton] では import した MIST から Orton を先に適用する。
 *
 * プログラムは [PlanarFinishPrograms] から借用する（計時ではコンパイルを計測区間の外に置く）。
 * 3面は pool があればそこから借り、close で pool へ返す（fragment 側の createSibling と同じ扱い）。
 */
internal class PlanarFinishExperiment private constructor(
    private val egl: GpuExecutionContext,
    private val programs: PlanarFinishPrograms,
    private val ownsPrograms: Boolean,
    private var planes: List<GpuTexture>,
    /** このインスタンスの import と固定3工程中に実際の台帳で観測した最大値。 */
    val peakLedgerBytes: Long,
    private val ownsPlanes: Boolean = true,
) : AutoCloseable {
    private var closed = false
    private var rendered = false
    val width: Int get() = planes[0].width
    val height: Int get() = planes[0].height

    /** tap の3面は借用。tap が失敗した場合も呼出側の use で全3面を解放する。再実行不可。 */
    fun render(strength: Double, tap: (GpuStagePoint, List<GpuTexture>) -> Unit = { _, _ -> }) {
        beginRender(strength)
        renderTail(strength, tap)
    }

    /** skinWeight は借用。非ゼロの Orton が返す新しい3面を引き継ぎ、その場で tail を処理する。 */
    fun renderOrton(
        orton: PlanarOrton,
        skinWeight: GpuTexture,
        amount: Double,
        strength: Double,
        tap: (GpuStagePoint, List<GpuTexture>) -> Unit = { _, _ -> },
    ) {
        beginRender(strength)
        check(ownsPlanes) { "Orton requires an owning trial" }
        val result = orton.render(planes, skinWeight, amount)
        if (result.ownsPlanes) {
            val previous = planes
            planes = result.planes
            PlanarResample.Result(previous, ownsPlanes = true).close()
        }
        renderTail(strength, tap)
    }

    private fun beginRender(strength: Double) {
        require(strength.isFinite() && strength in 0.0..1.0)
        check(!closed && !rendered) { "Compute trial must be imported again before another render" }
        egl.requireCurrent()
        programs.requireOpen(egl)
        rendered = true
    }

    private fun renderTail(strength: Double, tap: (GpuStagePoint, List<GpuTexture>) -> Unit) {
        tap(GpuStagePoint.ORTON, planes)
        val character = programs.character
        dispatch(egl, character, planes) { _ ->
            fun location(name: String) = character.uniformLocation(name).also { check(it >= 0) { "Missing compute uniform $name" } }
            val aspect = width.toDouble() / height
            GLES32.glUniform2i(location("u_imageSize"), width, height)
            GLES32.glUniform2i(location("u_origin"), 0, 0)
            GLES32.glUniform2f(location("u_aspect"), min(aspect, 1.0).toFloat(), max(aspect, 1.0).toFloat())
            GLES32.glUniform1f(location("u_vignetteAmount"), (StageClearCharacterV1.VIGNETTE * strength).toFloat())
            GLES32.glUniform1f(location("u_vibranceAmount"), (StageClearCharacterV1.VIBRANCE * strength).toFloat())
        }
        tap(GpuStagePoint.CHARACTER, planes)
        dispatch(egl, programs.skinChromaCap, planes)
        tap(GpuStagePoint.SKIN_CAP, planes)
        dispatch(egl, programs.shoulder, planes)
        tap(GpuStagePoint.SHOULDER, planes)
    }

    /**
     * 現在の3面を RGBA32F（alpha = 1）へ戻した新しい画像を返す。返り値は呼出側が所有する。
     * 出力は 3面の先頭と同じ pool（あれば）から借りる。3面は読むだけで、この後も close できる。
     */
    fun export(): GpuTexture {
        check(!closed) { "Compute trial is closed" }
        egl.requireCurrent()
        programs.requireOpen(egl)
        val output = GpuTexture.create(egl, planes[0].memoryLedger, width, height, GpuTexture.Format.RGBA32F, planes[0].pool)
        try {
            // Reused storage may still be read by earlier commands; imageStore is incoherent.
            if (output.pool != null) egl.passOperations.memoryBarrier(GPU_SHADER_IMAGE_ACCESS_BARRIER_BIT)
            egl.passes().run(
                ComputePass(
                    programs.export,
                    listOf(
                        TextureInput("s_red", planes[0], 0),
                        TextureInput("s_green", planes[1], 1),
                        TextureInput("s_blue", planes[2], 2),
                    ),
                    groupsX = (width + 7) / 8,
                    groupsY = (height + 7) / 8,
                    bindResources = {
                        egl.passOperations.bindWriteImage2d(0, output.textureId, GLES32.GL_RGBA32F)
                    },
                    memoryBarrier = BARRIERS,
                ),
            )
            return output
        } catch (failure: Throwable) {
            runCatching { output.close() }.exceptionOrNull()?.let(failure::addSuppressed)
            throw failure
        }
    }

    override fun close() {
        egl.requireOwnerThread()
        if (closed) return
        if (!ownsPlanes) {
            closed = true
            return
        }
        try {
            planes[0].close()
        } finally {
            try {
                planes[1].close()
            } finally {
                try {
                    planes[2].close()
                } finally {
                    if (ownsPrograms) programs.close()
                }
            }
        }
        closed = true
    }

    companion object {
        // Each invocation loads all three values before overwriting its own pixel.
        private const val BARRIERS = GLES32.GL_SHADER_IMAGE_ACCESS_BARRIER_BIT or
            GLES32.GL_TEXTURE_FETCH_BARRIER_BIT or GLES32.GL_FRAMEBUFFER_BARRIER_BIT

        /**
         * 互換用: プログラムをこの trial 専用にコンパイルし、close で破棄する。計時には使わない。
         * Borrow an immutable RGBA32F input; the returned trial owns only its new planes.
         */
        /** The owner keeps these planes alive and releases them after the caller is done. */
        fun borrow(result: PlanarResample.Result, programs: PlanarFinishPrograms): PlanarFinishExperiment {
            require(result.ownsPlanes)
            val first = result.planes.first()
            programs.requireOpen(first.context)
            return PlanarFinishExperiment(first.context, programs, false, result.planes,
                first.memoryLedger.peakAllocatedBytes, ownsPlanes = false)
        }

        fun import(source: GpuTexture, shaderSource: ShaderSource): PlanarFinishExperiment {
            val programs = PlanarFinishPrograms.open(source.context, shaderSource, includeExport = true)
            try {
                return import(source, programs, pool = null, ownsPrograms = true)
            } catch (failure: Throwable) {
                runCatching { programs.close() }.exceptionOrNull()?.let(failure::addSuppressed)
                throw failure
            }
        }

        /**
         * 計時用: コンパイル済みの [programs] を借用する。[pool] を渡すと3面をそこから借りる
         * （pool は source と同じ context・台帳のもの）。再利用時は imageStore の前に barrier を入れる。
         */
        fun import(source: GpuTexture, programs: PlanarFinishPrograms, pool: GpuTexturePool?): PlanarFinishExperiment =
            import(source, programs, pool, ownsPrograms = false)

        private fun import(
            source: GpuTexture,
            programs: PlanarFinishPrograms,
            pool: GpuTexturePool?,
            ownsPrograms: Boolean,
        ): PlanarFinishExperiment {
            require(source.format == GpuTexture.Format.RGBA32F)
            val egl = source.context
            programs.requireOpen(egl)
            val ledger = source.memoryLedger
            val planes = mutableListOf<GpuTexture>()
            var peak = ledger.allocatedBytes
            try {
                repeat(3) {
                    planes += GpuTexture.create(egl, ledger, source.width, source.height, GpuTexture.Format.R32F, pool)
                    peak = maxOf(peak, ledger.allocatedBytes)
                }
                // Same rule as GpuTexturePool / GpuResample.axis BOX: reused storage may still be
                // sampled by earlier commands, so wait for those reads before the first imageStore.
                if (pool != null) egl.passOperations.memoryBarrier(GPU_SHADER_IMAGE_ACCESS_BARRIER_BIT)
                dispatch(egl, programs.import, planes, listOf(TextureInput("s_input", source, 0)))
                return PlanarFinishExperiment(egl, programs, ownsPrograms, planes.toList(), peak)
            } catch (failure: Throwable) {
                planes.asReversed().forEach { runCatching { it.close() }.exceptionOrNull()?.let(failure::addSuppressed) }
                throw failure
            }
        }

        private fun dispatch(
            egl: GpuExecutionContext,
            program: GpuProgram,
            planes: List<GpuTexture>,
            inputs: List<TextureInput> = emptyList(),
            uniforms: (Int) -> Unit = {},
        ) {
            egl.passes().run(
                ComputePass(
                    program,
                    inputs,
                    groupsX = (planes[0].width + 7) / 8,
                    groupsY = (planes[0].height + 7) / 8,
                    uniforms = uniforms,
                    bindResources = {
                        planes.forEachIndexed { unit, texture ->
                            GLES32.glBindImageTexture(
                                unit, texture.textureId, 0, false, 0,
                                GLES32.GL_READ_WRITE, GLES32.GL_R32F,
                            )
                        }
                    },
                    memoryBarrier = BARRIERS,
                ),
            )
        }
    }
}
