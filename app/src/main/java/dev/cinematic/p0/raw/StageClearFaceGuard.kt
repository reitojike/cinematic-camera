package dev.cinematic.p0.raw

import dev.cinematic.p0.gpu.constants.StageClearV1
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.pow

internal object StageClearFaceGuard {
    private val luma = StageClearV1.LUMA

    /** NumPy percentile(..., 90), method=linear, after encoding the float32 luminance. */
    fun factor(image: LinearSrgbImage, faces: FaceMask): Double {
        faces.requireAligned(image)
        var count = 0
        repeat(image.pixelCount) { if (faces[it] > .5f) count++ }
        if (count < 50) return 1.0
        val display = DoubleArray(count)
        var next = 0
        repeat(image.pixelCount) { p ->
            if (faces[p] > .5f) display[next++] = encode(luminance(image, p).toDouble()).toFloat().toDouble()
        }
        display.sort()
        val rank = (count - 1) * .9
        val lo = floor(rank).toInt()
        val hi = ceil(rank).toInt()
        val top = display[lo] + (display[hi] - display[lo]) * (rank - lo)
        if (top <= StageClearV1.FACE_LIMIT) return 1.0
        return max(decode(StageClearV1.FACE_LIMIT) / decode(top), 2.0.pow(-StageClearV1.MAX_CUT_EV))
    }

    private fun encode(linear: Double): Double {
        val y = max(linear, 0.0)
        return if (y <= .0031308) 12.92 * y else 1.055 * y.pow(1 / 2.4) - .055
    }

    private fun decode(display: Double): Double {
        val u = max(display, 0.0)
        return if (u <= .04045) u / 12.92 else ((u + .055) / 1.055).pow(2.4)
    }

    private fun luminance(image: LinearSrgbImage, pixel: Int): Float {
        val i = pixel * 3
        return image[i] * luma[0] + image[i + 1] * luma[1] + image[i + 2] * luma[2]
    }
}
