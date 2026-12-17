package dev.cinematic.p0.photoroll

import android.content.Context
import android.annotation.TargetApi
import android.net.Uri
import android.os.CancellationSignal
import android.os.OperationCanceledException
import dev.cinematic.p0.face.AndroidCaptureFaceAnalysis
import dev.cinematic.p0.face.CaptureFaceAnalysis
import dev.cinematic.p0.face.FaceBoxComparison
import dev.cinematic.p0.face.FaceAnalysisBindingKey
import dev.cinematic.p0.face.FaceAnalysisResult
import dev.cinematic.p0.gpu.GpuPhotoAnalysis
import dev.cinematic.p0.face.FaceAnalysisStatus
import dev.cinematic.p0.face.FaceDetectorConfig
import dev.cinematic.p0.face.FaceDetectorOwner
import dev.cinematic.p0.gpu.StageClearPreviewInput
import dev.cinematic.p0.jpegrender.original.PreviewRasterMode
import dev.cinematic.p0.photoedit.AndroidPhotoEditRecipes
import dev.cinematic.p0.rawcapture.AndroidManualOriginal24Saves
import java.io.IOException
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicLong
import dev.cinematic.p0.rawcapture.DngVerificationStopped

/** Original-capable preview and its immutable manual save generation share one queue authority. */
@TargetApi(29)
internal class ManualDevelopPhotoRollRenderer(context: Context,
    private val resources: () -> PhotoRollResources,
) {
    private val app = context.applicationContext
    val mode = PhotoRollPreviewMode.MANUAL_DEVELOP
    val maxSourceBytes = 64L * 1024 * 1024

    private val originalEpoch = AtomicLong(0)
    private data class CheckedOriginal(val original: PhotoRollOriginal, val epoch: Long)
    @Volatile private var checkedOriginal: CheckedOriginal? = null

    /** Explicit retry only. */
    fun releaseUnusedMemoryForRetry() {
        discardTransientInputs()
    }

    fun discardTransientInputs() {
        originalEpoch.incrementAndGet()
        checkedOriginal = null

    }

    private fun checked(original: PhotoRollOriginal): CheckedOriginal = checkedOriginal?.takeIf {
        it.epoch == originalEpoch.get() && it.original.reference == original.reference
    } ?: throw PhotoRollSourceFailure("原本の確認が失効しました。写真を開き直してください")

    internal data class GpuInput(val original: PhotoRollOriginal,
        val input: dev.cinematic.p0.raw.LinearSrgbImage,
        val geometry: dev.cinematic.p0.jpegrender.original.Original24PreflightGeometry,
        val values: dev.cinematic.p0.photoedit.PhotoEditValues,
        val retainedSave: PhotoRollJpegSaveOwner?,
        val rasterMode: PreviewRasterMode = PreviewRasterMode.HALF_CANDIDATE,
        val analysis: GpuPhotoAnalysis? = null,
        val captureMetadata: DevelopCaptureMetadata = DevelopCaptureMetadata.EMPTY)

    private val initialCache = InitialPreviewSavedCache()
    fun clearInitialPreviewCache() = initialCache.clear()

    /** Called once per open/retry, on IO. The frame loop never reopens the original. */
    fun openGpu(repository: PhotoRollRepository, uri: Uri, fromFiles: Boolean,
        cancellation: CancellationSignal, deadline: dev.cinematic.p0.gpu.preview.GpuInputRequestDeadline,
        admitted: (Throwable?) -> Unit,
        guide: ((InitialPreviewFrame) -> Unit)? = null,
        values: (PhotoRollOriginal) -> dev.cinematic.p0.photoedit.PhotoEditValues): GpuInput {
        val epoch = originalEpoch.get()
        var selectedValues: dev.cinematic.p0.photoedit.PhotoEditValues? = null
        val cacheGeneration = initialCache.generation()
        // Decode the editor input at half resolution. Early guides use saved JPEGs.
        val rasterMode = PreviewRasterMode.HALF_CANDIDATE
        val recipes = AndroidPhotoEditRecipes(app)
        val loaded = awaitTrialPreview(GpuPhotoRollInputs.open(app, resources, repository, uri, fromFiles,
            maxSourceBytes, cancellation, deadline, admitted, rasterMode, beforeExactDecode = if (guide == null) null else { original, geometry, _, signal, _ ->
                val current = values(original).also { selectedValues = it }
                InitialPreviewGuide.load(app, original, geometry, current, signal,
                    initialCache, cacheGeneration,
                    half = null)?.let(guide)
            }, analyzePhoto = analyze@{ original, image, geometry, _, stop ->
                // Binding scope is always FULL (design §5.3): face boxes are normalized to the
                // oriented visible raster, so preview (HALF) and save (FULL) share one result (§1.2).
                val bindingKey = FaceAnalysisBindingKey(
                    originalFingerprint = original.reference.fingerprint,
                    geometry = geometry.copy(activeArea = null),
                    rasterScope = PreviewRasterMode.FULL.scope,
                )
                AndroidCaptureFaceAnalysis.read(app, bindingKey, geometry)?.let {
                    return@analyze StageClearPreviewInput.analyze(image, stop, it)
                }
                val persisted = try {
                    recipes.readFaceAnalysis(original.reference, bindingKey)
                } catch (_: IOException) {
                    // Preserve corrupt-file failure without fabricating VERIFIED_NONE or overwriting.
                    return@analyze StageClearPreviewInput.analyze(image, stop, FaceAnalysisResult.failed(bindingKey))
                }
                val outcome = StageClearPreviewInput.analyzeWithFaceDetection(
                    context = app,
                    input = image,
                    bindingKey = bindingKey,
                    persisted = persisted,
                    detector = FaceDetectorOwner.shared,
                    stop = stop,
                )
                if (outcome.shouldPersist) {
                    try {
                        recipes.saveFaceAnalysis(original.reference, outcome.faceAnalysis).get()
                    } catch (failure: ExecutionException) {
                        throw (failure.cause ?: failure)
                    }
                }
                outcome.analysis
            }) { epoch != originalEpoch.get() },
            cancellation, awaitCancelledOwner = true)
        cancellation.throwIfCanceled()
        if (epoch != originalEpoch.get()) throw DngVerificationStopped()
        checkedOriginal = CheckedOriginal(loaded.original, epoch)
        return GpuInput(loaded.original, loaded.image, loaded.geometry, selectedValues ?: values(loaded.original),
            AndroidManualOriginal24Saves.knownPrepared(loaded.original.reference)?.let { ManualDevelopJpegSaveOwner(it, resources) },
            loaded.rasterMode, loaded.analysis, loaded.captureMetadata)
    }

    /**
     * Explicit user-initiated face re-detection entry point (design §5.4 P2).
     * Never triggered automatically; replaces the persisted FaceAnalysisResult when completed.
     */
    fun redetectFaces(
        loaded: GpuInput,
        cancellation: CancellationSignal,
        config: FaceDetectorConfig = FaceDetectorConfig.DEFAULT,
        admitWrite: () -> Boolean = { !cancellation.isCanceled },
    ): FaceAnalysisResult {
        checked(loaded.original)
        cancellation.throwIfCanceled()
        val bindingKey = FaceAnalysisBindingKey(
            originalFingerprint = loaded.original.reference.fingerprint,
            geometry = loaded.geometry.copy(activeArea = null),
            rasterScope = PreviewRasterMode.FULL.scope,
            detectorId = config.detectorId,
        )
        val outcome = StageClearPreviewInput.analyzeWithFaceDetection(
            context = app,
            input = loaded.input,
            bindingKey = bindingKey,
            persisted = null,
            detector = FaceDetectorOwner.shared,
            config = config,
            forceRedetect = true,
            stop = { cancellation.isCanceled },
        )
        if (outcome.faceAnalysis.status == FaceAnalysisStatus.CANCELLED || cancellation.isCanceled) {
            throw OperationCanceledException()
        }
        // A failed/not-ready re-run must not replace the stored result (it would block the save);
        // the screen keeps the previous frames and reports the failure.
        if (outcome.shouldPersist && outcome.faceAnalysis.isVerified) {
            checked(loaded.original)
            // The write may wait behind other recipe IO; a cancel accepted meanwhile must keep the stored result.
            val written = try {
                AndroidPhotoEditRecipes(app).saveFaceAnalysis(loaded.original.reference, outcome.faceAnalysis, admitWrite).get()
            } catch (failure: ExecutionException) {
                throw (failure.cause ?: failure)
            }
            if (!written) throw OperationCanceledException()
        }
        return outcome.faceAnalysis
    }

    data class FaceDiagnostic(
        val capture: CaptureFaceAnalysis.Diagnostic,
        val detected: FaceAnalysisResult,
        val comparison: FaceBoxComparison.Result,
    )

    fun diagnoseFaces(loaded: GpuInput, stop: () -> Boolean): FaceDiagnostic {
        check(dev.cinematic.p0.CAPTURE_DIAGNOSTICS_AVAILABLE)
        checked(loaded.original)
        val config = FaceDetectorConfig.DEFAULT
        val key = FaceAnalysisBindingKey(
            originalFingerprint = loaded.original.reference.fingerprint,
            geometry = loaded.geometry.copy(activeArea = null),
            rasterScope = PreviewRasterMode.FULL.scope,
            detectorId = config.detectorId,
        )
        val capture = CaptureFaceAnalysis.diagnosticResolve(key, loaded.geometry) {
            AndroidCaptureFaceAnalysis.readRecord(app, it)
        }
        if (stop()) throw OperationCanceledException()
        val detected = StageClearPreviewInput.analyzeWithFaceDetection(
            context = app, input = loaded.input, bindingKey = key, persisted = null,
            detector = FaceDetectorOwner.shared, config = config, forceRedetect = true, stop = stop,
        ).faceAnalysis
        checked(loaded.original)
        return FaceDiagnostic(capture, detected, FaceBoxComparison.compare(capture.mapped, detected.boxes))
    }

    /** Metadata may wait behind another photo's export. Never put this on the input/display path. */
    fun restoreGpuSave(loaded: GpuInput, cancellation: CancellationSignal): PhotoRollJpegSaveOwner? {
        val epoch = originalEpoch.get()
        val restored = awaitTrialPreview(AndroidManualOriginal24Saves.restorePreparedGpu(app,
            loaded.original.reference, loaded.geometry) { cancellation.isCanceled || epoch != originalEpoch.get() }, cancellation)
        cancellation.throwIfCanceled()
        return restored?.let { ManualDevelopJpegSaveOwner(it, resources) }
    }

    /** URI is used only to pause this exact live export, never to authorize new source content. */
    internal data class ActiveGpuSave(val source: dev.cinematic.p0.rawcapture.SharedOriginalReference,
        val save: PhotoRollJpegSaveOwner, val values: dev.cinematic.p0.photoedit.PhotoEditValues)
    fun activeGpuSave(uri: String): ActiveGpuSave? {
        val handle = ForegroundExports.gate.active()?.value?.identity as?
            AndroidManualOriginal24Saves.ManualOriginal24Handle ?: return null
        return handle.takeIf { it.request.source.uri == uri }?.let {
            ActiveGpuSave(it.request.source, ManualDevelopJpegSaveOwner(it, resources),
                dev.cinematic.p0.photoedit.PhotoEditValues(it.appliedStrength, it.appliedAdjustments.warmth, it.appliedAdjustments.exposureEv))
        }
    }

    /** A committed recipe gets its own existing save generation, never a GPU-frame-side write. */
    fun prepareGpuSave(loaded: GpuInput, values: dev.cinematic.p0.photoedit.PhotoEditValues,
        cancellation: CancellationSignal): PhotoRollJpegSaveOwner {
        val original = loaded.original
        checked(original)
        val handle = awaitTrialPreview(AndroidManualOriginal24Saves.prepareGpu(app, original.reference, loaded.geometry,
            values.strength, resources().developConditions(true),
            dev.cinematic.p0.photoedit.PhotoAdjustmentPolicy.adjustments(values)) { cancellation.isCanceled },
            cancellation, awaitCancelledOwner = true)
        cancellation.throwIfCanceled()
        require(handle.matches(original.reference) && handle.geometry == loaded.geometry &&
            handle.appliedStrength == values.strength &&
            handle.appliedAdjustments == dev.cinematic.p0.photoedit.PhotoAdjustmentPolicy.adjustments(values))
        return ManualDevelopJpegSaveOwner(handle, resources)
    }
}

internal fun <T> awaitTrialPreview(
    future: java.util.concurrent.CompletableFuture<T>,
    cancellation: CancellationSignal,
    awaitCancelledOwner: Boolean = false,
): T {
    try {
        while (true) {
            cancellation.throwIfCanceled()
            try { return future.get(250, TimeUnit.MILLISECONDS) }
            catch (_: TimeoutException) { /* Keep checking cancellation while the queue owns its work. */ }
            catch (failure: ExecutionException) { throw (failure.cause ?: failure) }
            catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                throw OperationCanceledException()
            }
        }
    } finally {
        // A cancelled await is not proof that the queue producer released its resources.
        // Only the existing IO caller waits; normal mode keeps its old behavior.
        if (awaitCancelledOwner) awaitPreviewOwnerCompletion(future)
    }
}
