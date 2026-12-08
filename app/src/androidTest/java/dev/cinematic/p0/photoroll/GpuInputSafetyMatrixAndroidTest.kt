package dev.cinematic.p0.photoroll

import dev.cinematic.p0.gpu.diag.renderForTest
import dev.cinematic.p0.gpu.GpuStagePoint
import android.content.*
import android.content.ComponentCallbacks2
import android.content.ContentResolver
import android.content.Context
import android.content.ContextWrapper
import android.content.res.AssetManager
import android.graphics.SurfaceTexture
import android.net.Uri
import android.opengl.EGL14
import android.os.*
import android.os.Bundle
import android.os.CancellationSignal
import android.os.OperationCanceledException
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.*
import android.util.Log
import android.view.Surface
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.*
import dev.cinematic.p0.CaptureTheme
import dev.cinematic.p0.face.FaceAnalysisResult
import dev.cinematic.p0.gpu.*
import dev.cinematic.p0.gpu.preview.*
import dev.cinematic.p0.gpu.preview.GpuInputAdmissionRefused
import dev.cinematic.p0.gpu.preview.GpuInputPublication
import dev.cinematic.p0.gpu.preview.GpuInputRequestDeadline
import dev.cinematic.p0.gpu.preview.GpuPreviewRenderer
import dev.cinematic.p0.gpu.preview.GpuPreviewSnapshot
import dev.cinematic.p0.gpu.preview.GpuPreviewSurface
import dev.cinematic.p0.jpegrender.original.*
import dev.cinematic.p0.jpegrender.original.requireGpuInputSafetyFixture
import dev.cinematic.p0.photoedit.PhotoEditValues
import dev.cinematic.p0.raw.LinearSrgbImage
import dev.cinematic.p0.raw.PhotoAdjustments
import dev.cinematic.p0.rawcapture.*
import dev.cinematic.p0.rawcapture.AndroidManualDevelopQueue
import dev.cinematic.p0.rawcapture.AndroidManualOriginal24Saves
import dev.cinematic.p0.rawcapture.ManualDevelopConditions
import dev.cinematic.p0.rawcapture.DevelopExecution
import dev.cinematic.p0.testing.writeSyntheticTrialDng
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.regex.Pattern
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestRule
import org.junit.runner.RunWith

/** T3 M1. Original test names are stable method selectors. */
@RunWith(AndroidJUnit4::class)
class GpuInputSafetyMatrixAndroidTest {
    private val fixture = SyntheticFixtureRule()

    @get:Rule val uiFixture = TestRule { base, description ->
        when (description.methodName) {
            "surfaceRecreationAndInputDeliveredWithoutSurfaceRenderOnResume",
            "visibleContextLossRetryAndActivityTrimKeepOriginalAndRetireEveryPreviewOwner",
            "filesSelectsOnlyOwnedSyntheticDngAndProductGpuRendersIt" -> fixture.apply(base, description)
            else -> base
        }
    }

    // A13 — GpuInputOwnershipSafetyAndroidTest
    @Test fun oldSurfaceDetachCannotClearNewAttachmentNotification() {
        requireGpuInputSafetyFixture()
        Ownership().oldSurfaceDetachCannotClearNewAttachmentNotification()
    }

    @Test fun contextRejectsWrongThreadDrawAndCloseAndClosedUseWithoutLosingOwner() {
        requireGpuInputSafetyFixture()
        Ownership().contextRejectsWrongThreadDrawAndCloseAndClosedUseWithoutLosingOwner()
    }

    @Test fun unboundContextIsRejectedThenClosedBeforeNextContext() {
        requireGpuInputSafetyFixture()
        Ownership().unboundContextIsRejectedThenClosedBeforeNextContext()
    }

    // A74 — GpuInputAdmissionSafetyAndroidTest
    @Test fun productWaitPreservesCancellationAndReadFailureIdentity() =
        Admission().productWaitPreservesCancellationAndReadFailureIdentity()

    @Test fun rejectedAndCancelledInputsKeepPrimaryFailureAndReleaseAdmissionBeforeNextInput() =
        Admission().rejectedAndCancelledInputsKeepPrimaryFailureAndReleaseAdmissionBeforeNextInput()

    // A77 — GpuInputSurfaceSafetyAndroidTest
    @Test fun surfaceRecreationAndInputDeliveredWithoutSurfaceRenderOnResume() =
        SurfaceResume(fixture).surfaceRecreationAndInputDeliveredWithoutSurfaceRenderOnResume()

    // A76 — GpuInputLifecycleSafetyAndroidTest
    @Test fun visibleContextLossRetryAndActivityTrimKeepOriginalAndRetireEveryPreviewOwner() =
        PreviewLifecycle(fixture).visibleContextLossRetryAndActivityTrimKeepOriginalAndRetireEveryPreviewOwner()

    // A75 — GpuInputFilesSafetyAndroidTest
    @Test fun filesSelectsOnlyOwnedSyntheticDngAndProductGpuRendersIt() =
        DocumentsInput(fixture).filesSelectsOnlyOwnedSyntheticDngAndProductGpuRendersIt()

    /** Ordinary-debug counterparts of diagnostic ownership assertions; no CPU image reference. */
    private class Ownership {
        fun oldSurfaceDetachCannotClearNewAttachmentNotification() {
            val renderer = GpuPreviewRenderer(InstrumentationRegistry.getInstrumentation().targetContext.assets)
            val firstTexture = SurfaceTexture(false)
            val secondTexture = SurfaceTexture(false)
            val first = Surface(firstTexture)
            val second = Surface(secondTexture)
            try {
                assertFalse(renderer.surfaceAttached.value)
                renderer.attachSurface(first, 16, 16)
                assertTrue(renderer.surfaceAttached.value)
                renderer.attachSurface(second, 16, 16)
                renderer.detachSurface(first)
                assertTrue(renderer.hasSurface)
                assertTrue("Old detach must not publish false for the new lease", renderer.surfaceAttached.value)
                renderer.resizeSurface(first, 32, 32)
                assertTrue(renderer.surfaceAttached.value)
                renderer.detachSurface(second)
                assertFalse(renderer.hasSurface)
                assertFalse(renderer.surfaceAttached.value)
                renderer.attachSurface(first, 16, 16)
                renderer.close()
                assertFalse(renderer.surfaceAttached.value)
                renderer.detachSurface(first)
            } finally {
                renderer.close()
                assertTrue("Surface release follows the GL shutdown barrier", renderer.awaitClosed(10_000))
                first.release(); second.release()
                firstTexture.release(); secondTexture.release()
            }
        }

        fun contextRejectsWrongThreadDrawAndCloseAndClosedUseWithoutLosingOwner() {
            val assets = InstrumentationRegistry.getInstrumentation().context.assets
            GlThread().use { thread ->
                val egl = thread.call { EglContexts(thread, assets) }
                val ledger = GpuMemoryLedger()
                try {
                    val program = thread.call { egl.shaders().fragment("contract/copy.frag") }
                    val graph = thread.call { egl.passes() }
                    val texture = thread.call { GpuTexture.create(egl, ledger, 2, 2, GpuTexture.Format.RGBA32F) }
                    try {
                        assertThrows(IllegalStateException::class.java) { egl.requireCurrent() }
                        assertThrows(IllegalStateException::class.java) { egl.close() }
                        assertThrows(IllegalStateException::class.java) { graph.run(FragmentPass(program, emptyList(), texture)) }
                        thread.call {
                            egl.requireCurrent()
                            assertSame(program, egl.shaders().fragment("contract/copy.frag"))
                            assertSame(graph, egl.passes())
                            assertEquals(1, ledger.textureCount)
                        }
                    } finally { thread.call { texture.close() } }
                    thread.call {
                        assertEquals(0L, ledger.allocatedBytes)
                        assertEquals(0, ledger.textureCount)
                        egl.close(); egl.close()
                        assertEquals(EGL14.EGL_NO_CONTEXT, EGL14.eglGetCurrentContext())
                        assertThrows(IllegalStateException::class.java) { egl.requireCurrent() }
                        assertThrows(IllegalStateException::class.java) { egl.shaders() }
                        assertThrows(IllegalStateException::class.java) { program.id }
                        EglContexts(thread, assets).use { next -> next.requireCurrent() }
                        assertEquals(EGL14.EGL_NO_CONTEXT, EGL14.eglGetCurrentContext())
                    }
                } finally { thread.call { egl.close() } }
            }
        }

        fun unboundContextIsRejectedThenClosedBeforeNextContext() {
            val assets = InstrumentationRegistry.getInstrumentation().context.assets
            GlThread().use { thread -> thread.call {
                EglContexts(thread, assets).use { egl ->
                    val display = EGL14.eglGetCurrentDisplay()
                    assertTrue(EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE,
                        EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT))
                    assertThrows(IllegalStateException::class.java) { egl.requireCurrent() }
                    assertEquals("Rejected use must not silently bind/recreate a context",
                        EGL14.EGL_NO_CONTEXT, EGL14.eglGetCurrentContext())
                }
                assertEquals(EGL14.EGL_NO_CONTEXT, EGL14.eglGetCurrentContext())
                EglContexts(thread, assets).use { next -> next.requireCurrent() }
                assertEquals(EGL14.EGL_NO_CONTEXT, EGL14.eglGetCurrentContext())
            } }
        }
    }

    /** One fresh instrumentation process; real product input IO over private synthetic DNGs only. */
    private class Admission {
        fun productWaitPreservesCancellationAndReadFailureIdentity() {
            requireGpuInputSafetyFixture()
            val malformed = object : RuntimeException() {
                override val cause: Throwable get() = error("Synthetic inaccessible cause")
            }
            val failures = listOf(OperationCanceledException(), java.util.concurrent.CancellationException(),
                dev.cinematic.p0.rawcapture.DngVerificationStopped(), IOException("synthetic read"), malformed)
            for (primary in failures) {
                val future = java.util.concurrent.CompletableFuture<Unit>().apply { completeExceptionally(primary) }
                val actual = runCatching { awaitTrialPreview(future, CancellationSignal(), awaitCancelledOwner = true) }.exceptionOrNull()
                assertSame("The product wait must not relabel or inspect an arbitrary cause chain", primary, actual)
            }
            for (primary in listOf(OperationCanceledException(), java.util.concurrent.CancellationException(),
                dev.cinematic.p0.rawcapture.DngVerificationStopped(), IOException("synthetic wrapped read"))) {
                val future = java.util.concurrent.CompletableFuture<Unit>().apply {
                    completeExceptionally(java.util.concurrent.CompletionException(primary))
                }
                assertSame(primary, runCatching { awaitTrialPreview(future, CancellationSignal(), true) }.exceptionOrNull())
            }
            assertEquals(17, awaitTrialPreview(java.util.concurrent.CompletableFuture.completedFuture(17), CancellationSignal()))
        }

        fun rejectedAndCancelledInputsKeepPrimaryFailureAndReleaseAdmissionBeforeNextInput() {
            requireGpuInputSafetyFixture()
            val target = InstrumentationRegistry.getInstrumentation().targetContext
            val root = File.createTempFile("gpu-input-safety-", ".tmp", target.cacheDir.canonicalFile)
            check(root.delete() && root.mkdir())
            val fixtureContext = object : ContextWrapper(target) { override fun getCacheDir(): File = root }
            val provider = GpuProductInputAndroidTest.Provider(fixtureContext, 64, 48)
            val resolver = ContentResolver.wrap(provider)
            val storageReads = AtomicInteger()
            val app = object : ContextWrapper(target) {
                override fun getApplicationContext(): Context = this
                override fun getContentResolver(): ContentResolver = resolver
                override fun getNoBackupFilesDir(): File {
                    storageReads.incrementAndGet()
                    return File(root, "private").apply { check(isDirectory || mkdir()) }
                }
            }
            val ready = PhotoRollResources(true, 0, false, 2L * 1024 * 1024 * 1024,
                PhotoRollCameraSnapshot(false, false, false, false), true, true)
            val repository = PhotoRollRepository(resolver, target.packageName)
            var succeeded = false
            var conditionsOwned = false
            try {
                AndroidManualDevelopQueue.get(app).manualOriginalIo { Unit }.get(30, TimeUnit.SECONDS)
                check(storageReads.get() > 0) { "Run this class in a fresh isolated instrumentation process" }
                DevelopExecution.updateConditions(ready.developConditions(true))
                conditionsOwned = true
                fun open(uri: Uri = provider.uri(1), signal: CancellationSignal = CancellationSignal(),
                    resources: PhotoRollResources = ready, fromFiles: Boolean = false,
                    admitted: (Throwable?) -> Unit = {}) = GpuPhotoRollInputs.open(app, { resources }, repository,
                    uri, fromFiles, 64L * 1024 * 1024, signal,
                    GpuInputRequestDeadline(nowMillis = SystemClock::elapsedRealtime), admitted) { false }
                fun closedAdmission() {
                    val attempt = DevelopExecution.tryStartGpuInputPreviewObserved(ready.developConditions(true)).attempt
                    assertNotNull("Failed input must release its confirmed-closed token", attempt)
                    check(DevelopExecution.completeAfterResourcesClosed(checkNotNull(attempt)))
                    assertTrue("All source FDs must be closed before another input", provider.readers.none { it.fileDescriptor.valid() })
                    assertEquals(0, provider.writes.get())
                    provider.verifyUnchanged()
                }
                val initialReads = provider.opens.get()
                val cancelled = assertThrows(ExecutionException::class.java) {
                    open(signal = CancellationSignal().apply { cancel() }).get(30, TimeUnit.SECONDS)
                }
                assertTrue(cancelled.cause is OperationCanceledException)
                assertEquals(initialReads, provider.opens.get())
                closedAdmission()

                repeat(2) {
                    val rejected = assertThrows(ExecutionException::class.java) {
                        open(Uri.parse("content://invalid.example/document/test.dng"), fromFiles = true)
                            .get(30, TimeUnit.SECONDS)
                    }
                    assertTrue(rejected.cause is PhotoRollSourceFailure)
                    assertEquals(initialReads, provider.opens.get())
                    closedAdmission()
                }
                val unconfirmed = assertThrows(ExecutionException::class.java) {
                    open(resources = ready.copy(foreground = null)).get(30, TimeUnit.SECONDS)
                }
                assertTrue(unconfirmed.cause is GpuInputAdmissionRefused)
                assertEquals(initialReads, provider.opens.get())
                closedAdmission()

                // Cleanup may cancel the request and fail after token release. Neither fact may replace
                // the primary read/admission callback failure with a cancellation or a cleanup exception.
                for (failCleanup in listOf(false, true)) {
                    val signal = CancellationSignal()
                    val primary = IOException("synthetic primary input failure")
                    val cleanup = IOException("synthetic released observer failure")
                    val releases = AtomicInteger()
                    GpuPhotoRollInputs.observeForDiagnostics(object : GpuPhotoRollInputs.DiagnosticObserver {
                        override fun released() {
                            releases.incrementAndGet()
                            signal.cancel()
                            if (failCleanup) throw cleanup
                        }
                    }).use {
                        val failure = assertThrows(ExecutionException::class.java) {
                            open(signal = signal, admitted = { refusal -> assertNull(refusal); throw primary })
                                .get(30, TimeUnit.SECONDS)
                        }
                        assertSame(primary, failure.cause)
                        assertTrue(signal.isCanceled)
                        assertEquals(1, releases.get())
                        assertEquals(if (failCleanup) listOf(cleanup) else emptyList<Throwable>(), primary.suppressed.toList())
                    }
                    assertEquals(initialReads, provider.opens.get())
                    closedAdmission()
                }

                val preflightEntered = CountDownLatch(1)
                val releasePreflight = CountDownLatch(1)
                val stopped = CancellationSignal()
                val closed = AtomicInteger()
                GpuPhotoRollInputs.observeForDiagnostics(object : GpuPhotoRollInputs.DiagnosticObserver {
                    override fun preflightOpened() {
                        preflightEntered.countDown()
                        check(releasePreflight.await(30, TimeUnit.SECONDS))
                    }
                    override fun released() { closed.incrementAndGet() }
                }).use {
                    val inFlight = open(signal = stopped)
                    try {
                        assertTrue(preflightEntered.await(30, TimeUnit.SECONDS))
                        stopped.cancel()
                        assertFalse("Cancellation request is not resource-close acknowledgement", inFlight.isDone)
                        assertEquals(0, closed.get())
                        val second = DevelopExecution.tryStartGpuInputPreviewObserved(ready.developConditions(true)).attempt
                        if (second != null) {
                            DevelopExecution.completeAfterResourcesClosed(second)
                            fail("An in-flight cancelled input must retain admission until actual close")
                        }
                    } finally { releasePreflight.countDown() }
                    val failure = assertThrows(ExecutionException::class.java) { inFlight.get(30, TimeUnit.SECONDS) }
                    assertTrue(failure.cause is dev.cinematic.p0.rawcapture.DngVerificationStopped)
                    assertEquals(1, closed.get())
                    closedAdmission()
                }

                val next = open().get(30, TimeUnit.SECONDS)
                assertEquals(provider.uri(1), next.original.uri)
                assertEquals(32, next.image.width)
                assertEquals(24, next.image.height)
                assertTrue("The next selection must really decode native input", provider.opens.get() > initialReads)
                closedAdmission()
                val inputBits = next.image.copyPixels().map { it.toRawBits() }.toIntArray()
                GlThread().use { thread -> thread.call {
                    EglContexts(thread, target.assets).use { egl ->
                        GlCapabilities.inspect(egl).requireSupported()
                        val ledger = GpuMemoryLedger(GpuMemoryLedger.PREVIEW_BUDGET)
                        DefaultStageClearGpu(egl, ledger, GpuFrameMode.FULL_RECOMPUTE, createPresenter = windowTestPresenter(egl, ledger)).use { engine ->
                            engine.openPhoto(next.image) { false }.use { photo ->
                                for (params in listOf(GpuRenderParams(0.0, PhotoAdjustments.NONE),
                                    GpuRenderParams(1.0, PhotoAdjustments(60.0, 1.0)))) {
                                    val output = engine.renderForTest(photo, params, GpuStagePoint.DISPLAY8)
                                    assertEquals(next.image.width, output.width)
                                    assertEquals(next.image.height, output.height)
                                    assertTrue(output.copyPixels().all { it.isFinite() })
                                }
                                assertEquals(1, engine.photoAnalysisCount)
                            }
                        }
                        assertEquals(0L, ledger.allocatedBytes)
                        assertEquals(0, ledger.textureCount)
                        assertTrue(ledger.peakAllocatedBytes <= GpuMemoryLedger.PREVIEW_BUDGET)
                    }
                } }
                assertArrayEquals(inputBits, next.image.copyPixels().map { it.toRawBits() }.toIntArray())
                closedAdmission()
                succeeded = true
            } finally {
                if (conditionsOwned) DevelopExecution.updateConditions(ManualDevelopConditions())
                // Retain private evidence after any failed/uncertain owner assertion. No shared row exists.
                if (succeeded) {
                    check(root.canonicalFile.parentFile == target.cacheDir.canonicalFile)
                    check(root.name.startsWith("gpu-input-safety-"))
                    check(root.deleteRecursively())
                }
            }
        }
    }

    /** The real Compose surface and GL owner; only input IO is a private native fixture. */
    private class SurfaceResume(private val fixture: SyntheticFixtureRule) {
        private val instrumentation = InstrumentationRegistry.getInstrumentation()

        fun surfaceRecreationAndInputDeliveredWithoutSurfaceRenderOnResume() {
            requireGpuInputSafetyFixture()
            val context = instrumentation.targetContext
            val root = File.createTempFile("gpu-surface-input-", ".tmp", context.cacheDir.canonicalFile)
            check(root.delete() && root.mkdir())
            val input = File(root, "input.dng")
            input.outputStream().use { writeSyntheticTrialDng(it, 64, 48, 1) }
            val source = SharedOriginalReference("content://example.test/gpu-surface/input",
                DngContentVerifier.identify(input.length(), { input.inputStream() }), OriginalGrant.USER_SELECTED)
            val geometry = ParcelFileDescriptor.open(input, ParcelFileDescriptor.MODE_READ_ONLY).use {
                Original24Preflight.inspect(it.fd, CancellationSignal())
            }
            val image = Original24PreviewSession(source, File(root, "native"), {}, geometry) { input.inputStream() }.use {
                it.loadGpuAsShotInput().also { _ -> assertFalse(it.hasUnreleasedResources) }
            }
            val imageBits = image.copyPixels().map { it.toRawBits() }.toIntArray()
            val owner = GpuPhotoRollSession(context.assets)
            val visible = mutableStateOf(true)
            fixture.content = { if (visible.value) GpuPreviewSurface(owner.renderer, Modifier.fillMaxSize()) }
            var succeeded = false
            try {
                ActivityScenario.launch(PhotoRollActivity::class.java).use { scenario ->
                    val initial = PhotoEditValues(.5, 0.0, 0.0)
                    owner.submit(initial)
                    owner.renderer.openPhoto(image)
                    await { owner.failure.value?.let { throw AssertionError("GPU surface failure", it) }
                        owner.presented.value == initial && snapshot(owner).windowCount == 1 }
                    val before = snapshot(owner)
                    // Remove only the Compose surface. This must not close/recreate the photo owner.
                    scenario.onActivity { visible.value = false }
                    await { snapshot(owner).let { !it.surfaceAttached && it.windowCount == 0 } }
                    scenario.onActivity { visible.value = true }
                    await { snapshot(owner).let { it.drawCount > before.drawCount && it.windowCount == 1 } }
                    assertNull(owner.failure.value)

                    scenario.moveToState(Lifecycle.State.CREATED)
                    await { snapshot(owner).let { !it.surfaceAttached && it.windowCount == 0 } }
                    val paused = snapshot(owner)
                    val replacement = PhotoEditValues(.8, 20.0, .5)
                    owner.submit(replacement)
                    owner.renderer.openPhoto(image)
                    val pending = snapshot(owner) // GL barrier after the input mailbox is consumed.
                    assertEquals("No presentation without a window", paused.drawCount, pending.drawCount)
                    assertEquals(0, pending.windowCount)
                    scenario.moveToState(Lifecycle.State.RESUMED)
                    await { owner.presented.value == replacement && snapshot(owner).let {
                        it.drawCount > pending.drawCount && it.windowCount == 1 && it.allocatedBytes > 0L } }
                    assertNull(owner.failure.value)
                    assertArrayEquals(imageBits, image.copyPixels().map { it.toRawBits() }.toIntArray())
                    DngContentVerifier.verify(source.fingerprint, { input.inputStream() })
                }
                owner.close()
                assertTrue(owner.renderer.awaitClosed(10_000))
                GpuPhotoRollRetiredOwners.releaseBeforeOpen()
                succeeded = true
            } finally {
                owner.close()
                assertTrue(owner.renderer.awaitClosed(10_000))
                GpuPhotoRollRetiredOwners.releaseBeforeOpen()
                if (succeeded) { assertTrue(input.delete()); assertTrue(root.delete()) }
            }
        }

        private fun snapshot(owner: GpuPhotoRollSession): GpuPreviewSnapshot {
            val queue = LinkedBlockingQueue<GpuPreviewSnapshot>()
            owner.renderer.snapshot { queue.offer(it) }
            return checkNotNull(queue.poll(10, TimeUnit.SECONDS))
        }
        private fun await(condition: () -> Boolean) {
            val until = SystemClock.uptimeMillis() + 30_000
            do {
                instrumentation.waitForIdleSync()
                if (condition()) return
                SystemClock.sleep(20)
            } while (SystemClock.uptimeMillis() < until)
            error("GPU surface condition did not complete")
        }
    }

    /** Real product UI and Activity trim dispatch, with private synthetic 12MP sources.
     * onTrimMemory is directly injected, not claimed to be delivered by the OS. No export/physical QA. */
    private class PreviewLifecycle(private val fixture: SyntheticFixtureRule) {
        private val instrumentation = InstrumentationRegistry.getInstrumentation()

        @Suppress("DEPRECATION")
        fun visibleContextLossRetryAndActivityTrimKeepOriginalAndRetireEveryPreviewOwner() {
            requireGpuInputSafetyFixture()
            val target = instrumentation.targetContext
            val root = File.createTempFile("gpu-lifecycle-private-", ".tmp", target.cacheDir)
            check(root.delete() && root.mkdir())
            val storage = object : ContextWrapper(target) {
                override fun getNoBackupFilesDir() = File(root, "store").apply { mkdirs() }
                override fun getCacheDir() = File(root, "cache").apply { mkdirs() }
            }
            val provider = GpuProductInputAndroidTest.Provider(storage, 4000, 3000)
            val resolver = ContentResolver.wrap(provider)
            val app = object : ContextWrapper(storage) {
                override fun getApplicationContext(): Context = this
                override fun getContentResolver(): ContentResolver = resolver
            }
            val queue = AndroidManualDevelopQueue.get(app)
            queue.manualOriginalIo { Unit }.get(60, TimeUnit.SECONDS)
            val publications = MutableStateFlow(GpuInputPublication())
            val observer = PhotoRollResourceObserver(app, DevelopExecution::updateConditions,
                onPublication = { observation -> publications.update { GpuInputPublication(it.sequence + 1, observation) } })
            val renderer = ManualDevelopPhotoRollRenderer(app, observer::snapshot)
            val repository = PhotoRollRepository(resolver, target.packageName)
            val selected = mutableIntStateOf(1)
            val owners = CopyOnWriteArrayList<Owner>()
            val failNext = AtomicBoolean()
            val firstFrameBarrier = AtomicReference<Pair<CountDownLatch, CountDownLatch>>()
            fun newSession(assets: AssetManager): GpuPhotoRollSession {
                val ledger = AtomicReference<GpuMemoryLedger>()
                val dimensions = AtomicReference<Pair<Int, Int>>()
                val session = GpuPhotoRollSession(assets) { egl, memory ->
                    check(ledger.compareAndSet(null, memory)) { "Failed owner automatically created another engine" }
                    val real = DefaultStageClearGpu(egl, memory, createPresenter = windowTestPresenter(egl, memory))
                    object : StageClearGpu by real {
                        override fun openPhoto(input: LinearSrgbImage, stop: () -> Boolean): StageClearGpuPhoto {
                            dimensions.set(input.width to input.height)
                            return real.openPhoto(input, stop)
                        }
                        // 製品の実経路（GpuPreviewRenderer.uploadPhoto）は引数3つの openPhoto を呼ぶため、こちらでも寸法を記録する。
                        override fun openPhoto(input: LinearSrgbImage, faceAnalysis: FaceAnalysisResult?,
                            stop: () -> Boolean): StageClearGpuPhoto {
                            dimensions.set(input.width to input.height)
                            return real.openPhoto(input, faceAnalysis, stop)
                        }
                        override fun renderPreview(photo: StageClearGpuPhoto, params: GpuRenderParams,
                            target: GpuPreviewTarget, display: GpuDisplayOptions): GpuFrameStats {
                            firstFrameBarrier.getAndSet(null)?.let { (entered, release) ->
                                entered.countDown()
                                check(release.await(60, TimeUnit.SECONDS)) { "First frame barrier timed out" }
                            }
                            if (failNext.compareAndSet(true, false)) throw GpuContextLostException("Synthetic editor context loss")
                            return real.renderPreview(photo, params, target, display)
                        }
                    }
                }
                owners += Owner(session, ledger, dimensions)
                return session
            }
            fixture.content = {
                val host = checkNotNull(LocalActivity.current) as PhotoRollActivity
                val uiContext = remember(host) { object : ContextWrapper(host) {
                    override fun getApplicationContext(): Context = app
                    override fun getContentResolver(): ContentResolver = resolver
                    override fun getNoBackupFilesDir() = app.noBackupFilesDir
                    override fun getCacheDir() = app.cacheDir
                } }
                val lifecycle = LocalLifecycleOwner.current.lifecycle
                val state by lifecycle.currentStateFlow.collectAsState()
                DisposableEffect(lifecycle) {
                    val events = LifecycleEventObserver { _, event -> when (event) {
                        Lifecycle.Event.ON_START -> observer.start()
                        Lifecycle.Event.ON_RESUME -> observer.foreground(true)
                        Lifecycle.Event.ON_PAUSE -> observer.foreground(false)
                        Lifecycle.Event.ON_STOP -> observer.stop()
                        else -> Unit
                    } }
                    lifecycle.addObserver(events)
                    onDispose { lifecycle.removeObserver(events); observer.stop() }
                }
                CompositionLocalProvider(LocalContext provides uiContext) {
                    CaptureTheme {
                        key(selected.intValue) {
                            GpuPhotoRollEditor(repository, renderer, provider.uri(selected.intValue).toString(), false,
                                "SYNTHETIC", state.isAtLeast(Lifecycle.State.RESUMED), publications, host.previewTrimEpoch,
                                {}, Modifier.fillMaxSize().safeDrawingPadding(), createSession = ::newSession)
                        }
                    }
                }
            }
            try {
                ActivityScenario.launch(PhotoRollActivity::class.java).use { scenario ->
                    await("first full-pipeline presentation") { saveReady() && owners.lastOrNull()?.session?.presented?.value != null }
                    assertEquals(1024 to 768, owners.last().dimensions.get())
                    val first = owners.last()
                    val initialReads = provider.opens.get()
                    val beforeGesture = checkNotNull(first.session.presented.value)
                    click("強さ")
                    val bounds = android.graphics.Rect().also { awaitNode("強さ", range = true).getBoundsInScreen(it) }
                    val records = PreviewGestureDriver(instrumentation.uiAutomation).drag(2,
                        bounds.exactCenterX(), bounds.exactCenterY(), -bounds.width() * .25f,
                        steps = 60, intervalMs = 32)
                    assertEquals(62, records.size)
                    val releasedStrength = checkNotNull(awaitNode("強さ", range = true).rangeInfo).current.toDouble()
                    click("目盛りを閉じる")
                    await("real RAW drag release reaches GPU recipe and idle save state") {
                        saveReady() && first.session.presented.value?.let {
                            it != beforeGesture && kotlin.math.abs(it.strength - releasedStrength) < .0001
                        } == true
                    }
                    assertEquals(initialReads, provider.opens.get())
                    provider.verifyUnchanged()
                    failNext.set(true)
                    click("強さ")
                    val range = awaitNode("強さ", range = true)
                    assertTrue(range.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id,
                        Bundle().apply { putFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE,
                            if (releasedStrength == .7) .6f else .7f) }))
                    await("visible GPU failure") { find("GPU を使えません") != null && find("GPU の接続が失われました。再試行してください") != null }
                    assertFalse(saveReady())
                    assertTrue(first.session.failure.value is GpuContextLostException)
                    val failed = snapshot(first)
                    assertEquals(0L, failed.allocatedBytes)
                    assertEquals(0, failed.windowCount)
                    assertEquals(0, first.ledger.get().textureCount)
                    first.session.submit(dev.cinematic.p0.photoedit.PhotoEditValues(.8, 0.0, 0.0))
                    assertEquals(failed.drawCount, snapshot(first).drawCount)
                    assertEquals(initialReads, provider.opens.get())
                    provider.verifyUnchanged()
                    val retryFrameEntered = CountDownLatch(1)
                    val releaseRetryFrame = CountDownLatch(1)
                    firstFrameBarrier.set(retryFrameEntered to releaseRetryFrame)
                    try {
                        click("再試行")
                        assertTrue(retryFrameEntered.await(60, TimeUnit.SECONDS))
                        assertClosed(first)
                        assertEquals(2, owners.size)
                        assertNull(owners.last().session.presented.value)
                        assertFalse(saveReady())
                        await("retry remains CHECKING before first real frame") { find("画像を準備しています。") != null }
                        provider.verifyUnchanged()
                    } finally { releaseRetryFrame.countDown() }
                    await("explicit GPU retry rechecks original and presents") {
                        owners.size == 2 && provider.opens.get() > initialReads && saveReady() &&
                            owners.last().session.presented.value != null
                    }
                    assertClosed(first)
                    assertNull(owners.last().session.failure.value)
                    assertTrue(snapshot(owners.last()).allocatedBytes > 0L)

                    // A later failure must become visible again, rather than inheriting retry readiness.
                    failNext.set(true)
                    owners.last().session.submit(dev.cinematic.p0.photoedit.PhotoEditValues(.3, 0.0, 0.0))
                    await("new failure after retry is visible and cannot save") {
                        find("GPU を使えません") != null && find("GPU の接続が失われました。再試行してください") != null && !saveReady()
                    }
                    val failedRetry = owners.last()
                    click("再試行")
                    await("second explicit retry presents") { owners.last() !== failedRetry && saveReady() }
                    assertClosed(failedRetry)

                    // Reusable preview runtimes retire on UI_HIDDEN and higher trim levels. Await the
                    // UI transition before checking ownership; an idle sync alone can race Compose.
                    for (level in listOf(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN, ComponentCallbacks2.TRIM_MEMORY_COMPLETE)) {
                        val old = owners.last()
                        val count = owners.size
                        val reads = provider.opens.get()
                        scenario.onActivity { it.onTrimMemory(level) }
                        await("trim disables save") { !saveReady() }
                        assertClosed(old)
                        queue.manualOriginalIo { Unit }.get(30, TimeUnit.SECONDS)
                        assertEquals(count, owners.size)
                        assertEquals(reads, provider.opens.get())
                        provider.verifyUnchanged()
                        click("再試行")
                        await("trim retry opens a new GPU owner") {
                            owners.size == count + 1 && provider.opens.get() > reads && saveReady() &&
                                owners.last().session.presented.value != null
                        }
                    }
                    val beforeBackground = owners.last()
                    val backgroundReads = provider.opens.get()
                    scenario.moveToState(Lifecycle.State.CREATED)
                    assertClosed(beforeBackground)
                    scenario.moveToState(Lifecycle.State.RESUMED)
                    await("foreground rechecks and presents") {
                        owners.last() !== beforeBackground && provider.opens.get() > backgroundReads && saveReady()
                    }
                    repeat(10) { iteration ->
                        val retired = owners.last()
                        val readsBeforeRecreate = provider.opens.get()
                        scenario.recreate()
                        await("Activity recreation $iteration rechecks and draws") {
                            owners.last() !== retired && provider.opens.get() > readsBeforeRecreate &&
                                saveReady() && owners.last().session.presented.value != null
                        }
                        assertClosed(retired)
                        val current = owners.last()
                        var redrawAfter: Long? = null
                        var verified: GpuPreviewSnapshot? = null
                        // presented survives resize. Observe the same owner's natural redraw on GL,
                        // not the window-destruction interval between resize and the next frame.
                        // Do not request a frame here: that could hide a broken resize scheduler.
                        await("Activity recreation $iteration owns a naturally redrawn surface") {
                            assertSame("Recreated owner must not be silently replaced", current, owners.last())
                            val observed = snapshot(current)
                            if (observed.windowCount == 0) redrawAfter = observed.drawCount
                            val ready = observed.surfaceAttached && observed.windowCount == 1 &&
                                observed.allocatedBytes > 0L && observed.drawCount > 0L &&
                                (redrawAfter == null || observed.drawCount > checkNotNull(redrawAfter)) &&
                                current.session.presented.value != null
                            if (ready) verified = observed
                            ready
                        }
                        val live = checkNotNull(verified)
                        assertEquals(1, live.windowCount)
                        assertTrue(live.allocatedBytes > 0L)
                        owners.dropLast(1).forEach(::assertClosed)
                    }
                    val previousPhoto = owners.last()
                    val reads = provider.opens.get()
                    scenario.onActivity { selected.intValue = 2 }
                    await("other photo opens after historical trim") {
                        owners.last() !== previousPhoto && provider.opens.get() > reads && saveReady()
                    }
                    assertClosed(previousPhoto)
                    assertEquals(768 to 1024, owners.last().dimensions.get())
                    val oldInputEntered = CountDownLatch(1)
                    val releaseOldInput = CountDownLatch(1)
                    val holdFirst = AtomicBoolean(true)
                    GpuPhotoRollInputs.observeForDiagnostics(object : GpuPhotoRollInputs.DiagnosticObserver {
                        override fun preflightOpened() {
                            if (holdFirst.compareAndSet(true, false)) {
                                oldInputEntered.countDown()
                                check(releaseOldInput.await(30, TimeUnit.SECONDS))
                            }
                        }
                    }).use {
                        try {
                            scenario.onActivity { selected.intValue = 1 }
                            assertTrue(oldInputEntered.await(30, TimeUnit.SECONDS))
                            val cancelledOwner = owners.last()
                            scenario.onActivity { selected.intValue = 2 }
                            scenario.moveToState(Lifecycle.State.CREATED)
                            scenario.moveToState(Lifecycle.State.RESUMED)
                            releaseOldInput.countDown()
                            await("latest photo wins over cancelled input after pause and resume") {
                                owners.last() !== cancelledOwner && owners.last().dimensions.get() == (768 to 1024) &&
                                    owners.last().session.presented.value != null && saveReady()
                            }
                            assertNull(owners.last().session.failure.value)
                            assertClosed(cancelledOwner)
                            owners.dropLast(1).forEach(::assertClosed)
                        } finally { releaseOldInput.countDown() }
                    }
                    val trimInputEntered = CountDownLatch(1)
                    val releaseTrimInput = CountDownLatch(1)
                    val holdTrimInput = AtomicBoolean(true)
                    GpuPhotoRollInputs.observeForDiagnostics(object : GpuPhotoRollInputs.DiagnosticObserver {
                        override fun preflightOpened() {
                            if (holdTrimInput.compareAndSet(true, false)) {
                                trimInputEntered.countDown()
                                check(releaseTrimInput.await(60, TimeUnit.SECONDS))
                            }
                        }
                    }).use {
                        try {
                            scenario.onActivity { selected.intValue = 1 }
                            assertTrue(trimInputEntered.await(60, TimeUnit.SECONDS))
                            val trimmedInput = owners.last()
                            scenario.onActivity { it.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) }
                            await("in-flight trim blocks saving") { !saveReady() }
                            releaseTrimInput.countDown()
                            queue.manualOriginalIo { Unit }.get(60, TimeUnit.SECONDS)
                            assertClosed(trimmedInput)
                            assertNull(trimmedInput.session.presented.value)
                            val closedCount = owners.size
                            val closedReads = provider.opens.get()
                            instrumentation.waitForIdleSync()
                            queue.manualOriginalIo { Unit }.get(30, TimeUnit.SECONDS)
                            assertEquals(closedCount, owners.size)
                            assertEquals(closedReads, provider.opens.get())
                            provider.verifyUnchanged()
                            click("再試行")
                            await("trimmed input requires a fresh explicitly requested generation") {
                                owners.size == closedCount + 1 && owners.last() !== trimmedInput &&
                                    provider.opens.get() > closedReads && owners.last().session.presented.value != null && saveReady()
                            }
                            assertEquals(1024 to 768, owners.last().dimensions.get())
                            assertNull(trimmedInput.session.presented.value)
                            owners.dropLast(1).forEach(::assertClosed)
                        } finally { releaseTrimInput.countDown() }
                    }
                    provider.verifyUnchanged()
                    assertEquals(0, provider.writes.get())
                }
            } finally {
                run {
                    observer.stop()
                    owners.forEach { it.session.close() }
                    owners.forEach(::assertClosed)
                    GpuPhotoRollRetiredOwners.releaseBeforeOpen()
                    renderer.discardTransientInputs()
                    AndroidManualOriginal24Saves.discardPreview(app).get(60, TimeUnit.SECONDS)
                    provider.verifyUnchanged()
                    assertTrue(provider.readers.none { it.fileDescriptor.valid() })
                    assertFalse(root.walkTopDown().any { it.name == "source-snapshot.dng" || it.name == "source-linear.rgb16" })
                }
            }
        }

        private data class Owner(val session: GpuPhotoRollSession, val ledger: AtomicReference<GpuMemoryLedger>,
            val dimensions: AtomicReference<Pair<Int, Int>>)
        private fun assertClosed(owner: Owner) {
            assertTrue("old input/callback/GL thread must finish", owner.session.renderer.awaitClosed(10_000))
            owner.ledger.get()?.let { assertEquals(0L, it.allocatedBytes); assertEquals(0, it.textureCount) }
        }
        private fun snapshot(owner: Owner): GpuPreviewSnapshot {
            val values = LinkedBlockingQueue<GpuPreviewSnapshot>()
            owner.session.renderer.snapshot { values.offer(it) }
            return checkNotNull(values.poll(10, TimeUnit.SECONDS))
        }
        private fun find(label: String, range: Boolean = false): AccessibilityNodeInfo? {
            fun visit(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
                if (node == null) return null
                if ((node.text?.toString() == label || node.contentDescription?.toString() == label) &&
                    node.isVisibleToUser && (!range || node.rangeInfo != null)) return node
                for (i in 0 until node.childCount) visit(node.getChild(i))?.let { return it }
                return null
            }
            instrumentation.uiAutomation.clearCache()
            return visit(fixture.fixtureRoot())
        }
        private fun actionable(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
            var current = node
            while (current != null && !current.isClickable) current = current.parent
            return current?.takeIf { it.refresh() && it.isVisibleToUser && it.isEnabled &&
                it.actionList.any { action -> action.id == AccessibilityNodeInfo.ACTION_CLICK } }
        }
        private fun saveReady() = actionable(find("JPEGを保存")) != null
        private fun awaitNode(label: String, range: Boolean = false): AccessibilityNodeInfo {
            var node: AccessibilityNodeInfo? = null
            await(label) { find(label, range).also { node = it } != null }
            return checkNotNull(node)
        }
        private fun click(label: String) {
            var node: AccessibilityNodeInfo? = null
            await("enabled $label") { actionable(find(label)).also { node = it } != null }
            assertTrue(checkNotNull(node).performAction(AccessibilityNodeInfo.ACTION_CLICK))
            instrumentation.waitForIdleSync()
        }
        private fun await(label: String, condition: () -> Boolean) {
            val until = SystemClock.uptimeMillis() + 60_000
            do {
                instrumentation.waitForIdleSync()
                if (condition()) return
                SystemClock.sleep(50)
            } while (SystemClock.uptimeMillis() < until)
            fixture.failure(label)
            error("Synthetic product lifecycle did not reach: $label")
        }
    }

    /** Real DocumentsUI -> ordinary product input/editor. No diagnostic Activity or input loader. */
    private class DocumentsInput(private val fixture: SyntheticFixtureRule) {
        private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
        private val target get() = instrumentation.targetContext
        private val device get() = UiDevice.getInstance(instrumentation)
        private var waitingFor = "setup"
        private var conditionBoundMs = 10_000L
        private lateinit var evidence: File

        fun filesSelectsOnlyOwnedSyntheticDngAndProductGpuRendersIt() {
            requireGpuInputSafetyFixture()
            val root = File.createTempFile("gpu-files-private-", ".tmp", target.cacheDir.canonicalFile)
            check(root.delete() && root.mkdir())
            evidence = File(root, "evidence").apply { check(mkdir()) }
            val app = object : ContextWrapper(target) {
                override fun getApplicationContext(): Context = this
                override fun getNoBackupFilesDir() = File(root, "store").apply { check(isDirectory || mkdir()) }
                override fun getCacheDir() = File(root, "cache").apply { check(isDirectory || mkdir()) }
            }
            AndroidManualDevelopQueue.get(app).manualOriginalIo { Unit }.get(60, TimeUnit.SECONDS)
            val resolver = target.contentResolver
            val name = "gpu-synthetic-${UUID.randomUUID()}.dng"
            val owned = checkNotNull(resolver.insert(MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
                ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                    put(MediaStore.MediaColumns.MIME_TYPE, "image/x-adobe-dng")
                    put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/")
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }))
            val owners = CopyOnWriteArrayList<GpuPhotoRollSession>()
            val ledgers = CopyOnWriteArrayList<GpuMemoryLedger>()
            val publications = MutableStateFlow(GpuInputPublication())
            val observer = PhotoRollResourceObserver(app, DevelopExecution::updateConditions,
                onPublication = { observation -> publications.update { GpuInputPublication(it.sequence + 1, observation) } })
            val renderer = ManualDevelopPhotoRollRenderer(app, observer::snapshot)
            val repository = PhotoRollRepository(resolver, target.packageName)
            var fingerprint: OriginalFingerprint? = null
            var completed = false
            try {
                val bytes = checkNotNull(resolver.openOutputStream(owned, "w")).use { writeSyntheticTrialDng(it, 64, 48, 1) }
                fingerprint = DngContentVerifier.identify(bytes, { checkNotNull(resolver.openInputStream(owned)) })
                assertEquals(6530L, fingerprint.bytes)
                assertEquals("c2bea28b28d64a08df77443ce2b9eb3083e670c1fa295465907c76f60d4a4926", fingerprint.sha256)
                assertEquals(1, resolver.update(owned, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null))
                fixture.content = {
                    val host = LocalContext.current
                    val uiContext = remember(host) { object : ContextWrapper(host) {
                        override fun getApplicationContext(): Context = app
                        override fun getNoBackupFilesDir() = app.noBackupFilesDir
                        override fun getCacheDir() = app.cacheDir
                    } }
                    val lifecycle = LocalLifecycleOwner.current.lifecycle
                    val state by lifecycle.currentStateFlow.collectAsState()
                    var selected by remember { mutableStateOf<Uri?>(null) }
                    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
                        if (uri != null) {
                            check(uri.authority == "com.android.externalstorage.documents")
                            check(DocumentsContract.getDocumentId(uri) == "primary:Download/$name")
                            selected = uri
                        }
                    }
                    DisposableEffect(lifecycle) {
                        val events = LifecycleEventObserver { _, event -> when (event) {
                            Lifecycle.Event.ON_START -> observer.start()
                            Lifecycle.Event.ON_RESUME -> observer.foreground(true)
                            Lifecycle.Event.ON_PAUSE -> observer.foreground(false)
                            Lifecycle.Event.ON_STOP -> observer.stop()
                            else -> Unit
                        } }
                        lifecycle.addObserver(events)
                        onDispose { lifecycle.removeObserver(events); observer.stop() }
                    }
                    CompositionLocalProvider(LocalContext provides uiContext) {
                        CaptureTheme {
                            val document = selected
                            if (document == null) TextButton(modifier = Modifier.safeDrawingPadding(),
                                onClick = { picker.launch(arrayOf("image/x-adobe-dng")) }) {
                                Text("合成DNGをFilesから選択")
                            } else GpuPhotoRollEditor(repository, renderer, document.toString(), true,
                                "SYNTHETIC", state.isAtLeast(Lifecycle.State.RESUMED), publications, 0, {},
                                Modifier.fillMaxSize(), createSession = { assets ->
                                    GpuPhotoRollSession(assets) { egl, memory ->
                                        ledgers += memory
                                        DefaultStageClearGpu(egl, memory, GpuFrameMode.FULL_RECOMPUTE, createPresenter = windowTestPresenter(egl, memory))
                                    }.also { owners += it }
                                })
                        }
                    }
                }
                ActivityScenario.launch(PhotoRollActivity::class.java).use { scenario ->
                    find("test Files button", By.pkg(target.packageName).text("合成DNGをFilesから選択")).click()
                    await("DocumentsUI foreground") { device.currentPackageName?.endsWith(".documentsui") == true }
                    val filesPackage = checkNotNull(device.currentPackageName)
                    openInternalDownload(filesPackage)
                    var ownedDocument: UiObject2? = null
                    await("owned synthetic DNG") {
                        ownedDocument = device.findObject(By.pkg(filesPackage).text(name))
                            ?: device.findObject(By.pkg(filesPackage).desc(Pattern.compile(Pattern.quote(name) + ",.*")))
                        if (ownedDocument != null) true else { scroll(filesPackage); false }
                    }
                    checkNotNull(ownedDocument).click()
                    await("ordinary product GPU presents selected DNG", 60_000) {
                        owners.lastOrNull()?.let { current ->
                            current.failure.value?.let { throw AssertionError("Selected native input failed", it) }
                            current.presented.value != null
                        } == true
                    }
                    val current = owners.last()
                    val frame = awaitFrame(current.renderer, 0, "actual selected DNG GPU frame")
                    assertEquals(1, frame.windowCount)
                    assertTrue(frame.allocatedBytes > 0)
                    assertEquals(Lifecycle.State.RESUMED, scenario.state)
                    assertEquals(target.packageName, device.currentPackageName)
                    DngContentVerifier.verify(checkNotNull(fingerprint), { checkNotNull(resolver.openInputStream(owned)) })
                    captureEvidence("product-loaded")
                }
                completed = true
            } finally {
                observer.stop()
                owners.forEach { it.close(); assertTrue(it.renderer.awaitClosed(10_000)) }
                GpuPhotoRollRetiredOwners.releaseBeforeOpen()
                ledgers.forEach { assertEquals(0L, it.allocatedBytes); assertEquals(0, it.textureCount) }
                renderer.discardTransientInputs()
                AndroidManualOriginal24Saves.discardPreview(app).get(60, TimeUnit.SECONDS)
                // Failures retain the row and evidence. Success deletes only the exact verified owned row.
                if (completed) {
                    DngContentVerifier.verify(checkNotNull(fingerprint), { checkNotNull(resolver.openInputStream(owned)) })
                    val columns = arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME,
                        MediaStore.MediaColumns.OWNER_PACKAGE_NAME)
                    checkNotNull(resolver.query(owned, columns, null, null, null)).use {
                        assertTrue(it.moveToFirst())
                        assertEquals(ContentUris.parseId(owned), it.getLong(0))
                        assertEquals(name, it.getString(1))
                        assertEquals(target.packageName, it.getString(2))
                        assertFalse(it.moveToNext())
                    }
                    assertEquals(1, resolver.delete(owned, null, null))
                }
            }
        }

        private fun openInternalDownload(filesPackage: String) {
            // Downloads/Recent roots can return a different provider, which the app deliberately rejects.
            // Observe the actual DocumentsUI package and the emulator's device label; select primary
            // storage via the drawer, then its real Download directory. Do not alter the OpenDocument intent.
            val labels = listOfNotNull(Build.MODEL,
                Settings.Global.getString(target.contentResolver, "device_name"),
                "Internal storage", "Internal shared storage", "内部ストレージ", "内部共有ストレージ")
            val rootsList = By.res(filesPackage, "roots_list")
            // Match only a drawer descendant, never a same-named breadcrumb or backing content.
            // BySelector.hasAncestor is available in the existing UiAutomator 2.3.0 dependency.
            val internalRoot = By.pkg(filesPackage)
                .text(Pattern.compile(labels.distinct().joinToString("|") { Pattern.quote(it) }))
                .hasAncestor(rootsList)
            fun openRoots() {
                if (!device.hasObject(rootsList)) {
                    find("Files navigation drawer", By.pkg(filesPackage).clazz("android.widget.ImageButton")
                        .desc(Pattern.compile("Show roots|Open navigation drawer|ルートを表示|ナビゲーション ドロワーを開く"))).click()
                }
                find("Files roots list", rootsList)
            }
            openRoots()
            if (!device.hasObject(internalRoot)) {
                device.pressBack()
                find("Files overflow menu", By.pkg(filesPackage)
                    .desc(Pattern.compile("More options|その他のオプション"))).click()
                find("show internal storage menu", By.pkg(filesPackage)
                    .text(Pattern.compile("Show internal storage|内部ストレージを表示"))).click()
                openRoots()
            }
            find("internal storage root in Files drawer", internalRoot)
            captureEvidence("internal-root-before-click")
            // Evidence collection can change the hierarchy; resolve the scoped root again before clicking.
            val root = checkNotNull(device.findObject(internalRoot)) { "Scoped internal storage root disappeared before click" }
            val transitionDeadline = SystemClock.elapsedRealtime() + 10_000
            root.click()
            captureEvidence("internal-root-after-click")
            // Count evidence capture in the same 10s deadline; never grant a second transition wait.
            val remainingMs = transitionDeadline - SystemClock.elapsedRealtime()
            check(remainingMs > 0) { "Internal storage transition exceeded the existing 10s bound" }
            await("internal Download directory after Files drawer closes", remainingMs) {
                if (device.hasObject(rootsList)) false else {
                    val download = device.findObject(By.pkg(filesPackage).text(Environment.DIRECTORY_DOWNLOADS))
                    if (download != null) {
                        download.click()
                        true
                    } else {
                        scroll(filesPackage)
                        false
                    }
                }
            }
        }

        private fun find(label: String, selector: BySelector, scrollDirection: Direction? = null): UiObject2 {
            var result: UiObject2? = null
            await(label) {
                result = device.findObject(selector)
                if (result != null) true else {
                    if (scrollDirection != null) device.currentPackageName?.let { scroll(it, scrollDirection) }
                    false
                }
            }
            return checkNotNull(result)
        }

        private fun scroll(packageName: String, direction: Direction = Direction.DOWN) {
            device.findObject(By.pkg(packageName).scrollable(true))?.scroll(direction, 0.5f)
        }

        private fun snapshot(renderer: GpuPreviewRenderer): GpuPreviewSnapshot {
            val latest = AtomicReference<GpuPreviewSnapshot>()
            renderer.snapshot { latest.set(it) }
            await("renderer snapshot") { latest.get() != null }
            return checkNotNull(latest.get())
        }

        private fun awaitFrame(renderer: GpuPreviewRenderer, after: Long, label: String): GpuPreviewSnapshot {
            val latest = AtomicReference<GpuPreviewSnapshot>()
            await(label) {
                renderer.snapshot { latest.set(it) }
                latest.get()?.let { it.drawCount > after && it.windowCount == 1 && it.allocatedBytes > 0 } == true
            }
            return checkNotNull(latest.get())
        }

        private fun await(label: String, boundMs: Long = 10_000, condition: () -> Boolean) {
            // Existing UI/GL tests allow 10s for local transitions. Poll state rather than sleeping for it.
            waitingFor = label
            conditionBoundMs = boundMs
            Log.i(TAG, "WAIT $label boundMs=$boundMs")
            val deadline = SystemClock.elapsedRealtime() + boundMs
            do {
                if (condition()) return
                SystemClock.sleep(50)
            } while (SystemClock.elapsedRealtime() < deadline)
            val failure = AssertionError("Timed out: $label (boundMs=$boundMs)")
            try { captureEvidence("timeout") } catch (evidenceFailure: Throwable) { failure.addSuppressed(evidenceFailure) }
            throw failure
        }

        private fun captureEvidence(stage: String) {
            val folder = File(evidence, stage).apply { check(mkdirs() || isDirectory) }
            var failure: Throwable? = null
            fun collect(action: () -> Unit) {
                try { action() } catch (caught: Throwable) {
                    if (failure == null) failure = caught else failure!!.addSuppressed(caught)
                }
            }
            collect { File(folder, "wait-state.txt").writeText("stage=$stage\nwaitingFor=$waitingFor\nconditionBoundMs=$conditionBoundMs\n") }
            collect { device.dumpWindowHierarchy(File(folder, "window.xml")) }
            collect { assertTrue("UI screenshot capture failed", device.takeScreenshot(File(folder, "screen.png"))) }
            // Raw XML/images/logs are local evidence only. Publish redacted state/hash summaries, never
            // document names, provider URIs or personal paths. UiDevice does not shell-unquote '*:S'.
            collect { File(folder, "logcat.txt").writeText(device.executeShellCommand(
                "logcat -d -v brief -t 300 ActivityTaskManager:I ActivityManager:I GpuFilesTest:I AndroidRuntime:E *:S")) }
            Log.i(TAG, "UI evidence saved: stage=$stage waitingFor=$waitingFor")
            failure?.let { throw it }
        }

        private companion object { const val TAG = "GpuFilesTest" }
    }
}
