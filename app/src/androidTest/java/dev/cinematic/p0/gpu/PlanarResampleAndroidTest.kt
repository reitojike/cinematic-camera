package dev.cinematic.p0.gpu

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.cinematic.p0.gpu.diag.GpuStageTap
import dev.cinematic.p0.gpu.experimental.PlanarResample
import dev.cinematic.p0.gpu.reference.ImageDiff
import dev.cinematic.p0.gpu.resample.GpuResampleFilter
import dev.cinematic.p0.raw.FloatPlane
import dev.cinematic.p0.raw.LinearSrgbImage
import dev.cinematic.p0.raw.StageClearBlur
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

@RunWith(AndroidJUnit4::class)
class PlanarResampleAndroidTest {
    @Test fun matchesKotlinAtEachResizeAndPreservesBorrowedInput() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("isolated") == "true")
        check(android.os.Build.HARDWARE in setOf("ranchu", "goldfish"))
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val appAssets = instrumentation.targetContext.assets
        val shaders = ShaderSource({ path ->
            val assets = if (path.startsWith("experimental/compute/")) instrumentation.context.assets else appAssets
            assets.open("gpu/$path").bufferedReader().use { it.readText() }
        })
        GlThread().use { thread ->
            thread.call {
                EglContexts(thread, appAssets).use { egl ->
                    GlCapabilities.inspect(egl).requireSupported()
                    checkCase(egl, shaders, 17, 9, .18)
                    checkCase(egl, shaders, 5, 29, .12)
                    checkCase(egl, shaders, 2, 19, .25)
                    checkCase(egl, shaders, 1, 19, .25)
                    checkCase(egl, shaders, 2, 2, .25)
                    checkCase(egl, shaders, 1600, 1200, .012)
                }
            }
        }
    }

    private fun checkCase(egl: EglContexts, shaders: ShaderSource, width: Int, height: Int, radius: Double) {
        val ledger = GpuMemoryLedger()
        val expected = List(3) { channel ->
            FloatPlane.takeOwnership(width, height, FloatArray(width * height) { pixel ->
                val x = pixel % width
                val y = pixel / width
                ((x * (23 + channel) + y * (41 - channel) + channel * 53) % 271 - 24) / 191f
            })
        }
        val input = mutableListOf<GpuTexture>()
        try {
            for (plane in expected) {
                val texture = GpuTexture.create(egl, ledger, width, height, GpuTexture.Format.R32F)
                input += texture
                val data = ByteBuffer.allocateDirect(width * height * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
                repeat(width * height) { data.put(plane[it]) }
                data.flip()
                texture.upload(data)
            }
            val inputBytes = ledger.allocatedBytes
            PlanarResample(egl, ledger, shaders).use { resample ->
                val (w, h) = StageClearBlur.reducedSize(width, height, radius)
                val resized = w != width || h != height
                val reduced = expected.map { StageClearBlur.resize(it, w, h, GpuResampleFilter.BOX) }
                val blurred = expected.map { StageClearBlur.plane(it, radius) }
                resample.reduce(input, w, h).use { result ->
                    assertEquals(resized, result.ownsPlanes)
                    compare(reduced, read(egl, result.planes), "BOX ${width}x$height")
                    resample.upsample(result.planes, width, height).use { expanded ->
                        assertEquals(resized, expanded.ownsPlanes)
                        compare(blurred, read(egl, expanded.planes), "BILINEAR ${width}x$height")
                    }
                }
                resample.blur(input, radius).use { result ->
                    assertEquals(resized, result.ownsPlanes)
                    compare(blurred, read(egl, result.planes), "blur ${width}x$height")
                }
                resample.blur(input, 0.0).use { result ->
                    // 1画素の軸は半径ゼロでも最小2へ変わる。
                    if (width > 1 && height > 1) {
                        assertFalse(result.ownsPlanes)
                        assertSame(input, result.planes)
                    }
                }
                read(egl, input).forEachIndexed { channel, actual ->
                    repeat(width * height) { assertEquals(expected[channel][it].toRawBits(), actual[it].toRawBits()) }
                }
            }
            assertEquals(inputBytes, ledger.allocatedBytes)
            assertTrue(ledger.peakAllocatedBytes <= GpuMemoryLedger.PREVIEW_BUDGET)
        } finally {
            input.asReversed().forEach { it.close() }
        }
        assertEquals(0L, ledger.allocatedBytes)
    }

    private fun read(egl: EglContexts, planes: List<GpuTexture>): List<FloatPlane> =
        planes.map { GpuStageTap.readPlane(egl, it) }

    private fun compare(expected: List<FloatPlane>, actual: List<FloatPlane>, label: String) {
        val width = expected.first().width
        val height = expected.first().height
        actual.forEach { assertEquals(width, it.width); assertEquals(height, it.height) }
        repeat(width * height * 3) { index ->
            val reference = expected[index % 3][index / 3].toDouble()
            val value = actual[index % 3][index / 3].toDouble()
            val limit = maxOf(1.0, abs(reference)) * 1e-4
            if (!value.isFinite() || abs(value - reference) > limit) {
                throw AssertionError("$label [$index] expected=$reference actual=$value limit=$limit")
            }
        }
        fun rgb(planes: List<FloatPlane>) = LinearSrgbImage.takeOwnership(width, height,
            FloatArray(width * height * 3) { planes[it % 3][it / 3] })
        ImageDiff.display(rgb(expected), rgb(actual), label).assertDisplayWithin(maxDiff = 1)
    }
}
