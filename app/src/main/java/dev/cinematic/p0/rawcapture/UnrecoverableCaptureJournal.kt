package dev.cinematic.p0.rawcapture

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException

internal enum class UnrecoverableCaptureReason(val code: Int, val tag: String) {
    /** Receipt base file is absent while .new/.bak sidecar remains. */
    RECEIPT_SIDECAR_ONLY(1, "receipt_sidecar_only"),
    /** Capture directory exists with no confirmed receipt (and no sidecars). */
    MISSING_RECEIPT(2, "missing_receipt"),
    /** Receipt journal bytes are corrupt, oversized, invalid, or belong to another captureId. */
    CORRUPT_RECEIPT(3, "corrupt_receipt"),
    /** Recorded received capture file (DNG/JPEG) is missing, empty/non-regular, or size-changed. */
    RECORDED_FILE_MISMATCH(4, "recorded_file_mismatch"),
    /** Handoff/publication journal is corrupt, sidecar-only, or mismatches the receipt. */
    HANDOFF_JOURNAL_MISMATCH(5, "handoff_journal_mismatch"),
    /** Terminal ticket retry count exceeded the configured cap. */
    RETRY_CAP_EXCEEDED(6, "retry_cap_exceeded"),
    /** Capture receipt or DNG publication journal uses an unsupported version. */
    UNSUPPORTED_JOURNAL_VERSION(7, "unsupported_journal_version"),
}

internal enum class UnrecoverableCaptureSource(val code: Int, val tag: String) {
    RECOVERY(1, "recovery"),
    CAPTURE(2, "capture"),
    HANDOFF(3, "handoff"),
}

internal enum class UnrecoverableCaptureSide(val code: Int, val tag: String) {
    JOURNAL(1, "journal"),
    WRITER(2, "writer"),
    UNKNOWN(3, "unknown"),
}

internal class UnrecoverableCaptureException(
    val reason: UnrecoverableCaptureReason,
    message: String,
    cause: Throwable? = null,
) : IOException(message, cause)

internal class JournalTooLargeException(message: String = "Capture journal too large") : IOException(message)

internal class InvalidRecordedFileException(
    message: String = "Capture file is not a nonempty regular file",
) : IOException(message)

/** Persisted marker isolating a deterministically broken or retry-capped capture directory without deleting files. */
internal data class UnrecoverableCaptureRecord(
    val captureId: String,
    val reason: UnrecoverableCaptureReason,
    val source: UnrecoverableCaptureSource,
    val side: UnrecoverableCaptureSide,
    val failureType: String,
    val retryCount: Int,
) {
    init {
        requireCaptureId(captureId)
        require(failureType.matches(FAILURE_TYPE_PATTERN)) { "Invalid failure type" }
        require(retryCount >= 0) { "Negative retry count" }
    }

    companion object {
        private val FAILURE_TYPE_PATTERN = Regex("[A-Za-z0-9_$.]{1,64}")

        fun sanitizeFailureType(failure: Throwable): String {
            val raw = failure.javaClass.simpleName
            return if (raw.matches(FAILURE_TYPE_PATTERN)) raw else "Exception"
        }
    }
}

/** One process owner per capture. Writes an isolated marker only; never modifies or deletes capture media/receipts. */
internal class UnrecoverableCaptureJournal(
    private val captureId: String,
    private val storage: AtomicJournalStorage,
) {
    init { requireCaptureId(captureId) }

    @Synchronized
    fun read(): UnrecoverableCaptureRecord? {
        val bytes = storage.read(UnrecoverableCaptureCodec.MAX_BYTES) ?: return null
        val record = UnrecoverableCaptureCodec.decode(bytes)
        if (record.captureId != captureId) throw IOException("Unrecoverable journal owner mismatch")
        return record
    }

    @Synchronized
    fun record(record: UnrecoverableCaptureRecord): UnrecoverableCaptureRecord {
        require(record.captureId == captureId) { "Foreign unrecoverable capture record" }
        read()?.let { return it }
        val encoded = UnrecoverableCaptureCodec.encode(record)
        storage.replace(encoded)
        val observed = storage.read(UnrecoverableCaptureCodec.MAX_BYTES)
        if (observed == null || !observed.contentEquals(encoded)) {
            throw IOException("Unrecoverable capture journal commit unconfirmed")
        }
        return record
    }
}

/** Versioned, bounded marker envelope reusing JournalEnvelope (magic + version + SHA-256 trailer). */
internal object UnrecoverableCaptureCodec {
    const val MAX_BYTES = 4096
    private const val MAGIC = 0x43435552 // CCUR
    private const val VERSION = 1

    fun encode(record: UnrecoverableCaptureRecord): ByteArray {
        val buffer = ByteArrayOutputStream()
        DataOutputStream(buffer).use { out ->
            JournalEnvelope.writeHeader(out, MAGIC, VERSION)
            writeAscii(out, record.captureId)
            out.writeByte(record.reason.code)
            out.writeByte(record.source.code)
            out.writeByte(record.side.code)
            writeAscii(out, record.failureType)
            out.writeInt(record.retryCount)
        }
        return JournalEnvelope.seal(buffer.toByteArray(), MAX_BYTES) {
            IOException("Unrecoverable capture journal too large")
        }
    }

    fun decode(encoded: ByteArray): UnrecoverableCaptureRecord {
        val payload = JournalEnvelope.open(
            encoded,
            MAX_BYTES,
            invalidLength = "Invalid unrecoverable journal length",
            checksumMismatch = "Unrecoverable journal checksum mismatch",
        )
        try {
            return DataInputStream(ByteArrayInputStream(payload)).use { input ->
                JournalEnvelope.readHeader(
                    input,
                    MAGIC,
                    1..VERSION,
                    invalidMagic = "Invalid unrecoverable journal magic",
                    unsupportedVersion = "Unsupported unrecoverable journal version",
                )
                val id = readAscii(input, 64)
                val reasonCode = input.readUnsignedByte()
                val reason = UnrecoverableCaptureReason.entries.singleOrNull { it.code == reasonCode }
                    ?: throw IOException("Invalid unrecoverable reason")
                val sourceCode = input.readUnsignedByte()
                val source = UnrecoverableCaptureSource.entries.singleOrNull { it.code == sourceCode }
                    ?: throw IOException("Invalid unrecoverable source")
                val sideCode = input.readUnsignedByte()
                val side = UnrecoverableCaptureSide.entries.singleOrNull { it.code == sideCode }
                    ?: throw IOException("Invalid unrecoverable side")
                val failureType = readAscii(input, 64)
                val retryCount = input.readInt()
                if (input.available() != 0) throw IOException("Trailing unrecoverable journal data")
                UnrecoverableCaptureRecord(id, reason, source, side, failureType, retryCount)
            }
        } catch (e: IllegalArgumentException) {
            throw IOException("Invalid unrecoverable journal fields", e)
        }
    }

    private fun writeAscii(out: DataOutputStream, value: String) {
        val bytes = value.toByteArray(Charsets.US_ASCII)
        out.writeByte(bytes.size)
        out.write(bytes)
    }

    private fun readAscii(input: DataInputStream, maxBytes: Int): String {
        val size = input.readUnsignedByte()
        if (size !in 1..maxBytes) throw IOException("Invalid unrecoverable field length")
        return ByteArray(size).also { input.readFully(it) }.toString(Charsets.US_ASCII)
    }
}
