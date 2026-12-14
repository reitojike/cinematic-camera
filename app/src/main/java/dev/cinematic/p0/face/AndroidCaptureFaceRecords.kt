package dev.cinematic.p0.face

import android.content.Context
import dev.cinematic.p0.rawcapture.AndroidAtomicJournalStorage
import dev.cinematic.p0.rawcapture.CaptureJournalFile
import dev.cinematic.p0.rawcapture.OriginalFingerprint
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors

/**
 * App-private capture-time face records: noBackupFilesDir/capture-faces/<id(fingerprint)>/capture-faces.bin.
 * One process-wide IO queue provides AtomicFile exclusion. The DNG and its MediaStore row are never touched.
 */
internal object AndroidCaptureFaceRecords {
    private val executor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "capture-faces").apply { isDaemon = true }
    }

    private fun store(context: Context, original: OriginalFingerprint) = CaptureFaceStore(
        original,
        AndroidAtomicJournalStorage(File(context.applicationContext.noBackupFilesDir, "capture-faces"),
            CaptureFaceStore.id(original), CaptureJournalFile.CAPTURE_FACES),
    )

    fun save(context: Context, record: CaptureFaceRecord): CompletableFuture<Void> {
        val app = context.applicationContext
        return CompletableFuture.runAsync({ store(app, record.original).save(record) }, executor)
    }

    /** Call from IO. Null when no capture-time record exists for this original. */
    fun read(context: Context, original: OriginalFingerprint): CaptureFaceRecord? =
        CompletableFuture.supplyAsync({ store(context.applicationContext, original).read() }, executor).get()
}
