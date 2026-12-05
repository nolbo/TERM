package dev.terminal.app

import android.content.Context
import androidx.annotation.StringRes
import dev.terminal.runtime.RuntimeLanguage
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat

/**
 * The app deliberately exposes only the two locales for which UI copy is maintained.
 * [SYSTEM] stores no app locale, so the app follows the device language and falls back to the
 * default resource set for any other language; nothing here assumes which locale that set is.
 */
enum class AppLanguage(val languageTag: String, @param:StringRes @get:StringRes val label: Int) {
    SYSTEM("", R.string.settings_language_system),
    KOREAN("ko", R.string.language_korean),
    ENGLISH("en", R.string.language_english),
    ;

    fun apply(context: Context) {
        // Runtime text outside activities reads the choice too (needed before Android 13).
        RuntimeLanguage.store(context, languageTag)
        AppCompatDelegate.setApplicationLocales(
            if (this == SYSTEM) LocaleListCompat.getEmptyLocaleList() else LocaleListCompat.forLanguageTags(languageTag))
    }

    companion object {
        fun selected(): AppLanguage = fromLanguageTag(AppCompatDelegate.getApplicationLocales()[0]?.language)

        /** No app locale (or one the app does not offer) means the device language is followed. */
        fun fromLanguageTag(languageTag: String?): AppLanguage =
            entries.firstOrNull { it != SYSTEM && it.languageTag == languageTag } ?: SYSTEM
    }
}
