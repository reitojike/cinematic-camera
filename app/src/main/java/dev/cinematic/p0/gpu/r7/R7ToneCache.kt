package dev.cinematic.p0.gpu.r7

import dev.cinematic.p0.gpu.GpuTexture

/** 写真ごとに一枚だけ所有する。EV と ROI は後続の foundation で初めて使う。 */
internal class R7ToneCache : AutoCloseable {
    private var input: GpuTexture? = null
    private var warmth = 0.0
    private var tone: GpuTexture? = null

    fun lookup(source: GpuTexture, value: Double, recompute: Boolean, stageTap: Boolean, smoothLogTap: Boolean): GpuTexture? {
        if (!recompute && !stageTap && !smoothLogTap && input === source && warmth == value) return tone
        close()
        return null
    }

    fun retain(source: GpuTexture, value: Double, texture: GpuTexture) {
        check(tone == null)
        input = source
        warmth = value
        tone = texture
    }

    override fun close() {
        tone?.close()
        tone = null
        input = null
    }
}
