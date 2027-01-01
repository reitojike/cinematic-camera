package dev.cinematic.p0.rawcapture

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardOpenOption.READ

/** Reads the committed base without AtomicFile.openRead's sidecar recovery. */
internal class ReadOnlyCaptureJournal(
    private val root: File,
    private val id: String,
    private val kind: CaptureJournalFile,
) : AtomicJournalStorage {
    override fun read(maxBytes: Int): ByteArray? {
        val file = CaptureJournalPaths.journalFile(root, id, kind)
        if (listOf(".new", ".bak").any { !Files.notExists(File(file.path + it).toPath(), NOFOLLOW_LINKS) }) {
            throw IOException("Unresolved journal sidecar")
        }
        val path = file.toPath()
        if (Files.notExists(path, NOFOLLOW_LINKS)) return null
        if (!Files.isRegularFile(path, NOFOLLOW_LINKS)) throw IOException("Journal unavailable")
        return Files.newInputStream(path, READ, NOFOLLOW_LINKS).use {
            val buffer = ByteArray(maxBytes + 1)
            var size = 0
            while (size < buffer.size) {
                val count = it.read(buffer, size, buffer.size - size)
                if (count < 0) break
                if (count == 0) throw IOException("Journal read made no progress")
                size += count
            }
            if (size > maxBytes) throw IOException("Journal too large")
            buffer.copyOf(size)
        }
    }

    override fun replace(contents: ByteArray) = throw UnsupportedOperationException("Read-only journal")
}

/** One scanner on recovery IO. The cursor rotates past retained outputs on subsequent scans. */
internal class PublishedRenderCleanup(
    private val root: File,
    private val rows: PublishedJpegRows,
    private val hasRenderOwner: (String) -> Boolean,
    private val withNoRenderOwner: (String, () -> Unit) -> Boolean,
) {
    private data class Candidate(val captureId: String, val generation: Long) {
        val key get() = "$captureId\u0000$generation"
    }

    private var cursor: String? = null

    data class Result(val checked: Int, val removed: Int, val bytes: Long, val retained: Int) {
        fun logLine() = "RAW_RENDER_CLEANUP checked=$checked removed=$removed bytes=$bytes retained=$retained"
    }

    fun collect(
        directories: List<File>,
        handoffComplete: (String) -> Boolean,
        captureIdle: (String) -> Boolean,
    ): Result {
        val candidates = directories.sortedBy { it.name }.asSequence().flatMap { capture ->
            val id = capture.name
            if (!handoffComplete(id) || !captureIdle(id) || hasRenderOwner(id) ||
                !Files.isDirectory(capture.toPath(), NOFOLLOW_LINKS)) return@flatMap emptySequence()
            val renders = File(capture, "renders")
            if (!Files.isDirectory(renders.toPath(), NOFOLLOW_LINKS)) return@flatMap emptySequence()
            renders.listFiles().orEmpty().sortedBy { it.name }.asSequence().mapNotNull { directory ->
                val generation = directory.name.toLongOrNull()
                if (generation == null || generation <= 0 || generation.toString() != directory.name ||
                    !Files.isDirectory(directory.toPath(), NOFOLLOW_LINKS) ||
                    !Files.isRegularFile(File(directory, "output.jpg").toPath(), NOFOLLOW_LINKS)) null
                else Candidate(id, generation)
            }
        }
        val previous = cursor
        val ordered = if (previous == null) candidates else {
            val (after, before) = candidates.partition { it.key > previous }
            after.asSequence() + before.asSequence()
        }
        var checked = 0
        var removed = 0
        var bytes = 0L
        var retained = 0
        for (candidate in ordered.take(MAX_GENERATIONS)) {
            cursor = candidate.key
            checked++
            val (id, generation) = candidate
            try {
                val files = RenderedJpegFiles(root, id, generation)
                val directory = files.generationRoot()
                val path = File(directory, "output.jpg").toPath()
                if (Files.notExists(path, NOFOLLOW_LINKS)) continue
                val record = JpegPublicationJournal(id, generation,
                    ReadOnlyCaptureJournal(requireNotNull(directory.parentFile), directory.name,
                        CaptureJournalFile.JPEG_PUBLICATION))
                    .read() ?: throw IOException("Missing JPEG publication")
                verifyPublishedJpeg(record, rows)
                DngContentVerifier.verify(record.fingerprint, files::openRead)
                if (!handoffComplete(id)) throw IOException("Capture handoff changed")
                val idle = withNoRenderOwner(id) {
                    if (!captureIdle(id)) throw IOException("Capture ownership changed")
                    val currentPath = File(files.generationRoot(), "output.jpg").toPath()
                    if (Files.notExists(currentPath, NOFOLLOW_LINKS)) return@withNoRenderOwner
                    if (!Files.isRegularFile(currentPath, NOFOLLOW_LINKS)) throw IOException("Output type changed")
                    if (Files.deleteIfExists(currentPath)) {
                        removed++
                        bytes += record.fingerprint.bytes
                    }
                }
                if (!idle) retained++
            } catch (_: Exception) {
                retained++
            }
        }
        return Result(checked, removed, bytes, retained)
    }

    companion object { const val MAX_GENERATIONS = 8 }
}
