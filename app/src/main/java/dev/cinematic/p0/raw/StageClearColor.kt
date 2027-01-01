package dev.cinematic.p0.raw

import kotlin.math.pow

/** Shared PC float32 OKLab boundary. Signed cube roots retain out-of-gamut RGB. */
internal object StageClearColor {
    /** Orton's display-domain transfer deliberately clips; shoulder's unbounded transfer is separate. */
    fun linearToUnit(value: Float): Float {
        val v = value.coerceIn(0f, 1f)
        return if (v <= .0031308f) 12.92f * v else 1.055f * v.pow(1f / 2.4f) - .055f
    }

}
