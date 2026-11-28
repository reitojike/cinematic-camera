package dev.cinematic.p0

internal fun saveProbeOverrides(preferences: CapturePreferences, key: String, value: SensorOverrides) {
    OverrideField.entries.forEach { field ->
        value.persistencePatch(field).forEach { (name, saved) -> preferences.put("$key/$name", saved) }
    }
}

internal fun restoreProbeOverrides(
    preferences: CapturePreferences,
    log: ProbeLog,
    key: String,
    capabilities: () -> OverrideCapabilities,
): SensorOverrides {
    fun integer(name: String): Int? {
        val text = preferences.text("$key/$name")
        return text.toIntOrNull().also { if (text.isNotBlank() && it == null) log.write("OVERRIDE_FALLBACK invalid saved $name; CameraX default, request retained") }
    }
    val focusText = preferences.text("$key/focus")
    val focus = focusText.toFloatOrNull()
    if (focusText.isNotBlank() && focus == null) log.write("OVERRIDE_FALLBACK invalid saved focus; CameraX default, request retained")
    return SensorOverrides(integer("wb"), focus, integer("antiBanding"))
        .supportedFallback(capabilities()) { log.write("OVERRIDE_FALLBACK $it") }
}
