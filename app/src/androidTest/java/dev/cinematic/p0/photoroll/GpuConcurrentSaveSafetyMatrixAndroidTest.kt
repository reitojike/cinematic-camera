package dev.cinematic.p0.photoroll

import android.app.ActivityManager
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.AssetManager
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.media.ImageReader
import android.net.Uri
import android.os.*
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import android.view.PixelCopy
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import dev.cinematic.p0.CaptureTheme
import dev.cinematic.p0.gpu.*
import dev.cinematic.p0.gpu.preview.GPU_INPUT_READINESS_TIMEOUT_MS
import dev.cinematic.p0.gpu.preview.GpuInputPublication
import dev.cinematic.p0.gpu.preview.GpuInputRequestDeadline
import dev.cinematic.p0.gpu.preview.GpuPreviewSnapshot
import dev.cinematic.p0.jpegrender.original.*
import dev.cinematic.p0.jpegrender.original.GpuExportBoundaryFixture
import dev.cinematic.p0.jpegrender.original.GpuExportBoundaryWitness
import dev.cinematic.p0.jpegrender.original.Original24GpuOutput
import dev.cinematic.p0.photoedit.AndroidPhotoEditRecipes
import dev.cinematic.p0.photoedit.PhotoAdjustmentPolicy
import dev.cinematic.p0.photoedit.PhotoEditParameter
import dev.cinematic.p0.photoedit.PhotoEditValues
import dev.cinematic.p0.rawcapture.*
import java.io.File
import java.util.concurrent.*
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestRule
import org.junit.runner.RunWith

/** T3 M5. Original test names are stable method selectors. */
@RunWith(AndroidJUnit4::class)
class GpuConcurrentSaveSafetyMatrixAndroidTest {
    private val fixture = SyntheticFixtureRule()

    @get:Rule val uiFixture = TestRule { base, description ->
        when (description.methodName) {
            "repeatedDuplicateStartsThenUiCancellationStopActualServiceAndGpuOwners",
            "activeGpuExportSurvivesPreviewTrimCallbacksWithoutReopeningPreview",
            "trimReleasesOnlyConcurrentPreviewAtUiHidden",
            "oldGpuExportCompletionCannotPublishIntoNewKeyedPhotoEditor",
            "reselectingActiveAClosesNewPreviewAndRequiresExplicitResumeAfterPublication",
            "switchingDisplayedBToCKeepsAExportAndClosesB",
            "backgroundAfterBPresentationClosesPreviewWithoutCancellingA",
            "contextLossOnDisplayedBDoesNotCancelOrReopenA",
            "contextLossOnBFirstDrawDoesNotCancelOrReopenA",
            "switchingBWhilePreflightOwnsSnapshotDrainsOnlyBAndKeepsA",
            "backgroundWhileBPreflightOwnsSnapshotDrainsOnlyBAndKeepsA",
            "exportContextLossWhileBPreflightIsHeldDoesNotReleaseBInput",
            "oldGpuExportCompletionCannotPublishIntoNewKeyedPhotoEditor12Mp",
            "trimReleasesOnlyConcurrentPreviewAtUiHidden12Mp",
            "trimReleasesOnlyConcurrentPreviewAtComplete12Mp",
            "realListSwitchKeepsAAndRequiresExplicitBSave" -> fixture.apply(base, description)
            else -> base
        }
    }

    // A36 — GpuConcurrentInputSafetyAndroidTest
    @Test fun heldSaveAndNextInputReleaseBeforeResultDelivery() =
        ConcurrentInput().heldSaveAndNextInputReleaseBeforeResultDelivery()

    @Test fun cancelledNextInputReleasesBeforeFailureWithoutCancellingSave() =
        ConcurrentInput().cancelledNextInputReleasesBeforeFailureWithoutCancellingSave()

    // A71 — GpuActiveSaveOwnershipSafetyAndroidTest
    @Test fun repeatedDuplicateStartsThenUiCancellationStopActualServiceAndGpuOwners() =
        EditorOwnership(fixture).repeatedDuplicateStartsThenUiCancellationStopActualServiceAndGpuOwners()

    @Test fun activeGpuExportSurvivesPreviewTrimCallbacksWithoutReopeningPreview() =
        EditorOwnership(fixture).activeGpuExportSurvivesPreviewTrimCallbacksWithoutReopeningPreview()

    @Test fun trimReleasesOnlyConcurrentPreviewAtUiHidden() =
        EditorOwnership(fixture).trimReleasesOnlyConcurrentPreviewAtUiHidden()

    @Test fun oldGpuExportCompletionCannotPublishIntoNewKeyedPhotoEditor() =
        EditorOwnership(fixture).oldGpuExportCompletionCannotPublishIntoNewKeyedPhotoEditor()

    @Test fun reselectingActiveAClosesNewPreviewAndRequiresExplicitResumeAfterPublication() =
        EditorOwnership(fixture).reselectingActiveAClosesNewPreviewAndRequiresExplicitResumeAfterPublication()

    @Test fun switchingDisplayedBToCKeepsAExportAndClosesB() =
        EditorOwnership(fixture).switchingDisplayedBToCKeepsAExportAndClosesB()

    @Test fun backgroundAfterBPresentationClosesPreviewWithoutCancellingA() =
        EditorOwnership(fixture).backgroundAfterBPresentationClosesPreviewWithoutCancellingA()

    @Test fun contextLossOnDisplayedBDoesNotCancelOrReopenA() =
        EditorOwnership(fixture).contextLossOnDisplayedBDoesNotCancelOrReopenA()

    @Test fun contextLossOnBFirstDrawDoesNotCancelOrReopenA() =
        EditorOwnership(fixture).contextLossOnBFirstDrawDoesNotCancelOrReopenA()

    @Test fun switchingBWhilePreflightOwnsSnapshotDrainsOnlyBAndKeepsA() =
        EditorOwnership(fixture).switchingBWhilePreflightOwnsSnapshotDrainsOnlyBAndKeepsA()

    @Test fun backgroundWhileBPreflightOwnsSnapshotDrainsOnlyBAndKeepsA() =
        EditorOwnership(fixture).backgroundWhileBPreflightOwnsSnapshotDrainsOnlyBAndKeepsA()

    @Test fun exportContextLossWhileBPreflightIsHeldDoesNotReleaseBInput() =
        EditorOwnership(fixture).exportContextLossWhileBPreflightIsHeldDoesNotReleaseBInput()

    // #469 — the same A71 bodies with 4000x3000 (12MP) synthetic DNGs. Trim levels are direct
    // Activity callbacks during an active export band, not real OS trim delivery.
    @Test fun oldGpuExportCompletionCannotPublishIntoNewKeyedPhotoEditor12Mp() =
        EditorOwnership(fixture).oldGpuExportCompletionCannotPublishIntoNewKeyedPhotoEditor(
            EditorOwnership.WIDTH_12MP, EditorOwnership.HEIGHT_12MP)

    @Test fun trimReleasesOnlyConcurrentPreviewAtUiHidden12Mp() =
        EditorOwnership(fixture).trimReleasesOnlyConcurrentPreview(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN,
            EditorOwnership.WIDTH_12MP, EditorOwnership.HEIGHT_12MP)

    @Test fun trimReleasesOnlyConcurrentPreviewAtComplete12Mp() =
        EditorOwnership(fixture).trimReleasesOnlyConcurrentPreview(ComponentCallbacks2.TRIM_MEMORY_COMPLETE,
            EditorOwnership.WIDTH_12MP, EditorOwnership.HEIGHT_12MP)

    // A83 — GpuRealListSwitchSafetyAndroidTest
    @Test fun realListSwitchKeepsAAndRequiresExplicitBSave() =
        RealListSwitch(fixture).realListSwitchKeepsAAndRequiresExplicitBSave()

    /** Normal synthetic-only A-save/B-input ownership and cancellation safety; no memory budget claim. */
    private class ConcurrentInput {
        fun heldSaveAndNextInputReleaseBeforeResultDelivery() = probe(cancelInput = false)
        fun cancelledNextInputReleasesBeforeFailureWithoutCancellingSave() = probe(cancelInput = true)

        private fun probe(cancelInput: Boolean) {
            val timeout = 180L
            GpuExportBoundaryFixture.run(ordinaryActivity = true) { fixture ->
                val app = fixture.app
                val sourceA = fixture.sources.single()
                val sourceB = fixture.createSource()
                assertNotEquals(sourceA.fingerprint, sourceB.fingerprint)
                val save = fixture.prepare(sourceA)
                val requestA = save.request
                val reservation = requireNotNull(save.reserveForegroundExport(GpuExportBoundaryFixture.ALLOWED))
                val reached = CountDownLatch(1)
                val resume = CountDownLatch(1)
                val first = AtomicBoolean(true)
                val inputReleased = AtomicInteger()
                val cancellation = CancellationSignal()
                val report = JSONObject().put("scope", "SYNTHETIC_HELD_BAND_CONCURRENT_INPUT_NOT_FGS_UI_OR_DEVICE_BUDGET")
                    .put("size", "SMALL").put("width", fixture.width).put("height", fixture.height)
                    .put("cancelInput", cancelInput).put("heapLimitBytes", Runtime.getRuntime().maxMemory())
                    .put("aBitmapPayloadBytes", fixture.width.toLong() * fixture.height * 4)
                    .put("aRasterDiskBytes", fixture.width.toLong() * fixture.height * 6)
                    .put("outcome", "STARTED")

                val lock = Any()
                fun stage(name: String) = synchronized(lock) { println("GPU_CONCURRENT_SAFETY_STAGE=$name") }
                val witness = GpuExportBoundaryWitness { event ->
                    if (!event.complete && event.stage == "MIST" && event.origin == 0 && first.compareAndSet(true, false)) {
                        synchronized(lock) {
                            report.put("aHeldTextureBytes", event.balance.bytes)
                                .put("aHeldTextures", event.balance.textures)
                        }
                        stage("A_FIRST_MIST_BAND_BITMAP_AND_TEXTURES_HELD")
                        reached.countDown()
                        check(resume.await(timeout, TimeUnit.SECONDS)) { "Held export interval expired" }
                    }
                }
                var export: CompletableFuture<ManualOriginal24SaveState>? = null
                var input: CompletableFuture<GpuPhotoRollInputs.Input>? = null
                var session: GpuPhotoRollSession? = null
                var reader: ImageReader? = null
                var drain: HandlerThread? = null
                var primary: Throwable? = null
                var exportObserver: AutoCloseable? = null
                var inputObserver: AutoCloseable? = null
                try {
                    exportObserver = Original24GpuOutput.observeForDiagnostics(witness)
                    inputObserver = GpuPhotoRollInputs.observeForDiagnostics(object : GpuPhotoRollInputs.DiagnosticObserver {
                            override fun preflightOpened() {
                                assertEquals(0L, reached.count)
                                assertEquals(1L, resume.count)
                                assertFalse(requireNotNull(export).isDone)
                                stage("B_SNAPSHOT_FD_HELD_BEFORE_NATIVE_PREFLIGHT")
                                if (cancelInput) cancellation.cancel()
                            }
                            override fun released() {
                                inputReleased.incrementAndGet()
                                stage("B_INPUT_IO_NATIVE_AND_TOKEN_RELEASED")
                            }
                        })
                    stage("BEFORE_A_SAVE")
                    export = save.advanceForegroundExport(reservation, { GpuExportBoundaryFixture.ALLOWED }) { false }
                    assertTrue("A must reach a live GPU band", reached.await(timeout, TimeUnit.SECONDS))
                    fixture.assertWorkingSource(save)
                    fun resources(): PhotoRollResources {
                        val memory = ActivityManager.MemoryInfo().also {
                            app.getSystemService(ActivityManager::class.java).getMemoryInfo(it)
                        }
                        val thermal = app.getSystemService(PowerManager::class.java).currentThermalStatus
                        return PhotoRollResources(true, thermal, memory.lowMemory, memory.availMem,
                            PhotoRollCameraSnapshot(false, false, false, false), true,
                            app.noBackupFilesDir.usableSpace >= 2L * 1024 * 1024 * 1024)
                    }
                    stage("BEFORE_B_OPEN_WITH_A_HELD")
                    input = GpuPhotoRollInputs.open(app, ::resources,
                        PhotoRollRepository(app.contentResolver, app.packageName), Uri.parse(sourceB.uri), false,
                        64L * 1024 * 1024, cancellation,
                        GpuInputRequestDeadline(nowMillis = SystemClock::elapsedRealtime), { error ->
                            if (error != null) stage("B_ADMISSION_REFUSED")
                        }) { false }
                    if (cancelInput) {
                        val failure = assertThrows(ExecutionException::class.java) { input!!.get(timeout, TimeUnit.SECONDS) }
                        assertTrue(failure.cause is DngVerificationStopped || failure.cause is OperationCanceledException ||
                            failure.cause is CancellationException)
                        assertTrue(cancellation.isCanceled)
                    } else {
                        val loaded = input!!.get(timeout, TimeUnit.SECONDS)
                        assertEquals(sourceB, loaded.original.reference)
                        assertNotEquals(requestA.source, loaded.original.reference)
                        assertEquals(fixture.width, loaded.geometry.outputWidth)
                        assertEquals(fixture.height, loaded.geometry.outputHeight)
                        stage("B_REDUCED_INPUT_RETURNED_WITH_A_HELD")
                        drain = HandlerThread("concurrent-memory-surface").apply { start() }
                        reader = ImageReader.newInstance(320, 240, PixelFormat.RGBA_8888, 3).also { surface ->
                            surface.setOnImageAvailableListener({ it.acquireLatestImage()?.close() }, Handler(drain!!.looper))
                        }
                        val preview = GpuPhotoRollSession(app.assets).also { session = it }
                        preview.renderer.attachSurface(reader!!.surface, 320, 240)
                        preview.renderer.setStarted(true)
                        val values = PhotoEditValues(.25, -20.0, -.3)
                        preview.submit(values)
                        preview.renderer.openPhoto(loaded.image)
                        val until = SystemClock.elapsedRealtime() + 30_000
                        while (preview.presented.value != values && SystemClock.elapsedRealtime() < until) {
                            preview.failure.value?.let { throw AssertionError("B preview failed", it) }
                            SystemClock.sleep(20)
                        }
                        assertEquals(values, preview.presented.value)
                        val snapshots = LinkedBlockingQueue<GpuPreviewSnapshot>()
                        preview.renderer.snapshot { snapshots.offer(it) }
                        val balance = requireNotNull(snapshots.poll(10, TimeUnit.SECONDS))
                        report.put("bPreviewTextureBytes", balance.allocatedBytes)
                        stage("B_PRESENTED_WITH_A_BITMAP_AND_TEXTURES_HELD")
                    }
                    assertEquals("B cleanup must precede result delivery", 1, inputReleased.get())
                    assertFalse("B must not complete or cancel A", export!!.isDone)
                    assertEquals(requestA, save.request)
                    fixture.assertWorkingSource(save)
                    fixture.verifyOriginals()
                    resume.countDown()
                    export!!.get(timeout, TimeUnit.SECONDS)
                    fixture.verifyPublication(save)
                    witness.assertReleased()
                    stage("A_PUBLISHED_B_PREVIEW_RETAINED_OR_CANCELLED")
                    report.put("outcome", "SUCCESS").put("originalsUnchanged", true)
                } catch (error: Throwable) {
                    primary = error
                    try { report.put("outcome", "FAILED").put("failureType", error.javaClass.simpleName) }
                    catch (reporting: Throwable) { if (reporting !== error) error.addSuppressed(reporting) }
                    throw error
                } finally {
                    // Each shutdown/reporting action is attempted without replacing the original failure.
                    var endingFailure: Throwable? = primary
                    fun closePart(action: () -> Unit) {
                        try { action() } catch (error: Throwable) {
                            val earlier = endingFailure
                            if (earlier == null) endingFailure = error else if (earlier !== error) earlier.addSuppressed(error)
                        }
                    }
                    closePart { cancellation.cancel() }
                    closePart { if (primary != null) save.requestStop() }
                    closePart { resume.countDown() }
                    closePart { input?.let { future ->
                        try { future.get(timeout, TimeUnit.SECONDS) }
                        catch (expected: ExecutionException) { if (primary == null && !cancelInput) throw expected }
                    } }
                    closePart { export?.get(timeout, TimeUnit.SECONDS) }
                    var previewClosed = session == null
                    closePart { session?.let { preview ->
                        preview.close()
                        check(preview.renderer.awaitClosed(10_000)) { "B preview owner did not close" }
                        previewClosed = true
                    } }
                    closePart { GpuPhotoRollRetiredOwners.releaseBeforeOpen() }
                    // Keep the consumer alive if GL teardown is unconfirmed.
                    if (previewClosed) {
                        closePart { reader?.close() }
                        closePart { drain?.let { it.quitSafely(); it.join(5000); check(!it.isAlive) } }
                    }
                    closePart { save.abandonForegroundExport(reservation) }
                    closePart { fixture.assertClosed(save) }
                    closePart { fixture.verifyOriginals() }
                    if (endingFailure == null) closePart { stage("ALL_OBSERVED_OWNERS_CLOSED") }
                    closePart { inputObserver?.close() }
                    closePart { exportObserver?.close() }


                    closePart { endingFailure?.let { failure ->
                        report.put("outcome", "FAILED").put("failureType", failure.javaClass.simpleName)
                            .put("suppressedFailureCount", failure.suppressed.size)
                    } }
                    // Failed enrichment must not skip serialization; a failed chunk must not skip later ones.
                    var parts = listOf("{\"outcome\":\"REPORT_SERIALIZATION_FAILED\"}")
                    closePart { parts = report.toString().chunked(3000) }
                    parts.forEachIndexed { index, part ->
                        closePart { println("GPU_CONCURRENT_MEMORY_PART=$index/${parts.size}:$part") }
                    }
                    if (primary == null) endingFailure?.let { throw it }
                }
            }
        }
    }

    /** #289: real editor/FGS/export at a named active GPU band, using small synthetic DNGs.
     * Activity trim callbacks and keyed source selection are driven by the test, not OS memory
     * pressure or PhotoRoll list gestures. Actual factory/FGS/publication is not substituted.
     */
    private class EditorOwnership(private val ui: SyntheticFixtureRule) {
        private val instrumentation = InstrumentationRegistry.getInstrumentation()

        fun repeatedDuplicateStartsThenUiCancellationStopActualServiceAndGpuOwners() {
            repeat(2) {
                withEditor { fixture, env, _ ->
                    val barrier = BandBarrier()
                    Original24GpuOutput.observeForDiagnostics(barrier.witness).use {
                        try {
                            click("JPEGを保存")
                            val save = awaitActiveBand(fixture, barrier)
                            val ticket = requireNotNull(ForegroundExports.gate.active())
                            val intent = requireNotNull(fixture.intent(save).read(ManualOriginal24RequestCodec.MAX_BYTES))
                            instrumentation.runOnMainSync {
                                repeat(3) {
                                    fixture.app.startForegroundService(Intent(fixture.app, ForegroundExportService::class.java)
                                        .setAction(ForegroundExportService.START)
                                        .putExtra(ForegroundExportService.TOKEN, ticket.token))
                                }
                            }
                            instrumentation.waitForIdleSync()
                            assertSame(ticket, ForegroundExports.gate.active())
                            assertSame(save, ticket.value.identity)
                            click("保存を取り消す")
                            assertTrue(ticket.stopRequested)
                            barrier.release.countDown()
                            await("cancelled foreground export drains") { ForegroundExports.gate.active() == null }
                            assertEquals(ManualOriginal24SavePhase.CANCELLED, save.state.value.phase)
                            assertNull(save.state.value.uri)
                            fixture.assertClosed(save, unpublished = true)
                            barrier.witness.assertReleased()
                            fixture.verifyOriginals()
                            assertArrayEquals(intent, fixture.intent(save).read(ManualOriginal24RequestCodec.MAX_BYTES))
                            val manager = requireNotNull(fixture.app.getSystemService(ActivityManager::class.java))
                            @Suppress("DEPRECATION")
                            fun serviceRunning() = manager.getRunningServices(100).any {
                                it.service.className == ForegroundExportService::class.java.name
                            }
                            await("actual FGS stops before another explicit save") { !serviceRunning() }
                            click("プレビューを再開")
                            await("cancelled preview reopens without a stale recovery action") {
                                env.owners.size == 2 && env.owners.last().session.presented.value != null &&
                                    action("同じ設定で保存を再試行") != null
                            }
                            assertNull(action("プレビューを再開"))
                            assertNull(find { it.text?.toString()?.startsWith("保存を取り消しました。") == true })
                            assertEquals(ManualOriginal24SavePhase.CANCELLED, save.state.value.phase)
                            assertArrayEquals(intent, fixture.intent(save).read(ManualOriginal24RequestCodec.MAX_BYTES))
                            assertNull(ForegroundExports.gate.active())
                            assertEquals(2, env.owners.size)

                        } finally { barrier.release.countDown() }
                    }
                }
            }
        }
        fun activeGpuExportSurvivesPreviewTrimCallbacksWithoutReopeningPreview() = withEditor { fixture, env, scenario ->
            val barrier = BandBarrier()
            Original24GpuOutput.observeForDiagnostics(barrier.witness).use {
                try {
                    click("JPEGを保存")
                    val save = awaitActiveBand(fixture, barrier)
                    val ticket = requireNotNull(ForegroundExports.gate.active())
                    val firstPreview = env.owners.single()
                    assertPreviewClosed(firstPreview)
                    val request = save.request
                    val intent = requireNotNull(fixture.intent(save).read(ManualOriginal24RequestCodec.MAX_BYTES))
                    var initialEpoch = -1
                    scenario.onActivity {
                        initialEpoch = it.previewTrimEpoch
                        it.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW)
                        assertEquals(initialEpoch, it.previewTrimEpoch)
                    }
                    for (level in listOf(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN, ComponentCallbacks2.TRIM_MEMORY_COMPLETE)) {
                        scenario.onActivity { it.onTrimMemory(level) }
                        instrumentation.waitForIdleSync()
                        assertSame(ticket, ForegroundExports.gate.active())
                        assertFalse(ticket.stopRequested)
                        assertEquals(request, save.request)
                        assertEquals(1, env.owners.size)
                        assertNull(action("プレビューを再開"))
                        assertNotNull(action("保存を取り消す"))
                        assertNull(fixture.journal(save).read())
                        assertArrayEquals(intent, fixture.intent(save).read(ManualOriginal24RequestCodec.MAX_BYTES))
                    }
                    scenario.onActivity { assertEquals(initialEpoch + 2, it.previewTrimEpoch) }
                    barrier.release.countDown()
                    await("trimmed export publication and FGS closure", 180_000) { ForegroundExports.gate.active() == null }
                    fixture.verifyPublication(save)
                    barrier.witness.assertReleased()
                    assertEquals(request, save.request)
                    assertArrayEquals(intent, fixture.intent(save).read(ManualOriginal24RequestCodec.MAX_BYTES))
                    assertEquals(1, env.owners.size)
                    assertPreviewClosed(firstPreview)
                } finally { barrier.release.countDown() }
            }
        }

        fun trimReleasesOnlyConcurrentPreviewAtUiHidden() =
            trimReleasesOnlyConcurrentPreview(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)

        /** Levels below UI_HIDDEN keep B; [releaseLevel] (>= UI_HIDDEN) closes only B while A exports. */
        fun trimReleasesOnlyConcurrentPreview(releaseLevel: Int, width: Int = GpuExportBoundaryFixture.WIDTH,
            height: Int = GpuExportBoundaryFixture.HEIGHT) = withEditor(width = width, height = height) { fixture, env, scenario ->
            check(releaseLevel >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
            val budget = budget(fixture)
            val sourceB = fixture.createSource()
            val barrier = BandBarrier(holdSeconds = budget.holdSeconds)
            Original24GpuOutput.observeForDiagnostics(barrier.witness).use {
                try {
                    click("JPEGを保存")
                    val saveA = awaitActiveBand(fixture, barrier)
                    val ticket = requireNotNull(ForegroundExports.gate.active())
                    instrumentation.runOnMainSync { env.selected = sourceB.uri }
                    await("B preview presents during A export", budget.previewMs) {
                        env.owners.lastOrNull()?.let {
                            it.source == sourceB.uri && it.session.presented.value != null
                        } == true
                    }
                    val previewB = env.owners.last()
                    val ledger = requireNotNull(previewB.ledger.get())
                    for (level in listOf(5, 10, 15)) {
                        scenario.onActivity { it.onTrimMemory(level) }
                        instrumentation.waitForIdleSync()
                        assertSame(previewB, env.owners.last())
                        assertNotNull(previewB.session.presented.value)
                        assertTrue(ledger.textureCount > 0)
                        assertSame(ticket, ForegroundExports.gate.active())
                        assertTrue(saveA.hasUnreleasedResources)
                    }

                    scenario.onActivity { it.onTrimMemory(releaseLevel) }
                    assertPreviewClosed(previewB)
                    assertSame(previewB, env.owners.last())
                    assertSame(ticket, ForegroundExports.gate.active())
                    assertFalse(ticket.stopRequested)
                    assertTrue(saveA.hasUnreleasedResources)
                    fixture.assertWorkingSource(saveA)
                    assertNull(fixture.journal(saveA).read())

                    barrier.release.countDown()
                    await("A publishes after B preview trim", budget.saveMs) { ForegroundExports.gate.active() == null }
                    fixture.verifyPublication(saveA)
                    barrier.witness.assertReleased()
                    android.util.Log.i("GpuConcurrentSaveSafety", "case=trim_concurrent_preview " +
                        "size=${fixture.width}x${fixture.height} keptLevels=5,10,15 releaseLevel=$releaseLevel " +
                        "previewReleased=true exportPublished=true directCallback=true realOsTrim=false")
                } finally { barrier.release.countDown() }
            }
        }

        fun oldGpuExportCompletionCannotPublishIntoNewKeyedPhotoEditor(width: Int = GpuExportBoundaryFixture.WIDTH,
            height: Int = GpuExportBoundaryFixture.HEIGHT) = withEditor(width = width, height = height) { fixture, env, _ ->
            val budget = budget(fixture)
            val sourceA = fixture.sources.first()
            val sourceB = fixture.createSource()
            assertNotEquals(sourceA.fingerprint, sourceB.fingerprint)
            AndroidPhotoEditRecipes(fixture.app).save(sourceB, B_VALUES).get(30, TimeUnit.SECONDS)
            val barrier = BandBarrier(holdSeconds = budget.holdSeconds)
            var nextSave: AndroidManualOriginal24Saves.ManualOriginal24Handle? = null
            SwitchTrace(env).use { trace ->
            Original24GpuOutput.observeForDiagnostics(barrier.witness).use {
                try {
                    click("JPEGを保存")
                    val saveA = awaitActiveBand(fixture, barrier)
                    trace.save.set(saveA)
                    trace.mark("a-active-band")
                    val ticket = requireNotNull(ForegroundExports.gate.active())
                    val requestA = saveA.request
                    assertEquals(sourceA, requestA.source)
                    val oldPreview = env.owners.single()
                    assertPreviewClosed(oldPreview)
                    trace.mark("select-b-before")
                    instrumentation.runOnMainSync { env.selected = sourceB.uri }
                    trace.mark("select-b-after")
                    await("new photo selected before old export completes") { find { it.text?.toString() == B_NAME } != null }
                    assertSame(ticket, ForegroundExports.gate.active())
                    assertFalse(ticket.stopRequested)
                    assertNull(fixture.journal(saveA).read())
                    assertNull(action("保存したJPEGを開く（開く前に照合します）"))
                    // Foreground save messages are intentionally process-wide, including after source changes.
                    assertNotNull("The global notice still controls A's active export", action("保存を取り消す"))
                    assertSame(ticket, ForegroundExports.gate.active())
                    assertSame(saveA, ticket.value.identity)
                    assertEquals(sourceA.fingerprint, saveA.request.source.fingerprint)
                    assertNotEquals(sourceB.fingerprint, saveA.request.source.fingerprint)
                    fixture.assertWorkingSource(saveA)
                    assertEquals(B_VALUES, AndroidPhotoEditRecipes(fixture.app).read(sourceB))
                    if (InstrumentationRegistry.getArguments().getString("gpuExportSwitchContended") == "true") {
                        // Controlled A contention, not an extension of B's admission/test deadlines.
                        val until = SystemClock.elapsedRealtime() + GPU_INPUT_READINESS_TIMEOUT_MS + 1_000
                        trace.mark("begin-fixed-a-contention")
                        while (SystemClock.elapsedRealtime() < until) {
                            assertSame(ticket, ForegroundExports.gate.active())
                            assertFalse(ticket.stopRequested)
                            assertNull(fixture.journal(saveA).read())
                            Thread.sleep(100)
                        }
                        val preparationError = find {
                            it.text?.toString() == "入力の準備を確認できません。再試行してください"
                        } != null
                        trace.mark("end-fixed-a-contention-bPreparationError=$preparationError")
                    }
                    // This must happen BEFORE A is released: completion-after-release is not concurrency.
                    await("B presents its own recipe while A remains at B1", budget.previewMs) {
                        env.owners.lastOrNull()?.let {
                            it.source == sourceB.uri && it.session.presented.value == B_VALUES
                        } == true
                    }
                    assertSame(ticket, ForegroundExports.gate.active())
                    assertTrue(saveA.hasUnreleasedResources)
                    assertNull(fixture.journal(saveA).read())
                    assertNull("B save authority is still queued behind A", action("JPEGを保存"))
                    trace.mark("b-presented-before-a-release")
                    trace.mark("release-a-band")
                    barrier.release.countDown()
                    await("old export finishes after photo switch", budget.saveMs) { ForegroundExports.gate.active() == null }
                    trace.mark("a-gate-cleared")
                    fixture.verifyPublication(saveA)
                    trace.mark("a-publication-verified")
                    // verifyPublication reads back the actual JPEG fingerprint, dimensions and owner.
                    // Bind that same publication record to A's immutable original identity, not just a UI name.
                    val publicationA = requireNotNull(fixture.journal(saveA).read())
                    val renderedA = publicationA.render as ManualOriginal24Render
                    assertEquals(requestA.captureId, renderedA.request.captureId)
                    assertEquals(requestA.generation, renderedA.request.generation)
                    assertEquals(requestA.recipe, renderedA.request.recipe)
                    assertEquals(publicationA.fingerprint, renderedA.outputFingerprint)
                    assertEquals(sourceA, renderedA.request.source)
                    assertEquals(sourceA.fingerprint, renderedA.request.source.fingerprint)
                    assertNotEquals(sourceB.fingerprint, renderedA.request.source.fingerprint)
                    assertEquals(publicationA.uri, saveA.state.value.uri)
                    barrier.witness.assertReleased()
                    assertEquals(requestA, saveA.request)
                    await("new photo presents its own persisted recipe", maxOf(120_000L, budget.previewMs)) {
                        env.owners.lastOrNull()?.let { it.source == sourceB.uri && it.session.presented.value == B_VALUES } == true &&
                            action("JPEGを保存") != null
                    }
                    assertEquals(2, env.owners.size)
                    assertNotNull(find { it.text?.toString() == B_NAME })
                    assertNull(find { it.text?.toString() == A_NAME })
                    assertNull("Old publication must not appear in new editor", action("保存したJPEGを開く（開く前に照合します）"))
                    assertNull(action("プレビューを再開"))
                    val saveB = AndroidManualOriginal24Saves.prepare(fixture.app, sourceB, B_VALUES.strength,
                        GpuExportBoundaryFixture.ALLOWED, PhotoAdjustmentPolicy.adjustments(B_VALUES))
                        .get(budget.preflightSeconds, TimeUnit.SECONDS).also { fixture.handles += it }
                    nextSave = saveB
                    assertNotSame(saveA, saveB)
                    assertEquals(sourceB, saveB.request.source)
                    assertEquals(sourceB.fingerprint, saveB.request.source.fingerprint)
                    assertNotEquals(renderedA.request.source.fingerprint, saveB.request.source.fingerprint)
                    assertNotEquals(requestA.captureId, saveB.request.captureId)
                    assertEquals(B_VALUES.strength, saveB.appliedStrength, 0.0)
                    assertEquals(PhotoAdjustmentPolicy.adjustments(B_VALUES), saveB.appliedAdjustments)
                    assertEquals(ManualOriginal24SavePhase.READY, saveB.state.value.phase)
                    assertNull(saveB.state.value.uri)
                    assertNull(fixture.journal(saveB).read())
                    assertNull("No second save may start implicitly", fixture.intent(saveB).read(ManualOriginal24RequestCodec.MAX_BYTES))
                    assertEquals(B_VALUES, AndroidPhotoEditRecipes(fixture.app).read(sourceB))
                    assertPreviewClosed(oldPreview)
                    fixture.verifyOriginals()
                } finally { barrier.release.countDown() }
            }
            }
            // A's single-attempt observer is gone; B gets its own real GPU witness.
            val saveB = requireNotNull(nextSave)
            val bWitness = GpuExportBoundaryWitness()
            Original24GpuOutput.observeForDiagnostics(bWitness).use {
                click("JPEGを保存")
                await("B real GPU publication and FGS closure", budget.saveMs) {
                    saveB.state.value.phase == ManualOriginal24SavePhase.PUBLISHED &&
                        ForegroundExports.gate.active() == null
                }
                fixture.verifyPublication(saveB)
                bWitness.assertReleased()
                val publishedB = requireNotNull(fixture.journal(saveB).read())
                val proofB = publishedB.render as ManualOriginal24Render
                assertEquals(sourceB, proofB.request.source)
                assertEquals(saveB.request.recipe, proofB.request.recipe)
                val saveA = fixture.handles.first()
                assertNotEquals(saveA.state.value.uri, saveB.state.value.uri)
                assertNotEquals(saveA.request.source.fingerprint, proofB.request.source.fingerprint)
                fixture.verifyPublication(saveA)
                fixture.verifyOriginals()
                android.util.Log.i("GpuConcurrentSaveSafety", "case=photo_switch_delayed_completion " +
                    "size=${fixture.width}x${fixture.height} oldPublishedToA=true newEditorShowsNoOldResult=true " +
                    "explicitBSavePublished=true originalsUnchanged=true")
            }
        }

        fun reselectingActiveAClosesNewPreviewAndRequiresExplicitResumeAfterPublication() = withEditor { fixture, env, _ ->
            val sourceA = fixture.sources.first()
            val sourceB = fixture.createSource()
            AndroidPhotoEditRecipes(fixture.app).save(sourceB, B_VALUES).get(30, TimeUnit.SECONDS)
            val originalA = env.owners.single()
            val barrier = BandBarrier()
            Original24GpuOutput.observeForDiagnostics(barrier.witness).use {
                try {
                    click("JPEGを保存")
                    val saveA = awaitActiveBand(fixture, barrier)
                    val ticket = requireNotNull(ForegroundExports.gate.active())
                    instrumentation.runOnMainSync { env.selected = sourceB.uri }
                    await("B displays during A save", 30_000) {
                        env.owners.lastOrNull()?.let {
                            it.source == sourceB.uri && it.session.presented.value == B_VALUES
                        } == true
                    }
                    val ownerB = env.owners.last()
                    val countBeforeReturn = env.owners.size
                    val inputOpens = java.util.concurrent.atomic.AtomicInteger()
                    GpuPhotoRollInputs.observeForDiagnostics(object : GpuPhotoRollInputs.DiagnosticObserver {
                        override fun preflightOpened() { inputOpens.incrementAndGet() }
                    }).use {
                        instrumentation.runOnMainSync { env.selected = sourceA.uri }
                        await("reselected A creates a distinct editor owner") {
                            env.owners.size == countBeforeReturn + 1 && env.owners.last().source == sourceA.uri
                        }
                        val returnedA = env.owners.last()
                        assertNotSame(originalA.session, returnedA.session)
                        assertNotSame(ownerB.session, returnedA.session)
                        assertPreviewClosed(returnedA)
                        assertPreviewClosed(ownerB)
                        assertNull(returnedA.session.presented.value)
                        assertEquals("Same active A must not prepare input again", 0, inputOpens.get())
                        assertSame(ticket, ForegroundExports.gate.active())
                        assertSame(saveA, ticket.value.identity)
                        assertFalse(ticket.stopRequested)
                        assertNotNull(action("保存を取り消す"))
                        assertNull(action("JPEGを保存"))
                        assertNull(action("プレビューを再開"))
                        assertNull(action("保存したJPEGを開く（開く前に照合します）"))
                        barrier.release.countDown()
                        await("A publishes while its reselected preview stays closed", 180_000) {
                            ForegroundExports.gate.active() == null
                        }
                        fixture.verifyPublication(saveA)
                        barrier.witness.assertReleased()
                        await("A offers explicit resume after publication") { action("プレビューを再開") != null }
                        assertEquals(countBeforeReturn + 1, env.owners.size)
                        assertNull(returnedA.session.presented.value)
                        assertPreviewClosed(returnedA)
                        assertEquals("Publication must not trigger implicit input open", 0, inputOpens.get())
                        click("プレビューを再開")
                        await("Explicit resume creates and presents fresh A", 30_000) {
                            env.owners.size == countBeforeReturn + 2 && env.owners.last().let {
                                it.source == sourceA.uri && it.session.presented.value == A_VALUES
                            }
                        }
                        assertNotSame(returnedA.session, env.owners.last().session)
                        assertTrue("Explicit resume must check the original again", inputOpens.get() > 0)
                        fixture.verifyPublication(saveA)
                        fixture.verifyOriginals()
                    }
                } finally { barrier.release.countDown() }
            }
        }

        fun switchingDisplayedBToCKeepsAExportAndClosesB() = interruptedPreview(PreviewInterruption.SWITCH)
        fun backgroundAfterBPresentationClosesPreviewWithoutCancellingA() = interruptedPreview(PreviewInterruption.BACKGROUND)
        fun contextLossOnDisplayedBDoesNotCancelOrReopenA() = interruptedPreview(PreviewInterruption.CONTEXT_LOSS)
        fun contextLossOnBFirstDrawDoesNotCancelOrReopenA() = interruptedPreview(PreviewInterruption.FIRST_DRAW_LOSS)

        fun switchingBWhilePreflightOwnsSnapshotDrainsOnlyBAndKeepsA() = interruptedPreparation(false)
        fun backgroundWhileBPreflightOwnsSnapshotDrainsOnlyBAndKeepsA() = interruptedPreparation(true)

        /** Hold a real B snapshot/FD before native preflight, not a delay guessed from UI text. */
        private fun interruptedPreparation(background: Boolean) = withEditor { fixture, env, scenario ->
            val sourceB = fixture.createSource()
            val sourceC = if (background) null else fixture.createSource()
            val valuesC = PhotoEditValues(.25, 10.0, .1)
            val recipes = AndroidPhotoEditRecipes(fixture.app)
            recipes.save(sourceB, B_VALUES).get(30, TimeUnit.SECONDS)
            sourceC?.let { recipes.save(it, valuesC).get(30, TimeUnit.SECONDS) }
            val barrier = BandBarrier()
            val preflight = CountDownLatch(1)
            val releaseInput = CountDownLatch(1)
            val inputClosed = CountDownLatch(1)
            val first = AtomicBoolean(true)
            Original24GpuOutput.observeForDiagnostics(barrier.witness).use {
                try {
                    click("JPEGを保存")
                    val saveA = awaitActiveBand(fixture, barrier)
                    val ticket = requireNotNull(ForegroundExports.gate.active())
                    val intentA = requireNotNull(fixture.intent(saveA).read(ManualOriginal24RequestCodec.MAX_BYTES))
                    GpuPhotoRollInputs.observeForDiagnostics(object : GpuPhotoRollInputs.DiagnosticObserver {
                        override fun preflightOpened() {
                            if (first.compareAndSet(true, false)) {
                                preflight.countDown()
                                check(releaseInput.await(30, TimeUnit.SECONDS)) { "B preflight test barrier expired" }
                            }
                        }
                        override fun released() { inputClosed.countDown() }
                    }).use {
                        try {
                            instrumentation.runOnMainSync { env.selected = sourceB.uri }
                            assertTrue("B must own a real snapshot while A exports", preflight.await(30, TimeUnit.SECONDS))
                            val ownerB = env.owners.last()
                            assertEquals(sourceB.uri, ownerB.source)
                            assertNull(ownerB.session.presented.value)
                            assertEquals(1L, inputClosed.count)
                            if (background) scenario.moveToState(Lifecycle.State.CREATED)
                            else {
                                instrumentation.runOnMainSync { env.selected = requireNotNull(sourceC).uri }
                                await("C selection disposes B before releasing its input", 10_000) {
                                    env.owners.lastOrNull()?.source == sourceC?.uri
                                }
                            }
                            assertPreviewClosed(ownerB)
                            // Cancellation is not closure while the real snapshot/FD is still retained.
                            assertEquals(1L, inputClosed.count)
                            releaseInput.countDown()
                            assertTrue("B snapshot/FD/token must all close", inputClosed.await(30, TimeUnit.SECONDS))
                            assertPreviewClosed(ownerB)
                            assertNull("Stale B input must never present", ownerB.session.presented.value)
                            if (!background) await("C presents after B input drains", 30_000) {
                                env.owners.lastOrNull()?.let {
                                    it.source == sourceC?.uri && it.session.presented.value == valuesC
                                } == true
                            }
                            assertSame(ticket, ForegroundExports.gate.active())
                            assertFalse(ticket.stopRequested)
                            assertTrue(saveA.hasUnreleasedResources)
                            assertNull(fixture.journal(saveA).read())
                            assertArrayEquals(intentA, fixture.intent(saveA).read(ManualOriginal24RequestCodec.MAX_BYTES))
                            fixture.assertWorkingSource(saveA)
                        } finally { releaseInput.countDown() }
                    }
                    barrier.release.countDown()
                    await("A publishes after B preparation cancellation", 180_000) { ForegroundExports.gate.active() == null }
                    fixture.verifyPublication(saveA)
                    barrier.witness.assertReleased()
                    fixture.verifyOriginals()
                } finally { releaseInput.countDown(); barrier.release.countDown() }
            }
        }

        /** B has no GL context during preflight: lose A's active export context at this boundary. */
        fun exportContextLossWhileBPreflightIsHeldDoesNotReleaseBInput() =
            withEditor(expectedGpuFailures = 1, expectedReason = GpuSaveFailureReason.CONTEXT_LOST) { fixture, env, _ ->
                val sourceB = fixture.createSource()
                AndroidPhotoEditRecipes(fixture.app).save(sourceB, B_VALUES).get(30, TimeUnit.SECONDS)
                val barrier = BandBarrier(failAfterRelease = true)
                val preflight = CountDownLatch(1)
                val releaseInput = CountDownLatch(1)
                val inputClosed = CountDownLatch(1)
                Original24GpuOutput.observeForDiagnostics(barrier.witness).use {
                    try {
                        click("JPEGを保存")
                        val saveA = awaitActiveBand(fixture, barrier)
                        val requestA = saveA.request
                        val intentA = requireNotNull(fixture.intent(saveA).read(ManualOriginal24RequestCodec.MAX_BYTES))
                        GpuPhotoRollInputs.observeForDiagnostics(object : GpuPhotoRollInputs.DiagnosticObserver {
                            override fun preflightOpened() {
                                preflight.countDown()
                                check(releaseInput.await(60, TimeUnit.SECONDS)) { "B retained input barrier expired" }
                            }
                            override fun released() { inputClosed.countDown() }
                        }).use {
                            try {
                                instrumentation.runOnMainSync { env.selected = sourceB.uri }
                                assertTrue(preflight.await(30, TimeUnit.SECONDS))
                                val ownerB = env.owners.last()
                                assertEquals(sourceB.uri, ownerB.source)
                                assertNull(ownerB.session.presented.value)
                                barrier.release.countDown()
                                await("A context failure closes only export", 30_000) {
                                    saveA.state.value.phase == ManualOriginal24SavePhase.GPU_FAILED &&
                                        ForegroundExports.gate.active() == null
                                }
                                assertEquals(GpuSaveFailureReason.CONTEXT_LOST, saveA.state.value.gpuFailure?.reason)
                                fixture.assertClosed(saveA, unpublished = true)
                                barrier.witness.assertReleased()
                                assertEquals(requestA, saveA.request)
                                assertArrayEquals(intentA, fixture.intent(saveA).read(ManualOriginal24RequestCodec.MAX_BYTES))
                                assertEquals("A release must not release B's retained snapshot/token", 1L, inputClosed.count)
                                assertNull(ownerB.session.failure.value)
                                releaseInput.countDown()
                                assertTrue(inputClosed.await(30, TimeUnit.SECONDS))
                                await("B displays and prepares its own save after A failure", 30_000) {
                                    ownerB.session.presented.value == B_VALUES && action("JPEGを保存") != null
                                }
                                val saveB = AndroidManualOriginal24Saves.prepare(fixture.app, sourceB, B_VALUES.strength,
                                    GpuExportBoundaryFixture.ALLOWED, PhotoAdjustmentPolicy.adjustments(B_VALUES))
                                    .get(30, TimeUnit.SECONDS).also { fixture.handles += it }
                                assertEquals(sourceB, saveB.request.source)
                                assertEquals(ManualOriginal24SavePhase.READY, saveB.state.value.phase)
                                assertNull(fixture.journal(saveB).read())
                                assertNull(fixture.intent(saveB).read(ManualOriginal24RequestCodec.MAX_BYTES))
                                assertEquals(ManualOriginal24SavePhase.GPU_FAILED, saveA.state.value.phase)
                                fixture.verifyOriginals()
                            } finally { releaseInput.countDown() }
                        }
                    } finally { releaseInput.countDown(); barrier.release.countDown() }
                }
            }

        private enum class PreviewInterruption { SWITCH, BACKGROUND, CONTEXT_LOSS, FIRST_DRAW_LOSS }

        /** Real B input/render and A export. Context loss is an injected engine exception, not OS loss.
         * First-draw loss and presented-B loss are distinct; neither claims loss during native decode. */
        private fun interruptedPreview(interruption: PreviewInterruption) = withEditor { fixture, env, scenario ->
            val sourceB = fixture.createSource()
            AndroidPhotoEditRecipes(fixture.app).save(sourceB, B_VALUES).get(30, TimeUnit.SECONDS)
            val barrier = BandBarrier()
            Original24GpuOutput.observeForDiagnostics(barrier.witness).use {
                try {
                    click("JPEGを保存")
                    val saveA = awaitActiveBand(fixture, barrier)
                    val ticket = requireNotNull(ForegroundExports.gate.active())
                    val intentA = requireNotNull(fixture.intent(saveA).read(ManualOriginal24RequestCodec.MAX_BYTES))
                    if (interruption == PreviewInterruption.FIRST_DRAW_LOSS) env.failNextPreview.set(true)
                    instrumentation.runOnMainSync { env.selected = sourceB.uri }
                    await("B first draw during A export", 30_000) {
                        env.owners.lastOrNull()?.let {
                            it.source == sourceB.uri && if (interruption == PreviewInterruption.FIRST_DRAW_LOSS)
                                it.session.failure.value is GpuContextLostException else it.session.presented.value == B_VALUES
                        } == true
                    }
                    val ownerB = env.owners.last()
                    when (interruption) {
                        PreviewInterruption.SWITCH -> {
                            val sourceC = fixture.createSource()
                            val valuesC = PhotoEditValues(.25, 10.0, .1)
                            AndroidPhotoEditRecipes(fixture.app).save(sourceC, valuesC).get(30, TimeUnit.SECONDS)
                            instrumentation.runOnMainSync { env.selected = sourceC.uri }
                            await("C replaces B without waiting for A", 30_000) {
                                env.owners.lastOrNull()?.let {
                                    it.source == sourceC.uri && it.session.presented.value == valuesC
                                } == true
                            }
                            assertPreviewClosed(ownerB)
                        }
                        PreviewInterruption.BACKGROUND -> {
                            scenario.moveToState(Lifecycle.State.CREATED)
                            assertPreviewClosed(ownerB)
                        }
                        PreviewInterruption.CONTEXT_LOSS, PreviewInterruption.FIRST_DRAW_LOSS -> {
                            if (interruption == PreviewInterruption.CONTEXT_LOSS) {
                                env.failNextPreview.set(true)
                                ownerB.session.submit(PhotoEditValues(.45, -30.0, -.4))
                            } else assertNull(ownerB.session.presented.value)
                            await("B reports injected context loss") { ownerB.session.failure.value is GpuContextLostException }
                            val snapshot = previewSnapshot(ownerB)
                            assertEquals(0L, snapshot.allocatedBytes)
                            assertEquals(0, snapshot.windowCount)
                            ownerB.ledger.get()?.let { assertEquals(0, it.textureCount) }
                            val count = env.owners.size
                            ownerB.session.submit(B_VALUES)
                            assertEquals(snapshot.drawCount, previewSnapshot(ownerB).drawCount)
                            assertEquals("Failure must not create another session", count, env.owners.size)
                            ownerB.session.close()
                            assertPreviewClosed(ownerB)
                        }
                    }
                    assertSame(ticket, ForegroundExports.gate.active())
                    assertFalse(ticket.stopRequested)
                    assertTrue(saveA.hasUnreleasedResources)
                    assertNull(fixture.journal(saveA).read())
                    assertArrayEquals(intentA, fixture.intent(saveA).read(ManualOriginal24RequestCodec.MAX_BYTES))
                    fixture.assertWorkingSource(saveA)
                    barrier.release.countDown()
                    await("A publishes despite B interruption", 180_000) { ForegroundExports.gate.active() == null }
                    fixture.verifyPublication(saveA)
                    barrier.witness.assertReleased()
                    assertArrayEquals(intentA, fixture.intent(saveA).read(ManualOriginal24RequestCodec.MAX_BYTES))
                    assertEquals(B_VALUES, AndroidPhotoEditRecipes(fixture.app).read(sourceB))
                    assertPreviewClosed(ownerB)
                    fixture.verifyOriginals()
                } finally { barrier.release.countDown() }
            }
        }

        private fun previewSnapshot(owner: PreviewOwner): GpuPreviewSnapshot {
            val values = LinkedBlockingQueue<GpuPreviewSnapshot>()
            owner.session.renderer.snapshot { values.offer(it) }
            return requireNotNull(values.poll(10, TimeUnit.SECONDS))
        }

        /** Test-only sampling; diagnostic overhead is evidence, not a performance measurement.
         * Never touches admission, queue ordering or retry/timeout values. */
        private class SwitchTrace(private val env: EditorEnvironment) : AutoCloseable {
            val save = AtomicReference<AndroidManualOriginal24Saves.ManualOriginal24Handle>()
            private val enabled = InstrumentationRegistry.getArguments().getString("gpuExportSwitchTrace") == "true"
            private val executor = if (enabled) Executors.newSingleThreadScheduledExecutor { task ->
                Thread(task, "gpu-switch-test-trace").apply { isDaemon = true }
            } else null
            private val started = SystemClock.elapsedRealtime()
            init { executor?.scheduleAtFixedRate({ sample("sample", SystemClock.elapsedRealtime()) }, 0, 2, TimeUnit.SECONDS) }
            fun mark(stage: String) {
                if (!enabled) return
                val eventAt = SystemClock.elapsedRealtime()
                try { executor?.execute { sample(stage, eventAt) } } catch (_: Throwable) { /* Diagnostics cannot replace evidence. */ }
            }
            private fun sample(stage: String, eventAt: Long) {
                val now = SystemClock.elapsedRealtime()
                try {
                    val current = save.get()
                    val publication = env.publications.value
                    val owners = env.owners.mapIndexed { index, owner ->
                        "owner$index(surface=${owner.session.renderer.surfaceAttached.value}," +
                            "presented=${owner.session.presented.value},failure=${owner.session.failure.value?.javaClass?.simpleName})"
                    }.joinToString(";")
                    val stacks = Thread.getAllStackTraces().entries.filter { (thread, frames) ->
                        thread.name == "manual-develop" || frames.any {
                            it.className.endsWith("ManualDevelopPhotoRollRenderer") && it.methodName == "openGpu"
                        }
                    }.joinToString(";") { (thread, frames) ->
                        "${thread.name}:${thread.state}:" + frames.take(24).joinToString("|") {
                            "${it.className}.${it.methodName}:${it.lineNumber}"
                        }
                    }
                    output("eventAt=$eventAt observedAt=$now elapsed=${now - started} stage=$stage " +
                        "gateActive=${ForegroundExports.gate.active() != null} " +
                        "aPhase=${current?.state?.value?.phase} aHeld=${current?.hasUnreleasedResources} " +
                        "publication=${publication.sequence}:${publication.observation.cameraState}:" +
                        "${ManualDevelopPolicy.previewBlockers(publication.observation.conditions)} $owners stacks=$stacks")
                } catch (failure: Throwable) {
                    output("eventAt=$eventAt observedAt=$now stage=$stage diagnosticFailure=${failure.javaClass.simpleName}")
                }
            }
            private fun output(value: String) {
                try { InstrumentationRegistry.getInstrumentation().sendStatus(0,
                    Bundle().apply { putString("stream", "\nGpuSwitchTrace $value\n") }) }
                catch (_: Throwable) { /* Never replace a test failure with a reporting failure. */ }
            }
            override fun close() {
                mark("trace-close")
                executor?.shutdown()
                try { if (executor?.awaitTermination(5, TimeUnit.SECONDS) == false) executor.shutdownNow() }
                catch (_: InterruptedException) { executor?.shutdownNow(); Thread.currentThread().interrupt() }
            }
        }
        private class BandBarrier(private val failAfterRelease: Boolean = false, private val holdSeconds: Long = 90) {
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val event = AtomicReference<GpuExportBoundaryWitness.Event>()
            val witness = GpuExportBoundaryWitness { current ->
                if (current.complete && current.stage == "B1" && current.origin == 256 && event.compareAndSet(null, current)) {
                    entered.countDown()
                    check(release.await(holdSeconds, TimeUnit.SECONDS)) { "Active GPU boundary barrier expired" }
                    if (failAfterRelease) throw GpuContextLostException("Synthetic export loss while B prepares")
                }
            }
        }

        /** Test wait bounds only; 12MP values follow #469's 4000x3000 lifecycle cases. Not performance gates. */
        private data class Budget(val bandSeconds: Long, val holdSeconds: Long, val previewMs: Long,
            val saveMs: Long, val preflightSeconds: Long)
        private fun budget(fixture: GpuExportBoundaryFixture) =
            if (fixture.width.toLong() * fixture.height > GpuExportBoundaryFixture.WIDTH.toLong() * GpuExportBoundaryFixture.HEIGHT)
                Budget(bandSeconds = 180, holdSeconds = 420, previewMs = 180_000, saveMs = 600_000, preflightSeconds = 120)
            else Budget(bandSeconds = 60, holdSeconds = 90, previewMs = 30_000, saveMs = 180_000, preflightSeconds = 60)

        private fun awaitActiveBand(fixture: GpuExportBoundaryFixture, barrier: BandBarrier): AndroidManualOriginal24Saves.ManualOriginal24Handle {
            assertTrue("Actual renderer must reach B1's second completed band",
                barrier.entered.await(budget(fixture).bandSeconds, TimeUnit.SECONDS))
            val event = requireNotNull(barrier.event.get())
            assertEquals(256, event.rows)
            assertTrue(event.balance.bytes > 0 && event.balance.textures > 0)
            val ticket = requireNotNull(ForegroundExports.gate.active())
            assertTrue(ticket.started)
            assertFalse(ticket.stopRequested)
            val save = ticket.value.identity as AndroidManualOriginal24Saves.ManualOriginal24Handle
            fixture.handles += save
            assertEquals(fixture.sources.first(), save.request.source)
            assertTrue(save.hasUnreleasedResources)
            fixture.assertWorkingSource(save)
            return save
        }

        private data class PreviewOwner(val source: String, val session: GpuPhotoRollSession, val ledger: AtomicReference<GpuMemoryLedger>)
        private inner class EditorEnvironment(val fixture: GpuExportBoundaryFixture) {
            var selected by mutableStateOf(fixture.sources.first().uri)
            val owners = CopyOnWriteArrayList<PreviewOwner>()
            val failNextPreview = AtomicBoolean()
            val publications = MutableStateFlow(GpuInputPublication())
            val observer = PhotoRollResourceObserver(fixture.app, DevelopExecution::updateConditions,
                onPublication = { observation -> publications.update { GpuInputPublication(it.sequence + 1, observation) } })
            val renderer = ManualDevelopPhotoRollRenderer(fixture.app, observer::snapshot)
            private val repository = PhotoRollRepository(fixture.app.contentResolver, fixture.app.packageName)
            fun install() {
                ui.content = {
                    val host = requireNotNull(LocalActivity.current) as PhotoRollActivity
                    val uiContext = remember(host) { object : ContextWrapper(host) {
                        override fun getApplicationContext(): Context = fixture.app
                        override fun getNoBackupFilesDir(): File = fixture.app.noBackupFilesDir
                        override fun getCacheDir(): File = fixture.app.cacheDir
                        override fun getSharedPreferences(name: String, mode: Int) = fixture.app.getSharedPreferences(name, mode)
                        override fun getContentResolver() = fixture.app.contentResolver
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
                    // Match PhotoRollScreen's key(selectedUri) lifetime, without impersonating a
                    // list gesture or changing the production editor/preview implementation.
                    key(selected) { CompositionLocalProvider(LocalContext provides uiContext) {
                        CaptureTheme {
                            GpuPhotoRollEditor(repository, renderer, selected, false,
                                if (selected == fixture.sources.first().uri) A_NAME else B_NAME,
                                state.isAtLeast(Lifecycle.State.RESUMED), publications, host.previewTrimEpoch, {},
                                Modifier.fillMaxSize().safeDrawingPadding(), createSession = ::newSession)
                        }
                    } }
                }
            }
            private fun newSession(assets: AssetManager): GpuPhotoRollSession {
                val ledger = AtomicReference<GpuMemoryLedger>()
                return GpuPhotoRollSession(assets) { egl, memory ->
                    check(ledger.compareAndSet(null, memory))
                    val real = DefaultStageClearGpu(egl, memory, createPresenter = windowTestPresenter(egl, memory))
                    object : StageClearGpu by real {
                        override fun renderPreview(photo: StageClearGpuPhoto, params: GpuRenderParams,
                            target: GpuPreviewTarget, display: GpuDisplayOptions): GpuFrameStats {
                            if (failNextPreview.compareAndSet(true, false))
                                throw GpuContextLostException("Synthetic concurrent-preview context loss")
                            return real.renderPreview(photo, params, target, display)
                        }
                    }
                }.also { owners += PreviewOwner(selected, it, ledger) }
            }
        }

        private fun withEditor(expectedGpuFailures: Long = 0, expectedReason: GpuSaveFailureReason? = null,
            width: Int = GpuExportBoundaryFixture.WIDTH, height: Int = GpuExportBoundaryFixture.HEIGHT,
            body: (GpuExportBoundaryFixture, EditorEnvironment, ActivityScenario<PhotoRollActivity>) -> Unit) =
            GpuExportBoundaryFixture.run(expectedGpuFailures, expectedReason, width, height, ordinaryActivity = true) { fixture ->
                check(ForegroundExports.gate.active() == null)
                var camera: PhotoRollCameraOwners.Owner? = null
                val env = EditorEnvironment(fixture)
                var primaryFailure: Throwable? = null
                try {
                    instrumentation.runOnMainSync { camera = AndroidPhotoRollCameraObservations.register {
                        PhotoRollCameraSnapshot(false, false, false, false)
                    } }
                    AndroidPhotoEditRecipes(fixture.app).save(fixture.sources.first(), A_VALUES).get(30, TimeUnit.SECONDS)
                    env.install()
                    ActivityScenario.launch(PhotoRollActivity::class.java).use { scenario ->
                        await("initial GPU editor", maxOf(120_000L, budget(fixture).previewMs)) {
                            action("JPEGを保存") != null && env.owners.singleOrNull()?.session?.presented?.value == A_VALUES
                        }
                        body(fixture, env, scenario)
                    }
                } catch (error: Throwable) {
                    primaryFailure = error
                    fixture.reportFailure("editor-failure-before-owner-cleanup", error)
                    throw error
                } finally {
                    var retained = primaryFailure
                    fun cleanup(action: () -> Unit) {
                        try { action() } catch (failure: Throwable) {
                            val primary = retained
                            if (primary == null) retained = failure
                            else if (primary !== failure) primary.addSuppressed(failure)
                        }
                    }
                    cleanup {
                        ForegroundExports.gate.active()?.let { ticket ->
                            val save = ticket.value.identity as? AndroidManualOriginal24Saves.ManualOriginal24Handle
                            // Only cancel this test's source, never an unrelated active save.
                            if (save?.request?.source in fixture.sources) {
                                if (save != null && save !in fixture.handles) fixture.handles += save
                                ForegroundExports.cancel(ticket.value)
                            }
                        }
                    }
                    env.owners.forEach { owner -> cleanup { owner.session.close() } }
                    env.owners.forEach { owner -> cleanup { assertPreviewClosed(owner) } }
                    cleanup { GpuPhotoRollRetiredOwners.releaseBeforeOpen() }
                    cleanup { env.renderer.discardTransientInputs() }
                    cleanup { AndroidManualOriginal24Saves.discardPreview(fixture.app).get(60, TimeUnit.SECONDS) }
                    cleanup { await("test FGS cleanup") { ForegroundExports.gate.active() == null } }
                    cleanup { env.observer.stop() }
                    cleanup { instrumentation.runOnMainSync { camera?.close() } }
                    // Cleanup-only failure fails the test; otherwise keep the original assertion primary.
                    if (primaryFailure == null) retained?.let { throw it }
                }
            }

        private fun assertPreviewClosed(owner: PreviewOwner) {
            assertTrue(owner.session.renderer.awaitClosed(10_000))
            owner.ledger.get()?.let { assertEquals(0L, it.allocatedBytes); assertEquals(0, it.textureCount) }
        }
        private fun find(matches: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
            fun visit(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
                if (node == null || !node.refresh()) return null
                if (matches(node)) return node
                for (index in 0 until node.childCount) visit(node.getChild(index))?.let { return it }
                return null
            }
            instrumentation.uiAutomation.clearCache()
            return visit(ui.fixtureRoot())
        }
        private fun action(label: String): AccessibilityNodeInfo? {
            var node = find { it.text?.toString() == label || it.contentDescription?.toString() == label }
            while (node != null && !node.isClickable && node.isEnabled) node = node.parent
            return node?.takeIf { it.refresh() && it.isVisibleToUser && it.isClickable && it.isEnabled }
        }
        private fun click(label: String) {
            var node: AccessibilityNodeInfo? = null
            await(label) { action(label).also { node = it } != null }
            assertTrue(requireNotNull(node).performAction(AccessibilityNodeInfo.ACTION_CLICK))
            instrumentation.waitForIdleSync()
        }
        private fun await(label: String, timeoutMs: Long = 60_000, condition: () -> Boolean) {
            val deadline = SystemClock.elapsedRealtime() + timeoutMs
            do {
                instrumentation.waitForIdleSync()
                if (condition()) return
                Thread.sleep(50)
            } while (SystemClock.elapsedRealtime() < deadline)
            ui.failure(label)
            error("GPU active ownership did not reach: $label")
        }
        companion object {
            const val WIDTH_12MP = 4000
            const val HEIGHT_12MP = 3000
            private const val A_NAME = "SYNTHETIC EXPORT A"
            private const val B_NAME = "SYNTHETIC EXPORT B"
            private val A_VALUES = PhotoEditValues(.65, 20.0, .3)
            private val B_VALUES = PhotoEditValues(.35, -30.0, -.4)
        }
    }

    /** Product list/back/editor/FGS; only private storage and host composition are test-isolated.
     * No selectedUri injection, permission grant, CPU comparison or production hook.
     * Not a test of PhotoRollActivity's own dependency-construction wiring. */
    private class RealListSwitch(private val ui: SyntheticFixtureRule) {
        private val instrumentation = InstrumentationRegistry.getInstrumentation()

        fun realListSwitchKeepsAAndRequiresExplicitBSave() =
            GpuExportBoundaryFixture.run(ordinaryActivity = true) { f ->
                val app = f.app
                cameraRollReadPermissions(Build.VERSION.SDK_INT).forEach {
                    check(app.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED) {
                        "Required existing permission missing: $it"
                    }
                }
                check(ForegroundExports.gate.active() == null)
                val a = f.sources.single()
                val b = f.createSource()
                assertNotEquals(a.fingerprint, b.fingerprint)
                val nameA = displayName(app, a)
                val nameB = displayName(app, b)
                val recipes = AndroidPhotoEditRecipes(app)
                recipes.save(a, A_VALUES).get(30, TimeUnit.SECONDS)
                recipes.save(b, B_VALUES).get(30, TimeUnit.SECONDS)
                val env = ListEnvironment(f)
                val barrier = Barrier()
                var primary: Throwable? = null
                try {
                    env.install()
                    ActivityScenario.launch(PhotoRollActivity::class.java).use { scenario ->
                        click(nameA)
                        await("A displayed and ready") { readyRecipe(A_VALUES) }
                        awaitSurfacePixels(scenario)
                        val saveA = requireNotNull(AndroidManualOriginal24Saves.knownPrepared(a))
                        f.handles += saveA
                        assertRecipe(saveA, a, A_VALUES)
                        assertNull(f.journal(saveA).read())
                        assertNull(f.intent(saveA).read(ManualOriginal24RequestCodec.MAX_BYTES))
                        val requestA = saveA.request
                        Original24GpuOutput.observeForDiagnostics(barrier.witness).use {
                            try {
                                click(SAVE)
                                assertTrue(barrier.entered.await(60, TimeUnit.SECONDS))
                                val band = requireNotNull(barrier.event.get())
                                assertEquals(256, band.rows)
                                assertTrue(band.balance.bytes > 0 && band.balance.textures > 0)
                                val ticket = requireNotNull(ForegroundExports.gate.active())
                                assertTrue(ticket.started)
                                assertSame(saveA, ticket.value.identity)
                                f.assertWorkingSource(saveA)
                                val intentA = requireNotNull(f.intent(saveA).read(ManualOriginal24RequestCodec.MAX_BYTES))

                                scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
                                await("product list after Back") { action(nameB) != null }
                                click(nameB)
                                await("B recipe presented while A holds band") {
                                    find { it.text?.toString() == nameB } != null &&
                                        recipeLabels(B_VALUES) && noDirtyMarker()
                                }
                                awaitSurfacePixels(scenario)
                                assertSame(ticket, ForegroundExports.gate.active())
                                assertFalse(ticket.stopRequested)
                                assertEquals(requestA, saveA.request)
                                f.assertWorkingSource(saveA)
                                assertNull(f.journal(saveA).read())
                                assertArrayEquals(intentA, f.intent(saveA).read(ManualOriginal24RequestCodec.MAX_BYTES))
                                assertNull(action(OPEN))
                                assertEquals(B_VALUES, recipes.read(b))

                                barrier.release.countDown()
                                await("A publication with B still ready", 180_000) {
                                    saveA.state.value.phase == ManualOriginal24SavePhase.PUBLISHED &&
                                        ForegroundExports.gate.active() == null && readyRecipe(B_VALUES)
                                }
                                barrier.witness.assertReleased()
                                f.verifyPublication(saveA)
                                assertEquals(requestA, saveA.request)
                                assertArrayEquals(intentA, f.intent(saveA).read(ManualOriginal24RequestCodec.MAX_BYTES))
                            } finally { barrier.release.countDown() }
                        }
                        assertNotNull(find { it.text?.toString() == nameB })
                        assertNull(find { it.text?.toString() == nameA })
                        assertNull("A result must not become B result", action(OPEN))
                        awaitSurfacePixels(scenario)
                        val saveB = requireNotNull(AndroidManualOriginal24Saves.knownPrepared(b))
                        f.handles += saveB
                        assertNotSame(saveA, saveB)
                        assertRecipe(saveB, b, B_VALUES)
                        assertEquals(ManualOriginal24SavePhase.READY, saveB.state.value.phase)
                        assertNull(saveB.state.value.uri)
                        assertNull(f.journal(saveB).read())
                        assertNull(f.intent(saveB).read(ManualOriginal24RequestCodec.MAX_BYTES))
                        assertNotEquals(saveA.request.captureId, saveB.request.captureId)
                        val requestB = saveB.request
                        val witnessB = GpuExportBoundaryWitness()
                        Original24GpuOutput.observeForDiagnostics(witnessB).use {
                            click(SAVE)
                            await("explicit B publication", 180_000) {
                                saveB.state.value.phase == ManualOriginal24SavePhase.PUBLISHED &&
                                    ForegroundExports.gate.active() == null
                            }
                            witnessB.assertReleased()
                        }
                        f.verifyPublication(saveB)
                        assertEquals(requestB, saveB.request)
                        assertNotEquals(saveA.state.value.uri, saveB.state.value.uri)
                        assertRecipe(saveA, a, A_VALUES)
                        assertRecipe(saveB, b, B_VALUES)
                        f.verifyOriginals()
                    }
                } catch (t: Throwable) {
                    primary = t
                    throw t
                } finally {
                    barrier.release.countDown()
                    env.closeOwned(primary)
                }
            }

        private inner class ListEnvironment(private val f: GpuExportBoundaryFixture) {
            private val app = f.app
            private val publications = MutableStateFlow(GpuInputPublication())
            private val observer = PhotoRollResourceObserver(app, DevelopExecution::updateConditions,
                onPublication = { value -> publications.update { GpuInputPublication(it.sequence + 1, value) } })
            private val renderer = ManualDevelopPhotoRollRenderer(app, observer::snapshot)
            private val repository = PhotoRollRepository(app.contentResolver, app.packageName)
            private var camera: PhotoRollCameraOwners.Owner? = null

            fun install() {
                instrumentation.runOnMainSync {
                    camera = AndroidPhotoRollCameraObservations.register { PhotoRollCameraSnapshot(false, false, false, false) }
                }
                ui.content = {
                    val host = requireNotNull(LocalActivity.current) as PhotoRollActivity
                    val context = remember(host) { object : ContextWrapper(host) {
                        override fun getApplicationContext(): Context = app
                        override fun getNoBackupFilesDir(): File = app.noBackupFilesDir
                        override fun getCacheDir(): File = app.cacheDir
                        override fun getSharedPreferences(name: String, mode: Int) = app.getSharedPreferences(name, mode)
                        override fun getContentResolver() = app.contentResolver
                    } }
                    val lifecycle = LocalLifecycleOwner.current.lifecycle
                    val state by lifecycle.currentStateFlow.collectAsState()
                    DisposableEffect(lifecycle) {
                        val listener = LifecycleEventObserver { _, event -> when (event) {
                            Lifecycle.Event.ON_START -> observer.start()
                            Lifecycle.Event.ON_RESUME -> observer.foreground(true)
                            Lifecycle.Event.ON_PAUSE -> observer.foreground(false)
                            Lifecycle.Event.ON_STOP -> observer.stop()
                            else -> Unit
                        } }
                        lifecycle.addObserver(listener)
                        onDispose { lifecycle.removeObserver(listener); observer.stop() }
                    }
                    CompositionLocalProvider(LocalContext provides context) {
                        CaptureTheme {
                            PhotoRollScreen(repository, renderer, state.isAtLeast(Lifecycle.State.RESUMED),
                                publications, host.previewTrimEpoch,
                                importConditions = { observer.snapshot().developConditions(rendererAvailable = true) },
                                close = host::finish)
                        }
                    }
                }
            }

            fun closeOwned(primary: Throwable?) {
                var secondary: Throwable? = null
                fun cleanup(block: () -> Unit) {
                    try { block() } catch (t: Throwable) {
                        val previous = primary ?: secondary
                        if (previous == null) secondary = t else if (previous !== t) previous.addSuppressed(t)
                    }
                }
                var mayDrain = true
                cleanup {
                    ForegroundExports.gate.active()?.let { ticket ->
                        val handle = ticket.value.identity as? AndroidManualOriginal24Saves.ManualOriginal24Handle
                        if (handle == null || f.sources.none { handle.matches(it) }) {
                            mayDrain = false
                            error("Do not cancel an unrelated save")
                        }
                        if (handle !in f.handles) f.handles += handle
                        ForegroundExports.cancel(ticket.value)
                    }
                }
                if (mayDrain) cleanup {
                    await("owned foreground save drained", 180_000) { ForegroundExports.gate.active() == null }
                }
                cleanup { renderer.discardTransientInputs() }
                cleanup { GpuPhotoRollRetiredOwners.releaseBeforeOpen() }
                cleanup { AndroidManualOriginal24Saves.discardPreview(app).get(60, TimeUnit.SECONDS) }
                cleanup { f.handles.distinct().forEach { f.assertClosed(it) } }
                cleanup { observer.stop() }
                cleanup { instrumentation.runOnMainSync { camera?.close() } }
                // No media/files are deleted here. Fixture retains failure evidence and performs
                // its verified, URI-specific cleanup only when this whole body succeeds.
                if (primary == null) secondary?.let { throw it }
            }
        }

        private class Barrier {
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val event = AtomicReference<GpuExportBoundaryWitness.Event>()
            val witness = GpuExportBoundaryWitness { value ->
                if (value.complete && value.stage == "B1" && value.origin == 256 && event.compareAndSet(null, value)) {
                    entered.countDown()
                    check(release.await(90, TimeUnit.SECONDS)) { "A active band hold expired" }
                }
            }
        }

        private fun assertRecipe(save: AndroidManualOriginal24Saves.ManualOriginal24Handle,
            source: SharedOriginalReference, values: PhotoEditValues) {
            assertEquals(source, save.request.source)
            assertEquals(values.strength, save.appliedStrength, 0.0)
            assertEquals(PhotoAdjustmentPolicy.adjustments(values), save.appliedAdjustments)
        }
        private fun displayName(app: Context, source: SharedOriginalReference): String = requireNotNull(
            app.contentResolver.query(Uri.parse(source.uri), arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)
        ).use { check(it.count == 1 && it.moveToFirst()); it.getString(0) }
        private fun readyRecipe(values: PhotoEditValues) = action(SAVE) != null && recipeLabels(values) && noDirtyMarker()
        private fun recipeLabels(values: PhotoEditValues) = PhotoEditParameter.entries.all { key ->
            val label = editValueLabel(key, requireNotNull(values[key]))
            find { it.stateDescription?.toString()?.substringBefore(" · ") == label } != null
        }
        private fun noDirtyMarker() = find {
            val state = it.stateDescription?.toString().orEmpty()
            state.contains("指定 · 未反映") || state.contains("表示中の値なし")
        } == null

        /** Polls only documented no-data readiness; other PixelCopy errors fail immediately. */
        private fun awaitSurfacePixels(scenario: ActivityScenario<PhotoRollActivity>) {
            await("real product Surface pixels", 15_000) {
                var surface: SurfaceView? = null
                fun locate(view: View) {
                    if (view is SurfaceView && view.isShown && view.width > 0 && view.height > 0) {
                        check(surface == null) { "More than one visible preview Surface" }
                        surface = view
                    }
                    if (view is ViewGroup) for (i in 0 until view.childCount) locate(view.getChildAt(i))
                }
                scenario.onActivity { locate(it.window.decorView) }
                val view = surface ?: return@await false
                if (!view.holder.surface.isValid) return@await false
                val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
                try {
                    val done = CountDownLatch(1)
                    var result = -1
                    PixelCopy.request(view, bitmap, { result = it; done.countDown() }, Handler(Looper.getMainLooper()))
                    assertTrue("PixelCopy callback", done.await(10, TimeUnit.SECONDS))
                    if (result == PixelCopy.ERROR_SOURCE_NO_DATA) return@await false
                    assertEquals(PixelCopy.SUCCESS, result)
                    val pixels = IntArray(bitmap.width * bitmap.height)
                    bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
                    pixels.toSet().size > 8
                } finally { bitmap.recycle() }
            }
        }
        private fun find(predicate: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
            fun visit(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
                if (node == null || !node.refresh()) return null
                if (predicate(node)) return node
                for (i in 0 until node.childCount) visit(node.getChild(i))?.let { return it }
                return null
            }
            instrumentation.uiAutomation.clearCache()
            return visit(ui.fixtureRoot())
        }
        private fun action(label: String): AccessibilityNodeInfo? {
            var node = find { it.text?.toString() == label || it.contentDescription?.toString() == label }
            while (node != null && !node.isClickable && node.isEnabled) node = node.parent
            return node?.takeIf { it.refresh() && it.isVisibleToUser && it.isClickable && it.isEnabled }
        }
        private fun click(label: String) {
            var node: AccessibilityNodeInfo? = null
            await(label) { action(label).also { node = it } != null }
            assertTrue(requireNotNull(node).performAction(AccessibilityNodeInfo.ACTION_CLICK))
            instrumentation.waitForIdleSync()
        }
        private fun await(label: String, timeoutMs: Long = 60_000, predicate: () -> Boolean) {
            val deadline = SystemClock.elapsedRealtime() + timeoutMs
            do {
                instrumentation.waitForIdleSync()
                if (predicate()) return
                Thread.sleep(50)
            } while (SystemClock.elapsedRealtime() < deadline)
            ui.failure(label)
            error("Real-list GPU save did not reach: $label")
        }
        private companion object {
            const val SAVE = "JPEGを保存"
            const val OPEN = "保存したJPEGを開く（開く前に照合します）"
            val A_VALUES = PhotoEditValues(.65, 20.0, .3)
            val B_VALUES = PhotoEditValues(.35, -30.0, -.4)
        }
    }
}
