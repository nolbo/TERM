package dev.terminal.app

import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.terminal.app.ui.DroidTheme
import dev.terminal.app.ui.SharedFolderEditor
import dev.terminal.app.ui.SharedFoldersSnapshot
import dev.terminal.runtime.session.Environment
import dev.terminal.runtime.session.SessionRuntime
import dev.terminal.runtime.storage.SharedFolder
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

/** Checks retirement of AVF connections while retaining public-to-private restoration. */
@RunWith(AndroidJUnit4::class)
class AvfSharedFolderUiTest {
    @Test fun anyChangeDropsRetiredAvfConnectionWithoutTouchingTheFolder() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val environment = Environment.create(SessionRuntime.AVF, "Private AVF")
        val folder = SharedFolder(UUID.randomUUID().toString(), "Code", setOf(environment.id))
        val snapshot = SharedFoldersSnapshot(listOf(folder), emptyMap(), listOf(environment))
        var applied: SharedFolder? = null
        ActivityScenario.launch(ProfilesActivity::class.java).use { scenario ->
            scenario.onActivity { activity -> activity.setContent {
                DroidTheme { SharedFolderEditor(folder.json().toString(), snapshot, null, false,
                    onSave = { error("A saved folder has no page Save") }, onBack = {}, immediate = true,
                    onApply = { applied = it }) }
            } }
            assertNull("A saved folder has no Save action", find { it.contentDescription?.toString() == context.getString(R.string.save) })
            assertTrue(button(context.getString(R.string.workspace_name)).performAction(AccessibilityNodeInfo.ACTION_CLICK))
            val field = await { it.className?.toString() == "android.widget.EditText" }
            assertTrue(field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, android.os.Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "Code2")
            }))
            await { it.className?.toString() == "android.widget.EditText" && it.text?.toString() == "Code2" }
            assertTrue(button(context.getString(R.string.confirm)).performAction(AccessibilityNodeInfo.ACTION_CLICK))
            val deadline = SystemClock.elapsedRealtime() + 10_000
            while (applied == null && SystemClock.elapsedRealtime() < deadline) { instrumentation.waitForIdleSync(); SystemClock.sleep(50) }
            // The retired AVF connection cannot be saved, so the first change drops it.
            assertEquals(folder.copy(name = "Code2", environments = emptySet()), applied)
            instrumentation.waitForIdleSync()
            instrumentation.uiAutomation.clearCache()
            fun texts(node: AccessibilityNodeInfo?): List<String> = if (node == null) emptyList() else
                listOfNotNull(node.text?.toString()) + (0 until node.childCount).flatMap { texts(node.getChild(it)) }
            val visible = texts(instrumentation.uiAutomation.rootInActiveWindow)
            assertFalse(visible.any { it.contains(environment.name) || it.contains(folder.guestPath) })
            assertFalse(visible.contains(context.getString(R.string.shared_to_vm)))
            assertFalse(visible.contains(context.getString(R.string.shared_from_vm)))
        }
    }

    private fun find(predicate: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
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
    private fun await(predicate: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo {
        val deadline = SystemClock.elapsedRealtime() + 10_000
        while (SystemClock.elapsedRealtime() < deadline) {
            find(predicate)?.let { return it }
            SystemClock.sleep(50)
        }
        error("Shared folder control missing")
    }
    private fun button(text: String): AccessibilityNodeInfo {
        var node: AccessibilityNodeInfo? = await { it.text?.toString() == text || it.contentDescription?.toString() == text }
        while (node != null && !node.isClickable) node = node.parent
        return requireNotNull(node) { "$text is not a button" }
    }
    @Test fun avfOffersNoAndroidStoragePermissionControls() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        var changed = false
        ActivityScenario.launch(ProfilesActivity::class.java).use { scenario ->
            scenario.onActivity { activity -> activity.setContent {
                DroidTheme {
                    androidx.compose.material3.Text("AVF permission preview")
                    EnvironmentStorageAccessSettings(dev.terminal.runtime.session.EnvironmentRuntime.AVF,
                        allowed = true, osGranted = true, editable = true,
                        onChange = { changed = true }, onOpenSettings = { changed = true })
                }
            } }
            instrumentation.waitForIdleSync()
            instrumentation.uiAutomation.clearCache()
            fun texts(node: AccessibilityNodeInfo?): List<String> = if (node == null) emptyList() else
                listOfNotNull(node.text?.toString()) + (0 until node.childCount).flatMap { texts(node.getChild(it)) }
            var visible = texts(instrumentation.uiAutomation.rootInActiveWindow)
            val deadline = SystemClock.elapsedRealtime() + 10_000
            while (!visible.contains("AVF permission preview") && SystemClock.elapsedRealtime() < deadline) {
                instrumentation.waitForIdleSync()
                SystemClock.sleep(50)
                instrumentation.uiAutomation.clearCache()
                visible = texts(instrumentation.uiAutomation.rootInActiveWindow)
            }
            assertTrue("AVF permission preview did not render", visible.contains("AVF permission preview"))
            assertFalse(visible.contains(instrumentation.targetContext.getString(R.string.environment_storage_access)))
            assertFalse(visible.contains(instrumentation.targetContext.getString(R.string.environment_storage_android_permission)))
            assertFalse(changed)
        }
    }

    @Test fun publicRestoreRequiresPermissionAndConversionConsent() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val environment = Environment.create(SessionRuntime.AVF, "AVF conversion preview")
        val folder = SharedFolder(UUID.randomUUID().toString(), "Project", setOf(environment.id), androidStorage = true)
        val snapshot = SharedFoldersSnapshot(listOf(folder), emptyMap(), listOf(environment))
        var converted = 0
        var applied = 0
        fun awaitDismissed(text: String) {
            val deadline = SystemClock.elapsedRealtime() + 10_000
            while (SystemClock.elapsedRealtime() < deadline) {
                if (find { it.text?.toString() == text } == null) return
                SystemClock.sleep(50)
            }
            error("Conversion dialog did not close")
        }
        ActivityScenario.launch(ProfilesActivity::class.java).use { scenario ->
            scenario.onActivity { activity -> activity.setContent {
                DroidTheme { SharedFolderEditor(folder.json().toString(), snapshot, null, false,
                    onSave = { error("A saved folder has no page Save") }, onBack = {}, immediate = true,
                    onApply = { applied++ }, onConvert = { converted++ }) }
            } }
            val convert = context.getString(R.string.shared_folder_convert)
            // Other edits wait for the conversion, which needs all-files access.
            assertFalse(button(context.getString(R.string.workspace_name)).isEnabled)
            val action = button(convert)
            assertEquals(android.os.Environment.isExternalStorageManager(), action.isEnabled)
            if (action.isEnabled) {
                assertTrue(action.performAction(AccessibilityNodeInfo.ACTION_CLICK))
                button(context.getString(R.string.cancel))
                assertEquals(0, converted)
                // The first tap only opens consent; Cancel converts nothing.
                assertTrue(button(context.getString(R.string.cancel)).performAction(AccessibilityNodeInfo.ACTION_CLICK))
                awaitDismissed(context.getString(R.string.cancel))
                assertEquals(0, converted)
                assertTrue(button(convert).performAction(AccessibilityNodeInfo.ACTION_CLICK))
                button(context.getString(R.string.cancel))
                assertTrue(button(convert).performAction(AccessibilityNodeInfo.ACTION_CLICK))
                instrumentation.waitForIdleSync()
                assertEquals(1, converted)
            }
            assertEquals(0, applied)
        }
    }

}
