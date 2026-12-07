package dev.cinematic.p0.rawcapture

import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream
import java.io.IOException

/** Input profile state reported by Original24 renders. The strict publication evidence that persisted it is retired. */
internal enum class AutoInputProfile { SUPPORTED, UNKNOWN }

internal interface AutoReadOnlyDescriptor : Closeable { val fd: Int }
internal interface AutoRenderIo {
    fun openOriginal(): InputStream
    fun openOriginalDescriptor(): AutoReadOnlyDescriptor
    fun openOutput(): OutputStream
    /** Same private attempt after successful writer close, never a preview/source/public URI. */
    fun openOutputRead(): InputStream = throw IOException("Attempt readback unavailable")
}
