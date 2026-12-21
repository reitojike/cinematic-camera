package dev.cinematic.p0.photoroll

import android.content.ContentResolver
import android.graphics.Bitmap
import android.net.Uri
import android.os.CancellationSignal
import android.util.Size
import androidx.compose.foundation.Image
import androidx.compose.foundation.border
import dev.cinematic.p0.CaptureDesign
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.LayoutCoordinates
import kotlin.math.roundToInt
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

// 可視セルだけ読み込み、画面再生成をまたいでもサムネイル取得は最大2件にする。
private val thumbnailSlots = Semaphore(2)

/**
 * Camera roll scroll position held by the screen while develop is shown, only within one foreground.
 * The screen recreates it whenever the listing must start from the top (background, folder, filter, grant).
 */
@Stable
internal class CameraRollPosition {
    val grid = LazyGridState()
    val outer = ScrollState(0)
    /** Request to show the last DNG opened for develop once the list is shown again. */
    val reveal = CameraRollReveal()
    /** Outer window clipping the grid on narrow screens, for the reveal check. */
    val clip = CameraRollClipCoordinates()
    val lastViewedUri: String? get() = reveal.lastViewedUri
    val revealUri: String? get() = reveal.uri
    fun viewed(uri: String) = reveal.viewed(uri)
    fun returned() = reveal.returned()
    fun listingCommitted() = reveal.listingCommitted()
}

/**
 * Return from develop shows the retained tiles first and commits the re-read head later. The retained tiles may
 * already show the DNG, but merging the head can rewrap the 3 columns and push it off screen, so the request
 * stays until it has been checked again against the listing committed after the return.
 */
@Stable
internal class CameraRollReveal {
    var lastViewedUri by mutableStateOf<String?>(null)
        private set
    var uri by mutableStateOf<String?>(null)
        private set
    /** True from the return until the screen commits the listing read for it (merged head or failure). */
    var awaitingListing by mutableStateOf(false)
        private set
    fun viewed(uri: String) { lastViewedUri = uri }
    fun returned() { uri = lastViewedUri; awaitingListing = uri != null }
    fun listingCommitted() { awaitingListing = false }

    /** Checks [items] with [show]; clears the request only when [items] is the listing committed after the return. */
    suspend fun settle(items: List<PhotoRollItem>, show: suspend (List<PhotoRollItem>, String) -> Boolean) {
        val target = uri ?: return
        val committed = !awaitingListing
        show(items, target)
        if (committed && uri == target) uri = null
    }
}

/** Whether a grid layout ([total] items, [visible] index to key) was measured for the grid [keys]. */
internal fun cameraRollLayoutShows(keys: List<Any>, total: Int, visible: List<Pair<Int, Any>>): Boolean =
    total == keys.size && visible.all { (index, key) -> keys.getOrNull(index) == key }

/**
 * Window that clips the grid from outside: on narrow screens the grid as tall as the screen sits inside the outer
 * vertical scroll, so its lower (or upper) part can be off screen. [gridTop] is the grid's top relative to the top
 * of the outer viewport (already including the outer scroll) and [height] the outer viewport height, in pixels.
 */
internal data class CameraRollClip(val gridTop: Int, val height: Int)

/**
 * Whether the cell spanning [top]..[bottom] (grid coordinates, as `offset.y` of the lazy layout) is fully on screen:
 * inside the grid viewport [viewportStart]..[viewportEnd] and inside the outer window [clip] when there is one.
 */
internal fun cameraRollItemShown(top: Int, bottom: Int, viewportStart: Int, viewportEnd: Int, clip: CameraRollClip?): Boolean {
    val start = maxOf(viewportStart, clip?.let { -it.gridTop } ?: viewportStart)
    val end = minOf(viewportEnd, clip?.let { it.height - it.gridTop } ?: viewportEnd)
    return top >= start && bottom <= end
}

/** Outer scroll delta (pixels, positive scrolls down) that brings the cell [top]..[bottom] inside [clip]; 0 if inside. */
internal fun cameraRollOuterShift(top: Int, bottom: Int, clip: CameraRollClip): Int {
    val screenTop = clip.gridTop + top
    val screenBottom = clip.gridTop + bottom
    return when {
        screenTop < 0 -> screenTop
        screenBottom > clip.height -> minOf(screenBottom - clip.height, screenTop)
        else -> 0
    }
}

/** Layout coordinates of the outer scrolling viewport and of the grid, recorded while the browser is shown. */
internal class CameraRollClipCoordinates {
    var viewport: LayoutCoordinates? = null
    var grid: LayoutCoordinates? = null
    fun current(): CameraRollClip? {
        val outside = viewport?.takeIf { it.isAttached } ?: return null
        val inside = grid?.takeIf { it.isAttached } ?: return null
        return CameraRollClip(outside.localPositionOf(inside, Offset.Zero).y.roundToInt(), outside.size.height)
    }
}

/**
 * Scroll only when [uri] is not fully on screen; otherwise keep the retained position. "On screen" is the grid
 * viewport cut by the outer scroll window ([clip], narrow screens), and the outer scroll ([outer]) is moved when
 * the cell is inside the grid viewport but hidden by it.
 */
internal suspend fun revealCameraRollItem(state: LazyGridState, items: List<PhotoRollItem>, uri: String,
    clip: () -> CameraRollClip? = { null }, outer: ScrollState? = null): Boolean {
    val keys = cameraRollGridKeys(items)
    val index = cameraRollGridIndex(items, uri) ?: return false
    // Wait for the layout of these items, not an earlier one whose rows are wrapped differently.
    val layout = snapshotFlow { state.layoutInfo }.first { layout ->
        cameraRollLayoutShows(keys, layout.totalItemsCount, layout.visibleItemsInfo.map { it.index to it.key })
    }
    val window = clip()
    val shown = layout.visibleItemsInfo.firstOrNull { it.index == index }?.let { item ->
        cameraRollItemShown(item.offset.y, item.offset.y + item.size.height,
            layout.viewportStartOffset, layout.viewportEndOffset, window)
    } ?: false
    if (shown) return true
    val inGrid = layout.visibleItemsInfo.firstOrNull { it.index == index }?.let { item ->
        cameraRollItemShown(item.offset.y, item.offset.y + item.size.height,
            layout.viewportStartOffset, layout.viewportEndOffset, null)
    } ?: false
    if (!inGrid) state.scrollToItem(index)
    // scrollToItem remeasures at once; check the cell against the outer window in the layout it produced.
    val cell = state.layoutInfo.visibleItemsInfo.firstOrNull { it.index == index } ?: return true
    val current = clip() ?: return true
    val shift = cameraRollOuterShift(cell.offset.y, cell.offset.y + cell.size.height, current)
    if (shift != 0 && outer != null) outer.scrollTo(outer.value + shift)
    return true
}

@Composable
internal fun CameraRollGrid(items: List<PhotoRollItem>, foreground: Boolean, modifier: Modifier,
    header: @Composable () -> Unit = {}, footer: @Composable () -> Unit = {},
    marks: Map<String, CameraRollMarks> = emptyMap(),
    state: LazyGridState = rememberLazyGridState(),
    select: (PhotoRollItem) -> Unit) {
    val groups = remember(items) { cameraRollDateGroups(items) }
    val latest = items.maxByOrNull { it.addedSeconds }?.takeIf { it.addedSeconds > 0 }?.uri
    LazyVerticalGrid(columns = GridCells.Fixed(3), modifier = modifier, state = state,
        horizontalArrangement = Arrangement.spacedBy(2.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        item(key = "controls", span = { GridItemSpan(maxLineSpan) }) { header() }
        groups.forEach { group ->
            item(key = "date:${group.label}", span = { GridItemSpan(maxLineSpan) }) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp)) {
                    Text(group.label, Modifier.weight(1f), style = CaptureDesign.Label, color = CaptureDesign.Muted)
                    Text("${group.items.size}", style = CaptureDesign.Label, color = CaptureDesign.Muted)
                }
            }
            items(group.items, key = { it.uri }) { item ->
                val tileMarks = cameraRollTileMarks(cameraRollMarksForItem(item, marks))
                Box(Modifier.semantics {
                    contentDescription = item.name
                    tileMarks.stateDescription?.let { stateDescription = it }
                }.clickable(enabled = foreground, role = Role.Button,
                    onClickLabel = if (item.kind == CameraRollKind.DNG) "DNGを現像" else "${item.kind.label}を開く") { select(item) }) {
                    CameraRollThumbnail(item, foreground, tileMarks)
                    if (item.uri == latest) Box(Modifier.matchParentSize().padding(2.dp).border(1.dp, CaptureDesign.Accepted))
                }
            }
        }
        item(key = "more", span = { GridItemSpan(maxLineSpan) }) { footer() }
    }
}

@Composable
private fun CameraRollThumbnail(item: PhotoRollItem, foreground: Boolean, tileMarks: CameraRollTileMarks) {
    val resolver = LocalContext.current.contentResolver
    val signal = remember(item.uri, foreground) { CancellationSignal() }
    var bitmap by remember(item.uri, foreground) { mutableStateOf<Bitmap?>(null) }
    var finished by remember(item.uri, foreground) { mutableStateOf(false) }
    DisposableEffect(signal) { onDispose { signal.cancel() } }
    LaunchedEffect(signal) {
        if (!foreground) return@LaunchedEffect
        bitmap = loadCameraRollThumbnail(resolver, Uri.parse(item.uri), item.kind, signal)
        finished = true
    }
    Box(Modifier.fillMaxWidth().aspectRatio(1f).background(CaptureDesign.Panel),
        contentAlignment = Alignment.Center) {
        val image = bitmap
        if (image != null) Image(image.asImageBitmap(), item.name, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        else Text(if (finished) "${item.kind.label}\nプレビューなし" else item.kind.label,
            style = CaptureDesign.Label, color = CaptureDesign.Muted)
        if (tileMarks.badges.isNotEmpty()) {
            Column(
                Modifier.align(Alignment.TopEnd).padding(6.dp).clearAndSetSemantics {},
                horizontalAlignment = Alignment.End,
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                tileMarks.badges.forEach { badge -> CameraRollMarkBadge(badge) }
            }
        }
        val tag = when (item.kind) {
            CameraRollKind.DNG -> "DNG"
            CameraRollKind.RAW -> "RAW ↗"
            CameraRollKind.VIDEO -> "▶ " + (item.durationMillis?.let(::cameraRollDuration) ?: "動画")
            CameraRollKind.PHOTO -> null
        }
        tag?.let { Text(it, Modifier.align(Alignment.BottomStart).padding(6.dp).background(CaptureDesign.Ink)
            .then(if (item.kind == CameraRollKind.DNG) Modifier.border(1.dp, CaptureDesign.Text) else Modifier).padding(4.dp),
            style = CaptureDesign.Label, color = if (item.kind == CameraRollKind.DNG) CaptureDesign.Text else CaptureDesign.Muted) }
    }
}

@Composable
private fun CameraRollMarkBadge(kind: CameraRollMarkKind) {
    val (background, borderColor, textColor) = when (kind) {
        CameraRollMarkKind.RECIPE_SAVED -> Triple(CaptureDesign.Scrim, CaptureDesign.Text, CaptureDesign.Text)
        CameraRollMarkKind.JPEG_PUBLISHED -> Triple(CaptureDesign.Accepted, null, CaptureDesign.Ink)
    }
    Text(
        "${kind.symbol} ${kind.label}",
        Modifier.background(background)
            .then(if (borderColor != null) Modifier.border(1.dp, borderColor) else Modifier)
            .padding(horizontal = 4.dp, vertical = 2.dp),
        style = CaptureDesign.Label,
        color = textColor,
        maxLines = 1,
        softWrap = false,
    )
}

private suspend fun loadCameraRollThumbnail(resolver: ContentResolver, uri: Uri, kind: CameraRollKind, signal: CancellationSignal): Bitmap? =
    withContext(Dispatchers.IO) {
        thumbnailSlots.withPermit {
            try {
                signal.throwIfCanceled()
                val image = resolver.loadThumbnail(uri, Size(256, 256), signal)
                if (kind == CameraRollKind.DNG && image != null)
                    correctRollDngThumbnail(image, signal) { resolver.openFileDescriptor(uri, "r", signal) }
                else image
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { null }
            catch (_: OutOfMemoryError) { null }
        }
    }
