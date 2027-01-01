package dev.cinematic.p0.face

import dev.cinematic.p0.AeRectangle
import dev.cinematic.p0.DetectedFace
import dev.cinematic.p0.rawcapture.AtomicJournalStorage
import dev.cinematic.p0.rawcapture.JournalEnvelope
import dev.cinematic.p0.rawcapture.OriginalFingerprint
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException

internal class CaptureFingerprintMismatch : IOException("Capture faces original differs")

/** Where the recorded faces came from. */
internal enum class CaptureFaceSource(val code: Int) {
    /** STATISTICS_FACES of the STILL_CAPTURE result matched to the RAW capture. */
    STILL_CAPTURE(1),
    /** The STILL result carried no faces; the latest fresh preview faces before the shutter were used. */
    PREVIEW_FALLBACK(2),
}

/**
 * Capture-time face detection result for one published DNG, keyed by the original fingerprint.
 * Rectangles are Camera2 sensor coordinates of [basis] (active array, or pre-correction array when
 * distortion correction was off); [crop] is SCALER_CROP_REGION of the source result. The DNG itself
 * is never modified. [captureTimestampNs] is the STILL result's SENSOR_TIMESTAMP used for the match;
 * [facesTimestampNs] is that of the result the faces came from (equal for [CaptureFaceSource.STILL_CAPTURE]).
 */
internal data class CaptureFaceRecord(
    val original: OriginalFingerprint,
    val source: CaptureFaceSource,
    val faces: List<DetectedFace>,
    val basis: AeRectangle?,
    val crop: AeRectangle?,
    val distortionMode: Int?,
    val captureTimestampNs: Long,
    val facesTimestampNs: Long?,
) {
    init {
        require(faces.size in 1..MAX_FACES) { "Capture face count out of range" }
        require(captureTimestampNs >= 0) { "Negative capture timestamp" }
        require(facesTimestampNs == null || facesTimestampNs >= 0) { "Negative face timestamp" }
        require(source != CaptureFaceSource.STILL_CAPTURE || facesTimestampNs == captureTimestampNs) {
            "STILL faces must come from the matched result"
        }
        require(distortionMode == null || distortionMode >= 0) { "Invalid distortion mode" }
    }

    companion object { const val MAX_FACES = 32 }
}

/**
 * capture-faces.bin for one original. Atomic replacement with bounded readback confirmation;
 * corrupt, unknown-version or foreign-original records throw IOException.
 */
internal class CaptureFaceStore(
    private val original: OriginalFingerprint,
    private val storage: AtomicJournalStorage,
) {
    fun read(): CaptureFaceRecord? {
        val record = storage.read(CaptureFaceCodec.MAX_BYTES)?.let(CaptureFaceCodec::decode) ?: return null
        if (record.original != original) throw CaptureFingerprintMismatch()
        return record
    }

    fun save(record: CaptureFaceRecord) {
        require(record.original == original) { "Capture faces must belong to this original" }
        val encoded = CaptureFaceCodec.encode(record)
        storage.replace(encoded)
        if (storage.read(CaptureFaceCodec.MAX_BYTES)?.contentEquals(encoded) != true) {
            throw IOException("Capture faces commit unconfirmed")
        }
    }

    companion object {
        /** Journal directory name derived only from the original's bytes, so the record is found by fingerprint. */
        fun id(original: OriginalFingerprint): String = "FACES_" + original.sha256.take(56)
    }
}

/** Versioned, bounded codec with the journal SHA-256 trailer (same envelope as other capture journals). */
internal object CaptureFaceCodec {
    const val MAX_BYTES = 4096
    private const val MAGIC = 0x43434346 // CCCF
    private const val VERSION = 1
    private const val DIGEST_BYTES = 32

    fun encode(record: CaptureFaceRecord): ByteArray {
        val buffer = ByteArrayOutputStream()
        DataOutputStream(buffer).use { out ->
            JournalEnvelope.writeHeader(out, MAGIC, VERSION)
            out.writeLong(record.original.bytes)
            record.original.sha256.chunked(2).forEach { out.writeByte(it.toInt(16)) }
            out.writeByte(record.source.code)
            out.writeLong(record.captureTimestampNs)
            out.writeLong(record.facesTimestampNs ?: -1L)
            out.writeInt(record.distortionMode ?: -1)
            writeRectangle(out, record.basis)
            writeRectangle(out, record.crop)
            out.writeByte(record.faces.size)
            record.faces.forEach { face ->
                writeRectangle(out, face.bounds)
                out.writeByte(if (face.id == null) 0 else 1)
                face.id?.let(out::writeInt)
            }
        }
        return JournalEnvelope.seal(buffer.toByteArray(), MAX_BYTES) { IOException("Capture faces record too large") }
    }

    fun decode(encoded: ByteArray): CaptureFaceRecord {
        val payload = JournalEnvelope.open(encoded, MAX_BYTES,
            invalidLength = "Invalid capture faces record size", checksumMismatch = "Capture faces checksum mismatch")
        try {
            return DataInputStream(ByteArrayInputStream(payload)).use { input ->
                JournalEnvelope.readHeader(input, MAGIC, VERSION..VERSION, invalidMagic = "Unknown capture faces schema",
                    unsupportedVersion = "Unsupported capture faces version")
                val bytes = input.readLong()
                val digest = ByteArray(DIGEST_BYTES).also { input.readFully(it) }
                val original = OriginalFingerprint(bytes, digest.joinToString("") { "%02x".format(it) })
                val code = input.readUnsignedByte()
                val source = CaptureFaceSource.entries.singleOrNull { it.code == code }
                    ?: throw IOException("Unknown capture faces source")
                val captureTimestamp = input.readLong()
                val facesTimestamp = input.readLong().let { if (it == -1L) null else it }
                val distortion = input.readInt().let { if (it == -1) null else it }
                val basis = readRectangle(input)
                val crop = readRectangle(input)
                val count = input.readUnsignedByte()
                if (count !in 1..CaptureFaceRecord.MAX_FACES) throw IOException("Invalid capture face count")
                val faces = List(count) {
                    val bounds = readRectangle(input) ?: throw IOException("Missing capture face bounds")
                    val id = when (input.readUnsignedByte()) {
                        0 -> null
                        1 -> input.readInt()
                        else -> throw IOException("Invalid capture face id flag")
                    }
                    DetectedFace(bounds, id)
                }
                if (input.available() != 0) throw IOException("Trailing capture faces data")
                CaptureFaceRecord(original, source, faces, basis, crop, distortion, captureTimestamp, facesTimestamp)
            }
        } catch (e: IllegalArgumentException) {
            throw IOException("Invalid capture faces fields", e)
        }
    }

    private fun writeRectangle(out: DataOutputStream, rectangle: AeRectangle?) {
        out.writeByte(if (rectangle == null) 0 else 1)
        rectangle?.let {
            out.writeInt(it.left); out.writeInt(it.top); out.writeInt(it.right); out.writeInt(it.bottom)
        }
    }

    private fun readRectangle(input: DataInputStream): AeRectangle? = when (input.readUnsignedByte()) {
        0 -> null
        1 -> AeRectangle(input.readInt(), input.readInt(), input.readInt(), input.readInt())
        else -> throw IOException("Invalid capture faces rectangle flag")
    }
}
