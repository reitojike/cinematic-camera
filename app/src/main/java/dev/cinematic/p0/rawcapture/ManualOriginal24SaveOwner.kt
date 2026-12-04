package dev.cinematic.p0.rawcapture

import dev.cinematic.p0.face.FaceAnalysisStatus

import dev.cinematic.p0.jpegrender.original.Original24Request
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

internal enum class ManualOriginal24SavePhase { READY, SAVING, PUBLISHED, UNCONFIRMED, GPU_FAILED, CANCELLED, HOLD }
internal enum class ManualOriginal24SaveReason {
    FACE_UNVERIFIED, STOPPED, SUPERSEDED, GENERATION_STARTED, RESOURCES_HELD, PUBLICATION_UNKNOWN, OPERATION_FAILED, PENDING_BYTES_DIFFER,
}
internal data class ManualOriginal24SaveState(
    val phase: ManualOriginal24SavePhase,
    val uri: String? = null,
    val reason: ManualOriginal24SaveReason? = null,
    val gpuFailure: GpuSaveFailure? = null,
)

/** Thin adapters retain the existing Android operation and publisher; neither API creates a queue. */
internal interface ManualOriginal24Publication {
    val hasUnreleasedResources: Boolean
    fun advance(stop: () -> Boolean): JpegPublicationRecord
    fun releaseResources()
}
internal interface ManualOriginal24SaveBackend {
    val hasUnreleasedResources: Boolean
    fun faceStatusForRender(): FaceAnalysisStatus = FaceAnalysisStatus.VERIFIED_NONE
    fun readPublication(): JpegPublicationRecord?
    /** Explicit same-save recheck only. Cold metadata hydration never calls this. */
    fun reconcilePublication(stop: () -> Boolean): JpegPublicationRecord? = readPublication()
    val reconciliationFinding: JpegReconciliationFinding? get() = null
    /** Return only after all producer resources close and source/JPEG readback succeeds. */
    fun render(stop: () -> Boolean): ManualOriginal24Render
    fun publisher(render: ManualOriginal24Render): ManualOriginal24Publication
    fun releaseResources()
    /** Metadata only. Ordinary GPU attempts must freeze this before writing STARTED. */
    fun pinDurableGpuEngine() { throw IOException("Durable GPU recovery unsupported") }
}

/** One retained owner per immutable generation. Only explicit advance starts full-size rendering.
 * The caller supplies source/current-generation authority and runs this on existing serial queue IO.
 * attemptStorage is dedicated to this generation; an intent without a journal proof is a permanent
 * HOLD after restart, because the prior producer/close outcome cannot be reconstructed safely. */
internal class ManualOriginal24SaveOwner(
    val request: Original24Request,
    private val backend: ManualOriginal24SaveBackend,
    private val attemptStorage: AtomicJournalStorage,
    private val attemptJournal: ManualOriginal24AttemptJournal? = null,
    private val isCurrent: () -> Boolean,
) {
    val appliedStrength get() = request.strength
    private val mutableState = MutableStateFlow(ManualOriginal24SaveState(ManualOriginal24SavePhase.READY))
    val state: StateFlow<ManualOriginal24SaveState> = mutableState.asStateFlow()
    private val active = AtomicBoolean(false)
    private var proof: ManualOriginal24Render? = null
    private var publication: ManualOriginal24Publication? = null
    private var renderStarted = false
    private var terminalHold = false
    private var gpuRetryAvailable = false
    private var cancellationRetryAvailable = false
    private var cancellationCandidate = false
    private var durableAttempt: ManualOriginal24AttemptRecord? = null
    private var gpuFailure: GpuSaveFailure? = null
    var lastFailure: Throwable? = null
        private set
    val hasUnreleasedResources get() = backend.hasUnreleasedResources || publication?.hasUnreleasedResources == true

    init { ManualOriginal24RequestCodec.encode(request) }
    fun matches(source: SharedOriginalReference) = request.source == source

    /** Cold metadata hydration never starts a producer or publisher. Legacy intent-only stays held. */
    fun restoreDurableState() = exclusive {
        if (attemptJournal == null) return@exclusive
        try {
            val published = backend.readPublication()
            if (published != null) {
                val render = published.render as? ManualOriginal24Render ?: throw CaptureJournalConflict()
                requireMatches(render); render.requireFingerprint(published.fingerprint)
                update(if (published.phase == JpegPublicationPhase.PUBLISHED) ManualOriginal24SavePhase.PUBLISHED
                    else ManualOriginal24SavePhase.UNCONFIRMED, published.uri,
                    if (published.phase == JpegPublicationPhase.UNKNOWN) ManualOriginal24SaveReason.PUBLICATION_UNKNOWN else null)
                return@exclusive
            }
            durableAttempt = attemptJournal.read()
            if (durableAttempt?.phase == ManualOriginal24AttemptPhase.CANCELLED_CLEAN) {
                backend.pinDurableGpuEngine()
                if (hasUnreleasedResources) throw IOException("Recovery resources held")
                renderStarted = true
                cancellationRetryAvailable = true
                update(ManualOriginal24SavePhase.CANCELLED, reason = ManualOriginal24SaveReason.STOPPED)
            } else if (durableAttempt != null || attemptStorage.read(ManualOriginal24RequestCodec.MAX_BYTES) != null) {
                hold(ManualOriginal24SaveReason.GENERATION_STARTED)
            }
        } catch (failure: Exception) {
            lastFailure = failure
            hold(ManualOriginal24SaveReason.OPERATION_FAILED)
        }
    }

    /** Only after the outer resource release AND coordinator slot release, on the same IO queue. */
    fun confirmCancellationAfterRelease(slotReleased: Boolean = true) = exclusive {
        if (!cancellationCandidate || terminalHold) return@exclusive
        try {
            if (!slotReleased || !isCurrent() || hasUnreleasedResources || proof != null || publication != null || backend.readPublication() != null)
                throw CaptureJournalConflict()
            durableAttempt = requireNotNull(attemptJournal).confirmCancellation(requireNotNull(durableAttempt))
            cancellationCandidate = false
            cancellationRetryAvailable = true
            update(ManualOriginal24SavePhase.CANCELLED, reason = ManualOriginal24SaveReason.STOPPED)
        } catch (failure: Exception) {
            lastFailure = failure
            hold(ManualOriginal24SaveReason.OPERATION_FAILED)
        }
    }

    /** Called only by the serialized generation fence for its exact previous request. Preparing
     * clears current authority first, so isCurrent is deliberately not used here. The durable
     * source request commits the successor; the old intent is never erased. A restarted owner
     * needs the exact durable clean proof to regain this permit. This does not start or retry work. */
    fun canSupersedeConfirmedCancellation(): Boolean = exclusive {
        if (terminalHold || !cancellationRetryAvailable || !renderStarted ||
            state.value.phase != ManualOriginal24SavePhase.CANCELLED || proof != null ||
            publication != null || hasUnreleasedResources) return@exclusive false
        try {
            if (backend.readPublication() != null) return@exclusive false
            if (attemptJournal != null && (durableAttempt?.phase != ManualOriginal24AttemptPhase.CANCELLED_CLEAN ||
                    attemptJournal.read() != durableAttempt)) throw CaptureJournalConflict()
            if (attemptStorage.read(ManualOriginal24RequestCodec.MAX_BYTES)
                    ?.contentEquals(ManualOriginal24RequestCodec.encode(request)) != true) {
                hold(ManualOriginal24SaveReason.GENERATION_STARTED)
                return@exclusive false
            }
            true
        } catch (failure: Exception) {
            lastFailure = failure
            hold(ManualOriginal24SaveReason.OPERATION_FAILED)
            throw failure
        }
    }

    fun advance(retryGpuFailure: Boolean = false, retryCancellation: Boolean = false,
        publicationOnly: Boolean = false, stop: () -> Boolean = { false }): ManualOriginal24SaveState = exclusive {
        if (terminalHold || (gpuRetryAvailable && !retryGpuFailure) || (cancellationRetryAvailable && !retryCancellation)) return@exclusive state.value
        try {
            if (!isCurrent()) return@exclusive hold(ManualOriginal24SaveReason.SUPERSEDED)
            var previous = backend.readPublication()
            // Recheck must never create intent or enter a producer, even when the UI reports a
            // foreground-service start failure as UNCONFIRMED while this owner is still READY.
            if (publicationOnly && previous == null) return@exclusive state.value
            if (previous?.phase == JpegPublicationPhase.UNKNOWN && !hasUnreleasedResources && !stop()) {
                // Install only validated old output proof before fallible query/receipt IO. A transient
                // observation failure must remain recheckable, never become an intent-only terminal HOLD.
                val recovered = previous.render as? ManualOriginal24Render ?: throw CaptureJournalConflict()
                requireMatches(recovered); recovered.requireFingerprint(previous.fingerprint)
                if (proof != null && proof != recovered) throw CaptureJournalConflict()
                proof = recovered
                val reconciled = backend.reconcilePublication { stop() || !isCurrent() }
                if (reconciled != previous) publication = null
                previous = reconciled
            }
            previous?.let { record ->
                val recovered = record.render as? ManualOriginal24Render ?: throw CaptureJournalConflict()
                requireMatches(recovered)
                recovered.requireFingerprint(record.fingerprint)
                if (proof != null && proof != recovered) throw CaptureJournalConflict()
                proof = recovered
                // Completed output resumes the existing publication, never a producer retry.
                gpuRetryAvailable = false
                cancellationRetryAvailable = false
                if (record.phase == JpegPublicationPhase.UNKNOWN) {
                    return@exclusive update(ManualOriginal24SavePhase.UNCONFIRMED, record.uri,
                        if (backend.reconciliationFinding == JpegReconciliationFinding.PENDING_BYTES_DIFFER)
                            ManualOriginal24SaveReason.PENDING_BYTES_DIFFER else ManualOriginal24SaveReason.PUBLICATION_UNKNOWN)
                }
            }
            if (hasUnreleasedResources) return@exclusive update(ManualOriginal24SavePhase.HOLD, previous?.uri,
                ManualOriginal24SaveReason.RESOURCES_HELD)
            if (stop()) return@exclusive update(if (cancellationRetryAvailable) ManualOriginal24SavePhase.CANCELLED
                else if (gpuRetryAvailable) ManualOriginal24SavePhase.GPU_FAILED
                else if (proof == null) ManualOriginal24SavePhase.READY else
                ManualOriginal24SavePhase.UNCONFIRMED, previous?.uri, ManualOriginal24SaveReason.STOPPED)
            if (proof == null && !backend.faceStatusForRender().isVerified)
                return@exclusive update(state.value.phase, reason = ManualOriginal24SaveReason.FACE_UNVERIFIED)
            update(ManualOriginal24SavePhase.SAVING, previous?.uri)
            if (proof == null) {
                // Orphan/malformed records must not be mistaken for a never-started generation.
                if (attemptJournal != null && attemptJournal.read() != durableAttempt) throw CaptureJournalConflict()
                val intent = ManualOriginal24RequestCodec.encode(request)
                val previousIntent = attemptStorage.read(ManualOriginal24RequestCodec.MAX_BYTES)
                if (gpuRetryAvailable || cancellationRetryAvailable) {
                    // Retry requires confirmed pre-JPEG failure/cancellation. Only cancellation may
                    // restore a permit from durable CLEAN; failure and intent-only restart stay HOLD.
                    val explicitlyRetried = (gpuRetryAvailable && retryGpuFailure) || (cancellationRetryAvailable && retryCancellation)
                    gpuRetryAvailable = false
                    cancellationRetryAvailable = false
                    if (!explicitlyRetried || !renderStarted || previousIntent?.contentEquals(intent) != true)
                        return@exclusive hold(ManualOriginal24SaveReason.GENERATION_STARTED)
                } else if (renderStarted || previousIntent != null)
                    return@exclusive hold(ManualOriginal24SaveReason.GENERATION_STARTED)
                // Intent is durable and read back BEFORE admission to any heavy source/render IO.
                renderStarted = true
                attemptStorage.replace(intent)
                if (attemptStorage.read(ManualOriginal24RequestCodec.MAX_BYTES)?.contentEquals(intent) != true)
                    throw IOException("Manual trial generation intent unconfirmed")
                if (attemptJournal != null) {
                    backend.pinDurableGpuEngine()
                    durableAttempt = attemptJournal.start(durableAttempt)
                }
                if (!isCurrent()) return@exclusive hold(ManualOriginal24SaveReason.SUPERSEDED)
                // No producer has been entered. The durable intent is retained for explicit retry.
                if (stop()) return@exclusive cancelled()
                proof = backend.render { stop() || !isCurrent() }.also(::requireMatches)
                if (hasUnreleasedResources) return@exclusive hold(ManualOriginal24SaveReason.RESOURCES_HELD)
            }
            if (!isCurrent()) return@exclusive hold(ManualOriginal24SaveReason.SUPERSEDED)
            if (stop()) return@exclusive update(ManualOriginal24SavePhase.UNCONFIRMED, previous?.uri,
                ManualOriginal24SaveReason.STOPPED)
            val owner = publication ?: backend.publisher(requireNotNull(proof)).also { publication = it }
            val result = owner.advance { stop() || !isCurrent() }
            requireMatches(result.render as? ManualOriginal24Render ?: throw CaptureJournalConflict())
            result.render.requireFingerprint(result.fingerprint)
            if (result.render != proof) throw CaptureJournalConflict()
            stoppedPublication(stop, result.uri)?.let { return@exclusive it }
            if (hasUnreleasedResources) return@exclusive update(ManualOriginal24SavePhase.HOLD, result.uri,
                ManualOriginal24SaveReason.RESOURCES_HELD)
            // Resource inspection can cross a cancellation/generation change as well. A durable
            // public row is a receipt, not authority to display this now-stale result as published.
            stoppedPublication(stop, result.uri)?.let { return@exclusive it }
            update(when (result.phase) {
                JpegPublicationPhase.PUBLISHED -> ManualOriginal24SavePhase.PUBLISHED
                else -> ManualOriginal24SavePhase.UNCONFIRMED
            }, result.uri, if (result.phase == JpegPublicationPhase.UNKNOWN) ManualOriginal24SaveReason.PUBLICATION_UNKNOWN else null)
        } catch (failure: Throwable) {
            lastFailure = failure
            if (failure is ConfirmedSaveCancellationException && proof == null && publication == null &&
                failure.suppressed.isEmpty() && failure.cause?.suppressed?.isEmpty() == true &&
                !hasUnreleasedResources && isCurrent()) return@exclusive cancelled()
            if (failure is GpuSaveRenderException) {
                val count = gpuFailure?.count ?: 0
                gpuFailure = GpuSaveFailure(failure.reason, if (count == Long.MAX_VALUE) count else count + 1)
                if (proof == null && publication == null && failure.cleanupConfirmed && failure.suppressed.isEmpty() &&
                    !hasUnreleasedResources && !stop() && isCurrent()) {
                    gpuRetryAvailable = true
                    return@exclusive update(ManualOriginal24SavePhase.GPU_FAILED,
                        reason = ManualOriginal24SaveReason.OPERATION_FAILED)
                }
            }
            val next = if (proof == null || failure is CaptureJournalConflict) hold(ManualOriginal24SaveReason.OPERATION_FAILED)
            else if (hasUnreleasedResources) update(ManualOriginal24SavePhase.HOLD, state.value.uri,
                ManualOriginal24SaveReason.RESOURCES_HELD)
            else update(ManualOriginal24SavePhase.UNCONFIRMED, state.value.uri, ManualOriginal24SaveReason.OPERATION_FAILED)
            if (failure !is Exception) throw failure
            next
        }
    }

    /** Cleanup retries keep the same producer/publication owners and never authorize a fresh render. */
    fun releaseResources() = exclusive {
        // A finalized clean owner has no work left to close. Never perform fallible cleanup after
        // committing a clean proof; a later memory-only failure could resurrect that proof on restart.
        if (durableAttempt?.phase == ManualOriginal24AttemptPhase.CANCELLED_CLEAN) {
            if (!hasUnreleasedResources) return@exclusive
            durableAttempt = requireNotNull(attemptJournal).start(durableAttempt)
            hold(ManualOriginal24SaveReason.RESOURCES_HELD)
        }
        var failure: Throwable? = null
        try { publication?.releaseResources() } catch (error: Throwable) { failure = error }
        try { backend.releaseResources() } catch (error: Throwable) {
            if (failure == null) failure = error else if (failure !== error) failure!!.addSuppressed(error)
        }
        failure?.let {
            lastFailure = it
            // A later cleanup failure invalidates the earlier positive cancellation evidence.
            if (cancellationRetryAvailable || cancellationCandidate) hold(ManualOriginal24SaveReason.OPERATION_FAILED)
            throw it
        }
    }

    private fun requireMatches(render: ManualOriginal24Render) {
        val actual = render.request
        if (actual.captureId != request.captureId || actual.generation != request.generation || actual.source != request.source ||
            actual.recipe != request.recipe || render.appliedStrength.toRawBits() != request.strength.toRawBits()) throw CaptureJournalConflict()
    }
    private fun stoppedPublication(stop: () -> Boolean, uri: String?): ManualOriginal24SaveState? {
        if (!isCurrent()) return hold(ManualOriginal24SaveReason.SUPERSEDED, uri)
        if (stop()) return update(ManualOriginal24SavePhase.UNCONFIRMED, uri, ManualOriginal24SaveReason.STOPPED)
        return null
    }
    private fun cancelled(): ManualOriginal24SaveState {
        if (attemptJournal != null) {
            cancellationCandidate = true
            return update(ManualOriginal24SavePhase.SAVING, reason = ManualOriginal24SaveReason.STOPPED)
        }
        cancellationRetryAvailable = true
        return update(ManualOriginal24SavePhase.CANCELLED, reason = ManualOriginal24SaveReason.STOPPED)
    }
    private fun hold(reason: ManualOriginal24SaveReason, uri: String? = state.value.uri): ManualOriginal24SaveState {
        terminalHold = true
        cancellationCandidate = false
        cancellationRetryAvailable = false
        return update(ManualOriginal24SavePhase.HOLD, uri, reason)
    }
    private fun update(phase: ManualOriginal24SavePhase, uri: String? = null, reason: ManualOriginal24SaveReason? = null) =
        ManualOriginal24SaveState(phase, uri, reason, gpuFailure).also { mutableState.value = it }
    private inline fun <T> exclusive(action: () -> T): T {
        if (!active.compareAndSet(false, true)) throw IOException("Manual trial save already active")
        try { return action() } finally { active.set(false) }
    }
}
