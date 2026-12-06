package dev.cinematic.p0.rawcapture

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.attribute.BasicFileAttributes
import java.time.Instant
import java.time.ZoneOffset

internal fun DngPublicationPhase?.isHandoffComplete() = this == DngPublicationPhase.SHARED_ONLY

internal class CaptureFolderStats private constructor() {
    private var folders = 0
    private var completed = 0
    private var oldest: Instant? = null
    private var dngBytes = 0L
    private var provisionalBytes = 0L
    private var journalBytes = 0L
    private val renders = CountAndBytes()
    private val attempts = CountAndBytes()
    private val originalWork = CountAndBytes()
    private val reports = CountAndBytes()

    private var incompleteBytes = 0L
    private var unrecoverableCount = 0
    private var unrecoverableBytes = 0L

    /** Unrecoverable captures are a subset of the incomplete count/bytes, never an extra category. */
    data class Incomplete(
        val count: Int,
        val bytes: Long,
        val unrecoverableCount: Int = 0,
        val unrecoverableBytes: Long = 0L,
    )

    fun incomplete() = Incomplete(folders - completed, incompleteBytes, unrecoverableCount, unrecoverableBytes)

    private fun captureBytes() =
        dngBytes + provisionalBytes + journalBytes + renders.bytes + attempts.bytes + originalWork.bytes

    fun logLine(): String =
        "RAW_FOLDER_STATS folders=$folders handoffComplete=$completed handoffIncomplete=${folders - completed}" +
            " dngBytes=$dngBytes provisionalBytes=$provisionalBytes journalBytes=$journalBytes" +
            " oldestFolderDateUtc=${oldest?.atOffset(ZoneOffset.UTC)?.toLocalDate() ?: "none"}" +
            " renderOutputs=${renders.count} renderBytes=${renders.bytes}" +
            " autoAttemptOutputs=${attempts.count} autoAttemptBytes=${attempts.bytes}" +
            " originalWorkDirs=${originalWork.count} originalWorkBytes=${originalWork.bytes}" +
            " reportFiles=${reports.count} reportBytes=${reports.bytes}" +
            " unrecoverable=$unrecoverableCount unrecoverableBytes=$unrecoverableBytes"

    private class CountAndBytes(var count: Int = 0, var bytes: Long = 0L)

    private fun capture(directory: File, handoffComplete: (File) -> Boolean, unrecoverable: (File) -> Boolean) {
        val attrs = attributes(directory) ?: return
        if (!attrs.isDirectory) return
        folders++
        val complete = handoffComplete(directory)
        if (complete) completed++
        val bytesBefore = captureBytes()
        val modified = attrs.lastModifiedTime().toInstant()
        oldest = oldest?.let { minOf(it, modified) } ?: modified

        children(directory).forEach { file ->
            when (file.name) {
                RawOutput.DNG.fileName -> dngBytes += fileSize(file) ?: 0
                RawOutput.JPEG.fileName -> provisionalBytes += fileSize(file) ?: 0
                "renders" -> children(file).forEach { generation(it, renders, includeWork = true) }
                "auto-attempts" -> children(file).forEach { attempt ->
                    if (attributes(attempt)?.isDirectory == true) {
                        children(File(attempt, "renders")).forEach { generation(it, attempts, includeWork = false) }
                    }
                }
                in journalNames -> journalBytes += fileSize(file) ?: 0
                else -> Unit
            }
        }
        if (!complete) {
            val bytes = captureBytes() - bytesBefore
            incompleteBytes += bytes
            // Counted only inside the incomplete set so the existing incomplete meaning stays unchanged.
            if (unrecoverable(directory)) {
                unrecoverableCount++
                unrecoverableBytes += bytes
            }
        }
    }

    private fun generation(directory: File, outputs: CountAndBytes, includeWork: Boolean) {
        children(directory).forEach { file ->
            when (file.name) {
                "output.jpg" -> fileSize(file)?.let {
                    outputs.count++
                    outputs.bytes += it
                }
                "original-work" -> {
                    if (includeWork && attributes(file)?.isDirectory == true) {
                        originalWork.count++
                        originalWork.bytes += directoryBytes(file)
                    }
                }
                in journalNames -> journalBytes += fileSize(file) ?: 0
                else -> Unit
            }
        }
    }

    companion object {
        private val journalNames = CaptureJournalFile.entries.flatMap {
            listOf(it.fileName, it.fileName + ".new", it.fileName + ".bak")
        }.toSet()

        fun collect(
            directories: List<File>,
            reportsDirectory: File,
            unrecoverable: (File) -> Boolean = { false },
            handoffComplete: (File) -> Boolean,
        ): CaptureFolderStats = CaptureFolderStats().apply {
            directories.forEach { capture(it, handoffComplete, unrecoverable) }
            children(reportsDirectory).forEach { file ->
                fileSize(file)?.let {
                    reports.count++
                    reports.bytes += it
                }
            }
        }

        private fun attributes(file: File): BasicFileAttributes? = try {
            Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        } catch (_: IOException) {
            null
        }

        private fun fileSize(file: File): Long? = attributes(file)?.takeIf { it.isRegularFile }?.size()

        private fun children(directory: File): Array<out File> =
            if (attributes(directory)?.isDirectory == true) directory.listFiles().orEmpty() else emptyArray()

        private fun directoryBytes(directory: File): Long = children(directory).sumOf { file ->
            val attrs = attributes(file)
            when {
                attrs == null -> 0L
                attrs.isRegularFile -> attrs.size()
                attrs.isDirectory -> directoryBytes(file)
                else -> 0L
            }
        }
    }
}
