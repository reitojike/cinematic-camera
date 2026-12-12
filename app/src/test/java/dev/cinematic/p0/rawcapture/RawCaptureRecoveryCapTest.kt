package dev.cinematic.p0.rawcapture

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.FilterOutputStream
import java.io.IOException
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardOpenOption
import java.util.ArrayDeque
import java.util.concurrent.Executor
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RawCaptureRecoveryCapTest {
    @get:Rule val temporary = TemporaryFolder()
    private val original = "synthetic camera bytes".toByteArray()
    private val preview = "synthetic preview bytes".toByteArray()

    @Test fun receiptSidecarOnlyNewOrBakIsMarkedUnrecoverableAndSkippedAcrossRestarts() {
        for (suffix in listOf(".new", ".bak")) {
            val f = Fixture()
            val id = "sidecar_${suffix.removePrefix(".")}"
            val dir = File(f.root, id).apply { assertTrue(mkdirs()) }
            val sidecar = File(dir, CaptureJournalFile.RECEIPT.fileName + suffix).apply { writeBytes(byteArrayOf(1, 2, 3)) }
            val raw = File(dir, RawOutput.DNG.fileName).apply { writeBytes(original) }
            f.receiptStorage(id).readException = { FileNotFoundException("Missing base receipt") }

            f.queue.onForeground()
            f.pump()

            val recorded = f.readUnrecoverable(id)
            assertNotNull(recorded)
            assertEquals(UnrecoverableCaptureReason.RECEIPT_SIDECAR_ONLY, recorded!!.reason)
            assertEquals(UnrecoverableCaptureSource.RECOVERY, recorded.source)
            assertEquals(UnrecoverableCaptureSide.JOURNAL, recorded.side)
            assertEquals(0, recorded.retryCount)
            assertEquals(1, f.logs.count { it.startsWith("RAW_RECOVERY_HELD ") })
            assertEquals(1, f.logs.count { it.startsWith("RAW_RECOVERY_UNRECOVERABLE ") })
            assertEquals(0, f.logs.count { it.startsWith("RAW_WRITER_HELD ") })
            assertEquals(0, f.rows.inserts)

            // Repeated foregrounds do not retry or spam logs.
            val logsBefore = f.logs.size
            repeat(5) {
                f.queue.onForeground()
                f.pump()
            }
            assertEquals(logsBefore, f.logs.size)

            // After process restart, recovery skips the isolated directory without constructing a session.
            val factoryBeforeRestart = f.factoryCalls
            val restarted = f.restart()
            restarted.onForeground()
            f.pump()
            assertEquals(factoryBeforeRestart, f.factoryCalls)
            assertEquals(1, f.logs.count { it.startsWith("RAW_RECOVERY_SKIPPED_UNRECOVERABLE ") })
            assertEquals(0, f.logs.count { it.startsWith("RAW_WRITER_HELD ") })
            assertEquals(0, f.rows.inserts)

            // Leftover files are never deleted or modified.
            assertTrue(sidecar.exists())
            assertArrayEquals(byteArrayOf(1, 2, 3), sidecar.readBytes())
            assertArrayEquals(original, raw.readBytes())
        }
    }

    @Test fun orphanDirectoryWithoutReceiptIsMarkedUnrecoverableAndPreserved() {
        val f = Fixture()
        val id = "orphan_dir"
        val dir = File(f.root, id).apply { assertTrue(mkdirs()) }
        val unconfirmed = File(dir, RawOutput.DNG.fileName).apply { writeBytes(original) }

        f.queue.onForeground()
        f.pump()

        val recorded = f.readUnrecoverable(id)
        assertNotNull(recorded)
        assertEquals(UnrecoverableCaptureReason.MISSING_RECEIPT, recorded!!.reason)
        assertEquals(0, f.rows.inserts)
        assertArrayEquals(original, unconfirmed.readBytes())

        val logsBefore = f.logs.size
        repeat(3) {
            f.queue.onForeground()
            f.pump()
        }
        assertEquals(logsBefore, f.logs.size)

        val factoryBeforeRestart = f.factoryCalls
        val restarted = f.restart()
        restarted.onForeground()
        f.pump()
        assertEquals(factoryBeforeRestart, f.factoryCalls)
        assertTrue(f.logs.any { it.startsWith("RAW_RECOVERY_SKIPPED_UNRECOVERABLE ") && "reason=missing_receipt" in it })
        assertArrayEquals(original, unconfirmed.readBytes())
    }

    @Test fun corruptOrOversizedReceiptIsMarkedUnrecoverableAndNeverPublished() {
        for (kind in listOf("corrupt", "oversized")) {
            val f = Fixture()
            val id = "receipt_$kind"
            val dir = File(f.root, id).apply { assertTrue(mkdirs()) }
            val raw = File(dir, RawOutput.DNG.fileName).apply { writeBytes(original) }
            if (kind == "corrupt") {
                f.receiptStorage(id).bytes = byteArrayOf(9, 8, 7, 6)
            } else {
                f.receiptStorage(id).readException = { JournalTooLargeException() }
            }

            f.queue.onForeground()
            f.pump()

            val recorded = f.readUnrecoverable(id)
            assertNotNull(recorded)
            assertEquals(UnrecoverableCaptureReason.CORRUPT_RECEIPT, recorded!!.reason)
            assertEquals(0, f.rows.inserts)
            assertArrayEquals(original, raw.readBytes())

            val logsBefore = f.logs.size
            repeat(3) {
                f.queue.onForeground()
                f.pump()
            }
            assertEquals(logsBefore, f.logs.size)
        }
    }

    @Test fun recordedFileMissingEmptyOrSizeChangedIsMarkedUnrecoverableAndPreserved() {
        for (mutation in listOf("missing", "empty", "changed")) {
            val f = Fixture()
            val id = "file_$mutation"
            val ticket = f.prepare(id, setOf(RawOutput.DNG, RawOutput.JPEG))
            f.streams().getValue(RawOutput.DNG).write(original)
            f.streams().getValue(RawOutput.JPEG).write(preview)
            f.queue.received(ticket, RawOutput.JPEG)
            f.queue.received(ticket, RawOutput.DNG)
            f.completion.runAll()
            f.main.runAll()
            f.handoff.clear()

            val target = f.rawFile(id)
            when (mutation) {
                "missing" -> assertTrue(target.delete())
                "empty" -> target.writeBytes(byteArrayOf())
                "changed" -> target.writeBytes(byteArrayOf(1, 2))
            }

            val restarted = f.restart()
            restarted.onForeground()
            f.pump()

            val recorded = f.readUnrecoverable(id)
            assertNotNull("Expected unrecoverable for $mutation", recorded)
            assertEquals(UnrecoverableCaptureReason.RECORDED_FILE_MISMATCH, recorded!!.reason)
            assertEquals(0, f.rows.inserts)
            assertArrayEquals(preview, File(File(f.root, id), RawOutput.JPEG.fileName).readBytes())
            if (mutation != "missing") assertTrue(target.exists())

            val logsBefore = f.logs.size
            repeat(3) {
                restarted.onForeground()
                f.pump()
            }
            assertEquals(logsBefore, f.logs.size)
            assertEquals(0, f.rows.inserts)
        }
    }

    @Test fun handoffJournalMismatchOrCorruptOrSidecarOnlyIsMarkedUnrecoverable() {
        for (kind in listOf("mismatch", "corrupt", "sidecar")) {
            val f = Fixture()
            val id = "handoff_$kind"
            val ticket = f.prepare(id)
            f.streams().getValue(RawOutput.DNG).write(original)
            f.queue.received(ticket, RawOutput.DNG)
            f.completion.runAll()
            f.main.runAll()
            f.handoff.clear()

            when (kind) {
                "mismatch" -> {
                    val wrongFp = OriginalFingerprint(original.size.toLong(), "f".repeat(64))
                    val mismatchedRecord = DngPublicationRecord(
                        DngPublicationTarget(id, "a".repeat(32)),
                        0,
                        wrongFp,
                        DngPublicationPhase.PREPARED,
                    )
                    f.publicationStorage(id).bytes = DngPublicationCodec.encode(mismatchedRecord)
                }
                "corrupt" -> {
                    f.publicationStorage(id).bytes = byteArrayOf(1, 2, 3, 4)
                }
                "sidecar" -> {
                    File(File(f.root, id), CaptureJournalFile.DNG_PUBLICATION.fileName + ".new").writeBytes(byteArrayOf(1))
                    f.publicationStorage(id).readException = { FileNotFoundException("Missing publication base") }
                }
            }

            val restarted = f.restart()
            restarted.onForeground()
            f.pump()

            val recorded = f.readUnrecoverable(id)
            assertNotNull("Expected unrecoverable for $kind", recorded)
            assertEquals(UnrecoverableCaptureReason.HANDOFF_JOURNAL_MISMATCH, recorded!!.reason)
            assertEquals(0, f.rows.inserts)
            assertArrayEquals(original, f.rawFile(id).readBytes())

            val logsBefore = f.logs.size
            repeat(3) {
                restarted.onForeground()
                f.pump()
            }
            assertEquals(logsBefore, f.logs.size)
        }
    }

    @Test fun unsupportedJournalVersionsAreLoggedIsolatedAndPreservedAcrossRestarts() {
        for (fixture in listOf("capture-v1", "capture-v2", "dng-v1")) {
            val f = Fixture()
            val id = "capture"
            val dir = File(f.root, id).apply { assertTrue(mkdirs()) }
            val dng = byteArrayOf(1, 2, 3)
            f.rawFile(id).writeBytes(dng)
            val fingerprint = OriginalFingerprint(3, "a".repeat(64))
            val receipt = CaptureReceipt(id, 1, setOf(RawOutput.DNG), mapOf(RawOutput.DNG to 3L),
                CaptureReceiptPhase.FILES_RECEIVED, fingerprint)
            val current = CaptureReceiptCodec.encode(receipt)
            f.receiptStorage(id).bytes = current
            val legacy = requireNotNull(javaClass.getResourceAsStream("/journal-golden/$fixture.bin"))
                .use { it.readBytes() }
            val isPublication = fixture == "dng-v1"
            val journal = if (isPublication) CaptureJournalFile.DNG_PUBLICATION else CaptureJournalFile.RECEIPT
            val storage = if (isPublication) f.publicationStorage(id) else f.receiptStorage(id)
            val journalFile = File(dir, journal.fileName).apply { writeBytes(legacy) }
            storage.bytes = legacy.copyOf()

            f.queue.onForeground()
            f.pump()

            val record = requireNotNull(f.readUnrecoverable(id))
            assertEquals(UnrecoverableCaptureReason.UNSUPPORTED_JOURNAL_VERSION, record.reason)
            assertEquals(UnrecoverableCaptureSource.RECOVERY, record.source)
            assertEquals(UnrecoverableCaptureSide.JOURNAL, record.side)
            assertEquals(0, record.retryCount)
            assertEquals(1, f.logs.count {
                it.startsWith("RAW_RECOVERY_UNRECOVERABLE ") && "reason=unsupported_journal_version" in it
            })

            val factories = f.factoryCalls
            f.restart().onForeground()
            f.pump()
            assertEquals(factories, f.factoryCalls)
            assertEquals(1, f.logs.count {
                it.startsWith("RAW_RECOVERY_SKIPPED_UNRECOVERABLE ") && "reason=unsupported_journal_version" in it
            })
            assertEquals(0, f.rows.inserts)
            assertArrayEquals(dng, f.rawFile(id).readBytes())
            assertArrayEquals(legacy, storage.bytes)
            assertArrayEquals(legacy, journalFile.readBytes())
        }
    }

    @Test fun transientRecoveryIoErrorIsNotMarkedUnrecoverableAndRecoversBeforeCap() {
        val f = Fixture()
        val id = "transient_recovery"
        val ticket = f.prepare(id)
        f.streams().getValue(RawOutput.DNG).write(original)
        f.queue.received(ticket, RawOutput.DNG)
        f.completion.runAll()
        f.main.runAll()
        f.handoff.clear()

        var remainingFailures = 3 // initial scan + 2 foreground retries (< default cap 5)
        f.receiptStorage(id).readException = {
            if (remainingFailures > 0) {
                remainingFailures--
                IOException("Transient storage hiccup")
            } else null
        }

        val restarted = f.restart()
        restarted.onForeground()
        f.pump()
        assertNull(f.readUnrecoverable(id))
        assertEquals(1, f.logs.count { it.startsWith("RAW_RECOVERY_HELD ") })
        assertEquals(0, f.rows.inserts)

        // Retry 1 and Retry 2 fail transiently, still not unrecoverable.
        repeat(2) {
            restarted.onForeground()
            f.pump()
            assertNull(f.readUnrecoverable(id))
            assertEquals(0, f.rows.inserts)
        }
        assertEquals(2, f.logs.count { it.startsWith("RAW_WRITER_HELD source=recovery side=journal ") })

        // Retry 3 succeeds and completes handoff to SHARED_ONLY.
        restarted.onForeground()
        f.pump()
        assertNull(f.readUnrecoverable(id))
        assertEquals(1, f.rows.inserts)
        assertFalse(f.rawFile(id).exists())
    }

    @Test fun permissionLikeFileNotFoundWhenReceiptBaseExistsIsNotClassifiedAsSidecarOnly() {
        val f = Fixture()
        val id = "perm_error"
        val ticket = f.prepare(id)
        f.streams().getValue(RawOutput.DNG).write(original)
        f.queue.received(ticket, RawOutput.DNG)
        f.completion.runAll()
        f.main.runAll()
        f.handoff.clear()

        // Create base receipt file on disk to simulate EACCES on an existing base file.
        val baseReceipt = File(File(f.root, id), CaptureJournalFile.RECEIPT.fileName).apply { writeBytes(byteArrayOf(1)) }
        var failOnce = true
        f.receiptStorage(id).readException = {
            if (failOnce) {
                failOnce = false
                FileNotFoundException("Permission denied")
            } else null
        }

        val restarted = f.restart()
        restarted.onForeground()
        f.pump()
        assertNull(f.readUnrecoverable(id))
        assertEquals(1, f.logs.count { it.startsWith("RAW_RECOVERY_HELD ") })
        assertTrue(baseReceipt.exists())

        // Clears on retry and publishes cleanly.
        restarted.onForeground()
        f.pump()
        assertNull(f.readUnrecoverable(id))
        assertEquals(1, f.rows.inserts)
    }

    @Test fun recoveryJournalTransientErrorsStopAtDefaultRetryCapAndPersistUnrecoverable() {
        assertEquals(5, RawCaptureQueue.DEFAULT_MAX_TERMINAL_RETRIES)
        val f = Fixture()
        val id = "persistent_transient"
        val ticket = f.prepare(id)
        f.streams().getValue(RawOutput.DNG).write(original)
        f.queue.received(ticket, RawOutput.DNG)
        f.completion.runAll()
        f.main.runAll()
        f.handoff.clear()

        f.receiptStorage(id).readException = { IOException("Persistent unreadable media") }

        val restarted = f.restart()
        // Initial scan failure (attempt 0).
        restarted.onForeground()
        f.pump()
        assertNull(f.readUnrecoverable(id))
        assertEquals(1, f.logs.count { it.startsWith("RAW_RECOVERY_HELD ") })
        assertEquals(0, f.logs.count { it.startsWith("RAW_WRITER_HELD ") })

        // Retries 1..4 stay below default cap (5).
        repeat(RawCaptureQueue.DEFAULT_MAX_TERMINAL_RETRIES - 1) {
            restarted.onForeground()
            f.pump()
            assertNull(f.readUnrecoverable(id))
        }
        assertEquals(4, f.logs.count { it.startsWith("RAW_WRITER_HELD source=recovery side=journal ") })

        // Retry 5 hits default cap -> stops retrying and records RETRY_CAP_EXCEEDED.
        restarted.onForeground()
        f.pump()
        assertEquals(5, f.logs.count { it.startsWith("RAW_WRITER_HELD source=recovery side=journal ") })
        val recorded = f.readUnrecoverable(id)
        assertNotNull(recorded)
        assertEquals(UnrecoverableCaptureReason.RETRY_CAP_EXCEEDED, recorded!!.reason)
        assertEquals(UnrecoverableCaptureSource.RECOVERY, recorded.source)
        assertEquals(UnrecoverableCaptureSide.JOURNAL, recorded.side)
        assertEquals(RawCaptureQueue.DEFAULT_MAX_TERMINAL_RETRIES, recorded.retryCount)
        assertEquals(1, f.logs.count { it.startsWith("RAW_RECOVERY_UNRECOVERABLE ") && "reason=retry_cap_exceeded" in it })
        assertEquals(0, f.rows.inserts)
        assertArrayEquals(original, f.rawFile(id).readBytes())

        // Subsequent foregrounds do not retry.
        val logsBefore = f.logs.size
        repeat(5) {
            restarted.onForeground()
            f.pump()
        }
        assertEquals(logsBefore, f.logs.size)

        // Subsequent process restart sees the persisted RETRY_CAP_EXCEEDED marker and skips recovery.
        val factoryBeforeRestart = f.factoryCalls
        val thirdProcess = f.restart()
        thirdProcess.onForeground()
        f.pump()
        assertEquals(factoryBeforeRestart, f.factoryCalls)
        assertTrue(f.logs.any { it.startsWith("RAW_RECOVERY_SKIPPED_UNRECOVERABLE ") && "reason=retry_cap_exceeded" in it })
        assertArrayEquals(original, f.rawFile(id).readBytes())
    }

    @Test fun writerSideCloseFailureRecoversBeforeCapAndCapsInProcessWithoutPoisoningDisk() {
        val f = Fixture(maxTerminalRetries = 3)
        // First: writer close fails once, succeeds on retry 1 -> confirmed DNG still hands off.
        f.closeFailuresRemaining["recover_writer"] = 2 // initial interrupt + 1st retry fail; 2nd retry succeeds
        val recovering = f.prepare("recover_writer", setOf(RawOutput.DNG, RawOutput.JPEG))
        f.streams().getValue(RawOutput.DNG).write(original)
        f.queue.received(recovering, RawOutput.DNG)
        f.completion.runAll()
        f.main.runAll()
        f.queue.interrupt(recovering)
        f.pump()
        assertEquals(1, f.logs.count { it.startsWith("RAW_WRITER_HELD source=capture side=writer capture=recover_writer ") })
        assertNull(f.readUnrecoverable("recover_writer"))
        assertEquals(0, f.rows.inserts) // Writer blocker still holds handoff while JPEG writer is open.

        f.queue.onForeground() // Retry 1 fails
        f.pump()
        assertEquals(0, f.rows.inserts)
        f.queue.onForeground() // Retry 2 succeeds -> writer released -> confirmed DNG hands off!
        f.pump()
        assertEquals(1, f.rows.inserts)
        assertFalse(f.rawFile("recover_writer").exists())
        assertNull(f.readUnrecoverable("recover_writer"))

        // Second: persistent writer close failure hits retry cap in-process.
        val f2 = Fixture(maxTerminalRetries = 3)
        f2.closeFailuresRemaining["stuck_writer"] = 100
        val stuck = f2.prepare("stuck_writer", setOf(RawOutput.DNG, RawOutput.JPEG))
        f2.streams().getValue(RawOutput.DNG).write(original)
        f2.queue.received(stuck, RawOutput.DNG)
        f2.completion.runAll()
        f2.main.runAll()
        f2.queue.interrupt(stuck)
        f2.pump()
        assertEquals(1, f2.logs.count { it.startsWith("RAW_WRITER_HELD source=capture side=writer capture=stuck_writer ") })

        repeat(3) {
            f2.queue.onForeground()
            f2.pump()
        }
        assertEquals(4, f2.logs.count { it.startsWith("RAW_WRITER_HELD source=capture side=writer capture=stuck_writer ") })
        assertEquals(1, f2.logs.count { it.startsWith("RAW_WRITER_RETRY_CAP source=capture side=writer capture=stuck_writer ") })
        assertNull(f2.readUnrecoverable("stuck_writer")) // Disk is NOT poisoned for writer-side in-process failure.
        assertFalse(stuck.writerReleased.get()) // Writer blocker stays held while stream is unreleased.
        assertEquals(0, f2.rows.inserts)

        // Further foregrounds in the same process stop retrying.
        val logsBefore = f2.logs.size
        repeat(3) {
            f2.queue.onForeground()
            f2.pump()
        }
        assertEquals(logsBefore, f2.logs.size)

        // After process restart (OS released the stuck FD), the confirmed DNG recovers and publishes cleanly.
        val restarted = f2.restart()
        restarted.onForeground()
        f2.pump()
        assertEquals(1, f2.rows.inserts)
        assertFalse(f2.rawFile("stuck_writer").exists())
    }

    @Test fun prepareFailureLeavingOrphanDirectoryIsIsolatedImmediately() {
        val f = Fixture()
        f.receiptStorage("prep_orphan").replaceException = { IOException("Disk full on receipt create") }

        f.queue.prepare("prep_orphan", setOf(RawOutput.DNG), f.observer)
        f.prepareIo.runAll()
        f.main.runAll()

        assertTrue(File(f.root, "prep_orphan").isDirectory)
        assertTrue(f.notices.last() is RawCaptureNotice.Failed)
        val recorded = f.readUnrecoverable("prep_orphan")
        assertNotNull(recorded)
        assertEquals(UnrecoverableCaptureReason.MISSING_RECEIPT, recorded!!.reason)
        assertEquals(UnrecoverableCaptureSource.CAPTURE, recorded.source)
        assertEquals(UnrecoverableCaptureSide.JOURNAL, recorded.side)

        val logsBefore = f.logs.size
        repeat(3) {
            f.queue.onForeground()
            f.pump()
        }
        assertEquals(logsBefore, f.logs.size)
        assertEquals(0, f.rows.inserts)
    }

    @Test fun handoffDeterministicFailureMarksCaptureUnrecoverableAndStopsFurtherHandoffs() {
        val f = Fixture()
        val id = "handoff_broken"
        val camera = f.queue.newCameraOwner() // Hold handoff until we mutate the file.
        val ticket = f.prepare(id)
        f.streams().getValue(RawOutput.DNG).write(original)
        f.queue.received(ticket, RawOutput.DNG)
        f.completion.runAll()
        f.main.runAll()
        assertEquals(0, f.rows.inserts)

        // Mutate recorded DNG size before handoff runs.
        f.rawFile(id).writeBytes(byteArrayOf(42))
        camera.update(false)
        f.pump()

        assertTrue(f.notices.any { it is RawCaptureNotice.Failed && it.stage == "shared" })
        val recorded = f.readUnrecoverable(id)
        assertNotNull(recorded)
        assertEquals(UnrecoverableCaptureReason.RECORDED_FILE_MISMATCH, recorded!!.reason)
        assertEquals(UnrecoverableCaptureSource.HANDOFF, recorded.source)
        assertEquals(0, f.rows.inserts)

        // Further foregrounds do not re-emit shared failures or retry.
        val noticesBefore = f.notices.size
        repeat(3) {
            f.queue.onForeground()
            f.pump()
        }
        assertEquals(noticesBefore, f.notices.size)
        assertEquals(0, f.rows.inserts)
    }

    @Test fun folderStatsBreakDownUnrecoverableAsSubsetOfIncompleteAcrossRestarts() {
        val f = Fixture(reportsDirectory = temporary.newFolder("reports"))
        fun statsLines() = f.logs.filter { it.startsWith("RAW_FOLDER_STATS ") }
        fun bytesUnder(dir: File): Long = dir.walk().filter { Files.isRegularFile(it.toPath(), LinkOption.NOFOLLOW_LINKS) }.sumOf { it.length() }

        // A capture fully handed off (SHARED_ONLY) in this process.
        val sharedId = "stats_shared"
        val ticket = f.prepare(sharedId, setOf(RawOutput.DNG, RawOutput.JPEG))
        f.streams().getValue(RawOutput.DNG).write(original)
        f.streams().getValue(RawOutput.JPEG).write(preview)
        f.queue.received(ticket, RawOutput.JPEG)
        f.queue.received(ticket, RawOutput.DNG)
        f.pump()
        assertEquals(1, f.rows.inserts)
        // An orphan directory classified unrecoverable by this process's recovery scan.
        val orphanId = "stats_orphan"
        val orphanDir = File(f.root, orphanId).apply { assertTrue(mkdirs()) }
        File(orphanDir, RawOutput.DNG.fileName).writeBytes(original)

        f.queue.onForeground()
        f.pump()

        assertNotNull(f.readUnrecoverable(orphanId))
        val orphanBytes = bytesUnder(orphanDir)
        val first = statsLines().single()
        assertTrue(first, first.contains(" folders=2 handoffComplete=1 handoffIncomplete=1 "))
        assertTrue(first, first.endsWith(" unrecoverable=1 unrecoverableBytes=$orphanBytes"))
        assertEquals(CaptureFolderStats.Incomplete(1, orphanBytes, 1, orphanBytes), f.queue.incompleteStorage.value)

        // The shared capture is cut off after handoff completed (recorded preview missing on restart),
        // and another folder carries a marker file that can no longer be read.
        val sharedDir = File(f.root, sharedId)
        assertTrue(File(sharedDir, RawOutput.JPEG.fileName).delete())
        val unreadableId = "stats_unreadable"
        val unreadableDir = File(f.root, unreadableId).apply { assertTrue(mkdirs()) }
        File(unreadableDir, RawOutput.DNG.fileName).writeBytes(original)
        File(unreadableDir, CaptureJournalFile.UNRECOVERABLE.fileName).writeBytes(byteArrayOf(9, 9, 9))
        f.unrecoverableStorage(unreadableId).readException = { IOException("Synthetic unreadable marker") }

        val restarted = f.restart()
        restarted.onForeground()
        f.pump()

        // The orphan is now counted via its marker (skip path) without constructing a session.
        assertEquals(UnrecoverableCaptureReason.RECORDED_FILE_MISMATCH, f.readUnrecoverable(sharedId)!!.reason)
        assertTrue(f.logs.any { it.startsWith("RAW_RECOVERY_SKIPPED_UNRECOVERABLE ") && "capture=$orphanId" in it })
        val expected = bytesUnder(orphanDir) + bytesUnder(sharedDir) + bytesUnder(unreadableDir)
        val second = statsLines().last()
        assertTrue(second, second.contains(" folders=3 handoffComplete=0 handoffIncomplete=3 "))
        assertTrue(second, second.endsWith(" unrecoverable=3 unrecoverableBytes=$expected"))
        assertEquals(CaptureFolderStats.Incomplete(3, expected, 3, expected), restarted.incompleteStorage.value)

        // Stats lines never carry capture identifiers or paths.
        statsLines().forEach { line ->
            listOf(sharedId, orphanId, unreadableId, f.root.path).forEach { assertFalse(line, it in line) }
        }
        // Nothing was deleted or moved by the stats pass.
        assertArrayEquals(original, File(orphanDir, RawOutput.DNG.fileName).readBytes())
        assertArrayEquals(original, File(unreadableDir, RawOutput.DNG.fileName).readBytes())
    }

    private class Manual : Executor {
        private val actions = ArrayDeque<Runnable>()
        override fun execute(command: Runnable) { actions.addLast(command) }
        val pending get() = actions.isNotEmpty()
        fun runAll() { var count = 0; while (actions.isNotEmpty()) { check(count++ < 200); actions.removeFirst().run() } }
        fun clear() = actions.clear()
    }

    private inner class Fixture(
        private val maxTerminalRetries: Int = RawCaptureQueue.DEFAULT_MAX_TERMINAL_RETRIES,
        private val reportsDirectory: File? = null,
    ) {
        val root = temporary.newFolder()
        val prepareIo = Manual()
        val completion = Manual()
        val handoff = Manual()
        val main = Manual()
        val receipts = mutableMapOf<String, FaultyMemory>()
        val publications = mutableMapOf<String, FaultyMemory>()
        val unrecoverables = mutableMapOf<String, FaultyMemory>()
        val closeFailuresRemaining = mutableMapOf<String, Int>()
        val rows = Rows()
        val logs = mutableListOf<String>()
        var factoryCalls = 0
        val notices = mutableListOf<RawCaptureNotice>()
        val observer = RawCaptureObserver { _, notice -> notices += notice }
        var queue = newQueue()
        var foreground = queue.newCameraOwner().apply { foreground(true); update(false) }

        fun receiptStorage(id: String) = receipts.getOrPut(id) { FaultyMemory() }
        fun publicationStorage(id: String) = publications.getOrPut(id) { FaultyMemory() }
        fun unrecoverableStorage(id: String) = unrecoverables.getOrPut(id) { FaultyMemory() }
        fun readUnrecoverable(id: String): UnrecoverableCaptureRecord? =
            UnrecoverableCaptureJournal(id, unrecoverableStorage(id)).read()

        fun newQueue(): RawCaptureQueue = RawCaptureQueue(
            root = root,
            sessionFactory = { id ->
                factoryCalls++
                RawCaptureSession(
                    RawCaptureStore(
                        root,
                        id,
                        receiptStorage(id),
                        openNewOutput = { file -> openOutput(id, file) },
                    ),
                    DngPublicationJournal(id, publicationStorage(id)),
                    rows,
                )
            },
            prepareIo = prepareIo,
            completionIo = completion,
            handoffIo = handoff,
            main = main,
            report = { logs += it },
            unrecoverableStorageFactory = { id -> unrecoverableStorage(id) },
            maxTerminalRetries = maxTerminalRetries,
            reportsDirectory = reportsDirectory,
        )

        fun restart(): RawCaptureQueue {
            prepareIo.clear()
            completion.clear()
            handoff.clear()
            main.clear()
            queue = newQueue()
            foreground = queue.newCameraOwner().apply { foreground(true); update(false) }
            return queue
        }

        private fun openOutput(id: String, file: File): OutputStream {
            val stream = Files.newOutputStream(
                file.toPath(),
                StandardOpenOption.CREATE_NEW,
                StandardOpenOption.WRITE,
                LinkOption.NOFOLLOW_LINKS,
            )
            return object : FilterOutputStream(stream) {
                override fun close() {
                    if (file.name == RawOutput.JPEG.fileName) {
                        val remaining = closeFailuresRemaining[id] ?: 0
                        if (remaining > 0) {
                            closeFailuresRemaining[id] = remaining - 1
                            throw IOException("Synthetic writer close failure")
                        }
                    }
                    out.close()
                }
            }
        }

        fun prepare(id: String, expected: Set<RawOutput> = setOf(RawOutput.DNG)): RawCaptureTicket {
            val ticket = queue.prepare(id, expected, observer)
            prepareIo.runAll()
            main.runAll()
            return ticket
        }

        fun streams() = (notices.last() as RawCaptureNotice.Prepared).outputs
        fun rawFile(id: String) = File(File(root, id), RawOutput.DNG.fileName)

        fun pump() {
            repeat(30) {
                prepareIo.runAll()
                completion.runAll()
                main.runAll()
                handoff.runAll()
                main.runAll()
                if (!prepareIo.pending && !completion.pending && !handoff.pending && !main.pending) return
            }
            error("Queue did not quiesce")
        }
    }

    private class FaultyMemory : AtomicJournalStorage {
        var bytes: ByteArray? = null
        var readException: () -> Exception? = { null }
        var replaceException: () -> Exception? = { null }

        override fun read(maxBytes: Int): ByteArray? {
            readException()?.let { throw it }
            return bytes?.copyOf()
        }

        override fun replace(contents: ByteArray) {
            replaceException()?.let { throw it }
            bytes = contents.copyOf()
        }
    }

    private class Rows : DngHandoffRows {
        var inserts = 0
        private var bytes = byteArrayOf()
        private var row: DngPendingRow? = null

        override fun insert(target: DngPublicationTarget): String {
            inserts++
            val uri = "content://media/external_primary/images/media/17"
            row = DngPendingRow(uri, target.displayName, target.volume, target.relativePath, target.mimeType, true, true, false)
            return uri
        }

        override fun inspect(uri: String) = row
        override fun find(target: DngPublicationTarget) = listOfNotNull(row)
        override fun openRead(target: DngPublicationTarget, uri: String, pending: Boolean, inspected: DngPendingRow?) = ByteArrayInputStream(bytes)
        override fun openOutput(target: DngPublicationTarget, uri: String, inspected: DngPendingRow?) = object : ByteArrayOutputStream() {
            override fun close() { bytes = toByteArray(); super.close() }
        }

        override fun publish(target: DngPublicationTarget, uri: String, inspected: DngPendingRow?) {
            row = row!!.copy(pending = false)
        }
    }
}
