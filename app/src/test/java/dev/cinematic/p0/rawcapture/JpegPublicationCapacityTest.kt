package dev.cinematic.p0.rawcapture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

/** Encoded-size limits of the shared JPEG publication journal. */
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

    @Test fun v4ManualPublicationFitsWithMaximumSourceAndRowUris() {
        val prefix = "content://test/"
        val remaining = 1024 - prefix.length
        // Supplementary characters use six bytes in modified UTF-8, versus four in UTF-8.
        val source = SharedOriginalReference(
            prefix + "😀".repeat(remaining / 4) + "x".repeat(remaining % 4),
            fp, OriginalGrant.USER_SELECTED,
        )
        val captureId = ManualOriginal24Requests.identity(source)
        val request = RenderedJpegRequest(
            captureId, Long.MAX_VALUE, source, ManualOriginal24Render.recipe(Double.MIN_VALUE),
            JpegOutputDescription(8192, 2929, 1, "sRGB", fp.bytes),
        )
        val render = manualOriginal24RenderFixture(
            request, OriginalRasterGeometry(8192, 2929, 1, 8192, 2929, true), fp, Double.MIN_VALUE,
        )
        val target = JpegPublicationTarget(captureId, Long.MAX_VALUE, "b".repeat(32))
        val prepared = JpegPublicationRecord(target, render, fp)
        JpegPublicationCodec.requireRowCapacity(prepared)
        val published = prepared.copy(
            phase = JpegPublicationPhase.PUBLISHED,
            uri = "content://media/external_primary/images/media/" + Long.MAX_VALUE,
        )
        val bytes = JpegPublicationCodec.encode(published)
        assertEquals(4, java.nio.ByteBuffer.wrap(bytes).getInt(4))
        assertTrue(bytes.size <= JpegPublicationCodec.MAX_BYTES)
        assertEquals(published, JpegPublicationCodec.decode(bytes))
    }

    private class MemoryStorage : AtomicJournalStorage {
        var bytes: ByteArray? = null
        override fun read(maxBytes: Int) = bytes?.clone()
        override fun replace(contents: ByteArray) { bytes = contents.clone() }
    }
}
