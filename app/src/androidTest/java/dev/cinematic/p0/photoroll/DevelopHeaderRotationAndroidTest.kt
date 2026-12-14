package dev.cinematic.p0.photoroll

import android.graphics.Rect
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import dev.cinematic.p0.CaptureTheme
import dev.cinematic.p0.LocalCaptureAngle
import dev.cinematic.p0.LocalCaptureHorizontal
import dev.cinematic.p0.photoedit.PhotoAdjustmentPolicy
import dev.cinematic.p0.rawcapture.OriginalFingerprint
import dev.cinematic.p0.rawcapture.OriginalGrant
import dev.cinematic.p0.rawcapture.SharedOriginalReference
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class DevelopHeaderRotationAndroidTest {
    @get:Rule val fixture = SyntheticFixtureRule()

    /** Landscape turns only the header labels: the tap areas keep their portrait place and shape. */
    @Test fun landscapeHeaderActionsKeepPortraitTapArea() {
        check(InstrumentationRegistry.getArguments().getString("isolated") == "true")
        val original = SharedOriginalReference("content://synthetic/header", OriginalFingerprint(100, "a".repeat(64)), OriginalGrant.USER_SELECTED)
        val bound = checkNotNull(DevelopStrengthEditor.empty(PhotoAdjustmentPolicy.defaults).bind(original))
        val editor = bound.shown(bound.ticket, bound.requestedValues)
        val labels = listOf("原本と現像について", "一覧へ戻る")
        val observed = mutableMapOf<Float, List<Rect>>()
        for (angle in listOf(0f, 270f, 90f)) {
            fixture.content = {
                CompositionLocalProvider(
                    LocalCaptureAngle provides angle,
                    LocalCaptureHorizontal provides (angle != 0f),
                ) {
                    CaptureTheme {
                        PhotoRollDevelopView("SYNTHETIC", PhotoRollPreviewMode.MANUAL_DEVELOP,
                            editor, { editor }, PhotoRollPhase.DISPLAYED, true, PhotoRollSavePhase.READY,
                            false, false, false, {}, {}, {}, { _, _, _ -> }, {}, {}, {}, {},
                            modifier = Modifier.fillMaxSize(),
                            info = { androidx.compose.material3.Text("合成の表示です。") })
                    }
                }
            }
            ActivityScenario.launch(PhotoRollActivity::class.java).use {
                observed[angle] = labels.map { tapBounds(it) }
            }
        }
        val portrait = checkNotNull(observed[0f])
        for (angle in listOf(270f, 90f)) {
            labels.forEachIndexed { i, label ->
                assertEquals("横向き($angle)でも「$label」のタップ範囲は縦と同じ", portrait[i], observed[angle]?.get(i))
            }
        }
    }

    private fun tapBounds(description: String): Rect {
        fun walk(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
            if (node == null) return null
            if (node.contentDescription?.toString() == description) return node
            for (i in 0 until node.childCount) walk(node.getChild(i))?.let { return it }
            return null
        }
        val deadline = SystemClock.uptimeMillis() + 5_000
        while (SystemClock.uptimeMillis() < deadline) {
            fixture.automation.clearCache()
            walk(fixture.fixtureRoot())?.let { node ->
                val action = generateSequence(node) { it.parent }.firstOrNull { it.isClickable } ?: node
                return Rect().also(action::getBoundsInScreen)
            }
            SystemClock.sleep(30)
        }
        fixture.failure(description)
        error("「$description」が見つかりません")
    }
}
