package dev.cinematic.p0.photoroll

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.Surface
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect as ComposeRect
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import dev.cinematic.p0.CaptureTheme
import dev.cinematic.p0.photoedit.PhotoAdjustmentPolicy
import dev.cinematic.p0.rawcapture.OriginalFingerprint
import dev.cinematic.p0.rawcapture.OriginalGrant
import dev.cinematic.p0.rawcapture.SharedOriginalReference
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

/** #451: real editor composable with synthetic images and callbacks, never an export owner. */
class DevelopCompactAccessibilityAndroidTest {
    @get:Rule val fixture = SyntheticFixtureRule()

    @Test fun shortViewportAtSystemDoubleFontReachesSaveAndComparison() {
        val arguments = InstrumentationRegistry.getArguments()
        assumeTrue(arguments.getString("developCompact451") == "true")
        check(arguments.getString("isolated") == "true")
        check(Build.HARDWARE in setOf("ranchu", "goldfish"))
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        // Use the Android Gradle Plugin's connected-test output channel, not a guessed shell path.
        val output = File(requireNotNull(arguments.getString("additionalTestOutputDir")) {
            "Run through connectedDebugAndroidTest with its managed additional-test-output channel"
        }, "develop-451")
        check(output.isDirectory || output.mkdirs())
        val saved = AtomicInteger()
        val configuration = AtomicReference<Triple<Float, Float, Float>>()
        val shown = requireNotNull(DevelopStrengthEditor.empty(PhotoAdjustmentPolicy.defaults).bind(
            SharedOriginalReference("content://fixture/develop-451",
                OriginalFingerprint(100, "a".repeat(64)), OriginalGrant.USER_SELECTED)))
        val editor = shown.shown(shown.ticket, shown.requestedValues)
        fun runSettingsCommand(command: String): String = ParcelFileDescriptor.AutoCloseInputStream(
            instrumentation.uiAutomation.executeShellCommand(command)
        ).bufferedReader().use { it.readText().trim() }
        fun readFontScale(): String? = runSettingsCommand("settings get system font_scale")
            .takeUnless { it.isEmpty() || it == "null" }
            ?.also { check(it.toFloatOrNull() != null) { "Could not read system font_scale: $it" } }
        val originalFontScale = readFontScale()
        val current = Bitmap.createBitmap(480, 640, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLUE) }
        val before = Bitmap.createBitmap(480, 640, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.GRAY) }
        val saveState = mutableStateOf(DevelopMessageState(PhotoRollPhase.DISPLAYED, PhotoRollSavePhase.READY))
        fixture.content = {
            CaptureTheme {
                Surface(Modifier.fillMaxSize()) {
                    BoxWithConstraints(Modifier.fillMaxSize().safeDrawingPadding()) {
                        val available = maxWidth to maxHeight
                        check(available.first >= 360.dp && available.second >= 480.dp)
                        Box(Modifier.requiredSize(360.dp, 480.dp)) {
                            BoxWithConstraints(Modifier.fillMaxSize()) {
                                configuration.set(Triple(maxWidth.value, maxHeight.value, LocalDensity.current.fontScale))
                                val state = saveState.value
                                PhotoRollDevelopView(
                                    name = "SYNTHETIC.dng", mode = PhotoRollPreviewMode.MANUAL_DEVELOP,
                                    state = editor, readState = { editor }, phase = PhotoRollPhase.DISPLAYED,
                                    stage = null, message = null, preview = current, comparison = before,
                                    comparisonLabel = "合成比較", foreground = true,
                                    savePhase = requireNotNull(state.savePhase), savePending = state.saving,
                                    saveEnabled = !state.saving, beginEnabled = !state.saving, save = { saved.incrementAndGet() },
                                    begin = {}, back = {}, retry = {}, change = { _, _, _ -> },
                                    reset = {}, apply = {}, cancel = {}, close = {},
                                    modifier = Modifier.fillMaxSize(),
                                    productMessages = developMessages(state, emptyList()),
                                    productSave = developSavePresentation(state),
                                    info = {},
                                )
                            }
                        }
                    }
                }
            }
        }
        fun settle() {
            instrumentation.waitForIdleSync()
            fixture.automation.clearCache()
        }
        fun bounds(node: AccessibilityNodeInfo) = Rect().also(node::getBoundsInScreen)
        fun matching(label: String): List<AccessibilityNodeInfo> {
            val found = mutableListOf<AccessibilityNodeInfo>()
            fun visit(node: AccessibilityNodeInfo?) {
                if (node == null) return
                if (node.isVisibleToUser && !bounds(node).isEmpty &&
                    (node.text?.toString() == label || node.contentDescription?.toString() == label)) found += node
                for (i in 0 until node.childCount) visit(node.getChild(i))
            }
            visit(fixture.fixtureRoot())
            return found
        }
        fun awaitMatch(label: String, predicate: (AccessibilityNodeInfo) -> Boolean = { true }): AccessibilityNodeInfo {
            repeat(60) {
                settle()
                val matches = matching(label).filter(predicate)
                if (matches.size == 1 && matches.single().refresh()) return matches.single()
                SystemClock.sleep(100)
            }
            error("No unique visible fixture node: $label")
        }
        // ボタンにマージされる前の Text ノードから、現在の制約での文字レイアウトを取得する。
        fun awaitTextLayout(
            scenario: ActivityScenario<PhotoRollActivity>,
            label: String,
            within: (SemanticsNode) -> Boolean,
        ): TextLayoutResult {
            var matchCount = 0
            repeat(60) {
                settle()
                var textLayout: TextLayoutResult? = null
                scenario.onActivity { activity ->
                    matchCount = 0
                    fun visitSemantics(node: SemanticsNode) {
                        val hasLabel = node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == label } == true
                        if (hasLabel &&
                            generateSequence(node.parent) { it.parent }.take(4)
                                .any(within)
                        ) {
                            matchCount++
                            val action = node.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action
                            val results = mutableListOf<TextLayoutResult>()
                            if (action?.invoke(results) == true) textLayout = results.singleOrNull()
                        }
                        node.children.forEach(::visitSemantics)
                    }
                    fun visitView(view: View) {
                        if (view is ViewRootForTest) {
                            visitSemantics(view.semanticsOwner.unmergedRootSemanticsNode)
                        }
                        if (view is ViewGroup) {
                            for (index in 0 until view.childCount) visitView(view.getChildAt(index))
                        }
                    }
                    visitView(activity.window.decorView)
                }
                if (matchCount == 1) textLayout?.let { return it }
                SystemClock.sleep(100)
            }
            error("No unique Text layout: $label (last match count=$matchCount)")
        }
        fun actionNode(start: AccessibilityNodeInfo): AccessibilityNodeInfo {
            var node = start
            while (!node.isClickable) node = requireNotNull(node.parent)
            return node
        }
        fun clickNode(start: AccessibilityNodeInfo) {
            val node = actionNode(start)
            assertTrue(node.isVisibleToUser && node.isEnabled)
            assertTrue(node.performAction(AccessibilityNodeInfo.ACTION_CLICK))
            settle()
        }
        // Samples only the visible image viewport, mapped from screen to the captured decor.
        // Nine rows by nine columns; at least 12 interior hits and at most 2 opposite hits.
        fun verifyPreviewColor(scenario: ActivityScenario<PhotoRollActivity>, expected: Int, other: Int) {
            val viewport = bounds(awaitMatch("現像画像の表示領域"))
            val offset = IntArray(2)
            scenario.onActivity { it.window.decorView.getLocationOnScreen(offset) }
            viewport.offset(-offset[0], -offset[1])
            val shot = fixture.captureSoftware()
            try {
                check(viewport.intersect(0, 0, shot.width, shot.height))
                check(viewport.width() >= 36 && viewport.height() >= 36)
                var expectedHits = 0
                var otherHits = 0
                for (y in 1..9) for (x in 1..9) {
                    val color = shot.getPixel(viewport.left + x * viewport.width() / 10,
                        viewport.top + y * viewport.height() / 10)
                    if (color == expected) expectedHits++
                    if (color == other) otherHits++
                }
                assertTrue("Synthetic preview colors expected=$expectedHits opposite=$otherHits of 81",
                    expectedHits >= 12 && otherHits <= 2)
            } finally { shot.recycle() }
        }
        fun capturePng(name: String) {
            val shot = fixture.captureSoftware()
            try {
                File(output, "$name.png").outputStream().use {
                    check(shot.compress(Bitmap.CompressFormat.PNG, 100, it))
                }
            } finally { shot.recycle() }
        }
        fun retainFailureImage(failure: Throwable) {
            // Still inside ActivityScenario.use; do not lose this frame if a selector disappears.
            // Capture only the known fixture's View tree, never the desktop or system display.
            if (configuration.get() != Triple(360f, 480f, 2f)) return
            try { capturePng("360x480-font2-failure") }
            catch (captureFailure: Exception) { failure.addSuppressed(captureFailure) }
            catch (captureFailure: AssertionError) { failure.addSuppressed(captureFailure) }
        }
        // システム文字サイズ2倍が前提の試験なので、端末の状態に依存しないよう起動前に設定し、終了後に元へ戻す。
        var testFailure: Throwable? = null
        try {
            runSettingsCommand("settings put system font_scale 2.0")
            check(readFontScale()?.toFloatOrNull() == 2f) { "Could not set system font_scale to 2.0" }
            ActivityScenario.launch(PhotoRollActivity::class.java).use { scenario ->
                try {
                    val fontScaleDeadline = SystemClock.uptimeMillis() + 10_000L
                    var fontScale = 0f
                    do {
                        scenario.onActivity { fontScale = it.resources.configuration.fontScale }
                        if (fontScale == 2f || SystemClock.uptimeMillis() >= fontScaleDeadline) break
                        SystemClock.sleep(100)
                    } while (true)
                    assertEquals(2f, fontScale, 0.001f)
                    val viewport = awaitMatch("現像画像の表示領域")
                    assertEquals(Triple(360f, 480f, 2f), configuration.get())
                    capturePng("360x480-font2-initial")
                    // Defer comparison color assertions until after independently exercising save.
                    var initialBlueFailure: Throwable? = null
                    try { verifyPreviewColor(scenario, Color.BLUE, Color.GRAY) }
                    catch (failure: AssertionError) { initialBlueFailure = failure }
                    catch (failure: IllegalStateException) { initialBlueFailure = failure }
                    var outer = requireNotNull(viewport.parent)
                    while (!outer.isScrollable) outer = requireNotNull(outer.parent)
                    var strengthSeen = matching("強さ").isNotEmpty()
                    fun findScrollableNode(root: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
                        val found = mutableListOf<AccessibilityNodeInfo>()
                        fun visit(node: AccessibilityNodeInfo?) {
                            if (node == null) return
                            if (node.isVisibleToUser && node.isScrollable && !bounds(node).isEmpty) {
                                found += node
                            }
                            for (i in 0 until node.childCount) visit(node.getChild(i))
                        }
                        visit(root)
                        return found.singleOrNull()
                    }
                    fun refreshOuter(): Boolean {
                        // Reacquire the scroll container when the live preview is visible.
                        matching("現像画像の表示領域").singleOrNull()?.parent?.let { nearest ->
                            var parent = nearest
                            while (!parent.isScrollable) parent = requireNotNull(parent.parent)
                            outer = parent
                        }
                        if (outer.refresh()) return true
                        val reacquired = findScrollableNode(fixture.fixtureRoot()) ?: return false
                        outer = reacquired
                        return outer.refresh()
                    }
                    fun scrollForward(): Boolean {
                        val scrolled = refreshOuter() && outer.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
                        if (scrolled) {
                            SystemClock.sleep(250)
                        }
                        settle()
                        strengthSeen = strengthSeen || matching("強さ").isNotEmpty()
                        return scrolled
                    }
                    fun awaitFooter(
                        label: String,
                        predicate: (AccessibilityNodeInfo) -> Boolean = { true },
                    ): AccessibilityNodeInfo {
                        repeat(60) { attempt ->
                            settle()
                            val node = matching(label).filter(predicate).singleOrNull()
                            if (node != null && node.refresh() && node.isVisibleToUser && predicate(node)) return node
                            if (attempt % 5 == 0 && node == null) scrollForward()
                            SystemClock.sleep(100)
                        }
                        error("No unique visible footer node: $label")
                    }
                    fun awaitDisplay() = awaitFooter("表示")
                    fun awaitCompare(): AccessibilityNodeInfo {
                        awaitDisplay()
                        return awaitFooter("比較") { candidate ->
                            matching("表示").singleOrNull()?.let { display ->
                                val displayY = bounds(display).centerY()
                                displayY in bounds(candidate).top until bounds(candidate).bottom
                            } == true
                        }
                    }
                    // Compose exposes selected Button nodes as checked in Android accessibility.
                    fun selected(node: AccessibilityNodeInfo) = actionNode(node).let {
                        it.isSelected || (it.isCheckable && it.isChecked)
                    }

                    fun assertSelection(comparing: Boolean) {
                        assertEquals("比較 selected", comparing, selected(awaitCompare()))
                        assertEquals("表示 selected", !comparing, selected(awaitDisplay()))
                    }
                    fun verifyColorFromTop(expected: Int, other: Int) {
                        // Scroll to the start so both color checks sample the same viewport.
                        for (attempt in 0 until 12) {
                            check(refreshOuter())
                            if (!outer.performAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)) break
                            SystemClock.sleep(250)
                            settle()
                        }
                        val deadline = SystemClock.uptimeMillis() + 3_000L
                        while (true) {
                            try {
                                verifyPreviewColor(scenario, expected, other)
                                return
                            } catch (failure: AssertionError) {
                                if (SystemClock.uptimeMillis() >= deadline) throw failure
                                SystemClock.sleep(100)
                            }
                        }
                    }
                    awaitDisplay()
                    capturePng("360x480-font2-after-scroll")
                    assertTrue("Strength row is reachable during real outer scrolling", strengthSeen)
                    clickNode(awaitFooter("JPEGを保存"))
                    assertEquals(1, saved.get())
                    val switchLabelLayouts = listOf("表示", "比較").map { label ->
                        label to awaitTextLayout(scenario, label) { SemanticsProperties.Selected in it.config }
                    }
                    assertSelection(comparing = false)
                    clickNode(awaitCompare())
                    assertSelection(comparing = true)
                    initialBlueFailure?.let { throw it }
                    verifyColorFromTop(Color.GRAY, Color.BLUE)
                    capturePng("360x480-font2-comparison")

                    clickNode(awaitDisplay())
                    assertSelection(comparing = false)
                    verifyColorFromTop(Color.BLUE, Color.GRAY)
                    capturePng("360x480-font2-display-return")

                    val checks = File(output, "360x480-font2-checks.txt")
                    checks.writeText(
                        "viewportDp=360x480\nfontScale=2.0\nouterScrollReachedSave=true\ncomparisonPixels=blue-to-gray-to-blue\ncomparisonSelection=false-to-true-to-false\n",
                    )
                    scenario.onActivity {
                        saveState.value = saveState.value.copy(
                            savePhase = PhotoRollSavePhase.UNCONFIRMED, saving = true, rechecking = true,
                        )
                    }
                    fun assertSaveLabel(label: String, description: String) {
                        val layout = awaitTextLayout(scenario, label) {
                            it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(description) == true
                        }
                        val input = layout.layoutInput
                        val oneLineWidth = layout.multiParagraph.maxIntrinsicWidth
                        val availableWidth = minOf(layout.size.width, input.constraints.maxWidth)
                        val lastCharRight = if (input.text.length > 0 && layout.lineCount > 0) {
                            layout.getBoundingBox(input.text.length - 1).right
                        } else {
                            null
                        }
                        val measurements = buildString {
                            appendLine("$label.lineCount=${layout.lineCount}")
                            appendLine("$label.sizeWidthPx=${layout.size.width}")
                            appendLine("$label.constraintsMaxWidthPx=${input.constraints.maxWidth}")
                            appendLine("$label.maxIntrinsicWidthPx=$oneLineWidth")
                            appendLine("$label.assertAvailableWidthPx=$availableWidth")
                            appendLine("$label.lastCharRightPx=$lastCharRight")
                            appendLine("$label.didOverflowWidth=${layout.didOverflowWidth}")
                            appendLine("$label.didOverflowHeight=${layout.didOverflowHeight}")
                            appendLine("$label.hasVisualOverflow=${layout.hasVisualOverflow}")
                        }
                        checks.appendText(measurements)
                        assertEquals("Complete save action label: $label\n$measurements", label, input.text.text)
                        assertEquals("Save action label fits one line: $label\n$measurements", 1, layout.lineCount)
                        assertTrue("Full save action label fits: $label\n$measurements", oneLineWidth <= availableWidth)
                        assertTrue(
                            "Last character fits: $label\n$measurements",
                            lastCharRight != null && lastCharRight <= layout.size.width,
                        )
                        assertFalse("Save action label overflows vertically: $label\n$measurements", layout.didOverflowHeight)
                    }
                    fun formatRect(rect: Rect) = "${rect.left},${rect.top},${rect.right},${rect.bottom}"
                    fun actionName(action: AccessibilityNodeInfo.AccessibilityAction): String {
                        val base = when (action.id) {
                            AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK.id -> "ACTION_CLICK"
                            AccessibilityNodeInfo.AccessibilityAction.ACTION_LONG_CLICK.id -> "ACTION_LONG_CLICK"
                            AccessibilityNodeInfo.AccessibilityAction.ACTION_FOCUS.id -> "ACTION_FOCUS"
                            AccessibilityNodeInfo.AccessibilityAction.ACTION_CLEAR_FOCUS.id -> "ACTION_CLEAR_FOCUS"
                            AccessibilityNodeInfo.AccessibilityAction.ACTION_SELECT.id -> "ACTION_SELECT"
                            AccessibilityNodeInfo.AccessibilityAction.ACTION_CLEAR_SELECTION.id -> "ACTION_CLEAR_SELECTION"
                            AccessibilityNodeInfo.AccessibilityAction.ACTION_ACCESSIBILITY_FOCUS.id -> "ACTION_ACCESSIBILITY_FOCUS"
                            AccessibilityNodeInfo.AccessibilityAction.ACTION_CLEAR_ACCESSIBILITY_FOCUS.id -> "ACTION_CLEAR_ACCESSIBILITY_FOCUS"
                            AccessibilityNodeInfo.AccessibilityAction.ACTION_SHOW_ON_SCREEN.id -> "ACTION_SHOW_ON_SCREEN"
                            AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD.id -> "ACTION_SCROLL_FORWARD"
                            AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD.id -> "ACTION_SCROLL_BACKWARD"
                            else -> "ACTION_${action.id}"
                        }
                        return action.label?.let { "$base($it)" } ?: base
                    }
                    fun matchingIgnoringVisibility(label: String): List<AccessibilityNodeInfo> {
                        val found = mutableListOf<AccessibilityNodeInfo>()
                        fun visit(node: AccessibilityNodeInfo?) {
                            if (node == null) return
                            if (node.text?.toString() == label || node.contentDescription?.toString() == label) {
                                found += node
                            }
                            for (i in 0 until node.childCount) visit(node.getChild(i))
                        }
                        visit(fixture.fixtureRoot())
                        return found
                    }
                    data class ComposeSaveSemantics(
                        val stateDescription: String?,
                        val hasOnClick: Boolean,
                        val hasDisabled: Boolean,
                        val role: Role?,
                        val boundsInRoot: ComposeRect,
                    )
                    fun inspectComposeSemantics(description: String): List<ComposeSaveSemantics> {
                        val entries = mutableListOf<ComposeSaveSemantics>()
                        scenario.onActivity { activity ->
                            fun visitSemantics(node: SemanticsNode) {
                                val descriptions = node.config.getOrNull(SemanticsProperties.ContentDescription)
                                if (descriptions?.contains(description) == true) {
                                    entries += ComposeSaveSemantics(
                                        stateDescription = node.config.getOrNull(SemanticsProperties.StateDescription),
                                        hasOnClick = SemanticsActions.OnClick in node.config,
                                        hasDisabled = SemanticsProperties.Disabled in node.config,
                                        role = node.config.getOrNull(SemanticsProperties.Role),
                                        boundsInRoot = node.boundsInRoot,
                                    )
                                }
                                node.children.forEach(::visitSemantics)
                            }
                            fun visitView(view: View) {
                                if (view is ViewRootForTest) {
                                    visitSemantics(view.semanticsOwner.rootSemanticsNode)
                                }
                                if (view is ViewGroup) {
                                    for (index in 0 until view.childCount) visitView(view.getChildAt(index))
                                }
                            }
                            visitView(activity.window.decorView)
                        }
                        return entries
                    }
                    fun composeSemanticsReport(prefix: String, entries: List<ComposeSaveSemantics>) = buildString {
                        appendLine("$prefix.composeSemantics.matchCount=${entries.size}")
                        entries.forEachIndexed { index, entry ->
                            val key = "$prefix.composeSemantics.$index"
                            val rect = entry.boundsInRoot
                            appendLine("$key.hasDisabled=${entry.hasDisabled}")
                            appendLine("$key.hasOnClick=${entry.hasOnClick}")
                            appendLine("$key.stateDescription=${entry.stateDescription}")
                            appendLine("$key.role=${entry.role}")
                            appendLine("$key.boundsInRoot=${rect.left},${rect.top},${rect.right},${rect.bottom}")
                        }
                    }
                    // AVD 実測では AccessibilityNodeInfo の stateDescription と enabled が
                    // Compose セマンティクスと乖離したため、状態と有効性は Compose 側で照合する。
                    fun awaitComposeSaveSemantics(
                        prefix: String,
                        description: String,
                        expectedStateDescription: String,
                        requireEnabledClick: Boolean = false,
                    ) {
                        val deadline = SystemClock.uptimeMillis() + 6_000L
                        do {
                            settle()
                            val entries = inspectComposeSemantics(description)
                            val entry = entries.singleOrNull()
                            if (entry?.stateDescription == expectedStateDescription &&
                                (!requireEnabledClick || (entry.hasOnClick && !entry.hasDisabled))
                            ) {
                                checks.appendText(buildString {
                                    appendLine("$prefix.composeStateDescription=${entry.stateDescription}")
                                    appendLine("$prefix.composeHasOnClick=${entry.hasOnClick}")
                                    appendLine("$prefix.composeHasDisabled=${entry.hasDisabled}")
                                })
                                return
                            }
                            if (SystemClock.uptimeMillis() >= deadline) {
                                val report = composeSemanticsReport(prefix, entries)
                                checks.appendText(report)
                                error(
                                    "Compose save semantics mismatch for $description: " +
                                        "expected stateDescription=$expectedStateDescription, " +
                                        "requireEnabledClick=$requireEnabledClick\n$report",
                                )
                            }
                            SystemClock.sleep(100)
                        } while (true)
                    }
                    data class CandidateSnapshot(
                        val index: Int,
                        val bounds: Rect,
                        val enabled: Boolean,
                        val clickable: Boolean,
                        val hasClickAction: Boolean,
                        val actions: List<String>,
                        val stateDescription: String?,
                        val contentDescription: String?,
                        val text: String?,
                        val className: String?,
                    )
                    data class SelectedFooter(
                        val candidate: CandidateSnapshot,
                        val fixtureRootBounds: Rect?,
                        val scrollViewportBounds: Rect?,
                        val report: String,
                    )
                    var displayDensity = 1f
                    scenario.onActivity { displayDensity = it.resources.displayMetrics.density }
                    val minSaveButtonHeightPx = (70f * displayDensity).toInt()
                    fun currentScrollViewportBounds(): Rect? =
                        if (refreshOuter()) bounds(outer).takeUnless { it.isEmpty } else null
                    // !isEnabled 等の条件で絞る前に可視候補を収集し、0件時の切り分け材料も残す。
                    fun awaitFooterCandidates(
                        prefix: String,
                        description: String,
                        fallbackLabels: List<String>,
                    ): List<AccessibilityNodeInfo> {
                        repeat(60) { attempt ->
                            settle()
                            var visible = matching(description).filter {
                                it.refresh() && it.isVisibleToUser && !bounds(it).isEmpty
                            }
                            if (visible.isNotEmpty()) {
                                // 下端で一部だけ見えている場合は、可能なら下端まで送って全体を表示する。
                                var extraScrolls = 0
                                while (extraScrolls < 3) {
                                    val viewportBounds = currentScrollViewportBounds()
                                    val fullyReachable = visible.any { node ->
                                        val rect = bounds(node)
                                        rect.height() >= minSaveButtonHeightPx &&
                                            (viewportBounds == null || viewportBounds.contains(rect.centerX(), rect.centerY()))
                                    }
                                    if (fullyReachable) break
                                    if (!scrollForward()) break
                                    extraScrolls++
                                    val afterScroll = matching(description).filter {
                                        it.refresh() && it.isVisibleToUser && !bounds(it).isEmpty
                                    }
                                    if (afterScroll.isNotEmpty()) visible = afterScroll
                                }
                                return visible
                            }
                            if (attempt % 5 == 0) scrollForward()
                            SystemClock.sleep(100)
                        }
                        val rootBounds = fixture.fixtureRoot()?.let(::bounds)
                        val scrollViewportBounds = currentScrollViewportBounds()
                        val anyMatches = matchingIgnoringVisibility(description)
                        val diagnostics = buildString {
                            appendLine("$prefix.candidates.count=0")
                            appendLine("$prefix.fixtureRootBounds=${rootBounds?.let(::formatRect)}")
                            appendLine("$prefix.scrollViewportBounds=${scrollViewportBounds?.let(::formatRect)}")
                            append(composeSemanticsReport(prefix, inspectComposeSemantics(description)))
                            appendLine("$prefix.ignoringVisibility.count=${anyMatches.size}")
                            anyMatches.forEachIndexed { index, node ->
                                val rect = bounds(node)
                                appendLine(
                                    "$prefix.ignoringVisibility.$index=bounds:${formatRect(rect)}," +
                                        "visible:${node.isVisibleToUser},enabled:${node.isEnabled}," +
                                        "clickable:${node.isClickable},stateDescription:${node.stateDescription}",
                                )
                            }
                            fallbackLabels.forEach { fallback ->
                                appendLine("$prefix.fallback.$fallback.visibleCount=${matching(fallback).size}")
                            }
                        }
                        checks.appendText(diagnostics)
                        error("No visible footer candidates: $description\n$diagnostics")
                    }
                    fun recordAndSelectFooterCandidate(
                        prefix: String,
                        description: String,
                        expectedStateDescription: String,
                        candidates: List<AccessibilityNodeInfo>,
                    ): SelectedFooter {
                        val rootBounds = fixture.fixtureRoot()?.let(::bounds)
                        val scrollViewportBounds = currentScrollViewportBounds()
                        val snapshots = candidates.mapIndexed { index, node ->
                            val rect = bounds(node)
                            val actions = node.actionList.map(::actionName)
                            CandidateSnapshot(
                                index = index,
                                bounds = rect,
                                enabled = node.isEnabled,
                                clickable = node.isClickable,
                                hasClickAction = node.actionList.any {
                                    it.id == AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK.id
                                },
                                actions = actions,
                                stateDescription = node.stateDescription?.toString(),
                                contentDescription = node.contentDescription?.toString(),
                                text = node.text?.toString(),
                                className = node.className?.toString(),
                            )
                        }
                        val narrowingTrace = mutableListOf<String>()
                        var selectionReason: String? = null
                        var pool = snapshots
                        if (snapshots.size == 1) {
                            selectionReason = "unique-visible-candidate"
                        } else {
                            val stateMatchCount = snapshots.count { it.stateDescription == expectedStateDescription }
                            narrowingTrace += "stateDescription($expectedStateDescription):$stateMatchCount-matches(diagnostic)"
                            if (pool.size > 1) {
                                val cancel = matching("取消").singleOrNull()
                                if (cancel != null) {
                                    val cancelY = bounds(cancel).centerY()
                                    val byCancelRow = pool.filter { cancelY in it.bounds.top until it.bounds.bottom }
                                    if (byCancelRow.isNotEmpty()) {
                                        narrowingTrace += "cancelRowY($cancelY):${pool.size}->${byCancelRow.size}"
                                        pool = byCancelRow
                                        if (pool.size == 1) {
                                            selectionReason = "narrowed-by-cancel-row-y-alignment"
                                        }
                                    } else {
                                        narrowingTrace += "cancelRowY($cancelY):0-matches"
                                    }
                                } else {
                                    narrowingTrace += "cancelRowY:no-unique-cancel-node"
                                }
                            }
                            if (pool.size > 1) {
                                val byContentDesc = pool.filter { it.contentDescription == description }
                                if (byContentDesc.isNotEmpty()) {
                                    narrowingTrace += "contentDescription:${pool.size}->${byContentDesc.size}"
                                    pool = byContentDesc
                                    if (pool.size == 1) {
                                        selectionReason = "narrowed-by-contentDescription"
                                    }
                                } else {
                                    narrowingTrace += "contentDescription:0-matches"
                                }
                            }
                            if (pool.size > 1) {
                                val byButtonRole = pool.filter { it.className == "android.widget.Button" }
                                if (byButtonRole.isNotEmpty()) {
                                    narrowingTrace += "buttonRole:${pool.size}->${byButtonRole.size}"
                                    pool = byButtonRole
                                    if (pool.size == 1) {
                                        selectionReason = "narrowed-by-button-role"
                                    }
                                } else {
                                    narrowingTrace += "buttonRole:0-matches"
                                }
                            }
                        }
                        val selected = if (pool.size == 1) pool.single() else null
                        val report = buildString {
                            appendLine("$prefix.fixtureRootBounds=${rootBounds?.let(::formatRect)}")
                            appendLine("$prefix.scrollViewportBounds=${scrollViewportBounds?.let(::formatRect)}")
                            append(composeSemanticsReport(prefix, inspectComposeSemantics(description)))
                            appendLine("$prefix.candidates.count=${snapshots.size}")
                            appendLine("$prefix.candidates.disabledCount=${snapshots.count { !it.enabled }}")
                            for (candidate in snapshots) {
                                appendLine("$prefix.candidate.${candidate.index}.bounds=${formatRect(candidate.bounds)}")
                                appendLine("$prefix.candidate.${candidate.index}.sizePx=${candidate.bounds.width()}x${candidate.bounds.height()}")
                                appendLine("$prefix.candidate.${candidate.index}.centerPx=${candidate.bounds.centerX()},${candidate.bounds.centerY()}")
                                appendLine("$prefix.candidate.${candidate.index}.enabled=${candidate.enabled}")
                                appendLine("$prefix.candidate.${candidate.index}.clickable=${candidate.clickable}")
                                appendLine("$prefix.candidate.${candidate.index}.hasClickAction=${candidate.hasClickAction}")
                                appendLine("$prefix.candidate.${candidate.index}.actions=${candidate.actions.joinToString(",", "[", "]")}")
                                appendLine("$prefix.candidate.${candidate.index}.stateDescription=${candidate.stateDescription}")
                                appendLine("$prefix.candidate.${candidate.index}.contentDescription=${candidate.contentDescription}")
                                appendLine("$prefix.candidate.${candidate.index}.text=${candidate.text}")
                                appendLine("$prefix.candidate.${candidate.index}.className=${candidate.className}")
                            }
                            if (narrowingTrace.isNotEmpty()) {
                                appendLine("$prefix.narrowingTrace=${narrowingTrace.joinToString(";")}")
                            }
                            appendLine("$prefix.selectionReason=${selectionReason ?: "ambiguous(${pool.size})"}")
                            appendLine("$prefix.selectedIndex=${selected?.index ?: -1}")
                        }
                        checks.appendText(report)
                        checkNotNull(selected) {
                            "Could not uniquely select visible footer node: $description\n$report"
                        }
                        return SelectedFooter(selected, rootBounds, scrollViewportBounds, report)
                    }

                    val recheckingDescription = "保存結果を確認中"
                    awaitFooterCandidates(
                        prefix = "rechecking",
                        description = recheckingDescription,
                        fallbackLabels = listOf("確認中", "保存照合中", "JPEGを保存", "表示"),
                    )
                    assertSaveLabel("確認中", recheckingDescription)
                    // !isEnabled で絞る前の候補情報を記録し、同じ表示位置への実タップ前後の保存コールバック増分で判定する。
                    val recheckingCandidates = awaitFooterCandidates(
                        prefix = "rechecking",
                        description = recheckingDescription,
                        fallbackLabels = listOf("確認中", "保存照合中", "JPEGを保存", "表示"),
                    )
                    val rechecking = recordAndSelectFooterCandidate(
                        prefix = "rechecking",
                        description = recheckingDescription,
                        expectedStateDescription = "保存照合中",
                        candidates = recheckingCandidates,
                    )
                    awaitComposeSaveSemantics("rechecking", recheckingDescription, "保存照合中")
                    val hit = rechecking.candidate.bounds
                    assertFalse("Rechecking bounds must not be empty\n${rechecking.report}", hit.isEmpty)
                    assertTrue(
                        "Rechecking tap point must be inside fixture root\n${rechecking.report}",
                        rechecking.fixtureRootBounds?.contains(hit.centerX(), hit.centerY()) == true,
                    )
                    assertTrue(
                        "Rechecking tap point must be inside scroll viewport\n${rechecking.report}",
                        rechecking.scrollViewportBounds?.contains(hit.centerX(), hit.centerY()) == true,
                    )
                    val tapX = hit.exactCenterX()
                    val tapY = hit.exactCenterY()
                    val savedBeforeRecheckingTap = saved.get()
                    val downTime = SystemClock.uptimeMillis()
                    for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                        if (action == MotionEvent.ACTION_UP) SystemClock.sleep(30)
                        val eventTime = if (action == MotionEvent.ACTION_DOWN) {
                            downTime
                        } else {
                            SystemClock.uptimeMillis().coerceAtLeast(downTime + 1L)
                        }
                        val event = MotionEvent.obtain(downTime, eventTime, action, tapX, tapY, 0).apply {
                            source = InputDevice.SOURCE_TOUCHSCREEN
                        }
                        try {
                            assertTrue(
                                "Input injection failed for action=$action at ($tapX,$tapY)\n${rechecking.report}",
                                fixture.automation.injectInputEvent(event, true),
                            )
                        } finally {
                            event.recycle()
                        }
                    }
                    settle()
                    val savedAfterRecheckingTap = saved.get()
                    val savedDeltaRecheckingTap = savedAfterRecheckingTap - savedBeforeRecheckingTap
                    val tapRecord = buildString {
                        appendLine("rechecking.tap.bounds=${formatRect(hit)}")
                        appendLine("rechecking.tap.point=$tapX,$tapY")
                        appendLine("rechecking.tap.saveCallbacksBefore=$savedBeforeRecheckingTap")
                        appendLine("rechecking.tap.saveCallbacksAfter=$savedAfterRecheckingTap")
                        appendLine("rechecking.tap.saveCallbacksDelta=$savedDeltaRecheckingTap")
                    }
                    checks.appendText(tapRecord)
                    assertEquals(
                        "Tap during verification must not invoke save\n${rechecking.report}$tapRecord",
                        savedBeforeRecheckingTap,
                        savedAfterRecheckingTap,
                    )
                    assertEquals(
                        "Unexpected total save callbacks after verification tap\n${rechecking.report}$tapRecord",
                        1,
                        savedAfterRecheckingTap,
                    )
                    capturePng("360x480-font2-rechecking")

                    scenario.onActivity {
                        saveState.value = saveState.value.copy(
                            savePhase = PhotoRollSavePhase.GPU_FAILED, saving = false, rechecking = false,
                        )
                    }
                    val retryDescription = "同じ設定で保存を再試行"
                    awaitFooterCandidates(
                        prefix = "retry",
                        description = retryDescription,
                        fallbackLabels = listOf("再試行", "保存失敗", "保存結果を確認中", "表示"),
                    )
                    assertSaveLabel("再試行", retryDescription)
                    val retryCandidates = awaitFooterCandidates(
                        prefix = "retry",
                        description = retryDescription,
                        fallbackLabels = listOf("再試行", "保存失敗", "保存結果を確認中", "表示"),
                    )
                    recordAndSelectFooterCandidate(
                        prefix = "retry",
                        description = retryDescription,
                        expectedStateDescription = "保存失敗",
                        candidates = retryCandidates,
                    )
                    awaitComposeSaveSemantics("retry", retryDescription, "保存失敗", requireEnabledClick = true)
                    capturePng("360x480-font2-retry")
                    // Update visualReview only after visually reviewing the PNGs.
                    checks.appendText("recheckingAndRetryLabels=visible\nsaveCallbacks=${saved.get()}\nvisualReview=pending\n")
                    data class SwitchLabelCheck(
                        val label: String,
                        val layout: TextLayoutResult,
                        val oneLineWidth: Float,
                        val availableWidth: Int,
                    )

                    val switchLabelChecks = switchLabelLayouts.map { (label, layout) ->
                        val oneLineWidth = layout.multiParagraph.maxIntrinsicWidth
                        val availableWidth = minOf(layout.size.width, layout.layoutInput.constraints.maxWidth)
                        SwitchLabelCheck(label, layout, oneLineWidth, availableWidth)
                    }
                    // hasVisualOverflow だけが落ちた原因を次回実行で数値から確定するために書き出す。
                    checks.appendText(buildString {
                        for ((label, layout, oneLineWidth, availableWidth) in switchLabelChecks) {
                            val paragraph = layout.multiParagraph
                            val input = layout.layoutInput
                            val constraints = input.constraints
                            val lastCharIndex = input.text.length - 1
                            val hasCharacterBounds = lastCharIndex >= 0 && layout.lineCount > 0
                            val firstChar = if (hasCharacterBounds) layout.getBoundingBox(0) else null
                            val lastChar = if (hasCharacterBounds) layout.getBoundingBox(lastCharIndex) else null
                            val lineWidth = if (layout.lineCount > 0) {
                                layout.getLineRight(0) - layout.getLineLeft(0)
                            } else {
                                -1f
                            }
                            appendLine("$label.lineCount=${layout.lineCount}")
                            appendLine("$label.sizeWidthPx=${layout.size.width}")
                            appendLine("$label.sizeHeightPx=${layout.size.height}")
                            appendLine("$label.multiParagraphWidthPx=${paragraph.width}")
                            appendLine("$label.multiParagraphHeightPx=${paragraph.height}")
                            appendLine("$label.maxIntrinsicWidthPx=${paragraph.maxIntrinsicWidth}")
                            appendLine("$label.minIntrinsicWidthPx=${paragraph.minIntrinsicWidth}")
                            appendLine("$label.constraintsMinWidthPx=${constraints.minWidth}")
                            appendLine("$label.constraintsMaxWidthPx=${constraints.maxWidth}")
                            appendLine("$label.constraintsMinHeightPx=${constraints.minHeight}")
                            appendLine("$label.constraintsMaxHeightPx=${constraints.maxHeight}")
                            appendLine("$label.assertOneLineWidthPx=$oneLineWidth")
                            appendLine("$label.assertAvailableWidthPx=$availableWidth")
                            appendLine("$label.lineWidthPx=$lineWidth")
                            appendLine("$label.firstCharLeftPx=${firstChar?.left ?: -1f}")
                            appendLine("$label.firstCharRightPx=${firstChar?.right ?: -1f}")
                            appendLine("$label.lastCharLeftPx=${lastChar?.left ?: -1f}")
                            appendLine("$label.lastCharRightPx=${lastChar?.right ?: -1f}")
                            appendLine("$label.didOverflowWidth=${layout.didOverflowWidth}")
                            appendLine("$label.didOverflowHeight=${layout.didOverflowHeight}")
                            appendLine("$label.hasVisualOverflow=${layout.hasVisualOverflow}")
                            appendLine("$label.softWrap=${input.softWrap}")
                            appendLine("$label.maxLines=${input.maxLines}")
                            appendLine("$label.overflow=${input.overflow}")
                            appendLine("$label.density=${input.density.density}")
                            appendLine("$label.fontScale=${input.density.fontScale}")
                            appendLine("$label.styleFontSizeSp=${input.style.fontSize}")
                            appendLine("$label.styleLetterSpacingSp=${input.style.letterSpacing}")
                        }
                    })
                    // boundsInRoot は制約内のノード矩形なので、字形が横に切れても幅・高さの閾値を通り得る。
                    // 行数で折り返しを検出し、横切れは同じ段落の全文の1行幅と実際の配置幅を比較する。
                    // 段落自体が幅制約に収まり overflow が false の場合も、1行に必要な幅の不足を検出できる。
                    // 最後の文字の右端が確定幅に収まり、高さのはみ出しがないことも確認する。
                    for ((label, layout, oneLineWidth, availableWidth) in switchLabelChecks) {
                        assertEquals("$label wraps: expected one line", 1, layout.lineCount)
                        assertTrue(
                            "$label horizontal clipping: needs ${oneLineWidth}px for one line, has ${availableWidth}px",
                            oneLineWidth <= availableWidth,
                        )
                        val lastCharIndex = layout.layoutInput.text.length - 1
                        val hasCharacterBounds = lastCharIndex >= 0 && layout.lineCount > 0
                        val lastCharRight = if (hasCharacterBounds) layout.getBoundingBox(lastCharIndex).right else null
                        assertTrue(
                            "$label layout overflow: lastCharRightPx=$lastCharRight, " +
                                "sizeWidthPx=${layout.size.width}, didOverflowHeight=${layout.didOverflowHeight}, " +
                                "multiParagraphHeightPx=${layout.multiParagraph.height}, sizeHeightPx=${layout.size.height}",
                            lastCharRight != null && lastCharRight <= layout.size.width && !layout.didOverflowHeight,
                        )
                    }
                } catch (failure: AssertionError) {
                    retainFailureImage(failure)
                    throw failure
                } catch (failure: Exception) {
                    retainFailureImage(failure)
                    throw failure
                }
            }
        } catch (failure: Throwable) {
            testFailure = failure
            throw failure
        } finally {
            try {
                if (originalFontScale == null) {
                    runSettingsCommand("settings delete system font_scale")
                } else {
                    runSettingsCommand("settings put system font_scale $originalFontScale")
                }
                check(readFontScale() == originalFontScale) { "Could not restore system font_scale" }
            } catch (restoreFailure: Throwable) {
                val failure = testFailure ?: throw restoreFailure
                failure.addSuppressed(restoreFailure)
            } finally {
                current.recycle()
                before.recycle()
            }
        }
    }
}
