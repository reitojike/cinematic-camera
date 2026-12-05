package dev.cinematic.p0.rawcapture

import java.io.File
import java.nio.file.Files
import java.time.Instant
import org.junit.Assert.assertEquals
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
                " reportFiles=1 reportBytes=29",
            stats.logLine(),
        )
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
