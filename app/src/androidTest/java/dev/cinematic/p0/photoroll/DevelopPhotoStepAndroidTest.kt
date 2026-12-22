package dev.cinematic.p0.photoroll

import android.content.Context
import android.content.ContextWrapper
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import dev.cinematic.p0.CaptureTheme
import dev.cinematic.p0.gpu.preview.GpuInputPublication
import dev.cinematic.p0.jpegrender.original.requireGpuInputSafetyFixture
import dev.cinematic.p0.rawcapture.DevelopExecution
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/**
 * Header previous/next on the real Editor/Surface: every switch retires the previous photo's GPU preview owner
 * before the next opens, the release is confirmed, one GL context is reused, and the buttons are disabled at the
 * ends of the loaded DNGs. The list (two DNGs with a JPEG between them) and the switch (discard transient inputs,
 * then a new `selectedUri`) reproduce the rules of PhotoRollScreen in the test; the provider-backed screen is not
 * driven here.
 */
class DevelopPhotoStepAndroidTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    @get:Rule val fixture = SyntheticFixtureRule()

    @Test fun repeatedPreviousNextRetiresEachPhotoAndConfirmsRelease() {
        requireGpuInputSafetyFixture()
        InitialPreviewProductFixture(false).use { product ->
            val publications = MutableStateFlow(GpuInputPublication())
            val observer = PhotoRollResourceObserver(product.app, DevelopExecution::updateConditions,
                onPublication = { value -> publications.update { GpuInputPublication(it.sequence + 1, value) } })
            val pool = GpuPhotoRollOwner(product.app.assets)
            val sessions = CopyOnWriteArrayList<GpuPhotoRollSession>()
            val first = product.provider.uri(1).toString()
            val second = product.provider.uri(SECOND_DNG).toString()
            val items = listOf(
                PhotoRollItem(first, "SYNTHETIC.dng", addedSeconds = 200),
                PhotoRollItem(product.provider.uri(2).toString(), "SAVED.jpg", CameraRollKind.PHOTO, "image/jpeg", 150),
                PhotoRollItem(second, "SYNTHETIC_B.dng", addedSeconds = 100),
            )
            val selected = mutableStateOf(first)
            fixture.content = {
                val host = checkNotNull(LocalActivity.current) as PhotoRollActivity
                val uiContext = remember(host) { object : ContextWrapper(host) {
                    override fun getApplicationContext(): Context = product.app
                    override fun getContentResolver() = product.app.contentResolver
                    override fun getNoBackupFilesDir() = product.app.noBackupFilesDir
                    override fun getCacheDir() = product.app.cacheDir
                } }
                val lifecycle = LocalLifecycleOwner.current.lifecycle
                val state by lifecycle.currentStateFlow.collectAsState()
                DisposableEffect(lifecycle) {
                    val events = LifecycleEventObserver { _, event -> when (event) {
                        Lifecycle.Event.ON_START -> observer.start()
                        Lifecycle.Event.ON_RESUME -> observer.foreground(true)
                        Lifecycle.Event.ON_PAUSE -> { observer.foreground(false); pool.exit(GpuPreviewExit.BACKGROUND) }
                        Lifecycle.Event.ON_STOP -> observer.stop()
                        else -> Unit
                    } }
                    lifecycle.addObserver(events)
                    onDispose { lifecycle.removeObserver(events); observer.stop() }
                }
                CompositionLocalProvider(LocalContext provides uiContext) {
                    CaptureTheme {
                        val uri = selected.value
                        key(uri) {
                            GpuPhotoRollEditor(product.repository, product.renderer, uri, false,
                                items.first { it.uri == uri }.name, state.isAtLeast(Lifecycle.State.RESUMED),
                                publications, host.previewTrimEpoch, {}, Modifier.fillMaxSize().safeDrawingPadding(),
                                createSession = { pool.open().also(sessions::add) },
                                stepTargets = developStepTargets(items, uri, fromRoll = true),
                                step = { next -> product.renderer.discardTransientInputs(); selected.value = next })
                        }
                    }
                }
            }
            try {
                ActivityScenario.launch(PhotoRollActivity::class.java).use {
                    val rounds = 10
                    repeat(rounds) { index ->
                        await {
                            sessions.lastOrNull()?.failure?.value?.let { throw AssertionError("Editor failed", it) }
                            sessions.size == index + 1 && sessions.last().presented.value != null
                        }
                        val atFirst = selected.value == first
                        // The JPEG between the DNGs is skipped and the ends are disabled.
                        await { button("前の DNG")?.isEnabled == !atFirst && button("次の DNG")?.isEnabled == atFirst }
                        val session = sessions.last()
                        assertTrue(checkNotNull(button(if (atFirst) "次の DNG" else "前の DNG")).performAction(AccessibilityNodeInfo.ACTION_CLICK))
                        await { selected.value == (if (atFirst) second else first) }
                        // The previous photo's preview owner is retired and its release confirmed.
                        assertTrue(session.renderer.awaitClosed(10_000))
                        GpuPhotoRollRetiredOwners.releaseBeforeOpen()
                        assertEquals(1, checkNotNull(pool.runtimeForDiagnostics).contextCreationCount)
                    }
                    await {
                        sessions.lastOrNull()?.failure?.value?.let { throw AssertionError("Editor failed", it) }
                        sessions.size == rounds + 1 && sessions.last().presented.value != null
                    }
                    assertEquals(rounds + 1, sessions.size)
                    product.verify()
                }
            } finally {
                instrumentation.runOnMainSync { fixture.content = null; pool.exit(GpuPreviewExit.ACTIVITY_DESTROYED) }
                observer.stop()
                GpuPhotoRollRetiredOwners.releaseBeforeOpen()
            }
        }
    }

    private fun root(): AccessibilityNodeInfo? {
        fixture.automation.clearCache()
        return fixture.fixtureRoot() ?: fixture.automation.rootInActiveWindow
            ?.takeIf { it.packageName == instrumentation.targetContext.packageName }
    }

    /**
     * Same observation as DevelopViewAndroidTest: Android can expose the description on a child of the actionable
     * Compose node, so the enabled state is read (and the click performed) on the clickable ancestor.
     */
    private fun button(description: String): AccessibilityNodeInfo? {
        fun walk(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
            if (node == null) return null
            if (node.contentDescription?.toString() == description) return node
            for (i in 0 until node.childCount) walk(node.getChild(i))?.let { return it }
            return null
        }
        val found = walk(root()) ?: return null
        var current = found
        while (!current.isClickable) current = current.parent ?: return found
        return current.takeIf { it.isVisibleToUser }
    }

    private fun await(condition: () -> Boolean) {
        val until = SystemClock.uptimeMillis() + 60_000
        do {
            instrumentation.waitForIdleSync()
            if (condition()) return
            SystemClock.sleep(20)
        } while (SystemClock.uptimeMillis() < until)
        error("Develop previous/next condition timed out")
    }
}
