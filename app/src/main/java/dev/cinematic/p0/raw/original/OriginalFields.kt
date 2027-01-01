/* Pillow resampling equations; see assets/third_party/Pillow-LICENSE.txt.
 * Copyright (c) 1997-2011 Secret Labs AB; Copyright (c) 1995-2011 Fredrik Lundh;
 * Copyright (c) 2010 Jeffrey 'Alex' Clark and contributors. */
package dev.cinematic.p0.raw.original

import dev.cinematic.p0.gpu.resample.GpuResampleFilter
import kotlin.math.*

internal typealias OriginalWeights = dev.cinematic.p0.raw.StageClearBlur.Samples

internal fun originalBoxWeights(input: Int, output: Int): Array<OriginalWeights> =
    dev.cinematic.p0.raw.StageClearBlur.samples(input, output, GpuResampleFilter.BOX)

/** Reduced analysis grid in its own coordinates. */
internal class OriginalField(
    private val width: Int,
    private val height: Int,
    private val channels: Int,
    private val values: FloatArray,
) {
    init { require(channels in 1..3 && values.size == width * height * channels) }

    fun reducedRgb(): dev.cinematic.p0.raw.LinearSrgbImage {
        require(channels == 3 && max(width, height) <= 1024)
        return dev.cinematic.p0.raw.LinearSrgbImage(width, height, values)
    }
}

internal object OriginalFields {
    private fun isVerticalFirst(input: OriginalRaster, width: Int, height: Int) =
        input.height - height > 0 && input.height.toLong() - height > 2L * (input.width - width)

    private fun validateGrid(input: OriginalRaster, width: Int, height: Int, channels: Int) {
        require(input.width > 0 && input.height > 0 && input.width.toLong() * 3 <= Int.MAX_VALUE)
        require(width > 0 && height > 0 && channels in 1..3 && width.toLong() * height * channels <= 3L * 1024 * 1024)
        val intermediateWidth = if (isVerticalFirst(input, width, height)) input.width else width
        require(intermediateWidth.toLong() * height * channels <= 16_000_000) { "Analysis field exceeds memory budget" }
    }

    /** BOX reduction holds only a bounded global grid and a row; no full planar intermediate. */
    fun reduce(input: OriginalRaster, width: Int, height: Int, channels: Int, stop: () -> Boolean,
        project: (FloatArray, FloatArray) -> Unit): OriginalField {
        validateGrid(input, width, height, channels)
        // Preserve the original single-grid boundary: file rows validate source samples, and
        // map/LinearSrgbImage consumers validate their results. Do not add a full projection scan.
        return collect(input, PreparedGrid(input, width, height, channels), channels, stop, project)
    }

    /**
     * Global-coordinate BOX reduction restricted to the central quarter [width/4, 3*width/4) x
     * [height/4, 3*height/4). Uses the exact full-frame BOX weights, axis order, and Float32
     * intermediate rounding so every central RGB sample is bit-identical to reduce(...).reducedRgb().
     */
    fun reduceCentralRgb(input: OriginalRaster, width: Int, height: Int, stop: () -> Boolean): FloatArray {
        validateGrid(input, width, height, 3)
        val x0 = width / 4
        val x1 = 3 * width / 4
        val y0 = height / 4
        val y1 = 3 * height / 4
        require(x1 > x0 && y1 > y0) { "Central metering region must be nonempty" }
        val centralWidth = x1 - x0
        val centralHeight = y1 - y0
        val columns = originalBoxWeights(input.width, width)
        val vertical = originalBoxWeights(input.height, height)
        var sxStart = input.width
        var sxEnd = 0
        for (x in x0 until x1) {
            val sample = columns[x]
            if (sample.first < sxStart) sxStart = sample.first
            val sampleEnd = sample.first + sample.weights.size
            if (sampleEnd > sxEnd) sxEnd = sampleEnd
        }
        val sliceWidth = sxEnd - sxStart
        require(sliceWidth > 0) { "Central horizontal support must be nonempty" }
        val contributors = Array<ArrayList<RowContribution>?>(input.height) { null }
        var syStart = input.height
        var syEnd = 0
        for (dy in y0 until y1) {
            val weights = vertical[dy]
            val localDy = dy - y0
            val wArr = weights.weights
            for (offset in wArr.indices) {
                val w = wArr[offset]
                if (w != 0.0) {
                    val sy = weights.first + offset
                    var list = contributors[sy]
                    if (list == null) {
                        list = ArrayList(2)
                        contributors[sy] = list
                    }
                    list.add(RowContribution(localDy, w))
                    if (sy < syStart) syStart = sy
                    if (sy + 1 > syEnd) syEnd = sy + 1
                }
            }
        }
        require(syStart < syEnd) { "Central vertical support must be nonempty" }
        val verticalFirst = isVerticalFirst(input, width, height)
        val intermediateWidth = if (verticalFirst) sliceWidth else centralWidth
        val accum = DoubleArray(intermediateWidth * centralHeight * 3)
        val horizontal = if (verticalFirst) null else FloatArray(centralWidth * 3)
        val sliceSize = sliceWidth * 3
        fun acceptRow(sy: Int, sliceRgb: FloatArray) {
            val contribs = contributors[sy] ?: return
            if (!verticalFirst) {
                val h = requireNotNull(horizontal)
                for (lx in 0 until centralWidth) {
                    val sample = columns[x0 + lx]
                    val wArr = sample.weights
                    var base = (sample.first - sxStart) * 3
                    var r = 0.0
                    var g = 0.0
                    var b = 0.0
                    for (dx in 0 until wArr.size) {
                        val w = wArr[dx]
                        r += sliceRgb[base] * w
                        g += sliceRgb[base + 1] * w
                        b += sliceRgb[base + 2] * w
                        base += 3
                    }
                    val outBase = lx * 3
                    h[outBase] = r.toFloat()
                    h[outBase + 1] = g.toFloat()
                    h[outBase + 2] = b.toFloat()
                }
                val hSize = h.size
                for (k in 0 until contribs.size) {
                    val entry = contribs[k]
                    val weight = entry.weight
                    val dstBase = entry.localDy * hSize
                    for (i in 0 until hSize) {
                        accum[dstBase + i] += h[i] * weight
                    }
                }
            } else {
                for (k in 0 until contribs.size) {
                    val entry = contribs[k]
                    val weight = entry.weight
                    val dstBase = entry.localDy * sliceSize
                    for (i in 0 until sliceSize) {
                        accum[dstBase + i] += sliceRgb[i] * weight
                    }
                }
            }
        }
        originalCheckpoint(stop)
        if (input is OriginalRasterFile && input.isRgb16) {
            var next = syStart
            input.readRgb16Window(syStart, syEnd, sxStart, sxEnd, stop) { sy, sliceRgb ->
                require(sy == next && sy < syEnd && sliceRgb.size == sliceSize) { "Invalid original raster row" }
                originalCheckpoint(stop)
                acceptRow(sy, sliceRgb)
                next++
            }
            require(next == syEnd) { "Incomplete original raster" }
        } else {
            // Non-RGB16 files (Float32) and synthetic rasters walk every row to preserve full-frame checks.
            val sliceRgb = if (sxStart == 0 && sxEnd == input.width) null else FloatArray(sliceSize)
            var next = 0
            input.rows(stop) { y, rgb ->
                require(y == next && y < input.height && rgb.size == input.width * 3) { "Invalid original raster row" }
                if (y in syStart until syEnd && contributors[y] != null) {
                    originalCheckpoint(stop)
                    val rowSlice = if (sliceRgb == null) rgb else {
                        rgb.copyInto(sliceRgb, 0, sxStart * 3, sxEnd * 3)
                        sliceRgb
                    }
                    acceptRow(y, rowSlice)
                }
                next++
            }
            require(next == input.height) { "Incomplete original raster" }
        }
        originalCheckpoint(stop)
        if (!verticalFirst) return FloatArray(accum.size) { accum[it].toFloat() }
        val out = FloatArray(centralWidth * centralHeight * 3)
        for (ly in 0 until centralHeight) {
            originalCheckpoint(stop)
            val rowAccBase = ly * sliceSize
            val rowOutBase = ly * centralWidth * 3
            for (lx in 0 until centralWidth) {
                val sample = columns[x0 + lx]
                val wArr = sample.weights
                var accBase = rowAccBase + (sample.first - sxStart) * 3
                var r = 0.0
                var g = 0.0
                var b = 0.0
                for (dx in 0 until wArr.size) {
                    val w = wArr[dx]
                    r += accum[accBase].toFloat() * w
                    g += accum[accBase + 1].toFloat() * w
                    b += accum[accBase + 2].toFloat() * w
                    accBase += 3
                }
                val outBase = rowOutBase + lx * 3
                out[outBase] = r.toFloat()
                out[outBase + 1] = g.toFloat()
                out[outBase + 2] = b.toFloat()
            }
        }
        return out
    }

    private class RowContribution(val localDy: Int, val weight: Double)

    private fun collect(input: OriginalRaster, grid: PreparedGrid, channels: Int, stop: () -> Boolean,
        project: (FloatArray, FloatArray) -> Unit): OriginalField {
        val projected = FloatArray(input.width * channels)
        var next = 0
        originalCheckpoint(stop)
        input.rows(stop) { y, rgb ->
            require(y == next && y < input.height && rgb.size == input.width * 3) { "Invalid original raster row" }
            project(rgb, projected)
            originalCheckpoint(stop)
            grid.accept(y, projected)
            next++
        }
        require(next == input.height) { "Incomplete original raster" }
        // rows() returning includes the reader's close acknowledgement. No fields escape earlier.
        originalCheckpoint(stop)
        return grid.finish()
    }

    private class PreparedGrid(private val input: OriginalRaster, private val width: Int, private val height: Int,
        private val channels: Int) {
        private val columns = originalBoxWeights(input.width, width)
        private val vertical = originalBoxWeights(input.height, height)
        private val contributors = Array(input.height) { ArrayList<RowContribution>(2) }.also { contributors ->
            vertical.forEachIndexed { y, weights -> weights.weights.forEachIndexed { dy, w ->
                if (w != 0.0) contributors[weights.first + dy].add(RowContribution(y, w))
            } }
        }
        private val verticalFirst = isVerticalFirst(input, width, height)
        private val intermediateWidth = if (verticalFirst) input.width else width
        private val accum = DoubleArray(intermediateWidth * height * channels)
        private val horizontal = FloatArray(width * channels)

        fun accept(y: Int, projected: FloatArray) {
            if (!verticalFirst) repeat(width) { x -> repeat(channels) { c ->
                val weights = columns[x]
                var value = 0.0
                weights.weights.indices.forEach { dx -> value += projected[(weights.first + dx) * channels + c] * weights.weights[dx] }
                horizontal[x * channels + c] = value.toFloat()
            } }
            val row = if (verticalFirst) projected else horizontal
            val entries = contributors[y]
            for (k in entries.indices) {
                val entry = entries[k]
                val dstBase = entry.localDy * row.size
                for (i in row.indices) accum[dstBase + i] += row[i] * entry.weight
            }
        }

        fun finish(): OriginalField {
            val values = if (!verticalFirst) FloatArray(accum.size) { accum[it].toFloat() } else {
                FloatArray(width * height * channels).also { out ->
                    repeat(height) { y -> repeat(width) { x -> repeat(channels) { c ->
                        val weights = columns[x]
                        var value = 0.0
                        weights.weights.indices.forEach { dx ->
                            value += accum[(y * intermediateWidth + weights.first + dx) * channels + c].toFloat() * weights.weights[dx]
                        }
                        out[(y * width + x) * channels + c] = value.toFloat()
                    } } }
                }
            }
            return OriginalField(width, height, channels, values)
        }
    }
}
