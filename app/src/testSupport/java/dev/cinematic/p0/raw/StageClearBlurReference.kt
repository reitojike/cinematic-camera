/*
 * Pillow-compatible resampling; see assets/third_party/Pillow-LICENSE.txt.
 * Copyright (c) 1997-2011 Secret Labs AB
 * Copyright (c) 1995-2011 Fredrik Lundh and contributors
 * Copyright (c) 2010 Jeffrey 'Alex' Clark and contributors
 */
package dev.cinematic.p0.raw

import dev.cinematic.p0.gpu.resample.GpuResampleFilter

internal fun StageClearBlur.plane(input: FloatPlane, radiusFraction: Double): FloatPlane {
    val (width, height) = reducedSize(input.width, input.height, radiusFraction)
    val reduced = resize(input, width, height, GpuResampleFilter.BOX)
    return resize(reduced, input.width, input.height, GpuResampleFilter.BILINEAR)
}

internal fun StageClearBlur.rgb(input: LinearSrgbImage, radiusFraction: Double): LinearSrgbImage {
    // Validate before allocating any channel buffers.
    reducedSize(input.width, input.height, radiusFraction)
    return input.mapChannels { plane(it, radiusFraction) }
}
/** Float32 planar full-frame resize only; weights/accumulator are double, axes round to float. */
internal fun StageClearBlur.resize(input: FloatPlane, width: Int, height: Int, filter: GpuResampleFilter): FloatPlane {
    require(width > 0 && height > 0 && width.toLong() * height <= Int.MAX_VALUE) {
        "Resized plane must fit a nonempty packed array"
    }
    if (input.width == width && input.height == height) return input
    val heightCut = input.height.toLong() - height
    val widthCut = input.width.toLong() - width
    // Pillow 13 chooses the smaller temporary when the vertical reduction dominates.
    val verticalFirst = heightCut > 0 && heightCut > 2 * widthCut
    return if (verticalFirst) {
        horizontal(vertical(input, height, filter), width, filter)
    } else {
        vertical(horizontal(input, width, filter), height, filter)
    }
}
private fun horizontal(input: FloatPlane, width: Int, filter: GpuResampleFilter): FloatPlane {
    if (width == input.width) return input
    require(width.toLong() * input.height <= Int.MAX_VALUE) { "Horizontal intermediate is too large" }
    val columns = StageClearBlur.samples(input.width, width, filter)
    val values = FloatArray(width * input.height)
    repeat(input.height) { y ->
        repeat(width) { x ->
            val sample = columns[x]
            var value = 0.0
            for (i in sample.weights.indices) value += input[y * input.width + sample.first + i] * sample.weights[i]
            values[y * width + x] = value.toFloat()
        }
    }
    return FloatPlane.takeOwnership(width, input.height, values)
}

private fun vertical(input: FloatPlane, height: Int, filter: GpuResampleFilter): FloatPlane {
    if (height == input.height) return input
    require(height.toLong() * input.width <= Int.MAX_VALUE) { "Vertical intermediate is too large" }
    val rows = StageClearBlur.samples(input.height, height, filter)
    val values = FloatArray(input.width * height)
    repeat(height) { y ->
        val sample = rows[y]
        repeat(input.width) { x ->
            var value = 0.0
            for (i in sample.weights.indices) value += input[(sample.first + i) * input.width + x] * sample.weights[i]
            values[y * input.width + x] = value.toFloat()
        }
    }
    return FloatPlane.takeOwnership(input.width, height, values)
}
