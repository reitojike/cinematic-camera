package dev.cinematic.p0.rawcapture

import dev.cinematic.p0.face.BaseEvSource
import dev.cinematic.p0.face.FaceAnalysisStatus
import dev.cinematic.p0.face.FaceExposureEvidence

import dev.cinematic.p0.jpegrender.original.Original24Request
import java.io.IOException
import java.util.concurrent.CancellationException
import org.junit.Assert.*
import org.junit.Test

class ManualOriginal24SaveOwnerTest {
    @Test fun unverifiedFacesDoNotStartAnIntentAndVerifiedRetryPublishes() {
        for (status in FaceAnalysisStatus.entries.filterNot { it.isVerified }) {
            val backend = Backend().also { it.faceStatus = status }
            val intent = Storage()
            val owner = ManualOriginal24SaveOwner(request, backend, intent) { true }
            assertEquals(ManualOriginal24SaveReason.FACE_UNVERIFIED, owner.advance().reason)
            assertEquals(0, intent.writes)
            assertEquals(0, backend.renders)
            assertEquals(0, backend.publisherCreations)
            backend.faceStatus = FaceAnalysisStatus.VERIFIED_NONE
            assertEquals(ManualOriginal24SavePhase.PUBLISHED, owner.advance().phase)
        }
    }

    @Test fun verifiedResultsPublishAndRoundTripSeparateExposureEvidence() {
        val faceEvidence = FaceExposureEvidence(RenderedFaceState.VERIFIED_FACES, BaseEvSource.FACE, -.3, .5, -.4)
        val noFaceEvidence = FaceExposureEvidence(RenderedFaceState.VERIFIED_NONE, BaseEvSource.CENTRAL_P97, -.2, .5, 0.0)
        for (evidence in listOf(faceEvidence, noFaceEvidence)) {
            val adjustments = dev.cinematic.p0.raw.PhotoAdjustments(0.0, evidence.manualEv)
            val edited = request.copy(adjustments = adjustments)
            val rendered = render.copy(request = render.request.copy(recipe = edited.recipe),
                externalEv = evidence.baseEv + evidence.manualEv, adjustments = adjustments, exposureEvidence = evidence)
            val receipt = record(JpegPublicationPhase.PUBLISHED).copy(render = rendered)
            val restored = JpegPublicationCodec.decode(JpegPublicationCodec.encode(receipt))
            assertEquals(evidence, (restored.render as ManualOriginal24Render).exposureEvidence)
            val backend = Backend().also {
                it.faceStatus = FaceAnalysisStatus.valueOf(evidence.face.name)
                it.generated = rendered
                it.publication.result = restored
            }
            val owner = ManualOriginal24SaveOwner(edited, backend, Storage()) { true }
            assertEquals(ManualOriginal24SavePhase.PUBLISHED, owner.advance().phase)
            assertEquals(1, backend.publisherCreations)
        }
    }

    @Test fun intervalAuthorityFailureSettlesOwnerInsteadOfLeavingSaving() {
        var broken = false
        val window = SaveAuthorityWindow {
            if (broken) throw IOException("synthetic durable read failure")
            true
        }
        val backend = Backend().also { it.beforeRender = {
            broken = true
            try { window.check(true) } catch (error: IOException) {
                throw GpuSaveRenderException(GpuSaveFailureReason.RENDER_FAILED, true, error)
            }
        } }
        val owner = ManualOriginal24SaveOwner(request, backend, Storage()) { window.check(true) }
        assertEquals(ManualOriginal24SavePhase.HOLD, owner.advance().phase)
        owner.releaseResources()
        assertFalse(owner.hasUnreleasedResources)
        assertEquals(0, backend.publisherCreations)
        assertFalse(window.check(false))
        assertTrue(SaveAuthorityWindow { true }.check(true))
    }

    @Test fun publicationOnlyRecheckCannotStartReadyProducerOrWriteIntent() {
        val backend = Backend()
        val intent = Storage()
        val owner = ManualOriginal24SaveOwner(request, backend, intent) { true }
        repeat(2) {
            assertEquals(ManualOriginal24SavePhase.READY, owner.advance(publicationOnly = true).phase)
        }
        assertNull(intent.bytes)
        assertEquals(0, intent.writes)
        assertEquals(0, backend.renders)
        assertEquals(0, backend.publisherCreations)
        // Only a subsequent normal explicit save can enter the producer.
        assertEquals(ManualOriginal24SavePhase.PUBLISHED, owner.advance().phase)
        assertEquals(1, backend.renders)
    }

    @Test fun publicationOnlyRecheckResumesUnknownEvidenceWithoutProducer() {
        val backend = Backend().also {
            it.existing = record(JpegPublicationPhase.UNKNOWN)
            it.reconciled = record(JpegPublicationPhase.PUBLISHING)
        }
        val intent = Storage()
        val owner = ManualOriginal24SaveOwner(request, backend, intent) { true }
        assertEquals(ManualOriginal24SavePhase.PUBLISHED, owner.advance(publicationOnly = true).phase)
        assertEquals(1, backend.reconciliationCalls)
        assertEquals(0, backend.renders)
        assertNull(intent.bytes)
    }

    @Test fun durableCancellationIsGrantedOnlyAfterFinalReleaseAndExplicitFinalization() {
        val intent = Storage(); val ledger = Storage()
        val backend = Backend().also { it.renderFailure = confirmedCancellation() }
        val owner = durableOwner(backend, intent, ledger)
        assertEquals(ManualOriginal24SavePhase.SAVING, owner.advance().phase)
        assertEquals(ManualOriginal24AttemptPhase.STARTED, ManualOriginal24AttemptCodec.decode(ledger.bytes!!).phase)
        assertFalse(owner.canSupersedeConfirmedCancellation())
        owner.releaseResources()
        assertEquals(ManualOriginal24AttemptPhase.STARTED, ManualOriginal24AttemptCodec.decode(ledger.bytes!!).phase)
        owner.confirmCancellationAfterRelease()
        assertEquals(ManualOriginal24SavePhase.CANCELLED, owner.state.value.phase)
        assertTrue(owner.canSupersedeConfirmedCancellation())
        backend.releaseFailure = IOException("must never close again after clean commit")
        owner.releaseResources()
        val restoredBackend = Backend()
        val restored = durableOwner(restoredBackend, intent, ledger)
        restored.restoreDurableState()
        assertEquals(ManualOriginal24SavePhase.CANCELLED, restored.state.value.phase)
        assertEquals(ManualOriginal24SavePhase.CANCELLED, restored.advance().phase)
        assertEquals(0, restoredBackend.renders)
        restoredBackend.beforeRender = {
            val record = ManualOriginal24AttemptCodec.decode(ledger.bytes!!)
            assertEquals(2L, record.attempt); assertEquals(ManualOriginal24AttemptPhase.STARTED, record.phase)
        }
        assertEquals(ManualOriginal24SavePhase.PUBLISHED, restored.advance(retryCancellation = true).phase)
        assertEquals(1, restoredBackend.renders)
    }

    @Test fun processLossBeforeFinalCleanAndLegacyIntentNeverRecover() {
        for (point in listOf("legacy", "started", "cancelCandidate", "released", "releaseFailed")) {
            val intent = Storage(); val ledger = Storage()
            val backend = Backend().also { it.renderFailure = confirmedCancellation() }
            val owner = durableOwner(backend, intent, ledger)
            if (point == "legacy") intent.bytes = ManualOriginal24RequestCodec.encode(request)
            else {
                owner.advance()
                if (point == "released") owner.releaseResources()
                if (point == "releaseFailed") {
                    backend.releaseFailure = IOException("last release")
                    assertThrows(IOException::class.java) { owner.releaseResources() }
                    owner.confirmCancellationAfterRelease()
                }
            }
            val restartedBackend = Backend()
            val restarted = durableOwner(restartedBackend, intent, ledger)
            restarted.restoreDurableState()
            assertEquals(point, ManualOriginal24SavePhase.HOLD, restarted.state.value.phase)
            assertFalse(restarted.canSupersedeConfirmedCancellation())
            restarted.advance(retryCancellation = true)
            assertEquals(0, restartedBackend.renders)
        }
    }

    @Test fun cleanWriteFailuresNeverAuthorizeInProcessButRestartReadsOnlyAtomicOutcome() {
        for (mode in listOf("before", "after", "readback")) {
            val intent = Storage(); val ledger = Storage()
            val owner = durableOwner(Backend().also { it.renderFailure = confirmedCancellation() }, intent, ledger)
            owner.advance(); owner.releaseResources()
            ledger.mode = mode
            owner.confirmCancellationAfterRelease()
            assertEquals(ManualOriginal24SavePhase.HOLD, owner.state.value.phase)
            assertFalse(owner.canSupersedeConfirmedCancellation())
            ledger.mode = "none"
            val restored = durableOwner(Backend(), intent, ledger)
            restored.restoreDurableState()
            // "readback" here fails the pre-write read: the old STARTED must remain held.
            assertEquals(if (mode == "after") ManualOriginal24SavePhase.CANCELLED else ManualOriginal24SavePhase.HOLD,
                restored.state.value.phase)
        }
    }

    @Test fun retryStartFailureCannotReuseCleanProofOrRunProducer() {
        for (mode in listOf("before", "after", "retryReadback", "retryMismatch")) {
            val intent = Storage(); val ledger = Storage()
            val owner = durableOwner(Backend().also { it.renderFailure = confirmedCancellation() }, intent, ledger)
            owner.advance(); owner.releaseResources(); owner.confirmCancellationAfterRelease()
            val backend = Backend()
            val restarted = durableOwner(backend, intent, ledger)
            restarted.restoreDurableState()
            ledger.mode = mode
            assertEquals(ManualOriginal24SavePhase.HOLD, restarted.advance(retryCancellation = true).phase)
            assertEquals(0, backend.renders)
            ledger.mode = "none"
            restarted.advance(retryCancellation = true)
            assertEquals(0, backend.renders)
            val afterKill = durableOwner(Backend(), intent, ledger)
            afterKill.restoreDurableState()
            assertEquals(if (mode == "after") ManualOriginal24SavePhase.HOLD else ManualOriginal24SavePhase.CANCELLED,
                afterKill.state.value.phase)
        }
    }

    @Test fun restartedCleanCanSupersedeButOldOwnerCannotRenderAndUnknownPublicationWins() {
        val intent = Storage(); val ledger = Storage(); var current = true
        val owner = durableOwner(Backend().also { it.renderFailure = confirmedCancellation() }, intent, ledger)
        owner.advance(); owner.releaseResources(); owner.confirmCancellationAfterRelease()
        val backend = Backend()
        val recovered = ManualOriginal24SaveOwner(request, backend, intent,
            ManualOriginal24AttemptJournal(request, ledger, intent)) { current }
        recovered.restoreDurableState()
        assertTrue(recovered.canSupersedeConfirmedCancellation())
        current = false
        assertEquals(ManualOriginal24SavePhase.HOLD, recovered.advance(retryCancellation = true).phase)
        assertEquals(0, backend.renders)
        for (phase in JpegPublicationPhase.entries) {
            val journalBackend = Backend().also { it.existing = record(phase) }
            val restored = durableOwner(journalBackend, intent, ledger)
            restored.restoreDurableState()
            assertFalse(restored.canSupersedeConfirmedCancellation())
            assertEquals(0, journalBackend.renders)
            if (phase == JpegPublicationPhase.UNKNOWN) {
                assertEquals(ManualOriginal24SaveReason.PUBLICATION_UNKNOWN, restored.state.value.reason)
                restored.advance(retryCancellation = true)
                assertEquals(0, journalBackend.renders)
            }
        }
    }

    @Test fun durableProofRejectsOrphansCorruptionAndIntentMismatch() {
        val intent = Storage(); val ledger = Storage()
        val owner = durableOwner(Backend().also { it.renderFailure = confirmedCancellation() }, intent, ledger)
        owner.advance(); owner.releaseResources(); owner.confirmCancellationAfterRelease()
        val goodIntent = intent.bytes!!.clone(); val goodLedger = ledger.bytes!!.clone()
        for (mode in listOf("noIntent", "intentMismatch", "badProof", "readFailure")) {
            intent.bytes = goodIntent.clone(); ledger.bytes = goodLedger.clone(); ledger.mode = "none"
            when (mode) {
                "noIntent" -> intent.bytes = null
                "intentMismatch" -> intent.bytes = byteArrayOf(1)
                "badProof" -> ledger.bytes = byteArrayOf(1)
                "readFailure" -> ledger.mode = "readback"
            }
            val backend = Backend(); val restored = durableOwner(backend, intent, ledger)
            restored.restoreDurableState()
            assertEquals(mode, ManualOriginal24SavePhase.HOLD, restored.state.value.phase)
            restored.advance(retryCancellation = true)
            assertEquals(0, backend.renders)
        }
    }

    private fun durableOwner(backend: Backend, intent: Storage, ledger: Storage) =
        ManualOriginal24SaveOwner(request, backend, intent, ManualOriginal24AttemptJournal(request, ledger, intent)) { true }

    @Test fun unconfirmedSlotReleaseCannotPersistCleanProof() {
        val intent = Storage(); val ledger = Storage()
        val owner = durableOwner(Backend().also { it.renderFailure = confirmedCancellation() }, intent, ledger)
        owner.advance(); owner.releaseResources()
        owner.confirmCancellationAfterRelease(slotReleased = false)
        assertEquals(ManualOriginal24SavePhase.HOLD, owner.state.value.phase)
        assertEquals(ManualOriginal24AttemptPhase.STARTED, ManualOriginal24AttemptCodec.decode(ledger.bytes!!).phase)
        val restarted = durableOwner(Backend(), intent, ledger)
        restarted.restoreDurableState()
        assertEquals(ManualOriginal24SavePhase.HOLD, restarted.state.value.phase)
    }

    @Test fun durableCancellationSuccessorCommitKeepsOldIntentAndFailsClosedOnUncertainCursor() {
        for (fault in listOf("none", "before", "after", "retryReadback")) {
            val metadata = Storage(); val intent = Storage(); val ledger = Storage()
            lateinit var recovered: ManualOriginal24SaveOwner
            val requests = ManualOriginal24Requests(source, metadata) { recovered.canSupersedeConfirmedCancellation() }
            val first = requests.prepare(request.strength)
            val initial = durableOwner(Backend().also { it.renderFailure = confirmedCancellation() }, intent, ledger)
            initial.advance(); initial.releaseResources(); initial.confirmCancellationAfterRelease()
            val backend = Backend()
            recovered = ManualOriginal24SaveOwner(first, backend, intent,
                ManualOriginal24AttemptJournal(first, ledger, intent)) { requests.isCurrent(first) }
            recovered.restoreDurableState()
            val preservedIntent = intent.bytes!!.clone(); val preservedProof = ledger.bytes!!.clone()
            metadata.mode = fault
            if (fault == "none") {
                val next = requests.prepare(.4)
                assertEquals(first.generation + 1, next.generation)
                assertEquals(next, requests.prepare(.4))
            } else assertThrows(IOException::class.java) { requests.prepare(.4) }
            assertFalse(requests.isCurrent(first))
            assertEquals(ManualOriginal24SavePhase.HOLD, recovered.advance(retryCancellation = true).phase)
            assertEquals(0, backend.renders)
            metadata.mode = "none"
            val coldCursor = ManualOriginal24Requests(source, metadata) { false }.current()!!
            assertEquals(if (fault == "before") first.generation else first.generation + 1, coldCursor.generation)
            assertArrayEquals(preservedIntent, intent.bytes)
            assertArrayEquals(preservedProof, ledger.bytes)
        }
    }

    @Test fun confirmedCancellationAllowsOneSuccessorWithoutErasingIntentOrRetryingOldRender() {
        val metadata = Storage()
        val intent = Storage()
        val backend = Backend().also { it.renderFailure = confirmedCancellation() }
        lateinit var owner: ManualOriginal24SaveOwner
        val requests = ManualOriginal24Requests(source, metadata) {
            assertEquals(owner.request, it)
            owner.canSupersedeConfirmedCancellation()
        }
        val first = requests.prepare(request.strength)
        owner = ManualOriginal24SaveOwner(first, backend, intent) { requests.isCurrent(first) }
        assertFalse(owner.canSupersedeConfirmedCancellation())
        assertEquals(ManualOriginal24SavePhase.CANCELLED, owner.advance().phase)
        val preserved = intent.bytes!!.clone()
        repeat(2) { assertTrue(owner.canSupersedeConfirmedCancellation()) }
        assertEquals(first, requests.prepare(first.strength))
        val next = requests.prepare(.4)
        assertEquals(first.generation + 1, next.generation)
        assertEquals(first.source, next.source)
        assertNotEquals(first.recipe, next.recipe)
        repeat(2) { assertEquals(next, requests.prepare(.4)) }
        assertEquals(2, metadata.writes)
        assertEquals(1, intent.writes)
        assertArrayEquals(preserved, intent.bytes)
        assertFalse(requests.isCurrent(first))
        backend.renderFailure = null
        val retired = owner.advance(retryCancellation = true)
        assertEquals(ManualOriginal24SavePhase.HOLD, retired.phase)
        assertEquals(ManualOriginal24SaveReason.SUPERSEDED, retired.reason)
        assertEquals(1, backend.renders)
        assertEquals(0, backend.publisherCreations)
        assertArrayEquals(preserved, intent.bytes)
        val nextRender = render.copy(request = render.request.copy(generation = next.generation, recipe = next.recipe),
            appliedStrength = next.strength)
        val nextBackend = Backend().also {
            it.generated = nextRender
            it.publication.result = JpegPublicationRecord(target.copy(generation = next.generation), nextRender,
                nextRender.outputFingerprint, phase = JpegPublicationPhase.PUBLISHED, uri = "content://media/external_primary/images/media/2")
        }
        val nextIntent = Storage()
        val nextOwner = ManualOriginal24SaveOwner(next, nextBackend, nextIntent) { requests.isCurrent(next) }
        assertEquals(ManualOriginal24SavePhase.PUBLISHED, nextOwner.advance().phase)
        assertEquals("content://media/external_primary/images/media/2", nextOwner.state.value.uri)
        assertEquals(1, nextBackend.renders)
        assertEquals(1, nextBackend.publisherCreations)
        assertArrayEquals(preserved, intent.bytes)
        assertArrayEquals(ManualOriginal24RequestCodec.encode(next), nextIntent.bytes)
    }

    @Test fun cancellationGenerationFenceRequiresLivePermitMatchingIntentAndNoPublicationOrResources() {
        for (changed in listOf("restart", "missing", "corrupt", "different", "resources", "unknown", "published", "readFailure")) {
            val backend = Backend().also { it.renderFailure = confirmedCancellation() }
            val intent = Storage()
            var owner = ManualOriginal24SaveOwner(request, backend, intent) { true }
            assertEquals(ManualOriginal24SavePhase.CANCELLED, owner.advance().phase)
            when (changed) {
                "restart" -> owner = ManualOriginal24SaveOwner(request, Backend(), intent) { true }
                "missing" -> intent.bytes = null
                "corrupt" -> intent.bytes = byteArrayOf(1, 2)
                "different" -> intent.bytes = ManualOriginal24RequestCodec.encode(request.copy(generation = 2))
                "resources" -> backend.held = true
                "unknown" -> backend.existing = record(JpegPublicationPhase.UNKNOWN)
                "published" -> backend.existing = record(JpegPublicationPhase.PUBLISHED)
                "readFailure" -> intent.mode = "readback"
            }
            if (changed == "readFailure") assertThrows(IOException::class.java) { owner.canSupersedeConfirmedCancellation() }
            else assertFalse(changed, owner.canSupersedeConfirmedCancellation())
            assertEquals(1, intent.writes)
            assertEquals(1, backend.renders)
            assertEquals(0, backend.publisherCreations)
        }
    }

    @Test fun gpuFailureAndUnconfirmedCancellationNeverAuthorizeSuccessorEvenAfterCleanup() {
        for (failure in listOf(gpuFailure(), CancellationException("JPEG entry unknown"),
            confirmedCancellation().also { it.addSuppressed(IOException("cleanup unknown")) })) {
            val backend = Backend().also { it.renderFailure = failure }
            val owner = ManualOriginal24SaveOwner(request, backend, Storage()) { true }
            owner.advance()
            owner.releaseResources()
            assertFalse(owner.canSupersedeConfirmedCancellation())
            assertEquals(1, backend.renders)
        }
    }

    @Test fun sameRecipeRetryStillWorksAfterInspectingCancellationGenerationFence() {
        val backend = Backend().also { it.renderFailure = confirmedCancellation() }
        val owner = ManualOriginal24SaveOwner(request, backend, Storage()) { true }
        owner.advance()
        assertTrue(owner.canSupersedeConfirmedCancellation())
        backend.renderFailure = null
        assertEquals(ManualOriginal24SavePhase.PUBLISHED, owner.advance(retryCancellation = true).phase)
        assertFalse(owner.canSupersedeConfirmedCancellation())
        assertEquals(2, backend.renders)
        assertEquals(1, backend.publisherCreations)
    }

    @Test fun cleanupFailureAfterConfirmedCancellationRevokesSuccessorAndRetryPermanently() {
        val backend = Backend().also { it.renderFailure = confirmedCancellation() }
        val intent = Storage()
        val owner = ManualOriginal24SaveOwner(request, backend, intent) { true }
        owner.advance()
        assertTrue(owner.canSupersedeConfirmedCancellation())
        backend.releaseFailure = IOException("cleanup readback failed")
        assertThrows(IOException::class.java) { owner.releaseResources() }
        backend.releaseFailure = null
        backend.renderFailure = null
        owner.releaseResources()
        assertFalse(owner.canSupersedeConfirmedCancellation())
        assertEquals(ManualOriginal24SavePhase.HOLD, owner.advance(retryCancellation = true).phase)
        assertEquals(1, backend.renders)
        assertEquals(1, intent.writes)
        assertArrayEquals(ManualOriginal24RequestCodec.encode(request), intent.bytes)
    }

    @Test fun stopBeforeAdmissionIsRetryableWithoutWritingAnIntentOrDuplicatingTheRender() {
        val backend = Backend()
        val storage = Storage()
        val owner = ManualOriginal24SaveOwner(request, backend, storage) { true }
        assertEquals(ManualOriginal24SavePhase.READY, owner.advance { true }.phase)
        assertEquals(0, backend.renders)
        assertEquals(0, storage.writes)
        assertEquals(ManualOriginal24SavePhase.PUBLISHED, owner.advance().phase)
        assertEquals(1, backend.renders)
        assertEquals(1, storage.writes)
    }

    @Test fun processDeathAfterPrivateProofButBeforeJournalCannotAuthorizeAnotherRender() {
        val backend = Backend()
        val storage = Storage()
        var stopped = false
        backend.beforeRender = { stopped = true }
        val owner = ManualOriginal24SaveOwner(request, backend, storage) { true }
        assertEquals(ManualOriginal24SavePhase.UNCONFIRMED, owner.advance { stopped }.phase)
        assertEquals(0, backend.publisherCreations)
        // In-process retry still has the verified private proof.
        assertEquals(ManualOriginal24SavePhase.PUBLISHED, owner.advance().phase)
        assertEquals(1, backend.renders)
        // A simulated restart without a durable publication record has only the intent.
        val restartedBackend = Backend()
        val restarted = ManualOriginal24SaveOwner(request, restartedBackend, storage) { true }
        assertEquals(ManualOriginal24SavePhase.HOLD, restarted.advance().phase)
        assertEquals(0, restartedBackend.renders)
        assertEquals(0, restartedBackend.publisherCreations)
    }

    private val source = SharedOriginalReference("content://test/original/1", OriginalFingerprint(3, "a".repeat(64)), OriginalGrant.USER_SELECTED)
    private val request = Original24Request(ManualOriginal24Requests.identity(source), 1, source, .7)
    private val output = JpegOutputDescription(16, 12, 1, "sRGB", 4)
    private val render = ManualOriginal24Render(RenderedJpegRequest(request.captureId, request.generation, source, request.recipe, output),
        OriginalRasterGeometry(16, 12, 1, 16, 12, true), OriginalFingerprint(4, "b".repeat(64)), request.strength, .2)
    private val target = JpegPublicationTarget(request.captureId, request.generation, "a".repeat(32))
    private val uri = "content://media/external_primary/images/media/1"
    private fun record(phase: JpegPublicationPhase) = JpegPublicationRecord(target, render, render.outputFingerprint, phase = phase,
        uri = if (phase in setOf(JpegPublicationPhase.PREPARED, JpegPublicationPhase.INSERTING)) null else uri)

    @Test fun constructAndSourceMatchingDoNotRenderAndStrengthRemainsImmutable() {
        val backend = Backend()
        val storage = Storage()
        val owner = ManualOriginal24SaveOwner(request, backend, storage) { true }
        assertEquals(ManualOriginal24SavePhase.READY, owner.state.value.phase)
        assertEquals(.7, owner.appliedStrength, 0.0)
        assertTrue(owner.matches(source))
        assertFalse(owner.matches(source.copy(uri = "content://test/original/2")))
        assertEquals(0, backend.renders)
        assertEquals(0, storage.writes)
    }

    @Test fun explicitSavePersistsIntentBeforeRenderingAndRetainsOnePublisher() {
        val backend = Backend()
        val storage = Storage()
        backend.beforeRender = { assertArrayEquals(ManualOriginal24RequestCodec.encode(request), storage.bytes) }
        val owner = ManualOriginal24SaveOwner(request, backend, storage) { true }
        assertEquals(ManualOriginal24SavePhase.PUBLISHED, owner.advance().phase)
        assertEquals(uri, owner.state.value.uri)
        assertEquals(ManualOriginal24SavePhase.PUBLISHED, owner.advance().phase)
        assertEquals(1, backend.renders)
        assertEquals(1, backend.publisherCreations)
        assertEquals(2, backend.publication.advances)
        assertEquals(1, storage.writes)
    }

    @Test fun persistedProofRecoversPublicationWithoutGeneratingOrWritingIntent() {
        for (phase in listOf(JpegPublicationPhase.PREPARED, JpegPublicationPhase.COPYING, JpegPublicationPhase.PUBLISHING, JpegPublicationPhase.PUBLISHED)) {
            val backend = Backend().also { it.existing = record(phase) }
            val storage = Storage()
            val owner = ManualOriginal24SaveOwner(request, backend, storage) { true }
            assertEquals(ManualOriginal24SavePhase.PUBLISHED, owner.advance().phase)
            assertEquals(0, backend.renders)
            assertEquals(1, backend.publication.advances)
            assertEquals(0, storage.writes)
        }
    }

    @Test fun unknownPublicationNeverCreatesPublisherOrGenerates() {
        val backend = Backend().also { it.existing = record(JpegPublicationPhase.UNKNOWN) }
        val owner = ManualOriginal24SaveOwner(request, backend, Storage()) { true }
        repeat(2) { assertEquals(ManualOriginal24SavePhase.UNCONFIRMED, owner.advance().phase) }
        assertEquals(uri, owner.state.value.uri)
        assertEquals(0, backend.renders)
        assertEquals(0, backend.publisherCreations)
    }

    @Test fun failureAndRestartWithIntentCannotAcquireFreshRenderAttempt() {
        val backend = Backend().also { it.renderFailure = IOException("render failed") }
        val storage = Storage()
        val owner = ManualOriginal24SaveOwner(request, backend, storage) { true }
        assertEquals(ManualOriginal24SavePhase.HOLD, owner.advance().phase)
        backend.renderFailure = null
        assertEquals(ManualOriginal24SavePhase.HOLD, owner.advance().phase)
        val restartedBackend = Backend()
        val restarted = ManualOriginal24SaveOwner(request, restartedBackend, storage) { true }
        assertEquals(ManualOriginal24SavePhase.HOLD, restarted.advance().phase)
        assertEquals(1, backend.renders)
        assertEquals(0, restartedBackend.renders)
        assertEquals(0, backend.publisherCreations)
    }

    @Test fun intentReplaceOrReadbackFailureNeverStartsHeavyWork() {
        for (mode in listOf("before", "after", "readback")) {
            val storage = Storage().also { it.mode = mode }
            val backend = Backend()
            val owner = ManualOriginal24SaveOwner(request, backend, storage) { true }
            assertEquals(ManualOriginal24SavePhase.HOLD, owner.advance().phase)
            storage.mode = "none"
            assertEquals(ManualOriginal24SavePhase.HOLD, owner.advance().phase)
            assertEquals(0, backend.renders)
            assertEquals(0, backend.publisherCreations)
            assertEquals(1, storage.writes)
        }
    }

    @Test fun uncertainPublisherReusesProofAndOwnerWithoutRenderingAgain() {
        val backend = Backend().also { it.publication.failure = IOException("lost publish acknowledgement") }
        val owner = ManualOriginal24SaveOwner(request, backend, Storage()) { true }
        assertEquals(ManualOriginal24SavePhase.UNCONFIRMED, owner.advance().phase)
        backend.publication.failure = null
        assertEquals(ManualOriginal24SavePhase.PUBLISHED, owner.advance().phase)
        assertEquals(1, backend.renders)
        assertEquals(1, backend.publisherCreations)
        assertEquals(2, backend.publication.advances)
    }

    @Test fun publicationIoExceptionDoesNotRecordGpuFailureOrOverwritePriorGpuFailure() {
        val recorded = mutableListOf<GpuSaveFailureReason>()
        val backend = Backend()
        val owner = ManualOriginal24SaveOwner(request, object : ManualOriginal24SaveBackend by backend {
            override fun render(stop: () -> Boolean): ManualOriginal24Render = try {
                backend.render(stop)
            } catch (failure: Throwable) {
                throw classifyGpuSaveFailure(failure, gpuFailureReportingEnabled = true, inPublication = false) {
                    recorded += it
                }
            }
            override fun publisher(render: ManualOriginal24Render): ManualOriginal24Publication {
                val delegate = backend.publisher(render)
                return object : ManualOriginal24Publication by delegate {
                    override fun advance(stop: () -> Boolean): JpegPublicationRecord = try {
                        delegate.advance(stop)
                    } catch (failure: Throwable) {
                        throw classifyGpuSaveFailure(failure, gpuFailureReportingEnabled = true, inPublication = true) {
                            recorded += it
                        }
                    }
                }
            }
        }, Storage()) { true }

        backend.renderFailure = gpuFailure(GpuSaveFailureReason.CONTEXT_LOST)
        val failed = owner.advance()
        assertEquals(ManualOriginal24SavePhase.GPU_FAILED, failed.phase)
        assertEquals(GpuSaveFailure(GpuSaveFailureReason.CONTEXT_LOST, 1), failed.gpuFailure)
        assertEquals(listOf(GpuSaveFailureReason.CONTEXT_LOST), recorded)

        backend.renderFailure = null
        val publicationStop = IOException("JPEG publication stopped or superseded")
        backend.publication.failure = publicationStop
        val unconfirmed = owner.advance(retryGpuFailure = true)
        assertEquals(ManualOriginal24SavePhase.UNCONFIRMED, unconfirmed.phase)
        assertEquals(ManualOriginal24SaveReason.OPERATION_FAILED, unconfirmed.reason)
        assertEquals(GpuSaveFailure(GpuSaveFailureReason.CONTEXT_LOST, 1), unconfirmed.gpuFailure)
        assertSame(publicationStop, owner.lastFailure)
        assertEquals(listOf(GpuSaveFailureReason.CONTEXT_LOST), recorded)

        backend.publication.failure = null
        val published = owner.advance()
        assertEquals(ManualOriginal24SavePhase.PUBLISHED, published.phase)
        assertEquals(GpuSaveFailure(GpuSaveFailureReason.CONTEXT_LOST, 1), published.gpuFailure)
        assertEquals(listOf(GpuSaveFailureReason.CONTEXT_LOST), recorded)
        assertEquals(2, backend.renders)
        assertEquals(1, backend.publisherCreations)
        assertEquals(2, backend.publication.advances)

        val freshRecorded = mutableListOf<GpuSaveFailureReason>()
        val freshBackend = Backend().also { it.publication.failure = IOException("JPEG publication unconfirmed") }
        val freshOwner = ManualOriginal24SaveOwner(request, object : ManualOriginal24SaveBackend by freshBackend {
            override fun publisher(render: ManualOriginal24Render): ManualOriginal24Publication {
                val delegate = freshBackend.publisher(render)
                return object : ManualOriginal24Publication by delegate {
                    override fun advance(stop: () -> Boolean): JpegPublicationRecord = try {
                        delegate.advance(stop)
                    } catch (failure: Throwable) {
                        throw classifyGpuSaveFailure(failure, gpuFailureReportingEnabled = true, inPublication = true) {
                            freshRecorded += it
                        }
                    }
                }
            }
        }, Storage()) { true }
        val freshUnconfirmed = freshOwner.advance()
        assertEquals(ManualOriginal24SavePhase.UNCONFIRMED, freshUnconfirmed.phase)
        assertNull(freshUnconfirmed.gpuFailure)
        assertTrue(freshRecorded.isEmpty())
        freshBackend.publication.failure = null
        val freshPublished = freshOwner.advance()
        assertEquals(ManualOriginal24SavePhase.PUBLISHED, freshPublished.phase)
        assertNull(freshPublished.gpuFailure)
        assertTrue(freshRecorded.isEmpty())
        assertEquals(1, freshBackend.renders)
    }

    @Test fun uncertainProducerCloseHoldsEvenIfItReturnedProof() {
        val backend = Backend().also { it.beforeRender = { it.held = true } }
        val owner = ManualOriginal24SaveOwner(request, backend, Storage()) { true }
        assertEquals(ManualOriginal24SavePhase.HOLD, owner.advance().phase)
        owner.releaseResources()
        assertFalse(owner.hasUnreleasedResources)
        assertEquals(ManualOriginal24SavePhase.HOLD, owner.advance().phase)
        assertEquals(1, backend.renders)
        assertEquals(0, backend.publisherCreations)
    }

    @Test fun uncertainPublisherCloseHoldsUntilSameOwnerResourcesAreReleased() {
        val backend = Backend().also { it.publication.holdOnAdvance = true }
        val owner = ManualOriginal24SaveOwner(request, backend, Storage()) { true }
        assertEquals(ManualOriginal24SavePhase.HOLD, owner.advance().phase)
        assertTrue(owner.hasUnreleasedResources)
        assertEquals(ManualOriginal24SavePhase.HOLD, owner.advance().phase)
        assertEquals(1, backend.publication.advances)
        owner.releaseResources()
        backend.publication.holdOnAdvance = false
        assertEquals(ManualOriginal24SavePhase.PUBLISHED, owner.advance().phase)
        assertEquals(1, backend.renders)
        assertEquals(1, backend.publisherCreations)
        assertEquals(2, backend.publication.advances)
    }

    @Test fun existingResourcesMustBeReleasedBeforeAnyNewWork() {
        val backend = Backend().also { it.held = true }
        val owner = ManualOriginal24SaveOwner(request, backend, Storage()) { true }
        assertEquals(ManualOriginal24SavePhase.HOLD, owner.advance().phase)
        assertEquals(0, backend.renders)
        owner.releaseResources()
        assertEquals(ManualOriginal24SavePhase.PUBLISHED, owner.advance().phase)
    }

    @Test fun sourceGenerationAndAppliedStrengthMismatchHoldBeforePublication() {
        for (foreign in listOf(
            render.copy(request = render.request.copy(source = source.copy(uri = "content://test/original/2"))),
            render.copy(request = render.request.copy(generation = 2)),
            render.copy(request = render.request.copy(recipe = ManualOriginal24Render.recipe(.5)), appliedStrength = .5))) {
            val backend = Backend().also { it.generated = foreign }
            val owner = ManualOriginal24SaveOwner(request, backend, Storage()) { true }
            assertEquals(ManualOriginal24SavePhase.HOLD, owner.advance().phase)
            assertEquals(0, backend.publisherCreations)
        }
    }

    @Test fun stoppedOrSupersededRequestsCannotStartRendering() {
        val backend = Backend()
        val storage = Storage()
        val stopped = ManualOriginal24SaveOwner(request, backend, storage) { true }
        assertEquals(ManualOriginal24SavePhase.READY, stopped.advance { true }.phase)
        assertEquals(0, storage.writes)
        val stale = ManualOriginal24SaveOwner(request, backend, storage) { false }
        assertEquals(ManualOriginal24SavePhase.HOLD, stale.advance().phase)
        assertEquals(0, backend.renders)
    }

    @Test fun reentrantAdvanceIsRejectedWithoutSecondRenderOrPublisher() {
        val backend = Backend()
        val owner = ManualOriginal24SaveOwner(request, backend, Storage()) { true }
        backend.beforeRender = { assertThrows(IOException::class.java) { owner.advance() } }
        assertEquals(ManualOriginal24SavePhase.PUBLISHED, owner.advance().phase)
        assertEquals(1, backend.renders)
    }

    @Test fun cancellationAfterPublicationOrDuringResourceInspectionCannotReturnPublished() {
        for (boundary in listOf("publication", "resources")) {
            val backend = Backend()
            var stopped = false
            if (boundary == "publication") backend.publication.afterAdvance = { stopped = true }
            else backend.publication.beforeResourceCheck = { stopped = true }
            val owner = ManualOriginal24SaveOwner(request, backend, Storage()) { true }
            val cancelled = owner.advance { stopped }
            assertEquals(ManualOriginal24SavePhase.UNCONFIRMED, cancelled.phase)
            assertEquals(ManualOriginal24SaveReason.STOPPED, cancelled.reason)
            assertEquals(uri, cancelled.uri)
            assertEquals(cancelled, owner.state.value)
            assertEquals(1, backend.renders)
            assertEquals(1, backend.publisherCreations)
            // Retry rechecks the same publication rather than generating or allocating again.
            backend.publication.afterAdvance = {}; backend.publication.beforeResourceCheck = {}
            stopped = false
            assertEquals(ManualOriginal24SavePhase.PUBLISHED, owner.advance().phase)
            assertEquals(1, backend.renders)
            assertEquals(1, backend.publisherCreations)
            assertEquals(2, backend.publication.advances)
        }
    }

    @Test fun supersededAfterPublicationOrDuringResourceInspectionHoldsInsteadOfReturningPublished() {
        for (boundary in listOf("publication", "resources")) {
            val backend = Backend()
            var current = true
            if (boundary == "publication") backend.publication.afterAdvance = { current = false }
            else backend.publication.beforeResourceCheck = { current = false }
            val owner = ManualOriginal24SaveOwner(request, backend, Storage()) { current }
            val stale = owner.advance()
            assertEquals(ManualOriginal24SavePhase.HOLD, stale.phase)
            assertEquals(ManualOriginal24SaveReason.SUPERSEDED, stale.reason)
            assertEquals(uri, stale.uri)
            assertEquals(stale, owner.state.value)
            current = true
            assertEquals(stale, owner.advance()) // Superseded generations never regain authority.
            assertEquals(1, backend.renders)
            assertEquals(1, backend.publisherCreations)
            assertEquals(1, backend.publication.advances)
        }
    }

    @Test fun cleanGpuFailureRecordsTheReasonAndCountWithoutAnImplicitRetry() {
        for (reason in GpuSaveFailureReason.entries) {
            val failure = gpuFailure(reason)
            val backend = Backend().also { it.renderFailure = failure }
            val storage = Storage()
            val owner = ManualOriginal24SaveOwner(request, backend, storage) { true }
            val failed = owner.advance()
            assertEquals(ManualOriginal24SavePhase.GPU_FAILED, failed.phase)
            assertEquals(ManualOriginal24SaveReason.OPERATION_FAILED, failed.reason)
            assertEquals(GpuSaveFailure(reason, 1), failed.gpuFailure)
            assertNull(failed.uri)
            assertSame(failure, owner.lastFailure)
            assertFalse(owner.hasUnreleasedResources)
            assertArrayEquals(ManualOriginal24RequestCodec.encode(request), storage.bytes)
            backend.renderFailure = null
            owner.releaseResources()
            repeat(3) { assertEquals(failed, owner.advance()) }
            assertEquals(1, backend.publicationReads)
            assertEquals(1, backend.renders)
            assertEquals(1, storage.writes)
            assertEquals(0, backend.publisherCreations)
        }
    }

    @Test fun explicitGpuRetryRevalidatesTheIntentAndPublishesOnlyTheSuccessfulRender() {
        val backend = Backend().also { it.renderFailure = gpuFailure() }
        val storage = Storage()
        val owner = ManualOriginal24SaveOwner(request, backend, storage) { true }
        owner.advance()
        val intent = storage.bytes!!.clone()
        backend.beforeRender = {
            assertArrayEquals(intent, storage.bytes)
            assertEquals(0, backend.publisherCreations)
        }
        backend.renderFailure = null
        val published = owner.advance(retryGpuFailure = true)
        assertEquals(ManualOriginal24SavePhase.PUBLISHED, published.phase)
        assertEquals(GpuSaveFailure(GpuSaveFailureReason.RENDER_FAILED, 1), published.gpuFailure)
        assertEquals(uri, published.uri)
        assertEquals(2, backend.renders)
        assertEquals(2, storage.writes)
        assertArrayEquals(intent, storage.bytes)
        assertEquals(1, backend.publisherCreations)
        repeat(2) { assertEquals(published, owner.advance(retryGpuFailure = true)) }
        assertEquals(2, backend.renders)
        assertEquals(1, backend.publisherCreations)
    }

    @Test fun eachExplicitGpuFailureUpdatesTheCountAndLatestReasonOnce() {
        val backend = Backend()
        val owner = ManualOriginal24SaveOwner(request, backend, Storage()) { true }
        for ((index, reason) in GpuSaveFailureReason.entries.withIndex()) {
            backend.renderFailure = gpuFailure(reason)
            val failed = owner.advance(retryGpuFailure = index > 0)
            assertEquals(ManualOriginal24SavePhase.GPU_FAILED, failed.phase)
            assertEquals(GpuSaveFailure(reason, index + 1L), failed.gpuFailure)
            repeat(2) { assertEquals(failed, owner.advance()) }
            assertEquals(index + 1, backend.renders)
            assertEquals(0, backend.publisherCreations)
        }
    }

    @Test fun gpuRetryPermissionDoesNotSurviveRestartEvenWithExplicitRetryRequested() {
        for (explicit in listOf(false, true)) {
            val backend = Backend().also { it.renderFailure = gpuFailure() }
            val storage = Storage()
            val owner = ManualOriginal24SaveOwner(request, backend, storage) { true }
            assertEquals(ManualOriginal24SavePhase.GPU_FAILED, owner.advance().phase)
            val restartedBackend = Backend()
            val restarted = ManualOriginal24SaveOwner(request, restartedBackend, storage) { true }
            val held = restarted.advance(retryGpuFailure = explicit)
            assertEquals(ManualOriginal24SavePhase.HOLD, held.phase)
            assertEquals(ManualOriginal24SaveReason.GENERATION_STARTED, held.reason)
            assertEquals(held, restarted.advance(retryGpuFailure = true))
            assertEquals(0, restartedBackend.renders)
            assertEquals(0, restartedBackend.publisherCreations)
            assertEquals(1, storage.writes)
        }
    }

    @Test fun explicitRetryCannotBypassMissingCorruptOrForeignIntentAfterGpuFailure() {
        for (changed in listOf<ByteArray?>(null, byteArrayOf(1, 2, 3),
            ManualOriginal24RequestCodec.encode(request.copy(generation = 2)),
            ManualOriginal24RequestCodec.encode(request.copy(strength = .5)))) {
            val backend = Backend().also { it.renderFailure = gpuFailure() }
            val storage = Storage()
            val owner = ManualOriginal24SaveOwner(request, backend, storage) { true }
            owner.advance()
            storage.bytes = changed
            backend.renderFailure = null
            val held = owner.advance(retryGpuFailure = true)
            assertEquals(ManualOriginal24SavePhase.HOLD, held.phase)
            assertEquals(ManualOriginal24SaveReason.GENERATION_STARTED, held.reason)
            storage.bytes = ManualOriginal24RequestCodec.encode(request)
            assertEquals(held, owner.advance(retryGpuFailure = true))
            assertEquals(1, backend.renders)
            assertEquals(1, storage.writes)
            assertEquals(0, backend.publisherCreations)
        }
    }

    @Test fun gpuRetryIntentWriteOrReadbackAmbiguityIsTerminalWithoutAnotherRender() {
        for (mode in listOf("before", "after", "readback", "retryReadback", "retryMismatch")) {
            val backend = Backend().also { it.renderFailure = gpuFailure() }
            val storage = Storage()
            val owner = ManualOriginal24SaveOwner(request, backend, storage) { true }
            owner.advance()
            backend.renderFailure = null
            storage.mode = mode
            val held = owner.advance(retryGpuFailure = true)
            assertEquals(ManualOriginal24SavePhase.HOLD, held.phase)
            assertEquals(ManualOriginal24SaveReason.OPERATION_FAILED, held.reason)
            storage.mode = "none"
            assertEquals(held, owner.advance(retryGpuFailure = true))
            assertEquals(1, backend.renders)
            assertEquals(0, backend.publisherCreations)
        }
    }

    @Test fun gpuFailureWithUnconfirmedCleanupSuppressedFailureOrLiveResourcesIsTerminal() {
        for (ambiguity in listOf("cleanup", "suppressed", "resources")) {
            val failure = gpuFailure(cleanupConfirmed = ambiguity != "cleanup")
            if (ambiguity == "suppressed") failure.addSuppressed(IOException("cleanup unconfirmed"))
            val backend = Backend().also {
                it.renderFailure = failure
                if (ambiguity == "resources") it.beforeRender = { it.held = true }
            }
            val owner = ManualOriginal24SaveOwner(request, backend, Storage()) { true }
            val held = owner.advance()
            assertEquals(ManualOriginal24SavePhase.HOLD, held.phase)
            assertEquals(GpuSaveFailure(GpuSaveFailureReason.RENDER_FAILED, 1), held.gpuFailure)
            backend.renderFailure = null
            backend.beforeRender = {}
            owner.releaseResources()
            assertFalse(owner.hasUnreleasedResources)
            assertEquals(held, owner.advance(retryGpuFailure = true))
            assertEquals(1, backend.renders)
            assertEquals(0, backend.publisherCreations)
        }
    }

    @Test fun ordinaryFailureAfterExplicitGpuRetryDoesNotCreateAnotherRetryPermit() {
        val backend = Backend().also { it.renderFailure = gpuFailure() }
        val owner = ManualOriginal24SaveOwner(request, backend, Storage()) { true }
        owner.advance()
        backend.renderFailure = IOException("JPEG or source verification failed")
        val held = owner.advance(retryGpuFailure = true)
        assertEquals(ManualOriginal24SavePhase.HOLD, held.phase)
        assertEquals(GpuSaveFailure(GpuSaveFailureReason.RENDER_FAILED, 1), held.gpuFailure)
        backend.renderFailure = null
        assertEquals(held, owner.advance(retryGpuFailure = true))
        assertEquals(2, backend.renders)
        assertEquals(0, backend.publisherCreations)
    }

    @Test fun gpuExceptionAfterProofOrPublisherCreationCannotAuthorizeRerender() {
        for (boundary in listOf("publisher", "publication")) {
            val backend = Backend()
            val failure = gpuFailure()
            if (boundary == "publisher") backend.publisherFailure = failure
            else backend.publication.failure = failure
            val owner = ManualOriginal24SaveOwner(request, backend, Storage()) { true }
            assertEquals(ManualOriginal24SavePhase.UNCONFIRMED, owner.advance().phase)
            backend.publisherFailure = null
            backend.publication.failure = null
            assertEquals(ManualOriginal24SavePhase.PUBLISHED, owner.advance(retryGpuFailure = true).phase)
            assertEquals(1, backend.renders)
        }
    }

    @Test fun cancellationOrSupersessionAtGpuFailureCannotOfferRetry() {
        for (cancelled in listOf(false, true)) {
            var stopped = false
            var current = true
            val backend = Backend().also {
                it.renderFailure = gpuFailure()
                it.beforeRender = { if (cancelled) stopped = true else current = false }
            }
            val owner = ManualOriginal24SaveOwner(request, backend, Storage()) { current }
            val held = owner.advance { stopped }
            assertEquals(ManualOriginal24SavePhase.HOLD, held.phase)
            assertEquals(GpuSaveFailure(GpuSaveFailureReason.RENDER_FAILED, 1), held.gpuFailure)
            stopped = false; current = true; backend.renderFailure = null
            assertEquals(held, owner.advance(retryGpuFailure = true))
            assertEquals(1, backend.renders)
            assertEquals(0, backend.publisherCreations)
        }
    }

    @Test fun stoppedExplicitRetryDoesNotWriteIntentOrConsumeAnotherRender() {
        val backend = Backend().also { it.renderFailure = gpuFailure() }
        val storage = Storage()
        val owner = ManualOriginal24SaveOwner(request, backend, storage) { true }
        owner.advance()
        backend.renderFailure = null
        val stopped = owner.advance(retryGpuFailure = true) { true }
        assertEquals(ManualOriginal24SavePhase.GPU_FAILED, stopped.phase)
        assertEquals(ManualOriginal24SaveReason.STOPPED, stopped.reason)
        assertEquals(1, backend.renders)
        assertEquals(1, storage.writes)
        assertEquals(stopped, owner.advance())
        assertEquals(ManualOriginal24SavePhase.PUBLISHED, owner.advance(retryGpuFailure = true).phase)
        assertEquals(2, backend.renders)
    }

    @Test fun supersededGpuFailureCannotBeRetriedEvenIfAuthorityLaterReturns() {
        var current = true
        val backend = Backend().also { it.renderFailure = gpuFailure() }
        val owner = ManualOriginal24SaveOwner(request, backend, Storage()) { current }
        owner.advance()
        backend.renderFailure = null
        current = false
        val held = owner.advance(retryGpuFailure = true)
        assertEquals(ManualOriginal24SavePhase.HOLD, held.phase)
        assertEquals(ManualOriginal24SaveReason.SUPERSEDED, held.reason)
        current = true
        assertEquals(held, owner.advance(retryGpuFailure = true))
        assertEquals(1, backend.renders)
        assertEquals(0, backend.publisherCreations)
    }

    @Test fun cancellationOrSupersessionAfterRetryIntentReadbackPreventsAnotherRender() {
        for (cancelled in listOf(false, true)) {
            var stopped = false
            var current = true
            val backend = Backend().also { it.renderFailure = gpuFailure() }
            val storage = Storage()
            val owner = ManualOriginal24SaveOwner(request, backend, storage) { current }
            owner.advance()
            backend.renderFailure = null
            storage.afterReplace = { if (cancelled) stopped = true else current = false }
            val held = owner.advance(retryGpuFailure = true) { stopped }
            assertEquals(if (cancelled) ManualOriginal24SavePhase.CANCELLED else ManualOriginal24SavePhase.HOLD, held.phase)
            stopped = false; current = true; storage.afterReplace = {}
            // A GPU-failure retry flag cannot reuse a new cancellation permit.
            assertEquals(held, owner.advance(retryGpuFailure = true))
            assertEquals(1, backend.renders)
            assertEquals(2, storage.writes)
            assertEquals(0, backend.publisherCreations)
        }
    }

    @Test fun explicitRetryWithRecoveredPublishedOrUnknownProofNeverRendersAgain() {
        for (phase in listOf(JpegPublicationPhase.PUBLISHED, JpegPublicationPhase.UNKNOWN)) {
            val backend = Backend().also { it.renderFailure = gpuFailure() }
            val storage = Storage()
            val owner = ManualOriginal24SaveOwner(request, backend, storage) { true }
            owner.advance()
            backend.renderFailure = null
            backend.existing = record(phase)
            val recovered = owner.advance(retryGpuFailure = true)
            assertEquals(if (phase == JpegPublicationPhase.PUBLISHED) ManualOriginal24SavePhase.PUBLISHED
                else ManualOriginal24SavePhase.UNCONFIRMED, recovered.phase)
            assertEquals(1, backend.renders)
            assertEquals(1, storage.writes)
            assertEquals(if (phase == JpegPublicationPhase.PUBLISHED) 1 else 0, backend.publisherCreations)
        }
    }

    @Test fun conflictingPublicationAfterGpuFailureHoldsWithoutRetryingTheProducer() {
        val backend = Backend().also { it.renderFailure = gpuFailure() }
        val storage = Storage()
        val owner = ManualOriginal24SaveOwner(request, backend, storage) { true }
        owner.advance()
        backend.existing = record(JpegPublicationPhase.PUBLISHED).copy(render = render.copy(
            request = render.request.copy(source = source.copy(uri = "content://test/original/2"))))
        val held = owner.advance(retryGpuFailure = true)
        assertEquals(ManualOriginal24SavePhase.HOLD, held.phase)
        assertEquals(ManualOriginal24SaveReason.OPERATION_FAILED, held.reason)
        backend.existing = null; backend.renderFailure = null
        assertEquals(held, owner.advance(retryGpuFailure = true))
        assertEquals(1, backend.renders)
        assertEquals(0, backend.publisherCreations)
        assertEquals(1, storage.writes)
    }

    @Test fun explicitRetryCannotBypassAnOrdinaryProducerFailure() {
        val backend = Backend().also { it.renderFailure = IOException("JPEG close unconfirmed") }
        val owner = ManualOriginal24SaveOwner(request, backend, Storage()) { true }
        val held = owner.advance()
        backend.renderFailure = null
        assertEquals(ManualOriginal24SavePhase.HOLD, held.phase)
        assertNull(held.gpuFailure)
        assertEquals(held, owner.advance(retryGpuFailure = true))
        assertEquals(1, backend.renders)
        assertEquals(0, backend.publisherCreations)
    }

    @Test fun explicitRetryWaitsForResourcesAndCleanupAloneDoesNotRetry() {
        val backend = Backend().also { it.renderFailure = gpuFailure() }
        val storage = Storage()
        val owner = ManualOriginal24SaveOwner(request, backend, storage) { true }
        owner.advance()
        backend.renderFailure = null
        backend.held = true
        val held = owner.advance(retryGpuFailure = true)
        assertEquals(ManualOriginal24SavePhase.HOLD, held.phase)
        assertEquals(ManualOriginal24SaveReason.RESOURCES_HELD, held.reason)
        assertEquals(1, backend.renders)
        assertEquals(1, storage.writes)
        owner.releaseResources()
        assertEquals(held, owner.advance())
        assertEquals(1, backend.renders)
        assertEquals(ManualOriginal24SavePhase.PUBLISHED, owner.advance(retryGpuFailure = true).phase)
        assertEquals(2, backend.renders)
        assertEquals(1, backend.publisherCreations)
    }

    @Test fun successfulRetryStoppedAfterPrivateProofReusesProofWithoutAnotherRender() {
        val backend = Backend().also { it.renderFailure = gpuFailure() }
        val owner = ManualOriginal24SaveOwner(request, backend, Storage()) { true }
        owner.advance()
        var stopped = false
        backend.renderFailure = null
        backend.beforeRender = { stopped = true }
        val paused = owner.advance(retryGpuFailure = true) { stopped }
        assertEquals(ManualOriginal24SavePhase.UNCONFIRMED, paused.phase)
        assertEquals(ManualOriginal24SaveReason.STOPPED, paused.reason)
        assertEquals(0, backend.publisherCreations)
        stopped = false
        backend.beforeRender = {}
        assertEquals(ManualOriginal24SavePhase.PUBLISHED, owner.advance().phase)
        assertEquals(2, backend.renders)
        assertEquals(1, backend.publisherCreations)
    }

    @Test fun successfulGpuRetryCannotPublishMismatchedProofOrRetryThatConflict() {
        val backend = Backend().also { it.renderFailure = gpuFailure() }
        val owner = ManualOriginal24SaveOwner(request, backend, Storage()) { true }
        owner.advance()
        backend.renderFailure = null
        backend.generated = render.copy(request = render.request.copy(generation = 2))
        val held = owner.advance(retryGpuFailure = true)
        assertEquals(ManualOriginal24SavePhase.HOLD, held.phase)
        assertEquals(ManualOriginal24SaveReason.OPERATION_FAILED, held.reason)
        backend.generated = render
        assertEquals(held, owner.advance(retryGpuFailure = true))
        assertEquals(2, backend.renders)
        assertEquals(0, backend.publisherCreations)
    }

    @Test fun confirmedCancellationWaitsForExplicitRetryAndKeepsTheImmutableIntent() {
        val cancellation = confirmedCancellation()
        var stopped = false
        val backend = Backend().also {
            it.renderFailure = cancellation
            it.beforeRender = { stopped = true }
        }
        val storage = Storage()
        val owner = ManualOriginal24SaveOwner(request, backend, storage) { true }
        val cancelled = owner.advance { stopped }
        assertEquals(ManualOriginal24SavePhase.CANCELLED, cancelled.phase)
        assertEquals(ManualOriginal24SaveReason.STOPPED, cancelled.reason)
        assertNull(cancelled.uri)
        assertNull(cancelled.gpuFailure)
        assertSame(cancellation, owner.lastFailure)
        val intent = storage.bytes!!.clone()
        owner.releaseResources()
        backend.renderFailure = null
        backend.beforeRender = {}
        stopped = false
        repeat(3) { assertEquals(cancelled, owner.advance()) }
        assertEquals(cancelled, owner.advance(retryGpuFailure = true))
        assertEquals(1, backend.publicationReads)
        assertEquals(1, backend.renders)
        assertEquals(0, backend.publisherCreations)
        assertEquals(1, storage.writes)
        backend.beforeRender = { assertArrayEquals(intent, storage.bytes) }
        val published = owner.advance(retryCancellation = true)
        assertEquals(ManualOriginal24SavePhase.PUBLISHED, published.phase)
        assertEquals(uri, published.uri)
        assertEquals(2, backend.renders)
        assertEquals(1, backend.publisherCreations)
        assertEquals(2, storage.writes)
        assertArrayEquals(intent, storage.bytes)
        assertSame(request, owner.request)
        repeat(2) { assertEquals(published, owner.advance(retryCancellation = true)) }
        assertEquals(2, backend.renders)
        assertEquals(1, backend.publisherCreations)
    }

    @Test fun cancellationWithoutPositivePreJpegCleanupEvidenceIsTerminal() {
        for (ambiguity in listOf("unproved", "resources", "suppressed", "cause")) {
            val failure = if (ambiguity == "unproved") CancellationException("JPEG state unknown")
                else confirmedCancellation()
            if (ambiguity == "suppressed") failure.addSuppressed(IOException("output close unconfirmed"))
            if (ambiguity == "cause") failure.cause!!.addSuppressed(IOException("scratch cleanup unconfirmed"))
            val backend = Backend().also {
                it.renderFailure = failure
                if (ambiguity == "resources") it.beforeRender = { it.held = true }
            }
            val owner = ManualOriginal24SaveOwner(request, backend, Storage()) { true }
            val held = owner.advance()
            assertEquals(ambiguity, ManualOriginal24SavePhase.HOLD, held.phase)
            backend.renderFailure = null
            backend.beforeRender = {}
            owner.releaseResources()
            assertEquals(held, owner.advance(retryCancellation = true, retryGpuFailure = true))
            assertEquals(1, backend.renders)
            assertEquals(0, backend.publisherCreations)
        }
    }

    @Test fun cancellationRetryPermitDoesNotSurviveProcessRestart() {
        val storage = Storage()
        val backend = Backend().also { it.renderFailure = confirmedCancellation() }
        val owner = ManualOriginal24SaveOwner(request, backend, storage) { true }
        assertEquals(ManualOriginal24SavePhase.CANCELLED, owner.advance().phase)
        for (explicit in listOf(false, true)) {
            val restartedBackend = Backend()
            val restarted = ManualOriginal24SaveOwner(request, restartedBackend, storage) { true }
            assertEquals(ManualOriginal24SavePhase.HOLD, restarted.advance(retryCancellation = explicit).phase)
            assertEquals(0, restartedBackend.renders)
            assertEquals(0, restartedBackend.publisherCreations)
        }
        assertEquals(1, storage.writes)
    }

    @Test fun explicitCancellationRetryRejectsMissingCorruptOrChangedIntentPermanently() {
        for (changed in listOf<ByteArray?>(null, byteArrayOf(1, 2),
            ManualOriginal24RequestCodec.encode(request.copy(generation = 2)),
            ManualOriginal24RequestCodec.encode(request.copy(strength = .5)),
            ManualOriginal24RequestCodec.encode(source.copy(uri = "content://test/original/2").let {
                request.copy(captureId = ManualOriginal24Requests.identity(it), source = it) }))) {
            val backend = Backend().also { it.renderFailure = confirmedCancellation() }
            val storage = Storage()
            val owner = ManualOriginal24SaveOwner(request, backend, storage) { true }
            owner.advance()
            storage.bytes = changed
            backend.renderFailure = null
            val held = owner.advance(retryCancellation = true)
            assertEquals(ManualOriginal24SavePhase.HOLD, held.phase)
            assertEquals(ManualOriginal24SaveReason.GENERATION_STARTED, held.reason)
            storage.bytes = ManualOriginal24RequestCodec.encode(request)
            assertEquals(held, owner.advance(retryCancellation = true))
            assertEquals(1, backend.renders)
            assertEquals(1, storage.writes)
            assertEquals(0, backend.publisherCreations)
        }
    }

    @Test fun cancellationRetryIntentWriteOrReadbackFailureNeverStartsAnotherRender() {
        for (mode in listOf("before", "after", "readback", "retryReadback", "retryMismatch")) {
            val backend = Backend().also { it.renderFailure = confirmedCancellation() }
            val storage = Storage()
            val owner = ManualOriginal24SaveOwner(request, backend, storage) { true }
            owner.advance()
            backend.renderFailure = null
            storage.mode = mode
            val held = owner.advance(retryCancellation = true)
            assertEquals(ManualOriginal24SavePhase.HOLD, held.phase)
            storage.mode = "none"
            assertEquals(held, owner.advance(retryCancellation = true))
            assertEquals(1, backend.renders)
            assertEquals(0, backend.publisherCreations)
        }
    }

    @Test fun stoppedCancellationRetryDoesNotConsumeThePermitOrWriteIntent() {
        val backend = Backend().also { it.renderFailure = confirmedCancellation() }
        val storage = Storage()
        val owner = ManualOriginal24SaveOwner(request, backend, storage) { true }
        val cancelled = owner.advance()
        backend.renderFailure = null
        assertEquals(cancelled, owner.advance(retryCancellation = true) { true })
        assertEquals(1, backend.renders)
        assertEquals(1, storage.writes)
        assertEquals(ManualOriginal24SavePhase.PUBLISHED, owner.advance(retryCancellation = true).phase)
        assertEquals(2, backend.renders)
    }

    @Test fun cancellationAfterConfirmedIntentBeforeProducerRequiresExplicitRetry() {
        val backend = Backend()
        val storage = Storage()
        var stopped = false
        storage.afterReplace = { stopped = true }
        val owner = ManualOriginal24SaveOwner(request, backend, storage) { true }
        val cancelled = owner.advance { stopped }
        assertEquals(ManualOriginal24SavePhase.CANCELLED, cancelled.phase)
        assertEquals(0, backend.renders)
        assertEquals(1, storage.writes)
        assertArrayEquals(ManualOriginal24RequestCodec.encode(request), storage.bytes)
        stopped = false
        storage.afterReplace = {}
        assertEquals(cancelled, owner.advance())
        assertEquals(ManualOriginal24SavePhase.PUBLISHED, owner.advance(retryCancellation = true).phase)
        assertEquals(1, backend.renders)
    }

    @Test fun repeatedConfirmedCancellationRequiresANewExplicitRetryWithoutGpuFailureCount() {
        val backend = Backend().also { it.renderFailure = confirmedCancellation() }
        val owner = ManualOriginal24SaveOwner(request, backend, Storage()) { true }
        repeat(3) { index ->
            val cancelled = owner.advance(retryCancellation = index > 0)
            assertEquals(ManualOriginal24SavePhase.CANCELLED, cancelled.phase)
            assertNull(cancelled.gpuFailure)
            assertEquals(cancelled, owner.advance())
            assertEquals(index + 1, backend.renders)
            assertEquals(0, backend.publisherCreations)
        }
    }

    @Test fun cancellationAndGpuFailurePermitsDoNotAuthorizeEachOther() {
        val backend = Backend().also { it.renderFailure = gpuFailure() }
        val owner = ManualOriginal24SaveOwner(request, backend, Storage()) { true }
        val gpuFailed = owner.advance()
        assertEquals(gpuFailed, owner.advance(retryCancellation = true))
        backend.renderFailure = confirmedCancellation()
        val cancelled = owner.advance(retryGpuFailure = true)
        assertEquals(ManualOriginal24SavePhase.CANCELLED, cancelled.phase)
        assertEquals(gpuFailed.gpuFailure, cancelled.gpuFailure)
        assertEquals(cancelled, owner.advance(retryGpuFailure = true))
        backend.renderFailure = gpuFailure()
        val failedAgain = owner.advance(retryCancellation = true)
        assertEquals(ManualOriginal24SavePhase.GPU_FAILED, failedAgain.phase)
        assertEquals(2L, failedAgain.gpuFailure!!.count)
        assertEquals(failedAgain, owner.advance(retryCancellation = true))
        backend.renderFailure = null
        assertEquals(ManualOriginal24SavePhase.PUBLISHED, owner.advance(retryGpuFailure = true).phase)
        assertEquals(4, backend.renders)
    }

    @Test fun cancellationAfterPrivateProofCannotAuthorizeRerender() {
        for (boundary in listOf("publisher", "publication")) {
            val backend = Backend()
            if (boundary == "publisher") backend.publisherFailure = confirmedCancellation()
            else backend.publication.failure = confirmedCancellation()
            val owner = ManualOriginal24SaveOwner(request, backend, Storage()) { true }
            assertEquals(ManualOriginal24SavePhase.UNCONFIRMED, owner.advance().phase)
            backend.publisherFailure = null
            backend.publication.failure = null
            assertEquals(ManualOriginal24SavePhase.PUBLISHED, owner.advance(retryCancellation = true).phase)
            assertEquals(1, backend.renders)
        }
    }

    @Test fun cancelledOwnerWithRecoveredPublicationReconcilesWithoutRerender() {
        for (phase in listOf(JpegPublicationPhase.PUBLISHED, JpegPublicationPhase.UNKNOWN)) {
            val backend = Backend().also { it.renderFailure = confirmedCancellation() }
            val storage = Storage()
            val owner = ManualOriginal24SaveOwner(request, backend, storage) { true }
            owner.advance()
            backend.renderFailure = null
            backend.existing = record(phase)
            val recovered = owner.advance(retryCancellation = true)
            assertEquals(if (phase == JpegPublicationPhase.PUBLISHED) ManualOriginal24SavePhase.PUBLISHED
                else ManualOriginal24SavePhase.UNCONFIRMED, recovered.phase)
            assertEquals(1, backend.renders)
            assertEquals(1, storage.writes)
            backend.existing = record(JpegPublicationPhase.PUBLISHED)
            assertEquals(ManualOriginal24SavePhase.PUBLISHED, owner.advance().phase)
            assertEquals(1, backend.renders)
        }
    }

    @Test fun supersededCancellationCannotRegainRenderAuthority() {
        for (duringCancellation in listOf(false, true)) {
            var current = true
            val backend = Backend().also {
                it.renderFailure = confirmedCancellation()
                if (duringCancellation) it.beforeRender = { current = false }
            }
            val owner = ManualOriginal24SaveOwner(request, backend, Storage()) { current }
            val result = owner.advance()
            current = false
            val held = if (duringCancellation) result else owner.advance(retryCancellation = true)
            assertEquals(ManualOriginal24SavePhase.HOLD, held.phase)
            current = true
            backend.beforeRender = {}
            backend.renderFailure = null
            assertEquals(held, owner.advance(retryCancellation = true))
            assertEquals(1, backend.renders)
        }
    }

    @Test fun unknownReconciliationIoFailureRemainsRecheckableWithoutRerender() {
        val backend = Backend().also {
            it.existing = record(JpegPublicationPhase.UNKNOWN)
            it.reconciliationFailure = IOException("Synthetic query or receipt failure")
        }
        val owner = ManualOriginal24SaveOwner(request, backend, Storage()) { true }
        assertEquals(ManualOriginal24SavePhase.UNCONFIRMED, owner.advance().phase)
        assertEquals(0, backend.renders)
        backend.reconciliationFailure = null
        backend.reconciled = record(JpegPublicationPhase.PUBLISHING)
        assertEquals(ManualOriginal24SavePhase.PUBLISHED, owner.advance().phase)
        assertEquals(2, backend.reconciliationCalls)
        assertEquals(0, backend.renders)
    }

    @Test fun publicationReceiptDenialRemainsRecheckableButRevisionConflictHolds() {
        for (fault in listOf("denied", "read failed", "revision conflict")) {
            val wrongRevision = fault == "revision conflict"
            val bytes = Storage()
            val publishing = record(JpegPublicationPhase.PUBLISHING)
            bytes.bytes = JpegPublicationCodec.encode(publishing)
            val journal = JpegPublicationJournal(request.captureId, request.generation, bytes.checkingSaveAuthority())
            val backend = Backend().also { it.existing = publishing }
            var revision = if (wrongRevision) publishing.revision + 1L else publishing.revision
            backend.publication.afterAdvance = {
                journal.advance(revision, JpegPublicationPhase.PUBLISHING, JpegPublicationPhase.PUBLISHED)
            }
            val owner = ManualOriginal24SaveOwner(request, backend, Storage()) { true }
            var observations = 0
            val result = SaveAuthorityBoundary.observing({
                observations++
                if (fault == "read failed") throw IOException("Synthetic authority read failed")
                false
            }) { owner.advance(publicationOnly = true) }
            assertEquals(if (wrongRevision) ManualOriginal24SavePhase.HOLD
                else ManualOriginal24SavePhase.UNCONFIRMED, result.phase)
            assertEquals(if (wrongRevision) 0 else 1, observations)
            assertEquals(JpegPublicationPhase.PUBLISHING, journal.read()?.phase)
            assertEquals(0, bytes.writes)
            assertEquals(0, backend.renders)

            revision = publishing.revision
            val retry = SaveAuthorityBoundary.observing({ observations++; true }) { owner.advance(publicationOnly = true) }
            assertEquals(if (wrongRevision) ManualOriginal24SavePhase.HOLD
                else ManualOriginal24SavePhase.PUBLISHED, retry.phase)
            assertEquals(if (wrongRevision) JpegPublicationPhase.PUBLISHING else JpegPublicationPhase.PUBLISHED,
                journal.read()?.phase)
            assertEquals(if (wrongRevision) 0 else 1, bytes.writes)
            assertEquals(if (wrongRevision) 0 else 2, observations)
            assertEquals(0, backend.renders)
        }
    }

    private fun confirmedCancellation() = ConfirmedSaveCancellationException(CancellationException("Producer stopped"))

    private fun gpuFailure(reason: GpuSaveFailureReason = GpuSaveFailureReason.RENDER_FAILED,
        cleanupConfirmed: Boolean = true) = GpuSaveRenderException(reason, cleanupConfirmed, IOException("GPU producer failed"))

    private inner class Backend : ManualOriginal24SaveBackend {
        override fun pinDurableGpuEngine() = Unit
        var existing: JpegPublicationRecord? = null
        var faceStatus = FaceAnalysisStatus.VERIFIED_NONE
        override fun faceStatusForRender() = faceStatus
        var generated = render
        var renders = 0
        var publisherCreations = 0
        var publicationReads = 0
        var renderFailure: Exception? = null
        var publisherFailure: Exception? = null
        var releaseFailure: Exception? = null
        var reconciliationFailure: Exception? = null
        var reconciled: JpegPublicationRecord? = null
        var reconciliationCalls = 0
        var beforeRender: () -> Unit = {}
        var held = false
        override val hasUnreleasedResources get() = held
        val publication = Publication()
        override fun readPublication(): JpegPublicationRecord? { publicationReads++; return existing }
        override fun reconcilePublication(stop: () -> Boolean): JpegPublicationRecord? {
            reconciliationCalls++
            reconciliationFailure?.let { throw it }
            return reconciled ?: existing
        }
        override fun render(stop: () -> Boolean): ManualOriginal24Render {
            renders++; beforeRender(); renderFailure?.let { throw it }
            return generated
        }
        override fun publisher(render: ManualOriginal24Render): ManualOriginal24Publication {
            publisherCreations++
            publisherFailure?.let { throw it }
            return publication
        }
        override fun releaseResources() { releaseFailure?.let { throw it }; held = false }
    }
    private inner class Publication : ManualOriginal24Publication {
        var result: JpegPublicationRecord? = null
        var advances = 0
        var failure: Exception? = null
        var holdOnAdvance = false
        var afterAdvance: () -> Unit = {}
        var beforeResourceCheck: () -> Unit = {}
        private var held = false
        override val hasUnreleasedResources get(): Boolean {
            if (advances > 0) beforeResourceCheck()
            return held
        }
        override fun advance(stop: () -> Boolean): JpegPublicationRecord {
            advances++
            if (holdOnAdvance) { held = true; throw IOException("close unconfirmed") }
            failure?.let { throw it }
            afterAdvance()
            return result ?: record(JpegPublicationPhase.PUBLISHED)
        }
        override fun releaseResources() { held = false }
    }
    private class Storage : AtomicJournalStorage {
        var bytes: ByteArray? = null
        var writes = 0
        var mode = "none"
        var afterReplace: () -> Unit = {}
        override fun read(maxBytes: Int): ByteArray? {
            if ((mode == "readback" && writes > 0) || (mode == "retryReadback" && writes > 1))
                throw IOException("readback")
            if (mode == "retryMismatch" && writes > 1) return byteArrayOf(1, 2, 3)
            return bytes?.clone()
        }
        override fun replace(contents: ByteArray) {
            writes++
            if (mode == "before") throw IOException("before")
            bytes = contents.clone()
            if (mode == "after") throw IOException("after")
            afterReplace()
        }
    }
}
