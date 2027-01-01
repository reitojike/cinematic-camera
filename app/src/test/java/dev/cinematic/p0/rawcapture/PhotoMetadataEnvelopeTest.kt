package dev.cinematic.p0.rawcapture

import dev.cinematic.p0.face.FaceAnalysisBindingKey
import dev.cinematic.p0.face.FaceAnalysisCodec
import dev.cinematic.p0.face.FaceAnalysisResult
import dev.cinematic.p0.face.FaceAnalysisStatus
import dev.cinematic.p0.face.FaceAnalysisStore
import dev.cinematic.p0.face.NormalizedFaceBox
import dev.cinematic.p0.jpegrender.original.Original24PreflightGeometry
import dev.cinematic.p0.photoedit.PhotoEditRecipeCodec
import dev.cinematic.p0.photoedit.PhotoEditRecipeStore
import dev.cinematic.p0.photoedit.PhotoEditValues
import java.io.IOException
import java.security.MessageDigest
import org.junit.Assert.*
import org.junit.Test

/** Independent synthetic fixtures of both pre-migration v1 wire formats. */
class PhotoMetadataEnvelopeTest {
    private val source = SharedOriginalReference("content://synthetic.test/images/1",
        OriginalFingerprint(12, "a".repeat(64)), OriginalGrant.USER_SELECTED)
    private val edits = PhotoEditValues(.5, 20.0, -.5)
    private val key = FaceAnalysisBindingKey(
        source.fingerprint,
        Original24PreflightGeometry(6000, 4000, 6000, 4000, 1, 6000, 4000, 0, 0),
        rasterScope = "test-raster",
        detectorInputVersion = "fixture-input-v1",
        detectorId = "fixture-detector-v1",
        acceptancePolicyVersion = "fixture-policy-v1",
    )
    private val face = FaceAnalysisResult(
        FaceAnalysisStatus.VERIFIED_FACES, key, listOf(NormalizedFaceBox(.125f, .25f, .5f, .75f)),
        rawDetectedCount = 2, rejectedCount = 1,
    )

    private class MemoryStorage(initial: ByteArray) : AtomicJournalStorage {
        var bytes = initial.copyOf()
        var writes = 0
        override fun read(maxBytes: Int): ByteArray {
            if (bytes.size > maxBytes) throw IOException("Too large")
            return bytes.copyOf()
        }
        override fun replace(contents: ByteArray) {
            writes++
            bytes = contents.copyOf()
        }
    }

    // Human-readable hex of the frozen v1 records, including only CCFA's old digest.
    // Pin the original binary fixtures' SHA-256 so replacing the representation cannot change the bytes.
    private fun fixture(name: String): ByteArray {
        val hex = requireNotNull(javaClass.getResourceAsStream("/journal-golden/$name-v1.hex"))
            .bufferedReader(Charsets.US_ASCII).use { it.readText() }
            .filterNot { it.isWhitespace() }
        check(hex.length % 2 == 0 && hex.all { it in '0'..'9' || it in 'a'..'f' })
        val bytes = hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val expectedSha256 = when (name) {
            "edit-recipe" -> "8de147f2a3153500fb46dadf01db24342dccb8093939261261f489250b9908f3"
            "face-analysis" -> "e81dc2e689e1c4cfc01fcd2643eeb4f1bd67e3471befcb97904ccd0318c4a4bc"
            else -> error("Unknown fixture")
        }
        assertEquals(expectedSha256, MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) })
        return bytes
    }

    // The expectation does not use JournalEnvelope or the codecs under test.
    private fun seal(payload: ByteArray) = payload + MessageDigest.getInstance("SHA-256").digest(payload)
    private fun payload(bytes: ByteArray) = bytes.copyOf(bytes.size - 32)
    private fun v2(v1Payload: ByteArray) = seal(v1Payload.copyOf().also { it[7] = 2 })

    @Test fun legacyEditReadIsNonMutatingAndNextSaveWritesChecksummedV2() {
        val v1 = fixture("edit-recipe")
        val storage = MemoryStorage(v1)
        assertEquals(edits, PhotoEditRecipeStore(source, storage).read())
        assertArrayEquals(v1, storage.bytes)
        assertEquals(0, storage.writes)

        PhotoEditRecipeStore(source, storage).save(edits)
        assertEquals(1, storage.writes)
        assertArrayEquals(v2(v1), storage.bytes)
        assertEquals(edits, PhotoEditRecipeStore(source, storage).read())
    }

    @Test fun legacyFaceReadIsNonMutatingAndNextSaveWritesCommonV2() {
        val v1 = fixture("face-analysis")
        val storage = MemoryStorage(v1)
        assertArrayEquals(v1, seal(payload(v1)))
        assertEquals(face, FaceAnalysisStore(source, storage).read(key))
        assertArrayEquals(v1, storage.bytes)
        assertEquals(0, storage.writes)

        FaceAnalysisStore(source, storage).save(face)
        assertEquals(1, storage.writes)
        assertArrayEquals(v2(payload(v1)), storage.bytes)
        assertEquals(face, FaceAnalysisStore(source, storage).read(key))
    }

    @Test fun editV2RejectsCorruptHeaderBodyDigestAndNeverFallsBack() {
        val bytes = PhotoEditRecipeCodec.encode(source, edits)
        val withoutDigest = payload(bytes)
        val decode: (ByteArray) -> Any = { PhotoEditRecipeCodec.decode(source, it) }
        rejectCorruption(bytes, decode)
        reject(withoutDigest, decode)
        reject(seal(withoutDigest + byteArrayOf(0)), decode) // Valid digest, trailing body.
        reject(seal(withoutDigest.copyOf().also { it[7] = 3 }), decode) // Future version.
        reject(seal(withoutDigest.copyOf().also { it[0] = 0 }), decode) // Wrong magic.
        reject(bytes.copyOf().also { it[7] = 1 }, decode) // Legacy route must reject the extra digest.
        val v1 = fixture("edit-recipe")
        reject(v1 + byteArrayOf(0), decode)
        reject(v1.copyOf(v1.size - 1), decode)
        reject(v1.copyOf().also { it[7] = 2 }, decode) // Missing digest must not become valid.
    }

    @Test fun faceV1AndV2BothRejectCorruptionAndUnknownValidlySealedVersions() {
        val decode: (ByteArray) -> Any = { FaceAnalysisCodec.decode(source, it) }
        for (bytes in listOf(fixture("face-analysis"), FaceAnalysisCodec.encode(source, face))) {
            rejectCorruption(bytes, decode)
            reject(seal(payload(bytes) + byteArrayOf(0)), decode)
            reject(seal(payload(bytes).also { it[7] = 3 }), decode)
            reject(seal(payload(bytes).also { it[0] = 0 }), decode)
        }
    }

    @Test fun differentRecordKindCannotBeReinterpretedEvenWithMatchingSource() {
        reject(FaceAnalysisCodec.encode(source, face)) { PhotoEditRecipeCodec.decode(source, it) }
        reject(PhotoEditRecipeCodec.encode(source, edits)) { FaceAnalysisCodec.decode(source, it) }
    }

    private fun rejectCorruption(bytes: ByteArray, decode: (ByteArray) -> Any) {
        for (i in listOf(0, 7, 16, bytes.size - 1)) {
            reject(bytes.copyOf().also { it[i] = (it[i].toInt() xor 1).toByte() }, decode)
        }
        for (len in bytes.indices) reject(bytes.copyOf(len), decode)
        reject(bytes + byteArrayOf(0), decode)
        reject(ByteArray(4097), decode)
    }
    private fun reject(bytes: ByteArray, decode: (ByteArray) -> Any) {
        assertThrows(IOException::class.java) { decode(bytes) }
    }
}
