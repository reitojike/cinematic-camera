package dev.cinematic.p0.rawcapture

import java.io.File
import java.nio.file.Files
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CaptureFolderStatsTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun aggregatesKnownLayoutsAndReportsWithoutIdentifiers() {
        val first = temporary.newFolder("private-first")
        val second = temporary.newFolder("private-second")
        val reports = temporary.newFolder("reports")
        first.file("provisional.jpg", 3)
        first.file("receipt.bin", 5)
        first.file("dng-publication.bin.bak", 7)
        first.file("renders/2/output.jpg", 11)
        first.file("renders/2/manual-request.bin.new", 13)
        first.file("renders/2/original-work/nested/scratch", 17)
        first.file("auto-attempts/attempt/renders/1/output.jpg", 19)
        second.file("original.dng", 23)
        reports.file("p0-report.txt", 29)
        reports.file("nested/ignored.txt", 31)
        Files.createSymbolicLink(File(second, "provisional.jpg").toPath(), File(first, "provisional.jpg").toPath())
        assertTrue(first.setLastModified(Instant.parse("2024-01-02T23:59:59Z").toEpochMilli()))
        assertTrue(second.setLastModified(Instant.parse("2024-01-03T00:00:00Z").toEpochMilli()))

        val stats = CaptureFolderStats.collect(listOf(first, second), reports) { it == first }

        assertEquals(CaptureFolderStats.Incomplete(1, 23), stats.incomplete())
        assertEquals(
            "RAW_FOLDER_STATS folders=2 handoffComplete=1 handoffIncomplete=1 dngBytes=23 provisionalBytes=3" +
                " journalBytes=25 oldestFolderDateUtc=2024-01-02 renderOutputs=1 renderBytes=11" +
                " autoAttemptOutputs=1 autoAttemptBytes=19 originalWorkDirs=1 originalWorkBytes=17" +
                " reportFiles=1 reportBytes=29 unrecoverable=0 unrecoverableBytes=0",
            stats.logLine(),
        )
    }

    @Test fun unrecoverableIsCountedOnlyInsideIncompleteWithoutIdentifiers() {
        val complete = temporary.newFolder("private-complete")
        val pending = temporary.newFolder("private-pending")
        val broken = temporary.newFolder("private-broken")
        val completeButFlagged = temporary.newFolder("private-complete-flagged")
        val reports = temporary.newFolder("reports")
        complete.file("original.dng", 2)
        pending.file("original.dng", 3)
        broken.file("original.dng", 5)
        broken.file("unrecoverable.bin", 7)
        broken.file("renders/1/output.jpg", 11)
        completeButFlagged.file("provisional.jpg", 13)

        val stats = CaptureFolderStats.collect(
            listOf(complete, pending, broken, completeButFlagged),
            reports,
            handoffComplete = { it == complete || it == completeButFlagged },
            unrecoverable = { it == broken || it == completeButFlagged },
        )

        // Existing incomplete count/bytes are unchanged; unrecoverable is a subset of them.
        assertEquals(CaptureFolderStats.Incomplete(2, 3L + 5 + 7 + 11, 1, 5L + 7 + 11), stats.incomplete())
        val line = stats.logLine()
        assertTrue(line, line.contains(" handoffIncomplete=2 "))
        assertTrue(line, line.endsWith(" unrecoverable=1 unrecoverableBytes=23"))
        assertFalse(line, line.contains("private-"))
        assertFalse(line, line.contains(temporary.root.path))
    }

    @Test fun defaultsToNoUnrecoverableWhenNoPredicateIsGiven() {
        val broken = temporary.newFolder("private-broken")
        broken.file("unrecoverable.bin", 7)

        val stats = CaptureFolderStats.collect(listOf(broken), temporary.newFolder("reports")) { false }

        assertEquals(CaptureFolderStats.Incomplete(1, 7, 0, 0), stats.incomplete())
        assertTrue(stats.logLine().endsWith(" unrecoverable=0 unrecoverableBytes=0"))
    }

    @Test fun onlySharedOnlyQualifiesAsCompletedHandoff() {
        assertEquals(listOf(DngPublicationPhase.SHARED_ONLY), DngPublicationPhase.entries.filter { it.isHandoffComplete() })
    }

    private fun File.file(relativePath: String, bytes: Int) {
        val file = File(this, relativePath)
        file.parentFile?.mkdirs()
        file.writeBytes(ByteArray(bytes))
    }
}
