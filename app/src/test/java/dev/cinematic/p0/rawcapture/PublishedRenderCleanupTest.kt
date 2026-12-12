package dev.cinematic.p0.rawcapture

import java.io.File
import java.io.InputStream
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PublishedRenderCleanupTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun removesOnlyVerifiedPrivateJpegAndRepeatsSafely() {
        val f = Fixture()
        val output = f.output()
        val journal = f.journal()
        val protected = listOf("original.dng", "provisional.jpg", "receipt.bin",
            "renders/1/original-work/source.dng", "auto-attempts/1/renders/1/output.jpg", "reports/report.json")
            .map { name -> File(f.capture, name).apply { parentFile!!.mkdirs(); writeText("keep") } }
        assertEquals(PublishedRenderCleanup.Result(1, 1, f.bytes.size.toLong(), 0), f.scan())
        assertFalse(output.exists())
        assertArrayEquals(JpegPublicationCodec.encode(f.record()), journal.readBytes())
        protected.forEach { assertEquals("keep", it.readText()) }
        assertEquals(PublishedRenderCleanup.Result(0, 0, 0, 0), f.scan())
        assertTrue(output.parentFile!!.isDirectory)
    }

    @Test fun everyNonPublishedPhaseIsPreserved() {
        for (phase in JpegPublicationPhase.entries - JpegPublicationPhase.PUBLISHED) {
            val f = Fixture()
            val record = f.record().copy(phase = phase, uri = f.uri.takeUnless {
                phase in setOf(JpegPublicationPhase.PREPARED, JpegPublicationPhase.INSERTING)
            })
            f.journal().writeBytes(JpegPublicationCodec.encode(record))
            assertRetained(f)
            assertEquals(0, f.rowReads)
        }
    }

    @Test fun missingMismatchedOrPendingPublicRowsArePreserved() {
        for (change in listOf<(DngPendingRow) -> DngPendingRow?>(
            { null }, { it.copy(uri = "content://media/external_primary/images/media/99") },
            { it.copy(pending = true) }, { it.copy(displayName = "different.jpg") },
        )) {
            val f = Fixture()
            f.rowChange = change
            assertRetained(f)
        }
    }

    @Test fun sharedAndPrivateFingerprintsMustBothMatch() {
        val f = Fixture()
        f.shared = f.bytes.reversedArray()
        assertRetained(f)
        f.shared = f.bytes
        f.output().writeBytes(f.bytes.reversedArray())
        assertRetained(f)
    }

    @Test fun incompleteHandoffAndLiveOwnersArePreserved() {
        val f = Fixture()
        f.handoff = false
        assertRetained(f, checked = 0)
        f.handoff = true
        f.writerIdle = false
        assertRetained(f, checked = 0)
        f.writerIdle = true
        f.renderOwned = true
        assertRetained(f, checked = 0)
        f.renderOwned = false
        f.beforeDelete = { f.renderOwned = true }
        assertRetained(f)
    }

    @Test fun missingCorruptAndUnresolvedJournalsArePreservedWithoutRepairs() {
        val f = Fixture()
        assertTrue(f.journal().delete())
        assertRetained(f)
        f.journal().writeText("invalid")
        assertRetained(f)
        val base = f.journal()
        base.writeBytes(JpegPublicationCodec.encode(f.record()))
        val sidecar = File(base.path + ".bak").apply { writeText("backup") }
        assertRetained(f)
        assertEquals("backup", sidecar.readText())
        assertArrayEquals(JpegPublicationCodec.encode(f.record()), base.readBytes())
        assertEquals(0, f.rowReads)
    }

    @Test fun eightPerScanAndRetainedPrefixDoesNotStarveLaterCandidates() {
        val f = Fixture()
        for (generation in 2L..9L) f.add(generation)
        for (generation in 1L..8L) f.journal(generation).delete()
        assertEquals(PublishedRenderCleanup.Result(8, 0, 0, 8), f.scan())
        var ownershipChecks = 0
        assertEquals(PublishedRenderCleanup.Result(8, 1, f.bytes.size.toLong(), 7), f.scan {
            ownershipChecks++
            true
        })
        assertEquals(2, ownershipChecks) // Candidate enumeration and the final deletion check.
        assertFalse(f.output(9).exists())
        for (generation in 1L..8L) assertTrue(f.output(generation).exists())
    }

    @Test fun disappearingVerifiedFileIsIdempotent() {
        val f = Fixture()
        f.beforeDelete = { assertTrue(f.output().delete()) }
        assertEquals(PublishedRenderCleanup.Result(1, 0, 0, 0), f.scan())
        assertEquals(PublishedRenderCleanup.Result(0, 0, 0, 0), f.scan())
    }

    private fun assertRetained(f: Fixture, checked: Int = 1) {
        assertEquals(PublishedRenderCleanup.Result(checked, 0, 0, checked), f.scan())
        assertTrue(f.output().exists())
    }

    private inner class Fixture {
        val root = temporary.newFolder()
        val capture = File(root, "capture-1")
        val bytes = "synthetic JPEG".toByteArray()
        val uri = "content://media/external_primary/images/media/10"
        var handoff = true
        var writerIdle = true
        var renderOwned = false
        var shared = bytes
        var rowChange: (DngPendingRow) -> DngPendingRow? = { it }
        var beforeDelete: () -> Unit = {}
        var rowReads = 0
        private val fingerprint = DngContentVerifier.identify(bytes.size.toLong(), { bytes.inputStream() })
        private val rows = object : RenderedJpegRows {
            override fun inspect(uri: String): DngPendingRow? {
                rowReads++
                val target = record().target
                // Each synthetic generation supplies its own otherwise matching target metadata.
                val generation = uri.substringAfterLast('/').toLong() - 9
                val expected = target.copy(generation = generation)
                return rowChange(DngPendingRow(uri, expected.displayName, target.volume, target.relativePath,
                    target.mimeType, true, false))
            }
            override fun openRead(target: JpegPublicationTarget, uri: String, pending: Boolean, inspected: DngPendingRow?): InputStream =
                shared.inputStream()
            override fun insert(target: JpegPublicationTarget): String = error("Read-only")
            override fun find(target: JpegPublicationTarget): List<DngPendingRow> = error("Read-only")
            override fun openOutput(target: JpegPublicationTarget, uri: String, inspected: DngPendingRow?) = error("Read-only")
            override fun publish(target: JpegPublicationTarget, uri: String, inspected: DngPendingRow?) = error("Read-only")
        }
        private val cleanup = PublishedRenderCleanup(root, rows, { renderOwned }, { _, action ->
            beforeDelete()
            if (renderOwned) false else { action(); true }
        })

        init { add(1) }

        fun record(generation: Long = 1): JpegPublicationRecord {
            val target = JpegPublicationTarget(capture.name, generation, "a".repeat(32))
            val request = RenderedJpegRequest(capture.name, generation,
                SharedOriginalReference("content://test/original/1", fingerprint, OriginalGrant.APP_OWNED),
                RenderRecipeSnapshot("test-recipe-v1", "{}"),
                JpegOutputDescription(2, 2, 1, "sRGB", fingerprint.bytes))
            val render = CompletedRender(request, "test-renderer-v1", RenderedResultKind.COMPLETE_STAGE_CLEAR,
                RenderedFaceState.VERIFIED_NONE, RenderedExposureState.SUPPORTED)
            return JpegPublicationRecord(target, render, fingerprint, phase = JpegPublicationPhase.PUBLISHED,
                uri = uri.substringBeforeLast('/') + "/${generation + 9}")
        }

        fun add(generation: Long) {
            output(generation).apply { parentFile!!.mkdirs(); writeBytes(bytes) }
            journal(generation).writeBytes(JpegPublicationCodec.encode(record(generation)))
        }

        fun output(generation: Long = 1) = File(capture, "renders/$generation/output.jpg")
        fun journal(generation: Long = 1) = File(capture, "renders/$generation/jpeg-publication.bin")
        fun scan(isIdle: (String) -> Boolean = { writerIdle }) = cleanup.collect(listOf(capture), { handoff }, isIdle)
    }
}
