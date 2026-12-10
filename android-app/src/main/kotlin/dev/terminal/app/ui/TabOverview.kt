@file:OptIn(androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)

package dev.terminal.app.ui

import androidx.compose.animation.AnimatedContentTransitionScope
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Dp
import androidx.compose.foundation.background
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.zIndex
import dev.terminal.app.R
import dev.terminal.runtime.session.EnvironmentId
import dev.terminal.runtime.session.SessionProfile
import dev.terminal.runtime.workspace.WorkspaceLaunch
import dev.terminal.runtime.workspace.WorkspaceRegistry
import kotlinx.coroutines.isActive

/** Tab bars are full-width pills; a split pair's segments meet with small inner corners. */
private val TabBarShape = RoundedCornerShape(50)
private val TabBarInnerCorner = 6.dp
/** List space below the last tab so it scrolls clear of the floating toolbar (64dp + 16dp margins). */
private val TabOverviewToolbarSpace = 96.dp
/** Floating top controls: a 48dp row with 8dp above and below, under the status bar. */
private val TabOverviewHeaderHeight = 64.dp

/**
 * Full-screen tab overview in the manner of a mobile browser's tab switcher: a grid of tab cards
 * with a snapshot of each terminal, opened from the floating tab switcher button. Tapping a card
 * opens it; long-press then drag reorders (a split pair moves as one full-width card), long-press
 * without moving opens the tab menu. The top bar holds Back, the Workspace selector, deleting an
 * empty temporary Workspace and settings; new tab, the Workspace's launch configurations and close
 * all float in a bottom toolbar. New session switches to the profile picker page in place.
 */
@Composable
internal fun TabOverview(
    sessions: List<SessionUi>,
    activeSessionId: String?,
    active: Boolean,
    terminatingSessionIds: Set<String>,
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
    onLaunchWorkspace: (WorkspaceLaunch) -> Unit,
    onDismissProfilePicker: () -> Unit,
) {
    val spatial = MaterialTheme.motionScheme.defaultSpatialSpec<IntOffset>()
    val effects = MaterialTheme.motionScheme.defaultEffectsSpec<Float>()
    AnimatedContent(profilePickerVisible, Modifier.fillMaxSize(), label = "tabOverviewPage",
        transitionSpec = {
            val direction = if (targetState) AnimatedContentTransitionScope.SlideDirection.Start
                else AnimatedContentTransitionScope.SlideDirection.End
            ((slideIntoContainer(direction, spatial) + fadeIn(effects)) togetherWith
                (slideOutOfContainer(direction, spatial) + fadeOut(effects))).using(null)
        }) { picking ->
        if (picking) NewSessionPage(active, workspaceState, profiles, profileEnvironments, profileInstallationStatuses,
            onSelectProfile, onLaunchWorkspace, onDismissProfilePicker)
        else Box(Modifier.fillMaxSize()) {
            // Edge to edge: the list runs behind the status bar and the floating controls, which
            // fade it out at the top like a settings page; the bottom toolbar clears the navigation bar.
            val density = LocalDensity.current
            val topInsets = WindowInsets.statusBars.union(WindowInsets.displayCutout).only(WindowInsetsSides.Top)
            val sideInsets = WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal)
            val header = with(density) { topInsets.getTop(this).toDp() } + TabOverviewHeaderHeight
            val footer = with(density) { WindowInsets.navigationBars.getBottom(this).toDp() } + TabOverviewToolbarSpace
            if (sessions.isEmpty()) TabOverviewEmpty(colors,
                Modifier.fillMaxSize().padding(top = header, bottom = footer))
            else TabGrid(sessions, activeSessionId, active, terminatingSessionIds, colors, paneState,
                onSelect, onTerminate, onRename, onMove, onInfo, onReorder, canSplit, onSplit, onUnsplit,
                onSplitDirection, Modifier.fillMaxSize().windowInsetsPadding(sideInsets),
                contentTop = header + 8.dp, contentBottom = footer)
            Box(Modifier.fillMaxWidth().height(header + 8.dp).background(Brush.verticalGradient(
                0f to colors.background,
                0.2f to colors.background.copy(alpha = 0.9f),
                0.6f to colors.background.copy(alpha = 0.38f),
                1f to colors.background.copy(alpha = 0f),
            )))
            TabOverviewTopBar(sessions, active, colors, workspaceState, workspaceSessionStateKnown,
                onSelectWorkspace, onCreateWorkspace, onDeleteEmptyTemporaryWorkspace, onSettings, onClose,
                Modifier.align(Alignment.TopCenter).windowInsetsPadding(topInsets).windowInsetsPadding(sideInsets))
            TabOverviewToolbar(sessions, active, workspaceState, workspaceSessionStateKnown, terminatingSessionIds,
                onNew, onRunWorkspaceStartups, onCloseWorkspaceSessions,
                Modifier.align(Alignment.BottomCenter).windowInsetsPadding(WindowInsets.navigationBars)
                    .padding(bottom = 16.dp))
        }
    }
}

/**
 * New session, laid out like a settings page: the shared [SettingsPageScaffold] gives the floating
 * back button, the large collapsing title and edge-to-edge scrolling under the status bar. The
 * current Workspace's launch configurations and then the profiles are grouped settings rows.
 */
@Composable
private fun NewSessionPage(
    active: Boolean,
    workspaceState: WorkspaceRegistry.State,
    profiles: List<SessionProfile>,
    profileEnvironments: Map<EnvironmentId, dev.terminal.runtime.session.Environment>,
    profileInstallationStatuses: Map<EnvironmentId, ProfileInstallationStatus>,
    onSelectProfile: (SessionProfile) -> Unit,
    onLaunchWorkspace: (WorkspaceLaunch) -> Unit,
    onBack: () -> Unit,
) {
    val haptics = LocalTerminalHaptics.current
    val workspace = workspaceState.workspaces.firstOrNull { it.id == workspaceState.selected }
    val launches = workspace?.launches.orEmpty()
    SettingsPageScaffold(stringResource(R.string.new_session), onBack = {
        haptics.performHapticFeedback(HapticFeedbackType.KeyboardTap)
        onBack()
    }) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState())
            .padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(24.dp)) {
            if (workspace != null && launches.isNotEmpty()) Column {
                SettingsSectionTitle(stringResource(R.string.workspace_new_session_group, workspace.name))
                SettingsGroup {
                    launches.forEach { launch ->
                        val profile = profiles.firstOrNull { it.id == launch.profileId }
                        ListItem(onClick = {
                            haptics.performHapticFeedback(HapticFeedbackType.Confirm)
                            onLaunchWorkspace(launch)
                        }, enabled = active && profile != null,
                            leadingContent = {
                                if (profile != null) ProfilePickerIcon(profile, profileInstallationStatuses,
                                    tint = MaterialTheme.colorScheme.primary)
                                else Box(Modifier.size(32.dp), contentAlignment = Alignment.Center) {
                                    WorkspaceIcon(workspace.icon, tint = MaterialTheme.colorScheme.primary)
                                }
                            }, supportingContent = when {
                                profile == null -> { { Text(stringResource(R.string.workspace_profile_missing)) } }
                                launch.name.isNotBlank() -> { { Text(profile.name) } }
                                else -> null
                            }, verticalAlignment = Alignment.CenterVertically, shapes = terminalListItemShapes(),
                            colors = terminalSettingsListItemColors(), modifier = Modifier.fillMaxWidth()) {
                            Text(workspaceLaunchName(launch, profile))
                        }
                    }
                }
            }
            Column {
                SettingsSectionTitle(if (launches.isNotEmpty()) R.string.profiles else R.string.select_profile)
                SettingsGroup {
                    profiles.forEach { profile -> key(profile.id) {
                        ListItem(onClick = {
                            haptics.performHapticFeedback(HapticFeedbackType.Confirm)
                            onSelectProfile(profile)
                        }, enabled = active,
                            leadingContent = {
                                ProfilePickerIcon(profile, profileInstallationStatuses, tint = MaterialTheme.colorScheme.primary)
                            }, supportingContent = { ProfileSupportingContent(profile, profileEnvironments) },
                            verticalAlignment = Alignment.CenterVertically, shapes = terminalListItemShapes(),
                            colors = terminalSettingsListItemColors(), modifier = Modifier.fillMaxWidth()) {
                            Text(profile.name)
                        }
                    } }
                }
            }
        }
    }
}

/**
 * Floating controls over the edge-to-edge list, in the style of the terminal's floating session
 * bar: Back and the Workspace selector float on their own surfaces at the start, and deleting an
 * empty temporary Workspace with settings share one pill at the end. Gaps pass touches through.
 */
@Composable
private fun TabOverviewTopBar(
    sessions: List<SessionUi>, active: Boolean, colors: TerminalChromeColors,
    workspaceState: WorkspaceRegistry.State, workspaceSessionStateKnown: Boolean,
    onSelectWorkspace: (String) -> Unit, onCreateWorkspace: (String) -> Unit,
    onDeleteEmptyTemporaryWorkspace: (String) -> Unit, onSettings: () -> Unit, onClose: () -> Unit,
    modifier: Modifier,
) {
    val haptics = LocalTerminalHaptics.current
    val selected = workspaceState.workspaces.firstOrNull { it.id == workspaceState.selected }
    val emptyTemporary = selected?.takeIf { it.temporary && workspaceSessionStateKnown && sessions.isEmpty() &&
        it.id !in workspaceState.memberships.values }
    Row(modifier.fillMaxWidth().height(TabOverviewHeaderHeight).padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FloatingSessionSurface(colors, CircleShape) {
            IconButton(onClick = { haptics.performHapticFeedback(HapticFeedbackType.KeyboardTap); onClose() },
                enabled = active, shapes = IconButtonDefaults.shapes()) {
                Icon(painterResource(R.drawable.ic_material_symbol_arrow_back_24),
                    stringResource(R.string.session_tab_switcher_close), tint = colors.appBarIcon)
            }
        }
        Box(Modifier.weight(1f)) {
            FloatingSessionSurface(colors, RoundedCornerShape(24.dp), Modifier.width(IntrinsicSize.Max)) {
                WorkspaceSelector(workspaceState, active, onSelectWorkspace, onCreateWorkspace, colors.appBarIcon,
                    showName = true)
            }
        }
        FloatingSessionSurface(colors, RoundedCornerShape(50)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (emptyTemporary != null) IconButton(onClick = {
                    haptics.performHapticFeedback(HapticFeedbackType.KeyboardTap)
                    onDeleteEmptyTemporaryWorkspace(emptyTemporary.id)
                }, enabled = active, shapes = IconButtonDefaults.shapes()) {
                    Icon(painterResource(R.drawable.ic_material_symbol_delete_24),
                        stringResource(R.string.workspace_delete_temporary_description, emptyTemporary.name),
                        tint = colors.appBarIcon)
                }
                TerminalSettingsButton(onSettings, enabled = active, tint = colors.appBarIcon)
            }
        }
    }
}

/**
 * Tab actions float at the bottom center: new tab, a separator, then one trailing slot. In a
 * permanent Workspace with no open sessions and designated startup launch configurations, that
 * slot runs them; otherwise it closes every session of the current filter (destructive).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TabOverviewToolbar(
    sessions: List<SessionUi>, active: Boolean, workspaceState: WorkspaceRegistry.State,
    workspaceSessionStateKnown: Boolean, terminatingSessionIds: Set<String>,
    onNew: () -> Unit, onRunWorkspaceStartups: () -> Unit, onCloseWorkspaceSessions: () -> Unit,
    modifier: Modifier,
) {
    val haptics = LocalTerminalHaptics.current
    val selected = workspaceState.workspaces.firstOrNull { it.id == workspaceState.selected }
    val runStartups = selected != null && !selected.temporary && sessions.isEmpty() &&
        workspaceState.startupLaunches().isNotEmpty()
    val closable = sessions.any { it.id !in terminatingSessionIds && (!it.pendingLaunch || it.launchError != null) }
    HorizontalFloatingToolbar(expanded = true, modifier = modifier) {
        FloatingToolbarAction(stringResource(R.string.new_session), R.drawable.ic_material_symbol_add_24,
            enabled = active, onClick = { haptics.performHapticFeedback(HapticFeedbackType.KeyboardTap); onNew() })
        FloatingToolbarSeparator()
        if (runStartups) FloatingToolbarAction(stringResource(R.string.workspace_run_default_sessions),
            R.drawable.ic_material_symbol_play_arrow_24, enabled = active && workspaceSessionStateKnown,
            onClick = { haptics.performHapticFeedback(HapticFeedbackType.Confirm); onRunWorkspaceStartups() })
        else FloatingToolbarAction(stringResource(R.string.workspace_close_sessions_description, workspaceFilterName(workspaceState)),
            R.drawable.ic_material_symbol_close_24, enabled = active && closable, destructive = true,
            onClick = { haptics.performHapticFeedback(HapticFeedbackType.KeyboardTap); onCloseWorkspaceSessions() })
    }
}

@Composable
private fun TabOverviewEmpty(colors: TerminalChromeColors, modifier: Modifier) {
    Box(modifier.padding(24.dp), contentAlignment = Alignment.Center) {
        Text(stringResource(R.string.tab_overview_empty), style = MaterialTheme.typography.titleMedium,
            color = colors.unselectedTabContent)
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
    colors: TerminalChromeColors, paneState: TerminalPaneState,
    onSelect: (String) -> Unit, onTerminate: (SessionUi) -> Unit, onRename: (SessionUi) -> Unit,
    onMove: (SessionUi) -> Unit, onInfo: (SessionUi) -> Unit, onReorder: (List<String>) -> Unit,
    canSplit: (SessionUi) -> Boolean, onSplit: (SessionUi) -> Unit, onUnsplit: () -> Unit,
    onSplitDirection: (SplitDirection) -> Unit, modifier: Modifier,
    // Space covered by the floating controls at the top and the floating toolbar at the bottom.
    contentTop: Dp, contentBottom: Dp,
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
        val top = with(density) { contentTop.toPx() }
        val bottom = with(density) { contentBottom.toPx() }
        val speed = with(density) { 600.dp.toPx() }
        while (isActive) {
            val frame = withFrameNanos { it }
            val seconds = ((frame - previous) / 1_000_000_000f).coerceAtMost(0.05f)
            previous = frame
            val y = drag.pointer.y
            val direction = when {
                y < viewport.top + top + edge / 2 -> -1f
                y > viewport.bottom - bottom - edge / 2 -> 1f
                else -> 0f
            }
            if (direction != 0f) { grid.scrollBy(direction * speed * seconds); retarget() }
        }
    }
    // One column of horizontal bars; the grid keeps item placement animation and full-span pairs.
    LazyVerticalGrid(GridCells.Fixed(1), modifier.onGloballyPositioned { viewport = it.boundsInRoot() },
        state = grid, contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = contentTop, bottom = contentBottom),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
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
                    shape = TabBarShape
                    clip = false
                }) {
                TabBar(members, activeSessionId, selected, active && drag.key == null, terminatingSessionIds,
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
private fun TabBar(
    members: List<SessionUi>, activeSessionId: String?, selected: Boolean, enabled: Boolean,
    terminatingSessionIds: Set<String>, colors: TerminalChromeColors,
    paneState: TerminalPaneState, gestures: TabCardGestures, canMoveEarlier: Boolean, canMoveLater: Boolean,
    onMoveBy: (Int) -> Unit, onTerminate: (SessionUi) -> Unit, onRename: (SessionUi) -> Unit,
    onMove: (SessionUi) -> Unit, onInfo: (SessionUi) -> Unit, canSplit: (SessionUi) -> Boolean,
    onSplit: (SessionUi) -> Unit, onUnsplit: () -> Unit, onSplitDirection: (SplitDirection) -> Unit,
) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
        members.forEachIndexed { index, session ->
            val shape = when {
                members.size == 1 -> TabBarShape
                index == 0 -> RoundedCornerShape(topStart = 32.dp, bottomStart = 32.dp,
                    topEnd = TabBarInnerCorner, bottomEnd = TabBarInnerCorner)
                else -> RoundedCornerShape(topStart = TabBarInnerCorner, bottomStart = TabBarInnerCorner,
                    topEnd = 32.dp, bottomEnd = 32.dp)
            }
            TabBarSegment(session, focused = session.id == activeSessionId, barSelected = selected,
                enabled = enabled, terminating = session.id in terminatingSessionIds, shape = shape,
                colors = colors, paneState = paneState, gestures = gestures,
                canMoveEarlier = canMoveEarlier, canMoveLater = canMoveLater, onMoveBy = onMoveBy,
                onTerminate = onTerminate, onRename = onRename, onMove = onMove, onInfo = onInfo,
                canSplit = canSplit(session), onSplit = onSplit, onUnsplit = onUnsplit,
                onSplitDirection = onSplitDirection, modifier = Modifier.weight(1f))
        }
    }
}

@Composable
private fun TabBarSegment(
    session: SessionUi, focused: Boolean, barSelected: Boolean, enabled: Boolean, terminating: Boolean,
    shape: androidx.compose.ui.graphics.Shape, colors: TerminalChromeColors, paneState: TerminalPaneState,
    gestures: TabCardGestures, canMoveEarlier: Boolean, canMoveLater: Boolean, onMoveBy: (Int) -> Unit,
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
    val container = if (barSelected) colors.selectedTabContainer else colors.sheetBackground
    val foreground = when {
        focused -> colors.selectedTabContent
        barSelected -> colors.unfocusedSplitTabContent
        else -> colors.foreground
    }
    val supporting = if (barSelected) colors.selectedTabSupporting else colors.unselectedTabContent
    val menuEnabled = enabled && !session.pendingLaunch && !terminating
    var menu by remember(session.id) { mutableStateOf(false) }
    var pressed by remember { mutableStateOf(false) }
    val press by animateFloatAsState(if (pressed) 0.98f else 1f, MaterialTheme.motionScheme.fastSpatialSpec(),
        label = "tabBarPress")
    val menuLabel = stringResource(R.string.workspace_session_menu, title)
    val openLabel = stringResource(R.string.tab_overview_open)
    val closeLabel = stringResource(R.string.terminate_session_description, title)
    val earlierLabel = stringResource(R.string.toolbar_move_up)
    val laterLabel = stringResource(R.string.toolbar_move_down)
    val stateLabel = statusLabel ?: sessionStateLabel(session.state)
    val currentGestures by rememberUpdatedState(gestures)
    val currentMenuEnabled by rememberUpdatedState(menuEnabled)
    Surface(modifier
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
                // Decide before lifting: the lifted bar disables its own actions until the drag ends.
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
        }, shape = shape, color = container, contentColor = foreground) {
        Row(Modifier.fillMaxWidth().heightIn(min = 64.dp).padding(start = 20.dp, end = 8.dp),
            verticalAlignment = Alignment.CenterVertically) {
            ProfileIcon(session.launchSpec?.icon ?: "auto", session.runtime, contentDescription = null,
                size = 24.dp, tint = foreground)
            Spacer(Modifier.width(16.dp))
            Column(Modifier.weight(1f).padding(vertical = 10.dp).clearAndSetSemantics { }) {
                Text(title, color = foreground, style = MaterialTheme.typography.titleSmall,
                    fontWeight = if (focused) FontWeight.SemiBold else null, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (subtitle != null) Text(subtitle, style = MaterialTheme.typography.bodySmall, maxLines = 1,
                    overflow = TextOverflow.Ellipsis, color = if (status == SessionTabStatus.Failed)
                        toolbarErrorColor(container, supporting) else supporting)
            }
            Box(Modifier.clearAndSetSemantics { }) {
                IconButton(onClick = {
                    haptics.performHapticFeedback(HapticFeedbackType.KeyboardTap)
                    onTerminate(session)
                }, enabled = enabled && !terminating, shape = CircleShape) {
                    Icon(painterResource(R.drawable.ic_material_symbol_close_24), closeLabel, tint = foreground)
                }
            }
            SessionWorkspaceMenu(expanded = menu && menuEnabled,
                onRename = { menu = false; onRename(session) }, onMove = { menu = false; onMove(session) },
                onInfo = { menu = false; onInfo(session) }, onDismiss = { menu = false },
                splitContent = { SplitSessionMenu(session, paneState, canSplit,
                    onSplit = { menu = false; onSplit(session) }, onUnsplit = { menu = false; onUnsplit() },
                    onDirection = { menu = false; onSplitDirection(it) }) })
        }
    }
}
