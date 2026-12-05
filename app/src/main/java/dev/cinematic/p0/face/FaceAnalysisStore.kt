package dev.cinematic.p0.face

import dev.cinematic.p0.jpegrender.original.Original24PreflightGeometry
import dev.cinematic.p0.raw.DetectedFaceMasks
import dev.cinematic.p0.rawcapture.AtomicJournalStorage
import dev.cinematic.p0.rawcapture.OriginalFingerprint
import dev.cinematic.p0.rawcapture.OriginalGrant
import dev.cinematic.p0.rawcapture.SharedOriginalReference
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.security.MessageDigest

/**
 * Per-photo persisted face analysis record stored alongside edit-recipe.bin (design §5.4 P2).
 * Uses atomic replacement with bounded readback confirmation and SHA-256 integrity checking.
 * Reading a record never grants URI access or proves JPEG publication.
 */
internal class FaceAnalysisStore(
    private val source: SharedOriginalReference,
    private val storage: AtomicJournalStorage,
) {
    /** Read raw decoded record without binding-key filtering. Throws IOException on corruption or wrong source. */
    fun readRaw(): FaceAnalysisResult? =
        storage.read(FaceAnalysisCodec.MAX_BYTES)?.let { FaceAnalysisCodec.decode(source, it) }

    /**
     * Read persisted face analysis bound to expectedKey.
     * Absent records or binding-key mismatches return null (caller treats as NOT_RUN, §5.3).
     * Corrupted / unknown-version / wrong-source records throw IOException.
     */
    fun read(expectedKey: FaceAnalysisBindingKey): FaceAnalysisResult? {
        val stored = readRaw() ?: return null
        return if (stored.bindingKey == expectedKey && stored.status != FaceAnalysisStatus.CANCELLED) {
            stored
        } else {
            null
        }
    }

    /** Convenience variant that turns absence or binding-key mismatch directly into NOT_RUN. */
    fun readOrNotRun(expectedKey: FaceAnalysisBindingKey): FaceAnalysisResult =
        read(expectedKey) ?: FaceAnalysisResult.notRun(expectedKey)

    fun save(result: FaceAnalysisResult) {
        val encoded = FaceAnalysisCodec.encode(source, result)
        storage.replace(encoded)
        if (storage.read(FaceAnalysisCodec.MAX_BYTES)?.contentEquals(encoded) != true) {
            throw IOException("Face analysis commit unconfirmed")
        }
    }
}

/**
 * Versioned, bounded binary codec for persisted FaceAnalysisResult (stored in face-analysis.bin
 * next to edit-recipe.bin so existing v1 edit-recipe.bin compatibility is completely preserved).
 */
internal object FaceAnalysisCodec {
    const val MAX_BYTES = 4096
    private const val MAGIC = 0x43434641 // CCFA
    private const val VERSION = 1
    private const val DIGEST_BYTES = 32

    fun encode(source: SharedOriginalReference, result: FaceAnalysisResult): ByteArray {
        require(result.isPersistable) { "CANCELLED face analysis must not be persisted" }
        require(result.bindingKey.originalFingerprint == source.fingerprint) {
            "Face analysis binding key fingerprint must match original source"
        }
        val buffer = ByteArrayOutputStream()
        DataOutputStream(buffer).use { out ->
            out.writeInt(MAGIC)
            out.writeInt(VERSION)
            out.writeUTF(source.uri)
            out.writeLong(source.fingerprint.bytes)
            out.writeUTF(source.fingerprint.sha256)
            out.writeUTF(source.grant.name)
            val key = result.bindingKey
            val g = key.geometry
            out.writeInt(g.rawWidth)
            out.writeInt(g.rawHeight)
            out.writeInt(g.sourceWidth)
            out.writeInt(g.sourceHeight)
            out.writeInt(g.orientation)
            out.writeInt(g.outputWidth)
            out.writeInt(g.outputHeight)
            out.writeInt(g.cropLeft)
            out.writeInt(g.cropTop)
            out.writeUTF(key.rasterScope)
            out.writeUTF(key.detectorInputVersion)
            out.writeUTF(key.detectorId)
            out.writeUTF(key.acceptancePolicyVersion)
            out.writeByte(result.status.code)
            out.writeInt(result.rawDetectedCount)
            out.writeInt(result.rejectedCount)
            out.writeInt(result.boxes.size)
            for (box in result.boxes) {
                out.writeFloat(box.u0)
                out.writeFloat(box.v0)
                out.writeFloat(box.u1)
                out.writeFloat(box.v1)
            }
        }
        val payload = buffer.toByteArray()
        val digest = MessageDigest.getInstance("SHA-256").digest(payload)
        return (payload + digest).also {
            if (it.size > MAX_BYTES) throw IOException("Face analysis record exceeds $MAX_BYTES bytes")
        }
    }

    fun decode(source: SharedOriginalReference, encoded: ByteArray): FaceAnalysisResult {
        if (encoded.size !in (DIGEST_BYTES + 1)..MAX_BYTES) {
            throw IOException("Invalid face analysis record size")
        }
        val payload = encoded.copyOfRange(0, encoded.size - DIGEST_BYTES)
        val expectedDigest = encoded.copyOfRange(payload.size, encoded.size)
        val actualDigest = MessageDigest.getInstance("SHA-256").digest(payload)
        if (!MessageDigest.isEqual(expectedDigest, actualDigest)) {
            throw IOException("Face analysis checksum mismatch")
        }
        try {
            return DataInputStream(ByteArrayInputStream(payload)).use { input ->
                if (input.readInt() != MAGIC || input.readInt() != VERSION) {
                    throw IOException("Unknown face analysis schema")
                }
                val storedSource = SharedOriginalReference(
                    uri = input.readUTF(),
                    fingerprint = OriginalFingerprint(input.readLong(), input.readUTF()),
                    grant = OriginalGrant.valueOf(input.readUTF()),
                )
                if (storedSource != source) {
                    throw IOException("Face analysis original differs")
                }
                val geometry = Original24PreflightGeometry(
                    rawWidth = input.readInt(),
                    rawHeight = input.readInt(),
                    sourceWidth = input.readInt(),
                    sourceHeight = input.readInt(),
                    orientation = input.readInt(),
                    outputWidth = input.readInt(),
                    outputHeight = input.readInt(),
                    cropLeft = input.readInt(),
                    cropTop = input.readInt(),
                )
                val bindingKey = FaceAnalysisBindingKey(
                    originalFingerprint = storedSource.fingerprint,
                    geometry = geometry,
                    rasterScope = input.readUTF(),
                    detectorInputVersion = input.readUTF(),
                    detectorId = input.readUTF(),
                    acceptancePolicyVersion = input.readUTF(),
                )
                val statusCode = input.readUnsignedByte()
                val status = FaceAnalysisStatus.fromCode(statusCode)
                    ?: throw IOException("Unknown face analysis status code: $statusCode")
                if (!status.isPersistable) {
                    throw IOException("Non-persistable face analysis status: $status")
                }
                val rawDetectedCount = input.readInt()
                val rejectedCount = input.readInt()
                val boxCount = input.readInt()
                if (boxCount !in 0..DetectedFaceMasks.MAX_BOXES) {
                    throw IOException("Invalid face box count: $boxCount")
                }
                val boxes = ArrayList<NormalizedFaceBox>(boxCount)
                repeat(boxCount) {
                    boxes.add(
                        NormalizedFaceBox(
                            u0 = input.readFloat(),
                            v0 = input.readFloat(),
                            u1 = input.readFloat(),
                            v1 = input.readFloat(),
                        )
                    )
                }
                if (input.available() != 0) {
                    throw IOException("Trailing face analysis data")
                }
                FaceAnalysisResult(
                    status = status,
                    bindingKey = bindingKey,
                    boxes = boxes,
                    rawDetectedCount = rawDetectedCount,
                    rejectedCount = rejectedCount,
                )
            }
        } catch (failure: IllegalArgumentException) {
            throw IOException("Invalid face analysis fields", failure)
        }
    }
}
