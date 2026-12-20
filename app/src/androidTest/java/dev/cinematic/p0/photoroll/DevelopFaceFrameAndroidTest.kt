package dev.cinematic.p0.photoroll

import android.graphics.Rect
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import dev.cinematic.p0.*
import dev.cinematic.p0.face.NormalizedFaceBox
import dev.cinematic.p0.photoedit.PhotoAdjustmentPolicy
import dev.cinematic.p0.rawcapture.OriginalFingerprint
import dev.cinematic.p0.rawcapture.OriginalGrant
import dev.cinematic.p0.rawcapture.SharedOriginalReference
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import kotlin.math.abs

/** Layout contract only: the GPU surface is empty and the faces are synthetic. */
class DevelopFaceFrameAndroidTest {
    @get:Rule val fixture = SyntheticFixtureRule()

    private val original = SharedOriginalReference("content://synthetic/faces", OriginalFingerprint(100, "a".repeat(64)), OriginalGrant.USER_SELECTED)
    private val frames = DevelopFaceFrames(listOf(NormalizedFaceBox(.25f, .5f, .5f, .9f)), 1000, 500)

    /** Portrait and both landscape tilts: the frame keeps its portrait place, size and orientation. */
    @Test fun faceFrameIsNotRotatedInPortraitOrEitherLandscape() {
        check(InstrumentationRegistry.getArguments().getString("isolated") == "true")
        check(android.os.Build.HARDWARE in setOf("ranchu", "goldfish"))
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val bound = checkNotNull(DevelopStrengthEditor.empty(PhotoAdjustmentPolicy.defaults).bind(original))
        val editor = bound.shown(bound.ticket, bound.requestedValues)
        val observed = mutableMapOf<Float, Pair<Rect, Rect>>()
        for (angle in listOf(0f, 270f, 90f)) {
            val gpu = GpuPhotoRollSession(instrumentation.targetContext.assets)
            fixture.content = {
                CompositionLocalProvider(LocalCaptureAngle provides angle, LocalCaptureHorizontal provides (angle != 0f)) {
                    CaptureTheme {
                        PhotoRollDevelopView("SYNTHETIC", PhotoRollPreviewMode.MANUAL_DEVELOP, editor, { editor },
                            PhotoRollPhase.DISPLAYED, true, PhotoRollSavePhase.READY, false, false, false,
                            {}, {}, {}, { _, _, _ -> }, {}, {}, {}, {}, modifier = Modifier.fillMaxSize(),
                            gpuSession = gpu, gpuReady = true, faceFrames = frames,
                            info = { androidx.compose.material3.Text("合成の表示です。") })
                    }
                }
            }
            try {
                ActivityScenario.launch(PhotoRollActivity::class.java).use {
                    observed[angle] = bounds("現像結果（表示用）") to bounds(DevelopFaceFrameDescription)
                }
            } finally {
                gpu.close(); assertTrue(gpu.renderer.awaitClosed(5_000)); GpuPhotoRollRetiredOwners.releaseBeforeOpen()
            }
        }
        val (image, frame) = checkNotNull(observed[0f])
        // Same Fit as present.frag (rotation 0) inside the visible image region.
        val expected = DevelopFaceFrameMapping.boxes(frames, image.width().toFloat(), image.height().toFloat()).single()
        assertNear(image.left + expected.left, frame.left, "left")
        assertNear(image.top + expected.top, frame.top, "top")
        assertNear(image.left + expected.right, frame.right, "right")
        assertNear(image.top + expected.bottom, frame.bottom, "bottom")
        // The 1000x500 image's 0.25x0.4 box stays wider than tall: it is not turned.
        assertTrue("frame keeps portrait orientation: $frame", frame.width() > frame.height())
        for (angle in listOf(270f, 90f)) {
            assertEquals("横向き($angle)でも画像領域は縦と同じ", image, observed[angle]?.first)
            assertEquals("横向き($angle)でも顔の枠は縦と同じ位置・大きさ", frame, observed[angle]?.second)
        }
    }

    /** Magnified 2x about the centre (accessibility action): frames follow, and both tilts match portrait. */
    @Test fun magnifiedFaceFrameFollowsTheZoomInPortraitAndEitherLandscape() {
        check(InstrumentationRegistry.getArguments().getString("isolated") == "true")
        check(android.os.Build.HARDWARE in setOf("ranchu", "goldfish"))
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val centred = DevelopFaceFrames(listOf(NormalizedFaceBox(.4f, .4f, .6f, .6f)), 1000, 500)
        val bound = checkNotNull(DevelopStrengthEditor.empty(PhotoAdjustmentPolicy.defaults).bind(original))
        val editor = bound.shown(bound.ticket, bound.requestedValues)
        val observed = mutableMapOf<Float, Pair<Rect, Rect>>()
        for (angle in listOf(0f, 270f, 90f)) {
            val gpu = GpuPhotoRollSession(instrumentation.targetContext.assets)
            fixture.content = {
                CompositionLocalProvider(LocalCaptureAngle provides angle, LocalCaptureHorizontal provides (angle != 0f)) {
                    CaptureTheme {
                        PhotoRollDevelopView("SYNTHETIC", PhotoRollPreviewMode.MANUAL_DEVELOP, editor, { editor },
                            PhotoRollPhase.DISPLAYED, true, PhotoRollSavePhase.READY, false, false, false,
                            {}, {}, {}, { _, _, _ -> }, {}, {}, {}, {}, modifier = Modifier.fillMaxSize(),
                            gpuSession = gpu, gpuReady = true, faceFrames = centred,
                            info = { androidx.compose.material3.Text("合成の表示です。") })
                    }
                }
            }
            try {
                ActivityScenario.launch(PhotoRollActivity::class.java).use {
                    val image = await("現像結果（表示用）")
                    val action = image.actionList.single { it.label?.toString() == "拡大する（2倍）" }
                    assertTrue(image.performAction(action.id))
                    await("プレビュー ×2.0 · 原寸ではありません")
                    observed[angle] = bounds("現像結果（表示用）") to bounds(DevelopFaceFrameDescription)
                }
            } finally {
                gpu.close(); assertTrue(gpu.renderer.awaitClosed(5_000)); GpuPhotoRollRetiredOwners.releaseBeforeOpen()
            }
        }
        val (image, frame) = checkNotNull(observed[0f])
        val viewport = androidx.compose.ui.geometry.Size(image.width().toFloat(), image.height().toFloat())
        val zoom = DevelopPreviewZoom.Identity.toggled(androidx.compose.ui.geometry.Offset(viewport.width / 2f, viewport.height / 2f),
            viewport, androidx.compose.ui.unit.IntSize(1000, 500))
        val expected = DevelopFaceFrameMapping.boxes(centred, viewport.width, viewport.height, zoom).single()
        assertNear(image.left + expected.left, frame.left, "left")
        assertNear(image.top + expected.top, frame.top, "top")
        assertNear(image.left + expected.right, frame.right, "right")
        assertNear(image.top + expected.bottom, frame.bottom, "bottom")
        val fit = DevelopFaceFrameMapping.boxes(centred, viewport.width, viewport.height).single()
        assertTrue("frame is magnified: $frame", frame.width() > (fit.right - fit.left) * 1.9f)
        for (angle in listOf(270f, 90f)) {
            assertEquals("横向き($angle)でも画像領域は縦と同じ", image, observed[angle]?.first)
            assertEquals("横向き($angle)でも拡大後の顔の枠は縦と同じ位置・大きさ", frame, observed[angle]?.second)
        }
    }

    @Test fun redetectActionIsInTheInfoDialogAndFramesAreAbsentWhenNotSupplied() {
        check(InstrumentationRegistry.getArguments().getString("isolated") == "true")
        check(android.os.Build.HARDWARE in setOf("ranchu", "goldfish"))
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val gpu = GpuPhotoRollSession(instrumentation.targetContext.assets)
        val bound = checkNotNull(DevelopStrengthEditor.empty(PhotoAdjustmentPolicy.defaults).bind(original))
        val editor = bound.shown(bound.ticket, bound.requestedValues)
        val actions = mutableListOf<MessageAction>()
        fixture.content = { CaptureTheme {
            PhotoRollDevelopView("SYNTHETIC", PhotoRollPreviewMode.MANUAL_DEVELOP, editor, { editor },
                PhotoRollPhase.DISPLAYED, true, PhotoRollSavePhase.READY, false, false, false,
                {}, {}, {}, { _, _, _ -> }, {}, {}, {}, {}, modifier = Modifier.fillMaxSize(),
                gpuSession = gpu, gpuReady = true, faceFrames = null,
                faceRedetect = MessageControl(MessageAction.REDETECT_FACES, "顔を検出し直す"),
                onProductAction = { actions += it },
                info = { androidx.compose.material3.Text("合成の表示です。") })
        } }
        try {
            ActivityScenario.launch(PhotoRollActivity::class.java).use {
                bounds("現像結果（表示用）")
                assertNull("no frames without faces or with the setting off", find(fixture.fixtureRoot(), DevelopFaceFrameDescription))
                val info = checkNotNull(generateSequence(await("原本と現像について")) { it.parent }.firstOrNull { it.isClickable })
                assertTrue(info.performAction(AccessibilityNodeInfo.ACTION_CLICK))
                instrumentation.waitForIdleSync()
                var label: AccessibilityNodeInfo? = null
                repeat(100) { if (label == null) { label = find(fixture.automation.rootInActiveWindow, "顔を検出し直す"); SystemClock.sleep(30) } }
                val action = checkNotNull(generateSequence(checkNotNull(label)) { it.parent }.firstOrNull { it.isClickable })
                assertTrue(action.isEnabled)
                assertTrue(action.performAction(AccessibilityNodeInfo.ACTION_CLICK))
                instrumentation.waitForIdleSync()
                assertEquals(listOf(MessageAction.REDETECT_FACES), actions)
                // The dialog closed: the editor is reachable again.
                assertNotNull(await("現像結果"))
            }
        } finally {
            gpu.close(); assertTrue(gpu.renderer.awaitClosed(5_000)); GpuPhotoRollRetiredOwners.releaseBeforeOpen()
        }
    }

    private fun assertNear(expected: Float, actual: Int, label: String) =
        assertTrue("$label expected=$expected actual=$actual", abs(expected - actual) <= 2f)

    private fun find(node: AccessibilityNodeInfo?, label: String): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.text?.toString() == label || node.contentDescription?.toString() == label) return node
        for (i in 0 until node.childCount) find(node.getChild(i), label)?.let { return it }
        return null
    }

    private fun bounds(label: String) = Rect().also { await(label).getBoundsInScreen(it) }
    private fun await(label: String): AccessibilityNodeInfo {
        repeat(100) {
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            fixture.automation.clearCache()
            find(fixture.fixtureRoot(), label)?.let { return it }
            SystemClock.sleep(50)
        }
        error("Missing synthetic face frame node: $label")
    }
}
