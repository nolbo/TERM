package dev.terminal.app

import android.content.SharedPreferences
import dev.terminal.runtime.session.SessionProfile
import dev.terminal.runtime.session.SessionRuntime
import org.junit.Assert.*
import org.junit.Test

class LightPaletteTest {
    /** In-memory preferences; only reads and string/boolean writes are needed. */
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

    private fun profile(use: Boolean? = null, light: List<String>? = null, dark: List<String>? = null) =
        SessionProfile("p", "Profile", SessionRuntime.NATIVE, "/system/bin/sh", palette = dark, lightPalette = light,
            useLightPalette = use)

    @Test fun lightPaletteAppliesOnlyInTheLightThemeWhenEnabled() {
        val preferences = MemoryPreferences()
        val dark = TerminalAppearance.paletteColors(preferences)
        val light = TerminalAppearance.lightPaletteColors(preferences)
        assertNotEquals(dark, light)
        // Off by default: the light theme keeps the regular palette.
        assertEquals(dark, TerminalAppearance.sessionPalette(preferences, profile(), lightTheme = true))
        preferences.edit().putBoolean(TerminalAppearance.KEY_USE_LIGHT_PALETTE, true).apply()
        assertEquals(light, TerminalAppearance.sessionPalette(preferences, profile(), lightTheme = true))
        assertEquals(light, TerminalAppearance.sessionPalette(preferences, null, lightTheme = true))
        // The dark theme never uses it.
        assertEquals(dark, TerminalAppearance.sessionPalette(preferences, profile(), lightTheme = false))
        assertFalse(TerminalAppearance.usesLightPalette(preferences, profile(use = true), lightTheme = false))
    }

    @Test fun profileChoiceOverridesTheTerminalSetting() {
        val preferences = MemoryPreferences()
        assertTrue(TerminalAppearance.usesLightPalette(preferences, profile(use = true), lightTheme = true))
        preferences.edit().putBoolean(TerminalAppearance.KEY_USE_LIGHT_PALETTE, true).apply()
        assertFalse(TerminalAppearance.usesLightPalette(preferences, profile(use = false), lightTheme = true))
        val own = List(19) { "#EEEEEE" }
        assertEquals(own, TerminalAppearance.sessionPalette(preferences, profile(light = own), lightTheme = true).toList())
        // A profile's own dark palette stays for the dark theme.
        val darkOwn = List(19) { "#111111" }
        assertEquals(darkOwn, TerminalAppearance.sessionPalette(preferences, profile(light = own, dark = darkOwn), lightTheme = false).toList())
    }

    @Test fun customLightPaletteIsSavedSeparatelyFromTheRegularPalette() {
        val preferences = MemoryPreferences()
        val regular = TerminalAppearance.paletteColors(preferences)
        val custom = TerminalAppearance.fromPaletteList(List(19) { "#abcdef" })
        TerminalAppearance.saveCustomLightPalette(preferences, custom)
        assertEquals(TerminalAppearance.CUSTOM_PALETTE, preferences.values[TerminalAppearance.KEY_LIGHT_PALETTE])
        assertEquals(List(19) { "#ABCDEF" }, TerminalAppearance.lightPaletteColors(preferences).toList())
        assertEquals(regular, TerminalAppearance.paletteColors(preferences))
    }

    @Test fun appThemeDefaultsToDarkAndProfileUseRoundTrips() {
        assertEquals(AppTheme.DARK, AppTheme.fromName(null))
        assertEquals(AppTheme.DARK, AppTheme.fromName("unknown"))
        assertEquals(AppTheme.SYSTEM, AppTheme.fromName("SYSTEM"))
        for (value in listOf(null, true, false))
            assertEquals(value, ProfileLightPaletteUse.decode(ProfileLightPaletteUse.encode(value)))
    }
}
