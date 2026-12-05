package dev.terminal.runtime.session

import android.content.SharedPreferences

/** Runtime-owned identities. Use a dedicated preference file that the UI never writes. */
class KittyWindowIds(private val preferences: SharedPreferences) {
    fun allocate(): String = synchronized(lock) {
        val previous = preferences.getLong(KEY_LAST_ID, 0)
        check(previous in 0 until Int.MAX_VALUE.toLong()) { "No kitty compatibility IDs are left to allocate" }
        val next = previous + 1
        check(preferences.edit().putLong(KEY_LAST_ID, next).commit()) { "Couldn't save the kitty compatibility ID" }
        next.toString()
    }

    private companion object {
        val lock = Any()
        const val KEY_LAST_ID = "last-id"
    }
}
