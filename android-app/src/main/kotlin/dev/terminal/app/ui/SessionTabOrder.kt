package dev.terminal.app.ui

import org.json.JSONArray

internal const val KEY_SESSION_TAB_ORDER = "session-tab-order"

internal fun parseSessionTabOrder(value: String?): List<String> = runCatching {
    val array = JSONArray(value ?: "[]")
    (0 until array.length()).map { array.getString(it) }.distinct()
}.getOrDefault(emptyList())

/** Runtime sessions and service-owned launch requests follow the saved tab order. */
internal fun orderSessionTabs(sessions: List<SessionUi>, order: List<String>): List<SessionUi> {
    val live = sessions.associateBy { it.id }
    val ids = order.filter { it in live }.distinct()
    return ids.map { live.getValue(it) } + sessions.filter { it.id !in ids }
}

/** States a tab shows visibly; [Normal] keeps the session's own subtitle. */
internal enum class SessionTabStatus { Normal, Preparing, Failed, Exited, Terminating }

internal fun sessionTabStatus(state: String, pendingLaunch: Boolean, launchFailed: Boolean,
    terminating: Boolean): SessionTabStatus = when {
    terminating -> SessionTabStatus.Terminating
    launchFailed || state == "LAUNCH_FAILED" -> SessionTabStatus.Failed
    pendingLaunch || state == "PREPARING" -> SessionTabStatus.Preparing
    state == "EXITED" -> SessionTabStatus.Exited
    else -> SessionTabStatus.Normal
}

/**
 * Scroll offset that shows the tab spanning content pixels [start, end) with [margin] on both
 * sides, moving as little as possible. Offsets count from the start edge, so RTL is mirrored.
 */
internal fun sessionTabRevealOffset(start: Int, end: Int, contentWidth: Int, viewport: Int, current: Int,
    maximum: Int, rtl: Boolean, margin: Int): Int {
    if (viewport <= 0 || maximum <= 0) return current.coerceIn(0, maximum.coerceAtLeast(0))
    val leading = if (rtl) contentWidth - end else start
    val trailing = if (rtl) contentWidth - start else end
    val target = when {
        // A tab wider than the viewport shows its leading edge, where the title starts.
        trailing - leading + margin * 2 >= viewport -> leading - margin
        leading - margin < current -> leading - margin
        trailing + margin > current + viewport -> trailing + margin - viewport
        else -> current
    }
    return target.coerceIn(0, maximum)
}
