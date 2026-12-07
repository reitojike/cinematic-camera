package dev.cinematic.p0.rawcapture

import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

/** Encoded-size limits of the shared JPEG publication journal, exercised with the widest v1 record. */
class JpegPublicationCapacityTest {
    private val fp = OriginalFingerprint(3, "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad")

    // Java's modified UTF-8 writes a NUL in two bytes; the recipe payload bound counts UTF-8 bytes.
    private fun wide(nulCount: Int): CompletedRender {
        val prefix = "content://test/"
        val request = RenderedJpegRequest("c".repeat(64), 1,
            SharedOriginalReference(prefix + "😀".repeat((1024 - prefix.length) / 4), fp, OriginalGrant.APP_OWNED),
            RenderRecipeSnapshot("s".repeat(64), "\u0000".repeat(nulCount).ifEmpty { "x" }),
            JpegOutputDescription(2, 2, 1, "sRGB", fp.bytes))
        return CompletedRender(request, "r".repeat(64), RenderedResultKind.COMPLETE_STAGE_CLEAR,
            RenderedFaceState.VERIFIED_NONE, RenderedExposureState.SUPPORTED)
    }

    @Test fun publicationReservesTheFutureRowUriBeforeAnyDurableInsertIntent() {
        // A prepared record that still fits, but would not once the row URI is recorded.
        val prepared = (0..1024).asSequence().map { count ->
            JpegPublicationRecord(JpegPublicationTarget("c".repeat(64), 1, "b".repeat(32)), wide(count), fp)
        }.first { record ->
            JpegPublicationCodec.encode(record).size in (JpegPublicationCodec.MAX_BYTES - 64)..JpegPublicationCodec.MAX_BYTES
        }
        val storage = MemoryStorage()
        val journal = JpegPublicationJournal(prepared.target.captureId, 1, storage)
        assertThrows(JpegPublicationTooLarge::class.java) { journal.prepare(prepared.render, fp) }
        assertNull(storage.bytes)
    }

    @Test fun oversizedRowRecordIsRejectedWithoutTruncatingOrWritingAnyJournal() {
        val record = JpegPublicationRecord(JpegPublicationTarget("c".repeat(64), 1, "b".repeat(32)), wide(1024), fp,
            phase = JpegPublicationPhase.ROW_RECORDED, uri = "content://media/external_primary/images/media/" + Long.MAX_VALUE)
        assertThrows(JpegPublicationTooLarge::class.java) { JpegPublicationCodec.encode(record) }
        val storage = MemoryStorage()
        assertThrows(JpegPublicationTooLarge::class.java) { JpegPublicationJournal("c".repeat(64), 1, storage).prepare(wide(1024), fp) }
        assertNull(storage.bytes)
    }

    private class MemoryStorage : AtomicJournalStorage {
        var bytes: ByteArray? = null
        override fun read(maxBytes: Int) = bytes?.clone()
        override fun replace(contents: ByteArray) { bytes = contents.clone() }
    }
}
