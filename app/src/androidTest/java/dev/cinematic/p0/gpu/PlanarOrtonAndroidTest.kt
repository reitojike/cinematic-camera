package dev.cinematic.p0.gpu

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.cinematic.p0.gpu.diag.GpuStageTap
import dev.cinematic.p0.gpu.experimental.PlanarFinishExperiment
import dev.cinematic.p0.gpu.experimental.PlanarOrton
import dev.cinematic.p0.gpu.experimental.PlanarResample
import dev.cinematic.p0.gpu.reference.ImageDiff
import dev.cinematic.p0.raw.FloatPlane
import dev.cinematic.p0.raw.LinearSrgbImage
import dev.cinematic.p0.raw.StageClearMist
import dev.cinematic.p0.raw.StageClearOrton
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

@RunWith(AndroidJUnit4::class)
class PlanarOrtonAndroidTest {
    @Test fun matchesKotlinAndFeedsThePlanarTail() {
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
                    checkCase(egl, shaders, 2, 2, .5)
                    checkCase(egl, shaders, 1, 19, 1.0)
                    checkCase(egl, shaders, 17, 9, 0.0)
                    checkCase(egl, shaders, 257, 193, .35)
                }
            }
        }
    }

    private fun checkCase(egl: GpuExecutionContext, shaders: ShaderSource, w: Int, h: Int, amount: Double) {
        val ledger = GpuMemoryLedger()
        val rgb = LinearSrgbImage.takeOwnership(w, h, FloatArray(w * h * 3) { i ->
            val x = i / 3 % w
            val y = i / 3 / w
            val channel = i % 3
            ((x * (23 + channel) + y * (41 - channel) + channel * 53) % 271 - 24) / 191f
        })
        val weights = FloatPlane.takeOwnership(w, h, FloatArray(w * h) { (it % 9) / 8f })
        val expected = StageClearOrton.render(StageClearMist.Result(rgb, amount), weights)
        GpuTexture.create(egl, ledger, w, h, GpuTexture.Format.RGBA32F).use { mist ->
            GpuTexture.create(egl, ledger, w, h, GpuTexture.Format.R32F).use { skin ->
                mist.upload(pixels(w * h * 4) { if (it % 4 == 3) 1f else rgb[it / 4 * 3 + it % 4] })
                skin.upload(pixels(w * h) { weights[it] })
                val baseline = ledger.allocatedBytes
                PlanarResample(egl, ledger, shaders).use { resample ->
                    PlanarFinishExperiment.import(mist, shaders).use { finish ->
                        val stages = mutableListOf<GpuStagePoint>()
                        finish.renderOrton(PlanarOrton(egl, shaders, resample), skin, amount, .5) { point, planes ->
                            stages += point
                            if (point == GpuStagePoint.ORTON) {
                                val readback = planes.map { GpuStageTap.readPlane(egl, it) }
                                val actual = LinearSrgbImage.takeOwnership(w, h,
                                    FloatArray(w * h * 3) { readback[it % 3][it / 3] })
                                compare(expected, actual, "${w}x$h amount=$amount")
                            }
                        }
                        assertEquals(listOf(GpuStagePoint.ORTON, GpuStagePoint.CHARACTER,
                            GpuStagePoint.SKIN_CAP, GpuStagePoint.SHOULDER), stages)
                    }
                }
                assertEquals(baseline, ledger.allocatedBytes)
                val unchangedMist = GpuStageTap.readRgb(egl, mist)
                val unchangedSkin = GpuStageTap.readPlane(egl, skin)
                repeat(w * h * 3) { assertEquals(rgb[it].toRawBits(), unchangedMist[it].toRawBits()) }
                repeat(w * h) { assertEquals(weights[it].toRawBits(), unchangedSkin[it].toRawBits()) }
            }
        }
        assertEquals(0L, ledger.allocatedBytes)
        assertTrue(ledger.peakAllocatedBytes <= GpuMemoryLedger.PREVIEW_BUDGET)
    }

    private fun pixels(size: Int, value: (Int) -> Float) =
        ByteBuffer.allocateDirect(size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
            repeat(size) { put(value(it)) }
            flip()
        }

    private fun compare(expected: LinearSrgbImage, actual: LinearSrgbImage, label: String) {
        repeat(expected.pixelCount * 3) { i ->
            val reference = expected[i].toDouble()
            val value = actual[i].toDouble()
            val limit = maxOf(1.0, abs(reference)) * 1e-4
            if (!value.isFinite() || abs(value - reference) > limit) {
                throw AssertionError("$label [$i] expected=$reference actual=$value limit=$limit")
            }
        }
        ImageDiff.display(expected, actual, label).assertDisplayWithin(maxDiff = 1)
    }
}
