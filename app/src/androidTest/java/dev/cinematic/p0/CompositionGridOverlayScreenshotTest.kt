package dev.cinematic.p0

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import dev.cinematic.p0.photoroll.PhotoRollActivity
import org.junit.Test
import java.io.File
import androidx.compose.ui.unit.dp

class CompositionGridOverlayScreenshotTest {
    @Test fun thirdsStayInsideImageAndBelowFaceFrame() {
        check(InstrumentationRegistry.getArguments().getString("isolated") == "true")
        val contentView = android.R.id.content
        ActivityScenario.launch(PhotoRollActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.setContent { CaptureTheme {
                    BoxWithConstraints(Modifier.fillMaxSize().background(CaptureDesign.Black)) {
                        CompositionGridOverlay(4 to 3, 0.dp, Modifier.fillMaxSize())
                        val x = (constraints.maxWidth / 3) + .5f
                        val y = constraints.maxHeight / 2f
                        FaceFrameOverlay(listOf(FaceFrameBox(x, y - 30, x + 60, y + 30, false)), Modifier.fillMaxSize())
                    }
                } }
            }
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            android.os.SystemClock.sleep(200)
            scenario.onActivity { activity ->
                val view = activity.window.decorView
                check(view.width > 0 && view.height > 0)
                val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
                try {
                    view.draw(Canvas(bitmap))
                    val content = IntArray(2).also { activity.findViewById<android.view.View>(android.R.id.content).getLocationInWindow(it) }
                    val root = activity.findViewById<android.view.View>(contentView)
                    val w = root.width
                    val h = root.height
                    val top = (h - w * .75f) / 2
                    check(top > 10)
                    fun pixel(x: Float, y: Float) = bitmap.getPixel(content[0] + x.toInt(), content[1] + y.toInt())
                    val black = CaptureDesign.Black.toArgb()
                    for (i in 1..2) {
                        val x = w * i / 3f
                        val y = top + w * i / 4f
                        check(pixel(x, top + 10) != black)
                        check(pixel(10f, y) != black)
                        check(pixel(x, top - 5) == black && pixel(x, h - top + 5) == black)
                    }
                    check(pixel(w / 2f, top + 10) == black)
                    val line = pixel(w / 3f, top + 10)
                    val crossing = pixel(w / 3f, h / 2f)
                    val expected = androidx.core.graphics.ColorUtils.compositeColors(
                        CaptureDesign.Muted.copy(alpha = .7f).toArgb(), line)
                    check(kotlin.math.abs(android.graphics.Color.red(crossing) - android.graphics.Color.red(expected)) <= 2)
                    check(pixel(w / 3f, h / 2f) != black)
                    val directory = File(requireNotNull(InstrumentationRegistry.getArguments()
                        .getString("additionalTestOutputDir")), "composition-grid").apply { mkdirs() }
                    File(directory, "01-portrait-synthetic.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
                } finally { bitmap.recycle() }
            }
        }
    }
}
