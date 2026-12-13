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
import androidx.compose.ui.draw.clip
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
 * Full-screen tab overview in the manner of a mobile browser's tab switcher, opened from the
 * floating tab switcher button. Tabs are horizontal pill bars in [ReorderableSessionTabs]: tapping
 * a bar opens it, its kebab button opens the tab menu, and long-press then drag reorders; holding
 * a dragged tab over another tab's center pairs them as a split (a split pair is one bar with two
 * segments and a shared menu while focused). The floating top controls hold Back, the Workspace
 * selector, deleting an empty temporary Workspace and settings; new tab and close all (or the
 * Workspace's launch configurations) float in a bottom toolbar. New session switches to the
 * profile picker page in place.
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
    canPair: (String, String) -> Boolean,
    onPair: (String, String, Boolean) -> Unit,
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
            else TabBarList(sessions, activeSessionId, active, terminatingSessionIds, colors, paneState,
                workspaceState.selected, onSelect, onTerminate, onRename, onMove, onInfo, onReorder, canSplit,
                onSplit, canPair, onPair, onUnsplit, onSplitDirection,
                Modifier.fillMaxSize().windowInsetsPadding(sideInsets),
                PaddingValues(start = 16.dp, end = 16.dp, top = header + 8.dp, bottom = footer))
            Box(Modifier.fillMaxWidth().height(header + 8.dp).background(Brush.verticalGradient(
                0f to colors.background,
                0.2f to colors.background.copy(alpha = 0.9f),
                0.6f to colors.background.copy(alpha = 0.38f),
                1f to colors.background.copy(alpha = 0f),
            )))
            NavigationBarEdgeFade(colors.background, with(density) { WindowInsets.navigationBars.getBottom(this).toDp() },
                Modifier.align(Alignment.BottomCenter))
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
        Column(Modifier.fillMaxSize().padding(padding.scrollViewport()).verticalScroll(rememberScrollState())
            .padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 16.dp + LocalSettingsToolbarInset.current),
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
                enabled = active, shapes = chromeIconButtonShapes()) {
                Icon(painterResource(R.drawable.ic_term_arrow_back),
                    stringResource(R.string.session_tab_switcher_close), tint = colors.appBarIcon)
            }
        }
        Box(Modifier.weight(1f)) {
            FloatingSessionSurface(colors, RoundedCornerShape(24.dp)) {
                AnimatedWorkspaceSelector(workspaceState, active, onSelectWorkspace, onCreateWorkspace, colors.appBarIcon)
            }
        }
        FloatingSessionSurface(colors, RoundedCornerShape(50)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (emptyTemporary != null) IconButton(onClick = {
                    haptics.performHapticFeedback(HapticFeedbackType.KeyboardTap)
                    onDeleteEmptyTemporaryWorkspace(emptyTemporary.id)
                }, enabled = active, shapes = chromeIconButtonShapes()) {
                    Icon(painterResource(R.drawable.ic_term_delete),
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
    // Like the overview's top buttons, the floating toolbar casts a shadow over the tab list.
    HorizontalFloatingToolbar(expanded = true, modifier = modifier, expandedShadowElevation = FloatingToolbarShadow) {
        FloatingToolbarAction(stringResource(R.string.new_session), R.drawable.ic_term_add,
            enabled = active, onClick = { haptics.performHapticFeedback(HapticFeedbackType.KeyboardTap); onNew() })
        FloatingToolbarSeparator()
        if (runStartups) FloatingToolbarAction(stringResource(R.string.workspace_run_default_sessions),
            R.drawable.ic_term_play_arrow, enabled = active && workspaceSessionStateKnown,
            onClick = { haptics.performHapticFeedback(HapticFeedbackType.Confirm); onRunWorkspaceStartups() })
        else FloatingToolbarAction(stringResource(R.string.workspace_close_sessions_description, workspaceFilterName(workspaceState)),
            R.drawable.ic_term_close, enabled = active && closable, destructive = true,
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

/** Bars grow with the font scale so the title and status line are never clipped. */
@Composable
private fun tabBarHeight(): Dp = maxOf(64.dp, sessionTabHeight() + 16.dp)

/**
 * The tab bars in the shared reorderable session list, which owns long-press dragging, live
 * reordering, hover-to-split pairing, closing animations and auto-scroll. Bars only handle taps
 * and their buttons; the list starts drags on the body, never on the trailing buttons.
 */
@Composable
private fun TabBarList(
    sessions: List<SessionUi>, activeSessionId: String?, active: Boolean, terminatingSessionIds: Set<String>,
    colors: TerminalChromeColors, paneState: TerminalPaneState, workspace: String,
    onSelect: (String) -> Unit, onTerminate: (SessionUi) -> Unit, onRename: (SessionUi) -> Unit,
    onMove: (SessionUi) -> Unit, onInfo: (SessionUi) -> Unit, onReorder: (List<String>) -> Unit,
    canSplit: (SessionUi) -> Boolean, onSplit: (SessionUi) -> Unit, canPair: (String, String) -> Boolean,
    onPair: (String, String, Boolean) -> Unit, onUnsplit: () -> Unit, onSplitDirection: (SplitDirection) -> Unit,
    modifier: Modifier, contentPadding: PaddingValues,
) {
    val presentation = rememberSessionTabPresentation(sessions, paneState.splitSessionIds, workspace)
    val tabExits = sessionTabExits(presentation)
    val exitingIds = presentation.exitingIds
    val height = tabBarHeight()
    CompositionLocalProvider(LocalToolbarColors provides colors) {
        ReorderableSessionTabs(presentation.displayed, activeSessionId, active, onReorder, modifier,
            scroll = rememberScrollState(), paneState = paneState, colors = colors, canPair = canPair, onPair = onPair,
            displayPair = presentation.pair, tabExits = tabExits, rowHeight = height, canStart = exitingIds.isEmpty(),
            contentPadding = contentPadding, fadeEdges = false, singleRowButtons = 2, itemShape = TabBarShape,
            splitActions = { actionModifier, enabled, _ ->
                sessions.firstOrNull { it.id == paneState.splitSessionIds.getOrNull(paneState.focus) }?.let { session ->
                    TabBarSplitMenu(session, actionModifier, enabled && session.id !in terminatingSessionIds, colors,
                        paneState, onRename, onMove, onInfo, onUnsplit, onSplitDirection)
                }
            }) { session, itemModifier, dragging, lifted, segment, inactiveGroup ->
            TabBarItem(session, focused = session.id == activeSessionId,
                inSelectedGroup = activeSessionId == session.id ||
                    (segment != null && activeSessionId in paneState.splitSessionIds && session.id in paneState.splitSessionIds),
                enabled = active && !dragging && session.id !in exitingIds,
                terminating = session.id in terminatingSessionIds, segment = segment, groupEndsBar = inactiveGroup,
                lifted = lifted, height = height, colors = colors, paneState = paneState,
                modifier = itemModifier.sessionTabExit(tabExits[session.id], session.id in exitingIds),
                onSelect = onSelect, onTerminate = onTerminate, onRename = onRename, onMove = onMove, onInfo = onInfo,
                canSplit = canSplit(session), onSplit = onSplit, onUnsplit = onUnsplit,
                onSplitDirection = onSplitDirection)
        }
    }
}

/**
 * One tab bar, or one segment of a split pair. A single bar is a full pill with a kebab menu and
 * close button; a segment keeps its close button, meets its partner with small inner corners and
 * shares the pair's menu while the pair is focused ([groupEndsBar] is false then).
 */
@Composable
private fun TabBarItem(
    session: SessionUi, focused: Boolean, inSelectedGroup: Boolean, enabled: Boolean, terminating: Boolean,
    segment: Int?, groupEndsBar: Boolean, lifted: Boolean, height: Dp, colors: TerminalChromeColors,
    paneState: TerminalPaneState, modifier: Modifier,
    onSelect: (String) -> Unit, onTerminate: (SessionUi) -> Unit, onRename: (SessionUi) -> Unit,
    onMove: (SessionUi) -> Unit, onInfo: (SessionUi) -> Unit, canSplit: Boolean, onSplit: (SessionUi) -> Unit,
    onUnsplit: () -> Unit, onSplitDirection: (SplitDirection) -> Unit,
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
    val container = when {
        inSelectedGroup -> colors.selectedTabContainer
        lifted -> colors.container
        else -> colors.sheetBackground
    }
    val foreground = when {
        focused -> colors.selectedTabContent
        inSelectedGroup -> colors.unfocusedSplitTabContent
        // Like unselected tabs in the session area: muted, yet kept readable against the canvas.
        else -> colors.unselectedTabContent
    }
    val supporting = if (inSelectedGroup) colors.selectedTabSupporting else colors.unselectedTabContent
    val pill = height / 2
    val shape = when (segment) {
        null -> TabBarShape
        0 -> RoundedCornerShape(topStart = pill, bottomStart = pill, topEnd = TabBarInnerCorner, bottomEnd = TabBarInnerCorner)
        else -> if (groupEndsBar) RoundedCornerShape(topStart = TabBarInnerCorner, bottomStart = TabBarInnerCorner,
            topEnd = pill, bottomEnd = pill) else RoundedCornerShape(TabBarInnerCorner)
    }
    val menuEnabled = enabled && !session.pendingLaunch && !terminating
    var menu by remember(session.id) { mutableStateOf(false) }
    LaunchedEffect(menuEnabled) { if (!menuEnabled) menu = false }
    val menuLabel = stringResource(R.string.workspace_session_menu, title)
    val closeLabel = stringResource(R.string.terminate_session_description, title)
    val stateLabel = statusLabel ?: sessionStateLabel(session.state)
    Surface(onClick = {
        haptics.performHapticFeedback(HapticFeedbackType.KeyboardTap)
        onSelect(session.id)
    }, enabled = enabled, modifier = modifier.height(height).semantics {
        contentDescription = listOfNotNull(title, subtitle).joinToString(", ")
        stateDescription = stateLabel
        selected = focused
    }, shape = shape, color = container, contentColor = foreground) {
        Row(Modifier.fillMaxSize().padding(start = if (segment == null) 20.dp else 16.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically) {
            ProfileIcon(session.launchSpec?.icon ?: "auto", session.runtime, contentDescription = null,
                size = 24.dp, tint = foreground)
            Spacer(Modifier.width(if (segment == null) 16.dp else 12.dp))
            Column(Modifier.weight(1f).clearAndSetSemantics { }) {
                Text(title, color = foreground, style = MaterialTheme.typography.titleSmall,
                    fontWeight = if (focused) FontWeight.SemiBold else null, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (subtitle != null) Text(subtitle, style = MaterialTheme.typography.bodySmall, maxLines = 1,
                    overflow = TextOverflow.Ellipsis, color = if (status == SessionTabStatus.Failed)
                        toolbarErrorColor(container, supporting) else supporting)
            }
            // A pair shares one menu at its end; a single bar has its own kebab.
            if (segment == null) Box {
                IconButton(onClick = {
                    haptics.performHapticFeedback(HapticFeedbackType.KeyboardTap)
                    menu = true
                }, enabled = menuEnabled, shape = CircleShape) {
                    Icon(painterResource(R.drawable.ic_term_more_vert), menuLabel, tint = foreground)
                }
                SessionWorkspaceMenu(expanded = menu && menuEnabled,
                    onRename = { menu = false; onRename(session) }, onMove = { menu = false; onMove(session) },
                    onInfo = { menu = false; onInfo(session) }, onDismiss = { menu = false },
                    splitContent = { SplitSessionMenu(session, paneState, canSplit,
                        onSplit = { menu = false; onSplit(session) }, onUnsplit = { menu = false; onUnsplit() },
                        onDirection = { menu = false; onSplitDirection(it) }) })
            }
            IconButton(onClick = {
                haptics.performHapticFeedback(HapticFeedbackType.KeyboardTap)
                onTerminate(session)
            }, enabled = enabled && !terminating, shape = CircleShape) {
                Icon(painterResource(R.drawable.ic_term_close), closeLabel, tint = foreground)
            }
        }
    }
}

/** The focused split pair's shared kebab at the end of its bar: the focused tab's menu. */
@Composable
private fun TabBarSplitMenu(
    session: SessionUi, modifier: Modifier, enabled: Boolean, colors: TerminalChromeColors,
    paneState: TerminalPaneState, onRename: (SessionUi) -> Unit, onMove: (SessionUi) -> Unit,
    onInfo: (SessionUi) -> Unit, onUnsplit: () -> Unit, onSplitDirection: (SplitDirection) -> Unit,
) {
    val haptics = LocalTerminalHaptics.current
    var menu by remember(session.id) { mutableStateOf(false) }
    LaunchedEffect(enabled) { if (!enabled) menu = false }
    val label = stringResource(R.string.workspace_session_menu,
        session.title.ifBlank { stringResource(R.string.shell_default_title) })
    BoxWithConstraints(modifier) {
        val pill = maxHeight / 2
        Box(Modifier.fillMaxSize().clip(RoundedCornerShape(topStart = TabBarInnerCorner, bottomStart = TabBarInnerCorner,
            topEnd = pill, bottomEnd = pill)).background(colors.selectedTabContainer), contentAlignment = Alignment.Center) {
            IconButton(onClick = { haptics.performHapticFeedback(HapticFeedbackType.KeyboardTap); menu = true },
                enabled = enabled, shape = CircleShape) {
                Icon(painterResource(R.drawable.ic_term_more_vert), label,
                    tint = colors.unfocusedSplitTabContent)
            }
            SessionWorkspaceMenu(expanded = menu && enabled,
                onRename = { menu = false; onRename(session) }, onMove = { menu = false; onMove(session) },
                onInfo = { menu = false; onInfo(session) }, onDismiss = { menu = false },
                splitContent = { SplitSessionMenu(session, paneState, false,
                    onSplit = {}, onUnsplit = { menu = false; onUnsplit() },
                    onDirection = { menu = false; onSplitDirection(it) }) })
        }
    }
}
