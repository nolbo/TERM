package dev.terminal.app

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.SystemClock
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.terminal.runtime.ipc.IRuntimeService
import dev.terminal.runtime.lifecycle.VmRuntimeService
import dev.terminal.runtime.session.Environment
import dev.terminal.runtime.session.SessionProfile
import dev.terminal.runtime.session.SessionRuntime
import dev.terminal.runtime.storage.SharedFolder
import dev.terminal.runtime.workspace.Workspace
import dev.terminal.runtime.workspace.WorkspaceLaunch
import dev.terminal.runtime.workspace.WorkspaceRegistry
import java.io.File
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Every reorderable settings list shares the Edit/Done toggle, and system Back only leaves edit mode. */
@RunWith(AndroidJUnit4::class)
class SettingsEditModeUiTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private fun label(id: Int) = context.getString(id)

    @Test fun backLeavesEditModeBeforeLeavingEachSettingsList() = withRuntime { runtime ->
        val folder = SharedFolder(UUID.randomUUID().toString(), "Edit${UUID.randomUUID().toString().take(6)}", emptySet())
        val workspace = Workspace(UUID.randomUUID().toString(), "Edit mode ${UUID.randomUUID().toString().take(6)}", false)
        assertEquals("", runtime.saveSharedFolder(folder.json().toString()))
        assertEquals("", runtime.saveWorkspace(workspace.json().toString()))
        try {
            listOf(
                Intent(context, ProfilesActivity::class.java),
                Intent(context, EnvironmentActivity::class.java),
                Intent(context, SharedFoldersActivity::class.java),
                Intent(context, WorkspacesActivity::class.java),
                Intent(context, SettingsDetailActivity::class.java).putExtra(SettingsDetailActivity.EXTRA_CATEGORY, SettingsDetailActivity.TOOLBAR),
            ).forEach { intent ->
                ActivityScenario.launch<Activity>(intent).use { scenario ->
                    val screen = intent.component!!.shortClassName
                    button(R.string.toolbar_edit)
                    await("$screen enters edit mode") { described(label(R.string.toolbar_done)) != null }
                    back()
                    await("$screen leaves edit mode on Back") { described(label(R.string.toolbar_edit)) != null }
                    assertEquals("$screen stays open", Lifecycle.State.RESUMED, scenario.state)
                    back()
                    await("$screen closes on the next Back") { scenario.state == Lifecycle.State.DESTROYED }
                }
            }
        } finally {
            runtime.deleteSharedFolder(folder.id)
            runtime.deleteWorkspace(workspace.id)
        }
    }

    @Test fun environmentAndSharedFolderOrderIsSavedAndAppliedImmediately() = withRuntime { runtime ->
        val store = SessionProfiles(context)
        val suffix = UUID.randomUUID().toString().take(6)
        val environments = listOf("Order env A $suffix", "Order env B $suffix").map { name ->
            val environment = Environment.create(SessionRuntime.ROOTLESS, name)
            store.delete(store.save(SessionProfile(UUID.randomUUID().toString(), name, SessionRuntime.ROOTLESS, "/bin/bash"), environment).id)
            environment
        }
        val folders = listOf("OrderA$suffix", "OrderB$suffix").map { SharedFolder(UUID.randomUUID().toString(), it, emptySet()) }
        folders.forEach { assertEquals("", runtime.saveSharedFolder(it.json().toString())) }
        val preferences = listOf(SettingsListOrder.ENVIRONMENTS, SettingsListOrder.SHARED_FOLDERS)
            .associateWith { context.getSharedPreferences(it, Context.MODE_PRIVATE) }
        val previous = preferences.mapValues { it.value.getString(KEY_PROFILE_ORDER, null) }
        fun saved(name: String) = parseProfileOrder(preferences.getValue(name).getString(KEY_PROFILE_ORDER, null))
        try {
            // Place the fixtures first so they are on screen in long device lists.
            preferences.getValue(SettingsListOrder.ENVIRONMENTS).edit()
                .putString(KEY_PROFILE_ORDER, org.json.JSONArray(environments.map { it.id.value }).toString()).commit()
            preferences.getValue(SettingsListOrder.SHARED_FOLDERS).edit()
                .putString(KEY_PROFILE_ORDER, org.json.JSONArray(folders.map { it.id }).toString()).commit()
            ActivityScenario.launch(EnvironmentActivity::class.java).use {
                moveDown(environments[0].name, environments[1].name)
                await("Environment order is saved") {
                    saved(SettingsListOrder.ENVIRONMENTS).filter { id -> environments.any { it.id.value == id } } ==
                        listOf(environments[1].id.value, environments[0].id.value)
                }
            }
            ActivityScenario.launch(SharedFoldersActivity::class.java).use {
                moveDown(folders[0].name, folders[1].name)
                await("Shared folder order is saved") {
                    saved(SettingsListOrder.SHARED_FOLDERS).filter { id -> folders.any { it.id == id } } == listOf(folders[1].id, folders[0].id)
                }
            }
        } finally {
            preferences.forEach { (name, prefs) ->
                prefs.edit().apply { previous[name]?.let { putString(KEY_PROFILE_ORDER, it) } ?: remove(KEY_PROFILE_ORDER) }.commit()
            }
            folders.forEach { runtime.deleteSharedFolder(it.id) }
            environments.forEach { runtime.deleteEnvironment(it.id.value) }
        }
    }

    @Test fun workspaceLaunchOrderChangesOnlyTheDraftUntilSave() = withRuntime { runtime ->
        val profile = SessionProfiles(context).all().first()
        val launches = listOf("First launch", "Second launch").map { WorkspaceLaunch(UUID.randomUUID().toString(), it, profile.id) }
        val workspace = Workspace(UUID.randomUUID().toString(), "Launch order ${UUID.randomUUID().toString().take(6)}", false, launches)
        assertEquals("", runtime.saveWorkspace(workspace.json().toString()))
        fun savedLaunches() = WorkspaceRegistry.State.parse(runtime.workspacesJson).workspaces.single { it.id == workspace.id }.launches.map { it.id }
        try {
            ActivityScenario.launch<Activity>(WorkspaceEditActivity.intent(context, workspace.id)).use { scenario ->
                moveDown(launches[0].name, launches[1].name)
                SystemClock.sleep(500)
                assertEquals("Reordering edits the draft only", launches.map { it.id }, savedLaunches())
                back()
                await("Back leaves launch edit mode") { described(label(R.string.toolbar_edit)) != null }
                assertEquals(Lifecycle.State.RESUMED, scenario.state)
                assertNull("Back in edit mode does not ask to discard", find { it.text?.toString() == label(R.string.profile_discard) })
                button(R.string.save)
                await("Save applies the new launch order") { savedLaunches() == listOf(launches[1].id, launches[0].id) }
            }
        } finally { runtime.deleteWorkspace(workspace.id) }
    }

    @Test fun customFontOrderUsesEditHandlesAndBackOnlyLeavesEditMode() {
        val preferences = context.getSharedPreferences(SettingsDetailActivity.TERMINAL_PREFERENCES, Context.MODE_PRIVATE)
        val previous = preferences.getString(KEY_CUSTOM_FONTS, null)
        val store = CustomTerminalFontStore(context)
        val sources = listOf("/system/fonts/Roboto-Regular.ttf", "/system/fonts/NotoSerif-Regular.ttf")
            .map(::File).filter { it.isFile }
        org.junit.Assume.assumeTrue("Two system fonts are needed", sources.size == 2)
        val fonts = sources.mapIndexed { index, source -> CustomTerminalFont(store.import(android.net.Uri.fromFile(source)), "Order font ${index + 1}") }
        try {
            saveCustomTerminalFonts(preferences, fonts)
            ActivityScenario.launch<Activity>(Intent(context, SettingsDetailActivity::class.java)
                .putExtra(SettingsDetailActivity.EXTRA_CATEGORY, SettingsDetailActivity.APPEARANCE)).use { scenario ->
                await("The font Edit FAB appears once the font section is on screen") {
                    described(label(R.string.toolbar_edit)) != null ||
                        run { find { it.isScrollable }?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD); false }
                }
                assertNull("No arrow buttons remain", find { it.contentDescription?.toString()?.contains("Move font") == true })
                moveDown(fonts[0].name, fonts[1].name)
                await("Font order is saved") { customTerminalFonts(preferences).map { it.uri } == listOf(fonts[1].uri, fonts[0].uri) }
                back()
                await("Back leaves font edit mode") { described(label(R.string.toolbar_done)) == null }
                assertEquals(Lifecycle.State.RESUMED, scenario.state)
            }
        } finally {
            preferences.edit().apply { previous?.let { putString(KEY_CUSTOM_FONTS, it) } ?: remove(KEY_CUSTOM_FONTS) }.commit()
            val kept = customTerminalFonts(preferences).map { it.uri }
            fonts.filter { it.uri !in kept }.forEach { store.remove(it.uri) }
        }
    }

    private fun moveDown(first: String, second: String) {
        button(R.string.toolbar_edit)
        var handle: AccessibilityNodeInfo? = null
        await("Handle for $first") {
            handle = described(context.getString(R.string.toolbar_move, first))
            // Device lists can be long: scroll toward the group that holds the fixture.
            if (handle == null) find { it.isScrollable }?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
            handle != null
        }
        val down = handle!!.actionList.single { it.label?.toString() == label(R.string.toolbar_move_down) }
        assertTrue(handle!!.performAction(down.id))
        await("$second moves above $first") {
            val top = { name: String -> find { it.text?.toString() == name }?.let { node -> android.graphics.Rect().also(node::getBoundsInScreen).top } }
            val a = top(first); val b = top(second)
            a != null && b != null && b < a
        }
    }

    private fun withRuntime(test: (IRuntimeService) -> Unit) {
        val queue = LinkedBlockingQueue<IRuntimeService>()
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) { queue.offer(IRuntimeService.Stub.asInterface(binder)) }
            override fun onServiceDisconnected(name: ComponentName) = Unit
        }
        assertTrue(context.bindService(Intent(context, VmRuntimeService::class.java), connection, Context.BIND_AUTO_CREATE))
        try { test(requireNotNull(queue.poll(15, TimeUnit.SECONDS))) } finally { context.unbindService(connection) }
    }
    private fun back() { instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK); instrumentation.waitForIdleSync() }
    private fun find(predicate: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        instrumentation.waitForIdleSync()
        instrumentation.uiAutomation.clearCache()
        fun visit(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
            if (node == null) return null
            if (node.isVisibleToUser && predicate(node)) return node
            for (index in 0 until node.childCount) visit(node.getChild(index))?.let { return it }
            return null
        }
        return visit(instrumentation.uiAutomation.rootInActiveWindow)
    }
    private fun described(value: String) = find { it.contentDescription?.toString() == value }
    private fun button(resource: Int) {
        var target: AccessibilityNodeInfo? = null
        await("Button: ${label(resource)}") {
            target = described(label(resource)) ?: find { it.text?.toString() == label(resource) }
            target != null
        }
        var clickable = target!!
        while (!clickable.isClickable && clickable.parent != null) clickable = clickable.parent
        assertTrue(clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK))
        instrumentation.waitForIdleSync()
    }
    private fun await(message: String, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 15_000
        while (!condition() && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(100)
        assertTrue(message, condition())
    }
}
