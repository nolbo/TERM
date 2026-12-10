package dev.terminal.app

import org.junit.Assert.*
import org.junit.Test

class ToolbarConfigTest {
    @Test fun historyIsOptionalAndItsOrderSurvivesPersistence() {
        val config = ToolbarConfig().addTool(HISTORY_TOOL).moveTool(1, 0)
        assertEquals(listOf(HISTORY_TOOL, HOTKEY_TOOL), config.tools)
        assertEquals(config, parseToolbarConfig(serializeToolbarConfig(config)))
        assertEquals(listOf(HOTKEY_TOOL), config.removeTool(HISTORY_TOOL).tools)
    }
    @Test fun removedMemoryAndClipboardAreDroppedWithoutChangingOtherToolsOrEnabledState() {
        val previous = ToolbarConfig(false, listOf("memory", "clipboard", HOTKEY_TOOL, HISTORY_TOOL))
        assertEquals(previous.copy(tools = listOf(HOTKEY_TOOL, HISTORY_TOOL)),
            parseToolbarConfig(serializeToolbarConfig(previous)))
        assertEquals(ToolbarConfig(tools = emptyList()),
            parseToolbarConfig(serializeToolbarConfig(ToolbarConfig(tools = listOf("clipboard")))))
    }

    @Test fun removedCommandSetsAreDroppedWithoutChangingRemainingOrderOrEnabledState() {
        for (enabled in listOf(true, false)) {
            val previous = ToolbarConfig(enabled, listOf("memory", "commands", HOTKEY_TOOL, "commands", HISTORY_TOOL))
            val expected = ToolbarConfig(enabled, listOf(HOTKEY_TOOL, HISTORY_TOOL))
            val parsed = parseToolbarConfig(serializeToolbarConfig(previous))
            assertEquals(expected, parsed)
            assertEquals(expected, parseToolbarConfig(serializeToolbarConfig(parsed)))
        }
    }

    @Test fun storedSessionsEntryMovesToTheTopSessionArea() {
        // Configs saved while sessions was a bottom tool keep the remaining tools' order.
        val stored = """{"version":1,"enabled":true,"tools":["$HISTORY_TOOL","$SESSIONS_TOOL","$HOTKEY_TOOL"]}"""
        assertEquals(ToolbarConfig(true, listOf(HISTORY_TOOL, HOTKEY_TOOL)), parseToolbarConfig(stored))
        assertEquals(ToolbarConfig(true, emptyList()),
            parseToolbarConfig("""{"version":1,"enabled":true,"tools":["$SESSIONS_TOOL"]}"""))
        assertFalse(toolbarTools.any { it.id == SESSIONS_TOOL })
        assertEquals("toolbar-sessions", sessionAreaTool.settings)
    }

    @Test fun legacyDisabledToolbarStaysDisabledAndKeepsItsTool() {
        assertEquals(ToolbarConfig(false), parseToolbarConfig(null, legacyEnabled = false))
    }

    @Test fun explicitConfigOverridesLegacy() {
        val value = ToolbarConfig(true, emptyList())
        assertEquals(value, parseToolbarConfig(serializeToolbarConfig(value), legacyEnabled = false))
    }

    @Test fun persistedOrderDeduplicatesAndDropsUnavailableTools() {
        val stored = ToolbarConfig(false, listOf("info", HOTKEY_TOOL, "info", "removed"))
        assertEquals(ToolbarConfig(false, listOf("info", HOTKEY_TOOL)),
            parseToolbarConfig(serializeToolbarConfig(stored), available = setOf("info", HOTKEY_TOOL)))
    }

    @Test fun reorderRemoveAndReaddDoNotLoseOtherTools() {
        val original = ToolbarConfig(tools = listOf("a", "b", "c"))
        val moved = original.moveTool(0, 2)
        assertEquals(listOf("b", "c", "a"), moved.tools)
        assertEquals(original, original.moveTool(-1, 2))
        assertEquals(original, original.moveTool(0, 3))
        assertEquals(moved, moved.addTool("a"))
        assertEquals(listOf("c", "a", "b"), moved.copy(tools = moved.tools - "b").addTool("b").tools)
    }

    @Test fun bottomToolbarShowsOnlyForAnOpenSessionWithEnabledTools() {
        val config = ToolbarConfig(true, listOf(HOTKEY_TOOL, HISTORY_TOOL))
        assertEquals(config, config.visibleConfig(sessionOpen = true))
        assertFalse(config.visibleConfig(sessionOpen = false).enabled)
        assertFalse(config.copy(enabled = false).visibleConfig(sessionOpen = true).enabled)
        assertFalse(config.copy(tools = emptyList()).visibleConfig(sessionOpen = true).enabled)
        // Hiding never changes the saved tools.
        assertEquals(config.tools, config.visibleConfig(sessionOpen = false).tools)
    }

    @Test fun corruptAndFutureFormatsUseLegacyFallback() {
        assertEquals(ToolbarConfig(false), parseToolbarConfig("not json", false))
        assertEquals(ToolbarConfig(), parseToolbarConfig("""{"version":2,"enabled":false,"tools":[]}"""))
    }
}
