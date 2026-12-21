package dev.cinematic.p0.photoroll

import android.content.Context
import android.util.AtomicFile
import dev.cinematic.p0.rawcapture.AtomicJournalStorage
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.concurrent.Executors
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Process-wide best-effort store for camera roll display marks under noBackupFilesDir.
 * All file IO is serialized on one background thread and never blocks UI or list queries.
 * Failures never affect recipe persistence, original verification, or JPEG publication.
 */
internal object AndroidCameraRollMarks {
    private val executor = Executors.newSingleThreadExecutor { task -> Thread(task, "camera-roll-marks") }
    private val entries = mutableMapOf<String, StoreEntry>()

    private class StoreEntry(baseDir: File) {
        val store = CameraRollMarkStore(AtomicMarkIndexStorage(baseDir))
        val flow = MutableStateFlow<Map<String, CameraRollMarks>>(emptyMap())
    }

    @Synchronized
    private fun entry(context: Context): StoreEntry {
        val baseDir = context.applicationContext.noBackupFilesDir.canonicalFile
        return entries.getOrPut(baseDir.path) { StoreEntry(baseDir) }
    }

    fun observe(context: Context): StateFlow<Map<String, CameraRollMarks>> = try {
        entry(context).flow.asStateFlow()
    } catch (_: Exception) {
        MutableStateFlow(emptyMap())
    }

    fun refresh(context: Context) {
        val target = try { entry(context) } catch (_: Exception) { return }
        executor.execute {
            val loaded = try { target.store.readAll() } catch (_: Exception) { emptyMap() }
            target.flow.value = loaded
        }
    }

    fun recordRecipeSaved(context: Context, uri: String) {
        update(context) { it.markRecipeSaved(uri) }
    }

    fun clearRecipeSaved(context: Context, uri: String) {
        update(context) { it.clearRecipeSaved(uri) }
    }

    fun recordJpegPublished(context: Context, uri: String) {
        update(context) { it.markJpegPublished(uri) }
    }

    private fun update(context: Context, action: (CameraRollMarkStore) -> Map<String, CameraRollMarks>) {
        val target = try { entry(context) } catch (_: Exception) { return }
        executor.execute {
            try {
                target.flow.value = action(target.store)
            } catch (_: Exception) {
                // Best-effort hint only: keep existing state or degrade to no marks on next read.
            }
        }
    }
}

private class AtomicMarkIndexStorage(private val baseDir: File) : AtomicJournalStorage {
    private fun indexFile(): File {
        val canonicalBase = baseDir.canonicalFile
        val directory = File(canonicalBase, "camera-roll-marks")
        if (Files.isSymbolicLink(directory.toPath()) || directory.canonicalFile != directory) {
            throw IOException("Camera roll mark index directory is redirected")
        }
        val file = File(directory, "index.bin")
        listOf(file, File(file.path + ".new"), File(file.path + ".bak")).forEach {
            if (Files.isSymbolicLink(it.toPath()) || it.canonicalFile != it) {
                throw IOException("Camera roll mark index path is redirected")
            }
        }
        return file
    }

    override fun read(maxBytes: Int): ByteArray? {
        require(maxBytes in 1..CameraRollMarkIndexCodec.MAX_BYTES)
        val file = indexFile()
        val absent = listOf(file, File(file.path + ".new"), File(file.path + ".bak")).all {
            Files.notExists(it.toPath(), LinkOption.NOFOLLOW_LINKS)
        }
        if (absent) return null
        val atomic = AtomicFile(file)
        try {
            return atomic.openRead().use { input ->
                val bytes = ByteArrayOutputStream()
                val chunk = ByteArray(4096)
                while (true) {
                    val count = input.read(chunk)
                    if (count < 0) break
                    if (bytes.size() + count > maxBytes) throw IOException("Camera roll mark index too large")
                    bytes.write(chunk, 0, count)
                }
                bytes.toByteArray()
            }
        } catch (missing: FileNotFoundException) {
            val stillAbsent = listOf(file, File(file.path + ".new"), File(file.path + ".bak")).all {
                Files.notExists(it.toPath(), LinkOption.NOFOLLOW_LINKS)
            }
            if (stillAbsent) return null
            throw missing
        }
    }

    override fun replace(contents: ByteArray) {
        require(contents.size in 1..CameraRollMarkIndexCodec.MAX_BYTES)
        val file = indexFile()
        val parent = requireNotNull(file.parentFile)
        if (!parent.isDirectory && !parent.mkdirs()) {
            throw IOException("Cannot create camera roll mark index directory")
        }
        if (indexFile() != file) throw IOException("Camera roll mark index path changed")
        val atomic = AtomicFile(file)
        val stream = atomic.startWrite()
        var finishing = false
        try {
            stream.write(contents)
            finishing = true
            atomic.finishWrite(stream)
        } catch (failure: Exception) {
            try {
                if (!finishing) atomic.failWrite(stream) else stream.close()
            } catch (cleanup: Exception) {
                failure.addSuppressed(cleanup)
            }
            throw failure
        }
    }
}
