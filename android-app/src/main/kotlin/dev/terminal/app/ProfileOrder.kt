package dev.terminal.app

import org.json.JSONArray

internal const val PROFILE_ORDER_PREFERENCES = "session-profile-order"
internal const val KEY_PROFILE_ORDER = "ids"

/**
 * App-side display order for settings lists whose items the runtime owns (Environments, shared
 * folders). It uses the profile order rules: unknown IDs are ignored and new items go last.
 */
internal class SettingsListOrder(context: android.content.Context, name: String) {
    private val preferences = context.applicationContext.getSharedPreferences(name, android.content.Context.MODE_PRIVATE)
    fun <T> apply(items: List<T>, id: (T) -> String): List<T> {
        val byId = items.associateBy(id)
        return resolveProfileOrder(items.map(id), parseProfileOrder(preferences.getString(KEY_PROFILE_ORDER, null))).map(byId::getValue)
    }
    /** [requested] may cover only a subset (one group); the other items keep their slots. */
    fun reorder(current: List<String>, requested: List<String>): List<String> =
        reorderProfileIds(current, requested).also {
            preferences.edit().putString(KEY_PROFILE_ORDER, JSONArray(it).toString()).apply()
        }
    companion object {
        const val ENVIRONMENTS = "environment-order"
        const val SHARED_FOLDERS = "shared-folder-order"
    }
}

internal fun parseProfileOrder(raw: String?): List<String> = runCatching {
    val array = JSONArray(raw ?: "[]")
    (0 until array.length()).mapNotNull { (array.opt(it) as? String)?.takeIf(String::isNotBlank) }.distinct()
}.getOrDefault(emptyList())

/** Missing/deleted IDs are ignored; profiles created since the last reorder go at the end. */
internal fun resolveProfileOrder(available: List<String>, saved: List<String>): List<String> {
    val availableIds = available.toSet()
    return (saved.filter { it in availableIds } + available).distinct()
}

/** Retain the slots of omitted profiles, including privilege-hidden AVF defaults. */
internal fun reorderProfileIds(current: List<String>, requested: List<String>): List<String> {
    val moving = requested.distinct().filter { it in current }.toSet()
    val replacements = moving.iterator()
    return current.map { if (it in moving) replacements.next() else it }
}

/** Compact the other rows to keep insertion thresholds stable while the preview moves. */
internal fun profileDropTarget(otherHeights: List<Float>, top: Float, spacing: Float): Int {
    var offset = 0f
    otherHeights.forEachIndexed { index, height ->
        if (top < offset + height / 2) return index
        offset += height + spacing
    }
    return otherHeights.size
}
