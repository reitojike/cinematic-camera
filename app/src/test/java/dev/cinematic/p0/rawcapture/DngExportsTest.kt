package dev.cinematic.p0.rawcapture

import androidx.compose.runtime.saveable.SaverScope
import dev.cinematic.p0.exportSelectionSaver
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.Executor
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DngExportsTest {
    @get:Rule val temp = TemporaryFolder()
    private val admission = RawHandoffAdmission()
    private var owner = ExportState.IDLE
    private val original = byteArrayOf(1, 2, 3)
    private val dir by lazy { temp.newFolder("shot") }
    private val dng get() = dir.resolve("original.dng")

    private fun setup(): DngExports {
        dng.writeBytes(original)
        dir.resolve("receipt.bin").writeBytes(CaptureReceiptCodec.encode(CaptureReceipt(
            "shot", 1, setOf(RawOutput.DNG), mapOf(RawOutput.DNG to 3L), CaptureReceiptPhase.FILES_RECEIVED)))
        return DngExports(temp.root, admission, {}, {}) { owner }
    }

    private fun restored(entry: ExportEntry): ExportEntry {
        val scope = object : SaverScope {
            override fun canBeSaved(value: Any) = value is Long || value is String || value is Boolean
        }
        val saved = with(exportSelectionSaver) { checkNotNull(scope.save(entry)) }
        return checkNotNull(exportSelectionSaver.restore(saved)).also { assertEquals(entry, it) }
    }

    private fun restartedQueue(work: ArrayDeque<Runnable>): Pair<RawCaptureQueue, ExportEntry> {
        val previous = setup()
        owner = ExportState.UNRECOVERABLE
        dir.resolve("unrecoverable.bin").writeBytes(UnrecoverableCaptureCodec.encode(UnrecoverableCaptureRecord(
            "shot", UnrecoverableCaptureReason.RETRY_CAP_EXCEEDED, UnrecoverableCaptureSource.HANDOFF,
            UnrecoverableCaptureSide.JOURNAL, "IOException", 5)))
        val entry = restored(previous.list().single())
        val direct = Executor { it.run() }
        val queue = RawCaptureQueue(temp.root, { error("復旧不能マーカーあり") },
            direct, direct, direct, direct, recoveryIo = Executor { work.addLast(it) },
            unrecoverableStorageFactory = { ReadOnlyCaptureJournal(temp.root, it, CaptureJournalFile.UNRECOVERABLE) })
        return queue to entry
    }

    @Test fun restoredResultWaitsForDirectoryRecoveryBeforeCopy() = runBlocking {
        val pending = ArrayDeque<Runnable>()
        val (queue, entry) = restartedQueue(pending)
        val out = ByteArrayOutputStream()
        var inspecting = false
        val result = launch(start = CoroutineStart.UNDISPATCHED) {
            queue.dngExports.awaitRecovery(entry.id)
            inspecting = true
            queue.dngExports.copyToNewDocument(entry, { out }, { out.toByteArray().inputStream() },
                { fail("正常な保存先を破棄した") }, resuming = true)
        }
        assertFalse(inspecting)
        queue.onForeground()
        pending.removeFirst().run() // スキャンのみ。ticket はまだ BUSY。
        yield()
        assertFalse(inspecting)
        assertEquals(0, out.size())
        while (pending.isNotEmpty()) pending.removeFirst().run()
        withTimeout(5000) { result.join() }
        assertTrue(inspecting)
        assertArrayEquals(original, out.toByteArray())
    }

    @Test fun restoredCopyVerifiesWrittenDestinationWithoutReopeningOutput() {
        val exports = setup()
        val entry = restored(exports.list().single())
        fun resume(bytes: ByteArray) = exports.copyToNewDocument(entry,
            { throw AssertionError("書き込み済みの保存先を開いた") }, { bytes.inputStream() },
            { fail("空でない保存先を破棄した") }, resuming = true)

        resume(original)
        assertThrows(IOException::class.java) { resume(original.copyOf(1)) }
        assertThrows(IOException::class.java) { resume(byteArrayOf(3, 2, 1)) }
        owner = ExportState.BUSY
        assertThrows(IllegalStateException::class.java) { resume(original) }
    }

    @Test fun firstWriteFailureDiscardsEmptyDocument() = checkWriteFailure(0)

    @Test fun partialWriteFailurePreservesDocument() = checkWriteFailure(1)

    private fun checkWriteFailure(bytesWritten: Int) {
        val exports = setup()
        val entry = exports.list().single()
        val failure = IOException("write")
        var closed = false
        val out = object : ByteArrayOutputStream() {
            override fun write(buffer: ByteArray, offset: Int, length: Int) {
                super.write(buffer, offset, bytesWritten)
                throw failure
            }
            override fun close() { closed = true }
        }
        var discarded = false
        val thrown = assertThrows(IOException::class.java) {
            exports.copyToNewDocument(entry, { out }, {
                assertTrue(closed)
                out.toByteArray().inputStream()
            }, { discarded = true })
        }
        assertSame(failure, thrown)
        assertArrayEquals(original.copyOf(bytesWritten), out.toByteArray())
        assertEquals(bytesWritten == 0, discarded)
        assertArrayEquals(original, dng.readBytes())
    }

    @Test fun rejectedRestoredResultDiscardsNewEmptyDocumentWithoutOpeningOutput() {
        val exports = setup()
        val entry = restored(exports.list().single())
        val destination = temp.newFile("result.dng")
        dng.writeBytes(byteArrayOf(3, 2, 1))
        assertThrows(IllegalStateException::class.java) {
            exports.copyToNewDocument(entry, { throw AssertionError("保存先を開いた") },
                { destination.inputStream() }, { destination.delete() }, resuming = true)
        }
        assertFalse(destination.exists())
        assertArrayEquals(byteArrayOf(3, 2, 1), dng.readBytes())
    }

    @Test fun rejectedResultPreservesNonEmptyDestination() {
        val exports = setup()
        val entry = restored(exports.list().single())
        owner = ExportState.BUSY
        assertThrows(IllegalStateException::class.java) {
            exports.copyToNewDocument(entry, { throw AssertionError("保存先を開いた") },
                { original.inputStream() }, { fail("空でない保存先を破棄した") })
        }
    }

    @Test fun restartedQueueWaitsForRegistrationAndRecoveryBeforeCopy() = checkRestartedCopy()

    @Test fun restartedQueueRejectsChangedRevisionAfterRecovery() = checkRestartedCopy {
        dir.resolve("receipt.bin").writeBytes(CaptureReceiptCodec.encode(CaptureReceipt(
            "shot", 2, setOf(RawOutput.DNG), mapOf(RawOutput.DNG to 3L), CaptureReceiptPhase.FILES_RECEIVED)))
    }

    @Test fun restartedQueueRejectsChangedFingerprintAfterRecovery() = checkRestartedCopy {
        dng.writeBytes(byteArrayOf(3, 2, 1))
    }

    private fun checkRestartedCopy(change: (() -> Unit)? = null) = runBlocking {
        val work = ArrayDeque<Runnable>()
        val (queue, entry) = restartedQueue(work)
        val exports = queue.dngExports
        val out = ByteArrayOutputStream()
        var opened = false
        val result = async {
            exports.awaitRecovery(entry.id)
            runCatching {
                exports.copy(entry, { opened = true; out }, { out.toByteArray().inputStream() })
            }
        }
        fun assertWaiting() {
            assertEquals(ExportState.BUSY, exports.list().single().owner)
            assertFalse(result.isCompleted)
            assertFalse(opened)
        }
        yield()
        assertWaiting()
        queue.onForeground()
        work.removeFirst().run() // 登録だけを完了
        yield()
        assertWaiting()
        change?.invoke()
        work.removeFirst().run() // 対象の復旧を完了
        val copied = withTimeout(5000) { result.await() }
        if (change == null) {
            copied.getOrThrow()
            assertArrayEquals(original, out.toByteArray())
        } else {
            assertTrue(copied.exceptionOrNull() is IllegalStateException)
            assertFalse(opened)
        }
    }

    @Test fun restoredSelectionCopiesAndVerifiesOriginal() {
        val exports = setup()
        val entry = restored(exports.list().single())
        val out = ByteArrayOutputStream()
        var verified = false
        exports.copy(entry, { out }, { verified = true; out.toByteArray().inputStream() })
        assertTrue(verified)
        assertArrayEquals(original, out.toByteArray())
    }

    private fun assertRejected(exports: DngExports, entry: ExportEntry) {
        assertThrows(IllegalStateException::class.java) {
            exports.copy(restored(entry), { throw AssertionError("保存先を開いた") },
                { throw AssertionError("保存先を読み戻した") })
        }
    }

    @Test fun restoredSelectionRejectsNewRevisionWithSameOriginal() {
        val exports = setup()
        val entry = exports.list().single()
        dir.resolve("receipt.bin").writeBytes(CaptureReceiptCodec.encode(CaptureReceipt(
            "shot", 2, setOf(RawOutput.DNG), mapOf(RawOutput.DNG to 3L), CaptureReceiptPhase.FILES_RECEIVED)))
        assertEquals(entry.copy(revision = 2L), exports.list().single())
        assertRejected(exports, entry)
    }

    @Test fun restoredSelectionRejectsNewDigestWithSameSizeAndRevision() {
        val exports = setup()
        val entry = exports.list().single()
        dng.writeBytes(byteArrayOf(3, 2, 1))
        val current = exports.list().single()
        assertNotEquals(entry.fingerprint, current.fingerprint)
        assertEquals(entry.copy(fingerprint = current.fingerprint), current)
        assertRejected(exports, entry)
    }

    @Test fun restoredSelectionRejectsOwnerChangeEvenWithSameUnrecoverableMarker() {
        val exports = setup()
        dir.resolve("unrecoverable.bin").writeBytes(UnrecoverableCaptureCodec.encode(UnrecoverableCaptureRecord(
            "shot", UnrecoverableCaptureReason.RETRY_CAP_EXCEEDED, UnrecoverableCaptureSource.HANDOFF,
            UnrecoverableCaptureSide.JOURNAL, "IOException", 5)))
        val entry = exports.list().single()
        owner = ExportState.UNRECOVERABLE
        assertEquals(entry.copy(owner = owner), exports.list().single())
        assertRejected(exports, entry)
    }

    @Test fun activeWriterAndUnknownOwnerCannotExport() {
        val ticket = RawCaptureTicket("shot", Any(), admission.newBlocker(), null)
        assertFalse(ticket.exportIdle())
        ticket.terminal = true
        assertFalse(ticket.exportIdle())
        ticket.writerReleased.set(true)
        assertTrue(ticket.exportIdle())
        val exports = setup()
        val selected = exports.list().single()
        owner = ExportState.BUSY
        assertNotNull(exports.list().single().problem)
        var opened = false
        assertTrue(runCatching { exports.copy(selected, { opened = true; ByteArrayOutputStream() },
            { original.inputStream() }) }.isFailure)
        assertFalse(opened)
        owner = ExportState.COMPLETE
        assertTrue(exports.list().isEmpty())
    }

    @Test fun missingChangedAndRedirectedFilesAreBlocked() {
        val exports = setup()
        dng.writeBytes(byteArrayOf(1))
        assertTrue(exports.list().single().problem!!.contains("サイズ"))
        assertTrue(dng.delete())
        assertNotNull(exports.list().single().problem)
        java.nio.file.Files.createSymbolicLink(dng.toPath(), dir.resolve("receipt.bin").toPath())
        assertNotNull(exports.list().single().problem)
    }

    @Test fun unrecoverableCopyClosesBeforeReadBackAndPreservesFolder() {
        val exports = setup()
        owner = ExportState.UNRECOVERABLE
        dir.resolve("unrecoverable.bin").writeBytes(UnrecoverableCaptureCodec.encode(UnrecoverableCaptureRecord(
            "shot", UnrecoverableCaptureReason.RETRY_CAP_EXCEEDED, UnrecoverableCaptureSource.HANDOFF,
            UnrecoverableCaptureSide.JOURNAL, "IOException", 5)))
        val entry = exports.list().single()
        assertEquals("再試行上限", entry.reason)
        assertTrue(entry.unrecoverable)
        assertEquals(dir.listFiles()!!.sumOf { it.length() }, entry.bytes)
        var closed = false
        val out = object : ByteArrayOutputStream() { override fun close() { closed = true } }
        exports.copy(entry, { out }, { assertTrue(closed); out.toByteArray().inputStream() })
        assertArrayEquals(original, out.toByteArray())
        assertArrayEquals(original, dng.readBytes())
    }

    @Test fun closeFailureAndDifferentReadBackNeverSucceed() {
        val exports = setup()
        val entry = exports.list().single()
        val before = dir.listFiles()!!.associate { it.name to it.readBytes().toList() }
        val bad = object : ByteArrayOutputStream() { override fun close() { throw IOException() } }
        assertTrue(runCatching { exports.copy(entry, { bad }, { original.inputStream() }) }.exceptionOrNull() is IOException)
        assertTrue(runCatching { exports.copy(entry, { ByteArrayOutputStream() },
            { byteArrayOf(3, 2, 1).inputStream() }) }.exceptionOrNull() is DngContentChanged)
        assertEquals(before, dir.listFiles()!!.associate { it.name to it.readBytes().toList() })
        assertNotNull(admission.tryStart())
    }

    @Test fun sameLengthReplacementIsRejectedBeforeOpeningDestination() {
        val exports = setup()
        val selected = exports.list().single()
        dng.writeBytes(byteArrayOf(3, 2, 1))
        var opened = false
        assertTrue(runCatching { exports.copy(selected, { opened = true; ByteArrayOutputStream() },
            { original.inputStream() }) }.isFailure)
        assertFalse(opened)
        dir.resolve("receipt.bin").writeBytes(CaptureReceiptCodec.encode(CaptureReceipt(
            "shot", 2, setOf(RawOutput.DNG), mapOf(RawOutput.DNG to 3L),
            CaptureReceiptPhase.FILES_RECEIVED, checkNotNull(selected.fingerprint))))
        assertTrue(exports.list().single().problem!!.contains("内容"))
    }

    @Test fun capturingReceiptAndMissingReceiptBlockExportEvenWithDng() {
        val exports = setup()
        val receipt = dir.resolve("receipt.bin")
        receipt.writeBytes(CaptureReceiptCodec.encode(CaptureReceipt(
            "shot", 1, setOf(RawOutput.DNG, RawOutput.JPEG), mapOf(RawOutput.DNG to 3L),
            CaptureReceiptPhase.CAPTURING)))
        assertTrue(exports.list().single().problem!!.contains("撮影中"))
        assertTrue(receipt.delete())
        assertTrue(exports.list().single().problem!!.contains("レシート"))
    }

    @Test fun handoffAndExportCannotOverlap() {
        val exports = setup()
        val entry = exports.list().single()
        val active = checkNotNull(admission.tryStart())
        assertNull(admission.reserveExport())
        admission.completeAfterResourcesClosed(active)
        exports.copy(entry, { assertNull(admission.tryStart()); ByteArrayOutputStream() },
            { assertNull(admission.tryStart()); original.inputStream() })
        assertNotNull(admission.tryStart())
    }

    @Test fun corruptPublicationCannotBeTreatedAsAbsent() {
        val exports = setup()
        dir.resolve(CaptureJournalFile.DNG_PUBLICATION.fileName).writeBytes(byteArrayOf(0))
        assertTrue(exports.list().single().problem!!.contains("引き渡し記録"))
    }
}
