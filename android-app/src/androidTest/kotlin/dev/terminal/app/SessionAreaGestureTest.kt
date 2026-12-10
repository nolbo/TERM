package dev.terminal.app

import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.terminal.app.ui.DroidTheme
import dev.terminal.app.ui.TwoFingerSwipe
import dev.terminal.app.ui.twoFingerVerticalSwipe
import dev.terminal.emulator.TerminalSession
import dev.terminal.view.TerminalView
import java.io.ByteArrayOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** The session area's two-finger gesture runs above the real terminal View in Compose. */
@RunWith(AndroidJUnit4::class)
class SessionAreaGestureTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @Test fun twoFingerSwipesAreRecognizedAboveTheTerminalWithoutInputOrZoom() = withTerminal { view, swipes, scales, bytes ->
        gesture(view, dy = 160f)
        gesture(view, dy = -160f)
        assertEquals(listOf(TwoFingerSwipe.Down, TwoFingerSwipe.Up), swipes)
        assertTrue("A swipe must not zoom the terminal", scales.all { kotlin.math.abs(it - 1f) < 0.001f })
        assertEquals("A swipe must not reach a mouse-reporting program", 0, bytes.size())
    }

    @Test fun swipeWithDriftingFingersNeverZoomsTheTerminal() = withTerminal { view, swipes, scales, _ ->
        // Real swipes are not perfectly parallel: the fingers close in by 90dp on the way,
        // which starts the pinch detector well before the 48dp swipe distance.
        gesture(view, dy = 160f, drift = -90f)
        gesture(view, dy = -160f, drift = 90f)
        assertEquals(listOf(TwoFingerSwipe.Down, TwoFingerSwipe.Up), swipes)
        assertTrue("A swipe must not zoom the terminal, got $scales", scales.all { kotlin.math.abs(it - 1f) < 0.001f })
    }

    @Test fun pinchAndOneFingerScrollStillReachTheTerminal() = withTerminal { view, swipes, scales, _ ->
        gesture(view, dy = 0f, pinch = true)
        assertTrue("Pinch keeps zooming the terminal", scales.any { kotlin.math.abs(it - 1f) > 0.01f })
        gesture(view, dy = 160f, fingers = 1)
        gesture(view, dy = 160f, dx = 160f)
        assertEquals(emptyList<TwoFingerSwipe>(), swipes)
    }

    private fun withTerminal(block: (TerminalView, List<TwoFingerSwipe>, List<Float>, ByteArrayOutputStream) -> Unit) {
        val swipes = mutableListOf<TwoFingerSwipe>()
        val scales = mutableListOf<Float>()
        val bytes = ByteArrayOutputStream()
        lateinit var terminal: TerminalView
        lateinit var backend: RemoteTerminalBackend
        lateinit var session: TerminalSession
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                backend = RemoteTerminalBackend(write = { bytes.write(it) }, resize = { _, _ -> })
                session = TerminalSession("", "", emptyArray(), emptyArray(), 100, TerminalCallbacks {}, backend)
                activity.setContent {
                    DroidTheme {
                        Box(Modifier.fillMaxSize().twoFingerVerticalSwipe(true) { swipes += it }) {
                            AndroidView(factory = { context ->
                                TerminalView(context, null).apply {
                                    terminal = this
                                    setTerminalViewClient(TerminalInputCallbacks(onPinchScale = { scales += it; 1f }))
                                    setTextSize(16)
                                    attachSession(session)
                                }
                            }, modifier = Modifier.fillMaxSize())
                        }
                    }
                }
            }
            instrumentation.waitForIdleSync()
            SystemClock.sleep(500)
            // Mouse-reporting programs must not receive input from a recognized swipe.
            scenario.onActivity { session.emulator.append("\u001b[?1000h".toByteArray(), 8) }
            try { block(terminal, swipes, scales, bytes) } finally { scenario.onActivity { backend.close() } }
        }
    }

    /** Injects a real touch stream at screen coordinates so Compose dispatch runs end to end. */
    private fun gesture(view: TerminalView, dy: Float, dx: Float = 0f, pinch: Boolean = false, fingers: Int = 2,
                        drift: Float = 0f) {
        val location = IntArray(2)
        instrumentation.runOnMainSync { view.getLocationOnScreen(location) }
        val density = view.resources.displayMetrics.density
        val originX = location[0] + 80f * density
        val originY = location[1] + 200f * density
        val start = SystemClock.uptimeMillis()
        var tick = 0L
        fun inject(action: Int, count: Int, fraction: Float) {
            val properties = Array(count) { index -> MotionEvent.PointerProperties().apply {
                id = index; toolType = MotionEvent.TOOL_TYPE_FINGER
            } }
            val coordinates = Array(count) { index -> MotionEvent.PointerCoords().apply {
                x = originX + index * 120f * density + dx * density * fraction +
                    (if (pinch) (if (index == 0) -60f else 60f) * density * fraction else 0f) +
                    (if (index == 0) -drift / 2f else drift / 2f) * density * fraction
                y = originY + dy * density * fraction
                pressure = 1f; size = 1f
            } }
            val event = MotionEvent.obtain(start, start + tick, action, count, properties, coordinates,
                0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
            try { instrumentation.uiAutomation.injectInputEvent(event, true) } finally { event.recycle() }
            tick += 16
        }
        inject(MotionEvent.ACTION_DOWN, 1, 0f)
        if (fingers == 2) inject(MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), 2, 0f)
        for (step in 1..12) inject(MotionEvent.ACTION_MOVE, fingers, step / 12f)
        if (fingers == 2) inject(MotionEvent.ACTION_POINTER_UP or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), 2, 1f)
        inject(MotionEvent.ACTION_UP, 1, 1f)
        instrumentation.waitForIdleSync()
        SystemClock.sleep(200)
    }
}
