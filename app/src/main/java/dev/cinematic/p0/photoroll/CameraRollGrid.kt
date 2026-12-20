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
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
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
    /** Last DNG opened for develop; on return the grid reveals it if it is not fully visible. */
    var lastViewedUri by mutableStateOf<String?>(null)
    var revealUri by mutableStateOf<String?>(null)
    fun viewed(uri: String) { lastViewedUri = uri }
    fun returned() { revealUri = lastViewedUri }
}

/** Scroll only when [uri] is absent from the fully visible range; otherwise keep the retained position. */
internal suspend fun revealCameraRollItem(state: LazyGridState, items: List<PhotoRollItem>, uri: String): Boolean {
    val index = cameraRollGridIndex(items, uri) ?: return false
    snapshotFlow { state.layoutInfo.totalItemsCount }.first { it > index }
    val layout = state.layoutInfo
    val visible = layout.visibleItemsInfo.firstOrNull { it.index == index }?.let { item ->
        item.offset.y >= layout.viewportStartOffset && item.offset.y + item.size.height <= layout.viewportEndOffset
    } ?: false
    if (!visible) state.scrollToItem(index)
    return true
}

@Composable
internal fun CameraRollGrid(items: List<PhotoRollItem>, foreground: Boolean, modifier: Modifier,
    header: @Composable () -> Unit = {}, footer: @Composable () -> Unit = {},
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
                Box(Modifier.semantics { contentDescription = item.name }.clickable(enabled = foreground, role = Role.Button,
                    onClickLabel = if (item.kind == CameraRollKind.DNG) "DNGを現像" else "${item.kind.label}を開く") { select(item) }) {
                    CameraRollThumbnail(item, foreground)
                    if (item.uri == latest) Box(Modifier.matchParentSize().padding(2.dp).border(1.dp, CaptureDesign.Accepted))
                }
            }
        }
        item(key = "more", span = { GridItemSpan(maxLineSpan) }) { footer() }
    }
}

@Composable
private fun CameraRollThumbnail(item: PhotoRollItem, foreground: Boolean) {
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
