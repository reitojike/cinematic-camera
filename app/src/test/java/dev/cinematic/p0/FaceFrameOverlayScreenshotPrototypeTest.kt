package dev.cinematic.p0

import android.app.Application
import android.content.ComponentName
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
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

/**
 * Minimal Phase-1 prototype proving JVM screenshot record/verify works for Compose Canvas drawing
 * (`FaceFrameOverlay`) under the repository's AGP 9.5 / Gradle 9.9 / Kotlin 2.5 / JDK 25 build.
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [37], qualifiers = "w360dp-h480dp-xhdpi")
class FaceFrameOverlayScreenshotPrototypeTest {
    private val composeTestRule = createComposeRule()

    @get:Rule
    val ruleChain: RuleChain = RuleChain
        .outerRule(registerComponentActivityRule())
        .around(composeTestRule)

    @Test
    fun faceFrameOverlaySelectedAndUnselectedBoxes() {
        val boxes = listOf(
            FaceFrameBox(left = 80f, top = 120f, right = 280f, bottom = 340f, selected = false),
            FaceFrameBox(left = 360f, top = 260f, right = 620f, bottom = 580f, selected = true),
        )
        composeTestRule.setContent {
            CaptureTheme {
                Box(Modifier.size(360.dp, 480.dp).background(CaptureDesign.Black)) {
                    FaceFrameOverlay(boxes = boxes, modifier = Modifier.fillMaxSize())
                }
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
