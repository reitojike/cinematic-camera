package dev.cinematic.p0.rawcapture

import java.io.IOException
import java.nio.ByteBuffer
import java.security.MessageDigest
import org.junit.Assert.*
import org.junit.Test

class AutoDevelopJournalTest {
    private val fp = OriginalFingerprint(3, "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad")
    // The remaining interactive shape; automatic qualities are reserved and rejected on read.
    private fun request() = AutoDevelopRequest("capture", 1, SharedOriginalReference("content://test/original/1", fp, OriginalGrant.APP_OWNED),
        RenderRecipeSnapshot("stage-clear-bounded-jpeg-v1", "{\"fixed\":true}"), "stage-clear-bounded-jpeg-v1", 1024, 1024,
        AutoRenderQuality.MANUAL_BOUNDED_1024_PRELIMINARY, RenderedFaceState.NOT_RUN, RenderedExposureState.UNKNOWN, AutoInputProfile.UNKNOWN)

    @Test fun everyPhaseCommitFailurePreservesItsExactKnownOrUnknownDurableState() {
        for (phase in AutoJobPhase.entries) for (mode in listOf("before", "after", "readback")) {
            val storage = FaultStorage()
            val journal = AutoDevelopJournal("capture", 1, storage) { "a".repeat(32) }
            fun prepare() = journal.prepare(request())
            if (phase != AutoJobPhase.QUEUED) prepare()
            if (phase in setOf(AutoJobPhase.RETRYABLE, AutoJobPhase.RENDERED, AutoJobPhase.PUBLISHING, AutoJobPhase.PUBLISHED)) journal.start(0)
            if (phase in setOf(AutoJobPhase.PUBLISHING, AutoJobPhase.PUBLISHED)) journal.rendered(1, fp, observation())
            if (phase == AutoJobPhase.PUBLISHED) journal.publishing(2)
            val previous = journal.read()
            storage.phase = phase; storage.mode = mode
            assertThrows(IOException::class.java) {
                when (phase) {
                    AutoJobPhase.QUEUED -> prepare()
                    AutoJobPhase.RENDERING -> journal.start(0)
                    AutoJobPhase.RETRYABLE -> journal.retryable(1, AutoJobReason.INTERRUPTED)
                    AutoJobPhase.RENDERED -> journal.rendered(1, fp, observation())
                    AutoJobPhase.PUBLISHING -> journal.publishing(2)
                    AutoJobPhase.PUBLISHED -> journal.published(3)
                    AutoJobPhase.HELD -> journal.hold(0, AutoJobReason.UNSUPPORTED)
                }
            }
            storage.mode = "none"; storage.failRead = false
            val observed = AutoDevelopJournal("capture", 1, storage).read()
            if (mode == "before") assertEquals(previous, observed) else assertEquals(phase, observed!!.phase)
            if (observed?.phase == AutoJobPhase.RENDERING) {
                assertEquals(AutoJobPhase.RETRYABLE, journal.recoverAfterProcessDeath()!!.phase)
                assertNull(journal.read()!!.outputFingerprint)
            }
            if (observed?.phase in setOf(AutoJobPhase.RENDERED, AutoJobPhase.PUBLISHING, AutoJobPhase.PUBLISHED)) {
                assertEquals(observed, journal.recoverAfterProcessDeath())
                assertEquals(fp, journal.read()!!.outputFingerprint)
            }
        }
    }

    @Test fun checksummedFutureSchemaAndCorruptionAreNeverReinitialized() {
        val storage = FaultStorage()
        val journal = AutoDevelopJournal("capture", 1, storage)
        journal.prepare(request())
        val original = storage.bytes!!.clone()
        val payload = original.copyOfRange(0, original.size - 32)
        ByteBuffer.wrap(payload).putInt(4, 4)
        storage.bytes = payload + MessageDigest.getInstance("SHA-256").digest(payload)
        val unknown = storage.bytes!!.clone()
        assertThrows(IOException::class.java) { journal.read() }
        assertThrows(IOException::class.java) { journal.prepare(request()) }
        assertArrayEquals(unknown, storage.bytes)
        storage.bytes = original
        storage.bytes!![12] = (storage.bytes!![12].toInt() xor 1).toByte()
        val corrupt = storage.bytes!!.clone()
        assertThrows(IOException::class.java) { journal.prepare(request()) }
        assertArrayEquals(corrupt, storage.bytes)
    }

    @Test fun publishedAndHeldOperationsCannotResetOrAcquireAnotherRenderAttempt() {
        val storage = FaultStorage()
        val journal = AutoDevelopJournal("capture", 1, storage)
        journal.prepare(request())
        journal.start(0); journal.rendered(1, fp, observation()); journal.publishing(2); journal.published(3)
        assertThrows(CaptureJournalConflict::class.java) { journal.retry(4) }
        assertThrows(CaptureJournalConflict::class.java) { journal.start(4) }
        assertThrows(CaptureJournalConflict::class.java) { journal.hold(4, AutoJobReason.RENDER_FAILED) }
        assertEquals(AutoJobPhase.PUBLISHED, journal.read()!!.phase)
    }
    @Test fun versionOneAndThreeOfTheRemovedAutomaticPathAreRejectedWithoutRewriting() {
        val encoded = AutoDevelopCodec.encode(AutoDevelopRecord(request()))
        for (version in listOf(1, 3)) {
            val payload = encoded.copyOfRange(0, encoded.size - 32)
            ByteBuffer.wrap(payload).putInt(4, version)
            val storage = FaultStorage().apply { bytes = payload + MessageDigest.getInstance("SHA-256").digest(payload) }
            val before = storage.bytes!!.clone()
            val failure = assertThrows(IOException::class.java) { AutoDevelopJournal("capture", 1, storage).read() }
            assertEquals("Unknown auto-develop schema", failure.message)
            assertThrows(IOException::class.java) { AutoDevelopJournal("capture", 1, storage).prepare(request()) }
            assertArrayEquals(before, storage.bytes)
        }
    }

    @Test fun reservedAutomaticQualitiesAreRejectedOnRead() {
        for (quality in AutoRenderQuality.entries.filter { it.reserved }) {
            val encoded = AutoDevelopCodec.encode(AutoDevelopRecord(request().copy(quality = quality)))
            val failure = assertThrows(IOException::class.java) { AutoDevelopCodec.decode(encoded) }
            assertEquals("Reserved auto-develop quality", failure.message)
        }
        assertEquals(setOf(AutoRenderQuality.FINAL_ORIGINAL, AutoRenderQuality.PREVIEW, AutoRenderQuality.FINAL_ORIGINAL_STRICT),
            AutoRenderQuality.entries.filter { it.reserved }.toSet())
        // Ordinals are persisted: the remaining interactive values keep their positions.
        assertEquals(2, AutoRenderQuality.MANUAL_BOUNDED_1024_PRELIMINARY.ordinal)
        assertEquals(3, AutoRenderQuality.PRIVATE_TRIAL_1024.ordinal)
    }

    @Test fun observedOutputSurvivesRestartAndIsUsedInsteadOfRequestedDefaults() {
        val storage = FaultStorage()
        val journal = AutoDevelopJournal("capture", 1, storage)
        journal.prepare(request()); journal.start(0); journal.rendered(1, fp, observation())
        val record = AutoDevelopJournal("capture", 1, storage).read()!!
        assertEquals(observation().output, record.completed().request.output)
        assertEquals(observation().face, record.completed().face)
        assertEquals(AutoJobPhase.PUBLISHING, journal.publishing(record.revision).phase)
    }

    private fun observation() = AutoRenderReceipt(request(), JpegOutputDescription(16, 12, 1, "sRGB", fp.bytes),
        RenderedFaceState.VERIFIED_NONE, RenderedExposureState.SUPPORTED)
    private class FaultStorage : AtomicJournalStorage {
        var bytes: ByteArray? = null
        var phase: AutoJobPhase? = null
        var mode = "none"
        var failRead = false
        override fun read(maxBytes: Int): ByteArray? { if (failRead) throw IOException("readback fault"); return bytes?.clone() }
        override fun replace(contents: ByteArray) {
            val record = AutoDevelopCodec.decode(contents)
            if (phase == record.phase && mode == "before") throw IOException("before commit")
            bytes = contents.clone()
            if (phase == record.phase) {
                if (mode == "after") throw IOException("after commit")
                if (mode == "readback") failRead = true
            }
        }
    }
}
