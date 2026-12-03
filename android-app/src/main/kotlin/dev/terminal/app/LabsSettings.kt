package dev.terminal.app

import android.content.Context
import android.content.SharedPreferences
import dev.terminal.runtime.rootless.RootlessEngine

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

    /**
     * The ue2 switch only reveals ue2 where it is not already the default engine; on 4 KiB-page
     * devices ue2 is the default (RootlessEnginePolicy) and the row is hidden.
     */
    fun ue2SwitchVisible(defaultEngine: String?): Boolean = defaultEngine != RootlessEngine.UE2

    /** Labs is hidden from settings home and search when it has no row to show on this device. */
    fun visible(defaultEngine: String?): Boolean = ue2SwitchVisible(defaultEngine)

    fun preferences(context: Context): SharedPreferences =
        context.getSharedPreferences(SettingsDetailActivity.TERMINAL_PREFERENCES, Context.MODE_PRIVATE)
}
