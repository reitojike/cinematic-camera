package dev.cinematic.p0.gpu.export

import dev.cinematic.p0.gpu.GpuStagePoint
import dev.cinematic.p0.gpu.resample.GpuResampleFilter
import dev.cinematic.p0.rawcapture.SaveAuthorityBoundary

import dev.cinematic.p0.gpu.constants.R7BaseV1
import dev.cinematic.p0.gpu.constants.StageClearCharacterV1
import dev.cinematic.p0.gpu.constants.StageClearOrtonV1
import dev.cinematic.p0.gpu.constants.StageClearMistV1
import dev.cinematic.p0.gpu.constants.StageClearGlowV1
import dev.cinematic.p0.gpu.*
import dev.cinematic.p0.gpu.analysis.GpuAnalysis
import dev.cinematic.p0.gpu.look.StageClearGlowGpu
import dev.cinematic.p0.gpu.resample.GpuResample
import dev.cinematic.p0.raw.*
import dev.cinematic.p0.raw.original.OriginalRaster
import dev.cinematic.p0.raw.original.OriginalRasterFile
import dev.cinematic.p0.raw.original.originalCheckpoint
import dev.cinematic.p0.raw.original.validateOriginalSize
import java.nio.ByteBuffer
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.round

internal fun exportToneSize(width: Int, height: Int): Pair<Int, Int> {
    val cell = .04 * max(width, height)
    return max(4, round(width / cell).toInt()) to max(4, round(height / cell).toInt())
}

/** GL-thread-only, bounded export. No full-size GPU image or intermediate disk raster.
 * The execution context and ledger are borrowed. Every render owns and releases all of its fields/textures.
 * FINAL bands contain borrowed, opaque 0xffRRGGBB pixels in output row order.
 */
internal class GpuExportRenderer(
    private val egl: GpuExecutionContext,
    private val ledger: GpuMemoryLedger = GpuMemoryLedger(GpuMemoryLedger.EXPORT_BUDGET),
    private val bandHeight: Int = GpuExportBands.HEIGHT,
    private val reuseTextures: Boolean = true,
    // 既存の全画面 oracle と候補を同じ条件で比較する試験用。
    private val fullSizeQuantilesForComparison: Boolean = false,
    private val inspectToneForComparison: ((GpuTexture) -> Unit)? = null,
    // 試験用。候補経路で検証済みの分位値を旧経路に渡し、最終画素の期待出力を作る。
    private val quantilesOverrideForComparison: DoubleArray? = null,
) {
    internal data class Result(val toneQuantiles: DoubleArray, val nearWhiteCount: Long,
        val mistAutoStrength: Double, val peakTextureBytes: Long, val boundaryNanos: Map<String, Long>)
    private val commands = egl.passOperations

    private var rendering = false

    fun render(input: OriginalRaster, externalEv: Double, warmthGains: DoubleArray, strength: Double,
        stop: () -> Boolean = { false },
        tap: ((GpuStagePoint, Int, GpuTexture) -> Unit)? = null,
        onBandComplete: ((String, Int, Int) -> Unit)? = null,
        timings: GpuExportTimings? = null,
        forceReaderBoundaries: Boolean = false,
        consumeRow: (Int, IntArray) -> Unit): Result =
        renderBands(input, externalEv, warmthGains, strength, stop, tap, onBandComplete, timings,
            forceReaderBoundaries, consumer = GpuExportBandConsumer.fromRows(input.width, stop, consumeRow))

    fun renderBands(input: OriginalRaster, externalEv: Double, warmthGains: DoubleArray, strength: Double,
        stop: () -> Boolean = { false },
        tap: ((GpuStagePoint, Int, GpuTexture) -> Unit)? = null,
        onBandComplete: ((String, Int, Int) -> Unit)? = null,
        timings: GpuExportTimings? = null,
        forceReaderBoundaries: Boolean = false,
        faceCutFactor: Double = 1.0,
        inspectBeforeShoulder: ((Int, GpuTexture) -> Unit)? = null,
        consumer: GpuExportBandConsumer): Result {
        egl.requireCurrent()
        check(!rendering) { "Export renderer is already running" }
        validateOriginalSize(input.width, input.height)
        val (toneWidth, toneHeight) = exportToneSize(input.width, input.height)
        require(toneWidth <= input.width && toneHeight <= input.height) {
            "Export source must be at least as large as its global tone grid"
        }
        require(strength.isFinite() && strength in 0.0..1.0)
        require(warmthGains.size == 3 && warmthGains.all { it.isFinite() && it > 0.0 && it.toFloat().isFinite() })
        val gain = 2.0.pow(externalEv + R7BaseV1.BRIGHTNESS_EV + R7BaseV1.FOUNDATION_EV).toFloat()
        require(externalEv.isFinite() && gain.isFinite() && gain > 0f)
        require(bandHeight == 256 || bandHeight == 64)
        require(ledger.budgetBytes <= GpuMemoryLedger.EXPORT_BUDGET) { "Export budget must not exceed 192 MiB" }
        SaveAuthorityBoundary.durable { originalCheckpoint(stop) }
        val capabilities = GlCapabilities.inspect(egl)
        capabilities.requireSupported()
        require(input.width <= capabilities.maxTextureSize && input.height <= capabilities.maxTextureSize)
        rendering = true
        try {
            return Session(input, gain, warmthGains.copyOf(), strength, stop, tap, onBandComplete, toneWidth, toneHeight, timings,
                forceReaderBoundaries, faceCutFactor, inspectBeforeShoulder).use { it.run(consumer) }
        } finally { rendering = false }
    }

    fun faceGuardFactor(input: LinearSrgbImage, mask: FaceMask, ev: Double, gains: DoubleArray,
        strength: Double, stop: () -> Boolean): Double {
        val raster = object : OriginalRaster {
            override val width = input.width
            override val height = input.height
            override fun rows(stop: () -> Boolean, consume: (Int, FloatArray) -> Unit) {
                val row = FloatArray(width * 3)
                repeat(height) { y ->
                    originalCheckpoint(stop)
                    row.indices.forEach { row[it] = input[y * row.size + it] }
                    consume(y, row)
                }
            }
        }
        val pixels = FloatArray(input.pixelCount * 3)
        val buffer = ByteBuffer.allocateDirect(input.width * minOf(input.height, bandHeight) * 16)
            .order(java.nio.ByteOrder.nativeOrder()).asFloatBuffer()
        renderBands(raster, ev, gains, strength, stop = stop, consumer = GpuExportBandConsumer { _, _, _ -> },
            inspectBeforeShoulder = { origin, texture ->
                val transfer = egl.pixelTransferOperations
                buffer.clear()
                transfer.prepareReadback(texture.framebufferId)
                transfer.readRgbaFloat(input.width, texture.height, buffer)
                egl.checkGl("read face guard analysis band")
                repeat(texture.height * input.width) { pixel ->
                    val target = (origin * input.width + pixel) * 3
                    repeat(3) { channel -> pixels[target + channel] = buffer[pixel * 4 + channel] }
                }
            })
        return StageClearFaceGuard.factor(LinearSrgbImage.takeOwnership(input.width, input.height, pixels), mask)
    }

    private inner class Session(val input: OriginalRaster, val gain: Float, val warmth: DoubleArray,
        val strength: Double, val stop: () -> Boolean,
        val tap: ((GpuStagePoint, Int, GpuTexture) -> Unit)?,
        val onBandComplete: ((String, Int, Int) -> Unit)?,
        val toneWidth: Int, val toneHeight: Int, val timings: GpuExportTimings?,
        val forceReaderBoundaries: Boolean, val faceCutFactor: Double,
        val inspectBeforeShoulder: ((Int, GpuTexture) -> Unit)?) : AutoCloseable {
        val width = input.width; val height = input.height
        // Limit idle retention independently of the total (active + idle) 192 MiB ledger.
        val pool = if (reuseTextures) GpuTexturePool(egl, ledger, minOf(64L * 1024 * 1024, ledger.budgetBytes)) else null
        val resample = GpuResample(egl, ledger, pool)
        private var rgb16Lut: GpuTexture? = null
        private val fields = mutableListOf<GpuExportField>()
        private val times = linkedMapOf<String, Long>()
        private var boundaryName = ""
        private var workTimings: GpuExportWorkTimings? = null
        lateinit var tone: GpuExportField
        lateinit var skin: GpuExportField
        val bloom = mutableListOf<GpuExportField>()
        lateinit var halation: GpuExportField
        lateinit var diffusion: GpuExportField
        val mist = mutableListOf<GpuExportField>()
        lateinit var orton: GpuExportField
        var quantiles = doubleArrayOf(0.0, 0.0)
        var nearWhite = 0L
        var autoStrength = 1.0
        val amount get() = autoStrength * strength

        private fun field(w: Int, h: Int, format: GpuTexture.Format,
            filter: GpuResampleFilter = GpuResampleFilter.BILINEAR) =
            GpuExportField(egl, ledger, resample, width, height, w, h, format, filter, pool).also(fields::add)
        private fun blur(radius: Double, format: GpuTexture.Format): GpuExportField {
            val (w, h) = StageClearBlur.reducedSize(width, height, radius)
            return field(w, h, format)
        }
        private fun boundary(name: String, action: () -> Unit) {
            SaveAuthorityBoundary.durable { originalCheckpoint(stop) }
            val start = System.nanoTime()
            boundaryName = name
            workTimings = timings?.detail(name)
            var completed = false
            try {
                action()
                gpuWork(workTimings, GpuExportDetail.FENCE_WAIT) {
                    GpuFence(egl).use { it.await(GpuFenceSite.EXPORT_STAGE, name, stop) }
                }
                times[name] = System.nanoTime() - start
                completed = true
            } finally { timings?.finished(name, times[name] ?: (System.nanoTime() - start), completed) }
            SaveAuthorityBoundary.durable { originalCheckpoint(stop) }
        }
        private fun scan(action: (Band) -> Unit) {
            GpuExportBands.forEach(input, bandHeight, stop, workTimings, forceReaderBoundaries) { origin, rows, data ->
                val lut = rgb16Lut
                val floatInput = GpuTexture.create(egl, ledger, width, rows, GpuTexture.Format.RGBA32F, pool)
                Band(origin, floatInput).use { band ->
                    val upload = if (lut == null) floatInput else
                        band.own(GpuTexture.create(egl, ledger, width, rows, GpuTexture.Format.RGB16UI, pool))
                    gpuWork(workTimings, GpuExportDetail.UPLOAD) { upload.upload(data) }
                    if (lut != null) GpuExportRgb16.decode(egl, upload, lut, floatInput)
                    action(band)
                    // Do not queue many bands ahead of cancellation. At most this band's work
                    // remains submitted when stop becomes true.
                    gpuWork(workTimings, GpuExportDetail.FENCE_WAIT) {
                        GpuFence(egl).use { it.await(GpuFenceSite.EXPORT_SCAN_BAND, boundaryName, stop) }
                    }
                }
                onBandComplete?.invoke(boundaryName, origin, rows)
            }
        }

        private fun comparisonQuantiles(): DoubleArray =
            GpuExportAnalysis.quantiles(egl, width, height, stop, timings = workTimings) { consume ->
                for (origin in 0 until height step bandHeight) {
                    SaveAuthorityBoundary.durable { originalCheckpoint(stop) }
                    tone.band(origin, minOf(bandHeight, height - origin)).use { band ->
                        consume(band)
                        gpuWork(workTimings, GpuExportDetail.FENCE_WAIT) {
                            GpuFence(egl).use { it.await(GpuFenceSite.EXPORT_TONE_BAND, boundaryName, stop) }
                        }
                    }
                    onBandComplete?.invoke(boundaryName, origin, minOf(bandHeight, height - origin))
                    SaveAuthorityBoundary.durable { originalCheckpoint(stop) }
                }
            }

        fun run(consumer: GpuExportBandConsumer): Result {
            if (input is OriginalRasterFile && input.isRgb16) {
                val side = GpuExportRgb16.LUT_SIDE
                val lut = GpuTexture.create(egl, ledger, side, side, GpuTexture.Format.R32UI)
                rgb16Lut = lut
                lut.upload(GpuExportRgb16.lutBits())
            }
            boundary("B1") {
                tone = field(toneWidth, toneHeight,
                    GpuTexture.Format.R32F, GpuResampleFilter.BICUBIC)
                scan { band ->
                    val profile = band.profile()
                    val log = band.draw("r7/log_luma.frag", listOf("s_input" to profile), GpuTexture.Format.R32F)
                    band.release(profile)
                    tone.accept(band.origin, log)
                }
            }
            boundary("B1_QUANTILES") {
                val reduced = tone.reduced()
                inspectToneForComparison?.invoke(reduced)
                quantiles = if (fullSizeQuantilesForComparison) {
                    comparisonQuantiles()
                } else {
                    GpuExportAnalysis.quantiles(egl, toneWidth, toneHeight, stop, timings = workTimings) { consume ->
                        SaveAuthorityBoundary.durable { originalCheckpoint(stop) }
                        consume(reduced)
                        gpuWork(workTimings, GpuExportDetail.FENCE_WAIT) {
                            GpuFence(egl).use { it.await(GpuFenceSite.EXPORT_TONE_BAND, boundaryName, stop) }
                        }
                        onBandComplete?.invoke(boundaryName, 0, reduced.height)
                        SaveAuthorityBoundary.durable { originalCheckpoint(stop) }
                    }
                }
            }
            quantilesOverrideForComparison?.let { quantiles = it.copyOf() }
            if (strength != 0.0) {
                boundary("B2") {
                    skin = blur(StageClearGlowV1.SKIN_RADIUS, GpuTexture.Format.R32F)
                    StageClearGlowV1.BLOOM_KERNELS.forEach { (radius, _) -> bloom += blur(radius, GpuTexture.Format.RGBA32F) }
                    halation = blur(StageClearGlowV1.HALATION_RADIUS, GpuTexture.Format.R32F)
                    scan { band ->
                        val base = band.base()
                        val weights = band.draw("look/skin_weight.frag", listOf("s_base" to base), GpuTexture.Format.R32F)
                        skin.accept(band.origin, weights); band.release(weights)
                        val source = band.draw("look/glow_source.frag", listOf("s_base" to base))
                        band.release(base)
                        bloom.forEach { it.accept(band.origin, source) }
                        val excess = band.draw("look/glow_excess.frag", listOf("s_source" to source), GpuTexture.Format.R32F)
                        band.release(source); halation.accept(band.origin, excess)
                    }
                }
                boundary("B3") {
                    diffusion = blur(StageClearGlowV1.DIFFUSION_RADIUS, GpuTexture.Format.RGBA32F)
                    scan { band -> diffusion.accept(band.origin, band.glow(withDiffusion = false)) }
                }
            } else { timings?.skipped("B2"); timings?.skipped("B3") }
            boundary("B4") {
                if (strength != 0.0) StageClearMistV1.KERNELS.forEach { (radius, _) -> mist += blur(radius, GpuTexture.Format.RGBA32F) }
                scan { band ->
                    val glowed = band.guardedGlow()
                    nearWhite += GpuAnalysis.nearWhiteCount(glowed, width, glowed.height, timings = workTimings)
                    if (strength != 0.0) {
                        val source = band.draw("look/mist_source.frag", listOf("s_glowed" to glowed))
                        band.release(glowed); mist.forEach { it.accept(band.origin, source) }
                    }
                }
                val ratio = ((nearWhite.toDouble() / (width.toLong() * height) - StageClearMistV1.AUTO_START) /
                    StageClearMistV1.AUTO_SPAN).coerceIn(0.0, 1.0)
                autoStrength = 1 - StageClearMistV1.AUTO_REDUCTION * ratio
            }
            if (amount != 0.0) boundary("B5") {
                orton = blur(StageClearOrtonV1.RADIUS, GpuTexture.Format.RGBA32F)
                scan { band ->
                    val misted = band.misted()
                    val bright = band.draw("look/orton_prepare.frag", listOf("s_mist" to misted))
                    band.release(misted); orton.accept(band.origin, bright)
                }
            } else timings?.skipped("B5")
            boundary("FINAL") {
                val maxPixels = Math.multiplyExact(width, minOf(height, bandHeight))
                val bytes = ByteBuffer.allocateDirect(Math.multiplyExact(maxPixels, Int.SIZE_BYTES))
                val argb = IntArray(maxPixels)
                scan { band ->
                    val output = band.finish() ?: return@scan
                    gpuWork(workTimings, GpuExportDetail.FENCE_WAIT) {
                        GpuFence(egl).use { it.await(GpuFenceSite.EXPORT_READBACK_BAND, boundaryName, stop) }
                    }
                    bytes.clear()
                    val pixelTransfer = egl.pixelTransferOperations
                    pixelTransfer.prepareReadback(output.framebufferId)
                    gpuWork(workTimings, GpuExportDetail.READBACK) {
                        pixelTransfer.readRgba8(width, output.height, bytes)
                    }
                    egl.checkGl("read export band RGBA8")
                    bytes.position(0)
                    bytes.limit(Math.multiplyExact(Math.multiplyExact(width, output.height), Int.SIZE_BYTES))
                    gpuWork(workTimings, GpuExportDetail.ROW_PROCESS) {
                        val words = GpuExportRgba8.words(bytes)
                        repeat(output.height) { y ->
                            originalCheckpoint(stop)
                            GpuExportRgba8.readNextRow(words, argb, y * width, width)
                        }
                        originalCheckpoint(stop)
                        consumer.consume(band.origin, output.height, argb)
                    }
                }
            }
            return Result(quantiles.copyOf(), nearWhite, autoStrength, ledger.peakAllocatedBytes, times.toMap())
        }

        inner class Band(val origin: Int, private val inputTexture: GpuTexture) : AutoCloseable {
            private val owned = linkedSetOf(inputTexture)
            private var clippedSkin: GpuTexture? = null
            val rows = inputTexture.height
            fun own(texture: GpuTexture) = texture.also { owned += it }
            fun release(texture: GpuTexture) { if (texture in owned) { texture.close(); owned.remove(texture) } }
            fun draw(path: String, inputs: List<Pair<String, GpuTexture>>, format: GpuTexture.Format = GpuTexture.Format.RGBA32F,
                uniforms: (Int) -> Unit = {}): GpuTexture {
                val output = own(GpuTexture.create(egl, ledger, width, rows, format, pool))
                egl.passes().run(FragmentPass(egl.shaders().fragment(path), inputs.mapIndexed { unit, (name, texture) ->
                    TextureInput(name, texture, unit) }, output, uniforms = uniforms))
                return output
            }
            private fun expanded(field: GpuExportField) = own(field.band(origin, rows))
            fun profile(): GpuTexture {
                val profile = draw("r7/profile.frag", listOf("s_input" to inputTexture)) { program ->
                    commands.uniform3f(location(program, "u_warmthGain"), warmth[0].toFloat(), warmth[1].toFloat(), warmth[2].toFloat())
                    commands.uniform1i(location(program, "u_warmthOnly"), 0)
                }
                release(inputTexture)
                return profile
            }
            fun base(): GpuTexture {
                val profile = profile(); val smooth = expanded(tone)
                val toned = draw("r7/tone_apply.frag", listOf("s_input" to profile, "s_smoothLogLuma" to smooth)) { program ->
                    commands.uniform2f(location(program, "u_quantiles"), quantiles[0].toFloat(), quantiles[1].toFloat())
                }
                release(profile); release(smooth)
                val roi = own(GpuTexture.create(egl, ledger, width, rows, GpuTexture.Format.R32F, pool))
                commands.clearColorToZero(roi.framebufferId)
                val foundation = draw("r7/foundation.frag", listOf("s_input" to toned, "s_roi" to roi)) { program ->
                    commands.uniform1f(location(program, "u_gain"), gain)
                }
                release(toned); release(roi)
                val result = draw("r7/finish.frag", listOf("s_input" to foundation)); release(foundation)
                return result
            }
            private fun skinWeight(): GpuTexture = clippedSkin ?: run {
                val raw = expanded(skin)
                val result = draw("look/glow_skin_clip.frag", listOf("s_blurredSkin" to raw), GpuTexture.Format.R32F)
                release(raw); clippedSkin = result; result
            }
            fun glow(withDiffusion: Boolean = true): GpuTexture {
                val base = base()
                if (strength == 0.0) return base
                val skin = skinWeight()
                var kernel = 0
                val bloomBand = own(StageClearGlowGpu.accumulateBloom(base) { _, radius ->
                    check(radius == StageClearGlowV1.BLOOM_KERNELS[kernel].first)
                    bloom[kernel++].band(origin, rows)
                })
                val halo = expanded(halation)
                val inputs = listOf("s_base" to base, "s_skinWeight" to skin, "s_bloom" to bloomBand, "s_halation" to halo)
                var soft: GpuTexture? = null
                val result = if (withDiffusion && (StageClearGlowV1.DIFFUSION * strength).toFloat() != 0f) {
                    soft = expanded(diffusion)
                    draw("look/glow_diffusion.frag", inputs + ("s_soft" to soft)) { program ->
                        glowUniforms(program)
                        commands.uniform1f(location(program, "u_diffusionAmount"), (StageClearGlowV1.DIFFUSION * strength).toFloat())
                    }
                } else draw("look/glow_compose.frag", inputs, uniforms = ::glowUniforms)
                release(base); release(bloomBand); release(halo); soft?.let(::release)
                return result
            }
            private fun glowUniforms(program: Int) {
                commands.uniform1f(location(program, "u_bloomAmount"), (StageClearGlowV1.BLOOM * strength).toFloat())
                commands.uniform1f(location(program, "u_halationAmount"), (StageClearGlowV1.HALATION * strength).toFloat())
            }
            fun guardedGlow(): GpuTexture {
                val glowed = glow()
                if (faceCutFactor == 1.0) return glowed
                val scaled = draw("look/face_guard_gain.frag", listOf("s_glowed" to glowed)) {
                    commands.uniform1f(location(it, "u_factor"), faceCutFactor.toFloat())
                }
                release(glowed)
                return scaled
            }
            fun misted(): GpuTexture {
                val glowed = guardedGlow()
                if (strength == 0.0) return glowed
                check(mist.size == 2) { "Mist shader must match all kernels" }
                val halos = mist.map(::expanded)
                // The shared shader's last vertical pass is identity on these already expanded
                // band textures. Preserve its composition arithmetic without a shader copy.
                val identity = resample.weights(rows, rows, GpuResampleFilter.BILINEAR)
                val result = draw("look/mist_compose.frag", listOf("s_glowed" to glowed, "s_skinWeight" to skinWeight(),
                    "s_halo0" to halos[0], "s_halo1" to halos[1], "s_weights0" to identity.values,
                    "s_first0" to identity.first, "s_weights1" to identity.values, "s_first1" to identity.first)) { program ->
                    commands.uniform1f(location(program, "u_amount"), amount.toFloat())
                }
                release(glowed); halos.forEach(::release)
                return result
            }
            fun finish(): GpuTexture? {
                var current = misted()
                tap?.invoke(GpuStagePoint.MIST, origin, current)
                if (amount != 0.0) {
                    val soft = expanded(orton)
                    val mixed = draw("look/orton_mix.frag", listOf("s_mist" to current, "s_soft" to soft)); release(soft)
                    val protected = draw("look/orton_protect.frag", listOf("s_mist" to current, "s_mixed" to mixed,
                        "s_skinWeight" to skinWeight())) { program -> commands.uniform1f(location(program, "u_amount"), amount.toFloat()) }
                    release(mixed); release(current); current = protected
                }
                clippedSkin?.let(::release); clippedSkin = null
                val character = draw("look/character.frag", listOf("s_orton" to current)) { program ->
                    val aspect = width.toDouble() / height
                    commands.uniform2i(location(program, "u_imageSize"), width, height)
                    commands.uniform2i(location(program, "u_origin"), 0, origin)
                    commands.uniform2f(location(program, "u_aspect"), min(aspect, 1.0).toFloat(), max(aspect, 1.0).toFloat())
                    commands.uniform1f(location(program, "u_vignetteAmount"), (StageClearCharacterV1.VIGNETTE * strength).toFloat())
                    commands.uniform1f(location(program, "u_vibranceAmount"), (StageClearCharacterV1.VIBRANCE * strength).toFloat())
                }
                release(current)
                val cap = draw("look/skin_chroma_cap.frag", listOf("s_character" to character, "s_faceMask" to character)) {
                    commands.uniform1i(location(it, "u_hasFaceMask"), 0)
                }
                release(character)
                inspectBeforeShoulder?.let {
                    it(origin, cap)
                    release(cap)
                    return null
                }
                val shoulder = draw("look/shoulder.frag", listOf("s_skinCap" to cap)); release(cap)
                val encoded = draw("display/encode.frag", listOf("s_linear" to shoulder), GpuTexture.Format.RGBA8)
                release(shoulder)
                return encoded
            }
            override fun close() = closeAll(owned.toList().asReversed().map { texture -> { release(texture) } })
        }
        override fun close() {
            closeAll(fields.asReversed().map { field -> { field.close() } } + listOf(
                { resample.close() },
                { rgb16Lut?.close(); Unit },
                { pool?.close(); Unit },
            ))
        }
    }
    private fun closeAll(actions: List<() -> Unit>) {
        var failure: Throwable? = null
        actions.forEach { action ->
            try { action() } catch (problem: Throwable) {
                if (failure == null) failure = problem else if (failure !== problem) failure!!.addSuppressed(problem)
            }
        }
        failure?.let { throw it }
    }
    private fun location(program: Int, name: String) = egl.shaders().uncachedUniformLocation(program, name).also {
        check(it >= 0) { "Missing export uniform $name" }
    }
}
