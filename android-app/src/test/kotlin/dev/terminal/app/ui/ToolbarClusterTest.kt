package dev.terminal.app.ui

import androidx.compose.ui.unit.dp
import dev.terminal.app.R
import dev.terminal.runtime.workspace.WorkspaceRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolbarClusterTest {
    @Test fun tallWindowsKeepTwoHotkeyRowsByDefault() {
        val heights = toolbarSheetHeights(available = 800.dp, maxExpanded = 480.dp)
        assertEquals(ToolbarHandleHeight + ToolbarHotkeyViewportHeight, heights.normal)
        assertEquals(480.dp, heights.expanded)
        assertEquals(ToolbarHotkeyViewportHeight, heights.defaultContent)
    }

    @Test fun lowWindowsCompactDefaultToProtectTheTerminal() {
        // Landscape phone with the keyboard open.
        val heights = toolbarSheetHeights(available = 170.dp, maxExpanded = 102.dp)
        assertEquals(ToolbarHandleHeight + ToolbarCompactHotkeyViewportHeight, heights.normal)
        assertTrue(170.dp - heights.normal >= 96.dp)
        assertTrue(heights.expanded > heights.normal)
        assertTrue(heights.expanded <= 170.dp)
    }

    @Test fun expandedStaysDistinctFromDefault() {
        val heights = toolbarSheetHeights(available = 400.dp, maxExpanded = 100.dp)
        assertEquals(heights.normal + ToolbarMinimumExpansion, heights.expanded)
        val unknown = toolbarSheetHeights(available = null, maxExpanded = 0.dp)
        assertTrue(unknown.expanded > unknown.normal)
    }

    @Test fun systemBarInsetsCountAgainstTheTerminalShare() {
        // 320dp window with a 48dp navigation bar and a 24dp status inset: full Default would leave
        // the terminal 116dp, so Default compacts even though 320 - 132 >= 160.
        val full = ToolbarHandleHeight + ToolbarHotkeyViewportHeight
        assertEquals(full, toolbarSheetHeights(available = 320.dp, maxExpanded = 192.dp).normal)
        val inset = toolbarSheetHeights(available = 320.dp, maxExpanded = 192.dp, terminalInsets = 72.dp)
        assertEquals(ToolbarHandleHeight + ToolbarCompactHotkeyViewportHeight, inset.normal)
        // Insets do not limit the sheet's own expanded anchor.
        assertEquals(192.dp, inset.expanded)
    }

    @Test fun degenerateWindowNeverPlacesExpandedBelowDefault() {
        val heights = toolbarSheetHeights(available = 40.dp, maxExpanded = 24.dp)
        assertTrue(heights.expanded >= heights.normal)
    }

    @Test fun tabStatusPrefersTheMostUrgentState() {
        assertEquals(SessionTabStatus.Terminating, sessionTabStatus("RUNNING", false, false, terminating = true))
        assertEquals(SessionTabStatus.Failed, sessionTabStatus("PREPARING", true, true, false))
        assertEquals(SessionTabStatus.Failed, sessionTabStatus("LAUNCH_FAILED", false, false, false))
        assertEquals(SessionTabStatus.Preparing, sessionTabStatus("CREATED", true, false, false))
        assertEquals(SessionTabStatus.Preparing, sessionTabStatus("PREPARING", false, false, false))
        assertEquals(SessionTabStatus.Exited, sessionTabStatus("EXITED", false, false, false))
        assertEquals(SessionTabStatus.Normal, sessionTabStatus("RUNNING", false, false, false))
    }

    @Test fun revealScrollsOnlyAsFarAsNeeded() {
        // Viewport 300 over content 1000; tab at 600..800, margin 20.
        assertEquals(520, sessionTabRevealOffset(600, 800, 1000, 300, current = 0, maximum = 700, rtl = false, margin = 20))
        // Already visible: unchanged.
        assertEquals(550, sessionTabRevealOffset(600, 800, 1000, 300, current = 550, maximum = 700, rtl = false, margin = 20))
        // Before the viewport: align its start with the margin.
        assertEquals(80, sessionTabRevealOffset(100, 200, 1000, 300, current = 400, maximum = 700, rtl = false, margin = 20))
        // Clamped at both ends.
        assertEquals(700, sessionTabRevealOffset(900, 1000, 1000, 300, current = 0, maximum = 700, rtl = false, margin = 20))
        assertEquals(0, sessionTabRevealOffset(0, 100, 1000, 300, current = 400, maximum = 700, rtl = false, margin = 20))
    }

    @Test fun revealMirrorsRightToLeftContent() {
        // RTL: physical 0..100 is the logical end of a 1000-wide strip.
        assertEquals(700, sessionTabRevealOffset(0, 100, 1000, 300, current = 0, maximum = 700, rtl = true, margin = 20))
        // Physical 800..1000 is the logical start: already visible at offset 0.
        assertEquals(0, sessionTabRevealOffset(800, 1000, 1000, 300, current = 0, maximum = 700, rtl = true, margin = 20))
    }

    @Test fun revealWithoutOverflowStaysAtZero() {
        assertEquals(0, sessionTabRevealOffset(0, 100, 300, 300, current = 0, maximum = 0, rtl = false, margin = 20))
    }

    @Test fun dragPreviewSurvivesUnrelatedListChanges() {
        val preview = listOf(listOf("b"), listOf("a"), listOf("c"), listOf("d"))
        // "c" exits in the background and "e" starts.
        val live = listOf(listOf("a"), listOf("b"), listOf("d"), listOf("e"))
        assertEquals(listOf(listOf("b"), listOf("a"), listOf("d"), listOf("e")),
            reconcileSessionTabPreview(preview, live, dragged = "b"))
    }

    @Test fun dragPreviewIsRevokedWhenTheDraggedTabOrGroupingChanges() {
        val preview = listOf(listOf("a"), listOf("b", "c"))
        assertNull(reconcileSessionTabPreview(preview, listOf(listOf("b", "c")), dragged = "a"))
        assertNull(reconcileSessionTabPreview(preview, listOf(listOf("a"), listOf("b"), listOf("c")), dragged = "a"))
        // The same pair in the other pane order is still the same row.
        assertEquals(listOf(listOf("a"), listOf("c", "b")),
            reconcileSessionTabPreview(preview, listOf(listOf("c", "b"), listOf("a")), dragged = "a"))
    }

    @Test fun historyOutputKeepsTheLastLines() {
        assertEquals(HistoryOutputTail("b\nc", 1), historyOutputTail("a\nb\nc", 2))
        assertEquals(HistoryOutputTail("a\nb\nc", 0), historyOutputTail("a\nb\nc", 3))
        assertEquals(HistoryOutputTail("a\nb\nc", 0), historyOutputTail("a\nb\nc", 10))
        assertEquals(HistoryOutputTail("c", 2), historyOutputTail("a\nb\nc\n", 1))
        assertEquals(HistoryOutputTail("", 0), historyOutputTail("", 5))
    }

    @Test fun workspaceNamesAreValidatedWithAReason() {
        assertEquals(WorkspaceNameProblem.Empty, workspaceNameProblem("   "))
        assertEquals(WorkspaceNameProblem.TooLong, workspaceNameProblem("a".repeat(WorkspaceNameMaxLength + 1)))
        assertEquals(WorkspaceNameProblem.ControlCharacter, workspaceNameProblem("a\nb"))
        assertNull(workspaceNameProblem("a".repeat(WorkspaceNameMaxLength)))
        assertNull(workspaceNameProblem("Build"))
    }

    @Test fun workspaceFilterNamesMatchEverywhere() {
        assertEquals(R.string.workspace_all, workspaceFilterLabel(WorkspaceRegistry.ALL))
        assertEquals(R.string.workspace_unassigned, workspaceFilterLabel(WorkspaceRegistry.UNASSIGNED))
        assertNull(workspaceFilterLabel("custom"))
        val labels = mapOf(R.string.workspace_all to "All", R.string.workspace_unassigned to "Unassigned")
        assertEquals("All", workspaceFilterName(WorkspaceRegistry.State(selected = WorkspaceRegistry.ALL)) { labels.getValue(it) })
        assertEquals("", workspaceFilterName(WorkspaceRegistry.State(selected = "missing")) { labels.getValue(it) })
    }
}
