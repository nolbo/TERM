@file:OptIn(androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)

package dev.terminal.app.ui

import androidx.compose.animation.AnimatedContentTransitionScope
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitLongPressOrCancellation
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import dev.terminal.app.R
import dev.terminal.runtime.session.EnvironmentId
import dev.terminal.runtime.session.SessionProfile
import dev.terminal.runtime.workspace.WorkspaceLaunch
import dev.terminal.runtime.workspace.WorkspaceRegistry
import kotlinx.coroutines.isActive

/** Read-only snapshot of a tab's visible terminal text for its overview card. */
internal data class TabPreview(val text: String)

/** Minimum card width; phones show two columns, wider windows more. */
private val TabCardMinWidth = 152.dp
private val TabCardPreviewHeight = 176.dp
private val TabCardShape = RoundedCornerShape(20.dp)

/**
 * Full-screen tab overview in the manner of a mobile browser's tab switcher: a grid of tab cards
 * with a snapshot of each terminal, opened from the floating tab switcher button. Tapping a card
 * opens it; long-press then drag reorders (a split pair moves as one full-width card), long-press
 * without moving opens the tab menu. The top bar holds Back, the Workspace selector, new session
 * and an overflow menu. New session switches to the profile picker page in place.
 */
@Composable
internal fun TabOverview(
    sessions: List<SessionUi>,
    activeSessionId: String?,
    active: Boolean,
    terminatingSessionIds: Set<String>,
    preview: (String) -> TabPreview?,
    colors: TerminalChromeColors,
    paneState: TerminalPaneState,
    workspaceState: WorkspaceRegistry.State,
    workspaceSessionStateKnown: Boolean,
    profilePickerVisible: Boolean,
    profiles: List<SessionProfile>,
    profileEnvironments: Map<EnvironmentId, dev.terminal.runtime.session.Environment>,
    profileInstallationStatuses: Map<EnvironmentId, ProfileInstallationStatus>,
    onSelect: (String) -> Unit,
    onTerminate: (SessionUi) -> Unit,
    onRename: (SessionUi) -> Unit,
    onMove: (SessionUi) -> Unit,
    onInfo: (SessionUi) -> Unit,
    onReorder: (List<String>) -> Unit,
    canSplit: (SessionUi) -> Boolean,
    onSplit: (SessionUi) -> Unit,
    onUnsplit: () -> Unit,
    onSplitDirection: (SplitDirection) -> Unit,
    onSelectWorkspace: (String) -> Unit,
    onCreateWorkspace: (String) -> Unit,
    onCloseWorkspaceSessions: () -> Unit,
    onDeleteEmptyTemporaryWorkspace: (String) -> Unit,
    onRunWorkspaceStartups: () -> Unit,
    onNew: () -> Unit,
    onSettings: () -> Unit,
    onClose: () -> Unit,
    onSelectProfile: (SessionProfile) -> Unit,
    onAddProfile: () -> Unit,
    onLaunchWorkspace: (WorkspaceLaunch) -> Unit,
    onDismissProfilePicker: () -> Unit,
) {
    val spatial = MaterialTheme.motionScheme.defaultSpatialSpec<IntOffset>()
    val effects = MaterialTheme.motionScheme.defaultEffectsSpec<Float>()
    val profileScroll = rememberLazyListState()
    AnimatedContent(profilePickerVisible, Modifier.fillMaxSize(), label = "tabOverviewPage",
        transitionSpec = {
            val direction = if (targetState) AnimatedContentTransitionScope.SlideDirection.Start
                else AnimatedContentTransitionScope.SlideDirection.End
            ((slideIntoContainer(direction, spatial) + fadeIn(effects)) togetherWith
                (slideOutOfContainer(direction, spatial) + fadeOut(effects))).using(null)
        }) { picking ->
        if (picking) SessionProfilePicker(Modifier.fillMaxSize(), active, colors, profileScroll, workspaceState,
            profiles, profileEnvironments, profileInstallationStatuses, onSelectProfile, onAddProfile,
            onLaunchWorkspace, onDismissProfilePicker)
        else Column(Modifier.fillMaxSize()) {
            TabOverviewTopBar(sessions, active, colors, workspaceState, workspaceSessionStateKnown,
                terminatingSessionIds, onSelectWorkspace, onCreateWorkspace, onCloseWorkspaceSessions,
                onDeleteEmptyTemporaryWorkspace, onRunWorkspaceStartups, onNew, onSettings, onClose)
            if (sessions.isEmpty()) TabOverviewEmpty(colors, active, onNew, Modifier.weight(1f).fillMaxWidth())
            else TabGrid(sessions, activeSessionId, active, terminatingSessionIds, preview, colors, paneState,
                onSelect, onTerminate, onRename, onMove, onInfo, onReorder, canSplit, onSplit, onUnsplit,
                onSplitDirection, Modifier.weight(1f).fillMaxWidth())
        }
    }
}

@Composable
private fun TabOverviewTopBar(
    sessions: List<SessionUi>, active: Boolean, colors: TerminalChromeColors,
    workspaceState: WorkspaceRegistry.State, workspaceSessionStateKnown: Boolean, terminatingSessionIds: Set<String>,
    onSelectWorkspace: (String) -> Unit, onCreateWorkspace: (String) -> Unit, onCloseWorkspaceSessions: () -> Unit,
    onDeleteEmptyTemporaryWorkspace: (String) -> Unit, onRunWorkspaceStartups: () -> Unit,
    onNew: () -> Unit, onSettings: () -> Unit, onClose: () -> Unit,
) {
    val haptics = LocalTerminalHaptics.current
    val selected = workspaceState.workspaces.firstOrNull { it.id == workspaceState.selected }
    val emptyTemporary = selected?.takeIf { it.temporary && workspaceSessionStateKnown && sessions.isEmpty() &&
        it.id !in workspaceState.memberships.values }
    val runStartups = selected != null && !selected.temporary && sessions.isEmpty() &&
        workspaceState.startupLaunches().isNotEmpty()
    val closable = sessions.any { it.id !in terminatingSessionIds && (!it.pendingLaunch || it.launchError != null) }
    var menu by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().heightIn(min = 64.dp).padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = { haptics.performHapticFeedback(HapticFeedbackType.KeyboardTap); onClose() },
            enabled = active, shapes = IconButtonDefaults.shapes()) {
            Icon(painterResource(R.drawable.ic_material_symbol_arrow_back_24),
                stringResource(R.string.session_tab_switcher_close), tint = colors.appBarIcon)
        }
        Box(Modifier.weight(1f)) {
            Box(Modifier.width(IntrinsicSize.Max)) {
                WorkspaceSelector(workspaceState, active, onSelectWorkspace, onCreateWorkspace, colors.appBarIcon,
                    showName = true)
            }
        }
        IconButton(onClick = { haptics.performHapticFeedback(HapticFeedbackType.KeyboardTap); onNew() },
            enabled = active, shapes = IconButtonDefaults.shapes()) {
            Icon(painterResource(R.drawable.ic_material_symbol_add_24), stringResource(R.string.new_session),
                tint = colors.appBarIcon)
        }
        Box {
            IconButton(onClick = { haptics.performHapticFeedback(HapticFeedbackType.KeyboardTap); menu = true },
                enabled = active, shapes = IconButtonDefaults.shapes()) {
                Icon(painterResource(R.drawable.ic_material_symbol_more_vert_24),
                    stringResource(R.string.tab_overview_more), tint = colors.appBarIcon)
            }
            val items = buildList<Triple<Int, String, () -> Unit>> {
                if (runStartups) add(Triple(R.drawable.ic_material_symbol_play_arrow_24,
                    stringResource(R.string.workspace_run_default_sessions), onRunWorkspaceStartups))
                if (emptyTemporary != null) add(Triple(R.drawable.ic_material_symbol_delete_24,
                    stringResource(R.string.workspace_delete_temporary_description, emptyTemporary.name)) {
                    onDeleteEmptyTemporaryWorkspace(emptyTemporary.id) })
                if (sessions.isNotEmpty() && closable) add(Triple(R.drawable.ic_material_symbol_close_24,
                    stringResource(R.string.workspace_close_sessions_description, workspaceFilterName(workspaceState)),
                    onCloseWorkspaceSessions))
                add(Triple(R.drawable.ic_material_symbol_settings_24, stringResource(R.string.settings), onSettings))
            }
            DropdownMenuPopup(menu && active, { menu = false }) {
                DropdownMenuGroup(shapes = MenuDefaults.groupShape(0, 1), modifier = Modifier.width(IntrinsicSize.Max)) {
                    items.forEachIndexed { index, (icon, label, action) ->
                        DropdownMenuItem(shape = when {
                            items.size == 1 -> MenuDefaults.standaloneItemShape
                            index == 0 -> MenuDefaults.leadingItemShape
                            index == items.lastIndex -> MenuDefaults.trailingItemShape
                            else -> MenuDefaults.middleItemShape
                        }, text = { Text(label) },
                            leadingIcon = { Icon(painterResource(icon), null, Modifier.size(MenuDefaults.LeadingIconSize)) },
                            onClick = { menu = false; action() })
                    }
                }
            }
        }
    }
}

@Composable
private fun TabOverviewEmpty(colors: TerminalChromeColors, active: Boolean, onNew: () -> Unit, modifier: Modifier) {
    Column(modifier.padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center) {
        Text(stringResource(R.string.tab_overview_empty), style = MaterialTheme.typography.titleMedium,
            color = colors.foreground)
        Spacer(Modifier.height(16.dp))
        FilledTonalButton(onClick = onNew, enabled = active, shapes = ButtonDefaults.shapes()) {
            Icon(painterResource(R.drawable.ic_material_symbol_add_24), null)
            Spacer(Modifier.width(8.dp))
            Text(stringResource(R.string.new_session))
        }
    }
}

/** Drag state of the grid: card units keep fixed keys while the preview order changes. */
private class TabGridDrag {
    var key by mutableStateOf<String?>(null)
    var origin by mutableStateOf(Rect.Zero)
    var delta by mutableStateOf(Offset.Zero)
    var order by mutableStateOf<List<List<String>>?>(null)
    val bounds = mutableStateMapOf<String, Rect>()
    val pointer get() = origin.center + delta
}

@Composable
private fun TabGrid(
    sessions: List<SessionUi>, activeSessionId: String?, active: Boolean, terminatingSessionIds: Set<String>,
    preview: (String) -> TabPreview?, colors: TerminalChromeColors, paneState: TerminalPaneState,
    onSelect: (String) -> Unit, onTerminate: (SessionUi) -> Unit, onRename: (SessionUi) -> Unit,
    onMove: (SessionUi) -> Unit, onInfo: (SessionUi) -> Unit, onReorder: (List<String>) -> Unit,
    canSplit: (SessionUi) -> Boolean, onSplit: (SessionUi) -> Unit, onUnsplit: () -> Unit,
    onSplitDirection: (SplitDirection) -> Unit, modifier: Modifier,
) {
    val byId = sessions.associateBy { it.id }
    val units = sessionTabRows(sessions.map { it.id }, paneState.splitSessionIds)
    val drag = remember { TabGridDrag() }
    // A runtime update during a drag keeps the preview, minus removed tabs and plus new ones.
    val shown = drag.order?.let { order -> drag.key?.let { reconcileSessionTabPreview(order, units, it) } } ?: units
    val grid = rememberLazyGridState()
    var viewport by remember { mutableStateOf(Rect.Zero) }
    val density = LocalDensity.current
    val spatial = MaterialTheme.motionScheme.defaultSpatialSpec<IntOffset>()
    val effects = MaterialTheme.motionScheme.defaultEffectsSpec<Float>()
    val currentUnits by rememberUpdatedState(shown)
    fun retarget() {
        val key = drag.key ?: return
        val current = drag.order ?: return
        val target = drag.bounds.entries.firstOrNull { (other, rect) -> other != key && rect.contains(drag.pointer) }?.key
            ?: return
        val from = current.indexOfFirst { it.first() == key }
        val to = current.indexOfFirst { it.first() == target }
        if (from < 0 || to < 0 || from == to) return
        drag.order = current.toMutableList().apply { add(to, removeAt(from)) }
    }
    fun endDrag(commit: Boolean) {
        val order = drag.order
        if (commit && order != null && order != units) onReorder(order.flatten())
        drag.key = null
        drag.order = null
        drag.delta = Offset.Zero
    }
    // Scroll while a dragged card is held near the top or bottom edge.
    LaunchedEffect(drag.key) {
        if (drag.key == null) return@LaunchedEffect
        var previous = withFrameNanos { it }
        val edge = with(density) { 72.dp.toPx() }
        val speed = with(density) { 600.dp.toPx() }
        while (isActive) {
            val frame = withFrameNanos { it }
            val seconds = ((frame - previous) / 1_000_000_000f).coerceAtMost(0.05f)
            previous = frame
            val y = drag.pointer.y
            val direction = when {
                y < viewport.top + edge -> -1f
                y > viewport.bottom - edge -> 1f
                else -> 0f
            }
            if (direction != 0f) { grid.scrollBy(direction * speed * seconds); retarget() }
        }
    }
    LazyVerticalGrid(GridCells.Adaptive(TabCardMinWidth), modifier.onGloballyPositioned { viewport = it.boundsInRoot() },
        state = grid, contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 24.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        items(shown, key = { it.first() }, span = { unit -> GridItemSpan(if (unit.size > 1) maxLineSpan else 1) }) { unit ->
            val key = unit.first()
            val dragging = drag.key == key
            val lift by animateFloatAsState(if (dragging) 1f else 0f, MaterialTheme.motionScheme.defaultSpatialSpec(),
                label = "tabCardLift")
            val members = unit.mapNotNull(byId::get)
            val selected = activeSessionId in unit
            val gestures = TabCardGestures(
                enabled = active && drag.key.let { it == null || it == key },
                onTap = { id -> onSelect(id) },
                onDragStart = {
                    drag.origin = drag.bounds[key] ?: Rect.Zero
                    drag.delta = Offset.Zero
                    drag.order = currentUnits
                    drag.key = key
                },
                onDrag = { delta -> drag.delta += delta; retarget() },
                onDragEnd = { commit -> endDrag(commit) },
            )
            Box(Modifier
                .animateItem(fadeInSpec = effects, placementSpec = if (dragging) null else spatial, fadeOutSpec = effects)
                .onGloballyPositioned { drag.bounds[key] = it.boundsInRoot() }
                .zIndex(if (dragging) 1f else 0f)
                .graphicsLayer {
                    if (dragging) {
                        val slot = drag.bounds[key] ?: drag.origin
                        translationX = drag.origin.left + drag.delta.x - slot.left
                        translationY = drag.origin.top + drag.delta.y - slot.top
                    }
                    val scale = 1f + 0.03f * lift
                    scaleX = scale; scaleY = scale
                    shadowElevation = 12.dp.toPx() * lift
                    shape = TabCardShape
                    clip = false
                }) {
                TabCard(members, activeSessionId, selected, active && drag.key == null, terminatingSessionIds, preview,
                    colors, paneState, gestures, canMoveEarlier = shown.firstOrNull()?.first() != key,
                    canMoveLater = shown.lastOrNull()?.first() != key,
                    onMoveBy = { offset ->
                        val from = shown.indexOfFirst { it.first() == key }
                        val to = (from + offset).coerceIn(0, shown.lastIndex)
                        if (from >= 0 && to != from) onReorder(shown.toMutableList().apply { add(to, removeAt(from)) }.flatten())
                    },
                    onTerminate, onRename, onMove, onInfo, canSplit, onSplit, onUnsplit, onSplitDirection)
            }
        }
    }
}

/** Tap opens a tab; long-press lifts its card, and lifting the finger without moving opens the menu. */
private class TabCardGestures(
    val enabled: Boolean,
    val onTap: (String) -> Unit,
    val onDragStart: () -> Unit,
    val onDrag: (Offset) -> Unit,
    val onDragEnd: (Boolean) -> Unit,
)

@Composable
private fun TabCard(
    members: List<SessionUi>, activeSessionId: String?, selected: Boolean, enabled: Boolean,
    terminatingSessionIds: Set<String>, preview: (String) -> TabPreview?, colors: TerminalChromeColors,
    paneState: TerminalPaneState, gestures: TabCardGestures, canMoveEarlier: Boolean, canMoveLater: Boolean,
    onMoveBy: (Int) -> Unit, onTerminate: (SessionUi) -> Unit, onRename: (SessionUi) -> Unit,
    onMove: (SessionUi) -> Unit, onInfo: (SessionUi) -> Unit, canSplit: (SessionUi) -> Boolean,
    onSplit: (SessionUi) -> Unit, onUnsplit: () -> Unit, onSplitDirection: (SplitDirection) -> Unit,
) {
    val frame = if (selected) colors.selectedTabContainer else colors.sheetBackground
    Surface(Modifier.fillMaxWidth(), shape = TabCardShape, color = frame,
        border = if (selected) BorderStroke(2.dp, colors.selectedTabContent.copy(alpha = 0.6f)) else null) {
        Row(Modifier.padding(4.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            members.forEach { session ->
                TabCardPane(session, focused = session.id == activeSessionId, cardSelected = selected,
                    enabled = enabled, terminating = session.id in terminatingSessionIds, preview = preview(session.id),
                    colors = colors, paneState = paneState, gestures = gestures,
                    canMoveEarlier = canMoveEarlier, canMoveLater = canMoveLater, onMoveBy = onMoveBy,
                    onTerminate = onTerminate, onRename = onRename, onMove = onMove, onInfo = onInfo,
                    canSplit = canSplit(session), onSplit = onSplit, onUnsplit = onUnsplit,
                    onSplitDirection = onSplitDirection, modifier = Modifier.weight(1f))
            }
        }
    }
}

@Composable
private fun TabCardPane(
    session: SessionUi, focused: Boolean, cardSelected: Boolean, enabled: Boolean, terminating: Boolean,
    preview: TabPreview?, colors: TerminalChromeColors, paneState: TerminalPaneState, gestures: TabCardGestures,
    canMoveEarlier: Boolean, canMoveLater: Boolean, onMoveBy: (Int) -> Unit,
    onTerminate: (SessionUi) -> Unit, onRename: (SessionUi) -> Unit, onMove: (SessionUi) -> Unit,
    onInfo: (SessionUi) -> Unit, canSplit: Boolean, onSplit: (SessionUi) -> Unit, onUnsplit: () -> Unit,
    onSplitDirection: (SplitDirection) -> Unit, modifier: Modifier,
) {
    val haptics = LocalTerminalHaptics.current
    val title = session.title.ifBlank { stringResource(R.string.shell_default_title) }
    val status = sessionTabStatus(session.state, session.pendingLaunch, session.launchError != null, terminating)
    val statusLabel = when (status) {
        SessionTabStatus.Normal -> null
        SessionTabStatus.Preparing -> stringResource(R.string.avf_session_preparing_state)
        SessionTabStatus.Failed -> stringResource(R.string.avf_session_failed_state)
        SessionTabStatus.Exited -> stringResource(R.string.session_state_exited)
        SessionTabStatus.Terminating -> stringResource(R.string.toolbar_session_terminating)
    }
    val subtitle = statusLabel ?: session.subtitle?.ifBlank { null }?.takeIf { it != title }
    val foreground = when {
        focused -> colors.selectedTabContent
        cardSelected -> colors.unfocusedSplitTabContent
        else -> colors.foreground
    }
    val supporting = if (cardSelected) colors.selectedTabSupporting else colors.unselectedTabContent
    val menuEnabled = enabled && !session.pendingLaunch && !terminating
    var menu by remember(session.id) { mutableStateOf(false) }
    var pressed by remember { mutableStateOf(false) }
    val press by animateFloatAsState(if (pressed) 0.97f else 1f, MaterialTheme.motionScheme.fastSpatialSpec(),
        label = "tabCardPress")
    val menuLabel = stringResource(R.string.workspace_session_menu, title)
    val openLabel = stringResource(R.string.tab_overview_open)
    val closeLabel = stringResource(R.string.terminate_session_description, title)
    val earlierLabel = stringResource(R.string.toolbar_move_up)
    val laterLabel = stringResource(R.string.toolbar_move_down)
    val stateLabel = statusLabel ?: sessionStateLabel(session.state)
    val currentGestures by rememberUpdatedState(gestures)
    val currentMenuEnabled by rememberUpdatedState(menuEnabled)
    Column(modifier
        .graphicsLayer { scaleX = press; scaleY = press }
        .pointerInput(session.id) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = true)
                if (!currentGestures.enabled) return@awaitEachGesture
                pressed = true
                val long = awaitLongPressOrCancellation(down.id)
                if (long == null) {
                    pressed = false
                    val up = currentEvent.changes.firstOrNull { it.id == down.id }
                    if (up != null && !up.pressed && !up.isConsumed) {
                        up.consume()
                        haptics.performHapticFeedback(HapticFeedbackType.KeyboardTap)
                        currentGestures.onTap(session.id)
                    }
                    return@awaitEachGesture
                }
                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                // Decide before lifting: the lifted card disables its own actions until the drag ends.
                val menuAvailable = currentMenuEnabled
                currentGestures.onDragStart()
                var moved = Offset.Zero
                var dragging = false
                val ended = drag(long.id) { change ->
                    val delta = change.positionChange()
                    moved += delta
                    if (!dragging && moved.getDistance() > viewConfiguration.touchSlop) dragging = true
                    currentGestures.onDrag(delta)
                    change.consume()
                }
                pressed = false
                currentGestures.onDragEnd(ended && dragging)
                if (!dragging && ended && menuAvailable) menu = true
            }
        }
        .semantics(mergeDescendants = true) {
            contentDescription = listOfNotNull(title, subtitle).joinToString(", ")
            stateDescription = stateLabel
            selected = focused
            if (enabled) onClick(openLabel) { gestures.onTap(session.id); true }
            customActions = buildList {
                if (menuEnabled) add(CustomAccessibilityAction(menuLabel) { menu = true; true })
                if (enabled && !terminating) add(CustomAccessibilityAction(closeLabel) { onTerminate(session); true })
                if (enabled && canMoveEarlier) add(CustomAccessibilityAction(earlierLabel) { onMoveBy(-1); true })
                if (enabled && canMoveLater) add(CustomAccessibilityAction(laterLabel) { onMoveBy(1); true })
            }
        }) {
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(start = 10.dp),
            verticalAlignment = Alignment.CenterVertically) {
            ProfileIcon(session.launchSpec?.icon ?: "auto", session.runtime, contentDescription = null,
                size = 18.dp, tint = foreground)
            Spacer(Modifier.width(8.dp))
            Column(Modifier.weight(1f).clearAndSetSemantics { }) {
                Text(title, color = foreground, style = MaterialTheme.typography.labelLarge,
                    fontWeight = if (focused) FontWeight.SemiBold else null, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (subtitle != null) Text(subtitle, style = MaterialTheme.typography.labelSmall, maxLines = 1,
                    overflow = TextOverflow.Ellipsis, color = if (status == SessionTabStatus.Failed)
                        toolbarErrorColor(colors.sheetBackground, supporting) else supporting)
            }
            Box(Modifier.clearAndSetSemantics { }) {
                IconButton(onClick = {
                    haptics.performHapticFeedback(HapticFeedbackType.KeyboardTap)
                    onTerminate(session)
                }, enabled = enabled && !terminating, shape = CircleShape, modifier = Modifier.size(40.dp)) {
                    Icon(painterResource(R.drawable.ic_material_symbol_close_24), closeLabel,
                        Modifier.size(18.dp), tint = foreground)
                }
            }
            SessionWorkspaceMenu(expanded = menu && menuEnabled,
                onRename = { menu = false; onRename(session) }, onMove = { menu = false; onMove(session) },
                onInfo = { menu = false; onInfo(session) }, onDismiss = { menu = false },
                splitContent = { SplitSessionMenu(session, paneState, canSplit,
                    onSplit = { menu = false; onSplit(session) }, onUnsplit = { menu = false; onUnsplit() },
                    onDirection = { menu = false; onSplitDirection(it) }) })
        }
        TabCardSnapshot(session, preview, colors, Modifier.fillMaxWidth().height(TabCardPreviewHeight))
    }
}

/** The latest lines of the terminal on its canvas color; tabs without text show their icon. */
@Composable
private fun TabCardSnapshot(session: SessionUi, preview: TabPreview?, colors: TerminalChromeColors, modifier: Modifier) {
    Box(modifier.clip(RoundedCornerShape(16.dp)).background(colors.background).clearAndSetSemantics { },
        contentAlignment = Alignment.Center) {
        val text = preview?.text?.takeIf { it.isNotBlank() }
        if (text == null) {
            ProfileIcon(session.launchSpec?.icon ?: "auto", session.runtime, contentDescription = null, size = 32.dp,
                tint = colors.unselectedTabContent.copy(alpha = 0.6f))
        } else {
            // Terminal text is laid out left to right; show the newest lines at the bottom.
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                Text(text, color = colors.foreground.copy(alpha = 0.85f), fontFamily = GoogleSansCodeFontFamily,
                    fontSize = 7.sp, lineHeight = 9.sp, softWrap = false, overflow = TextOverflow.Clip,
                    modifier = Modifier.fillMaxSize().padding(8.dp)
                        .wrapContentHeight(Alignment.Bottom, unbounded = true)
                        .wrapContentWidth(Alignment.Start, unbounded = true))
            }
        }
    }
}
