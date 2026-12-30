package dev.cinematic.p0.gpu

import android.graphics.PixelFormat
import android.media.ImageReader
import android.opengl.GLES32
import androidx.test.platform.app.InstrumentationRegistry
import dev.cinematic.p0.gpu.reference.GpuReferenceImages
import dev.cinematic.p0.raw.PhotoAdjustments
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.nio.ByteBuffer

/** Same real window presenter for fresh and cached frames. Synthetic, not Pixel timing evidence. */
class GpuDevelopPreviewCacheAndroidTest {
    @Before fun syntheticOnly() {
        check(InstrumentationRegistry.getArguments().getString("isolated") == "true")
        check(android.os.Build.HARDWARE in setOf("ranchu", "goldfish"))
    }

    @Test fun cachedPreviewDrawsSameWindowPixelsForFitZoomPanAndBefore() = GlThread().use { thread ->
        thread.call {
            EglContexts(thread, InstrumentationRegistry.getInstrumentation().targetContext.assets).use { egl ->
                GlCapabilities.inspect(egl).requireSupported()
                ImageReader.newInstance(80, 64, PixelFormat.RGBA_8888, 2).use { reader ->
                    egl.createWindowTarget(reader.surface).use { window ->
                        egl.makeCurrent(window)
                        val baseline = renderSequence(egl, window, GpuFrameMode.FULL_RECOMPUTE)
                        val cached = renderSequence(egl, window, GpuFrameMode.NORMAL)
                        assertEquals(baseline.size, cached.size)
                        baseline.zip(cached).forEachIndexed { index, (expected, actual) ->
                            assertArrayEquals("window pixels frame=$index", expected, actual)
                        }
                        assertFalse("zoom must change window pixels", cached[0].contentEquals(cached[1]))
                        assertFalse("pan must change window pixels", cached[1].contentEquals(cached[2]))
                        assertFalse("comparison must change window pixels", cached[2].contentEquals(cached[3]))
                        assertArrayEquals("comparison release restores same view", cached[2], cached[4])
                        assertArrayEquals("Fit restored", cached[0], cached[5])
                    }
                }
            }
        }
    }

    private fun renderSequence(egl: EglContexts, window: EglContexts.WindowTarget, mode: GpuFrameMode): List<ByteArray> {
        val ledger = GpuMemoryLedger()
        val input = GpuReferenceImages.create(GpuReferenceImages.Kind.MIXED, GpuReferenceImages.Size(64, 48))
        val params = GpuRenderParams(.5, PhotoAdjustments.NONE)
        val fit = GpuDisplayOptions(false, 0)
        val zoom = fit.copy(view = GpuPresentView(2f, 0f, 0f))
        val pan = fit.copy(view = GpuPresentView(2f, 15f, -10f))
        val target = StageClearGpuPreviewTarget(window, 80, 56, viewportY = 8)
        val frames = mutableListOf<ByteArray>()
        DefaultStageClearGpu(egl, ledger, mode, createPresenter = windowTestPresenter(egl, ledger), cachePreviewFrame = true).use { engine ->
            engine.openPhoto(input) { false }.use { photo ->
                for ((index, display) in listOf(fit, zoom, pan, pan.copy(showBefore = true), pan, fit).withIndex()) {
                    GLES32.glBindFramebuffer(GLES32.GL_FRAMEBUFFER, 0)
                    GLES32.glDisable(GLES32.GL_SCISSOR_TEST)
                    GLES32.glClearColor(0f, 0f, 0f, 1f)
                    GLES32.glClear(GLES32.GL_COLOR_BUFFER_BIT)
                    val stats = engine.renderPreview(photo, params, target, display)
                    val expected = when {
                        display.showBefore -> GpuPreviewWork.BEFORE
                        index == 0 || mode == GpuFrameMode.FULL_RECOMPUTE -> GpuPreviewWork.DEVELOP
                        else -> GpuPreviewWork.DISPLAY_ONLY
                    }
                    assertEquals(expected, stats.work)
                    val bytes = ByteBuffer.allocateDirect(80 * 64 * 4)
                    GLES32.glBindFramebuffer(GLES32.GL_FRAMEBUFFER, 0)
                    GLES32.glReadPixels(0, 0, 80, 64, GLES32.GL_RGBA, GLES32.GL_UNSIGNED_BYTE, bytes)
                    egl.checkGl("read cached preview window")
                    frames += ByteArray(bytes.capacity()) { bytes.get(it) }
                }
                assertTrue(ledger.peakAllocatedBytes <= GpuMemoryLedger.PREVIEW_BUDGET)
            }
        }
        assertEquals(0L, ledger.allocatedBytes)
        assertEquals(0, ledger.textureCount)
        return frames
    }
}
