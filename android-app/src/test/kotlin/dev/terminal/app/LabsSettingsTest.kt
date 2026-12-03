package dev.terminal.app

import android.content.SharedPreferences
import dev.terminal.runtime.rootless.RootlessEngine
import org.junit.Assert.*
import org.junit.Test

class LabsSettingsTest {
    /** In-memory preferences; only the calls LabsSettings makes are needed. */
    private class MemoryPreferences : SharedPreferences {
        val values = mutableMapOf<String, Any?>()
        override fun getAll(): MutableMap<String, *> = values
        override fun getString(key: String, defValue: String?) = values[key] as String? ?: defValue
        override fun getStringSet(key: String, defValues: MutableSet<String>?) = defValues
        override fun getInt(key: String, defValue: Int) = values[key] as Int? ?: defValue
        override fun getLong(key: String, defValue: Long) = values[key] as Long? ?: defValue
        override fun getFloat(key: String, defValue: Float) = values[key] as Float? ?: defValue
        override fun getBoolean(key: String, defValue: Boolean) = values[key] as Boolean? ?: defValue
        override fun contains(key: String) = key in values
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = mutableMapOf<String, Any?>()
            override fun putString(key: String, value: String?) = apply { pending[key] = value }
            override fun putStringSet(key: String, values: MutableSet<String>?) = apply { pending[key] = values }
            override fun putInt(key: String, value: Int) = apply { pending[key] = value }
            override fun putLong(key: String, value: Long) = apply { pending[key] = value }
            override fun putFloat(key: String, value: Float) = apply { pending[key] = value }
            override fun putBoolean(key: String, value: Boolean) = apply { pending[key] = value }
            override fun remove(key: String) = apply { pending[key] = null }
            override fun clear() = apply { values.clear() }
            override fun commit(): Boolean { apply(); return true }
            override fun apply() { values.putAll(pending) }
        }
    }

    @Test fun ue2EngineIsOffUntilTheUserEnablesItInLabs() {
        val preferences = MemoryPreferences()
        assertFalse(LabsSettings.ue2Enabled(preferences))
        LabsSettings.setUe2Enabled(preferences, true)
        assertTrue(LabsSettings.ue2Enabled(preferences))
        assertEquals(true, preferences.values[LabsSettings.KEY_UE2_ENGINE])
        LabsSettings.setUe2Enabled(preferences, false)
        assertFalse(LabsSettings.ue2Enabled(preferences))
    }

    @Test fun labsIsHiddenWhereUe2IsAlreadyTheDefaultEngine() {
        // 4 KiB-page devices: ue2 is the default, so the switch and the whole (otherwise empty) category are hidden.
        assertFalse(LabsSettings.ue2SwitchVisible(RootlessEngine.UE2))
        assertFalse(LabsSettings.visible(RootlessEngine.UE2))
        // Other page sizes keep today's Labs switch.
        assertTrue(LabsSettings.ue2SwitchVisible(null))
        assertTrue(LabsSettings.visible(null))
    }
}
