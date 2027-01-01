package dev.cinematic.p0

import android.content.Context
import android.content.SharedPreferences

/** Small device-local probe settings; no media or cloud migration. */
class CapturePreferences internal constructor(private val preferences: SharedPreferences) {
    constructor(context: Context) : this(context.applicationContext.getSharedPreferences("capture-probe", Context.MODE_PRIVATE))
    fun text(key: String, fallback: String = "") = preferences.getString(key, fallback) ?: fallback
    fun flag(key: String, fallback: Boolean = false) = preferences.getBoolean(key, fallback)
    fun put(key: String, value: String) { preferences.edit().putString(key, value).apply() }
    fun put(key: String, value: Boolean) { preferences.edit().putBoolean(key, value).apply() }
    /** One editor keeps the mode flag and accepted pair in the same persisted snapshot. */
    fun saveExposure(key: String, iso: String?, ms: String?) {
        require((iso == null) == (ms == null)) { "Accepted exposure must be a complete pair" }
        val editor = preferences.edit().putBoolean("$key/manual", iso != null)
        if (iso != null) editor.putString("$key/appliedIso", iso).putString("$key/appliedMs", ms)
        else editor.remove("$key/appliedIso").remove("$key/appliedMs")
        editor.apply()
    }
    /** Face focus (face AF and face frames, STILL only) is on unless the user turned it off. */
    fun faceFocus(): Boolean = flag(FACE_FOCUS_KEY, FACE_FOCUS_DEFAULT)
    fun putFaceFocus(value: Boolean) = put(FACE_FOCUS_KEY, value)
    fun compositionGrid(): Boolean = flag(COMPOSITION_GRID_KEY, COMPOSITION_GRID_DEFAULT)
    fun putCompositionGrid(value: Boolean) = put(COMPOSITION_GRID_KEY, value)
    fun volumeShutter(): Boolean = flag("volumeShutter", true)
    fun putVolumeShutter(value: Boolean) = put("volumeShutter", value)
    fun mode(): CaptureMode = runCatching { CaptureMode.valueOf(text("mode", "STILL")) }.getOrDefault(CaptureMode.STILL)

    internal companion object {
        const val FACE_FOCUS_KEY = "faceFocus"
        const val FACE_FOCUS_DEFAULT = true
        const val COMPOSITION_GRID_KEY = "compositionGrid"
        const val COMPOSITION_GRID_DEFAULT = false
    }
}
