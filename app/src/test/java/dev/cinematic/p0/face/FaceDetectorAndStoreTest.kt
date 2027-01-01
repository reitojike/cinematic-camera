package dev.cinematic.p0.face

import android.content.ComponentCallbacks2
import com.google.android.gms.tasks.TaskCompletionSource
import com.google.mlkit.vision.face.Face
import dev.cinematic.p0.gpu.StageClearPreviewInput
import dev.cinematic.p0.jpegrender.original.Original24PreflightGeometry
import dev.cinematic.p0.jpegrender.original.PreviewRasterMode
import dev.cinematic.p0.raw.LinearSrgbImage
import dev.cinematic.p0.raw.R7PreviewInputs
import dev.cinematic.p0.raw.StageClearColor
import dev.cinematic.p0.rawcapture.AtomicJournalStorage
import dev.cinematic.p0.rawcapture.OriginalFingerprint
import dev.cinematic.p0.rawcapture.OriginalGrant
import dev.cinematic.p0.rawcapture.RenderedFaceState
import dev.cinematic.p0.rawcapture.SharedOriginalReference
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import org.junit.Assert.*
import org.junit.Test
import kotlin.math.roundToInt

class FaceDetectorAndStoreTest {
    private val source = SharedOriginalReference(
        "content://media/external/images/media/42",
        OriginalFingerprint(28_123_456L, "c".repeat(64)),
        OriginalGrant.APP_OWNED,
    )
    private val geometry = Original24PreflightGeometry(6000, 4000, 6000, 4000, 1, 6000, 4000, 0, 0)
    private val key = FaceAnalysisBindingKey(
        originalFingerprint = source.fingerprint,
        geometry = geometry,
        rasterScope = PreviewRasterMode.FULL.scope,
    )

    private class MemoryStorage : AtomicJournalStorage {
        var bytes: ByteArray? = null
        var failReadback = false
        override fun read(maxBytes: Int): ByteArray? =
            bytes?.copyOf()?.also { if (failReadback) it[0] = (it[0].toInt() xor 0xFF).toByte() }
        override fun replace(contents: ByteArray) { bytes = contents.copyOf() }
    }

    private fun darkStageImage(width: Int = 64, height: Int = 48): LinearSrgbImage =
        LinearSrgbImage(width, height, FloatArray(width * height * 3) { 0.05f })

    @Test fun detectionInputNormalizesDarkLinearStageWithCentralP97BaseEvAndOpaqueSrgb() {
        val image = darkStageImage(64, 48)
        val prepared = R7PreviewInputs.prepare(
            R7PreviewInputs.AsShotInput(image, R7PreviewInputs.Source.SYNTHETIC_AS_SHOT),
            emptyList(),
        )
        val argb = FaceDetectionInput.toArgb8888(image, prepared.exposure.externalBaseEv)
        assertEquals(64 * 48, argb.size)
        val pixel = argb[0]
        assertEquals(0xFF, (pixel ushr 24) and 0xFF)
        val r = (pixel ushr 16) and 0xFF
        val g = (pixel ushr 8) and 0xFF
        val b = pixel and 0xFF
        assertEquals(r, g)
        assertEquals(g, b)
        // Without EV normalization, 0.05 linear would be ~63; with central-p97 base EV it rises into ~150..180.
        assertTrue("Expected exposure-normalized 8bit sRGB value > 130, got $r", r in 140..190)
        // Oversized input beyond Candidate A (long edge > 1024) must be rejected.
        val oversized = LinearSrgbImage(1025, 16, FloatArray(1025 * 16 * 3) { 0.1f })
        assertThrows(IllegalStateException::class.java) {
            FaceDetectionInput.toArgb8888(oversized, 0.0)
        }
    }

    @Test fun detectionInputMatchesPowAtEveryByteTransitionAndAcrossLookupBuckets() {
        fun reference(linear: Float): Int =
            (StageClearColor.linearToUnit(linear) * 255f).roundToInt().coerceIn(0, 255)

        val samples = mutableListOf(-Float.MAX_VALUE, -0f, 0f, Float.MIN_VALUE, 1f, Float.MAX_VALUE)
        for (code in 1..255) {
            // Locate adjacent Floats straddling each transition in the original transform.
            var below = 0
            var above = 1f.toRawBits()
            while (above - below > 1) {
                val mid = below + (above - below) / 2
                if (reference(Float.fromBits(mid)) >= code) above = mid else below = mid
            }
            assertEquals(code - 1, reference(Float.fromBits(below)))
            assertEquals(code, reference(Float.fromBits(above)))
            samples.add(Float.fromBits(below))
            samples.add(Float.fromBits(above))
        }
        for (bucket in 1..4096) {
            val boundary = bucket.toFloat() / 4096
            val before = Float.fromBits(boundary.toRawBits() - 1)
            assertTrue(reference(boundary) - reference((bucket - 1).toFloat() / 4096) in 0..1)
            samples.add(before)
            samples.add(boundary)
        }
        val join = .0031308f.toRawBits()
        assertEquals(reference(Float.fromBits(join)), reference(Float.fromBits(join + 1)))
        samples.add(Float.fromBits(join))
        samples.add(Float.fromBits(join + 1))

        val width = 64
        val height = (samples.size + width * 3 - 1) / (width * 3)
        val channels = FloatArray(width * height * 3) { samples[it % samples.size] }
        val image = LinearSrgbImage(width, height, channels)
        for ((ev, gain) in listOf(-1.0 to .5f, 0.0 to 1f, 1.0 to 2f)) {
            val expected = IntArray(width * height) { pixel ->
                val i = pixel * 3
                (0xFF shl 24) or
                    (reference(channels[i] * gain) shl 16) or
                    (reference(channels[i + 1] * gain) shl 8) or
                    reference(channels[i + 2] * gain)
            }
            assertArrayEquals("EV $ev", expected, FaceDetectionInput.toArgb8888(image, ev))
        }
    }

    @Test fun detectorOwnerIsLazySerializesInferencesAndClosesOnTrim20OnlyWhenIdle() {
        val created = AtomicInteger()
        val closed = AtomicInteger()
        val active = AtomicInteger()
        val maxConcurrent = AtomicInteger()
        val firstEntered = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)

        val owner = FaceDetectorOwner { _, config ->
            created.incrementAndGet()
            object : FaceDetectorClient {
                override val config: FaceDetectorConfig = config
                override fun detect(
                    input: LinearSrgbImage,
                    meteredBaseEv: Double,
                    shouldStop: () -> Boolean,
                ): FaceBackendOutcome {
                    val now = active.incrementAndGet()
                    maxConcurrent.accumulateAndGet(now, ::maxOf)
                    try {
                        if (firstEntered.count > 0) {
                            firstEntered.countDown()
                            assertTrue(releaseFirst.await(5, TimeUnit.SECONDS))
                        }
                        return FaceBackendOutcome.Verified(listOf(RawDetectionRect(10, 10, 30, 34)))
                    } finally {
                        active.decrementAndGet()
                    }
                }
                override fun close() { closed.incrementAndGet() }
            }
        }

        // Lazy creation: no client before first detect.
        assertEquals(0, created.get())
        assertFalse(owner.hasActiveClient())

        // Observe the lock queue without exposing a test hook on the owner.
        val inferenceLockField = FaceDetectorOwner::class.java.getDeclaredField("inferenceLock")
        inferenceLockField.isAccessible = true
        val inferenceLock = inferenceLockField.get(owner) as ReentrantLock
        val image = darkStageImage()
        val pool = Executors.newFixedThreadPool(2)
        try {
            val firstFuture = pool.submit<FaceAnalysisResult> {
                owner.detect(null, image, 0.0, key)
            }
            assertTrue(firstEntered.await(5, TimeUnit.SECONDS))

            // Trim while busy must NOT close immediately while inference is running.
            owner.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
            assertEquals(0, closed.get())

            // Second request arrives while first is in flight -> supersedes first, waits serially.
            val secondKey = key.copy(originalFingerprint = source.fingerprint.copy(bytes = 99L))
            val secondFuture = pool.submit<FaceAnalysisResult> {
                owner.detect(null, image, 0.0, secondKey)
            }
            // The first request still owns the lock, so only the second can be queued.
            // Reaching the queue means detect has already advanced latestGeneration.
            val queueWaitStarted = System.nanoTime()
            while (!inferenceLock.hasQueuedThreads()) {
                check(System.nanoTime() - queueWaitStarted < TimeUnit.SECONDS.toNanos(5)) {
                    "Second request did not queue for the inference lock"
                }
                Thread.yield()
            }
            releaseFirst.countDown()

            val firstResult = firstFuture.get(5, TimeUnit.SECONDS)
            val secondResult = secondFuture.get(5, TimeUnit.SECONDS)
            assertEquals(1, maxConcurrent.get())
            assertEquals(FaceAnalysisStatus.CANCELLED, firstResult.status)
            assertEquals(FaceAnalysisStatus.VERIFIED_FACES, secondResult.status)

            // Deferred trim closed the client after first finished, then second created a fresh one.
            assertEquals(1, closed.get())
            assertEquals(2, created.get())

            // Photo switch (another detect) reuses client without closing.
            val thirdResult = owner.detect(null, image, 0.0, key)
            assertEquals(FaceAnalysisStatus.VERIFIED_FACES, thirdResult.status)
            assertEquals(2, created.get())
            assertEquals(1, closed.get())

            // Level 10 (< TRIM_MEMORY_UI_HIDDEN) must NOT close.
            owner.onTrimMemory(10)
            assertEquals(1, closed.get())
            assertTrue(owner.hasActiveClient())

            // Level 20 (TRIM_MEMORY_UI_HIDDEN) closes immediately when idle.
            owner.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
            assertEquals(2, closed.get())
            assertFalse(owner.hasActiveClient())
        } finally {
            releaseFirst.countDown()
            pool.shutdownNow()
        }
    }

    @Test fun detectorOwnerPreservesCloseRequestedBeforeClientAcquisition() {
        val closed = AtomicInteger()
        val stopChecks = AtomicInteger()
        val owner = FaceDetectorOwner { _, config ->
            object : FaceDetectorClient {
                override val config = config
                override fun detect(input: LinearSrgbImage, meteredBaseEv: Double, shouldStop: () -> Boolean) =
                    FaceBackendOutcome.Verified(emptyList())
                override fun close() { closed.incrementAndGet() }
            }
        }
        val closer = Executors.newSingleThreadExecutor()
        try {
            val result = owner.detect(null, darkStageImage(), 0.0, key) {
                // The second admission check runs with the inference lock held.
                if (stopChecks.incrementAndGet() == 2) {
                    closer.submit { owner.closeIfIdle() }.get(5, TimeUnit.SECONDS)
                }
                false
            }
            assertEquals(FaceAnalysisStatus.VERIFIED_NONE, result.status)
            assertEquals(1, closed.get())
            assertFalse(owner.hasActiveClient())
        } finally {
            closer.shutdownNow()
        }
    }

    @Test fun detectorOwnerReplacesClientAfterCancelledTimeout() {
        assertClientLifecycleAfterInference(
            interruptWhileWaiting = true,
            timeOut = true,
            expectedStatus = FaceAnalysisStatus.CANCELLED,
            expectedCloses = 1,
        )
    }

    @Test fun detectorOwnerReplacesClientAfterFailedTimeout() {
        assertClientLifecycleAfterInference(
            interruptWhileWaiting = false,
            timeOut = true,
            expectedStatus = FaceAnalysisStatus.FAILED,
            expectedCloses = 1,
        )
    }

    @Test fun detectorOwnerReusesClientAfterCancellationWithoutTimeout() {
        assertClientLifecycleAfterInference(
            interruptWhileWaiting = false,
            timeOut = false,
            expectedStatus = FaceAnalysisStatus.CANCELLED,
            expectedCloses = 0,
        )
    }

    private fun assertClientLifecycleAfterInference(
        interruptWhileWaiting: Boolean,
        timeOut: Boolean,
        expectedStatus: FaceAnalysisStatus,
        expectedCloses: Int,
    ) {
        val image = darkStageImage()
        val pending = TaskCompletionSource<List<Face>>()
        var stop = false
        var firstInference = true
        var created = 0
        var closed = 0
        val owner = FaceDetectorOwner { _, config ->
            created++
            object : FaceDetectorClient {
                override val config = config

                override fun detect(
                    input: LinearSrgbImage,
                    meteredBaseEv: Double,
                    shouldStop: () -> Boolean,
                ): FaceBackendOutcome {
                    if (!firstInference) return FaceBackendOutcome.Verified(emptyList())
                    firstInference = false
                    return PlayMlkitFaceDetectorClient.detect(
                        shouldStop = shouldStop,
                        startProcess = { pending.task },
                        releaseInput = {},
                        await = { _, _ ->
                            if (interruptWhileWaiting) Thread.currentThread().interrupt()
                            if (timeOut) throw TimeoutException()
                            stop = true
                            emptyList<Face>().also { pending.setResult(it) }
                        },
                    )
                }

                override fun close() { closed++ }
            }
        }

        try {
            val first = owner.detect(null, image, 0.0, key) { stop }
            assertEquals(interruptWhileWaiting, Thread.interrupted())
            assertEquals(expectedStatus, first.status)
            assertEquals(expectedCloses, closed)

            val next = owner.detect(null, image, 0.0, key)
            assertEquals(FaceAnalysisStatus.VERIFIED_NONE, next.status)
            assertEquals(1 + expectedCloses, created)
        } finally {
            Thread.interrupted()
            pending.trySetResult(emptyList())
            owner.closeIfIdle()
        }
    }

    @Test fun detectorOwnerMapsNotReadyAndFailuresWithoutFabricatingVerifiedNone() {
        val image = darkStageImage()

        val notReadyOwner = FaceDetectorOwner { _, config ->
            object : FaceDetectorClient {
                override val config = config
                override fun detect(input: LinearSrgbImage, meteredBaseEv: Double, shouldStop: () -> Boolean) =
                    FaceBackendOutcome.NotReady
                override fun close() {}
            }
        }
        val notReady = notReadyOwner.detect(null, image, 0.0, key)
        assertEquals(FaceAnalysisStatus.NOT_READY, notReady.status)
        assertEquals(RenderedFaceState.NOT_RUN, notReady.renderedFaceState)

        val throwingOwner = FaceDetectorOwner { _, config ->
            object : FaceDetectorClient {
                override val config = config
                override fun detect(input: LinearSrgbImage, meteredBaseEv: Double, shouldStop: () -> Boolean): FaceBackendOutcome {
                    throw IllegalStateException("Synthetic SDK error")
                }
                override fun close() {}
            }
        }
        val failed = throwingOwner.detect(null, image, 0.0, key)
        assertEquals(FaceAnalysisStatus.FAILED, failed.status)
        assertEquals(RenderedFaceState.FAILED, failed.renderedFaceState)

        val initFailOwner = FaceDetectorOwner { _, _ ->
            throw IllegalStateException("Synthetic client init failure")
        }
        val initFailed = initFailOwner.detect(null, image, 0.0, key)
        assertEquals(FaceAnalysisStatus.FAILED, initFailed.status)
        assertEquals(RenderedFaceState.FAILED, initFailed.renderedFaceState)
    }

    @Test fun storeRoundTripsPersistedStatesRejectsCorruptionAndMeasuresSize() {
        val storage = MemoryStorage()
        val store = FaceAnalysisStore(source, storage)
        assertNull(store.read(key))
        assertEquals(FaceAnalysisStatus.NOT_RUN, store.readOrNotRun(key).status)

        // CANCELLED cannot be persisted.
        assertThrows(IllegalArgumentException::class.java) {
            store.save(FaceAnalysisResult.cancelled(key))
        }

        val verifiedNone = FaceAnalysisResult(FaceAnalysisStatus.VERIFIED_NONE, key, emptyList(), 1, 1)
        val noneBytes = FaceAnalysisCodec.encode(source, verifiedNone)
        store.save(verifiedNone)
        assertEquals(verifiedNone, store.read(key))

        val sixFaces = FaceAnalysisResult(
            FaceAnalysisStatus.VERIFIED_FACES,
            key,
            List(6) { i -> NormalizedFaceBox(i * 0.12f, 0.2f, i * 0.12f + 0.1f, 0.5f) },
            rawDetectedCount = 7,
            rejectedCount = 1,
        )
        val sixBytes = FaceAnalysisCodec.encode(source, sixFaces)
        store.save(sixFaces)
        assertEquals(sixFaces, store.read(key))

        val maxFaces = FaceAnalysisResult(
            FaceAnalysisStatus.VERIFIED_FACES,
            key,
            List(64) { i -> NormalizedFaceBox(0.01f * (i % 10), 0.01f * (i / 10), 0.1f + 0.01f * (i % 10), 0.2f + 0.01f * (i / 10)) },
        )
        val maxBytes = FaceAnalysisCodec.encode(source, maxFaces)
        assertTrue(maxBytes.size <= FaceAnalysisCodec.MAX_BYTES)
        println("face-analysis.bin bytes: 0-face=${noneBytes.size}, 6-faces=${sixBytes.size}, 64-faces=${maxBytes.size}")

        // Binding key mismatch returns null (NOT_RUN), not IOException.
        assertNull(store.read(key.copy(rasterScope = PreviewRasterMode.HALF_CANDIDATE.scope)))
        assertEquals(
            FaceAnalysisStatus.NOT_RUN,
            store.readOrNotRun(key.copy(detectorId = FaceDetectorConfig(FaceDetectorPerformanceMode.ACCURATE).detectorId)).status,
        )

        // Corruption, truncation, trailing bytes, unknown version, wrong original source throw IOException.
        assertThrows(IOException::class.java) { FaceAnalysisCodec.decode(source, sixBytes.copyOf(sixBytes.size - 1)) }
        assertThrows(IOException::class.java) { FaceAnalysisCodec.decode(source, sixBytes + byteArrayOf(0)) }
        assertThrows(IOException::class.java) {
            FaceAnalysisCodec.decode(source, sixBytes.copyOf().also { it[10] = (it[10].toInt() xor 1).toByte() })
        }
        assertThrows(IOException::class.java) {
            FaceAnalysisCodec.decode(source.copy(uri = "content://media/external/images/media/99"), sixBytes)
        }
        storage.failReadback = true
        assertThrows(IOException::class.java) { store.save(verifiedNone) }
    }

    @Test fun previewAnalysisReusesVerifiedPersistedResultWithoutAutoRedetectAndAllowsExplicitRedetect() {
        val calls = AtomicInteger()
        val owner = FaceDetectorOwner { _, config ->
            object : FaceDetectorClient {
                override val config = config
                override fun detect(input: LinearSrgbImage, meteredBaseEv: Double, shouldStop: () -> Boolean): FaceBackendOutcome {
                    val x = if (calls.incrementAndGet() == 1) 8 else 36
                    return FaceBackendOutcome.Verified(listOf(RawDetectionRect(x, 8, x + 20, 32)))
                }
                override fun close() {}
            }
        }
        val image = LinearSrgbImage(64, 48, FloatArray(64 * 48 * 3) {
            if (it / 3 % 64 < 32) .045f else .72f
        })

        // 1. First open (no persisted result) -> runs detector, marks persistable.
        val first = StageClearPreviewInput.analyzeWithFaceDetection(null, image, key, persisted = null, detector = owner)
        assertEquals(1, calls.get())
        assertEquals(FaceAnalysisStatus.VERIFIED_FACES, first.faceAnalysis.status)
        assertTrue(first.shouldPersist)
        assertEquals(first.faceAnalysis, first.analysis.faceAnalysis)

        // 2. Subsequent open with matching verified persisted result -> reuses WITHOUT calling detector (P2).
        val second = StageClearPreviewInput.analyzeWithFaceDetection(null, image, key, persisted = first.faceAnalysis, detector = owner)
        assertEquals(1, calls.get())
        assertEquals(first.faceAnalysis, second.faceAnalysis)
        assertFalse(second.shouldPersist)

        // 3. Explicit re-detection (forceRedetect=true) -> calls detector and marks persistable for replacement.
        val redetected = StageClearPreviewInput.analyzeWithFaceDetection(
            null, image, key, persisted = first.faceAnalysis, detector = owner, forceRedetect = true,
        )
        assertEquals(2, calls.get())
        assertEquals(FaceAnalysisStatus.VERIFIED_FACES, redetected.faceAnalysis.status)
        assertTrue(redetected.shouldPersist)
        assertEquals(first.analysis.meteredBaseEv, second.analysis.meteredBaseEv, 0.0)
        assertEquals(BaseEvSource.FACE, redetected.analysis.baseEvSource)
        assertTrue(first.analysis.meteredBaseEv > redetected.analysis.meteredBaseEv)
        val expected = FaceMetering.baseEv(image, redetected.faceAnalysis, 0.0) { false }
        assertEquals(expected.baseEv, redetected.analysis.meteredBaseEv, 0.0)
        assertTrue(requireNotNull(redetected.analysis.guardMask)[20 * 64 + 46] > .5f)

        // 4. Stale binding key on persisted result -> discards and re-runs detection.
        val stalePersisted = first.faceAnalysis.copy(bindingKey = key.copy(detectorInputVersion = "old-v0"))
        val afterStale = StageClearPreviewInput.analyzeWithFaceDetection(null, image, key, persisted = stalePersisted, detector = owner)
        assertEquals(3, calls.get())
        assertTrue(afterStale.shouldPersist)
    }
}
