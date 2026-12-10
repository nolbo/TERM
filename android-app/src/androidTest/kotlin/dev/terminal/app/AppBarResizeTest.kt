package dev.terminal.app

import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import androidx.activity.compose.setContent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.terminal.emulator.TerminalSession
import dev.terminal.view.TerminalView
import dev.terminal.app.ui.DroidTheme
import dev.terminal.app.ui.TerminalHapticFeedbackProvider
import dev.terminal.app.ui.TerminalToolbar
import dev.terminal.app.ui.TerminalToolbarLayout
import dev.terminal.app.ui.TerminalChromeColors
import androidx.compose.material3.Text
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.unit.dp
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Toolbar expansion overlays the terminal without changing its View or PTY geometry. */
@RunWith(AndroidJUnit4::class)
class AppBarResizeTest {
    @Test fun doubleTapDoesNotChangeToolbarOrTerminalHeight() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val visible = mutableStateOf(true)
        lateinit var terminal: TerminalView
        lateinit var backend: RemoteTerminalBackend
        var initialHeight = 0
        var initialTop = 0
        var barHeight = 0
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                backend = RemoteTerminalBackend(write = {}, resize = { _, _ -> })
                val session = TerminalSession("", "", emptyArray(), emptyArray(), 100, TerminalCallbacks {}, backend)
                barHeight = (104 * activity.resources.displayMetrics.density).toInt()
                activity.setContent {
                    DroidTheme { TerminalHapticFeedbackProvider {
                        TerminalToolbarLayout(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.statusBars)) {
                            AndroidView(factory = { context ->
                                TerminalView(context, null).apply {
                                    terminal = this
                                    setTerminalViewClient(TerminalInputCallbacks())
                                    setTextSize(16)
                                    attachSession(session)
                                }
                            }, modifier = Modifier.fillMaxSize())
                            TerminalToolbar(ToolbarConfig().visibleConfig(sessionOpen = true),
                                if (visible.value) ToolbarSheetMode.Default else ToolbarSheetMode.Hidden,
                                { visible.value = it != ToolbarSheetMode.Hidden }, 400.dp,
                                TerminalChromeColors(Color.Black)) { _, _ -> Text("Session tool") }

                        }
                    } }
                }
            }
            fun settle() { SystemClock.sleep(1500); instrumentation.waitForIdleSync() }
            fun top(): Int = IntArray(2).also { terminal.getLocationOnScreen(it) }[1]
            fun doubleTap() {
                val start = SystemClock.uptimeMillis()
                listOf(0L to MotionEvent.ACTION_DOWN, 40L to MotionEvent.ACTION_UP,
                    160L to MotionEvent.ACTION_DOWN, 200L to MotionEvent.ACTION_UP).forEach { (offset, action) ->
                    val event = MotionEvent.obtain(start, start + offset, action, 200f, 200f, 0)
                    try { terminal.onTouchEvent(event) } finally { event.recycle() }
                }
            }
            try {
                settle()
                scenario.onActivity {
                    initialHeight = terminal.height
                    initialTop = top()
                    assertTrue(initialHeight > barHeight)
                    doubleTap()
                }
                settle()
                scenario.onActivity {
                    assertTrue(visible.value)
                    assertEquals(initialHeight, terminal.height)
                    assertEquals(initialTop, top())
                    assertTrue("System status bar inset remains", top() > 0)
                    doubleTap()
                }
                settle()
                scenario.onActivity {
                    assertTrue(visible.value)
                    assertEquals(initialHeight, terminal.height)
                    assertEquals(initialTop, top())
                }
            } finally { scenario.onActivity { backend.close() } }
        }
    }

    @Test fun expandedToolbarKeepsTerminalGeometryAndReceivesOverlayTouches() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val mode = mutableStateOf(ToolbarSheetMode.Default)
        lateinit var terminal: TerminalView
        lateinit var backend: RemoteTerminalBackend
        val heights = mutableListOf<Int>()
        var resizeCalls = 0
        var toolbarClicks = 0
        var defaultHeight = 0
        var defaultRows = 0
        var defaultColumns = 0
        val actionLabel = "Toolbar overlay action"
        var actionBounds = Rect.Zero
        fun settle() { SystemClock.sleep(1500); instrumentation.waitForIdleSync() }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                backend = RemoteTerminalBackend(write = {}, resize = { _, _ -> resizeCalls++ })
                val session = TerminalSession("", "", emptyArray(), emptyArray(), 100, TerminalCallbacks {}, backend)
                activity.setContent {
                    DroidTheme { TerminalHapticFeedbackProvider {
                        TerminalToolbarLayout(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.statusBars)) {
                            AndroidView(factory = { context ->
                                TerminalView(context, null).apply {
                                    terminal = this
                                    setTerminalViewClient(TerminalInputCallbacks())
                                    setTextSize(16)
                                    attachSession(session)
                                    addOnLayoutChangeListener { _, _, top, _, bottom, _, _, _, _ -> heights += bottom - top }
                                }
                            }, modifier = Modifier.fillMaxSize())
                            TerminalToolbar(ToolbarConfig(tools = listOf(SESSIONS_TOOL)), mode.value,
                                { mode.value = it }, 400.dp, TerminalChromeColors(Color.Black)) { _, _ ->
                                Column(Modifier.fillMaxSize()) {
                                    Text(actionLabel, Modifier.fillMaxWidth().height(48.dp)
                                        .clickable { toolbarClicks++ }
                                        .onGloballyPositioned { actionBounds = it.boundsInWindow() })
                                }
                            }
                        }
                    } }
                }
            }
            try {
                settle()
                scenario.onActivity {
                    defaultHeight = terminal.height
                    defaultRows = backend.rows
                    defaultColumns = backend.columns
                    heights.clear()
                    resizeCalls = 0
                    mode.value = ToolbarSheetMode.Expanded
                }
                settle()
                scenario.onActivity { assertEquals(ToolbarSheetMode.Expanded, mode.value) }
                fun assertDefaultGeometry(phase: String) = scenario.onActivity {
                    assertEquals("Expansion keeps the terminal View height", defaultHeight, terminal.height)
                    assertTrue("$phase frames must not resize the terminal: $heights", heights.all { it == defaultHeight })
                    assertEquals("Expansion must not resize the PTY", 0, resizeCalls)
                    assertEquals(defaultRows, backend.rows)
                    assertEquals(defaultColumns, backend.columns)
                }
                assertDefaultGeometry("Expand")
                lateinit var touchBounds: Rect
                scenario.onActivity {
                    touchBounds = actionBounds
                    assertTrue("The overlay action has a touch target", touchBounds.height > 0f)
                    val location = IntArray(2).also(terminal::getLocationOnScreen)
                    assertTrue("The action is above the terminal's bottom, inside the overlay", touchBounds.bottom < location[1] + terminal.height)
                }
                val start = SystemClock.uptimeMillis()
                for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                    val event = MotionEvent.obtain(start, SystemClock.uptimeMillis(), action,
                        touchBounds.center.x, touchBounds.center.y, 0)
                    event.source = InputDevice.SOURCE_TOUCHSCREEN
                    try { assertTrue(instrumentation.uiAutomation.injectInputEvent(event, true)) } finally { event.recycle() }
                }
                instrumentation.waitForIdleSync()
                scenario.onActivity { assertEquals("The expanded overlay receives touch input", 1, toolbarClicks); mode.value = ToolbarSheetMode.Default }
                settle()
                assertDefaultGeometry("Restore Default")
                scenario.onActivity { mode.value = ToolbarSheetMode.Hidden }
                settle()
                scenario.onActivity {
                    assertTrue("Hiding still gives the terminal the default toolbar space", terminal.height > defaultHeight)
                    assertTrue("Hidden/default transitions still update the PTY", resizeCalls > 0)
                    mode.value = ToolbarSheetMode.Default
                }
                settle()
                scenario.onActivity { assertEquals(defaultHeight, terminal.height) }
            } finally { scenario.onActivity { backend.close() } }
        }
    }
}
