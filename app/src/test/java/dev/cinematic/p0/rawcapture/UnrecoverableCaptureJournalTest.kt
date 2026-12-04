package dev.cinematic.p0.rawcapture

import java.io.IOException
import java.security.MessageDigest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class UnrecoverableCaptureJournalTest {
    private val id = "broken-capture-1"

    @Test fun roundTripPreservesAllFieldsAndRecordIsIdempotent() {
        val storage = MemoryStorage()
        val journal = UnrecoverableCaptureJournal(id, storage)
        assertNull(journal.read())

        val first = UnrecoverableCaptureRecord(
            captureId = id,
            reason = UnrecoverableCaptureReason.RECEIPT_SIDECAR_ONLY,
            source = UnrecoverableCaptureSource.RECOVERY,
            side = UnrecoverableCaptureSide.JOURNAL,
            failureType = "FileNotFoundException",
            retryCount = 0,
        )
        assertEquals(first, journal.record(first))
        assertEquals(1, storage.writes)
        assertEquals(first, UnrecoverableCaptureJournal(id, storage).read())

        val second = first.copy(reason = UnrecoverableCaptureReason.RETRY_CAP_EXCEEDED, retryCount = 5)
        assertEquals(first, journal.record(second))
        assertEquals(1, storage.writes)
    }

    @Test fun everyReasonSourceAndSideRoundTripsCleanly() {
        for (reason in UnrecoverableCaptureReason.entries) {
            for (source in UnrecoverableCaptureSource.entries) {
                for (side in UnrecoverableCaptureSide.entries) {
                    val record = UnrecoverableCaptureRecord(id, reason, source, side, "IOException", 3)
                    assertEquals(record, UnrecoverableCaptureCodec.decode(UnrecoverableCaptureCodec.encode(record)))
                }
            }
        }
    }

    @Test fun corruptChecksumWrongMagicVersionTrailingBytesAndWrongOwnerAreRejected() {
        val storage = MemoryStorage()
        val record = UnrecoverableCaptureRecord(
            captureId = id,
            reason = UnrecoverableCaptureReason.CORRUPT_RECEIPT,
            source = UnrecoverableCaptureSource.RECOVERY,
            side = UnrecoverableCaptureSide.JOURNAL,
            failureType = "IOException",
            retryCount = 0,
        )
        val encoded = UnrecoverableCaptureCodec.encode(record)
        val payload = encoded.dropLast(32).toByteArray()

        val badChecksum = encoded.copyOf().also { it[10] = (it[10].toInt() xor 1).toByte() }
        val badMagic = withDigest(payload.copyOf().also { it[0] = 0 })
        val badVersion = withDigest(payload.copyOf().also { it[7] = 2 })
        val trailing = withDigest(payload + byteArrayOf(0))

        for (bad in listOf(badChecksum, badMagic, badVersion, trailing, byteArrayOf(1, 2), ByteArray(4097))) {
            storage.contents = bad
            assertThrows(IOException::class.java) { UnrecoverableCaptureJournal(id, storage).read() }
            assertArrayEquals(bad, storage.contents)
        }

        storage.contents = encoded
        assertThrows(IOException::class.java) { UnrecoverableCaptureJournal("other-capture", storage).read() }
    }

    @Test fun unconfirmedWriteThrowsWithoutMaskingFailure() {
        val storage = MemoryStorage().apply { dropWrite = true }
        val journal = UnrecoverableCaptureJournal(id, storage)
        val record = UnrecoverableCaptureRecord(
            captureId = id,
            reason = UnrecoverableCaptureReason.MISSING_RECEIPT,
            source = UnrecoverableCaptureSource.CAPTURE,
            side = UnrecoverableCaptureSide.JOURNAL,
            failureType = "UnrecoverableCaptureException",
            retryCount = 0,
        )
        assertThrows(IOException::class.java) { journal.record(record) }
    }

    @Test fun sanitizeFailureTypeRejectsInvalidCharacters() {
        val anonymous = object : IOException("synthetic") {}
        assertEquals("Exception", UnrecoverableCaptureRecord.sanitizeFailureType(anonymous))
        assertEquals("IOException", UnrecoverableCaptureRecord.sanitizeFailureType(IOException("synthetic")))
    }

    private fun withDigest(payload: ByteArray): ByteArray =
        payload + MessageDigest.getInstance("SHA-256").digest(payload)

    private class MemoryStorage : AtomicJournalStorage {
        var contents: ByteArray? = null
        var writes = 0
        var dropWrite = false
        override fun read(maxBytes: Int): ByteArray? = contents?.copyOf()
        override fun replace(contents: ByteArray) {
            writes++
            if (dropWrite) return
            this.contents = contents.copyOf()
        }
    }
}
