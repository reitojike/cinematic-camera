package dev.cinematic.p0.face

import android.graphics.Bitmap
import dev.cinematic.p0.gpu.GpuPreviewInputSize
import dev.cinematic.p0.raw.LinearSrgbImage
import dev.cinematic.p0.raw.StageClearColor
import java.util.concurrent.CancellationException
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Detection-only display transform (design §2.2, Candidate A §2.3).
 * Input must be a BOX-reduced linear sRGB/D65 AS_SHOT raster in the visible coordinate system
 * (long edge <= 1024, pixels <= 786,432). Never uses embedded JPEG or histogram equalization.
 * Output pixels are used exclusively for face detection, never for metering or look rendering.
 */
internal object FaceDetectionInput {
    const val VERSION = "box-l1024-p786432-central-p97-baseev-srgb8-v1"

    /**
     * Pure JVM conversion: linear AS_SHOT -> exposure normalization by central-p97 base EV ->
     * sRGB OETF -> opaque 8-bit ARGB_8888.
     */
    fun toArgb8888(
        image: LinearSrgbImage,
        meteredBaseEv: Double,
        shouldStop: () -> Boolean = { false },
    ): IntArray {
        GpuPreviewInputSize.checkSupported(image.width, image.height)
        require(meteredBaseEv.isFinite()) { "meteredBaseEv must be finite" }
        val gain = 2.0.pow(meteredBaseEv).toFloat()
        require(gain.isFinite() && gain > 0f) { "Detection exposure gain must be positive and finite" }
        val pixels = IntArray(image.pixelCount)
        val width = image.width
        for (y in 0 until image.height) {
            if (shouldStop()) throw CancellationException("Face detection input transform stopped")
            var src = y * width * 3
            var dst = y * width
            for (x in 0 until width) {
                val r = encodeChannel(image[src] * gain)
                val g = encodeChannel(image[src + 1] * gain)
                val b = encodeChannel(image[src + 2] * gain)
                pixels[dst] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                src += 3
                dst++
            }
        }
        return pixels
    }

    /** Create an opaque ARGB_8888 Bitmap for InputImage.fromBitmap(bitmap, 0). Caller owns recycle(). */
    fun toBitmap(
        image: LinearSrgbImage,
        meteredBaseEv: Double,
        shouldStop: () -> Boolean = { false },
    ): Bitmap {
        val argb = toArgb8888(image, meteredBaseEv, shouldStop)
        if (shouldStop()) throw CancellationException("Face detection bitmap allocation stopped")
        return Bitmap.createBitmap(image.width, image.height, Bitmap.Config.ARGB_8888).apply {
            setHasAlpha(false)
            setPixels(argb, 0, image.width, 0, 0, image.width, image.height)
        }
    }

    private fun encodeChannel(linearExposed: Float): Int {
        val srgb = StageClearColor.linearToUnit(linearExposed)
        return (srgb * 255f).roundToInt().coerceIn(0, 255)
    }
}
