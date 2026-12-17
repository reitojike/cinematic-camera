package dev.cinematic.p0.raw.original

import dev.cinematic.p0.raw.resize
import dev.cinematic.p0.gpu.resample.GpuResampleFilter
import dev.cinematic.p0.raw.FloatPlane
import dev.cinematic.p0.raw.StageClearBlur
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test

class OriginalFieldsTest {

    @Test fun rgb16ReductionMatchesDivisionAndBoxBitForBit() {
        for ((width, height) in listOf(257 to 89, 89 to 257)) {
            val file = File.createTempFile("box-reference", ".rgb")
            try {
                val bytes = ByteBuffer.allocate(width * height * 6).order(ByteOrder.LITTLE_ENDIAN)
                repeat(width * height * 3) { bytes.putShort((it * 40503).toShort()) }
                file.writeBytes(bytes.array())
                val source = OriginalRasterFile(file, width, height, 2)
                val actual = OriginalFields.reduce(source, 31, 19, 3, { false }) { rgb, out ->
                    rgb.copyInto(out)
                }.reducedRgb()
                for (c in 0..2) {
                    val plane = FloatPlane(width, height, FloatArray(width * height) {
                        (bytes.getShort((it * 3 + c) * 2).toInt() and 65535) / 65535f
                    })
                    val expected = StageClearBlur.resize(plane, 31, 19, GpuResampleFilter.BOX)
                    repeat(31 * 19) { i ->
                        assertEquals(expected[i].toRawBits(), actual[i * 3 + c].toRawBits())
                    }
                }
                assertFalse(source.hasPendingOwners)
            } finally {
                assertTrue(file.delete())
            }
        }
    }

    @Test fun singleReduceMatchesBoxReferenceForBothAxisOrders() {
        for ((width, height) in listOf(47 to 31, 29 to 97, 1 to 17, 17 to 1)) {
            val source = Raster(width, height)
            val field = OriginalFields.reduce(source, 7, 11, 3, { false }, project = ::project).reducedRgb()
            val pixels = FloatArray(width * height * 3)
            val rgb = FloatArray(width * 3)
            val projected = FloatArray(rgb.size)
            repeat(height) { y ->
                fill(y, rgb)
                project(rgb, projected)
                projected.copyInto(pixels, y * rgb.size)
            }
            for (channel in 0..2) {
                val plane = FloatPlane(width, height, FloatArray(width * height) { pixels[it * 3 + channel] })
                val expected = StageClearBlur.resize(plane, 7, 11, GpuResampleFilter.BOX)
                repeat(expected.width * expected.height) { pixel ->
                    assertEquals(expected[pixel].toRawBits(), field[pixel * 3 + channel].toRawBits())
                }
            }
            assertEquals(1, source.walks)
            assertEquals(1, source.closes)
        }
    }

    @Test fun malformedRasterRowsAndIncompleteWalkFail() {
        for (mode in listOf("short", "extra", "skip", "repeat", "negative", "length")) {
            val source = Raster(48, 32).also { it.mode = mode }
            assertThrows(IllegalArgumentException::class.java) {
                OriginalFields.reduce(source, 2, 2, 3, { false }, project = ::project)
            }
            assertEquals(1, source.walks)
            assertEquals(1, source.closes)
            assertEquals(0, source.open)
        }
    }

    @Test fun singleGridStillRejectsNanAndShortPhysicalRasterAtTheExistingReadBoundary() {
        for (nan in listOf(true, false)) {
            val root = Files.createTempDirectory("single-field-source-failure").toFile()
            val file = File(root, "source.rgb")
            val bytes = ByteBuffer.allocate(4 * 4 * 3 * Float.SIZE_BYTES).order(ByteOrder.LITTLE_ENDIAN)
                .apply { repeat(4 * 4 * 3) { putFloat(if (nan && it == 0) Float.NaN else .5f) } }.array()
            file.writeBytes(if (nan) bytes else bytes.copyOf(bytes.size - Float.SIZE_BYTES))
            val source = OriginalRasterFile(file, 4, 4)
            var projects = 0
            try {
                assertThrows(IOException::class.java) {
                    OriginalFields.reduce(source, 2, 2, 3, { false }) { rgb, out -> projects++; rgb.copyInto(out) }
                }
                assertEquals(0, projects)
                assertFalse(source.hasPendingOwners)
            } finally {
                source.closePending()
                assertTrue(file.delete())
                assertTrue(root.delete())
            }
        }
    }

    @Test fun singleGridInvalidProjectionIsRejectedByLinearImageConsumerWithoutChangingProducerBoundary() {
        val source = Raster(48, 32)
        var projects = 0
        val field = OriginalFields.reduce(source, 2, 2, 3, { false }) { _, out ->
            projects++; out.fill(Float.NaN)
        }
        // Single-grid fields were never a completion proof. Keep their original validation boundary
        // at the image consumer rather than introducing an extra full input scan in the producer.
        assertEquals(source.height, projects)
        assertEquals(1, source.closes)
        assertThrows(IllegalArgumentException::class.java) { field.reducedRgb() }
    }

    private fun project(rgb: FloatArray, out: FloatArray) {
        out.indices.forEach { out[it] = rgb[it] * .73f + .17f }
    }

    private fun fill(y: Int, row: FloatArray) {
        row.indices.forEach { i -> row[i] = (((i * 73L + y * 113 + i / 7 * 19) % 257) - 41) / 19f }
        row[0] = -3.25f; row[row.lastIndex] = 32.75f + y * .01f
    }

    private inner class Raster(override val width: Int, override val height: Int) : OriginalRaster {
        var walks = 0; var closes = 0; var open = 0
        var mode = "normal"
        override fun rows(stop: () -> Boolean, consume: (Int, FloatArray) -> Unit) {
            walks++; open++
            try {
                val row = FloatArray(width * 3 - if (mode == "length") 1 else 0)
                val count = height + when (mode) { "short" -> -1; "extra" -> 1; else -> 0 }
                repeat(count) { y ->
                    originalCheckpoint(stop)
                    fill(y, row)
                    consume(when (mode) { "skip" -> y + 1; "repeat" -> 0; "negative" -> -1; else -> y }, row)
                }
            } finally {
                closes++
                open--
            }
        }
    }
}
