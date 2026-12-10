package dev.terminal.app

import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.Color
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.terminal.app.ui.DroidTheme
import dev.terminal.app.ui.SessionUi
import dev.terminal.app.ui.TabOverview
import dev.terminal.app.ui.TerminalChromeColors
import dev.terminal.app.ui.TerminalHapticFeedbackProvider
import dev.terminal.app.ui.TerminalPaneState
import dev.terminal.runtime.workspace.Workspace
import dev.terminal.runtime.workspace.WorkspaceLaunch
import dev.terminal.runtime.workspace.WorkspaceRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith

/** The tab overview's trailing floating action swaps between running startups and closing all. */
@RunWith(AndroidJUnit4::class)
class TabOverviewToolbarTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val workspaceId = "11111111-1111-4111-8111-111111111111"
    private val launch = WorkspaceLaunch("22222222-2222-4222-8222-222222222222", "Build", "profile-1",
        startWithWorkspace = true)

    @Test fun emptyPermanentWorkspaceWithStartupsRunsThemFromTheCloseAllSlot() {
        val sessions = mutableStateOf(emptyList<SessionUi>())
        var runs = 0
        val state = WorkspaceRegistry.State(listOf(Workspace(workspaceId, "Project", false, listOf(launch))),
            selected = workspaceId)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            // The activity carries the app's own language, which can differ from the system locale.
            var closeAll = ""
            var run = ""
            scenario.onActivity {
                closeAll = it.getString(R.string.workspace_close_sessions_description, "Project")
                run = it.getString(R.string.workspace_run_default_sessions)
            }
            scenario.onActivity { activity -> activity.setContent {
                DroidTheme { TerminalHapticFeedbackProvider {
                    TabOverview(sessions = sessions.value, activeSessionId = sessions.value.firstOrNull()?.id,
                        active = true, terminatingSessionIds = emptySet(), colors = TerminalChromeColors(Color.Black),
                        paneState = TerminalPaneState(), workspaceState = state, workspaceSessionStateKnown = true,
                        profilePickerVisible = false, profiles = emptyList(), profileEnvironments = emptyMap(),
                        profileInstallationStatuses = emptyMap(), onSelect = {}, onTerminate = {}, onRename = {},
                        onMove = {}, onInfo = {}, onReorder = {}, canSplit = { false }, onSplit = {}, canPair = { _, _ -> false },
                        onPair = { _, _, _ -> }, onUnsplit = {},
                        onSplitDirection = {}, onSelectWorkspace = {}, onCreateWorkspace = {},
                        onCloseWorkspaceSessions = {}, onDeleteEmptyTemporaryWorkspace = {},
                        onRunWorkspaceStartups = { runs++ }, onNew = {}, onSettings = {}, onClose = {},
                        onSelectProfile = {}, onLaunchWorkspace = {}, onDismissProfilePicker = {})
                } }
            } }
            settle()
            val runButton = waitForDescription(run)
            assertNotNull("The startup launches take the close-all slot: " + dump(), runButton)
            assertNull("Close all gives its slot to the startup launches", byDescription(closeAll))
            var target = runButton
            while (target != null && !target.isClickable) target = target.parent
            assertNotNull("The run action is clickable", target)
            target!!.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            settle()
            assertEquals(1, runs)

            scenario.onActivity { sessions.value = listOf(SessionUi("tab-1", "NATIVE", "Shell", "RUNNING")) }
            settle()
            assertNotNull("An open session brings close all back", waitForDescription(closeAll))
            assertNull(byDescription(run))
        }
    }

    @Test fun workspaceWithoutStartupsKeepsCloseAll() {
        val state = WorkspaceRegistry.State(listOf(Workspace(workspaceId, "Project", false)), selected = workspaceId)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity -> activity.setContent {
                DroidTheme { TerminalHapticFeedbackProvider {
                    TabOverview(sessions = emptyList(), activeSessionId = null, active = true,
                        terminatingSessionIds = emptySet(), colors = TerminalChromeColors(Color.Black),
                        paneState = TerminalPaneState(), workspaceState = state, workspaceSessionStateKnown = true,
                        profilePickerVisible = false, profiles = emptyList(), profileEnvironments = emptyMap(),
                        profileInstallationStatuses = emptyMap(), onSelect = {}, onTerminate = {}, onRename = {},
                        onMove = {}, onInfo = {}, onReorder = {}, canSplit = { false }, onSplit = {}, canPair = { _, _ -> false },
                        onPair = { _, _, _ -> }, onUnsplit = {},
                        onSplitDirection = {}, onSelectWorkspace = {}, onCreateWorkspace = {},
                        onCloseWorkspaceSessions = {}, onDeleteEmptyTemporaryWorkspace = {},
                        onRunWorkspaceStartups = {}, onNew = {}, onSettings = {}, onClose = {},
                        onSelectProfile = {}, onLaunchWorkspace = {}, onDismissProfilePicker = {})
                } }
            } }
            settle()
            var closeAll = ""
            var run = ""
            scenario.onActivity {
                closeAll = it.getString(R.string.workspace_close_sessions_description, "Project")
                run = it.getString(R.string.workspace_run_default_sessions)
            }
            assertNotNull(waitForDescription(closeAll))
            assertNull(byDescription(run))
        }
    }

    private fun dump(): String {
        instrumentation.uiAutomation.clearCache()
        val out = mutableListOf<String>()
        fun visit(node: AccessibilityNodeInfo?) {
            if (node == null) return
            if (node.contentDescription != null || node.text != null) out += "${node.contentDescription}|${node.text}|${node.isVisibleToUser}"
            for (i in 0 until node.childCount) visit(node.getChild(i))
        }
        visit(instrumentation.uiAutomation.rootInActiveWindow)
        return out.joinToString("; ")
    }

    private fun settle() { SystemClock.sleep(1200); instrumentation.waitForIdleSync() }

    /** Waits up to five seconds for a node, since the accessibility connection may still be starting. */
    private fun waitForDescription(value: String): AccessibilityNodeInfo? {
        val deadline = SystemClock.elapsedRealtime() + 5000
        while (SystemClock.elapsedRealtime() < deadline) {
            byDescription(value)?.let { return it }
            SystemClock.sleep(100)
        }
        return null
    }

    private fun byDescription(value: String): AccessibilityNodeInfo? {
        instrumentation.uiAutomation.clearCache()
        fun visit(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
            if (node == null) return null
            if (node.isVisibleToUser && node.contentDescription?.toString() == value) return node
            for (i in 0 until node.childCount) visit(node.getChild(i))?.let { return it }
            return null
        }
        return visit(instrumentation.uiAutomation.rootInActiveWindow)
    }
}
