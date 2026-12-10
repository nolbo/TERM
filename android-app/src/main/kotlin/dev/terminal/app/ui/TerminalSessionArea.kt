@file:OptIn(androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)

package dev.terminal.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.AnchoredDraggableDefaults
import androidx.compose.foundation.gestures.AnchoredDraggableState
import androidx.compose.foundation.gestures.DraggableAnchors
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.anchoredDraggable
import androidx.compose.foundation.gestures.animateTo
import androidx.compose.foundation.gestures.snapTo
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ripple
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.dp
import dev.terminal.app.R
import dev.terminal.app.ToolbarSheetMode
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

/** Color drawn behind toolbar tools; null uses the bottom sheet's surface. */
internal val LocalToolbarSurface = staticCompositionLocalOf<Color?> { null }

/** Canvas fade below the session area so the edge blends into the terminal instead of a hard line. */
private val SessionAreaFadeHeight = 16.dp

/** Session header height in the Default state: one tab row with the header's vertical padding. */
@Composable
internal fun sessionAreaDefaultContentHeight(): Dp = maxOf(56.dp, sessionTabHeight() + 8.dp)

/** Space a pinned (or always shown) session area takes from the terminal below the status bar. */
@Composable
internal fun sessionAreaReservedHeight(): Dp = sessionAreaDefaultContentHeight() + ToolbarHandleHeight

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

/**
 * The session tool at the top of the terminal. It has no surface of its own: the terminal canvas
 * color continues edge to edge behind the status bar and the tabs, fading into the terminal.
 * [hideable] floats it over an open session (two-finger swipes show and hide it); otherwise it is
 * always shown and the caller reserves [sessionAreaReservedHeight] for it. Expanded overlays the
 * terminal with the full tab list and the new-session profile picker. No runtime ownership.
 */
@Composable
internal fun TerminalSessionArea(
    mode: ToolbarSheetMode,
    onModeChange: (ToolbarSheetMode) -> Unit,
    hideable: Boolean,
    pinned: Boolean,
    onPinnedChange: (Boolean) -> Unit,
    colors: TerminalChromeColors,
    maxHeight: Dp,
    modifier: Modifier = Modifier,
    // A tool overlay (the profile picker) that Back closes before collapsing the area.
    onBackDismiss: (() -> Unit)? = null,
    taskCompletion: ToolbarTaskCompletion? = null,
    onTaskCompletionClick: (ToolbarTaskCompletion) -> Unit = {},
    content: @Composable () -> Unit,
) {
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    val motion = MaterialTheme.motionScheme.defaultSpatialSpec<Float>()
    val defaultContent = sessionAreaDefaultContentHeight()
    val expandedContent = maxOf(maxHeight - ToolbarHandleHeight, defaultContent + ToolbarMinimumExpansion)
    val defaultPx = with(density) { defaultContent.toPx() }
    val expandedPx = with(density) { expandedContent.toPx() }
    val anchors = remember(defaultPx, expandedPx, hideable) {
        DraggableAnchors {
            if (hideable) ToolbarSheetMode.Hidden at 0f
            ToolbarSheetMode.Default at defaultPx
            ToolbarSheetMode.Expanded at expandedPx
        }
    }
    fun allowed(target: ToolbarSheetMode) =
        if (!hideable && target == ToolbarSheetMode.Hidden) ToolbarSheetMode.Default else target
    val requested = allowed(mode)
    val state = remember { AnchoredDraggableState(requested, anchors) }
    val onChange by rememberUpdatedState(onModeChange)
    SideEffect { state.updateAnchors(anchors, allowed(state.targetValue)) }
    LaunchedEffect(requested) { if (state.targetValue != requested) state.animateTo(requested, motion) }
    LaunchedEffect(state) {
        snapshotFlow { state.settledValue }.distinctUntilChanged().collect { onChange(it) }
    }
    fun offsetPx() = state.offset.takeIf { !it.isNaN() } ?: anchors.positionOf(requested)
    val expansionProgress = remember(state, defaultPx, expandedPx) { derivedStateOf {
        ((offsetPx() - defaultPx) / (expandedPx - defaultPx)).coerceIn(0f, 1f)
    } }
    // 0 when hidden, 1 from Default upward; the handle and canvas fade follow it.
    val presence = remember(state, defaultPx) { derivedStateOf { (offsetPx() / defaultPx).coerceIn(0f, 1f) } }
    val contentVisible by remember(state) { derivedStateOf { offsetPx() > 0.5f } }
    fun settle(target: ToolbarSheetMode) { scope.launch { state.animateTo(allowed(target), motion) } }
    val dismissOverlay by rememberUpdatedState(onBackDismiss)
    BackHandler(enabled = onBackDismiss != null || state.targetValue == ToolbarSheetMode.Expanded) {
        val dismiss = dismissOverlay
        if (dismiss != null) dismiss() else settle(ToolbarSheetMode.Default)
    }
    val modeLabel = stringResource(when (state.settledValue) {
        ToolbarSheetMode.Hidden -> R.string.toolbar_hidden
        ToolbarSheetMode.Default -> R.string.toolbar_default
        ToolbarSheetMode.Expanded -> R.string.toolbar_expanded
    })
    val handleLabel = stringResource(R.string.session_area_handle)
    val expandLabel = stringResource(R.string.session_area_expand)
    val defaultLabel = stringResource(R.string.toolbar_default)
    val hideLabel = stringResource(R.string.session_area_hide)
    val pinLabel = stringResource(if (pinned) R.string.session_area_unpin else R.string.session_area_pinned)
    val canvas = colors.background
    val sideInsets = WindowInsets.displayCutout.union(WindowInsets.navigationBars).only(WindowInsetsSides.Horizontal)
    MaterialTheme(colorScheme = colors.colorScheme ?: MaterialTheme.colorScheme) {
        Column(modifier.fillMaxWidth().drawBehind {
            val alpha = presence.value
            if (alpha <= 0f) return@drawBehind
            // The canvas color continues behind the area and fades out below it, outside its bounds.
            drawRect(canvas.copy(alpha = canvas.alpha * alpha))
            drawRect(Brush.verticalGradient(listOf(canvas.copy(alpha = canvas.alpha * alpha), canvas.copy(alpha = 0f)),
                startY = size.height, endY = size.height + SessionAreaFadeHeight.toPx()),
                topLeft = Offset(0f, size.height), size = Size(size.width, SessionAreaFadeHeight.toPx()))
        }.windowInsetsPadding(WindowInsets.statusBars.union(WindowInsets.displayCutout).only(WindowInsetsSides.Top))
            .windowInsetsPadding(sideInsets)) {
            // Taps on the area's own empty space must not reach the terminal floating below it.
            Column(Modifier.fillMaxWidth().pointerInput(Unit) {
                awaitPointerEventScope { while (true) awaitPointerEvent() }
            }) {
                Box(Modifier.fillMaxWidth().layout { measurable, constraints ->
                    val height = constraints.constrainHeight(offsetPx().roundToInt().coerceAtLeast(0))
                    val placeable = measurable.measure(constraints.copy(minHeight = height, maxHeight = height))
                    layout(placeable.width, placeable.height) { placeable.placeRelative(0, 0) }
                }.clipToBounds()) {
                    if (contentVisible) CompositionLocalProvider(
                        LocalToolbarColors provides colors,
                        LocalToolbarSurface provides canvas,
                        LocalToolbarExpansionProgress provides expansionProgress,
                        LocalToolbarExpandedContentHeight provides
                            if (state.targetValue == ToolbarSheetMode.Expanded) expandedContent else null,
                        LocalToolbarDefaultContentHeight provides defaultContent,
                    ) { content() }
                }
                ToolbarCompletionMessage(taskCompletion, colors, onTaskCompletionClick)
                Box(Modifier.fillMaxWidth().layout { measurable, constraints ->
                    val height = (ToolbarHandleHeight.toPx() * presence.value).roundToInt()
                    val placeable = measurable.measure(constraints.copy(minHeight = height, maxHeight = height))
                    layout(placeable.width, placeable.height) { placeable.placeRelative(0, 0) }
                }.anchoredDraggable(state, Orientation.Vertical,
                    flingBehavior = AnchoredDraggableDefaults.flingBehavior(state, animationSpec = motion))
                    .clickable(indication = ripple(enableHoverIndication = false),
                        interactionSource = remember { HandleInteractionSource() }) {
                        settle(if (state.settledValue == ToolbarSheetMode.Expanded) ToolbarSheetMode.Default
                            else ToolbarSheetMode.Expanded)
                    }.semantics {
                        contentDescription = handleLabel
                        stateDescription = modeLabel
                        customActions = listOfNotNull(
                            CustomAccessibilityAction(expandLabel) { settle(ToolbarSheetMode.Expanded); true },
                            CustomAccessibilityAction(defaultLabel) { settle(ToolbarSheetMode.Default); true },
                            if (hideable) CustomAccessibilityAction(hideLabel) { settle(ToolbarSheetMode.Hidden); true } else null,
                            CustomAccessibilityAction(pinLabel) { onPinnedChange(!pinned); true },
                        )
                    }) {
                    val handle = colors.divider
                    Canvas(Modifier.fillMaxSize()) {
                        val width = 32.dp.toPx()
                        drawRoundRect(handle.copy(alpha = presence.value), topLeft = Offset(center.x - width / 2, center.y - 2.dp.toPx()),
                            size = Size(width, 4.dp.toPx()), cornerRadius = CornerRadius(2.dp.toPx()))
                    }
                }
            }
        }
    }
}
