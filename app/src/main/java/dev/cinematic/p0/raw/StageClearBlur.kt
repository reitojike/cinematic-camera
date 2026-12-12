/*
 * Pillow-compatible resampling; see assets/third_party/Pillow-LICENSE.txt.
 * Copyright (c) 1997-2011 Secret Labs AB
 * Copyright (c) 1995-2011 Fredrik Lundh and contributors
 * Copyright (c) 2010 Jeffrey 'Alex' Clark and contributors
 */
package dev.cinematic.p0.raw

import dev.cinematic.p0.gpu.resample.GpuResampleFilter
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.round

/** r10_iconic.blur / blur_rgb numerical boundary, not the full Stage Clear look. */
internal object StageClearBlur {
    internal fun reducedSize(width: Int, height: Int, radiusFraction: Double): Pair<Int, Int> {
        require(width > 0 && height > 0) { "Blur dimensions must be positive" }
        require(radiusFraction.isFinite() && radiusFraction >= 0) { "Radius must be finite and nonnegative" }
        val cell = max(radiusFraction * max(width, height), 1.0)
        // kotlin.math.round, unlike roundToInt, matches Python's ties-to-even.
        return max(2, round(width / cell).toInt()) to max(2, round(height / cell).toInt())
    }

    internal data class Samples(val first: Int, val weights: DoubleArray)

    internal fun samples(inputSize: Int, outputSize: Int, filter: GpuResampleFilter): Array<Samples> {
        // Pillow's full-frame box endpoints are float32 even though coefficients are double.
        val scale = inputSize.toFloat().toDouble() / outputSize
        val footprint = max(scale, 1.0)
        val support = footprint * when (filter) {
            GpuResampleFilter.BOX -> .5
            GpuResampleFilter.BILINEAR -> 1.0
            GpuResampleFilter.BICUBIC -> 2.0
        }
        val inverse = 1.0 / footprint
        return Array(outputSize) { destination ->
            val centre = (destination + .5) * scale
            // C conversion truncates toward zero here; floor differs at the left boundary.
            val first = max(0, (centre - support + .5).toInt())
            val end = minOf(inputSize, (centre + support + .5).toInt())
            val weights = DoubleArray(end - first) { offset ->
                val distance = (first + offset - centre + .5) * inverse
                when (filter) {
                    GpuResampleFilter.BOX -> if (distance > -.5 && distance <= .5) 1.0 else 0.0
                    GpuResampleFilter.BILINEAR -> max(0.0, 1 - abs(distance))
                    // Pillow's cubic convolution, a=-0.5; negative lobes are intentional.
                    GpuResampleFilter.BICUBIC -> abs(distance).let { x ->
                        when {
                            x < 1 -> ((1.5 * x - 2.5) * x) * x + 1
                            x < 2 -> (((-.5 * x + 2.5) * x - 4) * x) + 2
                            else -> 0.0
                        }
                    }
                }
            }
            val total = weights.sum()
            if (total != 0.0) for (i in weights.indices) weights[i] /= total
            Samples(first, weights)
        }
    }

}
