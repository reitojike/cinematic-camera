package dev.cinematic.p0.photoroll

import android.app.KeyguardManager
import android.content.ComponentName
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.res.AssetManager
import android.graphics.Rect
import android.net.Uri
import android.opengl.EGL14
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import android.view.InputDevice
import android.view.MotionEvent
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
import dev.cinematic.p0.BuildConfig
import dev.cinematic.p0.CaptureTheme
import dev.cinematic.p0.gpu.*
import dev.cinematic.p0.gpu.preview.GpuInputPublication
import dev.cinematic.p0.jpegrender.original.GpuExportBoundaryWitness
import dev.cinematic.p0.jpegrender.original.Original24GpuOutput
import dev.cinematic.p0.jpegrender.original.Original24PreflightGeometry
import dev.cinematic.p0.jpegrender.original.Original24Request
import dev.cinematic.p0.jpegrender.original.isolatedGpuSaveSafetyApp
import dev.cinematic.p0.jpegrender.original.preserveSafetyCleanup
import dev.cinematic.p0.jpegrender.original.requireOwnedSafetyIdentity
import dev.cinematic.p0.jpegrender.original.seedVerifiedNoFaces
import dev.cinematic.p0.photoedit.AndroidPhotoEditRecipes
import dev.cinematic.p0.photoedit.PhotoAdjustmentPolicy
import dev.cinematic.p0.photoedit.PhotoEditValues
import dev.cinematic.p0.rawcapture.*
import dev.cinematic.p0.testing.syntheticTrialDng
import dev.cinematic.p0.testing.writeSyntheticTrialDng
import java.io.File
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** T3 M6. Original test names are stable method selectors. */
@RunWith(AndroidJUnit4::class)
class GpuSaveLifecycleSafetyMatrixAndroidTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val device get() = UiDevice.getInstance(instrumentation)
    @get:Rule val fixture = SyntheticFixtureRule()

    // A73 — GpuFullSizeSaveLifecycleSafetyAndroidTest
    @Test fun real12MpSavePublishesWhileScreenOffWithoutImplicitPreviewRestart() = runProfile(Profile.FULL_12MP_SCREEN_OFF)

    @Test fun recoveredPseudoContextLossUsesRealUiRetryAndSame12MpGeneration() = runProfile(Profile.FULL_12MP_UI_RETRY)

    // #469 — 12MP active-band pseudo context loss (not real driver loss) and direct slider attempts during save
    @Test fun active12MpSavePseudoContextLossKeepsOwnershipAndUsesRealUiSameGenerationRetry() =
        runProfile(Profile.FULL_12MP_ACTIVE_PSEUDO_CONTEXT_LOSS_RETRY)

    @Test fun directSliderOperationsDuring12MpSaveKeepRequestAndOutputUnchanged() =
        runProfile(Profile.FULL_12MP_SLIDER_DURING_SAVE)

    // A84 — GpuSaveLifecycleSafetyAndroidTest
    @Test fun gpuEditorSaveSurvivesHomeAndReturnWithoutImplicitPreviewRestart() = runProfile(Profile.COMPACT_ROT6_HOME_RETURN)

    private enum class Profile {
        FULL_12MP_SCREEN_OFF,
        FULL_12MP_UI_RETRY,
        FULL_12MP_ACTIVE_PSEUDO_CONTEXT_LOSS_RETRY,
        FULL_12MP_SLIDER_DURING_SAVE,
        COMPACT_ROT6_HOME_RETURN,
    }

    private fun runProfile(profile: Profile) = when (profile) {
        Profile.FULL_12MP_SCREEN_OFF -> full12MpScreenOff()
        Profile.FULL_12MP_UI_RETRY -> full12MpUiRetry()
        Profile.FULL_12MP_ACTIVE_PSEUDO_CONTEXT_LOSS_RETRY -> full12MpActivePseudoContextLossRetry()
        Profile.FULL_12MP_SLIDER_DURING_SAVE -> full12MpSliderDuringSave()
        Profile.COMPACT_ROT6_HOME_RETURN -> compactRot6HomeReturn()
    }

    private fun full12MpScreenOff() = withFixture { env ->
        env.installEditor()
        ActivityScenario.launch(PhotoRollActivity::class.java).use { scenario ->
            await("real 12MP GPU preview", PREPARE_TIMEOUT_MS) {
                action("JPEGを保存") != null && env.owners.lastOrNull()?.session?.presented?.value == VALUES
            }
            assertEquals(1, env.owners.size)
            val preview = env.owners.single()
            assertTrue(requireNotNull(preview.ledger.get()).peakAllocatedBytes > 0)
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val barrier = env.queue.manualOriginalIo {
                entered.countDown()
                check(release.await(180, TimeUnit.SECONDS)) { "Pre-producer UI barrier expired" }
            }
            try {
                assertTrue(entered.await(10, TimeUnit.SECONDS))
                click("JPEGを保存")
                await("actual FGS admitted before producer") { ForegroundExports.gate.active()?.started == true }
                val ticket = requireNotNull(ForegroundExports.gate.active())
                val save = (ticket.value.identity as AndroidManualOriginal24Saves.ManualOriginal24Handle)
                    .also { env.handle = it }
                env.assertServiceStartedAfterPreviewClosed(save)
                assertClosed(preview)
                env.assertRequest(save)
                assertNull(env.journal(save).read())
                env.assertEditsBlocked(save)

                assertTrue(device.pressHome())
                await("Home stops editor") { scenario.state == Lifecycle.State.CREATED }
                assertSame(ticket, ForegroundExports.gate.active())
                assertFalse(ticket.stopRequested)
                env.returnToEditor()
                await("return retains same running save") {
                    scenario.state == Lifecycle.State.RESUMED && action("保存を取り消す") != null
                }
                assertSame(ticket, ForegroundExports.gate.active())
                assertFalse(ticket.stopRequested)
                assertEquals("Home/return must not recreate preview during save", 1, env.owners.size)
                assertNull(action("プレビューを再開"))
                env.assertEditsBlocked(save)

                assertTrue(device.pressHome())
                await("second Home stops editor") { scenario.state == Lifecycle.State.CREATED }
                device.sleep()
                await("screen is off before producer starts") { !device.isScreenOn }
                assertSame(ticket, ForegroundExports.gate.active())
                assertFalse(ticket.stopRequested)
                assertNull("No publication exists while producer is queued", env.journal(save).read())
            } finally {
                release.countDown()
                barrier.get(30, TimeUnit.SECONDS)
            }
            // The entire real producer/publication runs after the Activity is stopped and display
            // is off. No checkpoint counter is interpreted as a particular GPU-band boundary.
            await("publication and FGS closure while screen off", SAVE_TIMEOUT_MS) {
                assertFalse("Unexpected screen wake during background save", device.isScreenOn)
                assertEquals(Lifecycle.State.CREATED, scenario.state)
                ForegroundExports.gate.active() == null
            }
            val save = requireNotNull(env.handle)
            env.verifyPublication(save)
            assertFalse(device.isScreenOn)
            assertEquals(1, env.owners.size)
            device.wakeUp()
            await("screen awake after background publication") { device.isScreenOn }
            check(!requireNotNull(env.app.getSystemService(KeyguardManager::class.java)).isKeyguardLocked) {
                "Environment failure: keyguard remains after wake; this test does not dismiss locks or change lock settings"
            }
            env.returnToEditor()
            await("return shows publication and explicit preview resume") {
                scenario.state == Lifecycle.State.RESUMED && action("保存したJPEGを開く（開く前に照合します）") != null &&
                    action("プレビューを再開") != null
            }
            assertEquals("Publication/return cannot implicitly reopen preview", 1, env.owners.size)
            assertEquals(1, env.serviceStarts.get())
            click("プレビューを再開")
            await("only explicit resume presents original recipe", PREPARE_TIMEOUT_MS) {
                env.owners.size == 2 && env.owners.last().session.presented.value == VALUES
            }
            env.assertRequest(save)
            scenario.moveToState(Lifecycle.State.CREATED)
        }
    }

    private fun full12MpUiRetry() = withFixture { env ->
        // Persist the exact same recipe before both factory prepare and editor open. A changed
        // recipe would legitimately request a new generation and cannot recover GPU_FAILED.
        DevelopExecution.updateConditions(ALLOWED)
        val save = AndroidManualOriginal24Saves.prepare(env.app, env.source, VALUES.strength, ALLOWED,
            PhotoAdjustmentPolicy.adjustments(VALUES)).get(120, TimeUnit.SECONDS).also { env.handle = it }
        // Normal UI prepares through prepareGpu, which publishes the knownPrepared index.
        // This is same-process retry, not cold process-death restoration.
        val indexed = AndroidManualOriginal24Saves.prepareGpu(env.app, env.source, save.geometry,
            VALUES.strength, ALLOWED, PhotoAdjustmentPolicy.adjustments(VALUES)) { false }
            .get(120, TimeUnit.SECONDS)
        assertSame(save, indexed)
        assertEquals(save.request, indexed.request)
        assertEquals(save.geometry, indexed.geometry)
        assertSame(save, AndroidManualOriginal24Saves.knownPrepared(env.source))
        val request = save.request
        env.assertRequest(save)
        val beforeCount = env.failureCount()
        check(beforeCount in 0 until Long.MAX_VALUE)
        val injected = AtomicBoolean()
        val firstGlThread = AtomicReference<Thread>()
        val sourceBoundarySeen = AtomicBoolean()
        val failed = save.advance(ALLOWED) {
            if (EGL14.eglGetCurrentContext() != EGL14.EGL_NO_CONTEXT && injected.compareAndSet(false, true)) {
                firstGlThread.set(Thread.currentThread())
                // Observe the actual factory snapshot and full RGB16 source before GPU failure.
                val work = File(env.directory(save), "original-work")
                val snapshot = File(work, "source-snapshot.dng")
                val raster = File(work, "source-linear.rgb16")
                if (snapshot.isFile && snapshot.length() == env.source.fingerprint.bytes &&
                    raster.isFile && raster.length() == WIDTH.toLong() * HEIGHT * 6) {
                    DngContentVerifier.verify(env.source.fingerprint, { snapshot.inputStream() })
                    sourceBoundarySeen.set(true)
                }
                throw GpuContextLostException("Synthetic UI export pseudo context loss")
            }
            false // Classification/cleanup must see failure, never a latched cancellation.
        }.get(SAVE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        assertTrue("Pseudo exception must originate with an actual current EGL context", injected.get())
        assertTrue("Full original snapshot/raster boundary must be reached", sourceBoundarySeen.get())
        assertFalse("First actual export GL thread must have terminated", requireNotNull(firstGlThread.get()).isAlive)
        assertEquals(ManualOriginal24SavePhase.GPU_FAILED, failed.phase)
        assertEquals(GpuSaveFailure(GpuSaveFailureReason.CONTEXT_LOST, 1), failed.gpuFailure)
        assertNull(failed.uri)
        assertFalse(save.hasUnreleasedResources)
        assertFalse(File(env.directory(save), "original-work").exists())
        assertFalse(File(env.directory(save), "output.jpg").exists())
        assertNull(env.journal(save).read())
        env.assertFailureCount(beforeCount + 1)
        env.verifyOriginal()
        val intent = requireNotNull(env.intent(save).read(ManualOriginal24RequestCodec.MAX_BYTES))
        assertArrayEquals(ManualOriginal24RequestCodec.encode(request), intent)

        env.installEditor()
        ActivityScenario.launch(PhotoRollActivity::class.java).use { scenario ->
            val description = requireNotNull(failed.gpuFailure).description
            await("recovered GPU_FAILED reason/count and real retry control", PREPARE_TIMEOUT_MS) {
                find { it.text?.toString() == description } != null && action("同じ設定で保存を再試行") != null
            }
            assertEquals("Opening failed save must not start an automatic retry", 0, env.serviceStarts.get())
            assertEquals(failed, save.state.value)
            assertEquals(1, env.owners.size)
            val recoveredPreview = env.owners.single()
            assertClosed(recoveredPreview)
            assertNull(recoveredPreview.session.presented.value)
            // engineFactory is invoked by openPhoto only. The recovered failed owner closes the
            // session before that call instead of running a parallel preview during retry.
            assertNull("GPU_FAILED must close preview before openPhoto", recoveredPreview.ledger.get())
            env.assertEditsBlocked(save)
            env.assertFailureCount(beforeCount + 1)

            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val barrier = env.queue.manualOriginalIo {
                entered.countDown()
                check(release.await(90, TimeUnit.SECONDS)) { "UI retry barrier expired" }
            }
            try {
                assertTrue(entered.await(10, TimeUnit.SECONDS))
                click("同じ設定で保存を再試行") // Real editor callback -> same handle -> actual FGS.
                await("explicit retry admitted to actual FGS") { ForegroundExports.gate.active()?.started == true }
                assertSame(save, requireNotNull(ForegroundExports.gate.active()).value.identity)
                env.assertServiceStartedAfterPreviewClosed(save)
                assertEquals(request, save.request)
                assertArrayEquals(intent, env.intent(save).read(ManualOriginal24RequestCodec.MAX_BYTES))
                env.assertEditsBlocked(save)
            } finally {
                release.countDown()
                barrier.get(30, TimeUnit.SECONDS)
            }
            await("explicit UI GPU retry publishes and releases FGS", SAVE_TIMEOUT_MS) {
                ForegroundExports.gate.active() == null
            }
            env.verifyPublication(save)
            assertEquals(request, save.request)
            assertEquals(failed.gpuFailure, save.state.value.gpuFailure)
            assertArrayEquals(intent, env.intent(save).read(ManualOriginal24RequestCodec.MAX_BYTES))
            env.assertFailureCount(beforeCount + 1)
            await("retained retry result shown without automatic preview") {
                action("保存したJPEGを開く（開く前に照合します）") != null && action("プレビューを再開") != null
            }
            assertEquals(1, env.owners.size)
            assertEquals(1, env.serviceStarts.get())
            scenario.moveToState(Lifecycle.State.CREATED)
        }
    }

    /** #469: Synthetic pseudo context loss injected on a real EGL context during an active 12MP FGS
     * export band (distinct from real OS/driver EGL_CONTEXT_LOST). Verifies conditional ownership
     * across preview/export/FGS, failure reason/count, unpublished state, no auto-retry, old GL
     * thread termination, workspace removal, original/request match, and real UI same-generation retry.
     */
    private fun full12MpActivePseudoContextLossRetry() = withFixture { env ->
        env.installEditor()
        val beforeCount = env.failureCount()
        check(beforeCount in 0 until Long.MAX_VALUE)
        ActivityScenario.launch(PhotoRollActivity::class.java).use { scenario ->
            await("real 12MP GPU preview", PREPARE_TIMEOUT_MS) {
                action("JPEGを保存") != null && env.owners.lastOrNull()?.session?.presented?.value == VALUES
            }
            assertEquals(1, env.owners.size)
            val preview = env.owners.single()
            assertTrue(requireNotNull(preview.ledger.get()).peakAllocatedBytes > 0)

            val injected = AtomicBoolean()
            val firstGlThread = AtomicReference<Thread>()
            val sourceBoundarySeen = AtomicBoolean()
            val failedEvent = AtomicReference<GpuExportBoundaryWitness.Event>()
            val failedWitness = GpuExportBoundaryWitness { event ->
                if (event.complete && event.stage == "B1" && event.origin == BAND_HEIGHT && event.rows == BAND_HEIGHT &&
                    injected.compareAndSet(false, true)) {
                    check(EGL14.eglGetCurrentContext() != EGL14.EGL_NO_CONTEXT)
                    firstGlThread.set(Thread.currentThread())
                    failedEvent.set(event)
                    val activeSave = requireNotNull(ForegroundExports.gate.active()?.value?.identity as?
                        AndroidManualOriginal24Saves.ManualOriginal24Handle)
                    val work = File(env.directory(activeSave), "original-work")
                    val snapshot = File(work, "source-snapshot.dng")
                    val raster = File(work, "source-linear.rgb16")
                    if (snapshot.isFile && snapshot.length() == env.source.fingerprint.bytes &&
                        raster.isFile && raster.length() == WIDTH.toLong() * HEIGHT * 6) {
                        DngContentVerifier.verify(env.source.fingerprint, { snapshot.inputStream() })
                        sourceBoundarySeen.set(true)
                    }
                    throw GpuContextLostException("Synthetic 12MP active-band pseudo context loss, not real driver loss")
                }
            }
            Original24GpuOutput.observeForDiagnostics(failedWitness).use {
                click("JPEGを保存")
                await("active 12MP save fails on synthetic pseudo context loss and releases FGS", SAVE_TIMEOUT_MS) {
                    env.serviceIdentity.get()?.state?.value?.phase == ManualOriginal24SavePhase.GPU_FAILED &&
                        ForegroundExports.gate.active() == null
                }
            }
            val save = requireNotNull(env.serviceIdentity.get()).also { env.handle = it }
            val request = save.request
            val failed = save.state.value
            assertTrue("Synthetic pseudo exception must run with an actual current EGL context", injected.get())
            assertTrue("Full 12MP snapshot/RGB16 workspace boundary must be reached", sourceBoundarySeen.get())
            val reachedBand = requireNotNull(failedEvent.get())
            assertTrue(reachedBand.balance.bytes > 0 && reachedBand.balance.textures > 0)
            assertFalse("Old export GL thread must terminate after pseudo context loss",
                requireNotNull(firstGlThread.get()).isAlive)
            failedWitness.assertReleased()
            env.assertServiceStartedAfterPreviewClosed(save, expectedStarts = 1)
            assertClosed(preview)
            assertEquals(ManualOriginal24SavePhase.GPU_FAILED, failed.phase)
            assertEquals(ManualOriginal24SaveReason.OPERATION_FAILED, failed.reason)
            assertEquals(GpuSaveFailure(GpuSaveFailureReason.CONTEXT_LOST, 1), failed.gpuFailure)
            assertNull(failed.uri)
            assertFalse(save.hasUnreleasedResources)
            assertFalse(File(env.directory(save), "original-work").exists())
            assertFalse(File(env.directory(save), "output.jpg").exists())
            assertNull(env.journal(save).read())
            env.assertFailureCount(beforeCount + 1)
            env.verifyOriginal()
            env.assertRequest(save)
            val intent = requireNotNull(env.intent(save).read(ManualOriginal24RequestCodec.MAX_BYTES))
            assertArrayEquals(ManualOriginal24RequestCodec.encode(request), intent)

            val description = requireNotNull(failed.gpuFailure).description
            await("UI displays GPU_FAILED reason/count and explicit retry control", PREPARE_TIMEOUT_MS) {
                find { it.text?.toString() == description } != null && action("同じ設定で保存を再試行") != null
            }
            assertEquals("Pseudo context loss must not start an automatic retry", 1, env.serviceStarts.get())
            assertNull(ForegroundExports.gate.active())
            assertEquals("Pseudo context loss must not implicitly reopen preview", 1, env.owners.size)
            assertClosed(preview)
            assertNull(action("プレビューを再開"))
            assertNull(action("保存したJPEGを開く（開く前に照合します）"))
            env.assertEditsBlocked(save)
            env.assertFailureCount(beforeCount + 1)

            val idleWitness = GpuExportBoundaryWitness()
            Original24GpuOutput.observeForDiagnostics(idleWitness).use {
                assertEquals(failed, save.advance(ALLOWED) { false }.get(30, TimeUnit.SECONDS))
            }
            assertTrue("Normal advance without explicit GPU retry must not restart GPU",
                idleWitness.events.isEmpty() && idleWitness.released.isEmpty())
            assertArrayEquals(intent, env.intent(save).read(ManualOriginal24RequestCodec.MAX_BYTES))
            assertNull(env.journal(save).read())

            val retryGlThread = AtomicReference<Thread>()
            val retryWitness = GpuExportBoundaryWitness { retryGlThread.compareAndSet(null, Thread.currentThread()) }
            Original24GpuOutput.observeForDiagnostics(retryWitness).use {
                val entered = CountDownLatch(1)
                val release = CountDownLatch(1)
                val barrier = env.queue.manualOriginalIo {
                    entered.countDown()
                    check(release.await(90, TimeUnit.SECONDS)) { "UI retry barrier expired" }
                }
                try {
                    assertTrue(entered.await(10, TimeUnit.SECONDS))
                    click("同じ設定で保存を再試行")
                    await("explicit UI retry admitted to second FGS") { ForegroundExports.gate.active()?.started == true }
                    assertSame(save, requireNotNull(ForegroundExports.gate.active()).value.identity)
                    env.assertServiceStartedAfterPreviewClosed(save, expectedStarts = 2)
                    assertEquals(request, save.request)
                    assertArrayEquals(intent, env.intent(save).read(ManualOriginal24RequestCodec.MAX_BYTES))
                    env.assertEditsBlocked(save)
                } finally {
                    release.countDown()
                    barrier.get(30, TimeUnit.SECONDS)
                }
                await("explicit UI 12MP GPU retry publishes and releases FGS", SAVE_TIMEOUT_MS) {
                    ForegroundExports.gate.active() == null
                }
            }
            retryWitness.assertReleased()
            assertNotSame("Explicit retry must run on a fresh export GL thread", firstGlThread.get(), retryGlThread.get())
            assertFalse("Retry export GL thread must terminate", requireNotNull(retryGlThread.get()).isAlive)
            assertEquals(expectedFinalBands12Mp(),
                retryWitness.events.filter { it.complete && it.stage == "FINAL" }.map { it.origin to it.rows })
            env.verifyPublication(save)
            assertEquals(request, save.request)
            assertEquals(failed.gpuFailure, save.state.value.gpuFailure)
            assertArrayEquals(intent, env.intent(save).read(ManualOriginal24RequestCodec.MAX_BYTES))
            env.assertFailureCount(beforeCount + 1)
            await("retained retry result shown without automatic preview") {
                action("保存したJPEGを開く（開く前に照合します）") != null && action("プレビューを再開") != null
            }
            assertEquals(1, env.owners.size)
            assertEquals(2, env.serviceStarts.get())
            click("プレビューを再開")
            await("only explicit resume reopens 12MP preview after retry publication", PREPARE_TIMEOUT_MS) {
                env.owners.size == 2 && env.owners.last().session.presented.value == VALUES
            }
            env.assertRequest(save)
            env.verifyOriginal()
            Log.i("GpuSaveLifecycleSafety", "case=active_12mp_pseudo_context_loss_retry " +
                "failureKind=synthetic_exception_on_real_egl realDriverLoss=false size=${WIDTH}x${HEIGHT} " +
                "reason=CONTEXT_LOST count=1 sameGeneration=true explicitUiRetry=published")
            scenario.moveToState(Lifecycle.State.CREATED)
        }
    }

    /** #469: Direct touchscreen/accessibility/key attempts on the real PhotoEditBar slider region and
     * edit controls during an active 4000x3000 GPU export band. Proves the exact drag gesture moves
     * the real slider before save, is rejected during active 12MP export, and leaks no edit into the
     * save request, persisted recipe, or published JPEG.
     */
    private fun full12MpSliderDuringSave() = withFixture { env ->
        env.installEditor()
        ActivityScenario.launch(PhotoRollActivity::class.java).use { scenario ->
            await("real 12MP GPU preview", PREPARE_TIMEOUT_MS) {
                action("JPEGを保存") != null && env.owners.lastOrNull()?.session?.presented?.value == VALUES
            }
            assertEquals(1, env.owners.size)
            val preview = env.owners.single()
            assertTrue(requireNotNull(preview.ledger.get()).peakAllocatedBytes > 0)

            click("強さ")
            var preSaveSlider: AccessibilityNodeInfo? = null
            await("real strength slider visible before save") {
                find { it.contentDescription?.toString() == "現像調整パネル" } != null &&
                    find { it.contentDescription?.toString() == "強さ" && it.isVisibleToUser && it.rangeInfo != null }
                        ?.takeIf { it.isEnabled }
                        .also { preSaveSlider = it } != null
            }
            val sliderNode = requireNotNull(preSaveSlider)
            val sliderBounds = Rect().also(sliderNode::getBoundsInScreen)
            assertTrue("Real slider must have positive screen bounds", sliderBounds.width() > 0 && sliderBounds.height() > 0)
            assertEquals("65", sliderNode.stateDescription?.toString())
            // While the real slider is open, save cannot start even on direct touch tap.
            assertNull(action("JPEGを保存"))
            val disabledSave = requireNotNull(control("調整を閉じると保存できます"))
            assertFalse(disabledSave.isEnabled)
            tapBounds(Rect().also(disabledSave::getBoundsInScreen))
            assertNull(ForegroundExports.gate.active())
            assertEquals(0, env.serviceStarts.get())
            // Positive control: prove the exact touchscreen horizontal drag helper drives the real slider.
            dragSliderHorizontally(sliderBounds, deltaDp = 72f)
            await("real touchscreen drag updates preview before save") {
                val presented = preview.session.presented.value
                presented != null && presented != VALUES && presented.strength > VALUES.strength
            }
            click("取消")
            await("cancel restores committed VALUES and re-enables save", PREPARE_TIMEOUT_MS) {
                find { it.contentDescription?.toString() == "現像調整パネル" } == null &&
                    action("JPEGを保存") != null && preview.session.presented.value == VALUES
            }

            val bandEntered = CountDownLatch(1)
            val bandRelease = CountDownLatch(1)
            val bandEvent = AtomicReference<GpuExportBoundaryWitness.Event>()
            val sourceBoundarySeen = AtomicBoolean()
            val exportWitness = GpuExportBoundaryWitness { event ->
                if (event.complete && event.stage == "B1" && event.origin == BAND_HEIGHT && event.rows == BAND_HEIGHT &&
                    bandEvent.compareAndSet(null, event)) {
                    val activeSave = requireNotNull(ForegroundExports.gate.active()?.value?.identity as?
                        AndroidManualOriginal24Saves.ManualOriginal24Handle)
                    val work = File(env.directory(activeSave), "original-work")
                    val snapshot = File(work, "source-snapshot.dng")
                    val raster = File(work, "source-linear.rgb16")
                    if (snapshot.isFile && snapshot.length() == env.source.fingerprint.bytes &&
                        raster.isFile && raster.length() == WIDTH.toLong() * HEIGHT * 6) {
                        DngContentVerifier.verify(env.source.fingerprint, { snapshot.inputStream() })
                        sourceBoundarySeen.set(true)
                    }
                    bandEntered.countDown()
                    check(bandRelease.await(180, TimeUnit.SECONDS)) { "12MP slider-during-save band barrier expired" }
                }
            }
            lateinit var save: AndroidManualOriginal24Saves.ManualOriginal24Handle
            lateinit var request: Original24Request
            lateinit var intent: ByteArray
            Original24GpuOutput.observeForDiagnostics(exportWitness).use {
                try {
                    click("JPEGを保存")
                    assertTrue("12MP export must reach active B1 second band", bandEntered.await(180, TimeUnit.SECONDS))
                    assertTrue("Full 12MP snapshot/RGB16 workspace must exist at active band", sourceBoundarySeen.get())
                    val reached = requireNotNull(bandEvent.get())
                    assertTrue(reached.balance.bytes > 0 && reached.balance.textures > 0)
                    val ticket = requireNotNull(ForegroundExports.gate.active())
                    assertTrue(ticket.started)
                    assertFalse(ticket.stopRequested)
                    save = (ticket.value.identity as AndroidManualOriginal24Saves.ManualOriginal24Handle)
                        .also { env.handle = it }
                    request = save.request
                    env.assertServiceStartedAfterPreviewClosed(save)
                    assertClosed(preview)
                    env.assertRequest(save)
                    assertNull(env.journal(save).read())
                    intent = requireNotNull(env.intent(save).read(ManualOriginal24RequestCodec.MAX_BYTES))
                    assertArrayEquals(ManualOriginal24RequestCodec.encode(request), intent)

                    // Direct physical & accessibility attempts on edit controls and the real slider bounds.
                    listOf("強さ", "色温度", "明るさ").forEach { label ->
                        val button = requireNotNull(control(label)) { "Missing edit control: $label" }
                        assertFalse("Edit control must be disabled during 12MP export: $label", button.isEnabled)
                        tapBounds(Rect().also(button::getBoundsInScreen))
                        button.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    }
                    dragSliderHorizontally(sliderBounds, deltaDp = 72f)
                    val stepInsetPx = (12f * env.app.resources.displayMetrics.density).toInt().coerceAtLeast(1)
                    tapPoint((sliderBounds.left + stepInsetPx).coerceAtMost(sliderBounds.centerX()).toFloat(),
                        sliderBounds.exactCenterY())
                    tapPoint((sliderBounds.right - stepInsetPx).coerceAtLeast(sliderBounds.centerX()).toFloat(),
                        sliderBounds.exactCenterY())
                    sliderNode.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id,
                        Bundle().apply { putFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, 0.95f) })
                    device.pressDPadRight()
                    device.pressDPadLeft()
                    instrumentation.waitForIdleSync()

                    assertNull(find { it.contentDescription?.toString() == "現像調整パネル" })
                    assertNull(find { it.rangeInfo != null })
                    assertSame(ticket, ForegroundExports.gate.active())
                    assertFalse(ticket.stopRequested)
                    assertEquals(1, env.owners.size)
                    assertEquals(request, save.request)
                    env.assertRequest(save)
                    assertArrayEquals(intent, env.intent(save).read(ManualOriginal24RequestCodec.MAX_BYTES))
                    assertNull(env.journal(save).read())
                } finally {
                    bandRelease.countDown()
                }
                await("12MP save publishes after blocked direct slider attempts", SAVE_TIMEOUT_MS) {
                    ForegroundExports.gate.active() == null
                }
            }
            exportWitness.assertReleased()
            assertEquals(expectedFinalBands12Mp(),
                exportWitness.events.filter { it.complete && it.stage == "FINAL" }.map { it.origin to it.rows })
            env.verifyPublication(save)
            assertEquals(request, save.request)
            assertArrayEquals(intent, env.intent(save).read(ManualOriginal24RequestCodec.MAX_BYTES))
            assertEquals(1, env.owners.size)
            assertEquals(1, env.serviceStarts.get())
            await("publication shown without implicit preview reopen") {
                action("保存したJPEGを開く（開く前に照合します）") != null && action("プレビューを再開") != null
            }
            click("プレビューを再開")
            await("explicit resume presents unchanged committed VALUES", PREPARE_TIMEOUT_MS) {
                env.owners.size == 2 && env.owners.last().session.presented.value == VALUES
            }
            click("強さ")
            await("reopened real slider retains committed VALUES without leaked edits") {
                find { it.contentDescription?.toString() == "強さ" && it.isVisibleToUser && it.rangeInfo != null }
                    ?.let { it.isEnabled && it.stateDescription?.toString() == "65" } == true
            }
            env.assertRequest(save)
            env.verifyOriginal()
            Log.i("GpuSaveLifecycleSafety", "case=12mp_direct_slider_during_save size=${WIDTH}x${HEIGHT} " +
                "requestUnchanged=true outputMatchesCommittedRecipe=true")
            scenario.moveToState(Lifecycle.State.CREATED)
        }
    }

    private inner class Environment(target: Context) {
        val owners = CopyOnWriteArrayList<Owner>()
        val serviceStarts = AtomicInteger()
        val closedAtServiceStart = AtomicReference<Boolean>()
        val serviceIdentity = AtomicReference<AndroidManualOriginal24Saves.ManualOriginal24Handle>()
        val app = object : ContextWrapper(target) {
            override fun getApplicationContext(): Context = this
            override fun startForegroundService(service: Intent): ComponentName? {
                assertEquals(ForegroundExportService::class.java.name, service.component?.className)
                val save = requireNotNull(ForegroundExports.gate.active()?.value?.identity as?
                    AndroidManualOriginal24Saves.ManualOriginal24Handle)
                check(save.matches(source)) { "Foreground service must belong to this synthetic source" }
                // Retain the exact owner before service startup or subsequent UI waits can fail.
                serviceIdentity.set(save)
                closedAtServiceStart.set(CompletableFuture.supplyAsync {
                    owners.isNotEmpty() && owners.all { it.session.renderer.awaitClosed(0) }
                }.get(5, TimeUnit.SECONDS))
                serviceStarts.incrementAndGet()
                return super.startForegroundService(service)
            }
        }
        val resolver = app.contentResolver
        val queue = AndroidManualDevelopQueue.get(app)
        private val publications = MutableStateFlow(GpuInputPublication())
        private val observer = PhotoRollResourceObserver(app, editorResourceDiagnostics(),
            onPublication = { observation -> publications.update { GpuInputPublication(it.sequence + 1, observation) } })
        private val renderer = ManualDevelopPhotoRollRenderer(app, observer::snapshot)
        private val repository = PhotoRollRepository(resolver, app.packageName)
        val sourceName = "synthetic_gpu_export_ui_safety_${UUID.randomUUID()}.dng"
        var sourceUri: Uri? = null
        lateinit var source: SharedOriginalReference
        var output: OwnedRow? = null
        var handle: AndroidManualOriginal24Saves.ManualOriginal24Handle? = null
        var camera: PhotoRollCameraOwners.Owner? = null

        fun createSource() {
            val uri = requireNotNull(resolver.insert(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
                ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, sourceName)
                    put(MediaStore.MediaColumns.MIME_TYPE, "image/x-adobe-dng")
                    put(MediaStore.MediaColumns.RELATIVE_PATH, "Pictures/Cinematic Camera Synthetic Tests/")
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                })).also { sourceUri = it }
            val bytes = requireNotNull(resolver.openOutputStream(uri, "w")).use { writeSyntheticTrialDng(it, WIDTH, HEIGHT, 1) }
            assertTrue(bytes in 1..64L * 1024 * 1024)
            assertEquals(1, resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null))
            source = SharedOriginalReference(uri.toString(), DngContentVerifier.identify(bytes,
                { requireNotNull(resolver.openInputStream(uri)) }), OriginalGrant.APP_OWNED)
            dev.cinematic.p0.jpegrender.original.seedVerifiedNoFaces(app, source,
                dev.cinematic.p0.jpegrender.original.Original24PreflightGeometry(WIDTH, HEIGHT, WIDTH, HEIGHT, 1, WIDTH, HEIGHT))
            AndroidPhotoEditRecipes(app).save(source, VALUES).get(30, TimeUnit.SECONDS)
        }

        private fun newSession(assets: AssetManager): GpuPhotoRollSession {
            val ledger = AtomicReference<GpuMemoryLedger>()
            val session = GpuPhotoRollSession(assets) { egl, memory ->
                check(ledger.compareAndSet(null, memory))
                DefaultStageClearGpu(egl, memory, createPresenter = windowTestPresenter(egl, memory))
            }
            owners += Owner(session, ledger)
            return session
        }

        fun installEditor() {
            fixture.content = {
                val host = requireNotNull(LocalActivity.current) as PhotoRollActivity
                val uiContext = remember(host) { object : ContextWrapper(host) {
                    override fun getApplicationContext(): Context = app
                    override fun getNoBackupFilesDir(): File = app.noBackupFilesDir
                    override fun getCacheDir(): File = app.cacheDir
                    override fun getSharedPreferences(name: String, mode: Int) = app.getSharedPreferences(name, mode)
                    override fun getContentResolver() = app.contentResolver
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
                        GpuPhotoRollEditor(repository, renderer, source.uri, false, "SYNTHETIC 12MP GPU SAFETY",
                            state.isAtLeast(Lifecycle.State.RESUMED), publications, host.previewTrimEpoch, {},
                            Modifier.fillMaxSize().safeDrawingPadding(), createSession = ::newSession)
                    }
                }
            }
        }

        fun returnToEditor() = app.startActivity(Intent(app, PhotoRollActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))

        fun assertServiceStartedAfterPreviewClosed(
            save: AndroidManualOriginal24Saves.ManualOriginal24Handle,
            expectedStarts: Int = 1,
        ) {
            assertEquals(expectedStarts, serviceStarts.get())
            assertEquals(true, closedAtServiceStart.get())
            assertSame(save, serviceIdentity.get())
        }

        fun assertRequest(save: AndroidManualOriginal24Saves.ManualOriginal24Handle) {
            assertEquals(source, save.request.source)
            assertTrue(save.matches(source))
            assertEquals(ManualOriginal24Render.recipe(VALUES.strength, PhotoAdjustmentPolicy.adjustments(VALUES)), save.request.recipe)
            assertEquals(WIDTH, save.geometry.rawWidth); assertEquals(HEIGHT, save.geometry.rawHeight)
            assertEquals(WIDTH, save.geometry.sourceWidth); assertEquals(HEIGHT, save.geometry.sourceHeight)
            assertEquals(WIDTH, save.geometry.outputWidth); assertEquals(HEIGHT, save.geometry.outputHeight)
            assertEquals(1, save.geometry.orientation)
            assertEquals(VALUES, CompletableFuture.supplyAsync { AndroidPhotoEditRecipes(app).read(source) }
                .get(30, TimeUnit.SECONDS))
        }

        fun assertEditsBlocked(save: AndroidManualOriginal24Saves.ManualOriginal24Handle) {
            listOf("強さ", "色温度", "明るさ").forEach { label ->
                val node = requireNotNull(control(label)) { "Missing edit control: $label" }
                assertFalse("Edit control must be disabled during export: $label", node.isEnabled)
                // Exercise the disabled accessibility action. Its boolean is framework-specific;
                // the contract is no panel/range and no changed committed recipe afterward.
                node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            }
            instrumentation.waitForIdleSync()
            assertNull(find { it.contentDescription?.toString() == "現像調整パネル" })
            assertNull(find { it.isVisibleToUser && it.isEnabled && it.rangeInfo != null })
            assertRequest(save)
        }

        fun directory(save: AndroidManualOriginal24Saves.ManualOriginal24Handle) =
            RenderedJpegFiles(File(app.noBackupFilesDir, "raw-captures"), save.request.captureId, save.request.generation).generationRoot()
        private fun storage(save: AndroidManualOriginal24Saves.ManualOriginal24Handle, kind: CaptureJournalFile) =
            AndroidAtomicJournalStorage(requireNotNull(directory(save).parentFile), save.request.generation.toString(), kind)
        fun intent(save: AndroidManualOriginal24Saves.ManualOriginal24Handle) = storage(save, CaptureJournalFile.MANUAL_REQUEST)
        fun journal(save: AndroidManualOriginal24Saves.ManualOriginal24Handle) =
            JpegPublicationJournal(save.request.captureId, save.request.generation, storage(save, CaptureJournalFile.JPEG_PUBLICATION))
        fun failureCount() = app.getSharedPreferences("gpu-export-failures", Context.MODE_PRIVATE).getLong("count", 0)
        fun assertFailureCount(expected: Long) {
            assertEquals(expected, failureCount())
            assertEquals(GpuSaveFailureReason.CONTEXT_LOST.code,
                app.getSharedPreferences("gpu-export-failures", Context.MODE_PRIVATE).getString("lastReason", null))
        }
        fun verifyOriginal() {
            if (::source.isInitialized) assertEquals(source.fingerprint, DngContentVerifier.verify(source.fingerprint,
                { requireNotNull(resolver.openInputStream(Uri.parse(source.uri))) }))
        }
        fun verifyPublication(save: AndroidManualOriginal24Saves.ManualOriginal24Handle) {
            assertEquals(ManualOriginal24SavePhase.PUBLISHED, save.state.value.phase)
            assertFalse(save.hasUnreleasedResources)
            assertRequest(save)
            val record = requireNotNull(journal(save).read())
            val jpeg = Uri.parse(requireNotNull(record.uri))
            output = OwnedRow(jpeg, record.target.displayName)
            assertEquals(JpegPublicationPhase.PUBLISHED, record.phase)
            assertEquals(save.state.value.uri, record.uri)
            val proof = record.render as ManualOriginal24Render
            assertEquals(source, proof.request.source)
            assertEquals(save.request.captureId, proof.request.captureId)
            assertEquals(save.request.generation, proof.request.generation)
            assertEquals(save.request.recipe, proof.request.recipe)
            assertEquals(VALUES.strength, proof.appliedStrength, 0.0)
            assertEquals(PhotoAdjustmentPolicy.adjustments(VALUES), proof.adjustments)
            assertNotEquals(sourceUri, jpeg)
            requireOwnedRow(app, requireNotNull(output))
            val inspection = AndroidJpegInspector().inspect({ requireNotNull(resolver.openInputStream(jpeg)) }, record.fingerprint.bytes) { false }
            assertEquals(record.fingerprint, inspection.fingerprint)
            assertEquals(proof.request.output, inspection.output)
            assertEquals(WIDTH, inspection.output.width); assertEquals(HEIGHT, inspection.output.height)
            assertEquals(1, inspection.output.orientation)
            assertEquals("sRGB", inspection.output.color)
            assertFalse(File(directory(save), "original-work").exists())
            verifyOriginal()
        }
        fun closeOwners() {
            val save = handle ?: serviceIdentity.get()
            ForegroundExports.gate.active()?.takeIf { it.value.identity === save }?.let { ForegroundExports.cancel(it.value) }
            save?.requestStop()
            owners.forEach { it.session.close() }
            owners.forEach(::assertClosed)
            GpuPhotoRollRetiredOwners.releaseBeforeOpen()
            renderer.discardTransientInputs()
            AndroidManualOriginal24Saves.discardPreview(app).get(60, TimeUnit.SECONDS)
            await("foreground export resources released") { ForegroundExports.gate.active() == null }
            assertFalse(save?.hasUnreleasedResources == true)
            observer.stop()
            verifyOriginal()
        }
    }

    private fun withFixture(run: (Environment) -> Unit) {
        val target = isolatedGpuSaveSafetyApp()
        val arguments = InstrumentationRegistry.getArguments()
        // Every test checks all opt-ins before touching preferences, media, or a GL context.
        check(BuildConfig.BUILD_TYPE == "debug")
        check(target.packageName == "dev.cinematic.p0")
        check(arguments.getString("isolated") == "true" && arguments.getString("gpuSaveSafety") == "true")
        check(Build.HARDWARE in setOf("ranchu", "goldfish") && Build.VERSION.SDK_INT >= 29)
        check(ForegroundExports.gate.active() == null)
        val keyguard = requireNotNull(target.getSystemService(KeyguardManager::class.java))
        check(device.isScreenOn && !keyguard.isKeyguardLocked && !keyguard.isKeyguardSecure) {
            "Use an already unlocked, non-secure emulator; this test never changes lock settings"
        }
        val env = Environment(target)
        var success = false
        var failure: Throwable? = null
        try {
            instrumentation.runOnMainSync {
                env.camera = AndroidPhotoRollCameraObservations.register { PhotoRollCameraSnapshot(false, false, false, false) }
            }
            env.createSource()
            run(env)
            success = true
        } catch (error: Throwable) {
            failure = error
            (env.handle ?: env.serviceIdentity.get())?.let { save ->
                appendSaveDiagnostics(error, env.app, save) { env.journal(save).read()?.phase }
            }
            throw error
        }
        finally {
            preserveSafetyCleanup(failure, {
                // Wake only the screen this test was allowed to turn off. Do not dismiss a secure
                // lock, alter permissions, or erase any evidence on failure/uncertain closure.
                if (!device.isScreenOn) device.wakeUp()
                env.closeOwners()
                if (success) {
                    val rows = listOf(requireNotNull(env.output), OwnedRow(requireNotNull(env.sourceUri), env.sourceName))
                    assertEquals(rows.size, rows.map { it.uri }.toSet().size)
                    rows.forEach { requireOwnedRow(env.app, it) }
                    rows.forEach { row ->
                        requireOwnedRow(env.app, row)
                        check(env.resolver.delete(row.uri,
                            "${MediaStore.MediaColumns.OWNER_PACKAGE_NAME}=? AND ${MediaStore.MediaColumns.DISPLAY_NAME}=? AND ${MediaStore.MediaColumns.IS_PENDING}=0",
                            arrayOf(env.app.packageName, row.name)) == 1)
                    }
                }
            }, {
                instrumentation.runOnMainSync { env.camera?.close() }
            })
        }
    }

    private data class Owner(val session: GpuPhotoRollSession, val ledger: AtomicReference<GpuMemoryLedger>)
    private data class OwnedRow(val uri: Uri, val name: String)
    private fun assertClosed(owner: Owner) {
        assertTrue("Preview GL thread/input/callback closure", owner.session.renderer.awaitClosed(10_000))
        owner.ledger.get()?.let { assertEquals(0L, it.allocatedBytes); assertEquals(0, it.textureCount) }
    }
    private fun requireOwnedRow(app: Context, row: OwnedRow) {
        require(row.uri.scheme == "content" && row.uri.authority == "media" && ContentUris.parseId(row.uri) > 0)
        requireNotNull(app.contentResolver.query(row.uri, arrayOf(MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.OWNER_PACKAGE_NAME, MediaStore.MediaColumns.IS_PENDING),
            null, null, null)).use { cursor ->
            check(cursor.count == 1 && cursor.moveToFirst() && cursor.getLong(0) == ContentUris.parseId(row.uri) &&
                cursor.getString(1) == row.name && cursor.getString(2) == app.packageName && !cursor.isNull(3) && cursor.getInt(3) == 0)
        }
    }
    private fun find(matches: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        fun visit(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
            if (node == null || !node.refresh()) return null
            if (matches(node)) return node
            for (index in 0 until node.childCount) visit(node.getChild(index))?.let { return it }
            return null
        }
        instrumentation.uiAutomation.clearCache()
        return visit(fixture.fixtureRoot())
    }
    private fun control(label: String): AccessibilityNodeInfo? {
        var node = find { it.text?.toString() == label || it.contentDescription?.toString() == label }
        while (node != null && !node.isClickable && node.isEnabled) node = node.parent
        return node?.takeIf { it.refresh() && it.isVisibleToUser }
    }
    private fun action(label: String) = control(label)?.takeIf { it.isClickable && it.isEnabled }
    private fun click(label: String) {
        var node: AccessibilityNodeInfo? = null
        await("enabled $label") { action(label).also { node = it } != null }
        assertTrue(requireNotNull(node).performAction(AccessibilityNodeInfo.ACTION_CLICK))
        instrumentation.waitForIdleSync()
    }
    private fun tapBounds(bounds: Rect) {
        assertTrue("Target touch bounds must be positive", bounds.width() > 0 && bounds.height() > 0)
        tapPoint(bounds.exactCenterX(), bounds.exactCenterY())
    }
    private fun tapPoint(x: Float, y: Float) {
        val down = SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0)
                .apply { source = InputDevice.SOURCE_TOUCHSCREEN }
            try { check(fixture.automation.injectInputEvent(event, true)) } finally { event.recycle() }
            SystemClock.sleep(16)
        }
        instrumentation.waitForIdleSync()
    }
    private fun dragSliderHorizontally(bounds: Rect, deltaDp: Float) {
        val density = instrumentation.targetContext.resources.displayMetrics.density
        val startX = bounds.exactCenterX()
        val endX = (startX - deltaDp * density).coerceAtLeast(bounds.left + 4f)
        val y = bounds.exactCenterY()
        val down = SystemClock.uptimeMillis()
        fun send(action: Int, x: Float) {
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0)
                .apply { source = InputDevice.SOURCE_TOUCHSCREEN }
            try { check(fixture.automation.injectInputEvent(event, true)) } finally { event.recycle() }
            SystemClock.sleep(16)
        }
        send(MotionEvent.ACTION_DOWN, startX)
        val steps = 6
        for (step in 1..steps) {
            send(MotionEvent.ACTION_MOVE, startX + (endX - startX) * step / steps)
        }
        send(MotionEvent.ACTION_UP, endX)
        instrumentation.waitForIdleSync()
    }
    private fun expectedFinalBands12Mp() =
        (0 until HEIGHT step BAND_HEIGHT).map { origin -> origin to minOf(BAND_HEIGHT, HEIGHT - origin) }
    private fun await(label: String, timeoutMs: Long = 60_000, condition: () -> Boolean) {
        // elapsedRealtime includes screen-off/deep sleep. Bounds are not performance gates.
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        do {
            instrumentation.waitForIdleSync()
            if (condition()) return
            Thread.sleep(50)
        } while (SystemClock.elapsedRealtime() < deadline)
        fixture.failure(label)
        error("GPU export safety did not reach: $label")
    }
    companion object {
        private const val WIDTH = 4000
        private const val HEIGHT = 3000
        private const val BAND_HEIGHT = 256
        private const val PREPARE_TIMEOUT_MS = 120_000L
        private const val SAVE_TIMEOUT_MS = 600_000L
        private val VALUES = PhotoEditValues(.65, 20.0, .3)
        private val ALLOWED = ManualDevelopConditions(true, false, false, false, true, true, true, true,
            previewMemoryAvailable = true)
    }

    private fun compactRot6HomeReturn() {
        check(BuildConfig.BUILD_TYPE == "debug")
        check(instrumentation.targetContext.packageName == "dev.cinematic.p0")
        check(InstrumentationRegistry.getArguments().getString("isolated") == "true")
        check(InstrumentationRegistry.getArguments().getString("gpuSaveSafety") == "true")
        check(Build.HARDWARE in setOf("ranchu", "goldfish") && Build.VERSION.SDK_INT >= 29)
        check(ForegroundExports.gate.active() == null)
        val target = isolatedGpuSaveSafetyApp()
        val owners = CopyOnWriteArrayList<Owner>()
        val serviceStarts = AtomicInteger()
        val closedAtServiceStart = AtomicReference<Boolean>()
        // Observe the real start boundary. The wrapper delegates to Android's actual service;
        // awaitClosed(0) runs off-main and never waits for a still-live preview to finish.
        val app = object : ContextWrapper(target) {
            override fun getApplicationContext(): Context = this
            override fun startForegroundService(service: Intent): ComponentName? {
                assertEquals(ForegroundExportService::class.java.name, service.component?.className)
                closedAtServiceStart.set(CompletableFuture.supplyAsync {
                    owners.isNotEmpty() && owners.all { it.session.renderer.awaitClosed(0) }
                }.get(5, TimeUnit.SECONDS))
                serviceStarts.incrementAndGet()
                return super.startForegroundService(service)
            }
        }
        val publications = MutableStateFlow(GpuInputPublication())
        val observer = PhotoRollResourceObserver(app, editorResourceDiagnostics(),
            onPublication = { observation -> publications.update { GpuInputPublication(it.sequence + 1, observation) } })
        val renderer = ManualDevelopPhotoRollRenderer(app, observer::snapshot)
        val repository = PhotoRollRepository(app.contentResolver, app.packageName)
        val queue = AndroidManualDevelopQueue.get(app)
        val resolver = app.contentResolver
        val sourceName = "synthetic_gpu_save_lifecycle_${UUID.randomUUID()}.dng"
        val values = PhotoEditValues(.65, 20.0, .3)
        var sourceUri: Uri? = null
        var source: SharedOriginalReference? = null
        var outputUri: Uri? = null
        var outputName: String? = null
        var handle: AndroidManualOriginal24Saves.ManualOriginal24Handle? = null
        var camera: PhotoRollCameraOwners.Owner? = null
        var success = false
        var failure: Throwable? = null
        fun newSession(assets: AssetManager): GpuPhotoRollSession {
            val ledger = AtomicReference<GpuMemoryLedger>()
            val session = GpuPhotoRollSession(assets) { egl, memory ->
                check(ledger.compareAndSet(null, memory))
                DefaultStageClearGpu(egl, memory, createPresenter = windowTestPresenter(egl, memory))
            }
            owners += Owner(session, ledger)
            return session
        }
        try {
            instrumentation.runOnMainSync {
                camera = AndroidPhotoRollCameraObservations.register { PhotoRollCameraSnapshot(false, false, false, false) }
            }
            val uri = requireNotNull(resolver.insert(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
                ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, sourceName)
                    put(MediaStore.MediaColumns.MIME_TYPE, "image/x-adobe-dng")
                    put(MediaStore.MediaColumns.RELATIVE_PATH, "Pictures/Cinematic Camera Synthetic Tests/")
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                })).also { sourceUri = it }
            val bytes = syntheticTrialDng(64, 48, 6)
            requireNotNull(resolver.openOutputStream(uri, "w")).use { it.write(bytes) }
            assertEquals(1, resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null))
            val original = SharedOriginalReference(uri.toString(), DngContentVerifier.identify(bytes.size.toLong(),
                { requireNotNull(resolver.openInputStream(uri)) }), OriginalGrant.APP_OWNED).also { source = it }
            seedVerifiedNoFaces(app, original, Original24PreflightGeometry(64, 48, 64, 48, 6, 48, 64))
            AndroidPhotoEditRecipes(app).save(original, values).get(30, TimeUnit.SECONDS)
            fixture.content = {
                val host = requireNotNull(LocalActivity.current) as PhotoRollActivity
                val uiContext = remember(host) { object : ContextWrapper(host) {
                    override fun getApplicationContext(): Context = app
                    override fun getNoBackupFilesDir(): File = app.noBackupFilesDir
                    override fun getCacheDir(): File = app.cacheDir
                    override fun getSharedPreferences(name: String, mode: Int) = app.getSharedPreferences(name, mode)
                    override fun getContentResolver() = app.contentResolver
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
                        GpuPhotoRollEditor(repository, renderer, uri.toString(), false, "SYNTHETIC GPU SAVE",
                            state.isAtLeast(Lifecycle.State.RESUMED), publications, host.previewTrimEpoch, {},
                            Modifier.fillMaxSize().safeDrawingPadding(), createSession = ::newSession)
                    }
                }
            }
            ActivityScenario.launch(PhotoRollActivity::class.java).use { scenario ->
                compactAwait("real GPU presentation") { compactAction("JPEGを保存") != null && owners.lastOrNull()?.session?.presented?.value == values }
                assertEquals(1, owners.size)
                val preview = owners.single()
                assertTrue(preview.ledger.get().peakAllocatedBytes > 0)
                val entered = CountDownLatch(1)
                val release = CountDownLatch(1)
                val barrier = queue.manualOriginalIo { entered.countDown(); check(release.await(120, TimeUnit.SECONDS)) }
                try {
                    assertTrue(entered.await(10, TimeUnit.SECONDS))
                    compactClick("JPEGを保存") // The product callback, with no substituted save owner/work.
                    compactAwait("real foreground service admission") { ForegroundExports.gate.active()?.started == true }
                    assertEquals(1, serviceStarts.get())
                    assertEquals(true, closedAtServiceStart.get())
                    assertClosed(preview)
                    val ticket = requireNotNull(ForegroundExports.gate.active())
                    val save = ticket.value.identity as AndroidManualOriginal24Saves.ManualOriginal24Handle
                    handle = save
                    assertEquals(original, save.request.source)
                    assertEquals(ManualOriginal24Render.recipe(values.strength, PhotoAdjustmentPolicy.adjustments(values)), save.request.recipe)
                    assertNull(journal(app, save).read())
                    assertTrue(UiDevice.getInstance(instrumentation).pressHome())
                    compactAwait("Home stops editor") { scenario.state == Lifecycle.State.CREATED }
                    assertFalse(ticket.stopRequested)
                    assertSame(ticket, ForegroundExports.gate.active())
                    app.startActivity(Intent(app, PhotoRollActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
                    compactAwait("return retains active save") { scenario.state == Lifecycle.State.RESUMED && compactAction("保存を取り消す") != null }
                    assertSame(ticket, ForegroundExports.gate.active())
                    assertFalse(ticket.stopRequested)
                    assertEquals("Home/return cannot recreate a preview during save", 1, owners.size)
                    assertNull("Preview resume must stay disabled during save", compactAction("プレビューを再開"))
                    // Finish the actual GPU export while the Activity is stopped again.
                    assertTrue(UiDevice.getInstance(instrumentation).pressHome())
                    compactAwait("second Home stops editor") { scenario.state == Lifecycle.State.CREATED }
                } finally { release.countDown(); barrier.get(30, TimeUnit.SECONDS) }
                compactAwait("published save releases foreground service") { ForegroundExports.gate.active() == null }
                val save = requireNotNull(handle)
                assertEquals(ManualOriginal24SavePhase.PUBLISHED, save.state.value.phase)
                assertFalse(save.hasUnreleasedResources)
                val record = requireNotNull(journal(app, save).read())
                assertEquals(JpegPublicationPhase.PUBLISHED, record.phase)
                assertEquals(save.state.value.uri, record.uri)
                val proof = record.render as ManualOriginal24Render
                assertEquals(original, proof.request.source)
                assertEquals(save.request.recipe, proof.request.recipe)
                assertEquals(values.strength, proof.appliedStrength, 0.0)
                assertEquals(PhotoAdjustmentPolicy.adjustments(values), proof.adjustments)
                val jpeg = Uri.parse(requireNotNull(record.uri)).also { outputUri = it }
                outputName = record.target.displayName
                assertNotEquals(uri, jpeg)
                val inspection = AndroidJpegInspector().inspect({ requireNotNull(resolver.openInputStream(jpeg)) }, record.fingerprint.bytes) { false }
                assertEquals(record.fingerprint, inspection.fingerprint)
                assertEquals(proof.request.output, inspection.output)
                assertEquals(48, inspection.output.width); assertEquals(64, inspection.output.height)
                assertFalse(File(RenderedJpegFiles(File(app.noBackupFilesDir, "raw-captures"), save.request.captureId,
                    save.request.generation).generationRoot(), "original-work").exists())
                app.startActivity(Intent(app, PhotoRollActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
                compactAwait("return shows confirmed retained save") { compactAction("保存したJPEGを開く（開く前に照合します）") != null && compactAction("プレビューを再開") != null }
                assertEquals("Publication/return cannot automatically restart preview", 1, owners.size)
                compactClick("プレビューを再開")
                compactAwait("explicit resume presents the same recipe") { owners.size == 2 && owners.last().session.presented.value == values &&
                    compactAction("保存したJPEGを開く（開く前に照合します）") != null }
                val same = save.advance(observer.snapshot().developConditions(true)) { false }.get(30, TimeUnit.SECONDS)
                assertEquals(ManualOriginal24SavePhase.PUBLISHED, same.phase)
                assertEquals(record.uri, same.uri)
                assertEquals(record, journal(app, save).read())
                assertEquals(1, serviceStarts.get())
                DngContentVerifier.verify(original.fingerprint, { requireNotNull(resolver.openInputStream(uri)) })
                scenario.moveToState(Lifecycle.State.CREATED)
            }
            success = true
        } catch (error: Throwable) {
            failure = error
            handle?.let { save -> appendSaveDiagnostics(error, app, save) { journal(app, save).read()?.phase } }
            throw error
        }
        finally {
            preserveSafetyCleanup(failure, {
                observer.stop()
                ForegroundExports.gate.active()?.let { ticket ->
                    requireOwnedSafetyIdentity(ticket.value.identity, handle)
                    ForegroundExports.cancel(ticket.value)
                }
                handle?.requestStop()
                owners.forEach { it.session.close() }
                owners.forEach(::assertClosed)
                GpuPhotoRollRetiredOwners.releaseBeforeOpen()
                renderer.discardTransientInputs()
                AndroidManualOriginal24Saves.discardPreview(app).get(60, TimeUnit.SECONDS)
                compactAwait("all foreground export resources released") { ForegroundExports.gate.active() == null }
                assertFalse(handle?.hasUnreleasedResources == true)
                source?.let { original -> DngContentVerifier.verify(original.fingerprint,
                    { requireNotNull(resolver.openInputStream(Uri.parse(original.uri))) }) }
                // Failure/uncertainty retains every synthetic row and private journal as evidence.
                if (success) {
                    val input = requireNotNull(sourceUri); val output = requireNotNull(outputUri)
                    val name = requireNotNull(outputName)
                    requireOwnedRow(app, OwnedRow(input, sourceName)); requireOwnedRow(app, OwnedRow(output, name))
                    deleteOwnedRow(app, output, name); deleteOwnedRow(app, input, sourceName)
                }
            }, {
                instrumentation.runOnMainSync { camera?.close() }
            })
        }
    }

    private fun appendSaveDiagnostics(
        error: Throwable,
        app: Context,
        save: AndroidManualOriginal24Saves.ManualOriginal24Handle,
        readJournalPhase: () -> JpegPublicationPhase?,
    ) {
        val state = save.state.value
        val journalPhase = runCatching { readJournalPhase().toString() }
            .getOrElse { "unavailable (${it.javaClass.simpleName})" }
        val recordedGpuFailure = runCatching {
            val prefs = app.getSharedPreferences("gpu-export-failures", Context.MODE_PRIVATE)
            "lastReason=${prefs.getString("lastReason", null)}, count=${prefs.getLong("count", 0)}"
        }.getOrElse { "unavailable (${it.javaClass.simpleName})" }
        val message = "save.state=$state, journal.phase=$journalPhase, " +
            "failureSnapshot=(reason=${state.reason}, gpuFailure=${state.gpuFailure}), " +
            "persistedGpuFailures=($recordedGpuFailure)"
        error.addSuppressed(AssertionError(message))
        Log.e("GpuSaveLifecycleSafety", message)
    }

    private fun editorResourceDiagnostics(): (ManualDevelopConditions) -> Unit {
        val previous = AtomicReference<Set<ManualDevelopBlocker>>()
        return { conditions ->
            DevelopExecution.updateConditions(conditions)
            // The service owns a separate, private observer.
            val blockers = ManualDevelopPolicy.blockers(conditions)
            val before = previous.getAndSet(blockers)
            if (before != blockers) {
                Log.i("GpuSaveLifecycleSafety", "editorResourceBlockers: $before -> $blockers")
            }
        }
    }

    private fun journal(app: Context, save: AndroidManualOriginal24Saves.ManualOriginal24Handle) =
        JpegPublicationJournal(save.request.captureId, save.request.generation,
            AndroidAtomicJournalStorage(File(app.noBackupFilesDir, "raw-captures/${save.request.captureId}/renders"),
                save.request.generation.toString(), CaptureJournalFile.JPEG_PUBLICATION))
    private fun deleteOwnedRow(app: Context, uri: Uri, name: String) {
        requireOwnedRow(app, OwnedRow(uri, name))
        check(app.contentResolver.delete(uri,
            "${MediaStore.MediaColumns.OWNER_PACKAGE_NAME}=? AND ${MediaStore.MediaColumns.DISPLAY_NAME}=? AND ${MediaStore.MediaColumns.IS_PENDING}=0",
            arrayOf(app.packageName, name)) == 1)
    }
    private fun compactAction(label: String): AccessibilityNodeInfo? {
        fun find(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
            if (node == null || !node.refresh()) return null
            if (node.text?.toString() == label || node.contentDescription?.toString() == label) return node
            for (i in 0 until node.childCount) find(node.getChild(i))?.let { return it }
            return null
        }
        instrumentation.uiAutomation.clearCache()
        var node = find(fixture.fixtureRoot())
        while (node != null && !node.isClickable) node = node.parent
        return node?.takeIf { it.refresh() && it.isEnabled && it.isVisibleToUser }
    }
    private fun compactClick(label: String) {
        var node: AccessibilityNodeInfo? = null
        compactAwait("enabled $label") { compactAction(label).also { node = it } != null }
        assertTrue(requireNotNull(node).performAction(AccessibilityNodeInfo.ACTION_CLICK))
        instrumentation.waitForIdleSync()
    }
    private fun compactAwait(label: String, condition: () -> Boolean) {
        val end = SystemClock.uptimeMillis() + 60_000
        do {
            instrumentation.waitForIdleSync()
            if (condition()) return
            SystemClock.sleep(50)
        } while (SystemClock.uptimeMillis() < end)
        fixture.failure(label)
        error("GPU save lifecycle did not reach: $label")
    }
}
