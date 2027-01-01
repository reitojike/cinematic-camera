package dev.cinematic.p0.jpegrender.original

import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.cinematic.p0.raw.original.NativeOriginalRaster
import dev.cinematic.p0.testing.SyntheticWhiteXyDng.Tag
import dev.cinematic.p0.testing.SyntheticWhiteXyDng.ascii
import dev.cinematic.p0.testing.SyntheticWhiteXyDng.fixture
import dev.cinematic.p0.testing.SyntheticWhiteXyDng.long
import dev.cinematic.p0.testing.SyntheticWhiteXyDng.rational
import dev.cinematic.p0.testing.SyntheticWhiteXyDng.replace
import dev.cinematic.p0.testing.SyntheticWhiteXyDng.shorts
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import kotlin.math.abs
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/**
 * AsShotWhiteXY compatibility route (dng_decoder.cpp whiteXyCompat) through the product
 * decodeHalfPreview / decode24 entry points. The product returns no WB value, so the requested WB is
 * checked indirectly: a WhiteXY DNG must decode to the same pixels as an otherwise identical DNG whose
 * AsShotNeutral is the independent oracle `neutral` (as_shot_white_xy_v1.json). Negative controls prove
 * that the tolerance still detects a relative 1e-3 WB error. Small synthetic private files only.
 */
@RunWith(AndroidJUnit4::class)
class AsShotWhiteXyDecodeAndroidTest {
    private enum class Mode(val width: Int, val height: Int) { HALF(16, 12), FULL(32, 24) }
    private class Raster(val mode: Mode, val samples: IntArray)

    @Test fun oracleCasesMatchIndependentNeutralOnHalfPreview() = withRoot { root -> assertOracleCases(root, Mode.HALF) }

    @Test fun oracleCasesMatchIndependentNeutralOnFullDecode() = withRoot { root -> assertOracleCases(root, Mode.FULL) }

    @Test fun nonidentityCalibrationWithThirdIlluminantDecodesDeterministically() = withRoot { root ->
        for (mode in Mode.entries) {
            val result = decode(root, fixture(third = true), mode)
            assertTrue("$mode", result.samples.any { it > 0 })
            assertArrayEquals("$mode deterministic", result.samples, decode(root, fixture(third = true), mode).samples)
            val differentThird = fixture(third = true, mutate = { tags, order ->
                replace(tags, 52530) { rational(52530, listOf(3.0, -.2, .1, .1, .5, -.1, -.2, .1, 2.0), true, order) }
            })
            assertArrayEquals("$mode third calibration", result.samples, decode(root, differentThird, mode).samples)
        }
    }

    @Test fun acceptsMatchingUtf8AndEmptySignaturesAndBigEndianMetadata() = withRoot { root ->
        assertArrayEquals(decode(root, fixture()).samples,
            decode(root, fixture(signature = "calibration-α", bigEndian = true)).samples)
        assertArrayEquals(decode(root, fixture()).samples, decode(root, fixture(signature = "")).samples)
        val byteSignature = fixture(signature = "calibration", mutate = { tags, _ ->
            replace(tags, 50931) { it.copy(type = 1) }
            replace(tags, 50932) { it.copy(type = 1) }
        })
        assertArrayEquals(decode(root, fixture(signature = "calibration")).samples, decode(root, byteSignature).samples)
    }

    @Test fun rejectsMismatchedNonidentityCalibrationButAllowsIdentityCalibration() = withRoot { root ->
        assertError("DNG_UNSUPPORTED") {
            decode(root, fixture(signature = "first", mutate = { tags, _ -> replace(tags, 50932) { ascii(50932, "different") } }))
        }
        val identity = decode(root, fixture(signature = "first", identityCalibration = true, mutate = { tags, _ ->
            replace(tags, 50932) { ascii(50932, "different") }
        }))
        assertTrue(identity.samples.any { it > 0 })
    }

    @Test fun acceptsOnlySceneReferredAndUnambiguousPrimaryProfile() = withRoot { root ->
        val matching = fixture(mutate = { tags, order ->
            tags += shorts(50879, 0, order = order)
            tags += ascii(50934, "primary")
            tags += ascii(50936, "primary")
        })
        assertArrayEquals(decode(root, fixture()).samples, decode(root, matching).samples)
        val mutations: List<(MutableList<Tag>, ByteOrder) -> Unit> = listOf(
            { tags, order -> tags += shorts(50879, 1, order = order) },
            { tags, order -> tags += shorts(50879, 2, order = order) },
            { tags, order -> tags += shorts(50879, 255, order = order) },
            { tags, order -> tags += long(50879, 0, order) },
            { tags, order -> tags += shorts(50879, 0, 0, order = order) },
            { tags, order -> tags += shorts(50879, 0, order = order); tags += shorts(50879, 0, order = order) },
            { tags, _ -> tags += ascii(50934, "external") },
            { tags, _ -> tags += ascii(50934, "external"); tags += ascii(50936, "primary") },
            { tags, _ -> tags += ascii(50934, "primary"); tags += ascii(50936, "primary"); tags += ascii(50936, "duplicate") },
            { tags, _ -> tags += ascii(50934, "primary").copy(offset = Int.MAX_VALUE) },
            { tags, _ -> tags += ascii(50934, "primary").copy(type = 7) },
            { tags, _ -> tags += ascii(50936, "x".repeat(256)) },
        )
        for ((index, mutate) in mutations.withIndex()) {
            assertError("DNG_UNSUPPORTED", "profile=$index") { decode(root, fixture(mutate = mutate)) }
        }
        assertTrue(decode(root, fixture()).samples.isNotEmpty())
    }

    @Test fun rejectsSingleMatrixNonD65AndAlternateProfileWithoutFallback() = withRoot { root ->
        val mutations: List<(MutableList<Tag>, ByteOrder) -> Unit> = listOf(
            { tags, _ -> tags.removeAll { it.id == 50722 || it.id == 50779 } },
            { tags, order -> replace(tags, 50779) { shorts(50779, 23, order = order) } },
            { tags, order -> tags += long(50933, 0, order) },
            { tags, order -> replace(tags, 50779) { shorts(50779, 17, order = order) } },
            { tags, order -> tags += rational(50728, listOf(0.0, 0.0, 0.0), false, order) },
            { tags, _ -> tags.removeAll { it.id == 50729 } },
        )
        for ((index, mutate) in mutations.withIndex()) {
            assertError("DNG_UNSUPPORTED", "case=$index") { decode(root, fixture(mutate = mutate)) }
        }
        assertTrue(decode(root, fixture()).samples.isNotEmpty())
    }

    @Test fun rejectsMalformedAndUnsafeWhiteXyMetadata() = withRoot { root ->
        val mutations: List<(MutableList<Tag>, ByteOrder) -> Unit> = listOf(
            { tags, _ -> tags += tags.first { it.id == 50729 } },
            { tags, _ -> replace(tags, 50729) { it.copy(type = 10) } },
            { tags, _ -> replace(tags, 50729) { it.copy(count = 1) } },
            { tags, _ -> replace(tags, 50729) { it.copy(offset = Int.MAX_VALUE) } },
            { tags, _ -> replace(tags, 50729) { it.copy(bytes = it.bytes.copyOf().apply { fill(0, 4, 8) }) } },
            { tags, order -> replace(tags, 50729) { rational(50729, listOf(.8, .4), false, order) } },
            { tags, order -> replace(tags, 50729) { rational(50729, listOf(.25, .25), false, order) } },
            { tags, order -> replace(tags, 50729) { rational(50729, listOf(.56, .4), false, order) } },
            { tags, order -> replace(tags, 50721) { rational(50721, List(9) { 1.0 }, true, order) } },
            { tags, order -> replace(tags, 50723) { rational(50723, List(9) { 1.0 }, true, order) } },
            { tags, order -> replace(tags, 50727) { rational(50727, listOf(0.0, 1.0, 1.0), false, order) } },
            { tags, order -> replace(tags, 50714) { long(50714, 4094, order) } },
            { tags, _ -> tags += ascii(50931, "duplicate") },
            { tags, _ -> replace(tags, 50931) { it.copy(bytes = byteArrayOf(65), count = 1) } },
            { tags, _ -> replace(tags, 50931) { it.copy(bytes = byteArrayOf(65, 0, 66, 0), count = 4) } },
            { tags, order ->
                replace(tags, 50729) { rational(50729, listOf(.48, .41), false, order) }
                replace(tags, 50721) { rational(50721, listOf(.000001, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0), true, order) }
                replace(tags, 50723) { rational(50723, List(9) { if (it % 4 == 0) 1.0 else 0.0 }, true, order) }
            },
        )
        for ((index, mutate) in mutations.withIndex()) {
            assertError("DNG_UNSUPPORTED", "case=$index") { decode(root, fixture(signature = "calibration", mutate = mutate)) }
        }
        val invalidUtf8 = fixture(signature = "calibration", mutate = { tags, _ ->
            replace(tags, 50931) { it.copy(bytes = byteArrayOf(0xc0.toByte(), 0x80.toByte(), 0), count = 3) }
        })
        assertError("DNG_UNSUPPORTED", "utf8") { decode(root, invalidUtf8) }
        assertError("DNG_UNSUPPORTED", "ambiguous") { decode(root, fixture(ambiguousIfd = true)) }
        // WB admission runs before the half/full split; one half-preview smoke keeps that shared.
        assertError("DNG_UNSUPPORTED", "half") { decode(root, fixture(ambiguousIfd = true), Mode.HALF) }
    }

    @Test fun cancellationRecoversAndValidCameraWbIsNotReinterpreted() = withRoot { root ->
        val bytes = fixture(third = true)
        assertError("DNG_CANCELLED") { decode(root, bytes, signal = CancellationSignal().apply { cancel() }) }
        assertTrue(decode(root, bytes).samples.any { it > 0 })
        // A valid AsShotNeutral stays on LibRaw's camera WB route: with no WhiteXY tag the compatibility
        // route would reject, and the unrelated third calibration must not change the pixels.
        for (mode in Mode.entries) {
            val withThird = decode(root, fixture(neutral = listOf(.5, 1.0, .75), third = true), mode)
            assertArrayEquals("$mode", decode(root, fixture(neutral = listOf(.5, 1.0, .75)), mode).samples, withThird.samples)
        }
    }

    private fun assertOracleCases(root: File, mode: Mode) {
        val oracle = JSONObject(InstrumentationRegistry.getInstrumentation().context.assets
            .open("as_shot_white_xy_v1.json").bufferedReader().use { it.readText() })
        val cases = oracle.getJSONArray("cases")
        assertEquals(11, cases.length())
        var worstEquivalent = 0
        var weakestControl = Int.MAX_VALUE
        for (index in 0 until cases.length()) {
            val case = cases.getJSONObject(index)
            val id = case.getString("id")
            val metadata = case.getJSONObject("metadata")
            val signature = case.getString("signature")
            val neutral = case.getJSONArray("neutral").let { array -> List(3) { array.getDouble(it) } }
            fun shifted(relative: Double) = listOf(neutral[0] * (1 + relative), neutral[1], neutral[2] * (1 - relative))
            val fromXy = decode(root, fixture(metadata = metadata, signature = signature), mode)
            val reference = decode(root, fixture(metadata = metadata, signature = signature, neutral = neutral), mode)
            val unsaturated = unsaturatedPerChannel(fromXy)
            val equivalent = maxDiff(reference, fromXy)
            val control = maxDiff(decode(root, fixture(metadata = metadata, signature = signature, neutral = shifted(PERTURBATION)), mode), fromXy)
            val fine = maxDiff(decode(root, fixture(metadata = metadata, signature = signature, neutral = shifted(FINE_PERTURBATION)), mode), fromXy)
            Log.i(TAG, "mode=$mode case=$id maxDiff=$equivalent control1e-3=$control control1e-4=$fine unsaturated=${unsaturated.toList()}")
            assertTrue("$mode $id unsaturated=${unsaturated.toList()}", unsaturated.all { it >= MIN_UNSATURATED })
            assertTrue("$mode $id maxDiff=$equivalent", equivalent <= TOLERANCE)
            assertTrue("$mode $id control=$control", control > TOLERANCE)
            worstEquivalent = maxOf(worstEquivalent, equivalent)
            weakestControl = minOf(weakestControl, control)
        }
        val base = decode(root, fixture(), mode)
        val other = maxDiff(decode(root, fixture(x = .4, y = .4), mode), base)
        Log.i(TAG, "mode=$mode summary maxDiff=$worstEquivalent weakestControl1e-3=$weakestControl xy04Diff=$other")
        assertTrue("$mode xy=.4,.4 diff=$other", other > XY_CONTROL_MIN)
    }

    private fun decode(root: File, bytes: ByteArray, mode: Mode = Mode.FULL, signal: CancellationSignal = CancellationSignal()): Raster {
        val source = File.createTempFile("white-xy-", ".dng", root).apply { writeBytes(bytes) }
        val output = File.createTempFile("raster-", ".rgb16", root)
        val before = digest(source)
        var failure: Throwable? = null
        try {
            ParcelFileDescriptor.open(source, ParcelFileDescriptor.MODE_READ_ONLY).use { input ->
                ParcelFileDescriptor.open(output, ParcelFileDescriptor.MODE_READ_WRITE).use { sink ->
                    val json = when (mode) {
                        Mode.HALF -> NativeOriginalRaster.decodeHalfPreview(input.fd, sink.fd, signal)
                        Mode.FULL -> NativeOriginalRaster.decode24(input.fd, sink.fd, signal)
                    }
                    val report = JSONObject(json)
                    assertEquals(mode.width, report.getInt("width"))
                    assertEquals(mode.height, report.getInt("height"))
                    assertEquals(mode.width.toLong() * mode.height, report.getLong("pixelsWritten"))
                    assertEquals(if (mode == Mode.HALF) 1 else 0, report.getInt("halfSize"))
                }
            }
            val raw = output.readBytes()
            assertEquals(mode.width * mode.height * 6, raw.size)
            val buffer = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            return Raster(mode, IntArray(raw.size / 2) { buffer.get(it).toInt() and 0xffff })
        } catch (t: Throwable) { failure = t; throw t }
        finally {
            try {
                assertArrayEquals(before, digest(source))
                check(source.delete() && output.delete())
            } catch (t: Throwable) { if (failure != null) failure.addSuppressed(t) else throw t }
        }
    }

    private fun maxDiff(expected: Raster, actual: Raster): Int {
        assertEquals(expected.mode, actual.mode)
        assertEquals(expected.samples.size, actual.samples.size)
        return expected.samples.indices.maxOf { abs(expected.samples[it] - actual.samples[it]) }
    }

    private fun unsaturatedPerChannel(raster: Raster) =
        IntArray(3) { channel -> (channel until raster.samples.size step 3).count { raster.samples[it] in 1..65534 } }

    private fun digest(file: File) = MessageDigest.getInstance("SHA-256").digest(file.readBytes())

    private fun assertError(code: String, detail: String = "", action: () -> Any) {
        try { action(); fail("Expected $code $detail") }
        catch (error: IOException) { assertEquals(detail, code, error.message) }
    }

    private fun withRoot(action: (File) -> Unit) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val root = File(context.cacheDir, "white-xy-${System.nanoTime()}").apply { check(mkdir()) }
        var failure: Throwable? = null
        try { action(root) } catch (t: Throwable) { failure = t; throw t }
        finally {
            try { check(root.deleteRecursively()) }
            catch (t: Throwable) { if (failure != null) failure.addSuppressed(t) else throw t }
        }
    }

    private companion object {
        const val TAG = "AsShotWhiteXyDecode"
        /** Same 8/65535 bound as the retired half-size test; FULL uses the same bound (see Issue). */
        const val TOLERANCE = 8
        /** Relative R/B shift of the reference AsShotNeutral that must exceed [TOLERANCE]. */
        const val PERTURBATION = 1e-3
        /** Logged only, to show whether a tighter bound could later be adopted. */
        const val FINE_PERTURBATION = 1e-4
        /** Retired test required a difference above 0.001 of full scale for xy=(.4,.4). */
        const val XY_CONTROL_MIN = 65
        /** Per channel; guards against comparisons hidden by clipping at 0 or 65535. */
        const val MIN_UNSATURATED = 16
    }
}
