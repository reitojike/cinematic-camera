package dev.cinematic.p0.gpu

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.cinematic.p0.gpu.constants.StageClearGlowV1
import dev.cinematic.p0.gpu.diag.GpuStageTap
import dev.cinematic.p0.gpu.experimental.PlanarGlow
import dev.cinematic.p0.gpu.experimental.PlanarResample
import dev.cinematic.p0.gpu.look.StageClearGlowGpu
import dev.cinematic.p0.gpu.reference.ImageDiff
import dev.cinematic.p0.gpu.resample.GpuResample
import dev.cinematic.p0.raw.LinearSrgbImage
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
class PlanarGlowAndroidTest {
    @Test fun matchesFragmentRenderAndPreservesBorrowedTextures() {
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
                    checkCase(egl, shaders, 17, 9, 0.0)
                    checkCase(egl, shaders, 67, 39, Float.MIN_VALUE.toDouble())
                    checkCase(egl, shaders, 2, 2, 1.0) // blur が全軸で入力を借用
                    checkCase(egl, shaders, 1, 19, .75)
                    checkCase(egl, shaders, 257, 193, .35, 1.0)
                    checkCase(egl, shaders, 1024, 769, .5)
                    checkCase(egl, shaders, 1600, 1200, .5)
                }
            }
        }
    }

    private fun checkCase(
        egl: GpuExecutionContext, shaders: ShaderSource, w: Int, h: Int, vararg strengths: Double,
    ) {
        val ledger = GpuMemoryLedger()
        val referenceLedger = GpuMemoryLedger(GpuMemoryLedger.EXPORT_BUDGET)
        fun baseValue(p: Int, c: Int): Float =
            ((p % w * (23 + c) + p / w * (41 - c) + c * 53) % 271 - 24) / 191f

        fun bloomValue(p: Int, c: Int): Float = ((p * (7 + c) + c * 3) % 29) / 20f
        fun halationValue(p: Int): Float = (p % 13) / 9f
        fun skinValue(p: Int): Float = (p % 9) / 8f

        GpuTexturePool(egl, ledger).use { pool ->
            val fixtures = mutableListOf<GpuTexture>()
            fun texture(
                memory: GpuMemoryLedger, format: GpuTexture.Format, value: (Int) -> Float,
            ): GpuTexture {
                val data = ByteBuffer.allocateDirect(w * h * format.bytesPerPixel)
                    .order(ByteOrder.nativeOrder()).asFloatBuffer()
                repeat(data.capacity()) { data.put(value(it)) }
                data.flip()
                return GpuTexture.create(egl, memory, w, h, format, pool.takeIf { memory === ledger })
                    .also { fixtures += it; it.upload(data) }
            }

            try {
                val base = List(3) { channel -> texture(ledger, GpuTexture.Format.R32F) { baseValue(it, channel) } }
                val bloom = texture(ledger, GpuTexture.Format.RGBA32F) {
                    if (it % 4 == 3) 1f else bloomValue(it / 4, it % 4)
                }
                val halation = texture(ledger, GpuTexture.Format.R32F, ::halationValue)
                val skin = texture(ledger, GpuTexture.Format.R32F, ::skinValue)
                val referenceBase = texture(referenceLedger, GpuTexture.Format.RGBA32F) {
                    if (it % 4 == 3) 1f else baseValue(it / 4, it % 4)
                }
                val baseline = ledger.allocatedBytes
                GpuResample(egl, referenceLedger).use { fragmentResample ->
                    var referenceBlurCount = 0
                    StageClearGlowGpu.Prepared(referenceBase, fragmentResample, skin, bloom, halation) {
                        assertEquals("diffusion", it)
                        referenceBlurCount++
                    }.use { reference ->
                        PlanarResample(egl, ledger, shaders, pool).use { planarResample ->
                            val glow = PlanarGlow(egl, shaders, planarResample)
                            for (strength in strengths) {
                                val amount = (StageClearGlowV1.DIFFUSION * strength).toFloat()
                                val blurCountBefore = referenceBlurCount
                                val expected = reference.render(strength).let { output ->
                                    try { GpuStageTap.readRgb(egl, output) }
                                    finally { if (output !== referenceBase) output.close() }
                                }
                                assertEquals(blurCountBefore + if (amount == 0f) 0 else 1, referenceBlurCount)
                                glow.render(base, bloom, halation, skin, strength).use { actual ->
                                    if (strength == 0.0) {
                                        assertFalse(actual.ownsPlanes)
                                        assertSame(base, actual.planes)
                                        assertEquals(baseline, ledger.peakAllocatedBytes)
                                    } else {
                                        assertTrue(actual.ownsPlanes)
                                        assertTrue(actual.planes.none { it in base })
                                        if (amount == 0f) {
                                            assertEquals(baseline + base.sumOf { it.byteSize }, ledger.peakAllocatedBytes)
                                        }
                                    }
                                    val rgb = actual.planes.map { GpuStageTap.readPlane(egl, it) }
                                    compare(expected, LinearSrgbImage.takeOwnership(w, h, FloatArray(w * h * 3) {
                                        rgb[it % 3][it / 3]
                                    }), "${w}x$h strength=$strength")
                                }
                                base.forEachIndexed { c, plane ->
                                    val pixels = GpuStageTap.readPlane(egl, plane)
                                    assertUnchanged(w * h, pixels::get) { baseValue(it, c) }
                                }
                                val bloomPixels = GpuStageTap.readRgb(egl, bloom)
                                val halationPixels = GpuStageTap.readPlane(egl, halation)
                                val skinPixels = GpuStageTap.readPlane(egl, skin)
                                assertUnchanged(w * h * 3, bloomPixels::get) { bloomValue(it / 3, it % 3) }
                                assertUnchanged(w * h, halationPixels::get, ::halationValue)
                                assertUnchanged(w * h, skinPixels::get, ::skinValue)
                            }
                        }
                    }
                }
            } finally {
                fixtures.asReversed().forEach { it.close() }
            }
        }
        assertEquals(0L, ledger.allocatedBytes)
        assertEquals(0L, referenceLedger.allocatedBytes)
        assertTrue(ledger.peakAllocatedBytes <= GpuMemoryLedger.PREVIEW_BUDGET)
    }

    private inline fun assertUnchanged(size: Int, actual: (Int) -> Float, expected: (Int) -> Float) {
        repeat(size) { assertEquals(expected(it).toRawBits(), actual(it).toRawBits()) }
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
