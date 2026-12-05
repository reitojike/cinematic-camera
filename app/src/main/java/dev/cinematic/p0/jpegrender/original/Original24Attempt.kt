package dev.cinematic.p0.jpegrender.original

import dev.cinematic.p0.face.BaseEvSource
import dev.cinematic.p0.face.BaseExposure
import dev.cinematic.p0.face.FaceAnalysisStatus
import dev.cinematic.p0.face.FaceExposureEvidence
import dev.cinematic.p0.face.FaceMetering
import dev.cinematic.p0.rawcapture.SaveAuthorityBoundary

import android.graphics.Bitmap
import dev.cinematic.p0.saveprogress.SaveProgressSink
import dev.cinematic.p0.saveprogress.SaveProgressPhase
import dev.cinematic.p0.saveprogress.bestEffort
import android.content.Context
import android.os.CancellationSignal
import android.os.Looper
import android.os.ParcelFileDescriptor
import dev.cinematic.p0.raw.R7PreviewInputs
import dev.cinematic.p0.raw.original.*
import dev.cinematic.p0.rawcapture.*
import dev.cinematic.p0.metrics.SaveTiming
import dev.cinematic.p0.metrics.SaveTimingStage
import dev.cinematic.p0.metrics.measured
import dev.cinematic.p0.metrics.timingBestEffort
import dev.cinematic.p0.face.FaceAnalysisBindingKey
import dev.cinematic.p0.face.FaceAnalysisResult
import dev.cinematic.p0.gpu.export.GpuExportTimings
import dev.cinematic.p0.photoedit.AndroidPhotoEditRecipes
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.*
import org.json.JSONObject

internal data class Original24Request(val captureId: String, val generation: Long,
    val source: SharedOriginalReference, val strength: Double = .5,
    val adjustments: dev.cinematic.p0.raw.PhotoAdjustments = dev.cinematic.p0.raw.PhotoAdjustments.NONE) {
    init { requireCaptureId(captureId); require(generation > 0 && strength.isFinite() && strength in 0.0..1.0) }
    val recipe get() = ManualOriginal24Render.recipe(strength, adjustments)
}

/** Actual original-size JPEG and observations, deliberately not CompletedRender or a save authority. */
internal data class Original24RenderedJpeg(val request: Original24Request, val output: JpegOutputDescription,
    val fingerprint: OriginalFingerprint, val geometry: OriginalRasterGeometry, val externalEv: Double,
    val observedGeometry: Original24PreflightGeometry,
    val faceAnalysis: FaceAnalysisResult? = null,
    val exposureEvidence: FaceExposureEvidence? = null) {
    val face get() = exposureEvidence?.face ?: RenderedFaceState.NOT_RUN
    val exposure get() = RenderedExposureState.DIAGNOSTIC
    val profile get() = AutoInputProfile.UNKNOWN
}

/** Existing IO/coordinator's synchronous attempt. Does not create a queue, publish, or enroll a renderer. */
internal class Original24Attempt(context: Context, private val request: Original24Request, private val io: AutoRenderIo,
    private val scratchDirectory: File, private val trace: OriginalStageTrace? = null,
    private val saveTiming: SaveTiming? = null, private val progress: SaveProgressSink? = null,
    private val readPersistedFaceAnalysis: ((SharedOriginalReference, FaceAnalysisBindingKey) -> FaceAnalysisResult?)? = null,
    private val requireVerifiedFaces: Boolean = false) : AutoCloseable {
    private fun recordDecodeConfig(metadata: JSONObject) {
        val timing = saveTiming ?: return
        timing.recordDecodeConfig(metadata.optLong("threads", 0))
    }

    private val context = context.applicationContext
    private val active = AtomicBoolean(false)
    private var started = false
    private var closed = false
    private var jpegOutputStarted = false
    /** Set only after the failing attempt's final cleanup, never just because no proof returned. */
    var cancellationBeforeJpegConfirmed = false
        private set
    private val signal = CancellationSignal()
    private val resources = DngIoResources()
    private var sourceFd: AutoReadOnlyDescriptor? = null
    private var rasterFd: ParcelFileDescriptor? = null
    private var workspace: OriginalRasterWorkspace? = null
    private var rawRaster: OriginalRasterFile? = null
    private var gpuOutput: Original24GpuOutput? = null
    val hasUnreleasedResources get() = sourceFd != null || rasterFd != null || resources.hasOpenResources ||
        rawRaster?.hasPendingOwners == true || workspace != null || gpuOutput?.hasUnreleasedResources == true
    fun requestStop() = signal.cancel()

    fun render(shouldStop: () -> Boolean): Original24RenderedJpeg {
        check(active.compareAndSet(false, true))
        var failure: Throwable? = null
        try {
            check(Looper.myLooper() != Looper.getMainLooper())
            check(!started && !closed); started = true
            require(request.source.fingerprint.bytes <= 64L * 1024 * 1024)
            val stop = { SaveAuthorityBoundary.timed { signal.isCanceled || shouldStop() } }
            fun checkpoint() = SaveAuthorityBoundary.durable { originalCheckpoint(stop) }
            fun verify() = DngContentVerifier.verify(request.source.fingerprint, { resources.input(io.openOriginal()) }, stop)
            checkpoint(); Original24Resources.requireAvailable(context)
            originalStage(trace, OriginalStage.SOURCE_VERIFY_BEFORE) { verify() }
            val work = OriginalRasterWorkspace(scratchDirectory).also { workspace = it }
            // The decode pass can produce at most 144MB RGB16. Leave the row-renderer and reserve disk intact.
            if (scratchDirectory.usableSpace < 2L * 1024 * 1024 * 1024) throw IOException("Insufficient original workspace")
            // Bind the exact native input to the fingerprint, even if a provider changes its URI/FD mapping.
            // This is one bounded attempt snapshot, removed after confirmed success; never a permanent mirror.
            val snapshot = File(scratchDirectory, "source-snapshot.dng")
            originalStage(trace, OriginalStage.SOURCE_SNAPSHOT) { DngContentVerifier.copy(request.source.fingerprint, { resources.input(io.openOriginal()) }, {
                resources.output(java.nio.file.Files.newOutputStream(snapshot.toPath(),
                    java.nio.file.StandardOpenOption.CREATE_NEW, java.nio.file.StandardOpenOption.WRITE,
                    java.nio.file.LinkOption.NOFOLLOW_LINKS))
            }, stop) }
            val raw = File(scratchDirectory, "source-linear.rgb16")
            check(raw.createNewFile())
            rasterFd = ParcelFileDescriptor.open(raw, ParcelFileDescriptor.MODE_READ_WRITE)
            val immutableFd = ParcelFileDescriptor.open(snapshot, ParcelFileDescriptor.MODE_READ_ONLY)
            sourceFd = object : AutoReadOnlyDescriptor {
                override val fd get() = immutableFd.fd
                override fun close() = immutableFd.close()
            }
            val metadata = JSONObject(originalStage(trace, OriginalStage.NATIVE_DECODE) {
                try { NativeOriginalRaster.decode24(requireNotNull(sourceFd).fd, requireNotNull(rasterFd).fd, signal) }
                catch (error: IOException) {
                    // The native decoder reports this fixed cancellation code as IOException.
                    if (error.message == "DNG_CANCELLED") throw java.util.concurrent.CancellationException("Native decode stopped").apply { initCause(error) }
                    throw error
                }
            })
            timingBestEffort { recordDecodeConfig(metadata) }
            originalStage(trace, OriginalStage.DECODE_CLOSE) { closeDescriptorOwners() }
            checkpoint(); Original24Resources.requireAvailable(context, checkMemory = false)
            val width = metadata.getInt("width"); val height = metadata.getInt("height")
            validateOriginalSize(width, height)
            saveTiming?.pixels(width, height)
            val sourceWidth = metadata.getInt("sourceWidth"); val sourceHeight = metadata.getInt("sourceHeight")
            val orientation = metadata.getInt("orientation")
            val observedGeometry = Original24PreflightGeometry(metadata.getInt("rawWidth"), metadata.getInt("rawHeight"),
                sourceWidth, sourceHeight, orientation, width, height, metadata.getInt("cropLeft"), metadata.getInt("cropTop"))
            val geometry = OriginalRasterGeometry(sourceWidth, sourceHeight, orientation, width, height, true)
            if (metadata.getInt("bits") != 16 || metadata.getInt("channels") != 3 || metadata.getInt("halfSize") != 0 ||
                metadata.getLong("pixelsWritten") != width.toLong() * height ||
                metadata.getString("color") != "linear-sRGB-D65" || metadata.getString("scope") != "PRELIMINARY_ORIGINAL_NO_FACE_NO_VERIFIED_EV" ||
                width != geometry.orientedWidth || height != geometry.orientedHeight || raw.length() != width.toLong() * height * 6)
                throw IOException("Original raster observations differ")
            val source = OriginalRasterFile(raw, width, height, 2).also { rawRaster = it }
            val scale = min(1.0, 1024.0 / max(width, height))
            val outW = max(4, floor(width * scale).toInt())
            val outH = max(4, floor(height * scale).toInt())
            val bindingKey = FaceAnalysisBindingKey(request.source.fingerprint, observedGeometry, PreviewRasterMode.FULL.scope)
            val faceAnalysis = resolveFaceAnalysisForSave(bindingKey)
            if (requireVerifiedFaces && !faceAnalysis.status.isVerified) throw IOException("Face analysis is unverified")
            val hasFaces = faceAnalysis.status == FaceAnalysisStatus.VERIFIED_FACES
            val (faceInput, centralRgb) = originalStage(trace, OriginalStage.ANALYSIS_REDUCE) {
                if (hasFaces) {
                    val reduced = OriginalFields.reduce(source, outW, outH, 3, stop) { row, output ->
                        row.copyInto(output)
                    }.reducedRgb()
                    val x0 = outW / 4
                    val y0 = outH / 4
                    val rowSize = (3 * outW / 4 - x0) * 3
                    val central = FloatArray(rowSize * (3 * outH / 4 - y0)) { index ->
                        reduced[((y0 + index / rowSize) * outW + x0) * 3 + index % rowSize]
                    }
                    reduced to central
                } else null to OriginalFields.reduceCentralRgb(source, outW, outH, stop)
            }
            val exposure = originalStage(trace, OriginalStage.CONTROL_PREPARE) {
                val metered = R7PreviewInputs.meterCentralRgb(
                    centralRgb,
                    outW,
                    outH,
                    R7PreviewInputs.Source.LIBRAW_PRELIMINARY_AS_SHOT,
                    stop,
                )
                faceInput?.let { FaceMetering.baseEv(it, faceAnalysis, metered.externalBaseEv, stop) }
                    ?: BaseExposure(metered.externalBaseEv, BaseEvSource.CENTRAL_P97)
            }
            val ev = exposure.baseEv + request.adjustments.exposureEv
            var guardFactor = 1.0
            // Match the bounded preview's relative WB BEFORE R7 without a full-frame Float copy.
            val red = 2.0.pow(request.adjustments.warmth / 200.0)
            val blue = 2.0.pow(-request.adjustments.warmth / 200.0)
            val norm = .2126 * red + .7152 + .0722 * blue
            val gains = doubleArrayOf(red / norm, 1.0 / norm, blue / norm)
            checkpoint(); Original24Resources.requireAvailable(context, checkMemory = false)
            val digest = MessageDigest.getInstance("SHA-256")
            var encodedBytes = 0L
            var bitmap: Bitmap? = null
            try {
                originalStage(trace, OriginalStage.BITMAP_PACK) {
                // Retain before invoking the observer: a reporting failure must also recycle it.
                val packed = originalStage(trace, OriginalStage.BITMAP_ALLOC) {
                    Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also { bitmap = it }
                }
                packed.setHasAlpha(false)
                run {
                    val gpu = Original24GpuOutput(context.assets).also { gpuOutput = it }
                    // source is still as-shot. GPU applies the same gains exactly once before R7.
                    var gpuTimings: GpuExportTimings? = null
                    dev.cinematic.p0.metrics.timingBestEffort { if (saveTiming != null) gpuTimings = GpuExportTimings() }
                    var gpuCompleted = false
                    try { measured(saveTiming, SaveTimingStage.GPU_RENDER) {
                        bestEffort { progress?.phase(SaveProgressPhase.DEVELOPING) }
                        gpu.renderBands(source, ev, gains, request.strength, stop, gpuTimings, progress,
                            forceReaderBoundaries = SaveAuthorityBoundary.isObserving,
                            guardInput = faceInput,
                            guardMask = faceInput?.let { faceAnalysis.toFaceMask(outW, outH, stop) },
                            guardApplied = { guardFactor = it }) { origin, rows, argb ->
                            packed.setPixels(argb, 0, width, 0, origin, width, rows)
                        }
                        gpuCompleted = true
                    } } finally { gpuTimings?.drain(saveTiming, gpuCompleted) }
                    gpu.close(); gpuOutput = null
                }
                }
                checkpoint()
                // Crossing this boundary is irreversible evidence, even if openOutput/encode fails.
                jpegOutputStarted = true
                bestEffort { progress?.phase(SaveProgressPhase.ENCODING) }
                originalStage(trace, OriginalStage.JPEG_ENCODE) { resources.output(io.openOutput()).use { output ->
                    val bounded = object : OutputStream() {
                        override fun write(value: Int) = write(byteArrayOf(value.toByte()), 0, 1)
                        override fun write(bytes: ByteArray, offset: Int, count: Int) {
                            originalCheckpoint(stop)
                            if (count < 0 || count.toLong() > JpegOutputDescription.MAX_JPEG_BYTES - encodedBytes) throw IOException("Original JPEG byte limit")
                            output.write(bytes, offset, count); digest.update(bytes, offset, count); encodedBytes += count
                            originalCheckpoint(stop)
                        }
                        override fun flush() = output.flush()
                        override fun close() = throw IOException("Codec must not close owner output")
                    }
                    checkpoint()
                    if (!requireNotNull(bitmap).compress(Bitmap.CompressFormat.JPEG, 95, bounded)) throw IOException("Original JPEG codec failed")
                    bounded.flush(); checkpoint()
                } }
            } finally { bitmap?.recycle() }
            bestEffort { progress?.phase(SaveProgressPhase.SAVING) }
            val fingerprint = OriginalFingerprint(encodedBytes, digest.digest().joinToString("") { "%02x".format(it) })
            val observed = originalStage(trace, OriginalStage.JPEG_INSPECT) {
                AndroidJpegInspector().inspect({ resources.input(io.openOutputRead()) }, encodedBytes, stop)
            }
            if (observed.fingerprint != fingerprint || observed.output.width != width || observed.output.height != height ||
                observed.output.orientation != 1 || observed.output.color != "sRGB") throw IOException("Original JPEG readback differs")
            originalStage(trace, OriginalStage.SOURCE_VERIFY_AFTER) { verify() }; checkpoint()
            originalStage(trace, OriginalStage.RESOURCE_CLOSE) { closeOwners() }
            checkpoint()
            originalStage(trace, OriginalStage.SCRATCH_CLEANUP) {
                disposeScratch()
            }
            checkpoint()
            val evidence = if (faceAnalysis.status.isVerified) FaceExposureEvidence(
                faceAnalysis.status.toRenderedFaceState(), exposure.baseEvSource, exposure.baseEv,
                request.adjustments.exposureEv, log2(guardFactor)) else null
            return Original24RenderedJpeg(request, observed.output, fingerprint, geometry, ev, observedGeometry, faceAnalysis, evidence)
        } catch (error: Throwable) { failure = error; throw error }
        finally {
            try { originalStage(trace, OriginalStage.RESOURCE_CLOSE) { closeOwners(); disposeScratch() } }
            catch (cleanup: Throwable) {
                val primary = failure
                if (primary == null) throw cleanup
                if (primary !== cleanup) primary.addSuppressed(cleanup)
            } finally { active.set(false) }
            // Disposable copies and the Bitmap have all closed before granting this evidence.
            cancellationBeforeJpegConfirmed = !jpegOutputStarted && !hasUnreleasedResources &&
                failure?.suppressed?.isEmpty() == true && (failure is java.util.concurrent.CancellationException ||
                failure is android.os.OperationCanceledException || failure is DngVerificationStopped)
        }
    }

    /**
     * Reuse persisted FaceAnalysisResult for save/re-save without auto re-detection (design §5.4 P2).
     * Binding-key mismatch or absence yields NOT_RUN; storage corruption yields FAILED (never VERIFIED_NONE).
     */
    private fun resolveFaceAnalysisForSave(expectedKey: FaceAnalysisBindingKey): FaceAnalysisResult {
        val reader = readPersistedFaceAnalysis ?: { source, key ->
            AndroidPhotoEditRecipes(context).readFaceAnalysis(source, key)
        }
        return try {
            val stored = reader(request.source, expectedKey)
            stored?.resolveFor(expectedKey) ?: FaceAnalysisResult.notRun(expectedKey)
        } catch (_: IOException) {
            FaceAnalysisResult.failed(expectedKey)
        }
    }

    private fun closeDescriptorOwners() {
        sourceFd?.close(); sourceFd = null
        rasterFd?.close(); rasterFd = null
    }
    private fun closeOwners() {
        // Never tear down files while a GPU owner has an unconfirmed drain/close.
        gpuOutput?.close(); gpuOutput = null
        var failure: Throwable? = null
        fun close(action: () -> Unit) { try { action() } catch (e: Throwable) { if (failure == null) failure = e else if (failure !== e) failure!!.addSuppressed(e) } }
        close { sourceFd?.close(); sourceFd = null }
        close { rasterFd?.close(); rasterFd = null }
        close { resources.releaseAll()?.let { throw it } }
        close { rawRaster?.closePending() }
        close { workspace?.closePending() }
        failure?.let { throw it }
    }
    override fun close() {
        check(active.compareAndSet(false, true))
        try { closed = true; closeOwners(); disposeScratch() } finally { active.set(false) }
    }
    /** Keep the directory owned until every known temporary file is removed. Retriable on close(). */
    private fun disposeScratch() {
        val work = workspace ?: return
        check(sourceFd == null && rasterFd == null && !resources.hasOpenResources &&
            rawRaster?.hasPendingOwners != true && !work.hasPendingOwners)
        java.nio.file.Files.deleteIfExists(File(scratchDirectory, "source-linear.rgb16").toPath())
        java.nio.file.Files.deleteIfExists(File(scratchDirectory, "source-snapshot.dng").toPath())
        work.disposeConfirmed()
        rawRaster = null
        workspace = null
    }
}
