package dev.cinematic.p0.rawcapture

import java.io.File
import java.io.IOException
import java.util.ArrayDeque
import java.util.concurrent.Executor
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The product startup task runs Original24 scratch recovery as the first serial IO task and never
 * reads develop journals. Leftover journals of the removed automatic path (including v1) and of the
 * retired 1024 manual/private-trial path neither hold startup nor manual-original saves, and stay
 * byte-for-byte untouched on disk.
 */
class AndroidManualDevelopQueueStartupTest {
    @get:Rule val temporary = TemporaryFolder()
    private val source = SharedOriginalReference("content://example.test/source", OriginalFingerprint(4, "0".repeat(64)), OriginalGrant.USER_SELECTED)

    private fun file(root: File, path: String, data: ByteArray): File = File(root, path).also {
        check(requireNotNull(it.parentFile).let { parent -> parent.isDirectory || parent.mkdirs() }); it.writeBytes(data)
    }
    private fun golden(name: String): ByteArray =
        requireNotNull(javaClass.getResourceAsStream("/journal-golden/$name.bin")) { "Missing golden $name" }.use { it.readBytes() }

    @Test fun leftoverDevelopJournalsDoNotHoldStartupOrManualOriginalIo() {
        val root = temporary.newFolder()
        val leftovers = listOf(
            file(root, "raw-captures/capture/renders/1/auto-develop.bin", golden("auto-v1")),
            file(root, "raw-captures/capture/renders/2/auto-develop.bin", golden("auto-v3")),
            file(root, "raw-captures/other/renders/1/auto-develop.bin", golden("auto-corrupt")),
            file(root, "raw-captures/other/renders/1/auto-develop.bin.new", byteArrayOf(1, 2, 3)),
            // A request record of the removed 1024 manual/private-trial path (same frozen v2 layout).
            file(root, "raw-captures/retired_manual/manual-request.bin", golden("auto-v2-manual")),
        )
        val before = leftovers.map { it.readBytes() }
        val workspace = "raw-captures/${ManualOriginal24Requests.identity(source)}/renders/1/original-work"
        file(root, "$workspace/raster-0.f32", byteArrayOf(0))
        val io = ManualExecutor()
        val queue = ManualDevelopQueue(io, ManualDevelopCoordinator())
        val order = mutableListOf<String>()
        val startup = queue.restore { AndroidManualDevelopQueue.startupTask(root).also { order += "startup" } }
        val save = queue.manualOriginalIo {
            order += "manual-original"
            assertFalse("Scratch recovery precedes later saves", File(root, workspace).exists())
            "saved"
        }
        io.drain()
        assertEquals(Unit, startup.join())
        assertEquals("saved", save.join())
        assertEquals(listOf("startup", "manual-original"), order)
        assertEquals(before.map { it.toList() }, leftovers.map { it.readBytes().toList() })
    }

    @Test fun scratchRecoveryFailureStillHoldsLaterManualOriginalIo() {
        val root = temporary.newFolder()
        file(root, "raw-captures/${ManualOriginal24Requests.identity(source)}/renders/not-a-generation/x", byteArrayOf(0))
        val io = ManualExecutor()
        val queue = ManualDevelopQueue(io, ManualDevelopCoordinator())
        val startup = queue.restore { AndroidManualDevelopQueue.startupTask(root) }
        var ran = false
        val save = queue.manualOriginalIo { ran = true }
        io.drain()
        assertTrue(startup.isCompletedExceptionally)
        assertTrue(save.isCompletedExceptionally)
        assertFalse(ran)
        val failure = assertThrows(Exception::class.java) { startup.join() }
        assertTrue(failure.cause is IOException)
    }

    private class ManualExecutor : Executor {
        private val tasks = ArrayDeque<Runnable>()
        override fun execute(command: Runnable) { tasks.addLast(command) }
        fun drain() {
            var count = 0
            while (tasks.isNotEmpty()) { check(++count < 100) { "Unexpected automatic retry loop" }; tasks.removeFirst().run() }
        }
    }
}
