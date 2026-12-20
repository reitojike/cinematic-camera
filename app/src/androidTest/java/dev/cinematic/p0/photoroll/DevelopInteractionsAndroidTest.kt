package dev.cinematic.p0.photoroll

import android.graphics.Rect
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionOnScreen
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToInt
import java.io.File
import android.os.Build
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.SurfaceView
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import dev.cinematic.p0.*
import dev.cinematic.p0.photoedit.PhotoAdjustmentPolicy
import dev.cinematic.p0.photoedit.PhotoEditParameter
import dev.cinematic.p0.photoedit.PhotoEditValues
import dev.cinematic.p0.rawcapture.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/**
 * Additional PR-D regression tests. Synthetic model + real product layout + empty GPU Surface.
 * No RAW/photo input, save owner, real save/import, or physical device. Presented values below
 * are explicitly fixture-controlled inputs: this checks UI propagation, NOT GPU frame correctness.
 * Requires isolated emulator ownership; this class injects touch and scroll events.
 */
class DevelopInteractionsAndroidTest {
    @get:Rule val fixture = SyntheticFixtureRule()
    private val ZOOM_2X = "プレビュー ×2.0 · 原寸ではありません"
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val source = SharedOriginalReference("content://fixture/pr-d-interactions",
        OriginalFingerprint(100, "b".repeat(64)), OriginalGrant.USER_SELECTED)

    private class Model(val shown: DevelopStrengthEditor) {
        var editor by mutableStateOf(shown)
        var presented by mutableStateOf<PhotoEditValues?>(shown.requestedValues)
        var compact by mutableStateOf(false)
        var largeText by mutableStateOf(false)
        val viewport = AtomicReference<Rect>()
        var failure by mutableStateOf(false)
        var cancelled by mutableStateOf(false)
        var banner by mutableStateOf(false)
        var toast by mutableStateOf(false)
        var savedToast by mutableStateOf(false)
        /** Null keeps magnification off (no known image), as in the earlier fixtures. */
        var imageSize by mutableStateOf<androidx.compose.ui.unit.IntSize?>(null)
    }

    private fun withScreen(renderSynthetic: Boolean = false, block: (ActivityScenario<PhotoRollActivity>, Model) -> Unit) {
        check(InstrumentationRegistry.getArguments().getString("isolated") == "true")
        check(Build.HARDWARE in setOf("ranchu", "goldfish"))
        val bound = requireNotNull(DevelopStrengthEditor.empty(PhotoAdjustmentPolicy.defaults).bind(source))
        val model = Model(bound.shown(bound.ticket, bound.requestedValues))
        val gpu = GpuPhotoRollSession(instrumentation.targetContext.assets)
        fixture.content = {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, if (model.largeText) 1.8f else if (model.compact) 1.3f else 1f)) {
                CaptureTheme {
                    Box(if (model.compact) Modifier.fillMaxWidth().height(500.dp) else Modifier.fillMaxSize()) {
                        val state = DevelopMessageState(
                            phase = if (model.failure) PhotoRollPhase.BLOCKED else PhotoRollPhase.DISPLAYED,
                            savePhase = if (model.cancelled) PhotoRollSavePhase.CANCELLED else PhotoRollSavePhase.READY,
                            sourceInvalid = model.failure, exportPaused = model.cancelled,
                            message = "原本の読み取り権限がありません。Filesから選び直してください。",
                            canLeave = true, canResumePreview = model.cancelled)
                        val messages = developMessages(state, if (model.banner) listOf(UiMessage(
                            MessageSlot.BANNER, CaptureChromeTone.WARNING,
                            "別の写真のJPEGを保存中です。アプリを離れても続きます。", "fixture.other_save",
                            primary = MessageControl(MessageAction.CANCEL_SAVE, "保存を取り消す"), inProgress = true)) else if (model.toast) listOf(if (model.savedToast) UiMessage(MessageSlot.TOAST, CaptureChromeTone.ACCEPTED, "JPEGを保存しました。", "save.published")
                            else developOperationNotice("調整設定をこの端末に保持しました。JPEGの保存とは別です。", CaptureChromeTone.ACCEPTED)) else emptyList())
                        PhotoRollDevelopView("SYNTHETIC.dng", PhotoRollPreviewMode.MANUAL_DEVELOP,
                            model.editor, { model.editor }, state.phase,
                            true, state.savePhase, false, false, true,
                            {}, { model.editor = model.editor.begin(.01, true) }, {}, { _, _, _ -> }, {}, {}, {},
                            { token -> model.editor = model.editor.close(token); model.toast = true },
                            modifier = Modifier.fillMaxSize().safeDrawingPadding(),
                            viewportModifier = Modifier.onGloballyPositioned { coordinates ->
                                val point = coordinates.positionOnScreen()
                                model.viewport.set(Rect(point.x.roundToInt(), point.y.roundToInt(),
                                    point.x.roundToInt() + coordinates.size.width, point.y.roundToInt() + coordinates.size.height))
                            },
                            gpuSession = gpu.takeUnless { model.failure || model.cancelled },
                            gpuReady = !model.failure && !model.cancelled,
                            gpuPresentedValues = model.presented,
                            productMessages = messages, productSave = developSavePresentation(state),
                            previewImageSize = model.imageSize, info = {})
                    }
                }
            }
        }
        try {
            ActivityScenario.launch(PhotoRollActivity::class.java).use { scenario ->
                if (renderSynthetic) {
                    val width = 240; val height = 360
                    val rgb = FloatArray(width * height * 3) { i ->
                        val pixel = i / 3; val x = pixel % width; val y = pixel / width
                        if (x < 6 || x >= width - 6 || y < 6 || y >= height - 6) .9f
                        else when (i % 3) {
                            0 -> .05f + .6f * x / width
                            1 -> .05f + .6f * y / height
                            else -> if ((x / 24 + y / 24) % 2 == 0) .25f else .5f
                        }
                    }
                    gpu.submit(model.shown.requestedValues)
                    gpu.renderer.openPhoto(dev.cinematic.p0.raw.LinearSrgbImage(width, height, rgb))
                    val deadline = SystemClock.uptimeMillis() + 15_000
                    while (gpu.presented.value != model.shown.requestedValues && SystemClock.uptimeMillis() < deadline) {
                        gpu.failure.value?.let { throw AssertionError("Synthetic GPU failed", it) }
                        SystemClock.sleep(30)
                    }
                    assertEquals("Synthetic frame must be presented", model.shown.requestedValues, gpu.presented.value)
                }
                block(scenario, model)
            }
        } finally {
            fixture.content = null
            gpu.close()
            assertTrue("Empty fixture GPU owner must close", gpu.renderer.awaitClosed(5_000))
            GpuPhotoRollRetiredOwners.releaseBeforeOpen()
        }
    }

    @Test fun shortScreenScrollReachesFooterAndNavigationWithPositiveSurface() = withScreen { scenario, model ->
        scenario.onActivity {
            model.compact = true
            model.editor = model.shown.begin(.01, true)
            model.banner = true
        }
        visible("現像結果")
        assertSurfacePositive(scenario)
        val expectedFooter = developSavePresentation(DevelopMessageState(PhotoRollPhase.DISPLAYED,
            PhotoRollSavePhase.READY)).description
        scrollUntilVisible(expectedFooter, forward = true)
        assertTrue("footer must have nonempty visible bounds", rect(visible(expectedFooter)).height() > 0)
        captureEvidence("compact-editing-scrolled-footer")
        scrollUntilVisible("一覧へ戻る", forward = false)
        visible("一覧へ戻る") // Reachable without invoking navigation.
        for (failure in listOf(true, false)) {
            scenario.onActivity {
                model.editor = model.shown
                model.banner = false
                model.failure = failure
                model.cancelled = !failure
            }
            // State changes reuse the scroll container; reset its previous offset before seeking
            // actions which may now live above the old card (e.g. cancellation banner).
            repeat(8) {
                instrumentation.waitForIdleSync()
                rootNodes().filter { it.isScrollable }.maxByOrNull { rect(it).height() }
                    ?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)
                SystemClock.sleep(100)
            }
            val action = if (failure) "一覧に戻る" else "プレビューを再開"
            scrollUntilVisible(action, forward = true)
            visible(action)
            captureEvidence(if (failure) "compact-source-failure-action" else "compact-cancelled-resume-action")
            val savePhase = if (failure) PhotoRollSavePhase.READY else PhotoRollSavePhase.CANCELLED
            val footer = developSavePresentation(DevelopMessageState(
                if (failure) PhotoRollPhase.BLOCKED else PhotoRollPhase.DISPLAYED, savePhase)).description
            scrollUntilVisible(footer, forward = true)
            visible(footer)
            scrollUntilVisible("一覧へ戻る", forward = false)
        }
    }

    @Test fun parameterAndComparisonKeepExactImageBoundsAndCloseRestoresThem() = withScreen { scenario, model ->
        visible("現像結果")
        val closed = rect(visible("現像結果（表示用）"))
        val surfaceClosed = surfaceBounds(scenario)
        clickLabel("強さ")
        visible("現像調整パネル")
        val image = rect(visible("現像結果（表示用）"))
        val surface = surfaceBounds(scenario)
        assertEquals("Image bounds stay fixed while panel is open", closed, image)
        assertEquals("Native Surface stays at the closed size while panel is open", surfaceClosed, surface)
        val panel = rect(visible("現像調整パネル"))
        for (label in listOf("色温度", "明るさ", "強さ")) {
            clickLabel(label)
            assertEquals("image bounds after parameter $label", image, rect(visible("現像結果（表示用）")))
            assertEquals("real SurfaceView bounds after parameter $label", surface, surfaceBounds(scenario))
            assertEquals("panel bounds after parameter $label", panel, rect(visible("現像調整パネル")))
        }
        performComparisonAction("RAWの基準表示に切り替える")
        visible("基準表示（撮影時WB・調整なし）")
        assertEquals(image, rect(visible("現像結果（表示用）")))
        assertEquals(surface, surfaceBounds(scenario))
        performComparisonAction("現像結果へ戻す")
        longPressAndRelease("現像結果") {
            assertEquals(image, rect(visible("現像結果（表示用）")))
            assertEquals(surface, surfaceBounds(scenario))
        }
        assertEquals(image, rect(visible("現像結果（表示用）")))
        assertEquals(surface, surfaceBounds(scenario))
        // Fixture simulates the existing successful close, not metadata persistence itself.
        scenario.onActivity { model.editor = model.editor.close(requireNotNull(model.editor.session).inputToken); model.toast = true }
        visible("調整設定をこの端末に保持しました。JPEGの保存とは別です。")
        assertEquals("close plus completion notice restores image immediately", closed, rect(visible("現像結果（表示用）")))
        assertEquals(surfaceClosed, surfaceBounds(scenario))
        scenario.onActivity { model.toast = false }
        assertEquals(closed, rect(visible("現像結果（表示用）")))
        captureEvidence("geometry-after-close")
    }

    /** No face overlay or coordinate-based tap exists in this product path. The real hit-test
     * region remains the visible image; the larger native Surface is a presentation detail.
     * Empty GPU fixture proves geometry only, not black-frame absence or image sampling. */
    @Test fun fixedNativeSurfaceSurvivesThreePanelCyclesWithVisibleTouchRegion() = withScreen { scenario, model ->
        visible("現像結果")
        val closedOverlay = rect(visible("現像結果（表示用）"))
        val native = surfaceBounds(scenario)
        assertTrue(native.width() > 0 && native.height() > 0)
        assertEquals(native.left, closedOverlay.left)
        assertEquals(native.top, closedOverlay.top)
        assertEquals(native.right, closedOverlay.right)
        assertEquals(native.bottom, closedOverlay.bottom)
        repeat(3) { cycle ->
            clickLabel("強さ")
            visible("現像調整パネル")
            val openOverlay = rect(visible("現像結果（表示用）"))
            assertEquals("Native bounds stay fixed while opening cycle $cycle", native, surfaceBounds(scenario))
            assertEquals(native.left, openOverlay.left)
            assertEquals(native.top, openOverlay.top)
            assertEquals(native.right, openOverlay.right)
            assertEquals("The dial overlays the image at its existing size", closedOverlay, openOverlay)
            for (label in listOf("色温度", "明るさ", "強さ")) {
                clickLabel(label)
                assertEquals(openOverlay, rect(visible("現像結果（表示用）")))
                assertEquals(native, surfaceBounds(scenario))
            }
            performComparisonAction("RAWの基準表示に切り替える")
            visible("基準表示（撮影時WB・調整なし）")
            assertEquals(openOverlay, rect(visible("現像結果（表示用）")))
            assertEquals(native, surfaceBounds(scenario))
            performComparisonAction("現像結果へ戻す")
            longPressAndRelease("現像結果") {
                assertEquals(openOverlay, rect(visible("現像結果（表示用）")))
                assertEquals(native, surfaceBounds(scenario))
            }
            // No persistence: model reproduces the existing successful close and its notice.
            scenario.onActivity {
                model.editor = model.editor.close(requireNotNull(model.editor.session).inputToken)
                model.toast = true
            }
            visible("調整設定をこの端末に保持しました。JPEGの保存とは別です。")
            assertEquals(closedOverlay, rect(visible("現像結果（表示用）")))
            assertEquals(native, surfaceBounds(scenario))
            scenario.onActivity { model.toast = false }
            instrumentation.waitForIdleSync()
            assertEquals(closedOverlay, rect(visible("現像結果（表示用）")))
            assertEquals(native, surfaceBounds(scenario))
        }
        captureEvidence("fixed-surface-three-panel-cycles")
    }
    @Test fun toastOverlayPreservesViewportAndPassesTouchesNormal() = verifyToastOverlay(false, false)
    @Test fun toastOverlayPreservesViewportAndPassesTouchesCompact() = verifyToastOverlay(true, false)
    @Test fun toastOverlayPreservesViewportAndPassesTouchesLargeText() = verifyToastOverlay(false, true)
    @Test fun toastOverlayPreservesViewportAndPassesTouchesCompactLargeText() = verifyToastOverlay(true, true)

    @Test fun savedToastOverlayPreservesViewportAndPassesTouchesCompact() = verifyToastOverlay(true, false, true)
    @Test fun savedToastOverlayPreservesViewportAndPassesTouchesCompactLargeText() = verifyToastOverlay(true, true, true)

    private fun verifyToastOverlay(compact: Boolean, largeText: Boolean, saved: Boolean = false) = withScreen(renderSynthetic = true) { scenario, model ->
        val label = if (saved) "JPEGを保存しました" else if (compact || largeText) "調整設定を保持しました"
            else "調整設定をこの端末に保持しました。JPEGの保存とは別です。"
        val prefix = "toast-${if (saved) "saved-" else ""}${if (compact) "compact" else "normal"}-${if (largeText) "large" else "default"}"
        scenario.onActivity { model.compact = compact; model.largeText = largeText; model.savedToast = saved }
        visible("現像結果")
        for (editing in listOf(false, true)) {
            scenario.onActivity { model.editor = if (editing) model.shown.begin(.01, true) else model.shown }
            instrumentation.waitForIdleSync()
            SystemClock.sleep(250)
            val image = rect(visible("現像結果（表示用）"))
            val viewport = Rect(requireNotNull(model.viewport.get()))
            val native = surfaceBounds(scenario)
            val state = if (editing) "open" else "closed"
            assertAbsent(label)
            captureEvidence("$prefix-$state-without", compact, if (largeText) 1.8f else if (compact) 1.3f else 1f)
            scenario.onActivity { model.toast = true }
            val toast = visible(label)
            val notice = rect(toast)
            assertTrue("Toast remains inside visible image region", image.contains(notice))
            assertFalse("Toast is not interactive", toast.isClickable || toast.isLongClickable)
            val obscuredSemantics = rect(visible("現像結果（表示用）"))
            assertTrue("Comparison action remains accessible", obscuredSemantics.width() > 0 && obscuredSemantics.height() > 0)
            assertEquals("Outer viewport layout, including caption", viewport, model.viewport.get())
            assertEquals(native, surfaceBounds(scenario))
            captureEvidence("$prefix-$state-with", compact, if (largeText) 1.8f else if (compact) 1.3f else 1f)
            assertUncoveredPixelsUnchanged("$prefix-$state", image, notice)
            File(evidenceDirectory(), "$prefix-$state-bounds.txt").writeText(
                "outerLayout=$viewport; native=$native; semanticsBefore=$image; semanticsWithToast=$obscuredSemantics; toast=$notice\n" +
                "Accessibility bounds can be clipped by the toast. Pixel/layout assertions are separate.\n")
            performComparisonAction("RAWの基準表示に切り替える")
            visible("基準表示（撮影時WB・調整なし）")
            performComparisonAction("現像結果へ戻す")
            // Real pointer events on the notice itself must reach the underlying image handler.
            val down = SystemClock.uptimeMillis()
            for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action,
                    notice.exactCenterX(), notice.exactCenterY(), 0).apply { source = InputDevice.SOURCE_TOUCHSCREEN }
                try { check(fixture.automation.injectInputEvent(event, true)) } finally { event.recycle() }
            }
            visible("現像結果")
            longPressAndRelease("現像結果", targetBounds = notice) {
                assertEquals(viewport, model.viewport.get())
                assertEquals(native, surfaceBounds(scenario))
            }
            scenario.onActivity { model.toast = false }
            awaitAbsent(label)
            assertEquals(viewport, model.viewport.get())
            assertEquals(image, rect(visible("現像結果（表示用）")))
            assertEquals(native, surfaceBounds(scenario))
        }
    }

    private fun evidenceDirectory() = File(requireNotNull(InstrumentationRegistry.getArguments()
        .getString("additionalTestOutputDir")), "ui-pr-d-interactions")

    private fun assertUncoveredPixelsUnchanged(prefix: String, image: Rect, notice: Rect) {
        val before = requireNotNull(BitmapFactory.decodeFile(File(evidenceDirectory(), "$prefix-without.png").path))
        val after = requireNotNull(BitmapFactory.decodeFile(File(evidenceDirectory(), "$prefix-with.png").path))
        try {
            val area = Rect(image).apply { bottom = minOf(bottom, notice.top) }
            assertTrue("A positive image area must remain above the notice", area.width() > 0 && area.height() > 0)
            var differences = 0
            for (y in area.top until area.bottom) for (x in area.left until area.right) {
                if (before.getPixel(x, y) != after.getPixel(x, y)) differences++
            }
            assertEquals("Visible RGB pattern/white frame must not move or rescale outside the toast", 0, differences)
        } finally { before.recycle(); after.recycle() }
    }

    private fun awaitAbsent(label: String) {
        repeat(100) {
            instrumentation.waitForIdleSync()
            fixture.automation.clearCache()
            if (visibleOrNull(label) == null) return
            SystemClock.sleep(30)
        }
        error("Node did not disappear: $label")
    }

    private fun clickLabel(label: String) {
        visible(label)
        val clickable = rootNodes().filter { matches(it, label) && it.isVisibleToUser }.firstNotNullOfOrNull { candidate ->
            var node: AccessibilityNodeInfo? = candidate
            while (node != null && !node.isClickable) node = node.parent
            node?.takeIf { it.isEnabled }
        }
        check(requireNotNull(clickable).performAction(AccessibilityNodeInfo.ACTION_CLICK))
        instrumentation.waitForIdleSync()
        SystemClock.sleep(150)
    }

    private fun surfaceBounds(scenario: ActivityScenario<PhotoRollActivity>): Rect {
        fun find(view: View): List<SurfaceView> = when (view) {
            is SurfaceView -> listOf(view)
            is ViewGroup -> (0 until view.childCount).flatMap { find(view.getChildAt(it)) }
            else -> emptyList()
        }
        var bounds = Rect()
        instrumentation.waitForIdleSync()
        scenario.onActivity { activity ->
            val view = find(activity.window.decorView).single()
            val point = IntArray(2); view.getLocationOnScreen(point)
            bounds = Rect(point[0], point[1], point[0] + view.width, point[1] + view.height)
        }
        return bounds
    }

    @Test fun captionTracksPresentedInputWithoutUnlockingDraft() = withScreen { scenario, model ->
        scenario.onActivity { model.presented = null }
        visible("現像結果 · 更新中")
        captureEvidence("caption-initial-pending")
        scenario.onActivity { model.presented = model.shown.requestedValues }
        visible("現像結果")
        assertAbsent("現像結果 · 更新中")
        val editing = model.shown.begin(.01, true)
        val draft = editing.change(requireNotNull(editing.session).inputToken, PhotoEditParameter.STRENGTH, .7)
        scenario.onActivity { model.editor = draft }
        visible("現像結果 · 更新中")
        captureEvidence("caption-draft-pending")
        val originalDisplayed = draft.displayedValues
        scenario.onActivity { model.presented = requireNotNull(draft.session).draft }
        visible("現像結果")
        assertAbsent("現像結果 · 更新中")
        assertSame("presentation must not replace editor", draft, model.editor)
        assertEquals("caption does not confirm committed values", originalDisplayed, model.editor.displayedValues)
        assertTrue("pending edit remains pending", model.editor.hasUnappliedChanges)
        captureEvidence("caption-draft-presented")
    }

    @Test fun comparisonCustomActionAndLongPressPreserveLatchedMode() = withScreen { scenario, _ ->
        visible("現像結果")
        assertSurfacePositive(scenario)
        performComparisonAction("RAWの基準表示に切り替える")
        visible("基準表示（撮影時WB・調整なし）")
        SystemClock.sleep(250)
        visible("基準表示（撮影時WB・調整なし）") // Toggle persists, unlike hold.
        captureEvidence("comparison-latched-before")
        longPressAndRelease(expectAfter = "基準表示（撮影時WB・調整なし）")
        performComparisonAction("現像結果へ戻す")
        visible("現像結果")
        longPressAndRelease(expectAfter = "現像結果")
    }

    @Test fun pinchMagnifiesDoubleTapRestoresAndLongPressComparesWhileMagnified() = withScreen { scenario, model ->
        scenario.onActivity { model.imageSize = androidx.compose.ui.unit.IntSize(1024, 768) }
        visible("現像結果")
        val image = rect(visible("現像結果（表示用）"))
        assertNull("no magnification label at Fit", visibleOrNull(ZOOM_2X))
        pinch(image, from = image.width() / 8f, to = image.width() / 3f)
        val label = awaitVisiblePrefixOrNull("プレビュー ×")
        assertNotNull("pinch shows the magnification label", label)
        assertTrue("label says it is not the original: ${label?.text}", label!!.text.toString().endsWith("原寸ではありません"))
        assertTrue("spoken state says magnified", visible("現像結果（表示用）").stateDescription?.toString()
            ?.contains("原寸ではありません") == true)
        assertEquals("image bounds do not change while magnified", image, rect(visible("現像結果（表示用）")))
        captureEvidence("zoom-pinched")
        // Long press still compares and keeps the magnification.
        longPressAndRelease("現像結果") {
            assertTrue("magnification kept while comparing", awaitVisiblePrefixOrNull("プレビュー ×") != null)
        }
        doubleTap(image)
        awaitAbsentPrefix("プレビュー ×")
        // Double tap at Fit goes to 2x; the accessibility action restores Fit.
        doubleTap(image)
        visible(ZOOM_2X)
        performComparisonAction("拡大を戻す")
        awaitAbsentPrefix("プレビュー ×")
        performComparisonAction("拡大する（2倍）")
        visible(ZOOM_2X)
        // Pinch back below Fit returns to Fit.
        pinch(image, from = image.width() / 3f, to = image.width() / 16f)
        awaitAbsentPrefix("プレビュー ×")
    }

    private fun touch(down: Long, action: Int, points: List<Pair<Float, Float>>) {
        val properties = Array(points.size) { MotionEvent.PointerProperties().apply { id = it; toolType = MotionEvent.TOOL_TYPE_FINGER } }
        val coords = Array(points.size) { MotionEvent.PointerCoords().apply { x = points[it].first; y = points[it].second; pressure = 1f; size = 1f } }
        val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, points.size, properties, coords,
            0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
        try { check(fixture.automation.injectInputEvent(event, true)) } finally { event.recycle() }
    }

    /** Two fingers on the horizontal centre line, symmetric about the image centre, from/to half-distance px. */
    private fun pinch(image: Rect, from: Float, to: Float, steps: Int = 12) {
        val cx = image.exactCenterX(); val cy = image.exactCenterY()
        fun at(d: Float) = listOf(cx - d to cy, cx + d to cy)
        val down = SystemClock.uptimeMillis()
        touch(down, MotionEvent.ACTION_DOWN, at(from).take(1))
        touch(down, MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), at(from))
        for (step in 1..steps) {
            SystemClock.sleep(16)
            touch(down, MotionEvent.ACTION_MOVE, at(from + (to - from) * step / steps))
        }
        touch(down, MotionEvent.ACTION_POINTER_UP or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), at(to))
        touch(down, MotionEvent.ACTION_UP, at(to).take(1))
        instrumentation.waitForIdleSync()
        SystemClock.sleep(150)
    }

    private fun doubleTap(image: Rect) {
        val point = listOf(image.exactCenterX() to image.exactCenterY())
        repeat(2) {
            val down = SystemClock.uptimeMillis()
            touch(down, MotionEvent.ACTION_DOWN, point)
            SystemClock.sleep(30)
            touch(down, MotionEvent.ACTION_UP, point)
            SystemClock.sleep(60)
        }
        instrumentation.waitForIdleSync()
        SystemClock.sleep(ViewConfiguration.getDoubleTapTimeout().toLong() + 100)
    }

    /** Polls like [visible] (the accessibility tree is updated asynchronously); null if it never appears. */
    private fun awaitVisiblePrefixOrNull(prefix: String): AccessibilityNodeInfo? {
        repeat(100) {
            instrumentation.waitForIdleSync()
            fixture.automation.clearCache()
            rootNodes().firstOrNull { it.isVisibleToUser && it.text?.toString()?.startsWith(prefix) == true }?.let { return it }
            SystemClock.sleep(30)
        }
        return null
    }

    private fun awaitAbsentPrefix(prefix: String) {
        repeat(100) {
            instrumentation.waitForIdleSync()
            if (rootNodes().none { it.isVisibleToUser && it.text?.toString()?.startsWith(prefix) == true }) return
            SystemClock.sleep(30)
        }
        error("Node did not disappear: $prefix")
    }

    private fun longPressAndRelease(expectAfter: String, targetBounds: Rect? = null, whileHeld: () -> Unit = {}) {
        val target = targetBounds ?: rect(visible("現像結果（表示用）"))
        assertTrue(target.width() > 0 && target.height() > 0)
        val down = SystemClock.uptimeMillis()
        fun send(action: Int) {
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action,
                target.exactCenterX(), target.exactCenterY(), 0).apply { source = InputDevice.SOURCE_TOUCHSCREEN }
            try { check(fixture.automation.injectInputEvent(event, true)) }
            finally { event.recycle() }
        }
        send(MotionEvent.ACTION_DOWN)
        try {
            SystemClock.sleep(ViewConfiguration.getLongPressTimeout().toLong() + 150)
            visible("基準表示（撮影時WB・調整なし）")
            whileHeld()
            captureEvidence(if (expectAfter == "現像結果") "long-press-from-after" else "long-press-while-latched")
        } finally { send(MotionEvent.ACTION_UP) }
        visible(expectAfter)
    }

    /** Full software UI evidence only; empty Surface pixels do not represent a rendered photograph. */
    private fun captureEvidence(name: String, compact: Boolean? = null, effectiveFontScale: Float? = null) {
        val output = File(requireNotNull(InstrumentationRegistry.getArguments().getString("additionalTestOutputDir")),
            "ui-pr-d-interactions")
        check(output.isDirectory || output.mkdirs())
        val bitmap = if (name.startsWith("toast-")) requireNotNull(fixture.automation.takeScreenshot()) else fixture.captureSoftware()
        try {
            File(output, "$name.png").outputStream().use {
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
            val resources = instrumentation.targetContext.resources
            File(output, "$name.txt").writeText(
                (if (name.startsWith("toast-")) "Synthetic RGB pattern + actual GPU Surface screenshot; no photo input or save.\n"
                else "Synthetic model + empty GPU Surface. Software View-tree evidence, not photo/GPU-quality or save proof.\n") +
                "bitmap=${bitmap.width}x${bitmap.height}; density=${resources.displayMetrics.density}; " +
                "deviceFontScale=${resources.configuration.fontScale}; compact=$compact; effectiveFontScale=$effectiveFontScale; " +
                "null overrides indicate legacy fixture evidence, not a font-scale measurement.\n")
        } finally { bitmap.recycle() }
    }

    private fun performComparisonAction(label: String) {
        val image = visible("現像結果（表示用）")
        val action = image.actionList.single { it.label?.toString() == label }
        check(image.performAction(action.id)) { "Custom action not accepted: $label" }
    }

    private fun assertSurfacePositive(scenario: ActivityScenario<PhotoRollActivity>) {
        fun surfaces(view: View): List<SurfaceView> = when (view) {
            is SurfaceView -> listOf(view)
            is ViewGroup -> (0 until view.childCount).flatMap { surfaces(view.getChildAt(it)) }
            else -> emptyList()
        }
        // Outer image bounds alone are insufficient: caption+banner must leave the real Surface room.
        instrumentation.waitForIdleSync()
        scenario.onActivity { activity ->
            val surface = surfaces(activity.window.decorView).single()
            val visible = Rect()
            assertTrue("Surface has positive measured size", surface.width > 0 && surface.height > 0)
            assertTrue("Surface is visibly inside viewport", surface.getGlobalVisibleRect(visible))
            assertTrue(visible.width() > 0 && visible.height() > 0)
        }
    }

    private fun rect(node: AccessibilityNodeInfo) = Rect().also(node::getBoundsInScreen)
    private fun nodes(node: AccessibilityNodeInfo?): List<AccessibilityNodeInfo> =
        if (node == null) emptyList() else listOf(node) + (0 until node.childCount).flatMap { nodes(node.getChild(it)) }
    private fun rootNodes() = nodes(fixture.fixtureRoot())
    private fun matches(node: AccessibilityNodeInfo, label: String) =
        node.text?.toString() == label || node.contentDescription?.toString() == label
    private fun visibleOrNull(label: String): AccessibilityNodeInfo? = rootNodes().firstOrNull {
        matches(it, label) && it.isVisibleToUser && rect(it).let { r -> r.width() > 0 && r.height() > 0 }
    }
    private fun visible(label: String): AccessibilityNodeInfo {
        repeat(100) {
            instrumentation.waitForIdleSync()
            visibleOrNull(label)?.let { return it }
            SystemClock.sleep(30)
        }
        error("No visible node: $label")
    }
    private fun assertAbsent(label: String) {
        instrumentation.waitForIdleSync()
        assertNull("Old caption must disappear", visibleOrNull(label))
    }
    private fun scrollUntilVisible(label: String, forward: Boolean) {
        repeat(15) {
            instrumentation.waitForIdleSync()
            if (visibleOrNull(label) != null) return
            val action = if (forward) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
            val scroll = rootNodes().filter { it.isScrollable && it.actionList.any { a -> a.id == action } }.maxByOrNull { rect(it).height() }
                ?: error("No scroll container while seeking $label")
            check(scroll.performAction(action)) { "Scroll rejected while seeking $label" }
            SystemClock.sleep(150)
        }
        error("Could not scroll to $label")
    }
}
