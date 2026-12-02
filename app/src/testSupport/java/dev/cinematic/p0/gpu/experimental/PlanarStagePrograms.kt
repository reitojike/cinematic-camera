package dev.cinematic.p0.gpu.experimental

import dev.cinematic.p0.gpu.GpuExecutionContext
import dev.cinematic.p0.gpu.GpuProgram
import dev.cinematic.p0.gpu.ShaderSource

/** Full-path compute programs, linked before the first timing interval. */
internal class PlanarStagePrograms(egl: GpuExecutionContext, source: ShaderSource) : AutoCloseable {
    private val programs = linkedMapOf<String, GpuProgram>()

    init {
        try {
            for (name in listOf("glow_compose", "glow_diffusion", "mist_source", "mist_compose",
                "orton_prepare", "orton_mix", "orton_protect")) {
                val path = "experimental/compute/$name.comp"
                programs[path] = egl.shaders().computeSource(path, source.expand(path))
            }
        } catch (failure: Throwable) {
            runCatching { close() }.exceptionOrNull()?.let(failure::addSuppressed)
            throw failure
        }
    }

    fun get(path: String): GpuProgram = programs.getValue(path)

    override fun close() {
        var failure: Throwable? = null
        for (program in programs.values.toList().asReversed()) {
            runCatching { program.close() }.exceptionOrNull()?.let { error ->
                val first = failure
                if (first == null) failure = error else first.addSuppressed(error)
            }
        }
        programs.clear()
        failure?.let { throw it }
    }
}

internal inline fun withPlanarStageProgram(
    egl: GpuExecutionContext,
    source: ShaderSource,
    programs: PlanarStagePrograms?,
    path: String,
    block: (GpuProgram) -> Unit,
) {
    if (programs == null) egl.shaders().computeSource(path, source.expand(path)).use(block)
    else block(programs.get(path))
}
