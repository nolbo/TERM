package dev.terminal.runtime.notifications

import android.app.ActivityManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import dev.terminal.runtime.R

/** App-owned notifications; PTY output cannot supply Android intents, actions or notification text. */
internal class SessionTaskNotifications(
    private val context: Context,
    private val appForeground: () -> Boolean = { uiProcessForeground(context) },
    private val completionsChanged: () -> Unit,
) {
    private val manager = context.getSystemService(NotificationManager::class.java)
    private val preferences = context.getSharedPreferences("runtime-settings", Context.MODE_PRIVATE)
    private val tracker = SessionActivityTracker(SystemClock::elapsedRealtime)
    private val lock = Any()
    private val completions = SessionTaskCompletionQueue()
    @Volatile private var enabled = preferences.getBoolean(KEY_ENABLED, false)
    init {
        manager.createNotificationChannel(NotificationChannel(CHANNEL_ID,
            context.getString(R.string.session_task_channel), NotificationManager.IMPORTANCE_DEFAULT))
        tracker.setEnabled(enabled)
    }
    fun setEnabled(value: Boolean) = synchronized(lock) {
        enabled = value
        preferences.edit().putBoolean(KEY_ENABLED, value).apply()
        tracker.setEnabled(value)
        if (!value) {
            manager.activeNotifications.filter { it.notification.channelId == CHANNEL_ID }
                .forEach { manager.cancel(it.tag, it.id) }
            completions.clear()
            completionsChanged()
        }
    }
    fun running(ids: Set<String>) = tracker.running(ids)
    fun workActive() = tracker.workActive()
    fun nextExpiryMs() = tracker.nextExpiryMs()
    fun input(id: String, bytes: ByteArray) = tracker.input(id, bytes)
    fun setFocusedSessions(ids: Set<String>) = synchronized(lock) {
        tracker.setFocusedSessions(ids)
        // A session the user is now viewing no longer needs its Android notification.
        ids.forEach { manager.cancel(it, NOTIFICATION_ID) }
    }
    fun activity(id: String, events: List<String>, title: () -> String): Boolean = synchronized(lock) {
        val result = tracker.activity(id, events)
        result.alerts.forEach { post(it, title()) }
        result.wakeChanged
    }
    fun exited(id: String, code: Int, title: String) = synchronized(lock) {
        tracker.exited(id, code).forEach { post(it, title) }
    }
    fun forget(id: String) { tracker.forget(id); manager.cancel(id, NOTIFICATION_ID) }

    fun completionsJson(): String = org.json.JSONArray().apply {
        completions.snapshot().forEach { completion ->
            put(org.json.JSONObject().put("id", completion.id).put("sessionId", completion.sessionId)
                .put("title", completion.title).put("exitCode", completion.exitCode ?: org.json.JSONObject.NULL))
        }
    }.toString()

    fun acknowledgeCompletion(id: Long) {
        if (completions.acknowledge(id)) completionsChanged()
    }

    private fun post(alert: SessionActivityTracker.Alert, title: String) = synchronized(lock) {
        // Both surfaces use the same rate-limited bell/attention events.
        // Command boundaries still update work state, but never produce a notice.
        if (!enabled || alert.kind != SessionActivityTracker.Kind.ATTENTION) return@synchronized
        // One unread handle message per session: repeated bells while away collapse into it.
        if (completions.add(alert.sessionId, title, null)) completionsChanged()
        // While the app is in the foreground the toolbar handle is the only surface.
        if (appForeground() || !manager.areNotificationsEnabled()) return@synchronized
        // An undismissed notice for this session already covers the new request; never re-alert.
        if (manager.activeNotifications.any { it.id == NOTIFICATION_ID && it.tag == alert.sessionId }) return@synchronized
        // The installed application ID may have a suffix; the Activity's code namespace does not.
        val intent = Intent().setClassName(context.packageName, "dev.terminal.app.MainActivity")
            .setData(Uri.Builder().scheme("terminal").authority("session").appendPath(alert.sessionId).build())
            .putExtra(EXTRA_SESSION_ID, alert.sessionId)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val pending = PendingIntent.getActivity(context, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val heading = context.getString(R.string.session_task_attention)
        val name = title.filter { !it.isISOControl() && it !in '\u202a'..'\u202e' && it !in '\u2066'..'\u2069' }.take(80)
        val text = context.getString(R.string.session_task_open, name)
        // Permission may be revoked between areNotificationsEnabled() and notify().
        try {
            manager.notify(alert.sessionId, NOTIFICATION_ID, Notification.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification_terminal)
                .setContentTitle(heading).setContentText(text).setContentIntent(pending)
                .setAutoCancel(true).setCategory(Notification.CATEGORY_STATUS)
                .setVisibility(Notification.VISIBILITY_PRIVATE).setTimeoutAfter(86_400_000).build())
        } catch (_: SecurityException) { /* Android notification permission is optional. */ }
    }
    companion object {
        const val KEY_ENABLED = SessionNotificationSettings.KEY_ENABLED
        const val CHANNEL_ID = "session-tasks"
        const val NOTIFICATION_ID = 1002
        const val EXTRA_SESSION_ID = SessionNotificationSettings.EXTRA_SESSION_ID

        /** The runtime lives in :vmhost; an app activity on top makes another app process foreground. */
        private fun uiProcessForeground(context: Context): Boolean = runCatching {
            context.getSystemService(ActivityManager::class.java).runningAppProcesses.orEmpty().any {
                it.pid != android.os.Process.myPid() &&
                    it.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
            }
        }.getOrDefault(false)
    }
}
