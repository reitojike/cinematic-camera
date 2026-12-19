package dev.cinematic.p0

import android.app.Application
import android.content.ComponentName
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Density
import dev.cinematic.p0.face.NormalizedFaceBox
import dev.cinematic.p0.photoroll.DevelopFaceFrameOverlay
import dev.cinematic.p0.photoroll.DevelopFaceFrames
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.github.takahirom.roborazzi.captureRoboImage
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.rules.TestRule
import org.junit.runner.RunWith
import org.junit.runners.model.Statement
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

// app/src/test/snapshots/debug に基準画像を保存する。
// ./gradlew :app:recordRoborazziDebug --tests '*CaptureScreenshotTest' で再生成し、
// 画像差分を目視確認してからコミットする。通常の :app:testDebugUnitTest で比較する。
private const val VIEWPORT = "w412dp-h924dp-port-xhdpi"
// 顔枠単体の横長 Canvas 回帰試験だけは既存の寸法を維持する。
private const val WIDE_FACE_CANVAS = "w480dp-h360dp-land-xhdpi"

@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [37], qualifiers = "w360dp-h480dp-xhdpi")
class CaptureScreenshotTest {
    private val composeTestRule = createComposeRule()

    @get:Rule
    val ruleChain: RuleChain = RuleChain
        .outerRule(registerComponentActivityRule())
        .around(composeTestRule)

    private val faces = listOf(
        FaceFrameBox(80f, 120f, 280f, 340f, selected = false),
        FaceFrameBox(360f, 260f, 620f, 520f, selected = true),
    )

    @Test fun portraitEmpty() = captureFaces(0)
    @Test fun portraitSingle() = captureFaces(1)
    @Test fun portraitSelected() = captureFaces(2)

    @Config(qualifiers = WIDE_FACE_CANVAS)
    @Test fun landscapeEmpty() = captureFaces(0)

    @Config(qualifiers = WIDE_FACE_CANVAS)
    @Test fun landscapeSingle() = captureFaces(1)

    @Config(qualifiers = WIDE_FACE_CANVAS)
    @Test fun landscapeSelected() = captureFaces(2)

    private fun captureFaces(count: Int) = snapshot {
        FaceFrameOverlay(boxes = faces.take(count), modifier = Modifier.fillMaxSize())
    }

    // 現像では mapping がすべての枠を selected として扱う。
    @Test fun developSelected() = develop(1)
    @Test fun developMultiple() = develop(2)

    private fun develop(count: Int) = snapshot {
        val boxes = listOf(
            NormalizedFaceBox(.1f, .15f, .35f, .65f),
            NormalizedFaceBox(.6f, .3f, .85f, .8f),
        )
        DevelopFaceFrameOverlay(DevelopFaceFrames(boxes.take(count), 1600, 900), 720, 960)
    }

    @Config(qualifiers = VIEWPORT)
    @Test fun portraitNormal() = controls(0f, 1f)

    @Config(qualifiers = VIEWPORT)
    @Test fun portraitLarge() = controls(0f, 1.3f)

    @Config(qualifiers = VIEWPORT)
    @Test fun portraitDouble() = controls(0f, 2f)

    @Config(qualifiers = VIEWPORT)
    @Test fun landscapeNormal() = controls(90f, 1f)

    @Config(qualifiers = VIEWPORT)
    @Test fun landscapeLarge() = controls(90f, 1.3f)

    @Config(qualifiers = VIEWPORT)
    @Test fun landscapeDouble() = controls(90f, 2f)

    @Config(qualifiers = VIEWPORT)
    @Test fun landscapeReverseNormal() = controls(-90f, 1f)

    @Config(qualifiers = VIEWPORT)
    @Test fun landscapeReverseLarge() = controls(-90f, 1.3f)

    @Config(qualifiers = VIEWPORT)
    @Test fun landscapeReverseDouble() = controls(-90f, 2f)

    private fun controls(angle: Float, scale: Float) {
        snapshot {
            CompositionLocalProvider(
                LocalDensity provides Density(LocalDensity.current.density, scale),
                LocalCaptureAngle provides angle,
                LocalCaptureHorizontal provides (angle != 0f),
            ) {
                Column {
                    controlRows(widest = true)
                    controlRows(widest = false)
                    isoDial()
                }
            }
        }
        composeTestRule.onRoot().assertWidthIsEqualTo(412.dp).assertHeightIsEqualTo(924.dp)
    }

    @Composable
    private fun controlRows(widest: Boolean) {
        val measurer = rememberTextMeasurer()
        fun endpoint(samples: List<String>, style: TextStyle): String {
            val width = { text: String ->
                measurer.measure(text, style, maxLines = 1, softWrap = false).size.width
            }
            return if (widest) samples.maxBy(width) else samples.minBy(width)
        }

        val angle = LocalCaptureAngle.current
        CaptureStatusBar(
            CaptureChromeInput(CaptureMode.STILL, bound = true, manualExposure = false),
            settingsEnabled = true, settingsSelected = false, onSettings = {}, rotation = angle,
        ) {
            captureInfoRowKeys().forEach { key ->
                val samples = when (key) {
                    CaptureKey.FOCUS -> captureInfoFocusWidthSamples(10f)
                    CaptureKey.LOOK -> FinderLook.entries.map { it.text }
                    else -> error("Unexpected info key: $key")
                }
                CaptureInfoControl(
                    endpoint(samples, CaptureDesign.InfoControl.copy(fontSize = ExposureLineSpec.InfoTextSize)),
                    open = false, enabled = true, onClick = {}, description = key.name,
                    color = CaptureDesign.Muted, widthSamples = samples,
                )
            }
        }
        val items = captureExposureLineKeys().map { key ->
            val samples = when (key) {
                CaptureKey.SHUTTER -> ExposureStops.shutters.map { it.label.removeSuffix(" s") }
                CaptureKey.ISO -> ExposureStops.sensitivities.map { it.toString() }
                CaptureKey.EV -> listOf("—", "+3.0", "-3.0")
                CaptureKey.WB -> whiteBalanceOptions((2..8).toSet()).map { it.shortLabel }
                else -> error("Unexpected exposure key: $key")
            }
            val value = endpoint(samples, CaptureDesign.LineValue.copy(fontSize = ExposureLineSpec.ValueSize))
            ControlValueItem(
                key, captureKeyVisualLabel(key), value, CaptureDesign.Text,
                enabled = true, description = key.name,
                widthSamples = if (key == CaptureKey.EV) listOf(value) else samples,
            )
        }
        ControlValueLine(items, selected = null, onSelect = {}, rotation = angle,
            horizontal = LocalCaptureHorizontal.current)
    }

    @Composable
    private fun isoDial() {
        ExposureSelectionScale(
            label = "ISO",
            labels = listOf("100", "125", "160", "200", "250", "320", "400"),
            selectedIndex = 3,
            enabled = true,
            onSelect = {},
            modifier = Modifier.fillMaxWidth().height(160.dp),
            rotation = LocalCaptureAngle.current,
            horizontal = LocalCaptureHorizontal.current,
        )
    }

    private fun snapshot(content: @Composable BoxScope.() -> Unit) {
        composeTestRule.setContent {
            CaptureTheme {
                Box(Modifier.fillMaxSize().background(CaptureDesign.Black), content = content)
            }
        }
        composeTestRule.onRoot().captureRoboImage()
    }

    private fun registerComponentActivityRule(): TestRule = TestRule { base, _ ->
        object : Statement() {
            override fun evaluate() {
                val app = ApplicationProvider.getApplicationContext<Application>()
                Shadows.shadowOf(app.packageManager)
                    .addActivityIfNotPresent(ComponentName(app, ComponentActivity::class.java))
                base.evaluate()
            }
        }
    }
}
