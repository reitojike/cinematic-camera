package dev.cinematic.p0.rawcapture

import dev.cinematic.p0.jpegrender.original.Original24Request
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.security.MessageDigest

internal enum class ManualOriginal24AttemptPhase { STARTED, CANCELLED_CLEAN }

/** Request v2 embeds source/grant/fingerprint, generation and the canonical recipe unchanged. */
internal data class ManualOriginal24AttemptRecord(
    val request: Original24Request,
    val attempt: Long,
    val phase: ManualOriginal24AttemptPhase,
    val engine: String = "GPU",
    val executionVersion: String = ManualOriginal24AttemptCodec.EXECUTION_VERSION,
)

internal object ManualOriginal24AttemptCodec {
    const val MAX_BYTES = 4096
    // Explicit execution compatibility contract; never infer it from the current setting/app version.
    const val EXECUTION_VERSION = "manual-original24-gpu-cancellation-v1"
    private const val MAGIC = 0x43434d41

    fun encode(record: ManualOriginal24AttemptRecord): ByteArray {
        require(record.attempt > 0)
        require(record.engine == "GPU" && record.executionVersion == EXECUTION_VERSION)
        val request = ManualOriginal24RequestCodec.encode(record.request)
        val payload = ByteArrayOutputStream().also { buffer ->
            DataOutputStream(buffer).use {
                it.writeInt(MAGIC); it.writeInt(1)
                it.writeInt(request.size); it.write(request)
                it.writeUTF(record.engine); it.writeUTF(record.executionVersion)
                it.writeLong(record.attempt); it.writeUTF(record.phase.name)
            }
        }.toByteArray()
        return (payload + digest(payload)).also { require(it.size <= MAX_BYTES) }
    }

    fun decode(bytes: ByteArray): ManualOriginal24AttemptRecord {
        if (bytes.size !in 33..MAX_BYTES) throw IOException("Invalid manual attempt length")
        val payload = bytes.copyOfRange(0, bytes.size - 32)
        if (!MessageDigest.isEqual(digest(payload), bytes.copyOfRange(payload.size, bytes.size)))
            throw IOException("Manual attempt checksum mismatch")
        try {
            return DataInputStream(ByteArrayInputStream(payload)).use {
                if (it.readInt() != MAGIC || it.readInt() != 1) throw IOException("Unknown manual attempt schema")
                val size = it.readInt()
                if (size !in 33..ManualOriginal24RequestCodec.MAX_BYTES) throw IOException("Invalid attempt request")
                val requestBytes = ByteArray(size).also(it::readFully)
                val request = ManualOriginal24RequestCodec.decode(requestBytes)
                val engine = it.readUTF(); val version = it.readUTF()
                val record = ManualOriginal24AttemptRecord(request, it.readLong(), ManualOriginal24AttemptPhase.valueOf(it.readUTF()), engine, version)
                if (it.available() != 0 || !encode(record).contentEquals(bytes)) throw IOException("Noncanonical manual attempt")
                record
            }
        } catch (failure: IllegalArgumentException) { throw IOException("Unsupported manual attempt", failure) }
    }

    private fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
}

/** Single writer on the existing queue IO. This file never replaces or deletes the old intent. */
internal class ManualOriginal24AttemptJournal(
    private val request: Original24Request,
    private val storage: AtomicJournalStorage,
    private val intent: AtomicJournalStorage,
) {
    private var uncertain = false

    fun read(): ManualOriginal24AttemptRecord? {
        if (uncertain) throw IOException("Manual attempt commit unconfirmed")
        val record = storage.read(ManualOriginal24AttemptCodec.MAX_BYTES)?.let(ManualOriginal24AttemptCodec::decode) ?: return null
        if (record.request != request || intent.read(ManualOriginal24RequestCodec.MAX_BYTES)
                ?.contentEquals(ManualOriginal24RequestCodec.encode(request)) != true) throw CaptureJournalConflict()
        return record
    }

    fun start(previous: ManualOriginal24AttemptRecord?): ManualOriginal24AttemptRecord {
        if (read() != previous) throw CaptureJournalConflict()
        val number = previous?.attempt ?: 0
        if (number == Long.MAX_VALUE) throw IOException("Manual attempt exhausted")
        return persist(ManualOriginal24AttemptRecord(request, number + 1, ManualOriginal24AttemptPhase.STARTED))
    }

    fun confirmCancellation(started: ManualOriginal24AttemptRecord): ManualOriginal24AttemptRecord {
        if (started.phase != ManualOriginal24AttemptPhase.STARTED || read() != started) throw CaptureJournalConflict()
        return persist(started.copy(phase = ManualOriginal24AttemptPhase.CANCELLED_CLEAN))
    }

    private fun persist(record: ManualOriginal24AttemptRecord): ManualOriginal24AttemptRecord {
        // Caller must have committed the matching intent before any attempt or producer.
        if (intent.read(ManualOriginal24RequestCodec.MAX_BYTES)
                ?.contentEquals(ManualOriginal24RequestCodec.encode(request)) != true) throw CaptureJournalConflict()
        val bytes = ManualOriginal24AttemptCodec.encode(record)
        uncertain = true
        storage.replace(bytes)
        if (storage.read(ManualOriginal24AttemptCodec.MAX_BYTES)?.contentEquals(bytes) != true)
            throw IOException("Manual attempt commit unconfirmed")
        uncertain = false
        return record
    }
}
