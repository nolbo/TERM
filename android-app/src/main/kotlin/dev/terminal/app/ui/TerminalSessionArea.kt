@file:OptIn(androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)

package dev.terminal.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlin.math.hypot

/** Color drawn behind toolbar tools; null uses the bottom sheet's surface. */
internal val LocalToolbarSurface = staticCompositionLocalOf<Color?> { null }

internal enum class TwoFingerSwipe { Up, Down }

/**
 * Recognizes two fingers moving together vertically. A pinch (changing span), a horizontal
 * movement, a third finger or a lifted finger ends the gesture without a result. At most one
 * result is reported until every finger lifts. Positions are keyed by pointer ID.
 */
internal class TwoFingerSwipeTracker(private val distance: Float, private val spanSlop: Float) {
    private var origin: Map<Long, Offset>? = null
    private var decided = false

    fun reset() {
        origin = null
        decided = false
    }

    fun update(pointers: Map<Long, Offset>): TwoFingerSwipe? {
        if (pointers.isEmpty()) { reset(); return null }
        if (decided) return null
        if (pointers.size != 2) {
            // One finger may still be waiting for the second; anything else ends this gesture.
            if (pointers.size > 2 || origin != null) decided = true
            return null
        }
        val start = origin ?: run { origin = pointers; return null }
        if (start.keys != pointers.keys) { decided = true; return null }
        val ids = start.keys.toList()
        fun span(points: Map<Long, Offset>): Float {
            val a = points.getValue(ids[0]); val b = points.getValue(ids[1])
            return hypot(a.x - b.x, a.y - b.y)
        }
        if (abs(span(pointers) - span(start)) > spanSlop) { decided = true; return null }
        val moves = ids.map { pointers.getValue(it) - start.getValue(it) }
        if (moves.any { abs(it.x) > distance }) { decided = true; return null }
        val vertical = moves.all { abs(it.y) >= distance && abs(it.y) > abs(it.x) }
        if (!vertical || (moves[0].y > 0) != (moves[1].y > 0)) return null
        decided = true
        return if (moves[0].y > 0) TwoFingerSwipe.Down else TwoFingerSwipe.Up
    }
}

/**
 * Observes two-finger vertical swipes over this element before its children. Once recognized,
 * the remaining gesture is consumed, so the terminal View below receives a cancel and never
 * scrolls, selects or zooms with it. Other gestures, including pinch, pass through unchanged.
 */
internal fun Modifier.twoFingerVerticalSwipe(enabled: Boolean, onSwipe: (TwoFingerSwipe) -> Unit): Modifier =
    this.then(Modifier.pointerInput(enabled) {
        if (!enabled) return@pointerInput
        val tracker = TwoFingerSwipeTracker(48.dp.toPx(), 32.dp.toPx())
        awaitPointerEventScope {
            var captured = false
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                if (captured) event.changes.forEach { if (it.positionChanged()) it.consume() }
                val pressed = event.changes.filter { it.pressed }.associate { it.id.value to it.position }
                tracker.update(pressed)?.let { swipe ->
                    captured = true
                    event.changes.forEach { it.consume() }
                    onSwipe(swipe)
                }
                if (pressed.isEmpty()) captured = false
            }
        }
    })

/** Space the floating session controls take below the status bar: one tab row with 8dp padding. */
@Composable
internal fun sessionBarHeight(): Dp = sessionTabHeight() + 16.dp

/**
 * The top session controls. The container has no surface: each control floats on its own (see
 * [FloatingSessionBar]) edge to edge below the status bar. [visible] slides it in and out; a
 * session notice floats under it while the bottom toolbar is not shown. No runtime ownership.
 */
@Composable
internal fun TerminalSessionBar(
    visible: Boolean,
    colors: TerminalChromeColors,
    modifier: Modifier = Modifier,
    taskCompletion: ToolbarTaskCompletion? = null,
    onTaskCompletionClick: (ToolbarTaskCompletion) -> Unit = {},
    content: @Composable () -> Unit,
) {
    val spatial = MaterialTheme.motionScheme.defaultSpatialSpec<androidx.compose.ui.unit.IntOffset>()
    val effects = MaterialTheme.motionScheme.defaultEffectsSpec<Float>()
    MaterialTheme(colorScheme = colors.colorScheme ?: MaterialTheme.colorScheme) {
        Column(modifier.fillMaxWidth()
            .windowInsetsPadding(WindowInsets.statusBars.union(WindowInsets.displayCutout).only(WindowInsetsSides.Top))
            .windowInsetsPadding(WindowInsets.displayCutout.union(WindowInsets.navigationBars).only(WindowInsetsSides.Horizontal))) {
            AnimatedVisibility(visible, enter = fadeIn(effects) + slideInVertically(spatial) { -it },
                exit = fadeOut(effects) + slideOutVertically(spatial) { -it }) { content() }
            if (taskCompletion != null) Surface(Modifier.padding(horizontal = 8.dp).fillMaxWidth(),
                shape = RoundedCornerShape(24.dp), color = colors.sheetBackground, contentColor = colors.foreground,
                shadowElevation = 3.dp) {
                ToolbarCompletionMessage(taskCompletion, colors, onTaskCompletionClick)
            }
        }
    }
}

/**
 * Full-screen tab overview, opened from the tab switcher button like a mobile browser's tab
 * switcher. It replaces the terminal view while open (no sheet); Back closes [content]'s overlay
 * first through [onBackDismiss], then the switcher itself.
 */
@Composable
internal fun TabSwitcherScreen(
    visible: Boolean,
    colors: TerminalChromeColors,
    onClose: () -> Unit,
    onBackDismiss: (() -> Unit)?,
    content: @Composable () -> Unit,
) {
    val effects = MaterialTheme.motionScheme.defaultEffectsSpec<Float>()
    val dismiss by rememberUpdatedState(onBackDismiss)
    val close by rememberUpdatedState(onClose)
    BackHandler(enabled = visible) { dismiss?.invoke() ?: close() }
    AnimatedVisibility(visible, enter = fadeIn(effects) + scaleIn(effects, initialScale = 0.94f),
        exit = fadeOut(effects) + scaleOut(effects, targetScale = 0.94f)) {
        MaterialTheme(colorScheme = colors.colorScheme ?: MaterialTheme.colorScheme) {
            Surface(Modifier.fillMaxSize(), color = colors.sheetBackground, contentColor = colors.foreground) {
                Box(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing).padding(top = 8.dp)) {
                    CompositionLocalProvider(
                        LocalToolbarColors provides colors,
                        LocalToolbarExpansionProgress provides remember { mutableFloatStateOf(1f) },
                        LocalToolbarExpandedContentHeight provides null,
                        LocalToolbarDefaultContentHeight provides 48.dp,
                    ) { content() }
                }
            }
        }
    }
}
