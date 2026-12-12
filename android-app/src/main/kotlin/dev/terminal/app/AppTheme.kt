package dev.terminal.app

import android.app.UiModeManager
import android.content.Context
import android.content.res.Configuration
import androidx.annotation.StringRes

/**
 * App-wide light/dark choice. [DARK] is the default. The choice is handed to the platform as the
 * app's own night mode (API 31+), so every activity, the launch window and `-night` resources
 * agree; [SYSTEM] follows the device's dark theme setting.
 */
enum class AppTheme(@param:StringRes @get:StringRes val label: Int, private val nightMode: Int) {
    SYSTEM(R.string.settings_theme_system, UiModeManager.MODE_NIGHT_AUTO),
    LIGHT(R.string.settings_theme_light, UiModeManager.MODE_NIGHT_NO),
    DARK(R.string.settings_theme_dark, UiModeManager.MODE_NIGHT_YES),
    ;

    /** Stores the choice and applies it; running activities receive a uiMode configuration change. */
    fun apply(context: Context) {
        preferences(context).edit().putString(KEY_THEME, name).apply()
        applyNightMode(context)
    }

    private fun applyNightMode(context: Context) {
        context.getSystemService(UiModeManager::class.java)?.setApplicationNightMode(nightMode)
    }

    companion object {
        private const val PREFERENCES = "app-appearance"
        private const val KEY_THEME = "theme"
        val DEFAULT = DARK

        private fun preferences(context: Context) =
            context.applicationContext.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)

        fun selected(context: Context): AppTheme = fromName(preferences(context).getString(KEY_THEME, null))

        fun fromName(name: String?): AppTheme = entries.firstOrNull { it.name == name } ?: DEFAULT

        /** Re-asserts the stored choice at process start (a first launch has none and gets [DEFAULT]). */
        fun restore(context: Context) = selected(context).applyNightMode(context)

        /** Whether [context]'s configuration currently shows the light theme. */
        fun isLight(context: Context): Boolean = isLight(context.resources.configuration)

        fun isLight(configuration: Configuration): Boolean =
            (configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) != Configuration.UI_MODE_NIGHT_YES
    }
}
