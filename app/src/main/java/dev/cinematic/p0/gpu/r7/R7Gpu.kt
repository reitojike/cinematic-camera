package dev.cinematic.p0.gpu.r7

import dev.cinematic.p0.gpu.resample.GpuResampleFilter
import dev.cinematic.p0.gpu.*
import dev.cinematic.p0.gpu.analysis.GpuAnalysis
import dev.cinematic.p0.gpu.analysis.GpuQuantileWorkspace
import dev.cinematic.p0.gpu.GpuStagePoint as Point
import dev.cinematic.p0.gpu.resample.GpuResample
import dev.cinematic.p0.gpu.constants.R7BaseV1
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.round

/** 写真ごとに所有するR7。入力/ROIは借用かつ不変。通常プレビューでは最終出力とトーンを保持する。 */
internal class R7Gpu(private val egl: GpuExecutionContext, private val ledger: GpuMemoryLedger,
    private val resample: GpuResample = GpuResample(egl, ledger),
    private val ownsResample: Boolean = true,
    cacheTone: Boolean = false) : AutoCloseable {
    private data class Key(val input: GpuTexture, val warmth: Double, val ev: Double, val roi: GpuTexture?)
    private val toneCache = if (cacheTone) R7ToneCache() else null
    private var key: Key? = null
    private var result: GpuTexture? = null
    private var closed = false
    private var quantileWorkspace: GpuQuantileWorkspace? = null
    internal val retainedQuantileGlBytes: Int get() = quantileWorkspace?.retainedGlBytes ?: 0
    /** R7自身のfragment実行数。共有resample/computeは含まない。再利用では増えない。 */
    var fragmentPassCount = 0; private set

    /** 出力は本クラス所有。次の再計算/closeで失効する。tapは同期で読み、一時textureを保持しない。
     * tap指定時は検証のため再計算。強さはkeyに含まず、通常プレビューのEV変更ではfoundationから再開する。
     * externalBaseEvは既存R7PreviewInputs.prepareの結果に調整EVを加えた値。
     */
    fun render(input: GpuTexture, warmth: Double, externalBaseEv: Double, foundationRoi: GpuTexture? = null,
        tap: ((Point, GpuTexture) -> Unit)? = null,
        smoothLogTap: ((GpuTexture, DoubleArray) -> Unit)? = null,
        recompute: Boolean = false): GpuTexture {
        egl.requireCurrent(); check(!closed) { "R7 is closed" }
        input.requireContext(egl)
        require(input.memoryLedger === ledger && input.format == GpuTexture.Format.RGBA32F)
        require(warmth.isFinite() && warmth in -100.0..100.0)
        val gain = 2.0.pow(externalBaseEv + R7BaseV1.BRIGHTNESS_EV + R7BaseV1.FOUNDATION_EV).toFloat()
        require(externalBaseEv.isFinite() && gain.isFinite() && gain > 0f)
        foundationRoi?.let {
            it.requireContext(egl)
            require(it.memoryLedger === ledger && it.format == GpuTexture.Format.R32F)
            require(it.width == input.width && it.height == input.height)
        }
        val next = Key(input, warmth, externalBaseEv, foundationRoi)
        if (!recompute && next == key && tap == null && smoothLogTap == null) return checkNotNull(result).also { it.requireOpen() }
        result?.close(); result = null; key = null
        val owned = mutableSetOf<GpuTexture>()
        fun create(format: GpuTexture.Format = GpuTexture.Format.RGBA32F) =
            input.createSibling(format = format).also { owned += it }
        fun release(texture: GpuTexture) { if (owned.remove(texture)) texture.close() }
        fun pass(path: String, inputs: List<TextureInput>, output: GpuTexture, uniforms: (Int) -> Unit = {}) {
            egl.passes().run(FragmentPass(egl.shaders().fragment(path), inputs, output, uniforms = uniforms)); fragmentPassCount++
        }
        val red = 2.0.pow(warmth / 200.0); val blue = 2.0.pow(-warmth / 200.0)
        val norm = .2126 * red + .7152 + .0722 * blue
        fun profile(output: GpuTexture, warmthOnly: Boolean) = pass("r7/profile.frag", listOf(TextureInput("s_input", input, 0)), output) { program ->
            egl.passOperations.uniform3f(egl.shaders().uniformLocation(program, "u_warmthGain"),
                (red / norm).toFloat(), (1.0 / norm).toFloat(), (blue / norm).toFloat())
            egl.passOperations.uniform1i(egl.shaders().uniformLocation(program, "u_warmthOnly"), if (warmthOnly) 1 else 0)
        }
        try {
            val cached = toneCache?.lookup(input, warmth, recompute, tap != null, smoothLogTap != null)
            val toned = cached ?: run {
                if (tap != null) {
                    val warmthTexture = create(); profile(warmthTexture, true); tap(Point.WARMTH, warmthTexture); release(warmthTexture)
                }
                val profiled = create(); profile(profiled, false); tap?.invoke(Point.R7_PROFILE, profiled)
                val log = create(GpuTexture.Format.R32F)
                pass("r7/log_luma.frag", listOf(TextureInput("s_input", profiled, 0)), log)
                val cell = .04 * max(input.width, input.height)
                val small = resample.reduce(log, max(4, round(input.width / cell).toInt()), max(4, round(input.height / cell).toInt()))
                if (small !== log) owned += small
                val smooth = resample.upsampleFrom(small, input.width, input.height, GpuResampleFilter.BICUBIC)
                if (smooth !== small) owned += smooth
                if (small !== smooth) release(small)
                if (log !== smooth) release(log)
                val workspace = quantileWorkspace ?: GpuQuantileWorkspace(egl).also { quantileWorkspace = it }
                val quantiles = GpuAnalysis.localToneQuantiles(smooth, input.width, input.height, workspace)
                smoothLogTap?.invoke(smooth, quantiles.copyOf())
                val toned = create()
                pass("r7/tone_apply.frag", listOf(TextureInput("s_input", profiled, 0), TextureInput("s_smoothLogLuma", smooth, 1)), toned) { program ->
                    egl.passOperations.uniform2f(egl.shaders().uniformLocation(program, "u_quantiles"), quantiles[0].toFloat(), quantiles[1].toFloat())
                }
                release(profiled); release(smooth); tap?.invoke(Point.R7_TONE, toned)
                toned
            }
            val foundationInputs = buildList {
                add(TextureInput("s_input", toned, 0))
                foundationRoi?.let { add(TextureInput("s_roi", it, 1)) }
            }
            val foundation = create()
            pass("r7/foundation.frag", foundationInputs, foundation) { program ->
                egl.passOperations.uniform1f(egl.shaders().uniformLocation(program, "u_gain"), gain)
                egl.passOperations.uniform1i(egl.shaders().uniformLocation(program, "u_hasRoi"), if (foundationRoi == null) 0 else 1)
                if (foundationRoi == null) {
                    // A previous explicit ROI pass may have left the sampler pointing to unit 1.
                    egl.passOperations.uniform1i(egl.shaders().uniformLocation(program, "s_roi"), 0)
                }
            }
            if (toneCache == null || recompute) release(toned)
            tap?.invoke(Point.R7_FOUNDATION, foundation)
            val final = create(); pass("r7/finish.frag", listOf(TextureInput("s_input", foundation, 0)), final)
            release(foundation); tap?.invoke(Point.R7_FINAL, final)
            if (toneCache != null && !recompute && cached == null) {
                toneCache.retain(input, warmth, toned)
                owned.remove(toned)
            }
            owned.remove(final); result = final; key = next
            return final
        } finally { owned.forEach { it.close() } }
    }
    fun discardResult() {
        toneCache?.close()
        result?.close(); result = null; key = null
    }

    override fun close() {
        egl.requireOwnerThread()
        if (closed) return
        var failure: Throwable? = null
        fun cleanup(block: () -> Unit) { try { block() } catch (e: Throwable) { if (failure == null) failure = e else failure.addSuppressed(e) } }
        cleanup { discardResult() }
        cleanup { quantileWorkspace?.close(); quantileWorkspace = null }
        if (ownsResample) cleanup { resample.close() }
        failure?.let { throw it }
        closed = true
    }
}
