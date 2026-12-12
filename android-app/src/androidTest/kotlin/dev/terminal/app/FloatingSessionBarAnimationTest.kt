package dev.terminal.app

import android.graphics.Rect
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.Color
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.terminal.app.ui.DroidTheme
import dev.terminal.app.ui.FloatingSessionBar
import dev.terminal.app.ui.TerminalChromeColors
import dev.terminal.app.ui.TerminalHapticFeedbackProvider
import dev.terminal.app.ui.TerminalPaneState
import dev.terminal.runtime.workspace.Workspace
import dev.terminal.runtime.workspace.WorkspaceLaunch
import dev.terminal.runtime.workspace.WorkspaceRegistry
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Switching Workspaces grows and shrinks the run-startups action instead of popping it. */
@RunWith(AndroidJUnit4::class)
class FloatingSessionBarAnimationTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val workspaceId = "33333333-3333-4333-8333-333333333333"
    private val withStartups = WorkspaceRegistry.State(listOf(Workspace(workspaceId, "Project", false,
        listOf(WorkspaceLaunch("44444444-4444-4444-8444-444444444444", "Build", "profile-1", startWithWorkspace = true)))),
        selected = workspaceId)
    private val unassigned = withStartups.copy(selected = WorkspaceRegistry.UNASSIGNED)

    @Test fun runActionAnimatesInAndOutWithTheWorkspace() {
        val state = mutableStateOf(unassigned)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            var run = ""
            var tabs = ""
            scenario.onActivity { activity ->
                run = activity.getString(R.string.workspace_run_default_sessions)
                tabs = activity.resources.getQuantityString(R.plurals.session_tab_switcher_open, 0, 0)
                activity.setContent {
                    DroidTheme { TerminalHapticFeedbackProvider {
                        FloatingSessionBar(sessions = emptyList(), activeSessionId = null, active = true,
                            terminatingSessionIds = emptySet(), onSelect = {}, onRename = {}, onMove = {}, onTerminate = {},
                            onTabs = {}, onSettings = {}, colors = TerminalChromeColors(Color.Black),
                            workspaceState = state.value, onSelectWorkspace = {}, onCreateWorkspace = {},
                            workspaceSessionStateKnown = true, onRunWorkspaceStartups = {}, onInfo = {},
                            paneState = TerminalPaneState(), canSplit = { false }, onSplit = {}, onUnsplit = {},
                            onSplitDirection = {})
                    } }
                }
            }
            settle()
            assertNull("No startups in the unassigned filter", bounds(run))
            assertNull("Without sessions the tab button is hidden", bounds(tabs))

            scenario.onActivity { state.value = withStartups }
            val growing = sampleWidths(run)
            val full = bounds(run)?.width() ?: 0
            assertTrue("The action is shown at full width, got $full", full > 0)
            assertTrue("The action grows through intermediate widths: $growing (full $full)",
                growing.any { it in 1 until full })

            scenario.onActivity { state.value = unassigned }
            val shrinking = sampleWidths(run)
            settle()
            assertNull("The action is gone after the switch", bounds(run))
            assertTrue("The action shrinks through intermediate widths: $shrinking (full $full)",
                shrinking.any { it in 1 until full })
        }
    }

    /** Polls the node as fast as accessibility allows while the switch animates. */
    private fun sampleWidths(description: String): List<Int> {
        val widths = mutableListOf<Int>()
        val end = SystemClock.uptimeMillis() + 1200
        while (SystemClock.uptimeMillis() < end) widths += bounds(description)?.width() ?: 0
        return widths
    }

    private fun settle() { SystemClock.sleep(1200); instrumentation.waitForIdleSync() }

    private fun bounds(description: String): Rect? {
        instrumentation.uiAutomation.clearCache()
        fun visit(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
            if (node == null) return null
            if (node.contentDescription?.toString() == description) return node
            for (i in 0 until node.childCount) visit(node.getChild(i))?.let { return it }
            return null
        }
        val node = visit(instrumentation.uiAutomation.rootInActiveWindow) ?: return null
        return Rect().also { node.getBoundsInScreen(it) }
    }
}
