package dev.terminal.app

import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

internal const val KEY_TOOLBAR = "terminal-toolbar-v1"
internal const val KEY_SKIP_SESSION_CLOSE_CONFIRMATION = "session-skip-close-confirmation"
/** The top session area reserves its own space instead of floating over the terminal. */
internal const val KEY_SESSION_AREA_PINNED = "session-area-pinned"
/** The session area's tabs show only their icons and buttons (toggled by double tapping the active tab). */
internal const val KEY_SESSION_TABS_COLLAPSED = "session-tabs-collapsed"
internal const val SESSIONS_TOOL = "sessions"
internal const val HOTKEY_TOOL = "hotkeys"
internal const val HISTORY_TOOL = "history"

/**
 * Stable IDs are shared by persistence, settings destinations and pager content. A tool without
 * preferences has no [settings] screen; its [description] is shown on the toolbar settings page.
 */
internal data class ToolbarTool(val id: String, val title: Int, val settings: String?, val removable: Boolean = true,
    val description: Int? = null)
/** Tools of the bottom toolbar pager. Session navigation lives in the separate top session area. */
internal val toolbarTools = listOf(
    ToolbarTool(HOTKEY_TOOL, R.string.settings_hotkeys_title, "hotkeys"),
    ToolbarTool(HISTORY_TOOL, R.string.toolbar_history, null, description = R.string.toolbar_history_description),
)
/** The top session area keeps the former sessions tool's ID and settings destination. */
internal val sessionAreaTool = ToolbarTool(SESSIONS_TOOL, R.string.session_area, "toolbar-sessions", removable = false)

internal data class ToolbarConfig(val enabled: Boolean = true, val tools: List<String> = listOf(HOTKEY_TOOL))

internal fun parseToolbarConfig(value: String?, legacyEnabled: Boolean = true,
    available: Set<String> = toolbarTools.map { it.id }.toSet()): ToolbarConfig = runCatching {
    if (value == null) return ToolbarConfig(enabled = legacyEnabled)
    val json = JSONObject(value)
    require(json.getInt("version") == 1)
    val array = json.getJSONArray("tools")
    // A stored sessions entry predates the top session area and is dropped with other unknown IDs.
    ToolbarConfig(json.getBoolean("enabled"), (0 until array.length()).map { array.getString(it) }
        .filter { it in available }.distinct())
}.getOrElse { ToolbarConfig(enabled = legacyEnabled) }

internal fun readToolbarConfig(preferences: SharedPreferences) =
    parseToolbarConfig(preferences.getString(KEY_TOOLBAR, null), readHotkeyLayout(preferences).enabled)

internal fun serializeToolbarConfig(config: ToolbarConfig): String = JSONObject()
    .put("version", 1).put("enabled", config.enabled).put("tools", JSONArray(config.tools)).toString()

internal fun ToolbarConfig.addTool(id: String): ToolbarConfig =
    if (id in tools) this else copy(tools = tools + id)

internal fun ToolbarConfig.removeTool(id: String): ToolbarConfig =
    if (toolbarTools.any { it.id == id && !it.removable }) this else copy(tools = tools - id)

/**
 * The bottom toolbar only acts on an open session: without one, or when disabled or empty, it is
 * not shown. Session navigation stays reachable in the top session area; saved tools never change.
 */
internal fun ToolbarConfig.visibleConfig(sessionOpen: Boolean): ToolbarConfig =
    if (!sessionOpen || !enabled || tools.isEmpty()) copy(enabled = false) else this

internal fun ToolbarConfig.moveTool(from: Int, to: Int): ToolbarConfig =
    if (from !in tools.indices || to !in tools.indices) this
    else copy(tools = tools.toMutableList().apply { add(to, removeAt(from)) })

internal enum class ToolbarSheetMode { Hidden, Default, Expanded }
