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
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlin.math.hypot

/** Color drawn behind toolbar tools; null uses the bottom sheet's surface. */
internal val LocalToolbarSurface = staticCompositionLocalOf<Color?> { null }

internal enum class TwoFingerSwipe { Up, Down }

/**
 * Recognizes two fingers moving together vertically, and claims such a gesture early: as soon as
 * both fingers travel [claimSlop] the same vertical way with the shared movement larger
 * than the change of their span, [claimed] turns true so the caller can take the gesture from the
 * terminal before its pinch detector starts zooming (it waits for a larger span change). A swipe
 * is reported once the fingers travel [distance]. A span change that leads (a pinch), a horizontal
 * movement, a third finger or a lifted finger before the claim ends the gesture without a result;
 * after the claim only the swipe itself can be reported. At most one result is reported until
 * every finger lifts. Positions are keyed by pointer ID.
 */
internal class TwoFingerSwipeTracker(private val distance: Float, private val claimSlop: Float) {
    private var origin: Map<Long, Offset>? = null
    private var decided = false
    /** The gesture is a vertical two-finger translation and belongs to the session controls. */
    var claimed = false
        private set

    fun reset() {
        origin = null
        decided = false
        claimed = false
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
        val spanChange = abs(span(pointers) - span(start))
        val moves = ids.map { pointers.getValue(it) - start.getValue(it) }
        val shared = abs(moves[0].y + moves[1].y) / 2f
        val sameDirection = (moves[0].y > 0) == (moves[1].y > 0)
        if (!claimed) {
            // A leading span change is a pinch, and sideways travel has no session meaning.
            if (spanChange > claimSlop && spanChange >= shared) { decided = true; return null }
            if (moves.any { abs(it.x) > claimSlop && abs(it.x) > abs(it.y) }) { decided = true; return null }
            if (sameDirection && moves.all { abs(it.y) >= claimSlop && abs(it.y) > abs(it.x) } &&
                shared > spanChange) claimed = true
        }
        if (!claimed || !sameDirection || moves.any { abs(it.y) < distance }) return null
        decided = true
        return if (moves[0].y > 0) TwoFingerSwipe.Down else TwoFingerSwipe.Up
    }
}

/**
 * Observes two-finger vertical swipes over this element before its children. As soon as the
 * tracker claims a gesture, the rest of it is consumed, so the terminal View below receives a
 * cancel before it scrolls, selects or zooms. Other gestures, including pinch, pass through.
 */
internal fun Modifier.twoFingerVerticalSwipe(enabled: Boolean, onSwipe: (TwoFingerSwipe) -> Unit): Modifier =
    this.then(Modifier.pointerInput(enabled) {
        if (!enabled) return@pointerInput
        val tracker = TwoFingerSwipeTracker(48.dp.toPx(), viewConfiguration.touchSlop)
        awaitPointerEventScope {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                val pressed = event.changes.filter { it.pressed }.associate { it.id.value to it.position }
                val swipe = tracker.update(pressed)
                // Keep consuming after the claim until every finger lifts, then start over.
                if (tracker.claimed) event.changes.forEach { it.consume() }
                swipe?.let(onSwipe)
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
            // The app theme background (the tab screen follows the theme), so cards on the lighter sheet
            // surface stand out as in a browser.
            Surface(Modifier.fillMaxSize(), color = colors.background, contentColor = colors.foreground) {
                // Each page applies the insets itself, so the new-session page can run edge to edge.
                Box(Modifier.fillMaxSize()) {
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
