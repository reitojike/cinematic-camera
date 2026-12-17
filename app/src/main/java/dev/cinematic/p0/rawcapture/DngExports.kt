package dev.cinematic.p0.rawcapture

import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardOpenOption.READ

internal enum class ExportState { COMPLETE, BUSY, UNRECOVERABLE, IDLE }

internal fun RawCaptureTicket.exportIdle() = terminal && writerReleased.get() && !retryQueued.get() &&
    !interruptRetryNeeded && (recoveryConfirmed || unrecoverable) && session?.hasUnreleasedHandoffResources != true

internal data class ExportEntry(
    val id: String, val bytes: Long, val unrecoverable: Boolean, val reason: String,
    val problem: String?, val owner: ExportState, val revision: Long? = null,
    val fingerprint: OriginalFingerprint? = null,
)

internal class DngExports(
    private val root: File,
    private val admission: RawHandoffAdmission,
    private val wake: () -> Unit,
    val awaitRecovery: suspend (String) -> Unit,
    private val state: (String) -> ExportState,
) {
    fun list(): List<ExportEntry> {
        if (Files.notExists(root.toPath(), NOFOLLOW_LINKS)) return emptyList()
        check(Files.isDirectory(root.toPath(), NOFOLLOW_LINKS))
        return checkNotNull(root.listFiles()).filter {
            it.name.matches(Regex("[A-Za-z0-9_-]{1,64}")) && Files.isDirectory(it.toPath(), NOFOLLOW_LINKS)
        }.sortedByDescending { it.lastModified() }.mapNotNull { inspect(it.name) }
    }

    private fun receipt(id: String) =
        CaptureJournal(id, ReadOnlyCaptureJournal(root, id, CaptureJournalFile.RECEIPT)).read()

    private fun inspect(id: String): ExportEntry? {
        val owner = state(id)
        if (owner == ExportState.COMPLETE) return null
        val dir = File(root, id)
        val bytes = CaptureFolderStats.collect(listOf(dir), File(dir, "reports")) { false }.incomplete().bytes
        val publication = runCatching {
            DngPublicationJournal(id, ReadOnlyCaptureJournal(root, id, CaptureJournalFile.DNG_PUBLICATION)).read()
        }
        val published = publication.getOrNull()
        val marker = runCatching {
            UnrecoverableCaptureJournal(id, ReadOnlyCaptureJournal(root, id, CaptureJournalFile.UNRECOVERABLE)).read()
        }
        val lost = owner == ExportState.UNRECOVERABLE || marker.getOrNull() != null || marker.isFailure
        if (!lost && published?.phase.isHandoffComplete()) return null
        val reason = when (marker.getOrNull()?.reason) {
            UnrecoverableCaptureReason.RECEIPT_SIDECAR_ONLY -> "レシートの補助ファイルのみ"
            UnrecoverableCaptureReason.MISSING_RECEIPT -> "レシート欠落"
            UnrecoverableCaptureReason.CORRUPT_RECEIPT -> "レシート破損"
            UnrecoverableCaptureReason.RECORDED_FILE_MISMATCH -> "記録ファイル不一致"
            UnrecoverableCaptureReason.HANDOFF_JOURNAL_MISMATCH -> "引き渡しジャーナル不一致"
            UnrecoverableCaptureReason.RETRY_CAP_EXCEEDED -> "再試行上限"
            UnrecoverableCaptureReason.UNSUPPORTED_JOURNAL_VERSION -> "未対応の記録バージョン"
            null -> if (lost) "復旧不能の理由を確認できません" else "引き渡し未完了"
        }
        fun blocked(message: String) = ExportEntry(id, bytes, lost, reason, message, owner)
        if (owner == ExportState.BUSY) return blocked("進行中または所有状態を確認できません")
        val record = try { receipt(id) } catch (_: Exception) { return blocked("レシートを照合できません") }
            ?: return blocked("レシートがありません")
        if (publication.isFailure || published?.phase.isHandoffComplete()) {
            return blocked("引き渡し記録を照合できません")
        }
        if (published != null && published.fingerprint != record.originalFingerprint) {
            return blocked("引き渡し記録と原本の識別情報が異なります")
        }
        if (record.phase == CaptureReceiptPhase.CAPTURING) return blocked("撮影中の記録です")
        if (RawOutput.DNG !in record.receivedBytes) return blocked("原本の受領記録がありません")
        for ((format, size) in record.receivedBytes) {
            val path = File(dir, format.fileName).toPath()
            val label = if (format == RawOutput.DNG) "原本" else "仮JPEG"
            if (!Files.isRegularFile(path, NOFOLLOW_LINKS)) return blocked("${label}がないか読み取れません")
            if (path.toFile().length() != size) return blocked("${label}のサイズが記録と異なります")
        }
        val fingerprint = try {
            DngContentVerifier.identify(record.receivedBytes.getValue(RawOutput.DNG), { source(id) })
        } catch (_: Exception) {
            return blocked("原本を読み取って照合できません")
        }
        if (record.originalFingerprint != null && fingerprint != record.originalFingerprint) {
            return blocked("原本の内容が記録と異なります")
        }
        if (state(id) != owner) return blocked("撮影の状態が変わりました。更新してください")
        return ExportEntry(id, bytes, lost, reason, null, owner, record.revision, fingerprint)
    }

    private fun source(id: String) =
        Files.newInputStream(File(File(root, id), RawOutput.DNG.fileName).toPath(), READ, NOFOLLOW_LINKS)

    // CreateDocument が作った保存先だけを対象に、出力開始前の拒否を呼び出し側へ通知する。
    // Activity 再生成前の同期 IO が残っている間は、同じキューで復元先を開かない。
    @Synchronized
    fun copyToNewDocument(entry: ExportEntry, output: () -> OutputStream, readBack: () -> InputStream,
        discardEmpty: () -> Unit, resuming: Boolean = false) {
        var opened = false
        try {
            copy(entry, { output().also { opened = true } }, readBack, resuming)
        } catch (failure: Exception) {
            if (!opened) try {
                if (readBack().use { it.read() } == -1) discardEmpty()
            } catch (cleanup: Exception) {
                failure.addSuppressed(cleanup)
            }
            throw failure
        }
    }

    fun copy(entry: ExportEntry, output: () -> OutputStream, readBack: () -> InputStream,
        resuming: Boolean = false) {
        requireCaptureId(entry.id)
        check(Files.isDirectory(root.toPath(), NOFOLLOW_LINKS))
        val blocker = checkNotNull(admission.reserveExport())
        try {
            val id = entry.id
            check(entry.problem == null && inspect(id) == entry)
            val fingerprint = checkNotNull(entry.fingerprint)
            // 状態保存後に書き込み済みの場合もある。空でない復元先は照合だけ行う。
            if (!resuming || readBack().use { it.read() } == -1) {
                DngContentVerifier.copy(fingerprint, { source(id) }, output)
            }
            DngContentVerifier.verify(fingerprint, readBack)
        } finally {
            admission.remove(blocker)
            wake()
        }
    }
}
