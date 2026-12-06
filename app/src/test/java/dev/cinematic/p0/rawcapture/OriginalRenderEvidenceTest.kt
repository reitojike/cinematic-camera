package dev.cinematic.p0.rawcapture

import java.io.IOException
import java.nio.ByteBuffer
import org.junit.Assert.*
import org.junit.Test

/** The retained COMPLETE_ORIGINAL publication record and its evidence matching. No automatic producer remains. */
class OriginalRenderEvidenceTest {
    private val fp = OriginalFingerprint(3, "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad")
    private val attempt = "a".repeat(32)
    private val renderer = "synthetic-renderer-v1"
    private val recipe = RenderRecipeSnapshot("synthetic-original-v1", "fixed")
    // Geometry/protocol metadata only; these tests do not decode or render a 24MP image.
    private fun request(output: JpegOutputDescription = JpegOutputDescription(6000, 4000, 1, "sRGB", fp.bytes)) =
        RenderedJpegRequest("capture", 1, SharedOriginalReference("content://test/original/1", fp, OriginalGrant.APP_OWNED), recipe, output)
    private fun completion() = syntheticOriginalCompletion(request(), renderer, attempt, fp)
    private val contract = RendererPublicationContract(renderer, recipe.schema, syntheticOriginalDeclaration)
    private fun matches(observation: OriginalRenderObservation, request: RenderedJpegRequest = request(),
        face: RenderedFaceState = RenderedFaceState.VERIFIED_NONE, exposure: RenderedExposureState = RenderedExposureState.SUPPORTED) =
        observation.matches(syntheticOriginalDeclaration, request, renderer, face, exposure)

    @Test fun inspectedCompletionKeepsAllEvidenceThroughEveryPublicationPhase() {
        val completion = completion()
        assertEquals(RenderedResultKind.COMPLETE_ORIGINAL, completion.kind)
        assertEquals(fp, completion.original!!.outputFingerprint)
        completion.requirePublishable(setOf(contract))
        val target = JpegPublicationTarget("capture", 1, "b".repeat(32))
        for (phase in JpegPublicationPhase.entries) {
            val uri = if (phase in setOf(JpegPublicationPhase.PREPARED, JpegPublicationPhase.INSERTING)) null
                else "content://media/external_primary/images/media/10"
            val published = JpegPublicationRecord(target, completion, fp, 4, phase, uri)
            val bytes = JpegPublicationCodec.encode(published)
            assertEquals(2, ByteBuffer.wrap(bytes).getInt(4))
            assertEquals(published, JpegPublicationCodec.decode(bytes))
        }
    }

    @Test fun everyBindingPolicyAndObservedStateMustMatchRatherThanBeingFilledFromTheRequest() {
        val original = completion().original!!.observation
        val binding = original.binding
        assertTrue(matches(original))
        val changed = listOf(
            original.copy(binding = binding.copy(captureId = "other")),
            original.copy(binding = binding.copy(generation = 2)),
            original.copy(binding = binding.copy(sourceFingerprint = fp.copy(sha256 = "0".repeat(64)))),
            original.copy(binding = binding.copy(recipeSha256 = "0".repeat(64))),
            original.copy(binding = binding.copy(rendererContract = "other")),
            original.copy(inputPolicy = original.inputPolicy.copy(revision = 2)),
            original.copy(geometryPolicy = original.geometryPolicy.copy(revision = 2)),
            original.copy(faceDetector = original.faceDetector.copy(revision = 2)),
            original.copy(meteringPolicy = original.meteringPolicy.copy(revision = 2)),
            original.copy(profileState = AutoInputProfile.UNKNOWN),
            original.copy(appliedEv = 4.01),
            original.copy(geometry = original.geometry.copy(fullCoverage = false)),
        )
        changed.forEach { assertFalse(matches(it)) }
        assertFalse(matches(original, face = RenderedFaceState.NOT_RUN))
        assertFalse(matches(original, exposure = RenderedExposureState.DIAGNOSTIC))
        assertThrows(IllegalArgumentException::class.java) { original.copy(appliedEv = Double.NaN) }
        assertThrows(IllegalArgumentException::class.java) { RenderPolicyVersion("", 1) }
        assertThrows(IllegalArgumentException::class.java) { RenderPolicyVersion("profile", 0) }
    }

    @Test fun originalSizedJpegCannotHideAScaledInputAndPhysicalOrientationMustAgree() {
        val observation = completion().original!!.observation
        assertFalse(matches(observation.copy(geometry = observation.geometry.copy(sampledWidth = 1024, sampledHeight = 683))))
        val rotatedRequest = request(JpegOutputDescription(4000, 6000, 1, "sRGB", fp.bytes))
        val rotated = observation.copy(geometry = OriginalRasterGeometry(6000, 4000, 6, 4000, 6000, true))
        assertTrue(matches(rotated, rotatedRequest))
        assertFalse(matches(rotated))
    }

    @Test fun independentlyInspectedFingerprintCannotBeSubstituted() {
        val completion = completion()
        assertThrows(IOException::class.java) { completion.requireFingerprint(fp.copy(sha256 = "0".repeat(64))) }
        val storage = MemoryStorage()
        val journal = JpegPublicationJournal("capture", 1, storage)
        assertThrows(IOException::class.java) { journal.prepare(completion, fp.copy(sha256 = "0".repeat(64))) }
        assertNull(storage.bytes)
    }

    @Test fun strictPublicationCannotBeDowngradedToTheLegacyContractOrAnAbsentProof() {
        val completion = completion()
        val registered = setOf(contract)
        assertThrows(IOException::class.java) { completion.copy(original = null).requirePublishable(registered) }
        assertThrows(IOException::class.java) { completion.copy(kind = RenderedResultKind.COMPLETE_STAGE_CLEAR, original = null).requirePublishable(registered) }
        assertThrows(IOException::class.java) {
            completion.requirePublishable(setOf(RendererPublicationContract(completion.rendererContract, completion.request.recipe.schema)))
        }
        val missing = completion.copy(original = null)
        for (phase in listOf(JpegPublicationPhase.PUBLISHING, JpegPublicationPhase.PUBLISHED)) {
            val record = JpegPublicationRecord(JpegPublicationTarget("capture", 1, "b".repeat(32)), missing, fp, 5, phase,
                "content://media/external_primary/images/media/10")
            val restored = JpegPublicationCodec.decode(JpegPublicationCodec.encode(record))
            assertEquals(record, restored)
            assertEquals(record.uri, restored.uri)
            assertThrows(IOException::class.java) { restored.render.requirePublishable(registered) }
        }
    }

    @Test fun recipeBindingIsLengthDelimitedAndIncludesTheRecipeSchema() {
        assertNotEquals(OriginalAttemptBinding.recipeHash(RenderRecipeSnapshot("a", "bc")),
            OriginalAttemptBinding.recipeHash(RenderRecipeSnapshot("ab", "c")))
    }

    @Test fun aggregateLimitRejectsEvidenceWithoutTruncatingOrWritingAnyJournal() {
        val completion = longCompletion(1024)
        val storage = MemoryStorage()
        val journal = JpegPublicationJournal(completion.request.captureId, 1, storage)
        assertThrows(JpegPublicationTooLarge::class.java) { journal.prepare(completion, fp) }
        assertNull(storage.bytes)
    }

    @Test fun publicationReservesTheFutureRowUriBeforeAnyDurableInsertIntent() {
        val prepared = (1..1024).asSequence().map { length ->
            val completion = longCompletion(length)
            JpegPublicationRecord(JpegPublicationTarget(completion.request.captureId, 1, "b".repeat(32)), completion, fp)
        }.first { record ->
            try { JpegPublicationCodec.encode(record).size in (JpegPublicationCodec.MAX_BYTES - 64)..JpegPublicationCodec.MAX_BYTES }
            catch (_: JpegPublicationTooLarge) { false }
        }
        val storage = MemoryStorage()
        val journal = JpegPublicationJournal(prepared.target.captureId, 1, storage)
        assertThrows(JpegPublicationTooLarge::class.java) { journal.prepare(prepared.render, fp) }
        assertNull(storage.bytes)
    }

    private fun longCompletion(length: Int): CompletedRender {
        val id = RenderPolicyVersion("p".repeat(64), 1)
        val request = RenderedJpegRequest("c".repeat(64), 1,
            request().source.copy(uri = "content://test/" + "x".repeat(1024 - "content://test/".length)),
            RenderRecipeSnapshot("s".repeat(64), "\u0000".repeat(length)), request().output)
        return syntheticOriginalCompletion(request, "r".repeat(64), attempt, fp, OriginalRenderDeclaration(id, id, id, id, -4.0, 4.0))
    }
    private class MemoryStorage : AtomicJournalStorage {
        var bytes: ByteArray? = null
        override fun read(maxBytes: Int) = bytes?.clone()
        override fun replace(contents: ByteArray) { bytes = contents.clone() }
    }
}
