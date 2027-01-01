package dev.cinematic.p0.gpu

import dev.cinematic.p0.raw.FaceMask
import dev.cinematic.p0.raw.StageClearFaceGuard
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/** Collect the reduced pre-shoulder image in display order, in one frame or export bands. */
internal class GpuFaceGuard(private val mask: FaceMask, bandHeight: Int) {
    private val width = mask.width
    private val buffer = ByteBuffer.allocateDirect(width * minOf(mask.height, bandHeight) * 16)
        .order(ByteOrder.nativeOrder()).asFloatBuffer()
    private val luminance = FloatArray(width * mask.height)
    private var rows = 0

    fun accept(origin: Int, texture: GpuTexture) {
        require(texture.width == width)
        acceptRows(origin, texture.height) { destination ->
            val egl = texture.context
            val transfer = egl.pixelTransferOperations
            transfer.prepareReadback(texture.framebufferId)
            transfer.readRgbaFloat(width, texture.height, destination)
            egl.checkGl("read face guard analysis band")
        }
    }

    fun acceptRows(origin: Int, height: Int, read: (FloatBuffer) -> Unit) {
        if (origin == 0) rows = 0
        require(origin == rows && height in 1..(mask.height - origin) && height * width * 4 <= buffer.capacity())
        buffer.clear()
        read(buffer)
        repeat(height * width) { p ->
            val i = p * 4
            luminance[origin * width + p] = StageClearFaceGuard.luminance(buffer[i], buffer[i + 1], buffer[i + 2])
        }
        rows += height
    }

    fun factor(): Double {
        check(rows == mask.height)
        return StageClearFaceGuard.factor(mask) { luminance[it] }
    }
}
