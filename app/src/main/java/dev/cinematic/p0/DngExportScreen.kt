package dev.cinematic.p0

import android.net.Uri
import android.provider.DocumentsContract
import android.text.format.Formatter
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.mapSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import dev.cinematic.p0.rawcapture.DngExports
import dev.cinematic.p0.rawcapture.ExportEntry
import dev.cinematic.p0.rawcapture.ExportState
import dev.cinematic.p0.rawcapture.OriginalFingerprint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

// 一覧の再取得で選択時点の照合情報を上書きしない。
internal val exportSelectionSaver = mapSaver<ExportEntry?>(
    save = { entry ->
        if (entry == null) emptyMap() else {
            check(entry.problem == null)
            val fingerprint = checkNotNull(entry.fingerprint)
            mapOf(
                "id" to entry.id, "bytes" to entry.bytes, "lost" to entry.unrecoverable,
                "reason" to entry.reason, "owner" to entry.owner.name,
                "revision" to checkNotNull(entry.revision),
                "originalBytes" to fingerprint.bytes, "sha256" to fingerprint.sha256,
            )
        }
    },
    restore = {
        ExportEntry(
            id = it["id"] as String, bytes = it["bytes"] as Long, unrecoverable = it["lost"] as Boolean,
            reason = it["reason"] as String, problem = null, owner = ExportState.valueOf(it["owner"] as String),
            revision = it["revision"] as Long,
            fingerprint = OriginalFingerprint(it["originalBytes"] as Long, it["sha256"] as String),
        )
    },
)

@Composable
internal fun DngExportScreen(exports: DngExports, back: () -> Unit) {
    val context = LocalContext.current
    var entries by remember { mutableStateOf<List<ExportEntry>?>(null) }
    var selected by rememberSaveable(stateSaver = exportSelectionSaver) { mutableStateOf<ExportEntry?>(null) }
    var destination by rememberSaveable { mutableStateOf<Uri?>(null) }
    // 再生成時だけ、保存済みの結果を再度書き込まないよう保存先を確認する。
    var restoredDestination by remember { mutableStateOf(destination) }
    var copying by remember { mutableStateOf(false) }
    val busy = selected != null || copying
    var message by remember { mutableStateOf("") }
    var refresh by remember { mutableIntStateOf(0) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("image/x-adobe-dng")) { uri ->
        if (destination != null || copying) return@rememberLauncherForActivityResult
        if (uri == null || selected == null) {
            selected = null
            message = if (uri == null) "取り出しを中止しました" else "取り出し失敗。選択情報を復元できません"
        } else {
            destination = uri
        }
    }
    LaunchedEffect(destination) {
        val uri = destination ?: return@LaunchedEffect
        val entry = selected ?: run { destination = null; return@LaunchedEffect }
        if (copying) return@LaunchedEffect
        copying = true
        val resuming = uri == restoredDestination
        message = "撮影の復旧を確認中…"
        exports.awaitRecovery(entry.id)
        message = "原本をコピー・照合中…"
        val ok = withContext(Dispatchers.IO) {
            runCatching {
                require(uri.scheme == "content")
                val resolver = context.contentResolver
                exports.copyToNewDocument(entry, { checkNotNull(resolver.openOutputStream(uri, "wt")) },
                    { checkNotNull(resolver.openInputStream(uri)) },
                    { DocumentsContract.deleteDocument(resolver, uri) }, resuming = resuming)
            }.isSuccess
        }
        message = if (ok) "原本 DNG の取り出しと照合が完了しました"
            else "取り出し失敗。撮影の状態、原本、保存先の書き込み・照合を確認してください"
        destination = null
        selected = null
        restoredDestination = null
        copying = false
        refresh++
    }
    LaunchedEffect(refresh) {
        entries = null
        entries = withContext(Dispatchers.IO) { runCatching { exports.list() }.getOrNull() }
        if (entries == null) message = "撮影一覧を取得できません"
    }
    BackHandler { if (selected == null && !copying) back() }
    fun size(bytes: Long) = Formatter.formatFileSize(context, bytes)
    Column(Modifier.fillMaxSize().padding(16.dp)) {
        Row {
            Button(back, enabled = !busy) { Text("設定に戻る") }
            Spacer(Modifier.width(12.dp))
            Button({ refresh++; message = "" }, enabled = !busy) { Text("更新") }
        }
        if (message.isNotEmpty()) Text(message, color = CaptureDesign.Amber)
        val all = entries ?: run {
            if (message.isEmpty()) Text("撮影と原本を確認中…", color = CaptureDesign.Text)
            return@Column
        }
        val lost = all.filter { it.unrecoverable }
        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            item {
                Text("引き渡し未完了の撮影 ${all.size}件・${size(all.sumOf { it.bytes })}\n" +
                    "うち復旧不能 ${lost.size}件・${size(lost.sumOf { it.bytes })}\n" +
                    "進行中・未分類を含みます。原本は端末内に保持し、削除機能は提供しません。", color = CaptureDesign.Text)
            }
            items(all, key = { it.id }) { entry ->
                HorizontalDivider(color = CaptureDesign.Line)
                Text("${entry.id}・${size(entry.bytes)}", color = CaptureDesign.Text)
                Text((if (entry.unrecoverable) "復旧不能・" else "") + entry.reason, color = CaptureDesign.Text)
                if (entry.problem != null) Text(entry.problem, color = CaptureDesign.Amber)
                else Button({
                    selected = entry
                    try { picker.launch("CINEMATIC_${entry.id}.dng") }
                    catch (_: Exception) { selected = null; message = "保存先を開けません" }
                }, enabled = !busy) { Text("原本 DNG を取り出す") }
            }
        }
    }
}
