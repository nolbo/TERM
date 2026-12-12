package dev.terminal.app

import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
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
import dev.terminal.runtime.session.SessionProfile
import dev.terminal.runtime.session.SessionRuntime
import dev.terminal.runtime.workspace.Workspace
import dev.terminal.runtime.workspace.WorkspaceLaunch
import dev.terminal.runtime.workspace.WorkspaceRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** The session area adds sessions from its + menu; the tab switcher button only opens the tab overview. */
@RunWith(AndroidJUnit4::class)
class FloatingSessionBarNewSessionMenuTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val profile = SessionProfile("profile-menu-shell", "Menu shell", SessionRuntime.NATIVE, "/system/bin/sh")
    private val workspaceId = "55555555-5555-4555-8555-555555555555"
    private val launch = WorkspaceLaunch("66666666-6666-4666-8666-666666666666", "Menu build", profile.id)
    private val state = WorkspaceRegistry.State(listOf(Workspace(workspaceId, "Project", false, listOf(launch))),
        selected = workspaceId)

    @Test fun newSessionButtonOpensMenuAndTabButtonOnlyOpensTabs() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            var tabs = 0
            var prepared = 0
            val selectedProfiles = mutableListOf<String>()
            val launched = mutableListOf<String>()
            var tabButton = ""
            var newSession = ""
            scenario.onActivity { activity ->
                tabButton = activity.resources.getQuantityString(R.plurals.session_tab_switcher_open, 0, 0)
                newSession = activity.getString(R.string.new_session)
                activity.setContent {
                    DroidTheme { TerminalHapticFeedbackProvider {
                        FloatingSessionBar(sessions = emptyList(), activeSessionId = null, active = true,
                            terminatingSessionIds = emptySet(), onSelect = {}, onRename = {}, onMove = {}, onTerminate = {},
                            onTabs = { tabs++ }, onSettings = {}, colors = TerminalChromeColors(Color.Black),
                            workspaceState = state, onSelectWorkspace = {}, onCreateWorkspace = {},
                            workspaceSessionStateKnown = true, onRunWorkspaceStartups = {}, onInfo = {},
                            paneState = TerminalPaneState(), canSplit = { false }, onSplit = {}, onUnsplit = {},
                            onSplitDirection = {}, profiles = listOf(profile),
                            onPrepareNewSessionMenu = { prepared++; true },
                            onSelectProfile = { selectedProfiles += it.id },
                            onLaunchWorkspace = { launched += it.id })
                    } }
                }
            }
            settle()
            val tabs0 = button(tabButton)
            assertFalse("The tab switcher button no longer adds sessions on long press", tabs0.isLongClickable)
            assertTrue(tabs0.performAction(AccessibilityNodeInfo.ACTION_CLICK))
            settle()
            assertEquals("A tap opens the tab overview", 1, tabs)
            assertNull("The tab switcher button does not open the menu", find { it.text?.toString() == profile.name })

            assertTrue(button(newSession).performAction(AccessibilityNodeInfo.ACTION_CLICK))
            settle()
            assertEquals("The new-session button does not open the tab overview", 1, tabs)
            assertEquals(1, prepared)
            assertNotNull("The menu lists the Workspace launch configuration", find { it.text?.toString() == launch.name })
            click(profile.name)
            settle()
            assertEquals(listOf(profile.id), selectedProfiles)
            assertEquals("Choosing a profile does not launch the configuration", emptyList<String>(), launched)
            assertNull("Choosing a profile closes the menu", find { it.text?.toString() == profile.name })

            assertTrue(button(newSession).performAction(AccessibilityNodeInfo.ACTION_CLICK))
            settle()
            click(launch.name)
            settle()
            assertEquals(listOf(launch.id), launched)
            assertEquals(1, tabs)
        }
    }

    @Test fun workspaceAndSettingsButtonsAreHiddenWhileTheFilterHasTabs() {
        val sessions = mutableStateOf(emptyList<SessionUi>())
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            var selector = ""
            var settings = ""
            scenario.onActivity { activity ->
                selector = activity.getString(R.string.workspace_selector, "Project")
                settings = activity.getString(R.string.settings)
                activity.setContent {
                    DroidTheme { TerminalHapticFeedbackProvider {
                        FloatingSessionBar(sessions = sessions.value, activeSessionId = sessions.value.firstOrNull()?.id,
                            active = true, terminatingSessionIds = emptySet(), onSelect = {}, onRename = {}, onMove = {},
                            onTerminate = {}, onTabs = {}, onSettings = {}, colors = TerminalChromeColors(Color.Black),
                            workspaceState = state, onSelectWorkspace = {}, onCreateWorkspace = {},
                            workspaceSessionStateKnown = true, onRunWorkspaceStartups = {}, onInfo = {},
                            paneState = TerminalPaneState(), canSplit = { false }, onSplit = {}, onUnsplit = {},
                            onSplitDirection = {})
                    } }
                }
            }
            settle()
            assertNotNull("An empty Workspace shows its button", find { it.contentDescription?.toString() == selector })
            assertNotNull("An empty Workspace shows settings", find { it.contentDescription?.toString() == settings })
            scenario.onActivity { sessions.value = listOf(SessionUi("menu-session", "NATIVE", "Menu tab", "RUNNING")) }
            settle()
            assertNotNull("The tab is shown", find { it.text?.toString()?.contains("Menu tab") == true ||
                it.contentDescription?.toString()?.contains("Menu tab") == true })
            assertNull("A Workspace with tabs hides its button", find { it.contentDescription?.toString() == selector })
            assertNull("A Workspace with tabs hides the settings button", find { it.contentDescription?.toString() == settings })
            scenario.onActivity { sessions.value = emptyList() }
            settle()
            assertNotNull("The button returns when the Workspace is empty again",
                find { it.contentDescription?.toString() == selector })
            assertNotNull("Settings return when the Workspace is empty again",
                find { it.contentDescription?.toString() == settings })
        }
    }

    @Test fun floatingTabsAndButtonsCastUnclippedShadows() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.setContent {
                    DroidTheme { TerminalHapticFeedbackProvider {
                        // A white canvas makes the shadows measurable; the terminal's black hides them.
                        Box(Modifier.fillMaxSize().background(Color.White)) {
                            FloatingSessionBar(sessions = listOf(SessionUi("shadow-session", "NATIVE", "Shadow tab", "RUNNING")),
                                activeSessionId = null, active = true, terminatingSessionIds = emptySet(), onSelect = {},
                                onRename = {}, onMove = {}, onTerminate = {}, onTabs = {}, onSettings = {},
                                colors = TerminalChromeColors(Color.Black), workspaceState = state,
                                onSelectWorkspace = {}, onCreateWorkspace = {}, workspaceSessionStateKnown = true,
                                onRunWorkspaceStartups = {}, onInfo = {}, paneState = TerminalPaneState(),
                                canSplit = { false }, onSplit = {}, onUnsplit = {}, onSplitDirection = {})
                        }
                    } }
                }
            }
            settle()
            val density = instrumentation.targetContext.resources.displayMetrics.density
            val screenshot = requireNotNull(instrumentation.uiAutomation.takeScreenshot())
            fun shadowBelow(label: String, matches: (AccessibilityNodeInfo) -> Boolean) {
                val node = requireNotNull(find(matches)) { "$label is shown" }
                val bounds = android.graphics.Rect().also(node::getBoundsInScreen)
                val near = screenshot.getPixel(bounds.centerX(), bounds.bottom + (2 * density).toInt())
                val far = screenshot.getPixel(bounds.centerX(), bounds.bottom + (40 * density).toInt())
                assertTrue("$label casts a shadow below it: near=${Integer.toHexString(near)}",
                    android.graphics.Color.red(near) < 250)
                assertEquals("The canvas far below $label is untouched", 255, android.graphics.Color.red(far))
            }
            shadowBelow("The floating tab") { it.contentDescription?.toString()?.startsWith("Shadow tab") == true }
            shadowBelow("The trailing pill") {
                it.contentDescription?.toString() == instrumentation.targetContext.getString(R.string.new_session)
            }
        }
    }

    /** Waits for a session area button; a failure lists what accessibility exposes instead. */
    private fun button(description: String): AccessibilityNodeInfo {
        val end = SystemClock.uptimeMillis() + 5_000
        while (SystemClock.uptimeMillis() < end) {
            find { it.contentDescription?.toString() == description }?.let { labelled ->
                // The label may sit on a child of the merged clickable node.
                var node: AccessibilityNodeInfo? = labelled
                while (node != null && !node.isClickable) node = node.parent
                assertNotNull("The button is clickable", node)
                assertTrue("The button is enabled", node!!.isEnabled)
                return node
            }
            SystemClock.sleep(100)
        }
        val labels = mutableListOf<String>()
        find { node -> (node.contentDescription ?: node.text)?.let { labels += it.toString() }; false }
        throw AssertionError("No \"$description\" button; shown: $labels")
    }

    private fun settle() { SystemClock.sleep(800); instrumentation.waitForIdleSync() }

    /** The profile name also labels named launch rows, so profiles are matched last (their own group). */
    private fun click(text: String) {
        var last: AccessibilityNodeInfo? = null
        find { if (it.text?.toString() == text) last = it; false }
        var node = last
        assertNotNull("Menu item $text is shown", node)
        while (node != null && !node.isClickable) node = node.parent
        assertTrue(node!!.performAction(AccessibilityNodeInfo.ACTION_CLICK))
    }

    /** Searches every window: the menu is a popup above the activity window. */
    private fun find(predicate: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        instrumentation.uiAutomation.clearCache()
        fun visit(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
            if (node == null) return null
            if (node.isVisibleToUser && predicate(node)) return node
            for (i in 0 until node.childCount) visit(node.getChild(i))?.let { return it }
            return null
        }
        val roots = instrumentation.uiAutomation.windows.mapNotNull { it.root } +
            listOfNotNull(instrumentation.uiAutomation.rootInActiveWindow)
        return roots.firstNotNullOfOrNull(::visit)
    }
}
