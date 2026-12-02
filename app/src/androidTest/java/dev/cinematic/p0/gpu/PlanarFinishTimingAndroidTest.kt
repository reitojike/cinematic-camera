package dev.cinematic.p0.gpu

import android.opengl.GLES32
import android.os.Build
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.cinematic.p0.gpu.diag.GpuStageTap
import dev.cinematic.p0.gpu.experimental.PlanarFinishExperiment
import dev.cinematic.p0.gpu.experimental.PlanarFinishPrograms
import dev.cinematic.p0.gpu.look.MistGpuResult
import dev.cinematic.p0.gpu.look.StageClearFinishGpu
import dev.cinematic.p0.gpu.reference.GpuReferenceImages
import dev.cinematic.p0.gpu.reference.ImageDiff
import dev.cinematic.p0.raw.LinearSrgbImage
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

/**
 * #320 性能実測（計画 §1.3 P4/P5、§1.4）。ORTON 確定後の pointwise tail を
 * F3（製品の fragment 3パス、Orton スキップ）と compute（C1/C3/C4/CX）で比べる。
 *
 * - シェーダは計測前に用意する（fragment は ShaderLibrary のキャッシュ、compute は PlanarFinishPrograms）。
 * - 一時画像は入力と同じ pool から借りる（DefaultStageClearGpu.openPhoto と同じ形）。
 *   ウォームアップ後の計測区間で新しい確保が起きていないことを pool の確保回数で確かめる。
 * - 各変形は glFinish → nanoTime → 処理 → glFinish の CPU 実時間。出力の close は区間の外。
 * - 反復ごとに F 先行と C 先行を入れ替える（ABBA）。
 * - 計測後にサイズごとに1回、F3 と C4・CX の出力を既存の compare と同じ基準で突き合わせる。
 *   一致しなければ結果を無効（status=invalid-equivalence）として送り、試験を失敗させる。
 *
 * Low-priority synthetic trial. Never schedule ahead of #306 -> #310 -> #284.
 */
@RunWith(AndroidJUnit4::class)
class PlanarFinishTimingAndroidTest {
    private val shaderSource = ShaderSource({ path ->
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val assets = if (path.startsWith("experimental/compute/")) {
            instrumentation.context.assets
        } else {
            instrumentation.targetContext.assets
        }
        assets.open("gpu/$path").bufferedReader().use { it.readText() }
    })

    private class Measured(val wallNanos: Long, val gpuNanos: Long?)

    /** GL_EXT_disjoint_timer_query が使えるときだけ GPU 時間も取る。disjoint の回は null。 */
    private class Timer(private val supported: Boolean) {
        fun measure(block: () -> Unit): Measured {
            var query = 0
            if (supported) {
                GLES32.glGetIntegerv(GL_GPU_DISJOINT_EXT, IntArray(1), 0) // clear a stale disjoint flag
                query = IntArray(1).also { GLES32.glGenQueries(1, it, 0) }[0]
            }
            GLES32.glFinish()
            val start = System.nanoTime()
            if (query != 0) GLES32.glBeginQuery(GL_TIME_ELAPSED_EXT, query)
            block()
            if (query != 0) GLES32.glEndQuery(GL_TIME_ELAPSED_EXT)
            GLES32.glFinish()
            val elapsed = System.nanoTime() - start
            var gpu: Long? = null
            if (query != 0) {
                val disjoint = IntArray(1).also { GLES32.glGetIntegerv(GL_GPU_DISJOINT_EXT, it, 0) }[0]
                val available = IntArray(1).also {
                    GLES32.glGetQueryObjectuiv(query, GLES32.GL_QUERY_RESULT_AVAILABLE, it, 0)
                }[0]
                if (disjoint == 0 && available != 0) {
                    val result = IntArray(1).also {
                        GLES32.glGetQueryObjectuiv(query, GLES32.GL_QUERY_RESULT, it, 0)
                    }[0].toLong() and 0xffffffffL
                    // 32-bit query results saturate; do not report the sentinel as a duration.
                    gpu = result.takeIf { it < 0xffffffffL }
                }
                GLES32.glDeleteQueries(1, intArrayOf(query), 0)
            }
            assertTrue("Positive completed wall time", elapsed > 0)
            return Measured(elapsed, gpu)
        }
    }

    @Test fun measurePointwiseTailFragmentVersusPlanarCompute() {
        val args = InstrumentationRegistry.getArguments()
        val options = GpuTimingOptions.parse(args, Build.HARDWARE)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val sizes = listOf(GpuReferenceImages.PREVIEW_SIZE, GpuReferenceImages.EXPORT_SIZE, GpuReferenceImages.Size(256, 192))
        val results = JSONArray()
        val fullPathResults = JSONArray()
        val report = JSONObject().put("schema", 1).put("issue", 320).put("scope", "ORTON -> SHOULDER pointwise tail")
            .put("fixture", "MIXED").put("seed", GpuReferenceImages.SEED).put("strength", STRENGTH)
            .put("warmups", WARMUPS).put("measuredFrames", options.measuredFrames)
            .put("variants", JSONObject()
                .put("F3", "StageClearFinishGpu.render with lightAddingStrength=0 (Orton skipped): character -> skin_chroma_cap -> shoulder fragment")
                .put("C1", "compute import only (RGBA32F -> R32F x3), split from C3 by glFinish")
                .put("C3", "compute character -> skin_chroma_cap -> shoulder on imported planes")
                .put("C4", "C1 + C3 in one interval")
                .put("CX", "C4 + export (R32F x3 -> RGBA32F) in one interval"))
            .put("order", "ABBA: even ordinal F3,C1/C3,C4,CX; odd ordinal CX,C4,C1/C3,F3")
            .put("barriers", "default (SHADER_IMAGE_ACCESS|TEXTURE_FETCH|FRAMEBUFFER after every dispatch); P6 variant not measured")
            .put("allowDevice", options.allowDevice).put("executionTarget", if (options.emulator) "emulator" else "device")
            .put("timing", "CPU wall: glFinish -> nanoTime -> work -> glFinish; includes GPU completion and the glFinish round trip; excludes shader compile, output close/readback")
            .put("hostRecords", "head, APK hash and hw.gpu.mode are recorded by the host").put("results", results).put("fullPathResults", fullPathResults)
        var status = "complete"
        var equivalenceFailure: Throwable? = null
        GlThread().use { thread -> thread.call {
            EglContexts(thread, context.assets).use { egl ->
                GlCapabilities.inspect(egl).requireSupported()
                val extensions = (0 until IntArray(1).also { GLES32.glGetIntegerv(GLES32.GL_NUM_EXTENSIONS, it, 0) }[0])
                    .map { GLES32.glGetStringi(GLES32.GL_EXTENSIONS, it) }.toSet()
                val timerSupported = "GL_EXT_disjoint_timer_query" in extensions
                report.put("glVendor", GLES32.glGetString(GLES32.GL_VENDOR))
                    .put("glRenderer", GLES32.glGetString(GLES32.GL_RENDERER))
                    .put("glVersion", GLES32.glGetString(GLES32.GL_VERSION)).put("sdk", Build.VERSION.SDK_INT)
                    .put("gpuTimerQuery", if (timerSupported) "GL_EXT_disjoint_timer_query" else "unavailable")
                val timer = Timer(timerSupported)
                for (size in sizes) {
                    val result = measureSize(egl, size, options.measuredFrames, timer)
                    results.put(result.first)
                    if (result.second != null) {
                        status = "invalid-" + result.first.optString("invalid", "unknown")
                        equivalenceFailure = result.second
                        break
                    }
                    if (size != GpuReferenceImages.PREVIEW_SIZE && size != GpuReferenceImages.EXPORT_SIZE) continue
                    val full = JSONObject().put("width", size.width).put("height", size.height)
                    fullPathResults.put(full)
                    val error = runCatching { measureFullPath(egl, size, options.measuredFrames, timer, full) }.exceptionOrNull()
                    if (error != null) {
                        status = "invalid-full-path"
                        full.put("failure", error.message ?: error.javaClass.simpleName)
                        equivalenceFailure = error
                        break
                    }
                }
            }
        } }
        report.put("status", status)
        // Instrumentation status survives logcat truncation. Host records this together with head/APK hashes.
        val bundle = android.os.Bundle().apply { putString("gpuPerformanceReport", report.toString()) }
        InstrumentationRegistry.getInstrumentation().sendStatus(0, bundle)
        Log.i("PlanarFinishTiming", report.toString())
        equivalenceFailure?.let { throw AssertionError("Timing results are invalid ($status)", it) }
    }

    /** Returns the per-size JSON and, if P5 failed, the failure (timing for this size is then invalid). */
    private fun measureSize(egl: EglContexts, size: GpuReferenceImages.Size, frames: Int, timer: Timer): Pair<JSONObject, Throwable?> {
        val ledger = GpuMemoryLedger(GpuMemoryLedger.PREVIEW_BUDGET)
        val samples = JSONArray()
        val json = JSONObject().put("width", size.width).put("height", size.height).put("samples", samples)
        var failure: Throwable? = null
        val image = GpuReferenceImages.create(GpuReferenceImages.Kind.MIXED, size)
        PlanarFinishPrograms.open(egl, shaderSource, includeExport = true).use { programs ->
            GpuTexturePool(egl, ledger).use { pool ->
                upload(egl, ledger, pool, image).use { orton ->
                    GpuTexture.create(egl, ledger, size.width, size.height, GpuTexture.Format.R32F, pool).use { skin ->
                        StageClearFinishGpu(egl, ledger).use { finish ->
                            val mist = MistGpuResult(orton, 0.0, skin)
                            var allocationsAfterWarmup = -1
                            var reusesAfterWarmup = -1
                            var bytesAfterWarmup = -1L
                            repeat(WARMUPS + frames) { ordinal ->
                                if (ordinal == WARMUPS) {
                                    allocationsAfterWarmup = pool.allocationCount
                                    reusesAfterWarmup = pool.reuseCount
                                    bytesAfterWarmup = ledger.allocatedBytes
                                }
                                val sample = JSONObject().put("ordinal", ordinal).put("warmup", ordinal < WARMUPS)
                                val forward = ordinal % 2 == 0
                                sample.put("order", if (forward) "F-first" else "C-first")
                                val steps: List<() -> Unit> = listOf(
                                    { put(sample, "F3", measureF3(finish, mist, timer)) },
                                    { measureSplit(orton, programs, pool, timer).let { (c1, c3) -> put(sample, "C1", c1); put(sample, "C3", c3) } },
                                    { put(sample, "C4", measureC4(orton, programs, pool, timer)) },
                                    { put(sample, "CX", measureCX(orton, programs, pool, timer)) },
                                )
                                (if (forward) steps else steps.asReversed()).forEach { it() }
                                samples.put(sample)
                            }
                            val measuredAllocations = pool.allocationCount - allocationsAfterWarmup
                            json.put("pool", JSONObject()
                                .put("allocationsTotal", pool.allocationCount).put("reusesTotal", pool.reuseCount)
                                .put("allocationsDuringMeasurement", measuredAllocations)
                                .put("reusesDuringMeasurement", pool.reuseCount - reusesAfterWarmup)
                                .put("ledgerBytesAfterWarmup", bytesAfterWarmup).put("ledgerBytesAfterMeasurement", ledger.allocatedBytes))
                            json.put("peakLedgerBytes", ledger.peakAllocatedBytes).put("budgetBytes", ledger.budgetBytes)
                            // §4.2: a new allocation during measurement means P2 reuse is broken.
                            if (measuredAllocations != 0 || ledger.allocatedBytes != bytesAfterWarmup) {
                                json.put("invalid", "allocation-during-measurement")
                                failure = AssertionError("Pool allocated $measuredAllocations textures / ledger " +
                                    "$bytesAfterWarmup -> ${ledger.allocatedBytes} bytes during measurement")
                            } else {
                                val mismatch = runCatching { checkEquivalence(egl, finish, mist, orton, programs, pool) }.exceptionOrNull()
                                if (mismatch != null) {
                                    json.put("invalid", "equivalence")
                                    failure = mismatch
                                }
                                json.put("equivalence", JSONObject()
                                    .put("criterion", "relative 1e-4 per channel (floor 1.0) and display diff <= 1, F3 as expected")
                                    .put("compared", JSONArray(listOf("C4", "CX")))
                                    .put("result", if (mismatch == null) "pass" else "fail")
                                    .put("message", mismatch?.message?.take(500) ?: JSONObject.NULL))
                            }
                        }
                    }
                }
            }
        }
        assertEquals("All texture bytes released", 0L, ledger.allocatedBytes)
        assertEquals("All textures released", 0, ledger.textureCount)
        return json to failure
    }

    private fun measureFullPath(
        egl: EglContexts,
        size: GpuReferenceImages.Size,
        frames: Int,
        timer: Timer,
        json: JSONObject,
    ) {
        val budget = if (size == GpuReferenceImages.EXPORT_SIZE) GpuMemoryLedger.EXPORT_BUDGET
            else GpuMemoryLedger.PREVIEW_BUDGET
        val computeLedger = GpuMemoryLedger(budget)
        val referenceLedger = GpuMemoryLedger(budget)
        val samples = JSONArray()
        json.put("scope", "Prepared Glow input -> SHOULDER")
            .put("budgetBytes", budget).put("samples", samples)
        var budgetExceeded = false
        try {
            GpuTexturePool(egl, computeLedger).use { computePool ->
                GpuTexturePool(egl, referenceLedger).use { referencePool ->
                    val compute = FullPathTimingFixture(egl, computeLedger, computePool, size.width, size.height)
                    val reference = FullPathTimingFixture(egl, referenceLedger, referencePool, size.width, size.height)
                    compute.compute(shaderSource) { renderCompute ->
                        reference.fragment { renderReference ->
                            val pools = listOf("C_FULL" to computePool, "F_FULL" to referencePool)
                            var warmAllocations = emptyList<Int>()
                            var warmReuses = emptyList<Int>()
                            repeat(WARMUPS + frames) { ordinal ->
                                if (ordinal == WARMUPS) {
                                    warmAllocations = pools.map { it.second.allocationCount }
                                    warmReuses = pools.map { it.second.reuseCount }
                                }
                                val forward = ordinal % 2 == 0
                                val sample = JSONObject().put("ordinal", ordinal).put("warmup", ordinal < WARMUPS)
                                    .put("order", if (forward) "F-first" else "C-first")
                                val steps = listOf(
                                    { put(sample, "F_FULL", measureOutput(timer, renderReference)) },
                                    { put(sample, "C_FULL", measureOutput(timer, renderCompute)) },
                                )
                                (if (forward) steps else steps.asReversed()).forEach { it() }
                                samples.put(sample)
                                if (ordinal >= WARMUPS) {
                                    val statistics = JSONObject()
                                    pools.forEachIndexed { index, (name, pool) ->
                                        statistics.put(name, JSONObject()
                                            .put("allocationsTotal", pool.allocationCount)
                                            .put("reusesTotal", pool.reuseCount)
                                            .put("allocationsDuringMeasurement", pool.allocationCount - warmAllocations[index])
                                            .put("reusesDuringMeasurement", pool.reuseCount - warmReuses[index]))
                                    }
                                    json.put("pool", statistics)
                                    check(pools.map { it.second.allocationCount } == warmAllocations) {
                                        "Full path allocated new texture storage during measurement"
                                    }
                                }
                            }
                            val expected = renderReference().use { GpuStageTap.readRgb(egl, it) }
                            val actual = renderCompute().use { readPlanes(egl, it.planes) }
                            val equivalence = JSONObject().put("criterion", "relative 1e-4 (floor 1.0) and display diff <= 1")
                            json.put("equivalence", equivalence.put("result", "fail"))
                            compare(expected, actual, "P5 F_FULL vs C_FULL ${size.width}x${size.height}")
                            equivalence.put("result", "pass")
                        }
                    }
                }
            }
        } catch (failure: GpuMemoryBudgetException) {
            budgetExceeded = true
            throw failure
        } finally {
            json.put("peakLedgerBytes", computeLedger.peakAllocatedBytes)
                .put("fragmentPeakLedgerBytes", referenceLedger.peakAllocatedBytes)
                .put("withinBudget", !budgetExceeded && computeLedger.peakAllocatedBytes <= budget &&
                    referenceLedger.peakAllocatedBytes <= budget)
                .put("releasedLedgerBytes", computeLedger.allocatedBytes)
                .put("fragmentReleasedLedgerBytes", referenceLedger.allocatedBytes)
        }
        assertTrue("Full path peak within budget", computeLedger.peakAllocatedBytes <= budget)
        for (ledger in listOf(computeLedger, referenceLedger)) {
            assertEquals("All full path texture bytes released", 0L, ledger.allocatedBytes)
            assertEquals("All full path textures released", 0, ledger.textureCount)
        }
    }

    private fun measureOutput(timer: Timer, render: () -> AutoCloseable): Measured {
        var output: AutoCloseable? = null
        try {
            return timer.measure { output = render() }
        } finally {
            output?.close()
        }
    }

    private fun measureF3(finish: StageClearFinishGpu, mist: MistGpuResult, timer: Timer): Measured {
        var output: GpuTexture? = null
        try {
            return timer.measure { output = finish.render(mist, STRENGTH) }
        } finally { output?.close() }
    }

    private fun measureSplit(orton: GpuTexture, programs: PlanarFinishPrograms, pool: GpuTexturePool, timer: Timer): Pair<Measured, Measured> {
        var trial: PlanarFinishExperiment? = null
        try {
            val c1 = timer.measure { trial = PlanarFinishExperiment.import(orton, programs, pool) }
            val c3 = timer.measure { checkNotNull(trial).render(STRENGTH) }
            return c1 to c3
        } finally { trial?.close() }
    }

    private fun measureC4(orton: GpuTexture, programs: PlanarFinishPrograms, pool: GpuTexturePool, timer: Timer): Measured {
        var trial: PlanarFinishExperiment? = null
        try {
            return timer.measure {
                trial = PlanarFinishExperiment.import(orton, programs, pool).also { it.render(STRENGTH) }
            }
        } finally { trial?.close() }
    }

    private fun measureCX(orton: GpuTexture, programs: PlanarFinishPrograms, pool: GpuTexturePool, timer: Timer): Measured {
        var trial: PlanarFinishExperiment? = null
        var output: GpuTexture? = null
        try {
            return timer.measure {
                val opened = PlanarFinishExperiment.import(orton, programs, pool).also { trial = it }
                opened.render(STRENGTH)
                output = opened.export()
            }
        } finally {
            try { output?.close() } finally { trial?.close() }
        }
    }

    private fun checkEquivalence(egl: EglContexts, finish: StageClearFinishGpu, mist: MistGpuResult, orton: GpuTexture,
        programs: PlanarFinishPrograms, pool: GpuTexturePool) {
        val expected = finish.render(mist, STRENGTH).use { GpuStageTap.readRgb(egl, it) }
        var c4: LinearSrgbImage? = null
        PlanarFinishExperiment.import(orton, programs, pool).use { trial ->
            trial.render(STRENGTH) { stage, planes -> if (stage == GpuStagePoint.SHOULDER) c4 = readPlanes(egl, planes) }
        }
        compare(expected, checkNotNull(c4), "P5 F3 vs C4 ${orton.width}x${orton.height}")
        val cx = PlanarFinishExperiment.import(orton, programs, pool).use { trial ->
            trial.render(STRENGTH)
            trial.export().use { GpuStageTap.readRgb(egl, it) }
        }
        compare(expected, cx, "P5 F3 vs CX ${orton.width}x${orton.height}")
    }

    /** Same interleaving as PlanarFinishExperimentAndroidTest.read. */
    private fun readPlanes(egl: EglContexts, planes: List<GpuTexture>): LinearSrgbImage {
        val values = planes.map { GpuStageTap.readPlane(egl, it) }
        return LinearSrgbImage.takeOwnership(planes[0].width, planes[0].height,
            FloatArray(planes[0].width * planes[0].height * 3) { values[it % 3][it / 3] })
    }

    private fun upload(egl: EglContexts, ledger: GpuMemoryLedger, pool: GpuTexturePool, image: LinearSrgbImage): GpuTexture {
        val result = GpuTexture.create(egl, ledger, image.width, image.height, GpuTexture.Format.RGBA32F, pool)
        try {
            val data = ByteBuffer.allocateDirect(image.pixelCount * 16).order(ByteOrder.nativeOrder()).asFloatBuffer()
            repeat(image.pixelCount) { pixel ->
                repeat(3) { channel -> data.put(image[pixel * 3 + channel]) }
                data.put(1f)
            }
            data.flip()
            result.upload(data)
            return result
        } catch (failure: Throwable) {
            runCatching { result.close() }.exceptionOrNull()?.let(failure::addSuppressed)
            throw failure
        }
    }

    /** Same criterion as PlanarFinishExperimentAndroidTest.compare (relative 1e-4 with floor 1.0, display diff <= 1). */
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

    private fun put(sample: JSONObject, variant: String, measured: Measured) {
        sample.put("${variant}WallNanos", measured.wallNanos)
        if (measured.gpuNanos != null) sample.put("${variant}GpuNanos", measured.gpuNanos)
    }

    private companion object {
        const val STRENGTH = 0.5
        const val WARMUPS = 3
        const val GL_TIME_ELAPSED_EXT = 0x88BF
        const val GL_GPU_DISJOINT_EXT = 0x8FBB
    }
}
