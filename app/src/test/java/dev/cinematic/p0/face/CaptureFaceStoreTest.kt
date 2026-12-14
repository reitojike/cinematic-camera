package dev.cinematic.p0.face

import dev.cinematic.p0.AeRectangle
import dev.cinematic.p0.DetectedFace
import dev.cinematic.p0.rawcapture.AtomicJournalStorage
import dev.cinematic.p0.rawcapture.JournalEnvelope
import dev.cinematic.p0.rawcapture.OriginalFingerprint
import dev.cinematic.p0.rawcapture.requireCaptureId
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.nio.ByteBuffer

class CaptureFaceStoreTest {
    private val original = OriginalFingerprint(12_345_678L, "a".repeat(64))
    private val other = OriginalFingerprint(12_345_678L, "b".repeat(64))

    private val still = CaptureFaceRecord(
        original, CaptureFaceSource.STILL_CAPTURE,
        listOf(DetectedFace(AeRectangle(100, 200, 300, 400), 7), DetectedFace(AeRectangle(-5, 10, 50, 90))),
        basis = AeRectangle(0, 0, 4032, 3024), crop = AeRectangle(8, 6, 4024, 3018), distortionMode = 1,
        captureTimestampNs = 987_654_321_000L, facesTimestampNs = 987_654_321_000L,
    )
    private val fallback = CaptureFaceRecord(
        original, CaptureFaceSource.PREVIEW_FALLBACK, listOf(DetectedFace(AeRectangle(1, 2, 3, 4))),
        basis = null, crop = null, distortionMode = null, captureTimestampNs = 5L, facesTimestampNs = null,
    )

    private class MemoryStorage : AtomicJournalStorage {
        var bytes: ByteArray? = null
        var corruptReadback = false
        override fun read(maxBytes: Int): ByteArray? =
            bytes?.copyOf()?.also { if (corruptReadback) it[it.size - 1] = (it[it.size - 1].toInt() xor 1).toByte() }
        override fun replace(contents: ByteArray) { bytes = contents.copyOf() }
    }

    @Test fun roundTripsStillAndFallbackRecords() {
        assertEquals(still, CaptureFaceCodec.decode(CaptureFaceCodec.encode(still)))
        assertEquals(fallback, CaptureFaceCodec.decode(CaptureFaceCodec.encode(fallback)))
    }

    @Test fun maximumFaceCountFitsTheJournalCapacity() {
        val faces = List(CaptureFaceRecord.MAX_FACES) { DetectedFace(AeRectangle(it, it, it + 10, it + 10), it) }
        val record = still.copy(faces = faces)
        val encoded = CaptureFaceCodec.encode(record)
        assertTrue(encoded.size <= CaptureFaceCodec.MAX_BYTES)
        assertEquals(record, CaptureFaceCodec.decode(encoded))
    }

    @Test fun rejectsEveryFlippedByte() {
        val encoded = CaptureFaceCodec.encode(still)
        for (index in encoded.indices) {
            val damaged = encoded.copyOf().also { it[index] = (it[index].toInt() xor 0x40).toByte() }
            assertThrows(IOException::class.java) { CaptureFaceCodec.decode(damaged) }
        }
        assertThrows(IOException::class.java) { CaptureFaceCodec.decode(encoded.copyOf(encoded.size - 1)) }
        assertThrows(IOException::class.java) { CaptureFaceCodec.decode(ByteArray(0)) }
    }

    @Test fun rejectsOtherVersionsAndSchemasEvenWithAValidDigest() {
        val payload = CaptureFaceCodec.encode(still).let { it.copyOf(it.size - 32) }
        fun resealed(magic: Int, version: Int): ByteArray {
            val copy = payload.copyOf()
            ByteBuffer.wrap(copy).putInt(0, magic).putInt(4, version)
            return JournalEnvelope.seal(copy)
        }
        val magic = ByteBuffer.wrap(payload).getInt(0)
        assertEquals(still, CaptureFaceCodec.decode(resealed(magic, 1)))
        assertThrows(IOException::class.java) { CaptureFaceCodec.decode(resealed(magic, 2)) }
        assertThrows(IOException::class.java) { CaptureFaceCodec.decode(resealed(magic, 0)) }
        assertThrows(IOException::class.java) { CaptureFaceCodec.decode(resealed(0x43434641, 1)) } // face-analysis magic
        assertThrows(IOException::class.java) { CaptureFaceCodec.decode(JournalEnvelope.seal(payload + byteArrayOf(0))) }
    }

    @Test fun recordInvariantsAreEnforced() {
        assertThrows(IllegalArgumentException::class.java) { still.copy(faces = emptyList()) }
        assertThrows(IllegalArgumentException::class.java) {
            still.copy(faces = List(CaptureFaceRecord.MAX_FACES + 1) { DetectedFace(AeRectangle(0, 0, 1, 1)) })
        }
        assertThrows(IllegalArgumentException::class.java) { still.copy(facesTimestampNs = 1L) }
        assertThrows(IllegalArgumentException::class.java) { still.copy(captureTimestampNs = -1L, facesTimestampNs = -1L) }
    }

    @Test fun storeSavesReadsAndKeysByFingerprint() {
        val storage = MemoryStorage()
        val store = CaptureFaceStore(original, storage)
        assertNull(store.read())
        store.save(still)
        assertEquals(still, store.read())
        store.save(fallback)
        assertEquals(fallback, store.read())
        assertThrows(IllegalArgumentException::class.java) { CaptureFaceStore(other, storage).save(still) }
        assertThrows(IOException::class.java) { CaptureFaceStore(other, storage).read() }
    }

    @Test fun storeRejectsUnconfirmedCommit() {
        val storage = MemoryStorage().apply { corruptReadback = true }
        assertThrows(IOException::class.java) { CaptureFaceStore(original, storage).save(still) }
    }

    @Test fun idIsAValidJournalDirectoryDerivedFromTheDigest() {
        val id = CaptureFaceStore.id(original)
        requireCaptureId(id)
        assertEquals(id, CaptureFaceStore.id(original.copy()))
        assertNotEquals(id, CaptureFaceStore.id(other))
    }
}
