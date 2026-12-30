package dev.cinematic.p0.gpu.preview

import android.content.ComponentCallbacks2
import android.content.res.AssetManager
import android.opengl.GLES32
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Choreographer
import android.view.Surface
import dev.cinematic.p0.face.FaceAnalysisResult
import dev.cinematic.p0.gpu.GpuPhotoAnalysis
import dev.cinematic.p0.gpu.*
import dev.cinematic.p0.photoroll.DngInputProbe
import dev.cinematic.p0.raw.LinearSrgbImage
import dev.cinematic.p0.raw.PhotoAdjustments
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** UI writes only the latest value; only the GL thread consumes/acknowledges frames. */
internal class LatestPreviewFrame<T>(initial: T, private val nowNanos: () -> Long = System::nanoTime) {
    data class Pending<T>(val value: T, val dirtySinceNanos: Long)
    private data class State<T>(val value: T, val displayed: T?, val dirtySince: Long?)
    private val state = AtomicReference(State(initial, null, nowNanos()))
    fun submit(value: T) {
        while (true) {
            val old = state.get()
            if (old.value == value) return
            val since = if (old.displayed == value) null else old.dirtySince ?: nowNanos()
            if (state.compareAndSet(old, State(value, old.displayed, since))) return
        }
    }
    fun next(): T? = state.get().let { if (it.dirtySince == null) null else it.value }
    /** Consume at frame start. New submissions during draw belong to the *next* frame. */
    fun beginFrame(): Pending<T>? {
        while (true) {
            val old = state.get()
            val since = old.dirtySince ?: return null
            if (state.compareAndSet(old, State(old.value, old.value, null))) return Pending(old.value, since)
        }
    }
    fun rendered(value: T) {
        while (true) {
            val old = state.get()
            val since = if (old.value == value) null else old.dirtySince ?: nowNanos()
            if (state.compareAndSet(old, State(old.value, value, since))) return
        }
    }
    fun invalidate() {
        while (true) {
            val old = state.get()
            if (state.compareAndSet(old, State(old.value, null, nowNanos()))) return
        }
    }
}

internal data class GpuPreviewFrame(
    val stats: GpuFrameStats,
    val frameTimeNanos: Long,
    val missedChangedFrames: Long,
    val allocatedBytes: Long,
)

internal data class GpuPreviewPhoto(val input: GpuTexture)
internal data class GpuPreviewSnapshot(val allocatedBytes: Long, val windowCount: Int, val drawCount: Long,
    val surfaceAttached: Boolean = false)

/** Opt-in metadata only. Logging never consumes GL/EGL error state or changes failure handling. */
internal object GpuSurfaceProbe {
    private const val TAG = "GpuSurfaceProbe"
    fun event(phase: String, detail: () -> String = { "" }) {
        try {
            if (Log.isLoggable(TAG, Log.DEBUG))
                Log.d(TAG, "tNs=${SystemClock.elapsedRealtimeNanos()} thread=${Thread.currentThread().id} phase=$phase ${detail()}")
        } catch (_: Throwable) { /* Observation must not change the outcome. */ }
    }

    fun failure(phase: String, error: Throwable) = event(phase) { failureSummary(error) }

    internal fun failureSummary(error: Throwable): String = DngInputProbe.failureSummary(error)
}

/**
 * Phase 0 input presenter. The optional draw function owns no input/target texture; #284 can
 * replace its contents with the R7/look graph. Before always bypasses it. Nothing reads pixels back.
 * All public operations are nonblocking except the surface lifetime boundary (see detachSurface).
 * #284 engineFactory replaces input ownership and drawing together, without a redundant output
 * texture. The legacy draw hook remains for isolated presentation/lifecycle regression tests.
 */
internal class GpuPreviewRenderer(
    private val assets: AssetManager,
    private val onFrame: (GpuPreviewFrame) -> Unit = {},
    private val onError: (Throwable) -> Unit = {},
    private val draw: ((GpuPreviewPhoto, GpuRenderParams, GpuTexture) -> Unit)? = null,
    private val destroyWindow: (EglContexts.WindowTarget) -> Unit = { it.close() },
    private val engineFactory: ((EglContexts, GpuMemoryLedger) -> StageClearGpu)? = null,
    private val onPresented: (GpuRenderParams, GpuDisplayOptions) -> Unit = { _, _ -> },
    // Diagnostic owners may recover on a new submit. Product owners require explicit retry,
    // including when a submit was already queued before the failing frame reported its error.
    private val recoverContextOnSubmit: Boolean = true,
    private val sharedRuntime: GpuPreviewRuntime? = null,
) : AutoCloseable {
    init { require(draw == null || engineFactory == null) { "Choose one preview drawing owner" } }
    private data class Request(val params: GpuRenderParams, val display: GpuDisplayOptions)
    private class SurfaceLease(val surface: Surface, val width: Int, val height: Int) {
        val valid = AtomicBoolean(true)
    }
    private val thread = sharedRuntime?.thread ?: GlThread()
    private val runtimeGeneration = sharedRuntime?.lease()
    @Volatile private var warmRetirement = false
    private val enqueueLock = Any()
    private val closed = AtomicBoolean()
    private val wakeQueued = AtomicBoolean()
    private val latest = LatestPreviewFrame(Request(GpuRenderParams(0.0, PhotoAdjustments.NONE), GpuDisplayOptions(false, 0)))
    private val terminated = CountDownLatch(1)
    private val shutdownFailure = AtomicReference<Throwable?>()
    // A failed EGL destroy must never be hidden by an earlier ON_STOP/cleanup clearing the handle.
    private val surfaceDestroyFailure = AtomicReference<Throwable?>()
    private val pendingTeardowns = AtomicInteger()
    private val teardownFailed = AtomicBoolean()
    internal val teardownPending: Boolean get() = pendingTeardowns.get() != 0 || (closed.get() && terminated.count != 0L)
    private val lease = AtomicReference<SurfaceLease?>()
    private val attached = MutableStateFlow(false)
    /** Actual surface lease only, not successful EGL/context initialization. */
    internal val surfaceAttached = attached.asStateFlow()
    private val started = AtomicBoolean()
    private var egl: EglContexts? = null
    private val ledger = GpuMemoryLedger()
    private var photo: GpuPreviewPhoto? = null
    private var engine: StageClearGpu? = null
    private var enginePhoto: StageClearGpuPhoto? = null
    private var retainedInput: LinearSrgbImage? = null
    private var retainedFaceAnalysis: FaceAnalysisResult? = null
    private var retainedAnalysis: GpuPhotoAnalysis? = null
    private var output: GpuTexture? = null
    private var window: EglContexts.WindowTarget? = null
    private val liveWindows = AtomicInteger()
    internal val activeWindowCount: Int get() = liveWindows.get()
    internal val hasSurface: Boolean get() = lease.get()?.valid?.get() == true
    private var windowLease: SurfaceLease? = null
    private var choreographer: Choreographer? = null
    private var frameScheduled = false
    private var timer: PreviewGpuTimer? = null
    private var linearFiltering = false
    private var frameIntervalNanos = 16_666_667L
    private var drawCount = 0L
    private var missedChangedFrames = 0L
    private var failed = false
    private var contextLost = false
    private val callback = Choreographer.FrameCallback { frameTime ->
        frameScheduled = false
        guarded { renderFrame(frameTime) }
    }

    init {
        sharedRuntime?.onRetiring(checkNotNull(runtimeGeneration)) {
            val notify = !closed.get()
            close()
            if (notify) runCatching { onError(GpuUnavailableException("Preview runtime is retiring")) }
        }
    }

    fun submit(params: GpuRenderParams, display: GpuDisplayOptions) {
        require(params.strength.isFinite() && params.strength in 0.0..1.0)
        require(display.rotationDegrees in setOf(0, 90, 180, 270))
        if (closed.get()) return
        latest.submit(Request(params, display))
        wake()
    }

    fun openPhoto(input: LinearSrgbImage, faceAnalysis: FaceAnalysisResult? = null,
        analysis: GpuPhotoAnalysis? = null) = post {
        trace("photo.open") { "hasSurface=$hasSurface started=${started.get()}" }
        GpuPreviewInputSize.checkSupported(input.width, input.height)
        retainedInput = input
        retainedFaceAnalysis = faceAnalysis
        retainedAnalysis = analysis
        if (contextLost) resetContext()
        uploadPhoto(input)
        latest.invalidate(); schedule()
    }

    private fun uploadPhoto(input: LinearSrgbImage) {
        releasePhoto()
        val context = context()
        context.makeOffscreenCurrent()
        val factory = engineFactory
        if (factory != null) {
            val pipeline = engine ?: factory(context, ledger).also { engine = it }
            enginePhoto = pipeline.openPhoto(input, retainedFaceAnalysis, retainedAnalysis) { closed.get() }
            return
        }
        val texture = GpuTexture.create(context, ledger, input.width, input.height, GpuTexture.Format.RGBA32F)
        try {
            val bytes = ByteBuffer.allocateDirect(input.pixelCount * 16).order(ByteOrder.nativeOrder()).asFloatBuffer()
            repeat(input.pixelCount) { p ->
                bytes.put(input[p * 3]); bytes.put(input[p * 3 + 1]); bytes.put(input[p * 3 + 2]); bytes.put(1f)
            }
            bytes.rewind(); texture.upload(bytes)
            photo = GpuPreviewPhoto(texture)
        } catch (failure: Throwable) { texture.close(); throw failure }
    }

    /** Explicit retry after a reported failure. No implicit CPU fallback or retry loop. */
    fun retry(): Boolean = synchronized(enqueueLock) {
        if (sharedRuntime != null || closed.get() || teardownPending || surfaceDestroyFailure.get() != null) return false
        post {
            if (!teardownPending) {
                teardownFailed.set(false)
                resetContext()
                retainedInput?.let { uploadPhoto(it) }
                latest.invalidate(); schedule()
            }
        }
        true
    }

    fun closePhoto() = post { cancelFrame(); retainedInput = null; retainedFaceAnalysis = null; retainedAnalysis = null; releasePhoto(); latest.invalidate() }

    @Suppress("DEPRECATION")
    fun trimMemory(level: Int) {
        if (level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) post {
            cancelFrame(); releasePhoto(); latest.invalidate()
        }
    }

    fun attachSurface(surface: Surface, width: Int, height: Int, refreshRate: Float = 60f) {
        require(width > 0 && height > 0)
        synchronized(enqueueLock) {
            if (closed.get()) return
            trace("surface.attach") { "surface=${System.identityHashCode(surface)} width=$width height=$height" }
            lease.getAndSet(SurfaceLease(surface, width, height))?.valid?.set(false)
            attached.value = true
            post {
                val hz = refreshRate.takeIf { it.isFinite() && it > 0 } ?: 60f
                frameIntervalNanos = (1_000_000_000.0 / hz).toLong().coerceAtLeast(1L)
                releaseWindow()
                if (photo == null && enginePhoto == null && !failed) retainedInput?.let { uploadPhoto(it) }
                latest.invalidate(); schedule()
            }
        }
    }

    private var presentationHeight = 0
    /** Display-only top-aligned region in the unchanged native surface. */
    fun setPresentationHeight(height: Int) {
        if (height <= 0) return
        post {
            if (presentationHeight != height) {
                presentationHeight = height
                latest.invalidate()
                schedule()
            }
        }
    }

    fun resizeSurface(surface: Surface, width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        synchronized(enqueueLock) {
            if (closed.get()) return
            trace("surface.resize") { "surface=${System.identityHashCode(surface)} width=$width height=$height" }
            val current = lease.get()?.takeIf { it.surface === surface } ?: return
            lease.set(SurfaceLease(surface, width, height))
            current.valid.set(false)
            attached.value = true
            post { releaseWindow(); latest.invalidate(); schedule() }
        }
    }

    /**
     * Wait at SurfaceHolder's lifetime boundary, bounded to avoid an unbounded UI hang.
     * False means destruction is NOT confirmed. Report it rather than throwing from Android's
     * surfaceDestroyed, and retain the barrier/failed state until GL cleanup actually finishes.
     * https://developer.android.com/reference/android/view/SurfaceHolder.Callback#surfaceDestroyed(android.view.SurfaceHolder)
     */
    fun detachSurface(surface: Surface): Boolean {
        val detachStarted = SystemClock.elapsedRealtimeNanos()
        trace("surface.detach.begin") { "surface=${System.identityHashCode(surface)} timeoutMs=2000" }
        val destroyed = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>()
        val completion = synchronized(enqueueLock) {
            lease.get()?.takeIf { it.surface === surface }?.let { current ->
                current.valid.set(false)
                lease.set(null)
            }
            attached.value = hasSurface
            if (closed.get()) terminated else {
                pendingTeardowns.incrementAndGet()
                thread.post {
                    try {
                        cancelFrame()
                        if (windowLease?.surface === surface) releaseWindow()
                        // A stale detach must not release a newer attachment's photo.
                        if (!hasSurface) releasePhoto()
                        latest.invalidate()
                    } catch (problem: Throwable) {
                        teardownFailed.set(true)
                        failure.set(problem)
                    } finally {
                        pendingTeardowns.decrementAndGet()
                        destroyed.countDown()
                    }
                    guarded { schedule() }
                }
                destroyed
            }
        }
        val completed = try { completion.await(2, TimeUnit.SECONDS) } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            failure.set(interrupted)
            false
        }
        trace("surface.detach.await") {
            "completed=$completed elapsedNs=${SystemClock.elapsedRealtimeNanos() - detachStarted} windows=${liveWindows.get()}"
        }
        val problem = failure.get() ?: surfaceDestroyFailure.get() ?:
            if (completion === terminated) shutdownFailure.get() else null
        if (!completed || problem != null) {
            sharedRuntime?.stopAccepting()
            if (sharedRuntime != null) close()
            teardownFailed.set(true)
            val reported = problem as? GpuSurfaceTeardownException ?: GpuSurfaceTeardownException(
                if (completed) "Could not destroy GPU preview EGL surface" else "GPU preview surface destruction is incomplete",
                problem,
            )
            GpuSurfaceProbe.failure("surface.detach.failure", reported)
            // This callback can run on the caller thread. Owners dispatch and generation-check UI work.
            runCatching { onError(reported) }.exceptionOrNull()?.let {
                GpuSurfaceProbe.failure("surface.detach.observer_failure", it)
            }
            return false
        }
        return true
    }

    /** Await cleanup off-main, without confusing a timed-out close with released GPU ownership. */
    fun awaitClosed(timeoutMillis: Long): Boolean {
        require(timeoutMillis >= 0)
        check(Looper.myLooper() !== Looper.getMainLooper()) { "Await preview cleanup off the UI thread" }
        val start = System.nanoTime()
        if (!terminated.await(timeoutMillis, TimeUnit.MILLISECONDS)) return false
        val elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
        val remainingMillis = (timeoutMillis - elapsedMillis).coerceAtLeast(0)
        return (if (warmRetirement) true else sharedRuntime?.awaitClosed(remainingMillis)
            ?: thread.awaitTermination(remainingMillis)) &&
            shutdownFailure.get() == null && surfaceDestroyFailure.get() == null &&
            ledger.allocatedBytes == 0L && ledger.textureCount == 0 && liveWindows.get() == 0 && window == null &&
            !frameScheduled &&
            retainedInput == null && retainedFaceAnalysis == null && retainedAnalysis == null && photo == null && enginePhoto == null && output == null
    }

    fun setStarted(value: Boolean) {
        trace("lifecycle.started") { "value=$value hasSurface=$hasSurface" }
        started.set(value)
        post {
            if (!value) { cancelFrame(); releaseWindow() }
            else if (photo == null && enginePhoto == null && !failed) retainedInput?.let { uploadPhoto(it) }
            latest.invalidate(); schedule()
        }
    }

    /** Tests/diagnostics: callback runs on GL, after previously accepted work. */
    fun snapshot(callback: (GpuPreviewSnapshot) -> Unit) = post {
        callback(GpuPreviewSnapshot(ledger.allocatedBytes, liveWindows.get(), drawCount, hasSurface))
    }

    private fun wake() {
        if (!closed.get() && wakeQueued.compareAndSet(false, true)) post {
            wakeQueued.set(false)
            // GPU_ENGINE §4.3: a new request after context loss rebuilds GPU state from the input.
            if (contextLost && recoverContextOnSubmit) {
                resetContext(); retainedInput?.let { uploadPhoto(it) }; latest.invalidate()
            }
            schedule()
        }
    }

    private fun post(block: () -> Unit) {
        synchronized(enqueueLock) {
            if (closed.get()) return
            thread.post { if (sharedRuntime == null || !closed.get()) guarded(block) }
        }
    }

    private fun trace(phase: String, detail: () -> String = { "" }) = GpuSurfaceProbe.event(phase) {
        "renderer=${System.identityHashCode(this)} ${detail()}"
    }

    private fun guarded(block: () -> Unit) {
        try { block() } catch (failure: Throwable) {
            sharedRuntime?.stopAccepting()
            GpuSurfaceProbe.failure("renderer.failure", failure)
            failed = true
            contextLost = generateSequence(failure) { it.cause }.any { it is GpuContextLostException }
            cancelFrame()
            runCatching { releaseWindow() }.exceptionOrNull()?.takeIf { it !== failure }?.let(failure::addSuppressed)
            if (contextLost) runCatching { releasePhoto() }.exceptionOrNull()?.let(failure::addSuppressed)
            onError(failure)
            if (sharedRuntime != null) close() // Product errors never return a context to the warm pool.
        }
    }

    private fun resetContext() {
        trace("context.reset.begin") { "lost=$contextLost windows=${liveWindows.get()} drawCount=$drawCount" }
        cancelFrame()
        var problem: Throwable? = null
        fun cleanup(block: () -> Unit) {
            try { block() } catch (failure: Throwable) {
                if (problem == null) problem = failure else problem!!.addSuppressed(failure)
            }
        }
        cleanup { releaseWindow() }
        cleanup { releasePhoto() }
        cleanup { engine?.close(); engine = null }
        cleanup { timer?.close() }; timer = null
        cleanup { egl?.close() }; egl = null
        // Lost EGL objects can report teardown errors; EGL owns their GL names. Accounting still
        // has to be empty before starting again. Do not hide an actual ownership cleanup failure.
        check(ledger.allocatedBytes == 0L) { "Preview resources survived context reset" }
        surfaceDestroyFailure.get()?.let { throw IllegalStateException("Previous EGL surface destruction failed", it) }
        failed = false; contextLost = false
        latest.invalidate()
        trace("context.reset.end") { "cleanupFailure=${problem != null}" }
        problem?.let { onError(it) }
    }

    private fun context(): EglContexts = egl ?: createContext()

    private fun createContext(): EglContexts {
        trace("context.create.begin")
        return (sharedRuntime?.context(checkNotNull(runtimeGeneration)) ?: EglContexts(thread, assets)).also { context ->
            context.makeOffscreenCurrent()
            egl = context
            val capabilities = GlCapabilities.inspect(context)
            capabilities.requireSupported()
            val extensions = capabilities.extensions
            linearFiltering = "GL_OES_texture_float_linear" in extensions
            timer = PreviewGpuTimer(context, "GL_EXT_disjoint_timer_query" in extensions)
            trace("context.create.end")
        }
    }

    private fun schedule() {
        thread.requireCurrent()
        if (closed.get() || failed || teardownFailed.get() || teardownPending || frameScheduled || (photo == null && enginePhoto == null)) return
        if (latest.next() == null && timer?.hasPending != true) return
        if (!started.get() || lease.get()?.valid?.get() != true) {
            trace("frame.deferred") { "started=${started.get()} hasSurface=$hasSurface drawCount=$drawCount" }
            return
        }
        val clock = choreographer ?: Choreographer.getInstance().also { choreographer = it }
        frameScheduled = true
        clock.postFrameCallback(callback)
    }

    private fun cancelFrame() {
        choreographer?.removeFrameCallback(callback)
        frameScheduled = false
    }

    private fun renderFrame(frameTime: Long) {
        if (closed.get() || failed || teardownFailed.get() || teardownPending) return
        timer?.poll()?.forEach(onFrame)
        val source = photo
        val fullPhoto = enginePhoto
        if (source == null && fullPhoto == null) return
        val current = lease.get()?.takeIf { it.valid.get() && started.get() } ?: return
        val pending = latest.beginFrame()
        if (pending == null) { schedule(); return }
        val request = pending.value
        run {
            val context = context()
            if (windowLease !== current || window == null) {
                releaseWindow()
                trace("window.create.begin") { "surface=${System.identityHashCode(current.surface)} drawCount=$drawCount" }
                window = context.createWindowTarget(current.surface); windowLease = current
                liveWindows.incrementAndGet()
                trace("window.create.end") { "windows=${liveWindows.get()}" }
            }
            context.makeCurrent(checkNotNull(window))
            val visibleHeight = presentationHeight.takeIf { it > 0 }?.coerceAtMost(current.height) ?: current.height
            val viewportY = current.height - visibleHeight
            GLES32.glBindFramebuffer(GLES32.GL_FRAMEBUFFER, 0)
            GLES32.glDisable(GLES32.GL_SCISSOR_TEST)
            GLES32.glClearColor(0f, 0f, 0f, 1f)
            GLES32.glClear(GLES32.GL_COLOR_BUFFER_BIT)
            val cpuStart = System.nanoTime()
            var decisions = GpuDecisions(0.0, 1.0)
            var work = GpuPreviewWork.INPUT
            timer?.begin()
            try {
                if (fullPhoto != null) {
                    val stats = checkNotNull(engine).renderPreview(fullPhoto, request.params,
                        StageClearGpuPreviewTarget(checkNotNull(window), current.width, visibleHeight, linearFiltering, viewportY),
                        request.display)
                    decisions = stats.decisions
                    work = stats.work
                } else {
                    val inputPhoto = checkNotNull(source)
                    work = when {
                        request.display.showBefore -> GpuPreviewWork.BEFORE
                        draw == null -> GpuPreviewWork.INPUT
                        else -> GpuPreviewWork.DEVELOP
                    }
                    val image = if (request.display.showBefore || draw == null) inputPhoto.input else {
                        val result = output ?: GpuTexture.create(context, ledger, inputPhoto.input.width, inputPhoto.input.height, GpuTexture.Format.RGBA32F).also { output = it }
                        draw.invoke(inputPhoto, request.params, result)
                        result
                    }
                    present(context, image, current.width, visibleHeight, request.display.rotationDegrees, linearFiltering = linearFiltering, viewportY = viewportY, view = request.display.view)
                }
            } catch (failure: Throwable) { timer?.cancelActive(); throw failure }
            timer?.end()
            val cpuNanos = System.nanoTime() - cpuStart
            // Detach/close can invalidate the lease while the driver is drawing.
            if (!current.valid.get() || closed.get() || teardownFailed.get()) {
                timer?.cancelActive()
                return
            }
            context.swapBuffers(checkNotNull(window))
            if (!current.valid.get() || closed.get() || teardownFailed.get()) {
                timer?.cancelActive()
                return
            }
            latest.rendered(request); drawCount++
            onPresented(request.params, request.display)
            trace("frame.drawn") { "drawCount=$drawCount windows=${liveWindows.get()} work=$work" }
            // Count from the first undrawn submit, including time spent in the previous slow draw.
            // beginFrame clears that timestamp so submissions during this draw start the next one.
            missedChangedFrames += ((frameTime - pending.dirtySinceNanos).coerceAtLeast(0L) / frameIntervalNanos)
            val frame = GpuPreviewFrame(GpuFrameStats(null, cpuNanos, decisions, work), frameTime, missedChangedFrames, ledger.allocatedBytes)
            // Complete the query around GPU work only (before swap); callbacks remain FIFO.
            timer?.complete(frame)?.forEach(onFrame) ?: onFrame(frame)
        }
        schedule() // A concurrent submit replaces the mailbox rather than appending another frame.
    }

    private fun releaseWindow() {
        // Keep an unsuccessful destroy represented. Never manufacture a zero-window state.
        surfaceDestroyFailure.get()?.let { throw it }
        val old = window
        if (old != null) {
            trace("window.destroy.begin") { "windows=${liveWindows.get()} drawCount=$drawCount" }
            try {
                destroyWindow(old); window = null; windowLease = null; liveWindows.decrementAndGet()
                trace("window.destroy.end") { "windows=${liveWindows.get()}" }
            } catch (failure: Throwable) {
                GpuSurfaceProbe.failure("window.destroy.failure", failure)
                val teardown = GpuSurfaceTeardownException("Could not destroy GPU preview EGL surface", failure)
                surfaceDestroyFailure.compareAndSet(null, teardown); throw teardown
            }
        }
    }
    private fun releasePhoto() {
        enginePhoto?.close(); enginePhoto = null
        val oldOutput = output; val oldPhoto = photo
        output = null; photo = null
        try { oldOutput?.close() } finally { oldPhoto?.input?.close() }
    }

    fun retireForReuse() = closeInternal(sharedRuntime != null)

    override fun close() = closeInternal(false)

    private fun closeInternal(keepContext: Boolean) {
        if (!keepContext) sharedRuntime?.stopAccepting()
        synchronized(enqueueLock) {
            if (!closed.compareAndSet(false, true)) return
            warmRetirement = keepContext
            trace("renderer.close.begin")
            lease.getAndSet(null)?.valid?.set(false); started.set(false)
            attached.value = false
            // Cleanup is accepted before quitSafely; no UI join. detachSurface can await terminated.
            thread.post {
                try {
                    cancelFrame()
                    try { releaseWindow() } finally {
                        try { retainedInput = null; retainedFaceAnalysis = null; retainedAnalysis = null; releasePhoto() } finally {
                            val closingEngine = engine.also { engine = null }
                            val closingTimer = timer.also { timer = null }
                            val closingContext = egl.also { egl = null }
                            try { closingEngine?.close() } finally {
                                try { closingTimer?.close() } finally {
                                    if (sharedRuntime == null) closingContext?.close()
                                }
                            }
                        }
                    }
                } catch (failure: Throwable) {
                    GpuSurfaceProbe.failure("renderer.close.failure", failure)
                    shutdownFailure.set(failure); onError(failure)
                } finally {
                    trace("renderer.close.end") { "windows=${liveWindows.get()} drawCount=$drawCount" }
                    if (sharedRuntime != null) {
                        val problem = shutdownFailure.get() ?: surfaceDestroyFailure.get() ?:
                            if (ledger.allocatedBytes != 0L || ledger.textureCount != 0 || liveWindows.get() != 0 ||
                                retainedInput != null || retainedFaceAnalysis != null || retainedAnalysis != null || photo != null || enginePhoto != null || output != null || frameScheduled)
                                IllegalStateException("Preview resources survived retirement") else null
                        try { sharedRuntime.release(checkNotNull(runtimeGeneration), problem) }
                        catch (failure: Throwable) { shutdownFailure.compareAndSet(null, failure) }
                        if (!keepContext || !sharedRuntime.reusable || problem != null || shutdownFailure.get() != null) {
                            warmRetirement = false
                            sharedRuntime.close()
                        }
                    } else thread.close()
                    terminated.countDown()
                }
            }
        }
    }

}

/** Borrowed texture sampling state is restored even when drawing fails. */
internal fun present(egl: EglContexts, image: GpuTexture, width: Int, height: Int, rotation: Int, target: GpuTexture? = null,
    linearFiltering: Boolean = false, viewportY: Int = 0, view: GpuPresentView = GpuPresentView.Identity) {
    egl.requireCurrent()
    // GL_LINEAR on RGBA32F needs OES_texture_float_linear; core ES uses the same four-tap
    // interpolation in the display shader instead of raising the engine's minimum capabilities.
    val filtering = if (linearFiltering) GLES32.GL_LINEAR else GLES32.GL_NEAREST
    GLES32.glActiveTexture(GLES32.GL_TEXTURE0)
    GLES32.glBindTexture(GLES32.GL_TEXTURE_2D, image.textureId)
    val oldMin = IntArray(1); val oldMag = IntArray(1)
    GLES32.glGetTexParameteriv(GLES32.GL_TEXTURE_2D, GLES32.GL_TEXTURE_MIN_FILTER, oldMin, 0)
    GLES32.glGetTexParameteriv(GLES32.GL_TEXTURE_2D, GLES32.GL_TEXTURE_MAG_FILTER, oldMag, 0)
    try {
        GLES32.glTexParameteri(GLES32.GL_TEXTURE_2D, GLES32.GL_TEXTURE_MIN_FILTER, filtering)
        GLES32.glTexParameteri(GLES32.GL_TEXTURE_2D, GLES32.GL_TEXTURE_MAG_FILTER, filtering)
        egl.passes().run(FragmentPass(egl.shaders().fragment("display/present.frag"), listOf(TextureInput("s_input", image, 0)), target,
            GpuViewport(0, viewportY, width, height), uniforms = { id ->
                GLES32.glUniform1f(egl.shaders().uniformLocation(id, "u_viewportY"), viewportY.toFloat())
                GLES32.glUniform2f(egl.shaders().uniformLocation(id, "u_surfaceSize"), width.toFloat(), height.toFloat())
                GLES32.glUniform1i(egl.shaders().uniformLocation(id, "u_rotation"), rotation)
                GLES32.glUniform1i(egl.shaders().uniformLocation(id, "u_linearFiltering"), if (linearFiltering) 1 else 0)
                GLES32.glUniform1f(egl.shaders().uniformLocation(id, "u_viewScale"), view.scale)
                GLES32.glUniform2f(egl.shaders().uniformLocation(id, "u_viewPan"), view.panX, view.panY)
            }))
    } finally {
        GLES32.glActiveTexture(GLES32.GL_TEXTURE0)
        GLES32.glBindTexture(GLES32.GL_TEXTURE_2D, image.textureId)
        GLES32.glTexParameteri(GLES32.GL_TEXTURE_2D, GLES32.GL_TEXTURE_MIN_FILTER, oldMin[0])
        GLES32.glTexParameteri(GLES32.GL_TEXTURE_2D, GLES32.GL_TEXTURE_MAG_FILTER, oldMag[0])
    }
}

/** EXT timer uses core query entry points with EXT enum; samples stay paired with their frames. */
private class PreviewGpuTimer(private val egl: EglContexts, private val supported: Boolean) : AutoCloseable {
    private data class Pending(val query: Int, val frame: GpuPreviewFrame)
    private val queries = ArrayDeque<Pending>()
    private val availableQueries = ArrayDeque<Int>()
    private val queryValue = IntArray(1)
    private var active = 0
    private var ended = 0
    val hasPending get() = queries.isNotEmpty()
    fun begin() {
        if (!supported || queries.size >= 4) return
        active = availableQueries.removeFirstOrNull() ?: run {
            queryValue[0] = 0
            GLES32.glGenQueries(1, queryValue, 0)
            queryValue[0]
        }
        GLES32.glBeginQuery(0x88BF, active) // GL_TIME_ELAPSED_EXT
    }
    fun end() {
        if (active == 0) return
        GLES32.glEndQuery(0x88BF); ended = active; active = 0
    }
    fun complete(frame: GpuPreviewFrame): List<GpuPreviewFrame> {
        if (ended == 0) {
            // Preserve frame ordering even when the bounded query pool is full.
            val ready = discardPending()
            return ready + frame
        }
        queries.addLast(Pending(ended, frame)); ended = 0
        return emptyList()
    }
    fun poll(): List<GpuPreviewFrame> {
        if (!supported || queries.isEmpty()) return emptyList()
        queryValue[0] = 0
        GLES32.glGetIntegerv(0x8FBB, queryValue, 0)
        val disjoint = queryValue[0]
        if (disjoint != 0) return discardPending()
        val ready = mutableListOf<GpuPreviewFrame>()
        while (queries.isNotEmpty()) {
            val item = queries.first()
            queryValue[0] = 0
            GLES32.glGetQueryObjectuiv(item.query, GLES32.GL_QUERY_RESULT_AVAILABLE, queryValue, 0)
            if (queryValue[0] == 0) break
            queryValue[0] = 0
            GLES32.glGetQueryObjectuiv(item.query, GLES32.GL_QUERY_RESULT, queryValue, 0)
            val result = queryValue[0].toLong() and 0xffffffffL
            queries.removeFirst()
            availableQueries.addLast(item.query)
            // 32-bit query results saturate; do not report the sentinel as a measured duration.
            ready += item.frame.copy(stats = item.frame.stats.copy(gpuNanos = result.takeIf { it < 0xffffffffL }))
        }
        return ready
    }
    private fun discardPending(): List<GpuPreviewFrame> {
        val frames = queries.map { it.frame }
        if (queries.isNotEmpty()) egl.releaseResource { GLES32.glDeleteQueries(queries.size, queries.map { it.query }.toIntArray(), 0) }
        queries.clear()
        return frames
    }
    fun cancelActive() {
        if (active != 0) end()
        if (ended != 0) egl.releaseResource { GLES32.glDeleteQueries(1, intArrayOf(ended), 0) }
        ended = 0
    }
    override fun close() {
        try {
            egl.releaseResource { cancelActive() }
        } finally {
            try { discardPending() } finally {
                try {
                    if (availableQueries.isNotEmpty()) egl.releaseResource {
                        GLES32.glDeleteQueries(availableQueries.size, availableQueries.toIntArray(), 0)
                    }
                } finally {
                    active = 0
                    ended = 0
                    availableQueries.clear()
                }
            }
        }
    }
}
