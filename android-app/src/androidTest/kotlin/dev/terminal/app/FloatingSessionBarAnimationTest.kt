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
import dev.terminal.app.ui.SessionUi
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

    // The spatial motion itself is not sampled here: accessibility bounds update less often than
    // a slow emulator draws frames, so only the two resting widths are checked.
    @Test fun doubleTappingTheActiveTabCollapsesAndRestoresTitles() {
        val collapsed = mutableStateOf(false)
        val tabs = listOf(SessionUi("tab-a", "NATIVE", "Alpha shell", "RUNNING"),
            SessionUi("tab-b", "NATIVE", "Beta shell", "RUNNING"), SessionUi("tab-c", "NATIVE", "Gamma shell", "RUNNING"))
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            var toggleLabel = ""
            scenario.onActivity { activity ->
                toggleLabel = activity.getString(R.string.session_tabs_collapse)
                activity.setContent {
                    DroidTheme { TerminalHapticFeedbackProvider {
                        FloatingSessionBar(tabsCollapsed = collapsed.value,
                            onToggleTabsCollapsed = { collapsed.value = !collapsed.value },
                            sessions = tabs, activeSessionId = "tab-a", active = true,
                            terminatingSessionIds = emptySet(), onSelect = {}, onRename = {}, onMove = {}, onTerminate = {},
                            onTabs = {}, onSettings = {}, colors = TerminalChromeColors(Color.Black),
                            workspaceState = unassigned, onSelectWorkspace = {}, onCreateWorkspace = {},
                            workspaceSessionStateKnown = true, onRunWorkspaceStartups = {}, onInfo = {},
                            paneState = TerminalPaneState(), canSplit = { false }, onSplit = {}, onUnsplit = {},
                            onSplitDirection = {})
                    } }
                }
            }
            settle()
            // The accessibility connection may still be starting; wait for the first tab.
            val ready = SystemClock.uptimeMillis() + 5000
            while (bounds("Beta shell") == null && SystemClock.uptimeMillis() < ready) SystemClock.sleep(100)
            val full = bounds("Beta shell")?.width() ?: 0
            assertTrue("The inactive tab shows its title, width $full", full > 0)
            val active = assertNodeCenter("Alpha shell")
            assertTrue("The active tab offers the toggle to accessibility", hasAction(toggleLabel))

            doubleTap(active)
            settle()
            val narrow = bounds("Beta shell")?.width() ?: 0
            assertTrue("Double tapping the active tab collapses titles", collapsed.value)
            assertTrue("The inactive tab narrows to its icon: $narrow < $full", narrow in 1 until full)

            // Collapsed, the active tab is its icon and close button; double tap the icon.
            val collapsedTab = bounds("Alpha shell")!!
            val density = InstrumentationRegistry.getInstrumentation().targetContext.resources.displayMetrics.density
            doubleTap(android.graphics.Point(collapsedTab.left + (24 * density).toInt(), collapsedTab.centerY()))
            settle()
            assertTrue("Double tapping again restores titles", !collapsed.value)
            assertTrue("The inactive tab is back to its title width", (bounds("Beta shell")?.width() ?: 0) == full)
        }
    }

    private fun hasAction(label: String): Boolean {
        instrumentation.uiAutomation.clearCache()
        fun visit(node: AccessibilityNodeInfo?): Boolean {
            if (node == null) return false
            if (node.actionList.any { it.label?.toString() == label }) return true
            return (0 until node.childCount).any { visit(node.getChild(it)) }
        }
        return visit(instrumentation.uiAutomation.rootInActiveWindow)
    }

    private fun assertNodeCenter(description: String): android.graphics.Point {
        val rect = bounds(description)
        assertTrue("Missing $description", rect != null)
        return android.graphics.Point(rect!!.centerX(), rect.centerY())
    }

    /** Two quick taps injected as one stream, well inside the double-tap timeout. */
    private fun doubleTap(point: android.graphics.Point) {
        fun inject(action: Int, time: Long, down: Long) {
            val event = android.view.MotionEvent.obtain(down, time, action, point.x.toFloat(), point.y.toFloat(), 0)
            event.source = android.view.InputDevice.SOURCE_TOUCHSCREEN
            instrumentation.uiAutomation.injectInputEvent(event, true)
            event.recycle()
        }
        val first = SystemClock.uptimeMillis()
        inject(android.view.MotionEvent.ACTION_DOWN, first, first)
        inject(android.view.MotionEvent.ACTION_UP, first + 40, first)
        val second = first + 120
        SystemClock.sleep(120)
        inject(android.view.MotionEvent.ACTION_DOWN, second, second)
        inject(android.view.MotionEvent.ACTION_UP, second + 40, second)
    }

    /** Polls the node as fast as accessibility allows while the switch animates. */
    private fun sampleWidths(description: String): List<Int> {
        val widths = mutableListOf<Int>()
        val end = SystemClock.uptimeMillis() + 1200
        while (SystemClock.uptimeMillis() < end) widths += bounds(description)?.width() ?: 0
        return widths
    }

    private fun settle() { SystemClock.sleep(1200); instrumentation.waitForIdleSync() }

    private fun bounds(description: String): Rect? = node(description)?.let { found ->
        Rect().also { found.getBoundsInScreen(it) }
    }

    private fun node(description: String): AccessibilityNodeInfo? {
        instrumentation.uiAutomation.clearCache()
        fun visit(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
            if (node == null) return null
            if (node.contentDescription?.toString() == description) return node
            for (i in 0 until node.childCount) visit(node.getChild(i))?.let { return it }
            return null
        }
        return visit(instrumentation.uiAutomation.rootInActiveWindow)
    }
}
