package dev.cinematic.p0

enum class SimulationIntent { PREVIEW, STILL, OTHER }

data class SimulationFrame(
    val epoch: Int,
    val frame: Long,
    val receivedAtMs: Long,
    val intent: SimulationIntent,
    val requested: SensorValues,
    val actual: SensorValues,
    val frameDurationNs: Long? = null,
    val sensorTimestampNs: Long? = null,
    val requestedBoost: Int? = null,
    val actualBoost: Int? = null,
)
