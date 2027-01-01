package dev.cinematic.p0.photoroll

import android.graphics.Bitmap
import android.graphics.Rect
import android.os.SystemClock
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Text
import androidx.compose.material3.Surface
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import dev.cinematic.p0.CaptureTheme
import dev.cinematic.p0.photoedit.PhotoEditParameter
import dev.cinematic.p0.photoedit.PhotoAdjustmentPolicy
import dev.cinematic.p0.rawcapture.OriginalFingerprint
import dev.cinematic.p0.rawcapture.OriginalGrant
import dev.cinematic.p0.rawcapture.SharedOriginalReference
import org.junit.Assert.*
import org.junit.Test
import java.io.File

/** Presentation-only synthetic fixtures. No camera, DNG decoding or public save is invoked. */
class DevelopViewAndroidTest {
    @get:org.junit.Rule val diagnostic = SyntheticFixtureRule()
    @Test fun editingClosesBeforeSaveAndUnconfirmedDoesNotBecomePublished() {
        check(InstrumentationRegistry.getArguments().getString("isolated") == "true")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        // Product path: empty GPU Surface + product messages. This checks UI wiring, not GPU pixels.
        val gpu = GpuPhotoRollSession(context.assets)
        var initial = requireNotNull(DevelopStrengthEditor.empty(PhotoAdjustmentPolicy.defaults).bind(
            SharedOriginalReference("content://fixture/source", OriginalFingerprint(100, "a".repeat(64)), OriginalGrant.USER_SELECTED)))
        initial = initial.shown(initial.ticket, initial.requestedValues).begin(.01, true)
        val state = mutableStateOf(initial)
        val phase = mutableStateOf(PhotoRollPhase.DISPLAYED)
        val savePhase = mutableStateOf(PhotoRollSavePhase.READY)
        val mode = mutableStateOf(PhotoRollPreviewMode.MANUAL_DEVELOP)
        var saves = 0
        fun root(): AccessibilityNodeInfo? {
            diagnostic.automation.clearCache()
            return diagnostic.fixtureRoot() ?: diagnostic.automation.rootInActiveWindow?.takeIf { it.packageName == context.packageName }
        }
        fun find(description: String, withinValueState: Boolean = false): AccessibilityNodeInfo? {
            fun walk(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
                if (node == null) return null
                val spoken = node.contentDescription?.toString()
                if (spoken == description || node.text?.toString() == description ||
                    (withinValueState && node.stateDescription?.toString()?.contains(description) == true)) return node
                for (i in 0 until node.childCount) walk(node.getChild(i))?.let { return it }
                return null
            }
            return walk(root())
        }
        fun actionNode(node: AccessibilityNodeInfo): AccessibilityNodeInfo {
            var current = node
            while (!current.isClickable) current = current.parent ?: return node
            return current
        }
        fun scroll(horizontal: Boolean, forward: Boolean = true) {
            fun visit(node: AccessibilityNodeInfo?): Boolean {
                if (node == null) return false
                val target = if (horizontal) "android.widget.HorizontalScrollView" else "android.widget.ScrollView"
                if (node.className == target && node.performAction(if (forward) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)) return true
                for (i in 0 until node.childCount) if (visit(node.getChild(i))) return true
                return false
            }
            visit(root())
            SystemClock.sleep(180) // Let the accessibility scroll animation reach its viewport.
            instrumentation.waitForIdleSync()
        }
        fun awaitNode(description: String, enabled: Boolean? = null, withinValueState: Boolean = false): AccessibilityNodeInfo {
            val deadline = SystemClock.uptimeMillis() + 5_000
            var attempts = 0
            do {
                instrumentation.waitForIdleSync()
                find(description, withinValueState)?.let {
                    // Android can expose the label as a child of the actionable Compose node.
                    val node = if (enabled == null) it else actionNode(it)
                    if (node.isVisibleToUser && (enabled == null || node.isEnabled == enabled)) return node
                }
                if (++attempts % 5 == 0) scroll(false, (attempts / 15) % 2 == 0)
                SystemClock.sleep(50)
            } while (SystemClock.uptimeMillis() < deadline)
            diagnostic.failure(description)
            fun record(node: AccessibilityNodeInfo?) {
                if (node == null) return
                android.util.Log.e("DevelopFixtureTree", "text=${node.text} desc=${node.contentDescription} visible=${node.isVisibleToUser} enabled=${node.isEnabled}")
                for (i in 0 until node.childCount) record(node.getChild(i))
            }
            record(root())
            error("Missing $description (expected enabled=$enabled, observed=${find(description)?.let(::actionNode)?.isEnabled})")
        }
        fun capture(name: String) {
            instrumentation.waitForIdleSync()
            diagnostic.captureSoftware().let { bitmap ->
                try { File(context.getExternalFilesDir(null), "design-$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) } }
                finally { bitmap.recycle() }
            }
        }
        diagnostic.content = { CaptureTheme { Surface {
                val messageState = DevelopMessageState(phase.value, savePhase.value,
                    editing = state.value.session != null, retryEnabled = true)
                PhotoRollDevelopView("SYNTHETIC_LONG_NAME_".repeat(12) + ".dng", mode.value, state.value, { state.value }, phase.value,
                    true, savePhase.value, false,
                    state.value.session == null && phase.value == PhotoRollPhase.DISPLAYED,
                    true, { saves++ }, { state.value = state.value.begin(.01, true) }, {},
                    { token, parameter, value -> state.value = state.value.change(token, parameter, value) },
                    { token -> state.value = state.value.reset(token) },
                    { token -> state.value = state.value.apply(token) },
                    { token -> state.value = state.value.cancel(token) },
                    { token -> state.value = state.value.close(token) }, Modifier.fillMaxSize().safeDrawingPadding(),
                    gpuSession = gpu, gpuReady = phase.value == PhotoRollPhase.DISPLAYED,
                    productMessages = developMessages(messageState),
                    productSave = developSavePresentation(messageState)) { repeat(8) { Text("合成の原本情報 $it") } }
        } } }
        try {
            ActivityScenario.launch(PhotoRollActivity::class.java).use { scenario ->
                scenario.recreate() // Verify fixture installation and capture after host recreation.
                // The source action is fixed, even when the central strip overflows.
                instrumentation.waitForIdleSync()
                val initialInfo = awaitNode("原本と現像について", true)
                assertTrue("info must be visible without horizontal scrolling", initialInfo.isVisibleToUser)
                assertTrue(awaitNode("一覧へ戻る", true).isVisibleToUser)
                fun keyNode(label: String) = awaitNode(label, true)
                // Compose exposes selected Button nodes as checked; Tab nodes use isSelected.
                fun keySelected(label: String): Boolean = keyNode(label).let { it.isSelected || (it.isCheckable && it.isChecked) }
                capture("initial")
                fun dump(node: AccessibilityNodeInfo?, depth: Int = 0): String {
                    if (node == null) return ""
                    return "${" ".repeat(depth)}text=${node.text} description=${node.contentDescription} selected=${node.isSelected} checkable=${node.isCheckable} checked=${node.isChecked} clickable=${node.isClickable} visible=${node.isVisibleToUser}\n" +
                        (0 until node.childCount).joinToString("") { dump(node.getChild(it), depth + 1) }
                }
                File(context.getExternalFilesDir(null), "design-accessibility.txt")
                    .writeText(dump(root()))
                assertTrue(keySelected("強さ"))
                assertFalse(keySelected("色温度"))
                val rulerBounds = Rect().also { awaitNode("リセット").getBoundsInScreen(it) }
                val keyBounds = Rect().also { keyNode("強さ").getBoundsInScreen(it) }
                assertTrue("ruler precedes the key row", rulerBounds.bottom <= keyBounds.top)
                // The ruler's non-actionable heading must not long-press the photo behind it.
                val panelBounds = Rect().also { awaitNode("現像調整パネル").getBoundsInScreen(it) }
                val downTime = SystemClock.uptimeMillis()
                fun touch(action: Int) {
                    val event = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action,
                        panelBounds.exactCenterX(), rulerBounds.exactCenterY(), 0)
                    try { assertTrue(diagnostic.automation.injectInputEvent(event, true)) } finally { event.recycle() }
                }
                touch(MotionEvent.ACTION_DOWN)
                try {
                    SystemClock.sleep(700)
                    instrumentation.waitForIdleSync()
                    assertNotNull(awaitNode("現像結果（表示用）"))
                    assertNull("ruler heading must not reveal the underlying RAW comparison", find("基準表示（撮影時WB・調整なし）"))
                } finally { touch(MotionEvent.ACTION_UP) }
                fun lastAction(label: String): AccessibilityNodeInfo {
                    val matches = mutableListOf<AccessibilityNodeInfo>()
                    fun walk(node: AccessibilityNodeInfo?) {
                        if (node == null) return
                        if (node.text?.toString() == label) matches += actionNode(node)
                        for (i in 0 until node.childCount) walk(node.getChild(i))
                    }
                    walk(root())
                    return matches.last()
                }
                repeat(2) {
                    assertTrue(lastAction("比較").performAction(AccessibilityNodeInfo.ACTION_CLICK))
                    awaitNode("基準表示（撮影時WB・調整なし）")
                }
                repeat(2) {
                    assertTrue(lastAction("表示").performAction(AccessibilityNodeInfo.ACTION_CLICK))
                    awaitNode("現像結果")
                }
                val disabledSave = awaitNode("調整を閉じると保存できます", false)
                assertFalse("editing must not enable save", disabledSave.isEnabled)
                disabledSave.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                instrumentation.waitForIdleSync()
                assertEquals(0, saves)
                scenario.onActivity { state.value = state.value.change(requireNotNull(state.value.session).inputToken, PhotoEditParameter.STRENGTH, .8) }
                awaitNode("表示中 50", withinValueState = true)
                awaitNode("指定 · 未反映", withinValueState = true)
                capture("editing")
                scenario.onActivity { state.value = initial }

                assertTrue(keyNode("色温度").performAction(AccessibilityNodeInfo.ACTION_CLICK))
                awaitNode("色温度 · 相対（K値ではありません）")
                capture("temperature")
                assertTrue(keySelected("色温度"))
                assertFalse(keySelected("強さ"))
                assertTrue(awaitNode("目盛りを閉じる", true).performAction(AccessibilityNodeInfo.ACTION_CLICK))
                instrumentation.waitForIdleSync()
                val readySave = awaitNode("JPEGを保存", true)
                assertFalse(keySelected("色温度"))
                assertFalse(keySelected("強さ"))
                assertTrue(readySave.isEnabled)
                assertTrue(readySave.performAction(AccessibilityNodeInfo.ACTION_CLICK))
                instrumentation.waitForIdleSync()
                assertEquals(1, saves)
                capture("ready")
                scenario.onActivity { savePhase.value = PhotoRollSavePhase.UNCONFIRMED }
                awaitNode("保存結果をもう一度確認")
                awaitNode("DNG 現像")
                assertNull(find("顔保護なし"))
                capture("unconfirmed")
                scenario.onActivity { mode.value = PhotoRollPreviewMode.STAGE_CLEAR }
                awaitNode("DNG 現像")
                assertNull(find("顔保護なし"))
                capture("stage-clear")
                scenario.onActivity { mode.value = PhotoRollPreviewMode.MANUAL_DEVELOP }
                scenario.onActivity { phase.value = PhotoRollPhase.BLOCKED }
                instrumentation.waitForIdleSync()
                capture("blocked")
                scenario.onActivity { phase.value = PhotoRollPhase.DISPLAYED; mode.value = PhotoRollPreviewMode.MANUAL_DEVELOP; state.value = initial }
                repeat(4) { scroll(false, false) }
                // No horizontal scrolling is needed to reach the fixed info action.
                val info = awaitNode("原本と現像について", true)
                assertTrue(info.performAction(AccessibilityNodeInfo.ACTION_CLICK))
                instrumentation.waitForIdleSync()
                awaitNode("合成の原本情報 0")
                capture("info-underlying-layout")
                assertTrue(awaitNode("閉じる", true).performAction(AccessibilityNodeInfo.ACTION_CLICK))
                instrumentation.waitForIdleSync()
                assertTrue(awaitNode("比較", true).performAction(AccessibilityNodeInfo.ACTION_CLICK))
                awaitNode("基準表示（撮影時WB・調整なし）")
                assertTrue(awaitNode("取消", true).performAction(AccessibilityNodeInfo.ACTION_CLICK))
                instrumentation.waitForIdleSync()
                scenario.onActivity { assertNull(state.value.session) }
            }
        } finally {
            gpu.close()
            assertTrue(gpu.renderer.awaitClosed(5_000))
            GpuPhotoRollRetiredOwners.releaseBeforeOpen()
        }
    }
}
