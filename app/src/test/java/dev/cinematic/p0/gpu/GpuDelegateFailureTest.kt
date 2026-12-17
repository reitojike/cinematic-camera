package dev.cinematic.p0.gpu

import dev.cinematic.p0.gpu.analysis.GpuQuantileWorkspace
import dev.cinematic.p0.gpu.analysis.HistogramRanks
import dev.cinematic.p0.gpu.r7.R7ToneCache
import org.junit.Assert.assertNull
import java.nio.Buffer
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test

class GpuDelegateFailureTest {
    private val calls = mutableListOf<String>()
    private val context = RecordingResourceContext(calls)
    private val programs = RecordingProgramOperations(calls)
    private val library = ShaderLibrary(context, ShaderSource({ "#version 320 es\nvoid main() {}" }), programs)
    private val textures = RecordingTextureOperations(calls)
    private val ssbo = RecordingSsboOperations(calls)
    private val execution = RecordingExecutionContext(context, textures, ssbo)
    private val ledger = GpuMemoryLedger()

    private val compileCalls = listOf(
        "current", "current",
        "createShader VERTEX", "compileShader 1", "shaderCompiled 1",
        "createShader FRAGMENT", "compileShader 2", "shaderCompiled 2",
    )
    private val linkCalls = compileCalls + listOf("createProgram", "linkProgram 3 [1, 2]", "programLinked 3")
    private val deleteShaders = listOf("deleteShader 1", "deleteShader 2")
    private val framebufferCalls = listOf("current", "generateFramebuffer", "attach 5 4", "framebufferComplete")
    private val histogramStorageCalls = listOf(
        "current", "generateBuffers 1 [7]", "bindBuffer 7", "allocateDynamicRead 1048576",
        "checkGl allocate histogram storage",
    )
    private val histogramClearCalls = histogramStorageCalls +
        listOf("bindBuffer 7", "updateBuffer 0 262144", "checkGl clear histogram")

    @Test fun toneCacheBypassesDiagnosticsAndReleasesInvalidatedLeases() {
        val preview = RecordingExecutionContext(context, textures, ssbo, maxTextureSize = 1024)
        GpuTexturePool(preview, ledger).use { pool ->
            pool.acquire(preview, ledger, 1024, 768, GpuTexture.Format.RGBA32F).use { input ->
                val cache = R7ToneCache()
                val baseline = ledger.allocatedBytes
                fun retain(): GpuTexture = input.createSibling().also { tone ->
                    cache.retain(input, 0.0, tone)
                    assertSame(tone, cache.lookup(input, 0.0, false, false, false))
                }
                fun miss(recompute: Boolean = false, stage: Boolean = false, smooth: Boolean = false,
                    warmth: Double = 0.0, source: GpuTexture = input) {
                    val tone = retain()
                    assertNull(cache.lookup(source, warmth, recompute, stage, smooth))
                    assertThrows(IllegalStateException::class.java) { tone.requireOpen() }
                    input.requireOpen()
                }
                miss(recompute = true)
                miss(stage = true)
                miss(smooth = true)
                miss(warmth = 1.0)
                assertEquals(12L * 1024 * 1024, ledger.peakAllocatedBytes - baseline)
                input.createSibling().use { miss(source = it) }
                val last = retain()
                cache.close()
                cache.close()
                assertThrows(IllegalStateException::class.java) { last.requireOpen() }
            }
        }
        assertEquals(0L, ledger.allocatedBytes)
        assertEquals(0, ledger.textureCount)
    }

    @Test fun compileFailureDeletesBothShadersAndRetriesFromCreation() {
        programs.failingShader = 2
        repeat(2) {
            assertFailure("Shader compile failed: test.frag\ncompile log") { library.fragment("test.frag") }
        }
        val attempt = compileCalls + "shaderInfoLog 2" + deleteShaders
        assertEquals(attempt + attempt, calls)
    }

    @Test fun linkFailureDeletesShadersThenProgramAndDoesNotCache() {
        programs.linked = false
        repeat(2) {
            assertFailure("Shader link failed: test.frag\nlink log") { library.fragment("test.frag") }
        }
        val attempt = linkCalls + "programInfoLog 3" + deleteShaders + "deleteProgram 3"
        assertEquals(attempt + attempt, calls)
    }

    @Test fun programGlErrorPropagatesAndDeletesShadersThenProgram() {
        val failure = IllegalStateException("compile/link test.frag failed: GL 0x502")
        context.glFailure = failure
        val thrown = assertThrows(IllegalStateException::class.java) { library.fragment("test.frag") }
        assertSame(failure, thrown)
        assertEquals(linkCalls + "checkGl compile/link test.frag" + deleteShaders + "deleteProgram 3", calls)
    }

    @Test fun zeroProgramDeletesOnlyShaders() {
        programs.program = 0
        assertFailure("glCreateProgram failed: test.frag") { library.fragment("test.frag") }
        assertEquals(compileCalls + "createProgram" + deleteShaders, calls)
    }

    @Test fun successfulProgramIsCachedAndUniformLookupUsesOperations() {
        library.use {
            val program = it.fragment("test.frag")
            assertEquals(3, program.id)
            assertFalse(program.compute)
            assertSame(program, it.fragment("test.frag"))
            assertEquals(6, it.uniformLocation(program.id, "uInput"))
            assertEquals(6, program.uniformLocation("uInput"))
            assertEquals(
                linkCalls + "checkGl compile/link test.frag" + deleteShaders +
                    listOf(
                        "current", "current", // Initial cache insertion and program.id.
                        "current", "current", // Cached fragment lookup.
                        "current", "current", "current", "uniformLocation 3 uInput",
                        "current", // Cached uniform lookup still checks the context.
                    ),
                calls,
            )
        }
    }

    @Test fun zeroFramebufferIsDeletedAndRetried() {
        textures.framebuffer = 0
        val storage = storage()
        calls.clear()
        repeat(2) {
            assertFailure("glGenFramebuffers failed") { storage.framebufferId }
        }
        val attempt = listOf("current", "generateFramebuffer", "deleteFramebuffer 0")
        assertEquals(attempt + attempt, calls)
    }

    @Test fun incompleteFramebufferIsDeletedAndRetried() {
        textures.complete = false
        val storage = storage()
        calls.clear()
        repeat(2) {
            assertFailure("RGBA8 cannot be attached to a complete FBO") { storage.framebufferId }
        }
        val attempt = framebufferCalls + "deleteFramebuffer 5"
        assertEquals(attempt + attempt, calls)
    }

    @Test fun framebufferGlErrorPropagatesAndDeletesFramebuffer() {
        val storage = storage()
        calls.clear()
        val failure = IllegalStateException("create framebuffer failed: GL 0x502")
        context.glFailure = failure
        assertSame(failure, assertThrows(IllegalStateException::class.java) { storage.framebufferId })
        assertEquals(framebufferCalls + listOf("checkGl create framebuffer", "deleteFramebuffer 5"), calls)

        context.glFailure = null
        calls.clear()
        assertEquals(5, storage.framebufferId)
        assertEquals(framebufferCalls + "checkGl create framebuffer", calls)
    }

    @Test fun allocationGlErrorPropagatesAndReleasesTextureAndLedgerReservation() {
        val failure = IllegalStateException("allocate RGBA8 texture failed: GL 0x502")
        context.glFailure = failure
        assertSame(failure, assertThrows(IllegalStateException::class.java) { storage() })
        assertEquals(
            listOf(
                "current", "generateTexture", "allocateTexture 4", "checkGl allocate RGBA8 texture",
                "ownerThread", "releaseResource", "deleteTexture 4",
            ),
            calls,
        )
        assertEquals(0L, ledger.allocatedBytes)
        assertEquals(0, ledger.textureCount)
        assertEquals(16L, ledger.peakAllocatedBytes)
    }

    @Test fun successfulFramebufferIsGeneratedOnce() {
        val storage = storage()
        calls.clear()
        assertEquals(5, storage.framebufferId)
        assertEquals(5, storage.framebufferId)
        assertEquals(framebufferCalls + listOf("checkGl create framebuffer", "current"), calls)
    }

    @Test fun uploadChecksCurrentContextBetweenPreparationAndTransferAndPropagatesGlError() {
        val storage = storage()
        calls.clear()
        val data = ByteBuffer.allocateDirect(16)
        val currentFailure = IllegalStateException("EGL context is not current")
        context.currentFailure = currentFailure
        assertSame(currentFailure, assertThrows(IllegalStateException::class.java) { storage.upload(data) })
        assertEquals(listOf("prepareTextureUpload", "current"), calls)

        calls.clear()
        context.currentFailure = null
        val glFailure = IllegalStateException("upload texture failed: GL 0x502")
        context.glFailure = glFailure
        assertSame(glFailure, assertThrows(IllegalStateException::class.java) { storage.upload(data) })
        assertEquals(listOf("prepareTextureUpload", "current", "uploadTexture 4", "checkGl upload texture"), calls)
    }

    @Test fun zeroSsboBufferNameIsRetriedFromGeneration() {
        ssbo.generatedName = 0
        val workspace = GpuQuantileWorkspace(execution)
        repeat(2) {
            assertFailure("Cannot allocate histogram buffer") { workspace.clear(HistogramRanks.BINS) }
        }
        val attempt = listOf("current", "generateBuffers 1 [0]")
        assertEquals(attempt + attempt, calls)

        ssbo.generatedName = 7
        workspace.clear(HistogramRanks.BINS)
        assertEquals(attempt + attempt + histogramClearCalls, calls)
        assertEquals(1, workspace.allocations)
    }

    @Test fun ssboStorageGlErrorDeletesBufferAndRetries() {
        val workspace = GpuQuantileWorkspace(execution)
        val failure = IllegalStateException("allocate histogram storage failed: GL 0x502")
        context.glFailure = failure
        val thrown = assertThrows(IllegalStateException::class.java) { workspace.clear(HistogramRanks.BINS) }
        assertSame(failure, thrown)
        val attempt = histogramStorageCalls + listOf("releaseResource", "deleteBuffers 1 [7]")
        assertEquals(attempt, calls)

        context.glFailure = null
        workspace.clear(HistogramRanks.BINS)
        assertEquals(attempt + histogramClearCalls, calls)
        assertEquals(1, workspace.allocations)
    }

    private fun storage() = GpuTexture.Storage(execution, ledger, 2, 2, GpuTexture.Format.RGBA8)

    private fun assertFailure(message: String, block: () -> Unit) {
        assertEquals(message, assertThrows(IllegalStateException::class.java) { block() }.message)
    }

    private class RecordingResourceContext(private val calls: MutableList<String>) : GpuResourceContext {
        var currentFailure: IllegalStateException? = null
        var glFailure: IllegalStateException? = null

        override val syncOperations: GpuSyncOperations
            get() = error("Unexpected sync operations lookup")

        override fun requireOwnerThread() {
            calls += "ownerThread"
        }

        override fun requireCurrent() {
            calls += "current"
            currentFailure?.let { throw it }
        }

        override fun checkGl(operation: String) {
            calls += "checkGl $operation"
            glFailure?.let { throw it }
        }

        override fun releaseResource(block: () -> Unit) {
            calls += "releaseResource"
            block()
        }
    }

    private class RecordingExecutionContext(
        context: GpuResourceContext,
        override val textureOperations: GpuTextureOperations,
        override val ssboOperations: GpuSsboOperations,
        maxTextureSize: Int = 16,
    ) : GpuExecutionContext, GpuResourceContext by context {
        override val syncOperations: GpuSyncOperations
            get() = error("Unexpected sync operations lookup")
        override val pixelTransferOperations: GpuPixelTransferOperations
            get() = error("Unexpected pixel transfer operations lookup")
        override fun capabilities(): GlCapabilities.Result = error("Unexpected capabilities lookup")
        override fun shaders(): ShaderLibrary = error("Unexpected shader library lookup")
        override fun passes(): PassGraph = error("Unexpected pass graph lookup")
        override val limits = GpuLimits(maxTextureSize, 0, 0, 0, 0, 0)
        override val passOperations: GpuPassOperations
            get() = error("Unexpected pass operations lookup")
    }

    private class RecordingProgramOperations(private val calls: MutableList<String>) : GpuProgramOperations {
        var failingShader: Int? = null
        var linked = true
        var program = 3

        override fun createShader(stage: GpuShaderStage): Int {
            calls += "createShader $stage"
            return stage.ordinal + 1
        }

        override fun compileShader(shader: Int, source: String) {
            calls += "compileShader $shader"
        }

        override fun shaderCompiled(shader: Int): Boolean {
            calls += "shaderCompiled $shader"
            return shader != failingShader
        }

        override fun shaderInfoLog(shader: Int): String {
            calls += "shaderInfoLog $shader"
            return "compile log"
        }

        override fun createProgram(): Int {
            calls += "createProgram"
            return program
        }

        override fun linkProgram(program: Int, shaders: List<Int>) {
            calls += "linkProgram $program $shaders"
        }

        override fun programLinked(program: Int): Boolean {
            calls += "programLinked $program"
            return linked
        }

        override fun programInfoLog(program: Int): String {
            calls += "programInfoLog $program"
            return "link log"
        }

        override fun uniformLocation(program: Int, name: String): Int {
            calls += "uniformLocation $program $name"
            return 6
        }

        override fun deleteShader(shader: Int) {
            calls += "deleteShader $shader"
        }

        override fun deleteProgram(program: Int) {
            calls += "deleteProgram $program"
        }
    }

    private class RecordingTextureOperations(private val calls: MutableList<String>) : GpuTextureOperations {
        var framebuffer = 5
        var complete = true

        override fun generateTexture(): Int {
            calls += "generateTexture"
            return 4
        }

        override fun allocateTexture(texture: Int, width: Int, height: Int, format: GpuTexture.Format) {
            calls += "allocateTexture $texture"
        }

        override fun prepareTextureUpload() {
            calls += "prepareTextureUpload"
        }

        override fun uploadTexture(texture: Int, width: Int, height: Int, format: GpuTexture.Format, data: Buffer) {
            calls += "uploadTexture $texture"
        }

        override fun generateFramebuffer(): Int {
            calls += "generateFramebuffer"
            return framebuffer
        }

        override fun attachFramebufferTexture(framebuffer: Int, texture: Int) {
            calls += "attach $framebuffer $texture"
        }

        override fun framebufferComplete(): Boolean {
            calls += "framebufferComplete"
            return complete
        }

        override fun deleteFramebuffer(framebuffer: Int) {
            calls += "deleteFramebuffer $framebuffer"
        }

        override fun deleteTexture(texture: Int) {
            calls += "deleteTexture $texture"
        }
    }

    private class RecordingSsboOperations(private val calls: MutableList<String>) : GpuSsboOperations {
        var generatedName = 7
        var mapReturnsNull = false
        var mapped: ByteBuffer? = null
        var unmapResult = true

        override fun generateBuffers(count: Int, names: IntArray) {
            for (index in names.indices) {
                names[index] = if (generatedName == 0) 0 else generatedName + index
            }
            calls += "generateBuffers $count ${names.toList()}"
        }

        override fun bindBuffer(name: Int) {
            calls += "bindBuffer $name"
        }

        override fun bindBufferBase(binding: Int, name: Int) {
            calls += "bindBufferBase $binding $name"
        }

        override fun allocateDynamicRead(bytes: Int, data: ByteBuffer?) {
            calls += "allocateDynamicRead $bytes"
        }

        override fun updateBuffer(offset: Int, bytes: Int, data: ByteBuffer) {
            calls += "updateBuffer $offset $bytes"
        }

        override fun mapRead(offset: Int, bytes: Int): ByteBuffer? {
            calls += "mapRead $offset $bytes"
            if (mapReturnsNull) return null
            return mapped ?: ByteBuffer.allocateDirect(bytes).order(ByteOrder.nativeOrder())
        }

        override fun unmapBuffer(): Boolean {
            calls += "unmapBuffer"
            return unmapResult
        }

        override fun deleteBuffers(count: Int, names: IntArray) {
            calls += "deleteBuffers $count ${names.toList()}"
        }
    }
}
