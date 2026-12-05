@file:OptIn(androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)

package dev.terminal.app

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.gestures.ScrollableState
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import dev.terminal.app.ui.ProfileIcon
import dev.terminal.app.ui.SettingsItemSpacing
import dev.terminal.app.ui.runtimeTitleResource
import dev.terminal.runtime.session.SessionProfile
import kotlin.math.roundToInt

@Composable
internal fun ProfileReorderList(profiles: List<SessionProfile>, editing: Boolean,
    scroll: ScrollableState, viewport: () -> Rect?,
    onReorder: (List<String>) -> Unit, onEdit: (SessionProfile) -> Unit) {
    SettingsReorderList(profiles, editing, scroll, viewport, onReorder, onEdit,
        itemId = { it.id }, itemName = { it.name },
        leadingIcon = { ProfileIcon(it.icon, it.runtime.wireName) },
        supportingContent = { profile ->
            Text(stringResource(runtimeTitleResource(profile.runtime.wireName)) + " · " + (profile.ssh?.let { "SSH ${it.destination}" } ?: profile.shell))
        })
}

/**
 * The Edit/Done FAB shared by reorderable settings lists. While editing, system Back leaves edit
 * mode instead of the screen; it is registered after the page's own handlers so it takes priority.
 */
@Composable
internal fun SettingsEditFab(editing: Boolean, onEditingChange: (Boolean) -> Unit, enabled: Boolean = true) {
    SettingsEditBackHandler(editing) { onEditingChange(false) }
    val effects = MaterialTheme.motionScheme.fastEffectsSpec<Float>()
    val editLabel = stringResource(if (editing) R.string.toolbar_done else R.string.toolbar_edit)
    ExtendedFloatingActionButton(onClick = { if (enabled) onEditingChange(!editing) },
        modifier = Modifier.semantics { contentDescription = editLabel },
        icon = {
            AnimatedContent(editing, transitionSpec = { fadeIn(effects) togetherWith fadeOut(effects) },
                label = "settingsEditIcon") { edit -> Icon(painterResource(settingsEditIcon(edit)), null) }
        }, text = { Text(editLabel) })
}

@Composable
internal fun SettingsEditBackHandler(editing: Boolean, onExit: () -> Unit) = BackHandler(enabled = editing, onBack = onExit)

/**
 * Edit/Done for a list inside a page whose floating slot is taken (full-save editors): placed at the
 * end of the list's section title, with the same icon and label as [SettingsEditFab].
 */
@Composable
internal fun SettingsListEditButton(editing: Boolean, onEditingChange: (Boolean) -> Unit, enabled: Boolean = true) {
    val effects = MaterialTheme.motionScheme.fastEffectsSpec<Float>()
    val label = stringResource(if (editing) R.string.toolbar_done else R.string.toolbar_edit)
    TextButton(onClick = { onEditingChange(!editing) }, enabled = enabled, shapes = ButtonDefaults.shapes(),
        modifier = Modifier.semantics { contentDescription = label }) {
        AnimatedContent(editing, transitionSpec = { fadeIn(effects) togetherWith fadeOut(effects) },
            label = "settingsListEditIcon") { edit ->
            Icon(painterResource(settingsEditIcon(edit)), null, Modifier.size(ButtonDefaults.IconSize))
        }
        Spacer(Modifier.width(ButtonDefaults.IconSpacing))
        AnimatedContent(editing, transitionSpec = { fadeIn(effects) togetherWith fadeOut(effects) },
            label = "settingsListEditLabel") { edit ->
            Text(stringResource(if (edit) R.string.toolbar_done else R.string.toolbar_edit))
        }
    }
}

internal fun settingsEditIcon(editing: Boolean) =
    if (editing) R.drawable.ic_material_symbol_check_circle_24 else R.drawable.ic_toolbar_edit

/** Content that appears or disappears with edit mode: it expands and fades instead of popping. */
@Composable
internal fun EditModeVisibility(visible: Boolean, content: @Composable () -> Unit) {
    val spatial = MaterialTheme.motionScheme.defaultSpatialSpec<IntSize>()
    val effects = MaterialTheme.motionScheme.fastEffectsSpec<Float>()
    AnimatedVisibility(visible, enter = expandVertically(spatial) + fadeIn(effects),
        exit = shrinkVertically(spatial) + fadeOut(effects)) { content() }
}

/**
 * About how long the reorder list's spring-driven handle and padding changes take to settle.
 * A screen that swaps the reorder list for plain rows when edit mode ends waits this long.
 */
internal const val EDIT_MODE_EXIT_MILLIS = 450L

/** Stable composition and measured slots support multiline settings rows without losing a drag. */
@Composable
internal fun <T> SettingsReorderList(items: List<T>, editing: Boolean,
    scroll: ScrollableState, viewport: () -> Rect?, onReorder: (List<String>) -> Unit, onEdit: ((T) -> Unit)?,
    itemId: (T) -> String, itemName: (T) -> String, leadingIcon: (@Composable (T) -> Unit)?,
    supportingContent: @Composable (T) -> Unit, enabled: Boolean = true,
    trailingContent: (@Composable (T) -> Unit)? = null, hasSupportingContent: (T) -> Boolean = { true }) {
    val density = LocalDensity.current
    val spatial = MaterialTheme.motionScheme.defaultSpatialSpec<Float>()
    val effects = MaterialTheme.motionScheme.fastEffectsSpec<Float>()
    val ids = items.map(itemId)
    val currentIds by rememberUpdatedState(ids)
    val update by rememberUpdatedState(onReorder)
    val visibleBounds by rememberUpdatedState(viewport)
    val heights = remember { mutableStateMapOf<String, Float>() }
    val fallbackHeight = with(density) { 72.dp.toPx() }
    val spacing = with(density) { SettingsItemSpacing.toPx() }
    fun rowHeight(id: String) = heights[id] ?: fallbackHeight
    var dragging by remember { mutableStateOf<String?>(null) }
    var preview by remember { mutableStateOf<List<String>?>(null) }
    var pointer by remember { mutableFloatStateOf(0f) }
    var grabOffset by remember { mutableFloatStateOf(0f) }
    var gridTop by remember { mutableFloatStateOf(0f) }
    val order = preview ?: ids
    var nextTop = 0f
    val slots = order.associateWith { id -> nextTop.also { nextTop += rowHeight(id) + spacing } }
    val currentSlots by rememberUpdatedState(slots)
    val totalHeight = (nextTop - spacing).coerceAtLeast(0f)
    fun cancel() { dragging = null; preview = null }
    fun reorder() {
        val id = dragging ?: return
        val items = preview ?: return
        val remaining = items.filter { it != id }
        val target = profileDropTarget(remaining.map(::rowHeight), pointer - gridTop - grabOffset, spacing)
        if (target != items.indexOf(id)) preview = remaining.toMutableList().apply { add(target, id) }
    }
    LaunchedEffect(editing, enabled, ids) { cancel() }
    LaunchedEffect(dragging) {
        if (dragging == null) return@LaunchedEffect
        var previous = withFrameNanos { it }
        while (dragging != null) {
            val now = withFrameNanos { it }
            val seconds = ((now - previous) / 1_000_000_000f).coerceAtMost(0.05f)
            previous = now
            val bounds = visibleBounds() ?: continue
            val edge = minOf(with(density) { 48.dp.toPx() }, bounds.height / 3)
            val direction = when {
                pointer < bounds.top + edge -> -1f
                pointer > bounds.bottom - edge -> 1f
                else -> 0f
            }
            if (direction != 0f) {
                scroll.scrollBy(direction * with(density) { 360.dp.toPx() } * seconds)
                reorder()
            }
        }
    }
    Box(Modifier.fillMaxWidth().height(with(density) { totalHeight.toDp() })
        .onGloballyPositioned { gridTop = it.localToRoot(Offset.Zero).y }
        .semantics { isTraversalGroup = true }) {
        items.forEach { item -> key(itemId(item)) {
            val id = itemId(item)
            val index = order.indexOf(id)
            val lifted = dragging == id
            val position by animateFloatAsState(slots.getValue(id), spatial, label = "profileRowPosition")
            val top = if (lifted) (pointer - gridTop - grabOffset)
                .coerceIn(0f, (totalHeight - rowHeight(id)).coerceAtLeast(0f)) else position
            val handleWidth by animateDpAsState(if (editing) 48.dp else 0.dp,
                MaterialTheme.motionScheme.defaultSpatialSpec(), label = "profileHandleWidth")
            val startPadding by animateDpAsState(if (editing) 8.dp else 16.dp,
                MaterialTheme.motionScheme.defaultSpatialSpec(), label = "profileStartPadding")
            val editAlpha by animateFloatAsState(if (editing) 1f else 0f, effects, label = "profileEditFade")
            val scale by animateFloatAsState(if (lifted) 1.02f else 1f, spatial, label = "profileLiftScale")
            val elevation by animateDpAsState(if (lifted) 8.dp else 0.dp,
                MaterialTheme.motionScheme.defaultSpatialSpec(), label = "profileLiftElevation")
            val color by animateColorAsState(if (lifted) MaterialTheme.colorScheme.secondaryContainer
                else MaterialTheme.colorScheme.surfaceContainerLow, MaterialTheme.motionScheme.fastEffectsSpec(), label = "profileLiftColor")
            val topProximity = (1f - top / rowHeight(id)).coerceIn(0f, 1f)
            val bottomProximity = (1f - (totalHeight - rowHeight(id) - top) / rowHeight(id)).coerceIn(0f, 1f)
            val topRadius by animateDpAsState(4.dp + 24.dp * topProximity,
                MaterialTheme.motionScheme.defaultSpatialSpec(), label = "profileTopCorners")
            val bottomRadius by animateDpAsState(4.dp + 24.dp * bottomProximity,
                MaterialTheme.motionScheme.defaultSpatialSpec(), label = "profileBottomCorners")
            val shape = RoundedCornerShape(topStart = topRadius.coerceIn(4.dp, 28.dp), topEnd = topRadius.coerceIn(4.dp, 28.dp),
                bottomStart = bottomRadius.coerceIn(4.dp, 28.dp), bottomEnd = bottomRadius.coerceIn(4.dp, 28.dp))
            val moveLabel = stringResource(R.string.toolbar_move, itemName(item))
            val upLabel = stringResource(R.string.toolbar_move_up)
            val downLabel = stringResource(R.string.toolbar_move_down)
            val rowModifier = Modifier.fillMaxWidth().wrapContentHeight(unbounded = true)
                .offset { IntOffset(0, top.roundToInt()) }.zIndex(if (lifted) 1f else 0f)
                .onGloballyPositioned { heights[id] = it.size.height.toFloat() }
                .graphicsLayer {
                    scaleX = scale; scaleY = scale; shadowElevation = elevation.toPx()
                    this.shape = shape; clip = true
                }.semantics { traversalIndex = index.toFloat() }
            val rowShapes = ListItemDefaults.shapes(shape = shape, selectedShape = shape, pressedShape = shape,
                focusedShape = shape, hoveredShape = shape, draggedShape = shape)
            val rowColors = ListItemDefaults.colors(containerColor = color)
            val rowPadding = PaddingValues(start = startPadding, end = 16.dp)
            val leading: @Composable () -> Unit = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.width(handleWidth.coerceAtLeast(0.dp)).height(48.dp).clipToBounds()) {
                        if (editing || handleWidth > 0.5.dp) {
                            var origin by remember { mutableFloatStateOf(0f) }
                            Box(Modifier.size(48.dp).graphicsLayer { alpha = editAlpha }
                                .onGloballyPositioned { origin = it.localToRoot(Offset.Zero).y }
                                .pointerInput(id, editing, enabled) {
                                    if (!editing || !enabled) return@pointerInput
                                    detectDragGestures(onDragStart = { local ->
                                        preview = currentIds
                                        pointer = origin + local.y
                                        grabOffset = pointer - gridTop - currentSlots.getValue(id)
                                        dragging = id
                                    }, onDrag = { change, delta ->
                                        change.consume(); pointer += delta.y; reorder()
                                    }, onDragCancel = { cancel() }, onDragEnd = {
                                        val result = preview
                                        cancel()
                                        if (result != null && result != currentIds) update(result)
                                    })
                                }.semantics {
                                    contentDescription = moveLabel
                                    customActions = if (!editing || !enabled || dragging != null) emptyList() else buildList {
                                        if (index > 0) add(CustomAccessibilityAction(upLabel) {
                                            update(ids.toMutableList().apply { add(index - 1, removeAt(index)) }); true
                                        })
                                        if (index < ids.lastIndex) add(CustomAccessibilityAction(downLabel) {
                                            update(ids.toMutableList().apply { add(index + 1, removeAt(index)) }); true
                                        })
                                    }
                                }, contentAlignment = Alignment.Center) {
                                Icon(painterResource(R.drawable.ic_toolbar_drag), null, Modifier.size(20.dp))
                            }
                        }
                    }
                    leadingIcon?.invoke(item)
                }
            }
            val supporting: (@Composable () -> Unit)? = if (hasSupportingContent(item)) { { supportingContent(item) } } else null
            val trailing: @Composable () -> Unit = {
                Box(Modifier.graphicsLayer { alpha = 1f - editAlpha }) {
                    trailingContent?.invoke(item) ?: Icon(painterResource(R.drawable.ic_material_symbol_chevron_right_24), null)
                }
            }
            // Items without a detail screen (for example fonts) are not announced as clickable.
            if (onEdit != null) ListItem(onClick = { if (!editing) onEdit(item) }, enabled = enabled, modifier = rowModifier,
                shapes = rowShapes, colors = rowColors, contentPadding = rowPadding, verticalAlignment = Alignment.CenterVertically,
                leadingContent = leading, supportingContent = supporting, trailingContent = trailing) { Text(itemName(item)) }
            else ListItem(modifier = rowModifier, enabled = enabled,
                shapes = rowShapes, colors = rowColors, contentPadding = rowPadding, verticalAlignment = Alignment.CenterVertically,
                leadingContent = leading, supportingContent = supporting, trailingContent = trailing) { Text(itemName(item)) }
        } }
    }
}
