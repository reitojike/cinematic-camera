package dev.cinematic.p0.photoroll

import androidx.exifinterface.media.ExifInterface
import dev.cinematic.p0.face.BaseEvSource
import dev.cinematic.p0.face.CaptureFaceAnalysis
import dev.cinematic.p0.face.FaceAnalysisBindingKey
import dev.cinematic.p0.face.FaceAnalysisResult
import dev.cinematic.p0.face.FaceAnalysisStatus
import dev.cinematic.p0.face.NormalizedFaceBox
import dev.cinematic.p0.jpegrender.original.Original24PreflightGeometry
import dev.cinematic.p0.rawcapture.OriginalFingerprint
import java.io.IOException
import java.util.concurrent.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class DevelopPhotoInfoTest {
    private val geometry = Original24PreflightGeometry(4080, 3072, 4080, 3072, 1, 4080, 3072)
    private val mlKitKey = FaceAnalysisBindingKey(OriginalFingerprint(100, "a".repeat(64)), geometry, "FULL")
    private val captureKey = mlKitKey.copy(detectorId = CaptureFaceAnalysis.DETECTOR_ID)
    private val box1 = NormalizedFaceBox(.2f, .2f, .4f, .5f)
    private val box2 = NormalizedFaceBox(.5f, .2f, .7f, .5f)

    @Test fun faceAnalysisSourceSwitchesBetweenCaptureRecordAndRedetectedMlKit() {
        val captureFaces = FaceAnalysisResult(FaceAnalysisStatus.VERIFIED_FACES, captureKey, listOf(box1, box2))
        val mlKitFaces = FaceAnalysisResult(FaceAnalysisStatus.VERIFIED_FACES, mlKitKey, listOf(box1))
        val mlKitNone = FaceAnalysisResult(FaceAnalysisStatus.VERIFIED_NONE, mlKitKey, emptyList())

        assertEquals("撮影時の記録（2件）", formatFaceAnalysisInfo(captureFaces))
        assertEquals("現像での検出し直し（1件）", formatFaceAnalysisInfo(mlKitFaces))
        assertEquals("現像での検出し直し（0件）", formatFaceAnalysisInfo(mlKitNone))

        val captureRows = developPhotoInfoRows(DevelopPhotoInfoInput(faceAnalysis = captureFaces)).associate { it.label to it.value }
        val mlKitRows = developPhotoInfoRows(DevelopPhotoInfoInput(faceAnalysis = mlKitFaces)).associate { it.label to it.value }
        assertEquals("撮影時の記録（2件）", captureRows["顔解析"])
        assertEquals("現像での検出し直し（1件）", mlKitRows["顔解析"])
    }

    @Test fun missingAndFailedFaceAnalysisStatesAreReportedExplicitly() {
        assertEquals("なし", formatFaceAnalysisInfo(null))
        assertEquals("失敗（顔解析なし）", formatFaceAnalysisInfo(FaceAnalysisResult.failed(mlKitKey)))
        assertEquals("未準備（顔解析なし）", formatFaceAnalysisInfo(FaceAnalysisResult.notReady(mlKitKey)))
        assertEquals("未実行（顔解析なし）", formatFaceAnalysisInfo(FaceAnalysisResult.notRun(mlKitKey)))
        assertEquals("取消済み（顔解析なし）", formatFaceAnalysisInfo(FaceAnalysisResult.cancelled(mlKitKey)))
    }

    @Test fun baseEvSourceMapsAllEnumValuesAndUnknown() {
        assertEquals("顔測光", formatBaseEvSource(BaseEvSource.FACE))
        assertEquals("中央部測光", formatBaseEvSource(BaseEvSource.CENTRAL_P97))
        assertEquals("不明", formatBaseEvSource(null))
    }

    @Test fun outputDimensionsFormatValidAndUnknownValues() {
        assertEquals("4080 × 3072 px", formatOutputDimensions(4080, 3072))
        assertEquals("不明", formatOutputDimensions(null, 3072))
        assertEquals("不明", formatOutputDimensions(4080, null))
        assertEquals("不明", formatOutputDimensions(0, 3072))
        assertEquals("不明", formatOutputDimensions(4080, -1))
    }

    @Test fun captureMetadataFormatsStandardValuesAndFallsBackToUnknown() {
        assertEquals("100", formatCaptureIso(100))
        assertEquals("不明", formatCaptureIso(null))
        assertEquals("不明", formatCaptureIso(0))
        assertEquals("不明", formatCaptureIso(-50))

        assertEquals("1/1000 s", formatShutterSpeed(0.001))
        assertEquals("1/125 s", formatShutterSpeed(0.008))
        assertEquals("1/4 s", formatShutterSpeed(0.25))
        assertEquals("0.3 s", formatShutterSpeed(0.3))
        assertEquals("0.5 s", formatShutterSpeed(0.5))
        assertEquals("1 s", formatShutterSpeed(1.0))
        assertEquals("2.5 s", formatShutterSpeed(2.5))
        assertEquals("不明", formatShutterSpeed(null))
        assertEquals("不明", formatShutterSpeed(0.0))
        assertEquals("不明", formatShutterSpeed(-0.5))
        assertEquals("不明", formatShutterSpeed(Double.NaN))
        assertEquals("不明", formatShutterSpeed(Double.POSITIVE_INFINITY))

        assertEquals("6.8 mm", formatFocalLength(6.81))
        assertEquals("24 mm", formatFocalLength(24.0))
        assertEquals("50 mm", formatFocalLength(50.0))
        assertEquals("0.04 mm", formatFocalLength(0.04))
        assertEquals("不明", formatFocalLength(null))
        assertEquals("不明", formatFocalLength(0.0))
        assertEquals("不明", formatFocalLength(-3.0))
        assertEquals("不明", formatFocalLength(Double.NaN))
    }

    @Test fun dngExifParsingHandlesStandardTagsFallbacksAndMalformedValues() {
        val standard = parseDngCaptureMetadata { tag ->
            when (tag) {
                ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY -> "400"
                ExifInterface.TAG_EXPOSURE_TIME -> "0.008"
                ExifInterface.TAG_FOCAL_LENGTH -> "6810/1000"
                else -> null
            }
        }
        assertEquals(400, standard.iso)
        assertEquals(0.008, standard.exposureTimeSeconds!!, 1e-9)
        assertEquals(6.81, standard.focalLengthMm!!, 1e-9)

        // Fallback tags: ISO_SPEED and APEX ShutterSpeedValue (Tv = 7 -> 1/128 s), plus multi-value ISO.
        val fallback = parseDngCaptureMetadata { tag ->
            when (tag) {
                ExifInterface.TAG_ISO_SPEED -> "800, 800"
                ExifInterface.TAG_SHUTTER_SPEED_VALUE -> "7/1"
                ExifInterface.TAG_FOCAL_LENGTH -> "24/1"
                else -> null
            }
        }
        assertEquals(800, fallback.iso)
        assertEquals(1.0 / 128.0, fallback.exposureTimeSeconds!!, 1e-9)
        assertEquals(24.0, fallback.focalLengthMm!!, 1e-9)

        // Negative APEX Tv represents >1s exposure (Tv = -1 -> 2s).
        val longExposure = parseDngCaptureMetadata { tag ->
            when (tag) {
                ExifInterface.TAG_SHUTTER_SPEED_VALUE -> "-1"
                else -> null
            }
        }
        assertEquals(2.0, longExposure.exposureTimeSeconds!!, 1e-9)

        // Partial/malformed tags never throw and leave invalid items null -> "不明".
        val partial = parseDngCaptureMetadata { tag ->
            when (tag) {
                ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY -> "200"
                ExifInterface.TAG_EXPOSURE_TIME -> "1/0"
                ExifInterface.TAG_SHUTTER_SPEED_VALUE -> "invalid"
                ExifInterface.TAG_FOCAL_LENGTH -> "-10/2"
                else -> null
            }
        }
        assertEquals(200, partial.iso)
        assertNull(partial.exposureTimeSeconds)
        assertNull(partial.focalLengthMm)

        val rows = developPhotoInfoRows(DevelopPhotoInfoInput(captureMetadata = partial)).associate { it.label to it.value }
        assertEquals("200", rows["ISO"])
        assertEquals("不明", rows["シャッタースピード"])
        assertEquals("不明", rows["焦点距離"])
    }

    @Test fun dngExifReadFailureFallsBackToUnknownWithoutThrowing() {
        val ioFallback = readDngCaptureMetadata { throw IOException("missing exif") }
        assertEquals(DevelopCaptureMetadata.EMPTY, ioFallback)

        val runtimeFallback = readDngCaptureMetadata { throw IllegalArgumentException("corrupt tag") }
        assertEquals(DevelopCaptureMetadata.EMPTY, runtimeFallback)

        val rows = developPhotoInfoRows(DevelopPhotoInfoInput(captureMetadata = ioFallback))
        assertEquals(
            listOf(
                DevelopPhotoInfoRow("出力寸法", "不明"),
                DevelopPhotoInfoRow("ISO", "不明"),
                DevelopPhotoInfoRow("シャッタースピード", "不明"),
                DevelopPhotoInfoRow("焦点距離", "不明"),
                DevelopPhotoInfoRow("顔解析", "なし"),
                DevelopPhotoInfoRow("基準 EV の出典（プレビュー）", "不明"),
            ),
            rows,
        )

        assertThrows(CancellationException::class.java) {
            readDngCaptureMetadata { throw CancellationException("stopped") }
        }
    }

    @Test fun rowsContainAllRequiredItemsInOrder() {
        val captureFaces = FaceAnalysisResult(FaceAnalysisStatus.VERIFIED_FACES, captureKey, listOf(box1))
        val rows = developPhotoInfoRows(
            DevelopPhotoInfoInput(
                outputWidth = 4080,
                outputHeight = 3072,
                captureMetadata = DevelopCaptureMetadata(iso = 100, exposureTimeSeconds = 1.0 / 125.0, focalLengthMm = 6.81),
                faceAnalysis = captureFaces,
                baseEvSource = BaseEvSource.CENTRAL_P97,
            ),
        )
        assertEquals(
            listOf(
                DevelopPhotoInfoRow("出力寸法", "4080 × 3072 px"),
                DevelopPhotoInfoRow("ISO", "100"),
                DevelopPhotoInfoRow("シャッタースピード", "1/125 s"),
                DevelopPhotoInfoRow("焦点距離", "6.8 mm"),
                DevelopPhotoInfoRow("顔解析", "撮影時の記録（1件）"),
                DevelopPhotoInfoRow("基準 EV の出典（プレビュー）", "中央部測光"),
            ),
            rows,
        )
    }
}
