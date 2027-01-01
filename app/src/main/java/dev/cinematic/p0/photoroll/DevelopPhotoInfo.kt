package dev.cinematic.p0.photoroll

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.exifinterface.media.ExifInterface
import dev.cinematic.p0.CaptureDesign
import dev.cinematic.p0.face.BaseEvSource
import dev.cinematic.p0.face.FaceAnalysisResult
import dev.cinematic.p0.face.FaceAnalysisStatus
import java.io.FileDescriptor
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.concurrent.CancellationException
import kotlin.math.pow
import kotlin.math.roundToLong

internal const val DEVELOP_INFO_UNKNOWN = "不明"

/** Best-effort EXIF capture metadata read from the verified DNG snapshot. Null fields mean unavailable. */
internal data class DevelopCaptureMetadata(
    val iso: Int? = null,
    val exposureTimeSeconds: Double? = null,
    val focalLengthMm: Double? = null,
) {
    companion object {
        val EMPTY = DevelopCaptureMetadata()
    }
}

/** Read-only inputs for the develop info dialog rows. */
internal data class DevelopPhotoInfoInput(
    val outputWidth: Int? = null,
    val outputHeight: Int? = null,
    val captureMetadata: DevelopCaptureMetadata = DevelopCaptureMetadata.EMPTY,
    val faceAnalysis: FaceAnalysisResult? = null,
    val baseEvSource: BaseEvSource? = null,
)

internal data class DevelopPhotoInfoRow(
    val label: String,
    val value: String,
)

/** Reads capture EXIF tags from a verified read-only DNG descriptor without failing open on missing/broken EXIF. */
internal fun readDngCaptureMetadata(fileDescriptor: FileDescriptor): DevelopCaptureMetadata =
    readDngCaptureMetadata {
        val exif = ExifInterface(fileDescriptor)
        parseDngCaptureMetadata { tag -> exif.getAttribute(tag) }
    }

internal inline fun readDngCaptureMetadata(reader: () -> DevelopCaptureMetadata): DevelopCaptureMetadata =
    try {
        reader()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        DevelopCaptureMetadata.EMPTY
    }

internal fun parseDngCaptureMetadata(readTag: (String) -> String?): DevelopCaptureMetadata {
    val iso = parsePositiveInt(readTag(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY))
        ?: parsePositiveInt(readTag(ExifInterface.TAG_ISO_SPEED))
    val exposureTime = parsePositiveRationalOrDouble(readTag(ExifInterface.TAG_EXPOSURE_TIME))
        ?: parseShutterSpeedValueSeconds(readTag(ExifInterface.TAG_SHUTTER_SPEED_VALUE))
    val focalLength = parsePositiveRationalOrDouble(readTag(ExifInterface.TAG_FOCAL_LENGTH))
    return DevelopCaptureMetadata(
        iso = iso,
        exposureTimeSeconds = exposureTime,
        focalLengthMm = focalLength,
    )
}

internal fun developPhotoInfoRows(input: DevelopPhotoInfoInput): List<DevelopPhotoInfoRow> = listOf(
    DevelopPhotoInfoRow("出力寸法", formatOutputDimensions(input.outputWidth, input.outputHeight)),
    DevelopPhotoInfoRow("ISO", formatCaptureIso(input.captureMetadata.iso)),
    DevelopPhotoInfoRow("シャッタースピード", formatShutterSpeed(input.captureMetadata.exposureTimeSeconds)),
    DevelopPhotoInfoRow("焦点距離", formatFocalLength(input.captureMetadata.focalLengthMm)),
    DevelopPhotoInfoRow("顔解析", formatFaceAnalysisInfo(input.faceAnalysis)),
    DevelopPhotoInfoRow("基準 EV の出典（プレビュー）", formatBaseEvSource(input.baseEvSource)),
)

internal fun formatOutputDimensions(width: Int?, height: Int?): String =
    if (width != null && height != null && width > 0 && height > 0) "$width × $height px"
    else DEVELOP_INFO_UNKNOWN

internal fun formatCaptureIso(iso: Int?): String =
    if (iso != null && iso > 0) iso.toString() else DEVELOP_INFO_UNKNOWN

internal fun formatShutterSpeed(seconds: Double?): String {
    if (seconds == null || !seconds.isFinite() || seconds <= 0.0) return DEVELOP_INFO_UNKNOWN
    if (seconds <= 0.25 + 1e-6) {
        val denominator = (1.0 / seconds).roundToLong().coerceAtLeast(1L)
        return "1/$denominator s"
    }
    return "${formatDecimal(seconds, scale = 1)} s"
}

internal fun formatFocalLength(focalLengthMm: Double?): String {
    if (focalLengthMm == null || !focalLengthMm.isFinite() || focalLengthMm <= 0.0) return DEVELOP_INFO_UNKNOWN
    return "${formatDecimal(focalLengthMm, scale = 1)} mm"
}

internal fun formatFaceAnalysisInfo(faceAnalysis: FaceAnalysisResult?): String {
    if (faceAnalysis == null) return "なし"
    if (faceAnalysis.isCaptureRecord()) {
        return when (faceAnalysis.status) {
            FaceAnalysisStatus.VERIFIED_FACES -> "撮影時の記録（${faceAnalysis.boxes.size}件）"
            FaceAnalysisStatus.VERIFIED_NONE -> "撮影時の記録（0件）"
            else -> "撮影時の記録（未確認）"
        }
    }
    return when (faceAnalysis.status) {
        FaceAnalysisStatus.VERIFIED_FACES -> "現像での検出し直し（${faceAnalysis.boxes.size}件）"
        FaceAnalysisStatus.VERIFIED_NONE -> "現像での検出し直し（0件）"
        FaceAnalysisStatus.FAILED -> "失敗（顔解析なし）"
        FaceAnalysisStatus.NOT_READY -> "未準備（顔解析なし）"
        FaceAnalysisStatus.NOT_RUN -> "未実行（顔解析なし）"
        FaceAnalysisStatus.CANCELLED -> "取消済み（顔解析なし）"
    }
}

internal fun formatBaseEvSource(source: BaseEvSource?): String = when (source) {
    BaseEvSource.FACE -> "顔測光"
    BaseEvSource.CENTRAL_P97 -> "中央部測光"
    null -> DEVELOP_INFO_UNKNOWN
}

@Composable
internal fun DevelopPhotoInfoContent(rows: List<DevelopPhotoInfoRow>, modifier: Modifier = Modifier) {
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        rows.forEach { row ->
            Text(
                text = buildAnnotatedString {
                    withStyle(SpanStyle(color = CaptureDesign.Muted)) { append("${row.label}: ") }
                    withStyle(SpanStyle(color = CaptureDesign.Text)) { append(row.value) }
                },
                style = CaptureDesign.Body,
            )
        }
    }
}

private fun firstExifToken(raw: String?): String? =
    raw?.trim()?.split(',', ' ', '\t')?.firstOrNull { it.isNotEmpty() }

private fun parsePositiveInt(raw: String?): Int? =
    firstExifToken(raw)?.toIntOrNull()?.takeIf { it > 0 }

private fun parseFiniteRationalOrDouble(raw: String?): Double? {
    val token = firstExifToken(raw) ?: return null
    if ('/' in token) {
        val parts = token.split('/')
        if (parts.size != 2) return null
        val numerator = parts[0].trim().toDoubleOrNull() ?: return null
        val denominator = parts[1].trim().toDoubleOrNull() ?: return null
        if (!numerator.isFinite() || !denominator.isFinite() || denominator == 0.0) return null
        return (numerator / denominator).takeIf { it.isFinite() }
    }
    return token.toDoubleOrNull()?.takeIf { it.isFinite() }
}

private fun parsePositiveRationalOrDouble(raw: String?): Double? =
    parseFiniteRationalOrDouble(raw)?.takeIf { it > 0.0 }

private fun parseShutterSpeedValueSeconds(raw: String?): Double? {
    val apex = parseFiniteRationalOrDouble(raw) ?: return null
    if (apex !in -20.0..30.0) return null
    return 2.0.pow(-apex).takeIf { it.isFinite() && it > 0.0 }
}

private fun formatDecimal(value: Double, scale: Int): String {
    val rounded = BigDecimal.valueOf(value).setScale(scale, RoundingMode.HALF_UP).stripTrailingZeros()
    val chosen = if (rounded.signum() > 0) rounded else BigDecimal.valueOf(value).stripTrailingZeros()
    return chosen.toPlainString()
}
