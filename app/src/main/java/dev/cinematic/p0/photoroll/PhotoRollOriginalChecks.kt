package dev.cinematic.p0.photoroll

import java.io.Closeable
import java.io.FilterInputStream
import java.io.InputStream

/** Retains failed-close cursors/streams; read cancellation is never a close acknowledgement. */
internal class PhotoRollReadResources {
    private val pending = mutableListOf<Closeable>()
    @Volatile var finished = false
    @Synchronized private fun track(resource: Closeable) { pending += resource }
    @Synchronized private fun close(resource: Closeable) {
        if (pending.none { it === resource }) return
        resource.close()
        pending.removeAll { it === resource }
    }
    fun open(create: () -> InputStream): InputStream {
        val resource = create().also(::track)
        return object : FilterInputStream(resource) { override fun close() = this@PhotoRollReadResources.close(resource) }
    }
    fun <T : Closeable, R> useOwned(resource: T, block: (T) -> R): R {
        track(resource)
        var failure: Throwable? = null
        try { return block(resource) }
        catch (error: Throwable) { failure = error; throw error }
        finally { try { close(resource) } catch (closing: Throwable) {
            if (failure == null) throw closing else if (failure !== closing) failure.addSuppressed(closing)
        } }
    }
    @Synchronized fun closeRetained(): Boolean {
        pending.toList().forEach { try { close(it) } catch (_: Exception) { /* Retain for explicit retry. */ } }
        return pending.isEmpty()
    }
}
