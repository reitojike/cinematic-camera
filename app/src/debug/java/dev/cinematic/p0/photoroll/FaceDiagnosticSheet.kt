package dev.cinematic.p0.photoroll

import android.content.Intent
import android.util.Log
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

@Composable
internal fun FaceDiagnosticSheet(
    renderer: ManualDevelopPhotoRollRenderer,
    loaded: ManualDevelopPhotoRollRenderer.GpuInput,
) {
    val context = LocalContext.current
    var open by remember(loaded) { mutableStateOf(false) }
    TextButton(onClick = { open = true }) { Text("顔記録を照合（debug）") }
    if (!open) return
    var report by remember(loaded) { mutableStateOf<String?>(null) }
    LaunchedEffect(loaded) {
        val output = try {
            withContext(Dispatchers.IO) {
                renderer.diagnoseFaces(loaded) { !isActive }.format(loaded)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            "計測不成立。写真を開き直して再試行してください。"
        }
        output.lineSequence().forEach { Log.i("FaceDiagnostic", it) }
        report = output
    }
    AlertDialog(
        onDismissRequest = { open = false },
        title = { Text("顔記録と ML Kit の照合") },
        text = {
            SelectionContainer {
                Text(report ?: "照合中…", Modifier.verticalScroll(rememberScrollState()))
            }
        },
        confirmButton = { TextButton(onClick = { open = false }) { Text("閉じる") } },
        dismissButton = {
            report?.let { text ->
                TextButton(onClick = {
                    val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
                    context.startActivity(Intent.createChooser(send, "照合結果を共有"))
                }) { Text("共有") }
            }
        },
    )
}

private fun ManualDevelopPhotoRollRenderer.FaceDiagnostic.format(
    loaded: ManualDevelopPhotoRollRenderer.GpuInput,
) = buildString {
    val record = capture.record
    val mode = record?.distortionMode
    val label = when (mode) {
        0 -> "OFF"
        1 -> "FAST"
        2 -> "HIGH_QUALITY"
        else -> "UNKNOWN"
    }
    appendLine("original=${detected.bindingKey.originalFingerprint.sha256.take(12)}")
    appendLine("source=${record?.source} distortionMode=$mode ($label)")
    appendLine("basis=${record?.basis} activeArea=${loaded.geometry.activeArea} crop=${record?.crop}")
    appendLine("記録=${record?.faces?.size} A(換算)=${capture.mapped.size} 不採用理由=${capture.rejection ?: "なし"}")
    capture.mapped.forEachIndexed { i, box -> appendLine("A[$i]=$box") }
    appendLine("受理後=${capture.accepted?.boxes?.size ?: 0}")
    capture.accepted?.boxes?.forEach { appendLine("受理 $it") }
    appendLine("ML Kit ${detected.bindingKey.detectorId} ${detected.status} B=${detected.boxes.size}")
    detected.boxes.forEachIndexed { i, box -> appendLine("B[$i]=$box") }
    for (pair in comparison.pairs) {
        appendLine("A[${pair.a}]=${capture.mapped[pair.a]} B[${pair.b}]=${detected.boxes[pair.b]}")
        appendLine("IoU=${pair.iou} dx=${pair.dx} dy=${pair.dy} 合格=${pair.passed}")
    }
    appendLine("個数一致=${comparison.countsEqual} 未対応 A=${comparison.unmatchedA} B=${comparison.unmatchedB}")
    val verdict = when {
        !detected.isVerified || capture.mapped.isEmpty() -> "計測不成立"
        comparison.passed -> "合格"
        mode == 0 -> "不合格（対照のため計測不成立）"
        else -> "不合格"
    }
    append("ショット判定=$verdict")
}
