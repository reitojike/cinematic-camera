package dev.cinematic.p0

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import dev.cinematic.p0.photoroll.PhotoRollActivity
import org.junit.Test
import java.io.File
import kotlin.math.roundToInt

/**
 * Synthetic captures of the rear quick lens switch above a real exposure line, with the finder messages it
 * must coexist with. No camera, MediaStore, personal photos, or physical device.
 *
 * Pass conditions per case (all on the rendered bitmap): both labels draw inside their own segment, nothing
 * draws across the segment boundary, and a ring just outside the switch stays background-only (no glyph
 * overflow from the unclipped quarter turn and no overlap with the toast or the exposure line).
 */
class LensSwitchScreenshotTest {
    private data class Case(val width: Int, val pose: String, val angle: Float, val fontScale: Float, val state: String)

    private val choices = listOf(RearLensChoice("2", "超広角"), RearLensChoice("0", "広角"))

    @Test fun lensSwitchStaysWholeAndClearAcrossPosesAndFontScales() {
        check(InstrumentationRegistry.getArguments().getString("isolated") == "true")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val poses = listOf("portrait" to 0f, "landscape-left" to 90f, "landscape-right" to -90f)
        val states = listOf("normal", "front-none", "pending", "disabled", "toast")
        val cases = buildList {
            for (width in listOf(412, 360)) for ((pose, angle) in poses) for (scale in listOf(1f, 1.3f, 2f)) for (state in states)
                add(Case(width, pose, angle, scale, state))
        }
        val shown = mutableStateOf(cases.first())
        // Main-thread only. The coordinates are live: bounds are read from them per case instead of relying on a
        // positioning callback firing again for every case (it does not when a case leaves the layout unchanged,
        // e.g. the first case, which equals the initial composition).
        var composedCase: Case? = null
        var switchCoordinates: LayoutCoordinates? = null
        var lineCoordinates: LayoutCoordinates? = null
        val directory = File(requireNotNull(InstrumentationRegistry.getArguments()
            .getString("additionalTestOutputDir")), "lens-switch").apply { mkdirs() }
        val record = StringBuilder()
        val failures = mutableListOf<String>()
        // results.txt is written even when a case aborts, so the last recorded line points at the failing case.
        try { ActivityScenario.launch(PhotoRollActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.setContent { CaptureTheme {
                    val case = shown.value
                    SideEffect { composedCase = case }
                    val base = LocalDensity.current
                    CompositionLocalProvider(LocalDensity provides Density(base.density, case.fontScale),
                        LocalCaptureAngle provides case.angle, LocalCaptureHorizontal provides (case.angle != 0f)) {
                        Box(Modifier.fillMaxSize().background(CaptureDesign.Ink)) {
                            Column(Modifier.fillMaxHeight().width(case.width.dp).align(Alignment.TopCenter)) {
                                Box(Modifier.weight(1f).fillMaxWidth()) {
                                    val messages = when (case.state) {
                                        "toast" -> captureMessages(notice = captureRotationNotice(false))
                                        "pending" -> captureMessages(phase = lensSwitchPendingNotice(
                                            LensSwitchPending(2, "前面", "広角", "0"), bound = false))
                                        else -> ScreenMessages()
                                    }
                                    CaptureMessageOverlay(messages, false, {})
                                    val availability = when (case.state) {
                                        "pending" -> lensSwitchAvailability(LensSwitchAccess(false, true, RecordingStage.IDLE,
                                            false, PhotoStage.IDLE, false, false, CapturePanel.NONE), false)
                                        "disabled" -> lensSwitchAvailability(LensSwitchAccess(true, false, RecordingStage.RECORDING,
                                            false, PhotoStage.IDLE, false, false, CapturePanel.NONE), false)
                                        else -> ControlAvailability(true)
                                    }
                                    CaptureLensSwitch(choices,
                                        selectedId = when (case.state) { "front-none", "pending" -> "1"; "disabled" -> "0"; else -> "2" },
                                        pendingId = if (case.state == "pending") "0" else null,
                                        availability = availability, currentLabel = null, onSelect = {}, onUnavailable = {},
                                        modifier = Modifier.align(Alignment.BottomCenter)
                                            .padding(bottom = ExposureLineSpec.Height + LensSwitchSpec.BottomGap)
                                            .onGloballyPositioned { switchCoordinates = it })
                                    val items = listOf("SS" to "1/125", "ISO" to "3200", "EV" to "+0.3", "WB" to "AWB").map { (label, value) ->
                                        ControlValueItem(label, label, value, CaptureDesign.Text, true, label)
                                    }
                                    ControlValueLine(items, null, {}, case.angle, case.angle != 0f,
                                        Modifier.align(Alignment.BottomCenter).background(CaptureDesign.Black.copy(alpha = .5f))
                                            .onGloballyPositioned { lineCoordinates = it })
                                }
                                Spacer(Modifier.height(CaptureLayout.CAPTURE_RAIL.dp))
                            }
                        }
                    }
                } }
            }
            for (case in cases) {
                val name = "${case.width}dp-${case.pose}-fs${case.fontScale}-${case.state}"
                scenario.onActivity { shown.value = case }
                // Wait until this case's composition is applied and both measured nodes are placed.
                val deadline = android.os.SystemClock.uptimeMillis() + 5_000
                var ready = false
                while (true) {
                    instrumentation.waitForIdleSync()
                    scenario.onActivity {
                        ready = composedCase == case && switchCoordinates?.isAttached == true && lineCoordinates?.isAttached == true
                    }
                    if (ready) break
                    check(android.os.SystemClock.uptimeMillis() < deadline) {
                        "$name: not settled (composed=${composedCase == case}, switch=${switchCoordinates?.isAttached}, " +
                            "line=${lineCoordinates?.isAttached})"
                    }
                    android.os.SystemClock.sleep(50)
                }
                android.os.SystemClock.sleep(300) // rotation is fixed per case; no animation runs here
                scenario.onActivity { activity ->
                    val view = activity.window.decorView
                    check(view.width > 0 && view.height > 0) { "$name: empty window" }
                    val density = activity.resources.displayMetrics.density
                    val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
                    try {
                        view.draw(Canvas(bitmap))
                        // Read after drawing so the bounds describe the same layout that produced these pixels.
                        val switch = requireNotNull(switchCoordinates) { "$name: switch not placed" }.boundsInWindow()
                        val line = requireNotNull(lineCoordinates) { "$name: exposure line not placed" }.boundsInWindow()
                        File(directory, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
                        val problems = inspect(bitmap, switch, line, density)
                        record.append("$name viewport=${case.width}x${(view.height / density).roundToInt()}dp " +
                            "switch=${switch.width / density}x${switch.height / density}dp " +
                            "gapToLine=${(line.top - switch.bottom) / density}dp ${if (problems.isEmpty()) "OK" else problems.joinToString()}\n")
                        if (problems.isNotEmpty()) failures += "$name: ${problems.joinToString()}"
                    } finally { bitmap.recycle() }
                }
            }
        } } finally { File(directory, "results.txt").writeText(record.toString()) }
        check(failures.isEmpty()) { failures.joinToString("\n") }
    }

    private fun ink(pixel: Int) = maxOf(android.graphics.Color.red(pixel), android.graphics.Color.green(pixel),
        android.graphics.Color.blue(pixel)) > 40

    private fun inspect(bitmap: Bitmap, switch: Rect, line: Rect, density: Float): List<String> {
        val problems = mutableListOf<String>()
        val left = switch.left.roundToInt(); val right = switch.right.roundToInt()
        val top = switch.top.roundToInt(); val bottom = switch.bottom.roundToInt()
        if (kotlin.math.abs(switch.width - 128 * density) > 2 || kotlin.math.abs(switch.height - 48 * density) > 2) problems += "size"
        if (line.top - switch.bottom < 8 * density - 2) problems += "line-gap"
        // Each label must actually draw in its own half.
        val middle = (left + right) / 2
        fun inkCount(x0: Int, x1: Int) = (top until bottom).sumOf { y -> (x0 until x1).count { x -> ink(bitmap.getPixel(x, y)) } }
        if (inkCount(left, middle) < 20) problems += "first-label-missing"
        if (inkCount(middle, right) < 20) problems += "second-label-missing"
        // Nothing may cross the segment boundary (labels touching or overlapping each other).
        if ((top until bottom).any { y -> (middle - 1..middle + 1).any { x -> ink(bitmap.getPixel(x, y)) } }) problems += "boundary-crossed"
        // A 6px ring outside the switch stays background: no overflow, no toast/line overlap.
        val ring = 6
        for (y in (top - ring).coerceAtLeast(0) until (bottom + ring).coerceAtMost(bitmap.height)) {
            for (x in (left - ring).coerceAtLeast(0) until (right + ring).coerceAtMost(bitmap.width)) {
                if (x in left until right && y in top until bottom) continue
                if (ink(bitmap.getPixel(x, y))) { problems += "ring-ink@$x,$y"; return problems }
            }
        }
        return problems
    }
}
