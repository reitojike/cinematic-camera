package dev.cinematic.p0.gpu

import dev.cinematic.p0.face.BaseEvSource
import dev.cinematic.p0.face.FaceAnalysisResult
import dev.cinematic.p0.gpu.look.StageClearFinishGpu
import dev.cinematic.p0.gpu.look.StageClearGlowGpu
import dev.cinematic.p0.gpu.look.StageClearMistGpu
import dev.cinematic.p0.gpu.r7.R7Gpu
import dev.cinematic.p0.gpu.resample.GpuResample
import dev.cinematic.p0.raw.FaceMask
import dev.cinematic.p0.raw.LinearSrgbImage
import dev.cinematic.p0.raw.PhotoAdjustments
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CancellationException

/** 写真1枚ぶんの GPU 側の状態。GlThread 上でのみ生成・使用・解放する。 */
internal interface StageClearGpuPhoto : AutoCloseable {
    val width: Int            // 入力（AS_SHOT）の幅
    val height: Int
    /** 写真を開いたとき一度だけ求める、スライダー値に依存しない解析。 */
    val analysis: GpuPhotoAnalysis
}

internal data class GpuPhotoAnalysis(
    val meteredBaseEv: Double,        // 顔測光または中央測光（調整 EV を含まない）
    val centralP97: Float,
    val faceAnalysis: FaceAnalysisResult? = null,
    val baseEvSource: BaseEvSource = BaseEvSource.CENTRAL_P97,
    val guardMask: FaceMask? = null,
)

/** 1フレームの描画条件。値はすべて検証済みの既存型の範囲に従う。 */
internal data class GpuRenderParams(
    val strength: Double,             // 0..1
    val adjustments: PhotoAdjustments // warmth -100..100、exposureEv -2..2（既存型をそのまま使う）
)

/** 製品の通常描画と、基準①の全工程計測を明示的に分ける。写真解析はいずれも初回だけ。 */
internal enum class GpuFrameMode { NORMAL, FULL_RECOMPUTE }

internal interface StageClearGpu : AutoCloseable {
    /** AS_SHOT の線形 sRGB（D65）をアップロードする。事前解析があれば優先し、なければ顔解析結果を使って解析する。 */
    fun openPhoto(
        input: LinearSrgbImage,
        faceAnalysis: FaceAnalysisResult? = null,
        analysis: GpuPhotoAnalysis? = null,
        stop: () -> Boolean,
    ): StageClearGpuPhoto

    /** プレビュー: 画面用サーフェスへ描画。CPU への読み戻しはしない。 */
    fun renderPreview(photo: StageClearGpuPhoto, params: GpuRenderParams, target: GpuPreviewTarget,
        display: GpuDisplayOptions): GpuFrameStats
}

internal data class GpuDisplayOptions(
    val showBefore: Boolean,          // true: AS_SHOT 入力をそのまま sRGB 表示（現行の比較画像と同じ定義）
    val rotationDegrees: Int,         // 0/90/180/270（向きは既存の判定結果を渡すだけ）
    val view: GpuPresentView = GpuPresentView.Identity, // 表示段だけの拡大・パン（入力・確定値・保存には影響しない）
)

/**
 * 表示段の拡大・パン。scale は Fit 比、panX/panY は見える領域の px で、拡大後の画像中心の
 * 見える領域中心からのずれ（下向き正）。Identity は従来の Fit と数値一致する。
 */
internal data class GpuPresentView(val scale: Float, val panX: Float, val panY: Float) {
    init { require(scale.isFinite() && scale >= 1f && panX.isFinite() && panY.isFinite()) }
    companion object { val Identity = GpuPresentView(1f, 0f, 0f) }
}

internal enum class GpuPreviewWork { DEVELOP, DISPLAY_ONLY, BEFORE, INPUT }

internal data class GpuFrameStats(val gpuNanos: Long?, val cpuSubmitNanos: Long, val decisions: GpuDecisions,
    val work: GpuPreviewWork = GpuPreviewWork.DEVELOP)

/** 現行 StageClearDecisions と同じ意味。プレビューでは解像度ごとに GPU で求める。 */
internal data class GpuDecisions(val mistAutoStrength: Double, val faceCutFactor: Double)

/** Borrows the frame texture only for the duration of the synchronous submission. */
internal interface GpuPreviewPresenter {
    fun makeCurrent()
    fun present(image: GpuTexture)
}

/**
 * 写真ごとの資源と一時出力を所有する接続点。入力は借用し、close しない。
 * tap/consume は同じ GL thread 上の同期 callback。渡す texture は callback 中だけ借用する。
 * 通常描画は R7/Glow の結果を再利用。全工程計測では資源と寸法/filter係数だけを再利用。
 */
internal interface StageClearGpuPipeline : AutoCloseable {
    fun render(params: GpuRenderParams, tap: ((GpuStagePoint, GpuTexture) -> Unit)? = null,
        consume: (GpuTexture, GpuDecisions) -> Unit)
}

/**
 * 公開 API の写真・入力・解析・表示の所有者。EGL/ledger は renderer から借用する。
 * INPUT/Beforeはルックを通さず、同じ常駐AS_SHOTから描画する。
 */
internal class DefaultStageClearGpu(
    private val egl: GpuExecutionContext,
    private val ledger: GpuMemoryLedger,
    frameMode: GpuFrameMode = GpuFrameMode.NORMAL,
    private val createPresenter: (GpuPreviewTarget, GpuDisplayOptions) -> GpuPreviewPresenter,
    cachePreviewFrame: Boolean = false,
    private val createPipeline: (GpuTexture, GpuPhotoAnalysis) -> StageClearGpuPipeline = { input, analysis ->
        ConnectedStageClearGpuPipeline(input, analysis, frameMode)
    },
) : StageClearGpu {
    // Only the product's ordinary preview opts in; FULL_RECOMPUTE and stage taps remain fresh.
    private val cachePreviewFrame = cachePreviewFrame && frameMode == GpuFrameMode.NORMAL
    private val photos = mutableSetOf<Photo>()
    private var closed = false
    private var capabilitiesChecked = false
    internal var photoAnalysisCount = 0; private set

    override fun openPhoto(
        input: LinearSrgbImage,
        faceAnalysis: FaceAnalysisResult?,
        analysis: GpuPhotoAnalysis?,
        stop: () -> Boolean,
    ): StageClearGpuPhoto {
        requireOpen()
        // The input stage chooses dimensions. GPU never silently resizes an oversized image.
        GpuPreviewInputSize.checkSupported(input.width, input.height)
        checkpoint(stop)
        if (!capabilitiesChecked) {
            egl.capabilities().requireSupported()
            capabilitiesChecked = true
        }
        // Initial preparation is excluded from criterion ①. Neither mode re-meters this photo.
        val resolvedAnalysis = analysis ?: StageClearPreviewInput.analyze(input, stop, faceAnalysis)
        photoAnalysisCount++
        checkpoint(stop)
        val pool = GpuTexturePool(egl, ledger)
        val texture = GpuTexture.create(egl, ledger, input.width, input.height, GpuTexture.Format.RGBA32F, pool)
        try {
            val rgba = StageClearPreviewInput.packRgba(input) { checkpoint(stop) }
            texture.upload(rgba)
            checkpoint(stop)
            return Photo(texture, resolvedAnalysis, pool).also { photos += it }
        } catch (failure: Throwable) {
            runCatching { texture.close(); pool.close() }.exceptionOrNull()?.let(failure::addSuppressed)
            throw failure
        }
    }

    override fun renderPreview(photo: StageClearGpuPhoto, params: GpuRenderParams,
        target: GpuPreviewTarget, display: GpuDisplayOptions): GpuFrameStats {
        val source = requirePhoto(photo)
        requireParams(params)
        val presenter = createPresenter(target, display)
        presenter.makeCurrent()
        val start = System.nanoTime()
        val cached = if (cachePreviewFrame && !display.showBefore) source.cachedPreview(params) else null
        val work = when {
            display.showBefore -> GpuPreviewWork.BEFORE
            cached != null -> GpuPreviewWork.DISPLAY_ONLY
            else -> GpuPreviewWork.DEVELOP
        }
        val decisions = when (work) {
            GpuPreviewWork.DISPLAY_ONLY -> {
                try {
                    presenter.present(checkNotNull(cached))
                } catch (failure: Throwable) {
                    source.invalidatePreview()
                    throw failure
                }
                source.lastDecisions
            }
            GpuPreviewWork.DEVELOP -> if (cachePreviewFrame) {
                source.clearPreview()
                val rendered = renderPixels(source, params, false) { image ->
                    presenter.present(source.copyPreview(image))
                }
                // A failed pipeline/cleanup must not publish a reusable key.
                source.publishPreview(params)
                rendered
            } else renderPixels(source, params, false, presenter::present)
            GpuPreviewWork.BEFORE -> renderPixels(source, params, true, presenter::present)
            GpuPreviewWork.INPUT -> error("Input-only work belongs to the legacy presenter")
        }
        // The renderer times the whole submitted frame with its existing nonblocking GPU query.
        return GpuFrameStats(null, System.nanoTime() - start, decisions, work)
    }

    /** Consume is synchronous: no output texture may escape its pipeline-owned lifetime. */
    private fun renderPixels(source: Photo, params: GpuRenderParams, showBefore: Boolean,
        consume: (GpuTexture) -> Unit): GpuDecisions {
        if (showBefore) {
            consume(source.input)
            return source.lastDecisions
        }
        var consumed = false
        var decisions = source.lastDecisions
        source.pipeline().render(params) { image, current ->
            check(!consumed) { "GPU pipeline emitted multiple frames" }
            require(image.width == source.width && image.height == source.height && image.format == GpuTexture.Format.RGBA32F)
            require(current.mistAutoStrength.isFinite() && current.mistAutoStrength in 0.0..1.0)
            require(current.faceCutFactor > 0.0 && current.faceCutFactor <= 1.0)
            consume(image)
            // Failed present submission must not publish its decision; swap remains renderer-owned.
            source.lastDecisions = current
            decisions = current
            consumed = true
        }
        check(consumed) { "GPU pipeline did not emit a frame" }
        return decisions
    }

    /** The stage texture is borrowed only during the synchronous callback. */
    internal fun observeStage(photo: StageClearGpuPhoto, params: GpuRenderParams,
        stage: GpuStagePoint, observe: (GpuExecutionContext, GpuTexture) -> Unit) {
        val source = requirePhoto(photo)
        requireParams(params)
        if (stage == GpuStagePoint.INPUT) {
            observe(egl, source.input)
            return
        }
        source.pipeline().render(params, tap = { point, texture ->
            if (point == stage) observe(egl, texture)
        }) { _, _ -> }
    }

    private inner class Photo(val input: GpuTexture,
        override val analysis: GpuPhotoAnalysis, val pool: GpuTexturePool) : StageClearGpuPhoto {
        override val width = input.width
        override val height = input.height
        // Before bypasses the look; retain the last computed decision rather than evaluating it.
        var lastDecisions = GpuDecisions(0.0, 1.0)
        private var passes: StageClearGpuPipeline? = null
        // Own one copy of the final linear frame; a pipeline result is borrowed only during consume.
        // Its validity is bound to this Photo (including immutable analysis) and all render params.
        private var previewTexture: GpuTexture? = null
        private var previewParams: GpuRenderParams? = null
        private var photoClosed = false
        fun cachedPreview(params: GpuRenderParams): GpuTexture? =
            previewTexture?.takeIf { previewParams == params }
        fun invalidatePreview() { previewParams = null }
        fun clearPreview() {
            invalidatePreview()
            // Keep any unsuccessful close represented so photo retirement can retry cleanup.
            previewTexture?.close()
            previewTexture = null
        }
        fun copyPreview(image: GpuTexture): GpuTexture {
            check(previewTexture == null)
            image.requireContext(egl)
            require(image.memoryLedger === ledger) { "GPU frame belongs to another memory ledger" }
            val snapshot = input.createSibling()
            previewTexture = snapshot
            // Same-context exact GPU copy, using the photo's existing ledger/pool. No readback,
            // resampling, or extension beyond the existing GLES 3.2 copy-image capability.
            egl.passOperations.copyTexture2d(image.textureId, snapshot.textureId, width, height)
            egl.checkGl("copy developed preview frame")
            return snapshot
        }
        fun publishPreview(params: GpuRenderParams) {
            check(previewTexture != null)
            previewParams = params
        }
        fun requireOpen() { check(!photoClosed && this in photos) { "GPU photo is closed or foreign" }; input.requireContext(egl) }
        fun pipeline(): StageClearGpuPipeline {
            requireOpen()
            return passes ?: createPipeline(input, analysis).also { passes = it }
        }
        override fun close() {
            egl.requireOwnerThread()
            if (photoClosed) return
            // Preserve failed owners for an explicit cleanup retry. Never release borrowed input
            // while its pipeline still has an unconfirmed close.
            passes?.close(); passes = null
            clearPreview()
            input.close(); pool.close()
            photoClosed = true; photos.remove(this)
        }
    }

    private fun requireOpen() { egl.requireCurrent(); check(!closed) { "Stage Clear GPU is closed" } }
    private fun requirePhoto(photo: StageClearGpuPhoto): Photo {
        requireOpen()
        val owned = requireNotNull(photo as? DefaultStageClearGpu.Photo) { "Foreign GPU photo" }
        check(owned in photos) { "Foreign GPU photo" }
        owned.requireOpen()
        return owned
    }
    private fun requireParams(params: GpuRenderParams) {
        require(params.strength.isFinite() && params.strength in 0.0..1.0)
    }
    private fun checkpoint(stop: () -> Boolean) {
        if (stop()) throw CancellationException("GPU photo preparation stopped")
    }
    override fun close() {
        egl.requireOwnerThread()
        if (closed) return
        var failure: Throwable? = null
        photos.toList().forEach { photo ->
            try { photo.close() } catch (problem: Throwable) {
                if (failure == null) failure = problem else failure!!.addSuppressed(problem)
            }
        }
        failure?.let { throw it }
        closed = true
    }
}

/** Photo-local resources survive frames. Only NORMAL may also reuse the R7/Glow results. */
internal class ConnectedStageClearGpuPipeline(
    private val input: GpuTexture,
    private val analysis: GpuPhotoAnalysis,
    private val frameMode: GpuFrameMode = GpuFrameMode.NORMAL,
) : StageClearGpuPipeline {
    private val egl = input.context
    private val ledger = input.memoryLedger
    private val resample = GpuResample(egl, ledger, input.pool)
    private val r7 = R7Gpu(egl, ledger, resample, ownsResample = false, cacheTone = frameMode == GpuFrameMode.NORMAL)
    private val finish = StageClearFinishGpu(egl, ledger, resample, ownsResample = false)
    private val guard by lazy { analysis.guardMask?.let { GpuFaceGuard(it, input.height) } }
    private var faceTexture: GpuTexture? = null

    private fun faceTexture(): GpuTexture? {
        val mask = analysis.guardMask ?: return null
        faceTexture?.let { return it }
        require(mask.width == input.width && mask.height == input.height)
        val buffer = ByteBuffer.allocateDirect(mask.width * mask.height * Float.SIZE_BYTES)
            .order(ByteOrder.nativeOrder()).asFloatBuffer()
        repeat(buffer.capacity()) { buffer.put(mask[it]) }
        buffer.flip()
        val texture = input.createSibling(format = GpuTexture.Format.R32F)
        transient += texture
        texture.upload(buffer)
        transient.remove(texture)
        faceTexture = texture
        return texture
    }

    private var glow: StageClearGlowGpu.Prepared? = null
    private var adjustments: PhotoAdjustments? = null
    private val transient = linkedSetOf<GpuTexture>()
    private var closed = false
    internal val resourceAllocationCount get() = input.pool?.allocationCount ?: 0
    internal val resourceReuseCount get() = input.pool?.reuseCount ?: 0
    internal val coefficientTableCount get() = resample.coefficientTableCount
    internal val r7FragmentPassCount get() = r7.fragmentPassCount
    internal var glowPreparationCount = 0; private set
    internal var lastDecisions = GpuDecisions(0.0, 1.0); private set

    override fun render(params: GpuRenderParams, tap: ((GpuStagePoint, GpuTexture) -> Unit)?,
        consume: (GpuTexture, GpuDecisions) -> Unit) {
        input.requireOpen(); check(!closed) { "Stage Clear pipeline is closed" }
        require(params.strength.isFinite() && params.strength in 0.0..1.0)
        releaseTransient()
        val recompute = frameMode == GpuFrameMode.FULL_RECOMPUTE
        // Glow borrows R7_FINAL: release it BEFORE any R7 recomputation, including diagnostic taps.
        if (recompute || adjustments != params.adjustments || tap != null) {
            glow?.close(); glow = null; adjustments = null
        }
        val base = r7.render(input, params.adjustments.warmth,
            analysis.meteredBaseEv + params.adjustments.exposureEv, foundationRoi = null, tap = tap, recompute = recompute)
        val prepared = glow ?: StageClearGlowGpu.prepare(base, resample).also {
            glow = it; adjustments = params.adjustments; glowPreparationCount++
        }
        var failure: Throwable? = null
        try {
            tap?.invoke(GpuStagePoint.SKIN_WEIGHT, prepared.skinWeight)
            val original = prepared.render(params.strength).also { if (it !== base) transient += it }
            // As in export, measure the unguarded image immediately before shoulder.
            val factor = guard?.let { probe ->
                val initialAuto = StageClearMistGpu.autoStrength(original)
                val trial = StageClearMistGpu.render(original, prepared.skinWeight, params.strength, resample, initialAuto)
                if (trial.image !== original) transient += trial.image
                val first = finish.render(trial, params.strength, faceTexture()) { point, texture ->
                    if (point == GpuStagePoint.SKIN_CAP) probe.accept(0, texture)
                }.also { transient += it }
                if (trial.image !== original) release(trial.image)
                val cut = probe.factor()
                // A diagnostic tap must see just the final pass, including its earlier stages.
                if (cut == 1.0 && tap == null) {
                    val decisions = GpuDecisions(initialAuto, cut)
                    consume(first, decisions)
                    lastDecisions = decisions
                    return
                }
                release(first)
                cut
            } ?: 1.0
            val glowed = StageClearMistGpu.guardedGlow(original, factor)
            if (glowed !== original) {
                transient += glowed
                release(original)
            }
            tap?.invoke(GpuStagePoint.GLOW, glowed)
            val auto = StageClearMistGpu.autoStrength(glowed)
            val mist = StageClearMistGpu.render(glowed, prepared.skinWeight, params.strength,
                resample, autoStrength = auto).also { if (it.image !== glowed) transient += it.image }
            // Mist may borrow base at strength zero; otherwise its new image replaces Glow.
            if (mist.image !== glowed) release(glowed)
            tap?.invoke(GpuStagePoint.MIST, mist.image)
            val shoulder = finish.render(mist, params.strength, faceMask = faceTexture(), tap = tap)
                .also { transient += it }
            release(mist.image)
            // Normal preview goes straight to the window, with no RGBA8 allocation/readback.
            if (tap != null) {
                val bytes = finish.encode(shoulder).also { transient += it }
                tap(GpuStagePoint.DISPLAY8, bytes)
                release(bytes)
            }
            val decisions = GpuDecisions(auto, factor)
            consume(shoulder, decisions)
            lastDecisions = decisions
        } catch (problem: Throwable) {
            failure = problem
            throw problem
        } finally {
            try {
                releaseTransient()
                if (recompute) {
                    glow?.close(); glow = null; adjustments = null; r7.discardResult()
                }
            } catch (cleanup: Throwable) {
                if (failure == null) throw cleanup
                if (failure !== cleanup) failure.addSuppressed(cleanup)
            }
        }
    }

    private fun release(texture: GpuTexture) {
        if (texture in transient) { texture.close(); transient.remove(texture) }
    }
    private fun releaseTransient() {
        var failure: Throwable? = null
        transient.toList().asReversed().forEach { texture ->
            try { release(texture) } catch (problem: Throwable) {
                if (failure == null) failure = problem else failure!!.addSuppressed(problem)
            }
        }
        failure?.let { throw it }
    }
    override fun close() {
        egl.requireOwnerThread()
        if (closed) return
        // Keep an owner if close fails, so the photo/engine can explicitly retry cleanup.
        releaseTransient()
        glow?.close(); glow = null; adjustments = null
        faceTexture?.close(); faceTexture = null
        finish.close(); r7.close(); resample.close()
        closed = true
    }
}
