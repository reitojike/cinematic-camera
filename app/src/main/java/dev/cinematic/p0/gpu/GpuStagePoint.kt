package dev.cinematic.p0.gpu

/** 工程名と順序は #277 PR1 の契約として固定する。 */
internal enum class GpuStagePoint {
    INPUT,
    WARMTH,
    R7_PROFILE,
    R7_TONE,
    R7_FOUNDATION,
    R7_FINAL,
    SKIN_WEIGHT,
    GLOW,
    MIST,
    ORTON,
    CHARACTER,
    SKIN_CAP,
    SHOULDER,
    DISPLAY8,
}
