package dev.terminal.runtime

import android.content.Context
import android.content.res.Configuration
import android.os.Build
import android.os.LocaleList
import android.os.SystemClock
import java.io.File
import java.util.WeakHashMap

/**
 * The app's chosen language for text produced outside an Activity: service messages returned
 * over AIDL, notifications, progress and status text, in the app process and in the runtime
 * service process. From Android 13 the platform applies a per-app language to every context of
 * the app; before it, AppCompat applies it to activities only, so this file carries the choice.
 */
object RuntimeLanguage {
    private const val FILE = "app-language"
    /** A language change reaches other processes within this time. */
    private const val REREAD_MS = 500L
    private class Localized(val tag: String, val context: Context, val readAt: Long)
    private val cache = WeakHashMap<Context, Localized>()

    /** Records [languageTag] ("" follows the device language) for every process of the app. */
    fun store(context: Context, languageTag: String) {
        val file = File(context.applicationContext.filesDir, FILE)
        if (runCatching { file.readText() }.getOrNull() == languageTag) return
        runCatching {
            val staging = File.createTempFile(".app-language-", ".part", file.parentFile)
            try {
                staging.writeText(languageTag)
                if (!staging.renameTo(file)) staging.delete()
            } finally {
                if (staging.exists()) staging.delete()
            }
        }
        synchronized(cache) { cache.clear() }
    }

    /** [context] with the app's language applied; [context] itself on Android 13+ or without a choice. */
    fun localized(context: Context): Context {
        if (Build.VERSION.SDK_INT >= 33) return context
        val now = SystemClock.elapsedRealtime()
        synchronized(cache) {
            cache[context]?.takeIf { now - it.readAt in 0 until REREAD_MS }?.let { return it.context }
        }
        val tag = runCatching { File(context.filesDir, FILE).takeIf(File::isFile)?.readText()?.trim() }.getOrNull().orEmpty()
        val previous = synchronized(cache) { cache[context] }
        val localized = when {
            tag.isEmpty() -> context
            previous != null && previous.tag == tag -> previous.context
            else -> context.createConfigurationContext(Configuration(context.resources.configuration).apply {
                setLocales(LocaleList.forLanguageTags(tag))
            })
        }
        synchronized(cache) { cache[context] = Localized(tag, localized, now) }
        return localized
    }
}
