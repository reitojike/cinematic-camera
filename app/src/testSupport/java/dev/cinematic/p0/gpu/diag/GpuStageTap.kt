package dev.cinematic.p0.gpu.diag

import dev.cinematic.p0.raw.unitToLinear
import dev.cinematic.p0.gpu.DefaultStageClearGpu
import dev.cinematic.p0.gpu.GpuRenderParams
import dev.cinematic.p0.gpu.GpuStagePoint
import dev.cinematic.p0.gpu.StageClearGpuPhoto
import dev.cinematic.p0.gpu.GpuExecutionContext
import dev.cinematic.p0.gpu.GpuFence
import dev.cinematic.p0.gpu.GpuFenceSite
import dev.cinematic.p0.gpu.GpuTexture
import dev.cinematic.p0.raw.FloatPlane
import dev.cinematic.p0.raw.LinearSrgbImage
import dev.cinematic.p0.raw.StageClearColor
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** 試験・診断専用。製品プレビューは読み戻しを呼ばない。 */
internal object GpuStageTap {
    fun readRgb(egl: GpuExecutionContext, texture: GpuTexture, stop: () -> Boolean = { false }): LinearSrgbImage {
        require(texture.format == GpuTexture.Format.RGBA32F)
        val rgba = readRgba(egl, texture, stop)
        val rgb = FloatArray(texture.width * texture.height * 3)
        for (i in 0 until texture.width * texture.height) for (c in 0..2) rgb[i * 3 + c] = rgba.get(i * 4 + c)
        return LinearSrgbImage.takeOwnership(texture.width, texture.height, rgb)
    }
    fun readPlane(egl: GpuExecutionContext, texture: GpuTexture, stop: () -> Boolean = { false }): FloatPlane {
        require(texture.format == GpuTexture.Format.R32F)
        val rgba = readRgba(egl, texture, stop)
        return FloatPlane.takeOwnership(texture.width, texture.height, FloatArray(texture.width * texture.height) { rgba.get(it * 4) })
    }
    private fun readRgba(egl: GpuExecutionContext, texture: GpuTexture, stop: () -> Boolean): java.nio.FloatBuffer {
        texture.requireContext(egl)
        GpuFence(egl).use { it.await(GpuFenceSite.DIAGNOSTIC_READ, stop = stop) }
        val bytes = Math.multiplyExact(Math.multiplyExact(texture.width, texture.height), 16)
        val rgba = ByteBuffer.allocateDirect(bytes).order(ByteOrder.nativeOrder()).asFloatBuffer()
        val pixelTransfer = egl.pixelTransferOperations
        pixelTransfer.prepareReadback(texture.framebufferId)
        pixelTransfer.readRgbaFloat(texture.width, texture.height, rgba)
        egl.checkGl("read stage tap")
        return rgba
    }
}

internal fun DefaultStageClearGpu.renderForTest(
    photo: StageClearGpuPhoto,
    params: GpuRenderParams,
    tap: GpuStagePoint,
): LinearSrgbImage {
    var result: LinearSrgbImage? = null
    observeStage(photo, params, tap) { egl, texture ->
        check(result == null) { "GPU pipeline emitted duplicate $tap" }
        result = readTap(egl, texture)
    }
    return checkNotNull(result) { "GPU pipeline did not emit $tap" }
}

private fun readTap(egl: GpuExecutionContext, texture: GpuTexture): LinearSrgbImage = when (texture.format) {
    GpuTexture.Format.RGBA32F -> GpuStageTap.readRgb(egl, texture)
    GpuTexture.Format.R32F -> {
        val plane = GpuStageTap.readPlane(egl, texture)
        LinearSrgbImage.takeOwnership(texture.width, texture.height,
            FloatArray(texture.width * texture.height * 3) { plane[it / 3] })
    }
    GpuTexture.Format.RGBA8 -> {
        texture.requireContext(egl)
        GpuFence(egl).use { it.await(GpuFenceSite.STAGE_CLEAR_READ) }
        val bytes = ByteBuffer.allocateDirect(texture.width * texture.height * 4)
        val pixelTransfer = egl.pixelTransferOperations
        pixelTransfer.prepareReadback(texture.framebufferId)
        pixelTransfer.readRgba8(texture.width, texture.height, bytes)
        egl.checkGl("read DISPLAY8 tap")
        // Preserve the public linear-RGB return type. Re-encoding these quantized values
        // recovers the exact display bytes; never label normalized sRGB bytes as linear RGB.
        LinearSrgbImage.takeOwnership(texture.width, texture.height,
            FloatArray(texture.width * texture.height * 3) { i ->
                StageClearColor.unitToLinear((bytes.get(i / 3 * 4 + i % 3).toInt() and 255) / 255f)
            })
    }
    else -> error("Unsupported stage tap format: ${texture.format}")
}
