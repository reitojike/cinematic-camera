package dev.cinematic.p0.rawcapture

import java.io.IOException
import java.util.ArrayDeque
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test

/** Serial IO owner, startup task and interactive restore. There is no automatic submission entry. */
class AutoDevelopQueueTest {
    private val source = SharedOriginalReference("content://test/original/1",
        OriginalFingerprint(3, "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"), OriginalGrant.APP_OWNED)
    private fun request(schema: String = "stage-clear-bounded-jpeg-v1") =
        ManualDevelopRequests(source, MemoryStorage()).prepare(RenderRecipeSnapshot(schema, "fixed"))
    private val allowed = AutoDevelopConditions(true, false, false, false, true, true, true, true)

    @Test fun processRestoreChangesOnlyUnacknowledgedRenderingToExplicitRetry() {
        val f = Fixture()
        val request = request()
        f.journal(request).prepare(request)
        val old = f.journal(request).start(0)
        val restored = f.queue.restore(listOf(request))
        f.queue.updateConditions(allowed)
        f.io.drain()
        assertFalse(restored.isCompletedExceptionally)
        assertEquals(AutoJobPhase.RETRYABLE, f.journal(request).read()!!.phase)
        assertEquals(old.attemptId, f.journal(request).read()!!.attemptId)
        assertEquals(0, f.starts.get())
        val duplicateRestore = f.queue.restore(listOf(request))
        f.io.drain()
        assertTrue(duplicateRestore.isCompletedExceptionally)
    }

    @Test fun failedRestoreKeepsLaterIoHeldAndLeavesOlderRecordsUntouched() {
        val f = Fixture()
        val old = request()
        val current = old.copy(generation = old.generation + 1)
        f.journal(old).prepare(old); f.journal(current).prepare(current)
        f.corrupt(current)
        val restored = f.queue.restore(listOf(old, current))
        var ran = false
        val io = f.queue.manualOriginalIo { ran = true }
        f.queue.updateConditions(allowed)
        f.io.drain()
        assertTrue(restored.isCompletedExceptionally)
        assertTrue(io.isCompletedExceptionally)
        assertFalse(ran)
        assertEquals(0, f.starts.get())
        assertEquals(AutoJobPhase.QUEUED, f.journal(old).read()!!.phase)
    }

    @Test fun startupTaskRunsOnIoBeforeLaterManualOriginalIoAndOnlyOnce() {
        val f = Fixture()
        val order = mutableListOf<String>()
        val restored = f.queue.restore { order += "startup"; emptyList() }
        assertTrue(order.isEmpty())
        val io = f.queue.manualOriginalIo { order += "manual-original"; "saved" }
        f.io.drain()
        assertEquals(listOf("startup", "manual-original"), order)
        assertFalse(restored.isCompletedExceptionally)
        assertEquals("saved", io.join())
        val second = f.queue.restore { error("A live owner must not rerun startup") }
        f.io.drain()
        assertTrue(second.isCompletedExceptionally)
        assertEquals(0, f.starts.get())
    }

    @Test fun startupFailureKeepsLaterManualOriginalIoAndInteractiveAllocationHeld() {
        val f = Fixture()
        val restored = f.queue.restore { throw IOException("Synthetic startup failure") }
        var ran = false
        val io = f.queue.manualOriginalIo { ran = true }
        var allocated = false
        val manual = f.queue.preparePrivateTrial("capture") { allocated = true; error("Must not allocate") }
        f.queue.updateConditions(allowed)
        f.io.drain()
        assertTrue(restored.isCompletedExceptionally)
        assertTrue(io.isCompletedExceptionally)
        assertTrue(manual.isCompletedExceptionally)
        assertFalse(ran)
        assertFalse(allocated)
        assertEquals(0, f.starts.get())
    }

    @Test fun restoredManualAndPrivateTrialNeverAutomaticallyRenderOrPublish() {
        listOf("stage-clear-bounded-jpeg-v1", "stage-clear-private-no-face-trial-v1").forEach { schema ->
            listOf(false, true).forEach { rendered ->
                val f = Fixture()
                val request = request(schema)
                val journal = f.journal(request)
                journal.prepare(request)
                val output = AutoRenderReceipt(request, JpegOutputDescription(16, 12, 1, "sRGB", 3),
                    if (request.boundedTrial) RenderedFaceState.NOT_RUN else RenderedFaceState.VERIFIED_NONE,
                    if (request.boundedTrial) RenderedExposureState.DIAGNOSTIC else RenderedExposureState.SUPPORTED)
                if (rendered) { journal.start(0); journal.rendered(1, request.source.fingerprint, output) }
                val before = journal.read()
                f.queue.restore { listOf(request) }
                f.queue.updateConditions(allowed)
                f.io.drain()
                assertEquals(before, journal.read())
                assertEquals(0, f.starts.get())
                assertEquals(if (rendered) AutoJobPhase.RENDERED else AutoJobPhase.QUEUED, journal.read()!!.phase)
            }
        }
    }

    private class ManualExecutor : Executor {
        private val tasks = ArrayDeque<Runnable>()
        override fun execute(command: Runnable) { tasks.addLast(command) }
        fun drain() {
            var count = 0
            while (tasks.isNotEmpty()) { check(++count < 100) { "Unexpected automatic retry loop" }; tasks.removeFirst().run() }
        }
    }
    private class MemoryStorage : AtomicJournalStorage {
        var bytes: ByteArray? = null
        override fun read(maxBytes: Int) = bytes?.clone()
        override fun replace(contents: ByteArray) { bytes = contents.clone() }
    }
    private inner class Fixture {
        val io = ManualExecutor()
        val starts = AtomicInteger()
        private val storage = mutableMapOf<Pair<String, Long>, MemoryStorage>()
        fun corrupt(request: AutoDevelopRequest) {
            val bytes = storage.getValue(request.captureId to request.generation).bytes!!
            bytes[8] = (bytes[8].toInt() xor 1).toByte()
        }
        fun journal(request: AutoDevelopRequest) = AutoDevelopJournal(request.captureId, request.generation,
            storage.getOrPut(request.captureId to request.generation) { MemoryStorage() })
        val queue = AutoDevelopQueue(io, AutoDevelopCoordinator(), ::journal, { request -> object : AutoDevelopBackend {
            override val hasUnreleasedResources get() = false
            override fun releaseResources() {}
            override fun supports(request: AutoDevelopRequest) = true
            override fun verifyOriginal(request: AutoDevelopRequest, shouldStop: () -> Boolean) {}
            override fun createAttempt(request: AutoDevelopRequest, attemptId: String) = object : AutoRenderAttempt {
                override fun render(shouldStop: () -> Boolean): AutoRenderOutput {
                    starts.incrementAndGet()
                    throw IOException("Restored interactive jobs must not render without their typed entry")
                }
                override fun close() {}
            }
            override fun inspect(request: AutoDevelopRequest, attemptId: String, shouldStop: () -> Boolean) =
                JpegInspection(JpegOutputDescription(16, 12, 1, "sRGB", 3), request.source.fingerprint)
            override fun publication(record: AutoDevelopRecord, isCurrent: () -> Boolean) = object : AutoDevelopPublication {
                override val hasUnreleasedResources = false
                override fun releaseResources() {}
                override fun advance(shouldStop: () -> Boolean) = JpegPublicationPhase.PUBLISHED
            }
        } }, cancellationIo = Executor { it.run() }) // No native work in this deterministic queue fixture.
    }
}
