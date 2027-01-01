package dev.cinematic.p0.rawcapture

import dev.cinematic.p0.face.AndroidCaptureFaceAnalysis
import dev.cinematic.p0.face.FaceAnalysisBindingKey
import dev.cinematic.p0.face.FaceAnalysisResult
import dev.cinematic.p0.jpegrender.original.PreviewRasterMode
import dev.cinematic.p0.photoedit.AndroidPhotoEditRecipes
import dev.cinematic.p0.photoroll.AndroidCameraRollMarks
import dev.cinematic.p0.face.FaceAnalysisStatus

import android.content.Context
import dev.cinematic.p0.saveprogress.SaveProgressStore
import dev.cinematic.p0.saveprogress.SaveProgressSink
import dev.cinematic.p0.saveprogress.SaveProgressPhase
import dev.cinematic.p0.saveprogress.bestEffort
import android.net.Uri
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import androidx.annotation.RequiresApi
import dev.cinematic.p0.jpegrender.original.Original24Attempt
import dev.cinematic.p0.jpegrender.original.Original24Request
import dev.cinematic.p0.jpegrender.original.Original24Resources
import dev.cinematic.p0.raw.PhotoAdjustments
import dev.cinematic.p0.jpegrender.original.Original24Preflight
import dev.cinematic.p0.jpegrender.original.Original24PreflightGeometry
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardOpenOption
import java.util.UUID
import java.util.concurrent.CompletableFuture

/** Process-retained original-trial authority. All metadata, generation and publication use the sole
 * existing queue IO owner. Preparing never generates a JPEG or inserts a shared row. */
@RequiresApi(29)
internal object AndroidManualOriginal24Saves {
    private val authorities = mutableMapOf<Pair<String, SharedOriginalReference>, Authority>() // Queue IO only.
    // Queue-published immutable index; readers never access Authority's mutable maps.
    @Volatile private var prepared = emptyMap<SharedOriginalReference, ManualOriginal24Handle>()
    fun knownPrepared(source: SharedOriginalReference): ManualOriginal24Handle? = prepared[source]

    /** Only ordinary GPU cold-open hydration, after the input's existing source/geometry checks. */
    fun restorePreparedGpu(context: Context, source: SharedOriginalReference, geometry: Original24PreflightGeometry,
        shouldStop: () -> Boolean): CompletableFuture<ManualOriginal24Handle?> {
        val app = context.applicationContext
        val queue = AndroidManualDevelopQueue.get(app)
        return queue.manualOriginalIo {
            if (shouldStop()) throw java.util.concurrent.CancellationException("GPU restoration stopped")
            if (app.packageName != "dev.cinematic.p0") return@manualOriginalIo prepared[source]
            val authority = authorities.getOrPut(app.noBackupFilesDir.canonicalPath to source) { Authority(app, source) }
            authority.restore(queue, geometry)?.also { prepared = prepared + (source to it) }
        }
    }
    /** Serial metadata-IO barrier retained for callers; GPU/GL owners drain separately. */
    fun discardPreview(context: Context): CompletableFuture<Unit> =
        AndroidManualDevelopQueue.get(context).manualOriginalIo { Unit }

    fun prepare(context: Context, source: SharedOriginalReference, strength: Double,
        conditions: ManualDevelopConditions, adjustments: PhotoAdjustments = PhotoAdjustments.NONE,
        shouldStop: () -> Boolean = { false }): CompletableFuture<ManualOriginal24Handle> {
        val app = context.applicationContext
        val queue = AndroidManualDevelopQueue.get(app)
        return queue.manualOriginalIo {
            if (shouldStop()) throw java.util.concurrent.CancellationException("Trial preparation stopped")
            val key = app.noBackupFilesDir.canonicalPath to source
            val authority = authorities.getOrPut(key) { Authority(app, source) }
            authority.prepare(queue, strength, adjustments, conditions, shouldStop)
        }
    }

    /** GPU input already proved this exact fingerprint and native geometry on its own owner.
     * Only metadata is serialized here; never re-enter the CPU preview/preflight admission. */
    fun prepareGpu(context: Context, source: SharedOriginalReference, geometry: Original24PreflightGeometry,
        strength: Double, conditions: ManualDevelopConditions, adjustments: PhotoAdjustments,
        shouldStop: () -> Boolean): CompletableFuture<ManualOriginal24Handle> {
        val app = context.applicationContext
        val queue = AndroidManualDevelopQueue.get(app)
        return queue.manualOriginalIo {
            if (shouldStop()) throw java.util.concurrent.CancellationException("GPU save preparation stopped")
            val authority = authorities.getOrPut(app.noBackupFilesDir.canonicalPath to source) { Authority(app, source) }
            authority.prepare(queue, strength, adjustments, conditions, shouldStop, geometry)
                .also { prepared = prepared + (source to it) }
        }
    }

    private class Authority(private val app: Context, private val source: SharedOriginalReference) {
        private val id = ManualOriginal24Requests.identity(source)
        private val root = File(app.noBackupFilesDir, "raw-captures")
        private val handles = mutableMapOf<Long, ManualOriginal24Handle>()
        private val recoveryConsents = mutableMapOf<Long, ExplicitRecoveryExports>()
        private val recoveryRendererContract = "GPU:${ManualOriginal24Render.CONTRACT.renderer}:${ManualOriginal24AttemptCodec.EXECUTION_VERSION}"
        private val preflightResources = DngIoResources()
        private var preflightFd: ParcelFileDescriptor? = null
        private var preflightSnapshot: File? = null
        private var preflightSlot: ManualDevelopCoordinator.Attempt? = null
        private var geometry: Original24PreflightGeometry? = null
        private var currentRequest: Original24Request? = null // Same serialized metadata owner as publication.
        private val requests = ManualOriginal24Requests(source,
            AndroidAtomicJournalStorage(File(app.noBackupFilesDir, "manual-original24-requests"), id,
                CaptureJournalFile.MANUAL_REQUEST), ::canSupersede)

        private fun generationFiles(request: Original24Request) = RenderedJpegFiles(root, id, request.generation)
        private fun storage(request: Original24Request, kind: CaptureJournalFile): AtomicJournalStorage {
            val directory = generationFiles(request).generationRoot()
            val storage = AndroidAtomicJournalStorage(requireNotNull(directory.parentFile), request.generation.toString(), kind)
            return when (kind) {
                CaptureJournalFile.MANUAL_REQUEST, CaptureJournalFile.MANUAL_ATTEMPT,
                CaptureJournalFile.JPEG_PUBLICATION -> storage.checkingSaveAuthority()
                else -> storage
            }
        }
        private fun journal(request: Original24Request) = JpegPublicationJournal(id, request.generation,
            storage(request, CaptureJournalFile.JPEG_PUBLICATION))
        private fun consent(request: Original24Request) = recoveryConsents.getOrPut(request.generation) {
            ExplicitRecoveryExports(storage(request, CaptureJournalFile.EXPLICIT_RECOVERY_EXPORT))
        }
        @Volatile private var window: Pair<Original24Request, SaveAuthorityWindow>? = null
        private fun authoritative(request: Original24Request): Boolean {
            val current = window
            return if (current != null && current.first == request) current.second.check(SaveAuthorityBoundary.force) {
                currentRequest == request && !preflightResources.hasOpenResources
            }
                else authoritativeUnshared(request)
        }
        private fun withWindow(request: Original24Request, action: () -> ManualOriginal24SaveState): ManualOriginal24SaveState {
            check(window == null)
            val own = SaveAuthorityWindow { authoritativeUnshared(request) }
            window = request to own
            try {
                return SaveAuthorityBoundary.observing({ own.check(true) }, action)
            } finally {
                window = null
            }
        }
        private fun authoritativeUnshared(request: Original24Request): Boolean {
            if (currentRequest != request || preflightResources.hasOpenResources || !requests.isCurrent(request) || !consent(request).oldMayRun()) return false
            if (request.generation > 1) {
                val predecessor = consent(request.copy(generation = request.generation - 1))
                return predecessor.newMayRunIfPresent {
                    it.request == request && it.rendererContract == recoveryRendererContract
                }
            }
            return true
        }
        private fun isExplicitRecovery(request: Original24Request): Boolean {
            if (request.generation <= 1) return false
            val saved = consent(request.copy(generation = request.generation - 1)).read() ?: return false
            if (saved.request != request || saved.rendererContract != recoveryRendererContract) throw CaptureJournalConflict()
            return true
        }
        private fun attemptJournal(request: Original24Request) = if (app.packageName == "dev.cinematic.p0")
            ManualOriginal24AttemptJournal(request, storage(request, CaptureJournalFile.MANUAL_ATTEMPT),
                storage(request, CaptureJournalFile.MANUAL_REQUEST)) else null
        private fun canSupersede(previous: Original24Request): Boolean {
            val handle = handles[previous.generation]
            if (handle?.state?.value?.phase == ManualOriginal24SavePhase.CANCELLED)
                return handle.canSupersedeConfirmedCancellation()
            if (handle?.hasUnreleasedResources == true || handle?.state?.value?.phase in
                setOf(ManualOriginal24SavePhase.HOLD, ManualOriginal24SavePhase.UNCONFIRMED,
                    ManualOriginal24SavePhase.SAVING, ManualOriginal24SavePhase.GPU_FAILED, ManualOriginal24SavePhase.CANCELLED)) return false
            val publication = handle?.backendPublication() ?: journal(previous).read()
            if (publication != null) return publication.phase == JpegPublicationPhase.PUBLISHED
            attemptJournal(previous)?.read()?.let { return it.phase == ManualOriginal24AttemptPhase.CANCELLED_CLEAN }
            if (isExplicitRecovery(previous)) return false // A READY consent must not be superseded by edit-only restoration.
            return storage(previous, CaptureJournalFile.MANUAL_REQUEST).read(ManualOriginal24RequestCodec.MAX_BYTES) == null
        }

        fun restore(queue: ManualDevelopQueue, verifiedGeometry: Original24PreflightGeometry): ManualOriginal24Handle? {
            val request = requests.current() ?: return null
            if (geometry != null && geometry != verifiedGeometry) throw IOException("GPU input geometry changed")
            geometry = verifiedGeometry
            currentRequest = request
            return handle(queue, request)
        }

        private fun handle(queue: ManualDevelopQueue, request: Original24Request): ManualOriginal24Handle =
            handles.getOrPut(request.generation) {
                val backend = Backend(app, request, requireNotNull(geometry), ::journal) { authoritative(request) }
                val owner = ManualOriginal24SaveOwner(request, backend,
                    storage(request, CaptureJournalFile.MANUAL_REQUEST), attemptJournal(request)) { authoritative(request) }
                owner.restoreDurableState()
                if (owner.state.value.phase == ManualOriginal24SavePhase.PUBLISHED) {
                    bestEffort { AndroidCameraRollMarks.recordJpegPublished(app, request.source.uri) }
                }
                ManualOriginal24Handle(queue, owner, requireNotNull(geometry), backend, isExplicitRecovery(request),
                    { action -> withWindow(request, action) },
                    onPublished = { uri -> bestEffort { AndroidCameraRollMarks.recordJpegPublished(app, uri) } }) {
                    authoritative(request)
                }.also { it.explicitRecovery = { stop -> recoverExplicitly(queue, request, stop) } }
            }

        private fun recoverExplicitly(queue: ManualDevelopQueue, previous: Original24Request,
            stop: () -> Boolean): ManualOriginal24Handle {
            if (app.packageName != "dev.cinematic.p0") throw IOException("Recovery requires ordinary GPU save")
            if (preflightResources.hasOpenResources) releasePreflight()
            val old = handles[previous.generation] ?: throw CaptureJournalConflict()
            if (!old.quiescentForRecovery()) throw IOException("Old save resources or slot remain held")
            if (old.hasPublishedEvidence()) throw IOException("Published JPEG evidence must resume the same publication")
            val slot = consent(previous)
            val saved = slot.read()
            if (saved != null) {
                if (saved.previous != previous) throw CaptureJournalConflict()
                val intent = storage(previous, CaptureJournalFile.MANUAL_REQUEST).read(ManualOriginal24RequestCodec.MAX_BYTES)
                    ?: throw CaptureJournalConflict()
                if (SaveRecoveryCodec.digest(intent).joinToString("") { "%02x".format(it) } != saved.previousIntentSha256 ||
                    !intent.contentEquals(ManualOriginal24RequestCodec.encode(previous)) ||
                    old.backendPublication() != saved.previousPublication || saved.rendererContract != recoveryRendererContract)
                    throw CaptureJournalConflict()
                DngContentVerifier.verify(source.fingerprint, { preflightResources.input(readOriginal()) }, stop)
                // Re-read a committed consent after lost acknowledgement. This does not allocate a new key.
                slot.accept(saved) { if (stop() || !old.quiescentForRecovery() || preflightResources.hasOpenResources) throw CaptureJournalConflict() }
                val installed = requests.installRecovery(saved) { slot.newMayRun(saved) && !stop() && old.quiescentForRecovery() }
                currentRequest = installed
                return handle(queue, installed).also { prepared = prepared + (source to it) }
            }
            if (!authoritative(previous)) throw CaptureJournalConflict()
            val oldPublication = old.backendPublication()
            if (oldPublication != null && oldPublication.phase != JpegPublicationPhase.UNKNOWN) throw CaptureJournalConflict()
            if (old.state.value.phase !in setOf(ManualOriginal24SavePhase.HOLD, ManualOriginal24SavePhase.UNCONFIRMED))
                throw CaptureJournalConflict()
            val intentStorage = storage(previous, CaptureJournalFile.MANUAL_REQUEST)
            val intent = intentStorage.read(ManualOriginal24RequestCodec.MAX_BYTES) ?: throw CaptureJournalConflict()
            if (!intent.contentEquals(ManualOriginal24RequestCodec.encode(previous))) throw CaptureJournalConflict()
            if (previous.generation == Long.MAX_VALUE) throw IOException("Recovery generation exhausted")
            val value = ExplicitRecoveryExport(UUID.randomUUID().toString().replace("-", ""), previous,
                SaveRecoveryCodec.digest(intent).joinToString("") { "%02x".format(it) }, oldPublication,
                previous.copy(generation = previous.generation + 1), recoveryRendererContract)
            DngContentVerifier.verify(source.fingerprint, { preflightResources.input(readOriginal()) }, stop)
            slot.accept(value) {
                if (stop() || currentRequest != previous || requests.current() != previous || !old.quiescentForRecovery() ||
                    preflightResources.hasOpenResources || old.backendPublication() != oldPublication ||
                    intentStorage.read(ManualOriginal24RequestCodec.MAX_BYTES)?.contentEquals(intent) != true)
                    throw CaptureJournalConflict()
            }
            currentRequest = null // A cursor failure cannot leave the old owner authorized.
            val installed = requests.installRecovery(value) { slot.newMayRun(value) && !stop() }
            currentRequest = installed
            return handle(queue, installed).also { prepared = prepared + (source to it) }
        }

        fun prepare(queue: ManualDevelopQueue, strength: Double, adjustments: PhotoAdjustments,
            conditions: ManualDevelopConditions, stop: () -> Boolean,
            verifiedGpuGeometry: Original24PreflightGeometry? = null): ManualOriginal24Handle {
            if (preflightSlot != null) releasePreflight()
            if (source.fingerprint.bytes > 64L * 1024 * 1024) throw IOException("Original source byte limit")
            // Header admission precedes durable request allocation, so >24MP never creates a held generation.
            if (verifiedGpuGeometry != null) {
                if (geometry != null && geometry != verifiedGpuGeometry) throw IOException("GPU input geometry changed")
                geometry = verifiedGpuGeometry
            } else if (geometry == null) geometry = inspect(conditions, stop)
            if (stop()) throw java.util.concurrent.CancellationException("Trial preparation stopped")
            currentRequest = null // A failed/uncertain metadata change cannot leave an older owner authoritative.
            val request = requests.prepare(strength, adjustments).also { currentRequest = it }
            return handle(queue, request)
        }

        private fun readOriginal(): InputStream = app.contentResolver.openInputStream(Uri.parse(source.uri))
            ?: throw IOException("Shared original unavailable")

        private fun inspect(conditions: ManualDevelopConditions, stop: () -> Boolean): Original24PreflightGeometry {
            val slot = DevelopExecution.tryStartPreviewObserved(conditions) ?: throw IOException("Original preflight admission blocked")
            preflightSlot = slot
            val signal = CancellationSignal()
            DevelopExecution.registerStop(slot) { signal.cancel() }
            val stopped = { signal.isCanceled || stop() || DevelopExecution.shouldStop(slot) }
            val directory = File(app.noBackupFilesDir.canonicalFile, "manual-original24-preflight")
            val snapshot = File(directory, UUID.randomUUID().toString() + ".dng")
            var failure: Throwable? = null
            try {
                if (Files.isSymbolicLink(directory.toPath()) || directory.canonicalFile != directory)
                    throw IOException("Trial preflight directory redirected")
                if (!directory.isDirectory && !directory.mkdirs()) throw IOException("Trial preflight directory unavailable")
                DngContentVerifier.copy(source.fingerprint, { preflightResources.input(readOriginal()) }, {
                    preflightResources.output(Files.newOutputStream(snapshot.toPath(), StandardOpenOption.CREATE_NEW,
                        StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS).also { preflightSnapshot = snapshot })
                }, stopped)
                if (stopped()) throw IOException("Trial preflight stopped")
                val descriptor = ParcelFileDescriptor.open(snapshot, ParcelFileDescriptor.MODE_READ_ONLY)
                preflightFd = descriptor
                return Original24Preflight.inspect(descriptor.fd, signal).also {
                    if (stopped()) throw IOException("Trial preflight stopped")
                    DngContentVerifier.verify(source.fingerprint, { preflightResources.input(readOriginal()) }, stopped)
                }
            } catch (error: Throwable) { failure = error; throw error }
            finally {
                try { releasePreflight() } catch (cleanup: Throwable) {
                    if (failure == null) throw cleanup else if (failure !== cleanup) failure.addSuppressed(cleanup)
                }
            }
        }

        private fun releasePreflight() {
            var cleanup = preflightResources.releaseAll()
            try { preflightFd?.close(); preflightFd = null }
            catch (error: Throwable) { if (cleanup == null) cleanup = error else cleanup.addSuppressed(error) }
            if (!preflightResources.hasOpenResources && preflightFd == null) {
                try {
                    preflightSnapshot?.let { Files.deleteIfExists(it.toPath()); preflightSnapshot = null }
                    preflightSlot?.let(DevelopExecution::completeAfterResourcesClosed)
                    preflightSlot = null
                } catch (error: Throwable) { if (cleanup == null) cleanup = error else cleanup.addSuppressed(error) }
            }
            cleanup?.let { throw it }
        }
    }

    internal class Backend(context: Context, private val request: Original24Request,
        private val expectedGeometry: Original24PreflightGeometry,
        private val journal: (Original24Request) -> JpegPublicationJournal,
        private val isCurrent: () -> Boolean) : ManualOriginal24SaveBackend {
        private val app = context.applicationContext
        private val operation = AndroidRenderedJpegOperation.get(app, request.captureId, request.generation)
        val progress = SaveProgressStore()
        private var progressSink: SaveProgressSink? = null
        fun beginProgress(publicationOnly: Boolean) {
            bestEffort {
                progressSink = progress.begin()
                if (publicationOnly) progressSink?.phase(SaveProgressPhase.SAVING)
            }
        }
        fun endProgress() {
            bestEffort { progress.finish(); progressSink = null }
        }
        @Volatile private var attempt: Original24Attempt? = null
        private var outputCleanupPending = false
        private var gpuFailureReportingEnabled = false
        private val recoveryResources = DngIoResources()
        private fun recoveryStorage(kind: CaptureJournalFile): AtomicJournalStorage {
            val directory = RenderedJpegFiles(File(app.noBackupFilesDir, "raw-captures"), request.captureId, request.generation).generationRoot()
            return AndroidAtomicJournalStorage(requireNotNull(directory.parentFile), request.generation.toString(), kind)
                .checkingSaveAuthority()
        }
        private val recoveryJournal = JpegPublicationJournal(request.captureId, request.generation, recoveryStorage(CaptureJournalFile.JPEG_RECOVERY))
        private val forwardJournal = journal(request)
        private val reconciliation = ReconciledJpegPublication(forwardJournal, recoveryJournal,
            JpegReconciliationReceipt(recoveryStorage(CaptureJournalFile.JPEG_RECONCILIATION)),
            MediaStoreJpegRows(app), recoveryResources, isCurrent)
        override val hasUnreleasedResources get() = attempt?.hasUnreleasedResources == true || outputCleanupPending || recoveryResources.hasOpenResources
        // The admitted coordinator owns the cancellation latch. Do not retain it across retries.
        fun requestStop() { bestEffort { progress.finish() }; attempt?.requestStop() }
        override fun readPublication() = reconciliation.read()
        override val reconciliationFinding get() = reconciliation.lastFinding
        fun hasPublishedEvidence() = reconciliation.hasPublishedEvidence()
        override fun reconcilePublication(stop: () -> Boolean): JpegPublicationRecord? {
            val old = readPublication() ?: return null
            return reconciliation.reconcile(old.render, setOf(ManualOriginal24Render.CONTRACT), stop)
        }
        override fun pinDurableGpuEngine() {
            check(app.packageName == "dev.cinematic.p0")
            gpuFailureReportingEnabled = true
        }
        private var facesForRender: FaceAnalysisResult? = null

        override fun faceStatusForRender(): FaceAnalysisStatus {
            val key = FaceAnalysisBindingKey(request.source.fingerprint, expectedGeometry.copy(activeArea = null),
                PreviewRasterMode.FULL.scope)
            facesForRender = null
            AndroidCaptureFaceAnalysis.read(app, key, expectedGeometry)?.let { return it.status }
            facesForRender = try {
                AndroidPhotoEditRecipes(app).readFaceAnalysis(request.source, key)?.resolveFor(key)
            } catch (_: IOException) { null }
            return facesForRender?.status ?: FaceAnalysisStatus.NOT_RUN
        }

        override fun render(stop: () -> Boolean): ManualOriginal24Render {
            check(attempt == null)
            // Enable reporting once rendering starts or durable recovery admits a retry.
            gpuFailureReportingEnabled = true
            val io = object : AutoRenderIo {
                override fun openOriginal() = app.contentResolver.openInputStream(Uri.parse(request.source.uri))
                    ?: throw IOException("Shared original unavailable")
                override fun openOriginalDescriptor(): AutoReadOnlyDescriptor = throw IOException("Use verified snapshot")
                override fun openOutput(): OutputStream = operation.createOutput()
                override fun openOutputRead(): InputStream = operation.openOutputRead()
            }
            val directory = RenderedJpegFiles(File(app.noBackupFilesDir, "raw-captures"), request.captureId,
                request.generation).generationRoot()
            if (!directory.isDirectory && !directory.mkdirs()) throw IOException("Trial generation directory unavailable")
            // New producer attempts are GPU-only; saved-generation authority remains unchanged.
            val engine = Original24Attempt(app, request, io, File(directory, "original-work"),
                progress = progressSink,
                readPersistedFaceAnalysis = { source, key ->
                    facesForRender?.resolveFor(key) ?: AndroidPhotoEditRecipes(app).readFaceAnalysis(source, key)
                }, requireVerifiedFaces = true).also { attempt = it }
            if (stop()) engine.requestStop()
            outputCleanupPending = true
            try {
                val result = engine.render(stop)
                engine.close()
                if (engine.hasUnreleasedResources) throw IOException("Trial producer resources remain held")
                if (result.observedGeometry != expectedGeometry) throw IOException("Original render geometry changed after preflight")
                val render = ManualOriginal24Render(RenderedJpegRequest(request.captureId, request.generation, request.source,
                    request.recipe, result.output), result.geometry, result.fingerprint, request.strength, result.externalEv,
                    request.adjustments, result.exposureEvidence)
                outputCleanupPending = false // Valid output remains owned by the existing publication workflow.
                return render
            } catch (failure: Throwable) {
                try { releaseResources() } catch (cleanup: Throwable) {
                    if (cleanup !== failure) failure.addSuppressed(cleanup)
                }
                if (engine.cancellationBeforeJpegConfirmed && failure.suppressed.isEmpty() && !hasUnreleasedResources)
                    throw ConfirmedSaveCancellationException(failure)
                throw reportFailure(failure)
            }
        }
        override fun publisher(render: ManualOriginal24Render): ManualOriginal24Publication {
            val publisher = operation.publisher(render, setOf(ManualOriginal24Render.CONTRACT), isCurrent,
                recoveryJournal = recoveryJournal.takeIf { it.read() != null }, forwardJournal = forwardJournal)
            return object : ManualOriginal24Publication {
                override val hasUnreleasedResources get() = publisher.hasUnreleasedResources
                override fun advance(stop: () -> Boolean) = try {
                    bestEffort { progressSink?.phase(SaveProgressPhase.SAVING) }
                    publisher.advance(stop)
                }
                    catch (failure: Throwable) { throw reportFailure(failure, inPublication = true) }
                override fun releaseResources() = publisher.releaseResources()
            }
        }
        private fun reportFailure(failure: Throwable, inPublication: Boolean = false): Throwable =
            classifyGpuSaveFailure(failure, gpuFailureReportingEnabled, inPublication) {
                AndroidGpuSaveFailures.record(app, it)
            }
        override fun releaseResources() {
            recoveryResources.releaseAll()?.let { throw it }
            attempt?.let { it.close(); check(!it.hasUnreleasedResources); attempt = null }
            if (outputCleanupPending) {
                operation.discardFailedOutput()
                outputCleanupPending = false
            }
        }
    }

    internal class ManualOriginal24Handle internal constructor(
        private val queue: ManualDevelopQueue,
        private val owner: ManualOriginal24SaveOwner,
        val geometry: Original24PreflightGeometry,
        private val backend: Backend,
        val isExplicitRecoveryRequest: Boolean,
        private val withAuthorityWindow: (() -> ManualOriginal24SaveState) -> ManualOriginal24SaveState,
        private val onPublished: (String) -> Unit = {},
        private val revalidate: () -> Boolean,
    ) {
        val request get() = owner.request
        val state get() = owner.state
        val progress get() = backend.progress.state
        fun resetProgressPresentation() { bestEffort { backend.progress.begin() } }
        val appliedStrength get() = request.strength
        val appliedAdjustments get() = request.adjustments
        fun matches(source: SharedOriginalReference) = owner.matches(source)
        val hasUnreleasedResources get() = owner.hasUnreleasedResources
        internal var explicitRecovery: ((() -> Boolean) -> ManualOriginal24Handle)? = null
        internal fun backendPublication() = backend.readPublication()
        internal fun hasPublishedEvidence() = backend.hasPublishedEvidence()
        internal fun quiescentForRecovery() = slot == null && !hasUnreleasedResources &&
            state.value.phase != ManualOriginal24SavePhase.SAVING
        fun requestExplicitRecovery(stop: () -> Boolean): CompletableFuture<ManualOriginal24Handle> = queue.manualOriginalIo {
            requireNotNull(explicitRecovery).invoke(stop)
        }
        @Volatile private var slot: ManualDevelopCoordinator.Attempt? = null // Written by IO; stop reads identity only.
        fun canSupersedeConfirmedCancellation() = slot == null && owner.canSupersedeConfirmedCancellation()
        fun advance(conditions: ManualDevelopConditions, retryGpuFailure: Boolean = false, retryCancellation: Boolean = false, stop: () -> Boolean): CompletableFuture<ManualOriginal24SaveState> =
            advanceOwned({ conditions }, null, stop, retryGpuFailure, retryCancellation)

        fun recheckPublication(conditions: ManualDevelopConditions, stop: () -> Boolean) =
            advanceOwned({ conditions }, null, stop, false, false, publicationOnly = true)

        /** Same owner, journal, queue and slot; only a foreground-started service uses this entry. */
        fun reserveForegroundExport(conditions: ManualDevelopConditions) = DevelopExecution.reserveForegroundExport(this, conditions)
        fun advanceForegroundExport(request: ManualDevelopCoordinator.ForegroundExportRequest,
            conditions: () -> ManualDevelopConditions, retryGpuFailure: Boolean = false, retryCancellation: Boolean = false, stop: () -> Boolean) =
            advanceOwned(conditions, request, stop, retryGpuFailure, retryCancellation)
        fun stopForegroundExport(request: ManualDevelopCoordinator.ForegroundExportRequest) {
            DevelopExecution.stopForegroundExport(request); requestStop()
        }
        fun abandonForegroundExport(request: ManualDevelopCoordinator.ForegroundExportRequest) = DevelopExecution.abandonForegroundExport(request)

        fun updateExportConditions(conditions: ManualDevelopConditions) {
            slot?.let { DevelopExecution.updateExportConditions(it, conditions) }
        }

        private fun advanceOwned(conditions: () -> ManualDevelopConditions, foregroundExport: ManualDevelopCoordinator.ForegroundExportRequest?,
            stop: () -> Boolean, retryGpuFailure: Boolean, retryCancellation: Boolean,
            publicationOnly: Boolean = false): CompletableFuture<ManualOriginal24SaveState> = queue.manualOriginalIo {
            backend.beginProgress(publicationOnly)
            try {
                if (slot != null) {
                    owner.releaseResources()
                    if (hasUnreleasedResources) throw IOException("Trial resources remain held")
                    if (!DevelopExecution.completeAfterResourcesClosed(requireNotNull(slot))) {
                        owner.confirmCancellationAfterRelease(slotReleased = false)
                        throw IOException("Trial slot release unconfirmed")
                    }
                    slot = null
                }
                if (stop()) throw java.util.concurrent.CancellationException("Trial save stopped before admission")
                if (!revalidate()) throw CaptureJournalConflict()
                val observed = conditions()
                val admitted = (if (foregroundExport != null) DevelopExecution.tryStartForegroundExport(foregroundExport, this, observed)
                    else DevelopExecution.tryStartObserved(observed))
                    ?: throw IOException("Trial save admission blocked")
                slot = admitted
                DevelopExecution.registerStop(admitted, backend::requestStop)
                try { withAuthorityWindow { owner.advance(retryGpuFailure = retryGpuFailure, retryCancellation = retryCancellation,
                    publicationOnly = publicationOnly) { stop() || DevelopExecution.shouldStop(admitted) } } }
                catch (failure: OutOfMemoryError) { throw IOException("Original rendering memory unavailable", failure) }
                finally {
                    try { owner.releaseResources() }
                    finally { if (!hasUnreleasedResources) {
                        if (DevelopExecution.completeAfterResourcesClosed(admitted)) slot = null
                    } }
                }
                owner.confirmCancellationAfterRelease(slotReleased = slot == null)
                val finalState = owner.state.value
                if (finalState.phase == ManualOriginal24SavePhase.PUBLISHED) {
                    bestEffort { onPublished(owner.request.source.uri) }
                }
                finalState
            } finally { backend.endProgress() }
        }
        fun requestStop() { slot?.let(DevelopExecution::requestStop) }
    }

}

/** Classifies save failures into GPU failure records; publication-stage IOExceptions are excluded. */
internal fun classifyGpuSaveFailure(
    failure: Throwable,
    gpuFailureReportingEnabled: Boolean,
    inPublication: Boolean = false,
    record: (GpuSaveFailureReason) -> Unit,
): Throwable {
    if (!gpuFailureReportingEnabled || (failure !is Exception && failure !is OutOfMemoryError) ||
        failure is java.util.concurrent.CancellationException || failure is android.os.OperationCanceledException ||
        failure is DngVerificationStopped || failure is CaptureJournalConflict ||
        (inPublication && failure is IOException)) return failure
    val reported = failure as? GpuSaveRenderException
        ?: GpuSaveRenderException(GpuSaveFailureReason.SAVE_FAILED, false, failure)
    try { record(reported.reason) } catch (recordFailure: Throwable) {
        if (recordFailure !== reported) reported.addSuppressed(recordFailure)
    }
    return reported
}
