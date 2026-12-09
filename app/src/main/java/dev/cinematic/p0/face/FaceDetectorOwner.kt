package dev.cinematic.p0.face

import android.content.ComponentCallbacks2
import android.content.Context
import android.graphics.Bitmap
import com.google.android.gms.common.moduleinstall.ModuleAvailabilityResponse
import com.google.android.gms.common.moduleinstall.ModuleInstall
import com.google.android.gms.tasks.Task
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.common.MlKitException
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.Face
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetector
import com.google.mlkit.vision.face.FaceDetectorOptions
import dev.cinematic.p0.raw.LinearSrgbImage
import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock

/** Raw pixel bounding rectangle returned by the underlying face detector on the detection input raster. */
internal data class RawDetectionRect(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
)

/** Outcome of a single backend invocation before acceptance filtering. */
internal sealed interface FaceBackendOutcome {
    data class Verified(val rects: List<RawDetectionRect>) : FaceBackendOutcome
    data object NotReady : FaceBackendOutcome
    data object Cancelled : FaceBackendOutcome
    data object CancelledAfterTimeout : FaceBackendOutcome
    data class Failed(val cause: Throwable) : FaceBackendOutcome
}

/** Injectable detector client abstraction so lifecycle, serialization, and state mapping are JVM-testable. */
internal interface FaceDetectorClient : AutoCloseable {
    val config: FaceDetectorConfig
    fun detect(
        input: LinearSrgbImage,
        meteredBaseEv: Double,
        shouldStop: () -> Boolean,
    ): FaceBackendOutcome
}

/**
 * Process-wide lazy owner of the Play Services ML Kit face detector (design §1.2, §5.1, §5.2, §7).
 * - At most one client instance in the process, created lazily on first inference.
 * - At most one inference executes at a time; no extra background queue or controller is created.
 *   If another photo arrives while an inference is running, the older request is superseded and
 *   discarded while waiting for the in-flight native work to drain.
 * - Input Bitmap is recycled only after native inference completes (success or failure).
 * - Closed when idle on onTrimMemory >= TRIM_MEMORY_UI_HIDDEN (20) and preview owner exit;
 *   if trim arrives during an inference, closure runs immediately once that inference finishes.
 * - Never owned by CameraProbe.
 */
internal class FaceDetectorOwner internal constructor(
    private val createClient: (Context?, FaceDetectorConfig) -> FaceDetectorClient,
) {
    private val inferenceLock = ReentrantLock()
    private val latestGeneration = AtomicLong(0L)
    private val closeRequested = AtomicBoolean(false)
    private var client: FaceDetectorClient? = null

    /**
     * Run face detection for a single photo.
     * Caller owns admission checks (capture priority, thermal, low memory, cancellation).
     * Never interprets missing dynamic modules or exceptions as VERIFIED_NONE.
     */
    fun detect(
        context: Context?,
        input: LinearSrgbImage,
        meteredBaseEv: Double,
        bindingKey: FaceAnalysisBindingKey,
        config: FaceDetectorConfig = FaceDetectorConfig.DEFAULT,
        shouldStop: () -> Boolean = { false },
    ): FaceAnalysisResult {
        require(bindingKey.detectorId == config.detectorId) {
            "Binding key detectorId (${bindingKey.detectorId}) must match config (${config.detectorId})"
        }
        val myGeneration = latestGeneration.incrementAndGet()
        fun supersededOrStopped(): Boolean = shouldStop() || latestGeneration.get() != myGeneration
        if (supersededOrStopped()) return FaceAnalysisResult.cancelled(bindingKey)

        try {
            inferenceLock.lockInterruptibly()
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return FaceAnalysisResult.cancelled(bindingKey)
        }
        try {
            if (supersededOrStopped()) return FaceAnalysisResult.cancelled(bindingKey)
            val activeClient = obtainClientLocked(context, config)
            val outcome = try {
                activeClient.detect(input, meteredBaseEv, ::supersededOrStopped)
            } catch (_: CancellationException) {
                FaceBackendOutcome.Cancelled
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                FaceBackendOutcome.Cancelled
            } catch (error: Exception) {
                FaceBackendOutcome.Failed(error)
            }
            if (outcome == FaceBackendOutcome.CancelledAfterTimeout ||
                (outcome is FaceBackendOutcome.Failed && outcome.cause is TimeoutException)
            ) {
                closeClientLocked()
            }
            if (supersededOrStopped() || Thread.currentThread().isInterrupted) {
                return FaceAnalysisResult.cancelled(bindingKey)
            }
            return when (outcome) {
                is FaceBackendOutcome.Verified -> {
                    val normalized = ArrayList<NormalizedFaceBox>(outcome.rects.size)
                    var invalidRectCount = 0
                    for (rect in outcome.rects) {
                        if (rect.right > rect.left && rect.bottom > rect.top) {
                            normalized.add(
                                FaceCoordinateMapping.normalizeFromDetectionRect(
                                    left = rect.left,
                                    top = rect.top,
                                    right = rect.right,
                                    bottom = rect.bottom,
                                    detWidth = input.width,
                                    detHeight = input.height,
                                )
                            )
                        } else {
                            invalidRectCount++
                        }
                    }
                    val selection = FaceAcceptancePolicy.select(normalized)
                    val totalRaw = outcome.rects.size
                    val totalRejected = selection.rejectedCount + invalidRectCount
                    val status = if (selection.accepted.isNotEmpty()) {
                        FaceAnalysisStatus.VERIFIED_FACES
                    } else {
                        FaceAnalysisStatus.VERIFIED_NONE
                    }
                    FaceAnalysisResult(
                        status = status,
                        bindingKey = bindingKey,
                        boxes = selection.accepted,
                        rawDetectedCount = totalRaw,
                        rejectedCount = totalRejected,
                    )
                }
                FaceBackendOutcome.NotReady -> FaceAnalysisResult.notReady(bindingKey)
                FaceBackendOutcome.Cancelled,
                FaceBackendOutcome.CancelledAfterTimeout -> FaceAnalysisResult.cancelled(bindingKey)
                is FaceBackendOutcome.Failed -> FaceAnalysisResult.failed(bindingKey)
            }
        } catch (_: CancellationException) {
            return FaceAnalysisResult.cancelled(bindingKey)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return FaceAnalysisResult.cancelled(bindingKey)
        } catch (_: Exception) {
            if (supersededOrStopped() || Thread.currentThread().isInterrupted) {
                return FaceAnalysisResult.cancelled(bindingKey)
            }
            // Initialization failure (e.g. client creation error) maps to FAILED, never VERIFIED_NONE.
            return FaceAnalysisResult.failed(bindingKey)
        } finally {
            if (closeRequested.getAndSet(false)) {
                closeClientLocked()
            }
            inferenceLock.unlock()
        }
    }

    /** Release detector when memory trim reaches TRIM_MEMORY_UI_HIDDEN (20) or higher. */
    @Suppress("DEPRECATION")
    fun onTrimMemory(level: Int) {
        if (level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
            closeIfIdle()
        }
    }

    /**
     * Non-blocking close hook for UI/lifecycle callbacks (onTrimMemory >= 20, preview owner exit).
     * Closes immediately if idle; if an inference is in flight, defers close until it drains.
     */
    fun closeIfIdle() {
        closeRequested.set(true)
        if (inferenceLock.tryLock()) {
            try {
                if (closeRequested.getAndSet(false)) {
                    closeClientLocked()
                }
            } finally {
                inferenceLock.unlock()
            }
        }
    }

    /** Test/diagnostic visibility only. */
    internal fun hasActiveClient(): Boolean {
        if (!inferenceLock.tryLock()) return true
        return try {
            client != null
        } finally {
            inferenceLock.unlock()
        }
    }

    private fun obtainClientLocked(context: Context?, config: FaceDetectorConfig): FaceDetectorClient {
        val existing = client
        if (existing != null && existing.config == config) return existing
        closeClientLocked()
        return createClient(context, config).also { client = it }
    }

    private fun closeClientLocked() {
        val current = client ?: return
        client = null
        runCatching { current.close() }
    }

    companion object {
        val shared: FaceDetectorOwner = FaceDetectorOwner { context, config ->
            val appContext = requireNotNull(context?.applicationContext) {
                "Play Services ML Kit face detector requires an application Context"
            }
            PlayMlkitFaceDetectorClient(appContext, config)
        }
    }
}

/**
 * Play Services (unbundled) ML Kit client matching PR #406's mlkitplay configuration:
 * - Confirms module availability before invoking process (never treats missing model as empty faces).
 * - Passes InputImage.fromBitmap(bitmap, 0) (orientation already applied by LibRaw).
 * - Bounds the drain wait and recycles the input Bitmap only after Task completion.
 */
internal class PlayMlkitFaceDetectorClient(
    private val appContext: Context,
    override val config: FaceDetectorConfig,
) : FaceDetectorClient {
    // Accessed only while FaceDetectorOwner holds inferenceLock.
    private var moduleAvailable = false

    private val sdk: FaceDetector = FaceDetection.getClient(
        FaceDetectorOptions.Builder()
            .setPerformanceMode(
                when (config.performanceMode) {
                    FaceDetectorPerformanceMode.FAST -> FaceDetectorOptions.PERFORMANCE_MODE_FAST
                    FaceDetectorPerformanceMode.ACCURATE -> FaceDetectorOptions.PERFORMANCE_MODE_ACCURATE
                }
            )
            .setLandmarkMode(FaceDetectorOptions.LANDMARK_MODE_NONE)
            .setContourMode(FaceDetectorOptions.CONTOUR_MODE_NONE)
            .setClassificationMode(FaceDetectorOptions.CLASSIFICATION_MODE_NONE)
            .setMinFaceSize(config.minFaceSize)
            .build()
    )

    override fun detect(
        input: LinearSrgbImage,
        meteredBaseEv: Double,
        shouldStop: () -> Boolean,
    ): FaceBackendOutcome {
        if (shouldStop()) return FaceBackendOutcome.Cancelled
        val available = checkModuleAvailability(shouldStop)
        if (available != null) return available
        if (shouldStop()) return FaceBackendOutcome.Cancelled

        val bitmap: Bitmap = try {
            FaceDetectionInput.toBitmap(input, meteredBaseEv, shouldStop)
        } catch (_: CancellationException) {
            return FaceBackendOutcome.Cancelled
        } catch (error: Exception) {
            if (shouldStop() || Thread.currentThread().isInterrupted) return FaceBackendOutcome.Cancelled
            return FaceBackendOutcome.Failed(error)
        }

        return detect(
            shouldStop = shouldStop,
            startProcess = { sdk.process(InputImage.fromBitmap(bitmap, 0)) },
            releaseInput = bitmap::recycle,
        ).also { outcome ->
            if (outcome == FaceBackendOutcome.NotReady) moduleAvailable = false
        }
    }

    private fun checkModuleAvailability(shouldStop: () -> Boolean): FaceBackendOutcome? {
        if (moduleAvailable) {
            return if (Thread.currentThread().isInterrupted) FaceBackendOutcome.Cancelled else null
        }
        return checkModuleAvailability(
            shouldStop = shouldStop,
            startCheck = { ModuleInstall.getClient(appContext).areModulesAvailable(sdk) },
        ).also { outcome ->
            if (outcome == null) moduleAvailable = true
        }
    }

    override fun close() {
        sdk.close()
    }

    companion object {
        private const val DRAIN_TIMEOUT_SECONDS = 5L

        internal fun checkModuleAvailability(
            shouldStop: () -> Boolean,
            startCheck: () -> Task<ModuleAvailabilityResponse>,
            await: (Task<ModuleAvailabilityResponse>, Long) -> ModuleAvailabilityResponse = ::awaitTask,
        ): FaceBackendOutcome? {
            return try {
                val (response, interrupted) = awaitDrained(startCheck(), await)
                when {
                    interrupted || shouldStop() -> FaceBackendOutcome.Cancelled
                    !response.areModulesAvailable() -> FaceBackendOutcome.NotReady
                    else -> null
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                FaceBackendOutcome.Cancelled
            } catch (error: TimeoutException) {
                if (shouldStop() || Thread.currentThread().isInterrupted) {
                    FaceBackendOutcome.CancelledAfterTimeout
                } else {
                    FaceBackendOutcome.Failed(error)
                }
            } catch (error: ExecutionException) {
                if (shouldStop() || Thread.currentThread().isInterrupted) return FaceBackendOutcome.Cancelled
                classifySdkError(error.cause ?: error)
            } catch (error: Exception) {
                if (shouldStop() || Thread.currentThread().isInterrupted) return FaceBackendOutcome.Cancelled
                classifySdkError(error)
            }
        }

        internal fun detect(
            shouldStop: () -> Boolean,
            startProcess: () -> Task<List<Face>>,
            releaseInput: () -> Unit,
            await: (Task<List<Face>>, Long) -> List<Face> = ::awaitTask,
        ): FaceBackendOutcome {
            var processTask: Task<List<Face>>? = null
            try {
                if (shouldStop()) return FaceBackendOutcome.Cancelled
                val task = startProcess()
                processTask = task
                // A cancelled wait does not cancel native work. Drain completion before releasing input.
                val (faces, interrupted) = awaitDrained(task, await)
                if (interrupted || shouldStop()) return FaceBackendOutcome.Cancelled
                val rects = ArrayList<RawDetectionRect>(faces.size)
                for (face in faces) {
                    val b = face.boundingBox
                    rects.add(RawDetectionRect(b.left, b.top, b.right, b.bottom))
                }
                return FaceBackendOutcome.Verified(rects)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return FaceBackendOutcome.Cancelled
            } catch (error: TimeoutException) {
                return if (shouldStop() || Thread.currentThread().isInterrupted) {
                    FaceBackendOutcome.CancelledAfterTimeout
                } else {
                    FaceBackendOutcome.Failed(error)
                }
            } catch (error: ExecutionException) {
                if (shouldStop() || Thread.currentThread().isInterrupted) return FaceBackendOutcome.Cancelled
                val cause = error.cause ?: error
                return classifySdkError(cause)
            } catch (error: Exception) {
                if (shouldStop() || Thread.currentThread().isInterrupted) return FaceBackendOutcome.Cancelled
                return classifySdkError(error)
            } finally {
                val task = processTask
                if (task == null || task.isComplete) {
                    releaseInput()
                } else {
                    task.addOnCompleteListener({ it.run() }) { releaseInput() }
                }
            }
        }

        private fun classifySdkError(cause: Throwable): FaceBackendOutcome {
            if (cause is CancellationException) return FaceBackendOutcome.Cancelled
            if (cause is MlKitException && cause.errorCode == MlKitException.UNAVAILABLE) {
                return FaceBackendOutcome.NotReady
            }
            return FaceBackendOutcome.Failed(cause)
        }

        private fun <T> awaitTask(task: Task<T>, remaining: Long): T =
            Tasks.await(task, remaining, TimeUnit.NANOSECONDS)

        private fun <T> awaitDrained(
            task: Task<T>,
            await: (Task<T>, Long) -> T = ::awaitTask,
        ): Pair<T, Boolean> {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(DRAIN_TIMEOUT_SECONDS)
            var interrupted = false
            try {
                while (true) {
                    try {
                        val remaining = deadline - System.nanoTime()
                        if (remaining <= 0) throw TimeoutException("Face detector task did not drain")
                        return await(task, remaining) to interrupted
                    } catch (e: InterruptedException) {
                        interrupted = true
                        if (task.isComplete) throw e
                    }
                }
            } finally {
                if (interrupted) Thread.currentThread().interrupt()
            }
        }
    }
}
