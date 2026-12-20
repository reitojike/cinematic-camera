package dev.cinematic.p0

import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CapturePreferencesTest {
    @Test fun compositionGridDefaultsOff() {
        assertFalse(CapturePreferences(MemoryPreferences()).compositionGrid())
    }

    @Test fun compositionGridPersistsBothValues() {
        val store = MemoryPreferences()
        CapturePreferences(store).putCompositionGrid(true)
        assertTrue(CapturePreferences(store).compositionGrid())
        CapturePreferences(store).putCompositionGrid(false)
        assertFalse(CapturePreferences(store).compositionGrid())
    }

    @Test fun compositionGridUsesItsOwnKey() {
        val store = MemoryPreferences()
        CapturePreferences(store).putFaceFocus(false)
        CapturePreferences(store).putCompositionGrid(true)
        assertEquals(mapOf("faceFocus" to false, "compositionGrid" to true), store.all)
    }

    @Test fun volumeShutterDefaultsOnAndPersists() {
        val store = MemoryPreferences()
        assertTrue(CapturePreferences(store).volumeShutter())
        CapturePreferences(store).putVolumeShutter(false)
        assertFalse(CapturePreferences(store).volumeShutter())
        CapturePreferences(store).putVolumeShutter(true)
        assertTrue(CapturePreferences(store).volumeShutter())
    }

    @Test fun faceFocusDefaultsToOn() {
        assertTrue(CapturePreferences(MemoryPreferences()).faceFocus())
    }

    @Test fun faceFocusReadsBackSavedValues() {
        val store = MemoryPreferences()
        val preferences = CapturePreferences(store)
        preferences.putFaceFocus(false)
        assertFalse(preferences.faceFocus())
        assertFalse(CapturePreferences(store).faceFocus())
        preferences.putFaceFocus(true)
        assertTrue(CapturePreferences(store).faceFocus())
    }

    @Test fun faceFocusUsesItsOwnKey() {
        val store = MemoryPreferences()
        CapturePreferences(store).putFaceFocus(false)
        assertEquals(mapOf("faceFocus" to false), store.all)
    }
}

/** In-memory SharedPreferences for JVM tests; edits apply in order on apply/commit. */
private class MemoryPreferences : SharedPreferences {
    private val values = mutableMapOf<String, Any?>()
    override fun getAll(): Map<String, *> = values.toMap()
    override fun getString(key: String, defValue: String?) = values[key] as String? ?: defValue
    @Suppress("UNCHECKED_CAST")
    override fun getStringSet(key: String, defValues: Set<String>?) = values[key] as Set<String>? ?: defValues
    override fun getInt(key: String, defValue: Int) = values[key] as Int? ?: defValue
    override fun getLong(key: String, defValue: Long) = values[key] as Long? ?: defValue
    override fun getFloat(key: String, defValue: Float) = values[key] as Float? ?: defValue
    override fun getBoolean(key: String, defValue: Boolean) = values[key] as Boolean? ?: defValue
    override fun contains(key: String) = key in values
    override fun edit(): SharedPreferences.Editor = Editor()
    override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) = Unit
    override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) = Unit

    private inner class Editor : SharedPreferences.Editor {
        private val edits = mutableListOf<(MutableMap<String, Any?>) -> Unit>()
        private fun edit(change: (MutableMap<String, Any?>) -> Unit) = apply { edits += change }
        override fun putString(key: String, value: String?) = edit { it[key] = value }
        override fun putStringSet(key: String, values: Set<String>?) = edit { it[key] = values }
        override fun putInt(key: String, value: Int) = edit { it[key] = value }
        override fun putLong(key: String, value: Long) = edit { it[key] = value }
        override fun putFloat(key: String, value: Float) = edit { it[key] = value }
        override fun putBoolean(key: String, value: Boolean) = edit { it[key] = value }
        override fun remove(key: String) = edit { it.remove(key) }
        override fun clear() = edit { it.clear() }
        override fun commit(): Boolean { edits.forEach { it(values) }; edits.clear(); return true }
        override fun apply() { commit() }
    }
}
