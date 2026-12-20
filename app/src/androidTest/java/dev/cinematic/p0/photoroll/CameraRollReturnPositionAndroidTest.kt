package dev.cinematic.p0.photoroll

import android.os.SystemClock
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Text
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import dev.cinematic.p0.CaptureTheme
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

/**
 * Synthetic listing only: the browser leaves composition while develop is shown, as in PhotoRollScreen,
 * and the screen-owned position must survive that within one foreground. Background and filter changes
 * recreate the position, so the list starts from the top again (specs/library/spec.md).
 * The full screen path needs provider DNGs and is not covered here.
 */
class CameraRollReturnPositionAndroidTest {
    @get:org.junit.Rule val fixture = SyntheticFixtureRule()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val access = CameraRollAccess(true, true, false)
    private val base = 1_796_000_000L

    /** Mirrors the PhotoRollScreen state that owns the camera roll position. */
    private inner class Harness {
        var develop by mutableStateOf(false)
        var listing by mutableStateOf(PhotoRollListing(emptyList()))
        var positionEpoch by mutableIntStateOf(0)
        var position: CameraRollPosition? = null
        var filter by mutableStateOf(PhotoRollKindFilter.ALL)
    }

    private fun item(id: Int) = PhotoRollItem("content://synthetic/return/$id", "RETURN_$id.dng", addedSeconds = base - id)
    private fun page(from: Int, size: Int, more: Boolean) = PhotoRollListing((from until from + size).map(::item),
        hasMore = more, nextCursor = if (more) PhotoRollPageCursor(base - (from + size - 1), 0, "external_primary", false) else null)
    private fun twoPages() = page(0, 60, true).let { first -> page(60, 60, true).let { second ->
        second.copy(items = first.items + second.items) } }

    private fun settle() {
        instrumentation.waitForIdleSync()
        val frames = CountDownLatch(1)
        instrumentation.runOnMainSync {
            val choreographer = android.view.Choreographer.getInstance()
            choreographer.postFrameCallback { choreographer.postFrameCallback { frames.countDown() } }
        }
        check(frames.await(5, TimeUnit.SECONDS)) { "Synthetic layout frames timed out" }
        instrumentation.waitForIdleSync()
    }

    private fun <T> main(block: () -> T): T {
        var result: Result<T>? = null
        instrumentation.runOnMainSync { result = runCatching(block) }
        return requireNotNull(result).getOrThrow()
    }

    private fun awaitMain(message: String, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 5_000
        while (SystemClock.uptimeMillis() < deadline) {
            settle()
            if (main(condition)) return
            SystemClock.sleep(20)
        }
        fail(message)
    }

    private fun run(modifier: Modifier = Modifier.fillMaxSize(), block: (ActivityScenario<PhotoRollActivity>, Harness) -> Unit) {
        check(InstrumentationRegistry.getArguments().getString("isolated") == "true")
        val harness = Harness()
        fixture.content = {
            val lifecycle = LocalLifecycleOwner.current
            DisposableEffect(lifecycle) {
                // Same contract as PhotoRollScreen ON_PAUSE: no old collection and no old position.
                val observer = LifecycleEventObserver { _, event ->
                    if (event == Lifecycle.Event.ON_PAUSE) { harness.listing = PhotoRollListing(emptyList()); harness.positionEpoch++ }
                }
                lifecycle.lifecycle.addObserver(observer)
                onDispose { lifecycle.lifecycle.removeObserver(observer) }
            }
            val position = remember(harness.positionEpoch) { CameraRollPosition() }
            SideEffect { harness.position = position }
            CaptureTheme {
                if (harness.develop) Text("合成の現像画面")
                else CameraRollBrowser(harness.listing, access, harness.filter, null, false, false, null,
                    PhotoRollPreviewMode.MANUAL_DEVELOP, true, true, true, true, false, {}, {}, {}, {},
                    { filter -> harness.filter = filter; harness.listing = PhotoRollListing(emptyList()); harness.positionEpoch++ },
                    {}, {}, {}, {}, modifier, position = position, select = {})
            }
        }
        ActivityScenario.launch(PhotoRollActivity::class.java).use { scenario -> block(scenario, harness) }
    }

    private fun grid(harness: Harness) = requireNotNull(harness.position).grid

    /** Keys of the cells in the first visible line of the 3-column grid. */
    private fun firstLineKeys(harness: Harness): List<Any> {
        val visible = grid(harness).layoutInfo.visibleItemsInfo
        val top = visible.firstOrNull() ?: return emptyList()
        return visible.filter { it.row == top.row }.map { it.key }
    }
    private fun fullyVisible(harness: Harness, uri: String): Boolean {
        val layout = grid(harness).layoutInfo
        return layout.visibleItemsInfo.any { it.key == uri && it.offset.y >= layout.viewportStartOffset &&
            it.offset.y + it.size.height <= layout.viewportEndOffset }
    }

    /**
     * Fully on the actual screen: inside the grid viewport and inside the outer scroll viewport that clips the grid
     * on narrow screens (window coordinates of the recorded layouts, independent of the production check).
     */
    private fun onScreen(harness: Harness, uri: String): Boolean {
        val position = requireNotNull(harness.position)
        val screen = requireNotNull(position.clip.viewport).boundsInWindow()
        val gridTop = requireNotNull(position.clip.grid).positionInWindow().y
        return fullyVisible(harness, uri) && position.grid.layoutInfo.visibleItemsInfo.first { it.key == uri }.let { cell ->
            gridTop + cell.offset.y >= screen.top && gridTop + cell.offset.y + cell.size.height <= screen.bottom
        }
    }

    /** Right-end DNG of the last line whose cells are all fully on the actual screen. */
    private fun lastOnScreenLineEnd(harness: Harness): Pair<String, Int> = main {
        val full = grid(harness).layoutInfo.visibleItemsInfo.filter { (it.key as? String)?.startsWith("content://") == true &&
            onScreen(harness, it.key as String) }
        val line = full.filter { it.row == full.maxOf { cell -> cell.row } }.maxBy { it.column }
        line.key as String to line.column
    }

    /** Position before develop: the first visible cell, its line offset and the DNG opened for develop. */
    private data class Opened(val anchor: Any, val offset: Int, val viewed: String)

    /** Loads two pages, scrolls into the second page, opens develop on a visible DNG. */
    private fun scrollAndOpen(harness: Harness): Opened {
        main { harness.listing = twoPages() }
        awaitMain("two pages are not laid out") { grid(harness).layoutInfo.totalItemsCount > 100 }
        main { grid(harness).requestScrollToItem(cameraRollGridIndex(harness.listing.items, item(80).uri)!!, scrollOffset = 8) }
        awaitMain("grid did not scroll into the second page") { grid(harness).firstVisibleItemIndex > 60 }
        val (anchor, offset) = main {
            val keys = firstLineKeys(harness)
            assertEquals(listOf(item(78).uri, item(79).uri, item(80).uri), keys)
            assertEquals(8, grid(harness).firstVisibleItemScrollOffset)
            keys.first() to grid(harness).firstVisibleItemScrollOffset
        }
        val viewed = item(82).uri
        main { assertTrue(fullyVisible(harness, viewed)); requireNotNull(harness.position).viewed(viewed); harness.develop = true }
        settle()
        return Opened(anchor, offset, viewed)
    }

    /** backToList in PhotoRollScreen: retain only a successful same-grant listing, re-read and merge the head. */
    private fun returnFromDevelop(harness: Harness, head: PhotoRollListing) = main {
        assertTrue(canRetainCameraRollOnReturn(harness.listing, 1, 1))
        requireNotNull(harness.position).returned()
        harness.listing = mergeCameraRollReturn(harness.listing, head)
        requireNotNull(harness.position).listingCommitted()
        harness.develop = false
    }

    /** Right-end DNG of the last line whose cells are all fully visible. */
    private fun lastFullLineEnd(harness: Harness): Pair<String, Int> = main {
        val layout = grid(harness).layoutInfo
        val full = layout.visibleItemsInfo.filter { (it.key as? String)?.startsWith("content://") == true &&
            it.offset.y >= layout.viewportStartOffset && it.offset.y + it.size.height <= layout.viewportEndOffset }
        val line = full.filter { it.row == full.maxOf { cell -> cell.row } }.maxBy { it.column }
        line.key as String to line.column
    }

    @Test fun returnFromDevelopKeepsLoadedPagesAndScrollPosition() = run { _, harness ->
        val (anchor, offset, viewed) = scrollAndOpen(harness)
        val saved = PhotoRollItem("content://synthetic/return/saved", "SAVED.jpg", CameraRollKind.PHOTO, "image/jpeg", base + 10)
        returnFromDevelop(harness, page(0, 59, true).let { it.copy(items = listOf(saved) + it.items) })
        awaitMain("returned grid is not laid out") { grid(harness).layoutInfo.totalItemsCount > 100 }
        main {
            assertEquals(listOf(saved) + twoPages().items, harness.listing.items)
            assertTrue(harness.listing.hasMore)
            // Prepending one JPEG moves the anchor to the second column of the same three-cell row.
            assertEquals(listOf(item(77).uri, anchor, item(79).uri), firstLineKeys(harness))
            assertEquals(offset, grid(harness).firstVisibleItemScrollOffset)
            assertTrue(fullyVisible(harness, viewed))
        }
    }

    @Test fun returnRevealsTheLastViewedDngWhenItIsOffScreen() = run { _, harness ->
        scrollAndOpen(harness)
        // A later DNG (for example one reached in develop) must be visible once the list is shown again.
        val far = item(118).uri
        main { requireNotNull(harness.position).viewed(far) }
        returnFromDevelop(harness, page(0, 60, true))
        awaitMain("last viewed DNG was not revealed") { fullyVisible(harness, far) }
        main { assertNull(requireNotNull(harness.position).revealUri) }
    }

    @Test fun revealIsCheckedAgainAfterTheReturnHeadIsMerged() = run { _, harness ->
        main { harness.listing = twoPages() }
        awaitMain("two pages are not laid out") { grid(harness).layoutInfo.totalItemsCount > 100 }
        main { grid(harness).requestScrollToItem(cameraRollGridIndex(harness.listing.items, item(80).uri)!!, scrollOffset = 8) }
        awaitMain("grid did not scroll into the second page") { grid(harness).firstVisibleItemIndex > 60 }
        val (viewed, column) = lastFullLineEnd(harness)
        assertEquals(2, column)
        main { requireNotNull(harness.position).viewed(viewed); harness.develop = true }
        settle()
        // PhotoRollScreen order: the retained tiles are shown while the head is still being re-read.
        main {
            assertTrue(canRetainCameraRollOnReturn(harness.listing, 1, 1))
            requireNotNull(harness.position).returned()
            harness.develop = false
        }
        awaitMain("retained tiles do not show the DNG") { fullyVisible(harness, viewed) }
        settle()
        main { assertEquals(viewed, requireNotNull(harness.position).revealUri) }
        // The head with a JPEG saved during develop is merged later; the DNG moves to the start of the next line.
        val saved = PhotoRollItem("content://synthetic/return/saved", "SAVED.jpg", CameraRollKind.PHOTO, "image/jpeg", base + 10)
        main {
            val before = cameraRollGridIndex(harness.listing.items, viewed)!!
            harness.listing = mergeCameraRollReturn(harness.listing, page(0, 59, true).let { it.copy(items = listOf(saved) + it.items) })
            assertEquals(before + 1, cameraRollGridIndex(harness.listing.items, viewed))
            requireNotNull(harness.position).listingCommitted()
        }
        awaitMain("DNG pushed by the merged head was not revealed again") {
            fullyVisible(harness, viewed) && requireNotNull(harness.position).revealUri == null
        }
    }

    @Test fun narrowScreenRevealsTheDngPushedBelowTheOuterScrollWindow() = run(Modifier.size(320.dp, 480.dp)) { _, harness ->
        main { harness.listing = twoPages() }
        awaitMain("two pages are not laid out") { grid(harness).layoutInfo.totalItemsCount > 100 }
        main { grid(harness).requestScrollToItem(cameraRollGridIndex(harness.listing.items, item(80).uri)!!) }
        awaitMain("grid did not scroll into the second page") { grid(harness).firstVisibleItemIndex > 60 }
        // The grid is as tall as the screen inside the outer scroll, so its lower lines are below the screen.
        val (viewed, column) = lastOnScreenLineEnd(harness)
        assertEquals(2, column)
        main {
            val layout = grid(harness).layoutInfo
            val below = layout.visibleItemsInfo.first { it.index == cameraRollGridIndex(harness.listing.items, viewed)!! + 1 }
            assertTrue("next line must be inside the grid viewport", fullyVisible(harness, below.key as String))
            assertFalse("next line must be hidden by the outer scroll", onScreen(harness, below.key as String))
            requireNotNull(harness.position).viewed(viewed); harness.develop = true
        }
        settle()
        main {
            assertTrue(canRetainCameraRollOnReturn(harness.listing, 1, 1))
            requireNotNull(harness.position).returned()
            harness.develop = false
        }
        awaitMain("retained tiles do not show the DNG") { onScreen(harness, viewed) }
        settle()
        val saved = PhotoRollItem("content://synthetic/return/saved", "SAVED.jpg", CameraRollKind.PHOTO, "image/jpeg", base + 10)
        main {
            harness.listing = mergeCameraRollReturn(harness.listing, page(0, 59, true).let { it.copy(items = listOf(saved) + it.items) })
            requireNotNull(harness.position).listingCommitted()
        }
        awaitMain("DNG pushed below the outer scroll window was not revealed") {
            onScreen(harness, viewed) && requireNotNull(harness.position).revealUri == null
        }
    }

    @Test fun backgroundStartsFromTheTopAgain() = run { scenario, harness ->
        scrollAndOpen(harness)
        val before = main { harness.position }
        scenario.moveToState(Lifecycle.State.STARTED)
        scenario.moveToState(Lifecycle.State.RESUMED)
        main {
            assertTrue(harness.listing.items.isEmpty())
            assertFalse(canRetainCameraRollOnReturn(harness.listing, 1, 1))
            harness.develop = false
            harness.listing = page(0, 60, true)
        }
        awaitMain("first page is not laid out") { grid(harness).layoutInfo.totalItemsCount > 50 }
        main {
            assertNotSame(before, harness.position)
            assertEquals(0, grid(harness).firstVisibleItemIndex)
            assertEquals(0, grid(harness).firstVisibleItemScrollOffset)
        }
    }

    @Test fun filterChangeStartsFromTheTopAgain() = run { _, harness ->
        main { harness.listing = twoPages() }
        awaitMain("two pages are not laid out") { grid(harness).layoutInfo.totalItemsCount > 100 }
        main { grid(harness).requestScrollToItem(90) }
        awaitMain("grid did not scroll") { grid(harness).firstVisibleItemIndex > 60 }
        val before = main { harness.position }
        // The state change PhotoRollScreen.chooseFilter performs (clear the listing, recreate the position).
        main { harness.filter = PhotoRollKindFilter.IMAGES; harness.listing = PhotoRollListing(emptyList()); harness.positionEpoch++ }
        settle()
        main { harness.listing = page(0, 60, true) }
        awaitMain("filtered page is not laid out") { grid(harness).layoutInfo.totalItemsCount > 50 }
        main {
            assertNotSame(before, harness.position)
            assertEquals(0, grid(harness).firstVisibleItemIndex)
        }
    }
}
