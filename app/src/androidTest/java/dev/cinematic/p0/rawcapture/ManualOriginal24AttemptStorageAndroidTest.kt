package dev.cinematic.p0.rawcapture

import android.os.Build
import android.util.AtomicFile
import androidx.test.platform.app.InstrumentationRegistry
import dev.cinematic.p0.jpegrender.original.Original24Request
import java.io.File
import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

/** Real AtomicFile on fresh private synthetic fixtures; never edits a product capture directory. */
class ManualOriginal24AttemptStorageAndroidTest {
    @Test fun unfinishedReplacementCannotConsumeCleanProofAndCommittedStartedCannotRestoreIt() {
        val root = fixture()
        val source = SharedOriginalReference("content://synthetic/durable/1", OriginalFingerprint(3, "a".repeat(64)), OriginalGrant.APP_OWNED)
        val request = Original24Request(ManualOriginal24Requests.identity(source), 1, source, .65)
        fun store(kind: CaptureJournalFile) = AndroidAtomicJournalStorage(root, request.captureId, kind)
        val intent = store(CaptureJournalFile.MANUAL_REQUEST)
        intent.replace(ManualOriginal24RequestCodec.encode(request))
        val journal = ManualOriginal24AttemptJournal(request, store(CaptureJournalFile.MANUAL_ATTEMPT), intent)
        val clean = journal.confirmCancellation(journal.start(null))
        val started = clean.copy(attempt = 2, phase = ManualOriginal24AttemptPhase.STARTED)
        val atomic = AtomicFile(CaptureJournalPaths.journalFile(root, request.captureId, CaptureJournalFile.MANUAL_ATTEMPT))
        // Emulate a writer lost before finishWrite. No producer could pass the required readback.
        atomic.startWrite().use { it.write(ManualOriginal24AttemptCodec.encode(started)); it.fd.sync() }
        assertEquals(clean, ManualOriginal24AttemptJournal(request, store(CaptureJournalFile.MANUAL_ATTEMPT), intent).read())
        val reader = ManualOriginal24AttemptJournal(request, store(CaptureJournalFile.MANUAL_ATTEMPT), intent)
        assertEquals(started, reader.start(clean))
        assertEquals(started, ManualOriginal24AttemptJournal(request, store(CaptureJournalFile.MANUAL_ATTEMPT), intent).read())
        assertArrayEquals(ManualOriginal24RequestCodec.encode(request), intent.read(ManualOriginal24RequestCodec.MAX_BYTES))
    }

    @Test fun beforeCommitAfterCommitAndReadbackFailuresPreserveTheExactDurableOutcome() {
        for (phase in listOf("start", "clean", "retry")) for (fault in listOf("before", "after", "readback")) {
            val root = fixture()
            val source = SharedOriginalReference("content://synthetic/durable/2", OriginalFingerprint(3, "b".repeat(64)), OriginalGrant.APP_OWNED)
            val request = Original24Request(ManualOriginal24Requests.identity(source), 1, source, .65)
            val intent = AndroidAtomicJournalStorage(root, request.captureId, CaptureJournalFile.MANUAL_REQUEST)
            intent.replace(ManualOriginal24RequestCodec.encode(request))
            val actual = AndroidAtomicJournalStorage(root, request.captureId, CaptureJournalFile.MANUAL_ATTEMPT)
            var armed = false; var wrote = false
            val failing = object : AtomicJournalStorage {
                override fun read(maxBytes: Int): ByteArray? {
                    if (armed && wrote && fault == "readback") throw IOException("readback")
                    return actual.read(maxBytes)
                }
                override fun replace(contents: ByteArray) {
                    if (armed && fault == "before") throw IOException("before")
                    actual.replace(contents)
                    if (armed) { wrote = true; if (fault == "after") throw IOException("after") }
                }
            }
            val journal = ManualOriginal24AttemptJournal(request, failing, intent)
            val prior = if (phase != "start") journal.start(null) else null
            val clean = if (phase == "retry") journal.confirmCancellation(prior!!) else null
            armed = true
            assertThrows(IOException::class.java) {
                if (phase == "clean") journal.confirmCancellation(prior!!) else journal.start(clean)
            }
            assertThrows(IOException::class.java) { journal.read() }
            val record = ManualOriginal24AttemptJournal(request, actual, intent).read()
            assertEquals(when (phase) {
                "start" -> if (fault == "before") null else ManualOriginal24AttemptPhase.STARTED
                "clean" -> if (fault == "before") ManualOriginal24AttemptPhase.STARTED else ManualOriginal24AttemptPhase.CANCELLED_CLEAN
                else -> if (fault == "before") ManualOriginal24AttemptPhase.CANCELLED_CLEAN else ManualOriginal24AttemptPhase.STARTED
            }, record?.phase)
        }
    }

    private fun fixture(): File {
        check(InstrumentationRegistry.getArguments().getString("isolated") == "true")
        check(Build.HARDWARE in setOf("ranchu", "goldfish"))
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        return File(app.cacheDir, "durable-attempt-fixture-${java.util.UUID.randomUUID()}").also { check(it.mkdirs()) }
    }
}
