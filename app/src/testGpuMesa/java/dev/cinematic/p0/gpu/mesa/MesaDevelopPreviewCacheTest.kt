package dev.cinematic.p0.gpu.mesa

import dev.cinematic.p0.gpu.*
import dev.cinematic.p0.gpu.reference.GpuReferenceImages
import dev.cinematic.p0.raw.FaceMask
import dev.cinematic.p0.raw.LinearSrgbImage
import dev.cinematic.p0.raw.PhotoAdjustments
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import org.junit.Assert.*
import org.junit.Test

/** Same-context GLES copy, picture lifetime and render-count checks, not device latency evidence. */
class MesaDevelopPreviewCacheTest {
    private val target = object : GpuPreviewTarget {}
    private val original = GpuRenderParams(.5, PhotoAdjustments.NONE)
    private val fit = GpuDisplayOptions(false, 0)
    private val zoom = fit.copy(view = GpuPresentView(2f, 14f, -12f))

    @Test fun viewportChangesReuseOnlyTheMatchingPhotoAndCompleteParams() =
        MesaExecutionContext(fenceWaitTimeoutNanos = null).use { egl ->
            val ledger = GpuMemoryLedger()
            val presenter = RecordingPresenter(egl)
            var renders = 0
            val input = GpuReferenceImages.create(GpuReferenceImages.Kind.MIXED, GpuReferenceImages.Size(64, 48))
            DefaultStageClearGpu(egl, ledger, createPresenter = presenter::create, cachePreviewFrame = true) { texture, analysis ->
                val real = ConnectedStageClearGpuPipeline(texture, analysis)
                object : StageClearGpuPipeline {
                    override fun render(params: GpuRenderParams, tap: ((GpuStagePoint, GpuTexture) -> Unit)?,
                        consume: (GpuTexture, GpuDecisions) -> Unit) {
                        renders++
                        real.render(params, tap, consume)
                    }
                    override fun close() = real.close()
                }
            }.use { engine ->
                engine.openPhoto(input) { false }.use { photo ->
                    fun frame(params: GpuRenderParams, display: GpuDisplayOptions, expected: GpuPreviewWork): GpuFrameStats =
                        engine.renderPreview(photo, params, target, display).also {
                            assertEquals(expected, it.work)
                            assertEquals(display, presenter.options)
                        }
                    val first = frame(original, fit, GpuPreviewWork.DEVELOP)
                    val digest = presenter.digest
                    val allocated = ledger.allocatedBytes
                    repeat(4) { step ->
                        val display = zoom.copy(view = GpuPresentView(2f, step.toFloat(), -12f))
                        val next = frame(original, display, GpuPreviewWork.DISPLAY_ONLY)
                        assertEquals(first.decisions, next.decisions)
                        assertEquals(digest, presenter.digest)
                        assertEquals(allocated, ledger.allocatedBytes)
                    }
                    assertEquals(1, renders)
                    frame(original, zoom.copy(showBefore = true), GpuPreviewWork.BEFORE)
                    val beforeDigest = presenter.digest
                    assertNotEquals(digest, beforeDigest)
                    val values = listOf(original.copy(strength = .75), original.copy(adjustments = PhotoAdjustments(60.0, 0.0)),
                        original.copy(adjustments = PhotoAdjustments(0.0, 1.0)), original)
                    for ((index, params) in values.withIndex()) {
                        frame(params, zoom.copy(showBefore = true), GpuPreviewWork.BEFORE)
                        assertEquals(beforeDigest, presenter.digest)
                        assertEquals(index + 1, renders)
                        frame(params, zoom, GpuPreviewWork.DEVELOP)
                        val edited = presenter.digest
                        frame(params, fit, GpuPreviewWork.DISPLAY_ONLY)
                        assertEquals(edited, presenter.digest)
                        assertEquals(index + 2, renders)
                    }
                    assertEquals(digest, presenter.digest)
                    // Stage diagnostics remain an explicit fresh pipeline render, without
                    // mutating the existing preview snapshot or its params/decisions.
                    engine.observeStage(photo, values.first(), GpuStagePoint.SHOULDER) { _, _ -> }
                    assertEquals(6, renders)
                    frame(original, zoom, GpuPreviewWork.DISPLAY_ONLY)
                    assertEquals(digest, presenter.digest)
                    // An unsuccessful presenter must not let a subsequent request skip rendering.
                    presenter.fail = true
                    assertThrows(IllegalStateException::class.java) { engine.renderPreview(photo, original, target, fit) }
                    presenter.fail = false
                    frame(original, fit, GpuPreviewWork.DEVELOP)
                    assertEquals(7, renders)
                }
                assertReleased(ledger)
                // Same input and values but a different analysis are a different photo generation.
                engine.openPhoto(input, analysis = GpuPhotoAnalysis(1.0, 1f)) { false }.use { photo ->
                    assertEquals(GpuPreviewWork.DEVELOP, engine.renderPreview(photo, original, target, fit).work)
                    assertEquals(8, renders)
                }
                assertReleased(ledger)
            }
            assertReleased(ledger)
        }

    @Test fun normalCachedFrameMatchesFullRecomputeAtPreviewLimitsAndWithFaceGuard() =
        MesaExecutionContext(fenceWaitTimeoutNanos = null).use { egl ->
            val cases = listOf(
                Triple(1024, 768, false), Triple(768, 1024, false), Triple(1024, 576, false),
                Triple(886, 886, false), Triple(256, 256, true), Triple(1024, 768, true),
            )
            for ((width, height, guardCase) in cases) {
                val input = if (guardCase) LinearSrgbImage(width, height, FloatArray(width * height * 3) { .95f })
                    else GpuReferenceImages.create(GpuReferenceImages.Kind.MIXED, GpuReferenceImages.Size(width, height))
                val mask = if (guardCase) FaceMask(width, height, FloatArray(width * height) { 1f }) else null
                val analysis = if (mask != null) GpuPhotoAnalysis(2.0, .95f, guardMask = mask) else null
                val repeatedEdits = guardCase && width == 1024
                val baseline = renderSequence(egl, input, analysis, GpuFrameMode.FULL_RECOMPUTE, repeatedEdits)
                val actual = renderSequence(egl, input, analysis, GpuFrameMode.NORMAL, repeatedEdits)
                assertEquals("pixel/decision identity ${width}x$height", baseline, actual)
                if (guardCase) assertTrue("guard fixture must trigger", actual.first().second.faceCutFactor < 1.0)
            }
        }

    private fun renderSequence(egl: MesaExecutionContext, input: LinearSrgbImage, analysis: GpuPhotoAnalysis?,
        mode: GpuFrameMode, repeatedEdits: Boolean): List<Pair<String, GpuDecisions>> {
        val ledger = GpuMemoryLedger()
        val presenter = RecordingPresenter(egl)
        val seen = mutableListOf<Pair<String, GpuDecisions>>()
        DefaultStageClearGpu(egl, ledger, mode, createPresenter = presenter::create, cachePreviewFrame = true).use { engine ->
            engine.openPhoto(input, analysis = analysis) { false }.use { photo ->
                val frames = buildList {
                    addAll(listOf(fit, zoom, zoom.copy(showBefore = true), fit).map { original to it })
                    if (repeatedEdits) {
                        // At the maximum supported size with an active face guard, repeatedly
                        // replace the snapshot in the same pool, then reuse each exact new result.
                        for (params in listOf(original.copy(strength = .75),
                            original.copy(adjustments = PhotoAdjustments(60.0, 1.0)), original)) {
                            add(params to fit)
                            add(params to zoom)
                        }
                    }
                }
                var previousDevelopedParams: GpuRenderParams? = null
                for ((params, display) in frames) {
                    val stats = engine.renderPreview(photo, params, target, display)
                    val work = when {
                        display.showBefore -> GpuPreviewWork.BEFORE
                        mode == GpuFrameMode.FULL_RECOMPUTE || previousDevelopedParams != params -> GpuPreviewWork.DEVELOP
                        else -> GpuPreviewWork.DISPLAY_ONLY
                    }
                    assertEquals(work, stats.work)
                    if (!display.showBefore) previousDevelopedParams = params
                    seen += checkNotNull(presenter.digest) to stats.decisions
                }
                assertTrue(ledger.peakAllocatedBytes in 1..GpuMemoryLedger.PREVIEW_BUDGET)
                println("GPU_MESA_PREVIEW_CACHE ${input.width}x${input.height} mode=$mode guard=${analysis?.guardMask != null} repeatedEdits=$repeatedEdits peak=${ledger.peakAllocatedBytes}")
            }
            assertReleased(ledger)
        }
        assertReleased(ledger)
        return seen
    }

    private fun assertReleased(ledger: GpuMemoryLedger) {
        assertEquals(0L, ledger.allocatedBytes)
        assertEquals(0, ledger.textureCount)
    }

    private class RecordingPresenter(private val egl: GpuExecutionContext) {
        var options: GpuDisplayOptions? = null; private set
        var digest: String? = null; private set
        var fail = false

        fun create(target: GpuPreviewTarget, display: GpuDisplayOptions): GpuPreviewPresenter =
            object : GpuPreviewPresenter {
                override fun makeCurrent() = egl.requireCurrent()
                override fun present(image: GpuTexture) {
                    check(!fail) { "synthetic presenter failure" }
                    image.requireContext(egl)
                    val bytes = ByteBuffer.allocateDirect(image.width * image.height * 16).order(ByteOrder.nativeOrder())
                    GpuFence(egl).use { it.await(GpuFenceSite.DIAGNOSTIC_READ) }
                    egl.pixelTransferOperations.prepareReadback(image.framebufferId)
                    egl.pixelTransferOperations.readRgbaFloat(image.width, image.height, bytes.asFloatBuffer())
                    egl.checkGl("read preview cache test")
                    val sha = MessageDigest.getInstance("SHA-256")
                    sha.update(bytes)
                    digest = sha.digest().joinToString("") { "%02x".format(it) }
                    options = display
                }
            }
    }
}
