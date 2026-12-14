package dev.cinematic.p0

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import dev.cinematic.p0.photoroll.PhotoRollActivity
import org.junit.Test
import java.io.File
import kotlin.math.roundToInt

/**
 * Synthetic face frames (no camera, no real faces): the mapped boxes are drawn at the mapped pixels with
 * the target emphasized. Real faces, the real sensor-to-view transform and the device are not verified here.
 */
class FaceFrameOverlayScreenshotTest {
    @Test fun syntheticFacesAreDrawnAtTheMappedPosition() {
        check(InstrumentationRegistry.getArguments().getString("isolated") == "true")
        val active = AeRectangle(0, 0, 4000, 3000)
        val target = DetectedFace(AeRectangle(400, 300, 800, 700), id = 1)
        val other = DetectedFace(AeRectangle(2000, 1000, 2400, 1400), id = 2)
        val state = FaceDetectionState(listOf(target, other), target, userSelected = false, basis = active, crop = null,
            observedAt = 0L, epoch = 1, active = active)
        // Portrait: sensor rotated 90 degrees clockwise at 1/4 scale into a 750x1000 view, 120 px below the top.
        val portrait = floatArrayOf(0f, -.25f, 750f, .25f, 0f, 0f, 0f, 0f, 1f)
        val boxes = FaceFrameMapping.boxes(state, portrait, 750f, 1000f, previewTop = 120f)
        check(boxes.size == 2 && boxes.last().selected)
        ActivityScenario.launch(PhotoRollActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.setContent { CaptureTheme {
                    Box(Modifier.fillMaxSize().background(CaptureDesign.Black)) {
                        FaceFrameOverlay(boxes, Modifier.fillMaxSize())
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
                    fun pixel(x: Float, y: Float) = bitmap.getPixel(content[0] + x.roundToInt(), content[1] + y.roundToInt())
                    val selected = boxes.last()
                    val quiet = boxes.first()
                    // Left edges carry the stroke; the box centres stay unpainted (frames, not fills).
                    val black = CaptureDesign.Black.toArgb()
                    val targetEdge = pixel(selected.left, (selected.top + selected.bottom) / 2)
                    val otherEdge = pixel(quiet.left, (quiet.top + quiet.bottom) / 2)
                    check(targetEdge != black) { "target edge" }
                    check(otherEdge != black) { "other edge" }
                    check(android.graphics.Color.red(targetEdge) > android.graphics.Color.red(otherEdge)) { "other is quieter than the target" }
                    check(pixel((selected.left + selected.right) / 2, (selected.top + selected.bottom) / 2) == CaptureDesign.Black.toArgb()) { "target centre" }
                    val directory = File(requireNotNull(InstrumentationRegistry.getArguments()
                        .getString("additionalTestOutputDir")), "face-frames").apply { mkdirs() }
                    File(directory, "01-portrait-synthetic.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
                } finally { bitmap.recycle() }
            }
        }
    }
}
