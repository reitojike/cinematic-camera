package dev.cinematic.p0

import android.text.format.Formatter
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import dev.cinematic.p0.rawcapture.DngExports
import dev.cinematic.p0.rawcapture.ExportEntry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun DngExportScreen(exports: DngExports, back: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var entries by remember { mutableStateOf<List<ExportEntry>?>(null) }
    var selected by remember { mutableStateOf<ExportEntry?>(null) }
    var message by remember { mutableStateOf("") }
    var refresh by remember { mutableIntStateOf(0) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("image/x-adobe-dng")) { uri ->
        val entry = selected
        if (uri == null || entry == null) {
            selected = null
            message = "取り出しを中止しました"
        } else {
            message = "原本をコピー・照合中…"
            scope.launch {
                val ok = withContext(Dispatchers.IO) {
                    runCatching {
                        require(uri.scheme == "content")
                        val resolver = context.contentResolver
                        exports.copy(entry, { checkNotNull(resolver.openOutputStream(uri, "wt")) },
                            { checkNotNull(resolver.openInputStream(uri)) })
                    }.isSuccess
                }
                message = if (ok) "原本 DNG の取り出しと照合が完了しました"
                    else "取り出し失敗。撮影の状態、原本、保存先の書き込み・照合を確認してください"
                selected = null
                refresh++
            }
        }
    }
    LaunchedEffect(refresh) {
        entries = null
        entries = withContext(Dispatchers.IO) { runCatching { exports.list() }.getOrNull() }
        if (entries == null) message = "撮影一覧を取得できません"
    }
    BackHandler { if (selected == null) back() }
    fun size(bytes: Long) = Formatter.formatFileSize(context, bytes)
    Column(Modifier.fillMaxSize().padding(16.dp)) {
        Row {
            Button(back, enabled = selected == null) { Text("設定に戻る") }
            Spacer(Modifier.width(12.dp))
            Button({ refresh++; message = "" }, enabled = selected == null) { Text("更新") }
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
                }, enabled = selected == null) { Text("原本 DNG を取り出す") }
            }
        }
    }
}
