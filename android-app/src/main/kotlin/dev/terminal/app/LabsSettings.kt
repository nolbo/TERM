package dev.terminal.app

import android.content.Context
import android.content.SharedPreferences

/**
 * Labs (실험실): experimental features the user reveals explicitly. Each flag is an app preference
 * that only changes what the UI offers; it never changes an existing Environment. Default off.
 */
internal object LabsSettings {
    const val KEY_UE2_ENGINE = "labs-ue2-engine"

    fun ue2Enabled(preferences: SharedPreferences): Boolean = preferences.getBoolean(KEY_UE2_ENGINE, false)

    fun setUe2Enabled(preferences: SharedPreferences, enabled: Boolean) {
        preferences.edit().putBoolean(KEY_UE2_ENGINE, enabled).apply()
    }

    fun preferences(context: Context): SharedPreferences =
        context.getSharedPreferences(SettingsDetailActivity.TERMINAL_PREFERENCES, Context.MODE_PRIVATE)
}
