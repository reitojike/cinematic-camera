package dev.cinematic.p0

import android.content.Context
import android.graphics.ImageFormat
import android.os.Build
import androidx.camera.core.ImageCapture
import java.io.File

internal fun probePhotoSources(captureFormat: Int, raw: File, jpeg: File): List<PhotoSource> =
    when (captureFormat) {
        ImageCapture.OUTPUT_FORMAT_RAW_JPEG -> listOf(PhotoSource(raw, PhotoFormat.DNG), PhotoSource(jpeg, PhotoFormat.JPEG))
        ImageCapture.OUTPUT_FORMAT_RAW -> listOf(PhotoSource(raw, PhotoFormat.DNG))
        else -> listOf(PhotoSource(jpeg, PhotoFormat.JPEG))
    }

internal fun probePhotoCallbackFormats(sources: List<PhotoSource>): Set<Int> =
    sources.map { if (it.format == PhotoFormat.DNG) ImageFormat.RAW_SENSOR else ImageFormat.JPEG }.toSet()

internal fun logProbePhotoMetadata(
    sources: List<PhotoSource>,
    token: String,
    captureRotation: Int?,
    captureSettings: StillExposureTarget?,
    log: ProbeLog,
) {
    sources.forEach { source ->
        try {
            val orientationExif = android.media.ExifInterface(source.file)
            log.write("IMAGE_ORIENTATION token=$token requestedTargetRotation=$captureRotation actualExifOrientation=${orientationExif.getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION, android.media.ExifInterface.ORIENTATION_UNDEFINED)}; viewerValidation=UNVERIFIED")
            if (captureSettings != null) {
                val storedIso = orientationExif.getAttribute("PhotographicSensitivity") ?: orientationExif.getAttribute("ISOSpeedRatings")
                log.write("STILL_STORED_METADATA token=$token mime=${source.format.mimeType} fixedTarget=${captureSettings.plan.capture} storedIso=$storedIso storedExposureSeconds=${orientationExif.getAttribute(android.media.ExifInterface.TAG_EXPOSURE_TIME)}; metadata only, not full RAW decode or pixel brightness proof")
            }
            if (source.format == PhotoFormat.JPEG) {
                val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                android.graphics.BitmapFactory.decodeFile(source.file.absolutePath, bounds)
                log.write("IMAGE_METADATA token=$token mime=image/jpeg encodedSize=${bounds.outWidth}x${bounds.outHeight}; viewerValidation=UNVERIFIED")
            } else {
                val exif = android.media.ExifInterface(source.file)
                log.write("IMAGE_METADATA token=$token mime=image/x-adobe-dng exifWidth=${exif.getAttribute(android.media.ExifInterface.TAG_IMAGE_WIDTH)} exifHeight=${exif.getAttribute(android.media.ExifInterface.TAG_IMAGE_LENGTH)}; notFullRawDecodeProof")
            }
        } catch (metadataFailure: Exception) {
            log.write("IMAGE_METADATA_UNAVAILABLE token=$token ${metadataFailure.message}; source retained for publication")
        }
    }
}

internal fun publishProbePhotos(
    context: Context,
    sources: List<PhotoSource>,
    onPublisherCreated: (PhotoPublisher) -> Unit,
): List<PublishedPhoto> {
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        PhotoPublisher(AndroidImageStore(context.applicationContext.contentResolver)).also(onPublisherCreated).publish(sources)
    } else throw IllegalStateException("MediaStore saving requires Android 10+")
}
