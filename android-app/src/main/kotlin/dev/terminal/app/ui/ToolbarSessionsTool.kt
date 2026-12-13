@file:OptIn(androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)

package dev.terminal.app.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedContentTransitionScope
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateIntOffset
import androidx.compose.animation.core.updateTransition
import androidx.compose.animation.fadeIn
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.positionOnScreen
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.unit.lerp
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.layout.IntrinsicMeasureScope
import androidx.compose.ui.layout.IntrinsicMeasurable
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.LayoutModifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.zIndex
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.roundToInt
import dev.terminal.app.R
import dev.terminal.runtime.session.EnvironmentId
import dev.terminal.runtime.session.SessionProfile
import dev.terminal.runtime.session.SessionRuntime

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ToolbarSessionsTool(
    sessions: List<SessionUi>,
    activeSessionId: String?,
    active: Boolean,
    terminatingSessionIds: Set<String>,
    profiles: List<SessionProfile>,
    onSelectProfile: (SessionProfile) -> Unit,
    onAddProfile: () -> Unit,
    profilePickerVisible: Boolean,
    onSelect: (String) -> Unit,
    onRename: (SessionUi) -> Unit,
    onTerminate: (SessionUi) -> Unit,
    onNew: () -> Unit,
    onDismissProfilePicker: () -> Unit,
    onSettings: () -> Unit,
    colors: TerminalChromeColors = LocalToolbarColors.current,
    onReorder: (List<String>) -> Unit = {},
    expansionProgress: Float? = null,
    profileEnvironments: Map<EnvironmentId, dev.terminal.runtime.session.Environment> = emptyMap(),
    profileInstallationStatuses: Map<EnvironmentId, ProfileInstallationStatus> = emptyMap(),
    headerTabScroll: ScrollState = rememberScrollState(),
    workspaceState: dev.terminal.runtime.workspace.WorkspaceRegistry.State = dev.terminal.runtime.workspace.WorkspaceRegistry.State(),
    onSelectWorkspace: (String) -> Unit = {},
    onCreateWorkspace: (String) -> Unit = {},
    onLaunchWorkspace: (dev.terminal.runtime.workspace.WorkspaceLaunch) -> Unit = {},
    onCloseWorkspaceSessions: () -> Unit = {},
    onMove: (SessionUi) -> Unit = {},
    onDeleteEmptyTemporaryWorkspace: (String) -> Unit = {},
    workspaceSessionStateKnown: Boolean = false,
    onRunWorkspaceStartups: () -> Unit = {},
    onInfo: (SessionUi) -> Unit = {},
    paneState: TerminalPaneState = TerminalPaneState(),
    canSplit: (SessionUi) -> Boolean = { false },
    onSplit: (SessionUi) -> Unit = {},
    canPair: (String, String) -> Boolean = { _, _ -> false },
    onPair: (String, String, Boolean) -> Unit = { _, _, _ -> },
    onUnsplit: () -> Unit = {},
    onSplitDirection: (SplitDirection) -> Unit = {},
    // Shown as a leading back button when the tool is the full-screen tab switcher.
    onClose: (() -> Unit)? = null,
) {
    val haptics = LocalTerminalHaptics.current
    // The top session area shows the terminal canvas behind its tabs instead of the sheet surface.
    val surface = LocalToolbarSurface.current ?: colors.sheetBackground
    val presentation = rememberSessionTabPresentation(sessions, paneState.splitSessionIds, workspaceState.selected)
    val tabExits = sessionTabExits(presentation)
    val displayedSessions = presentation.displayed
    val exitingIds = presentation.exitingIds
    // Keep each list's position when switching between the default and expanded headers.
    val tabScroll = rememberScrollState()
    val profileScroll = rememberLazyListState()
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val sessionsActive = active && !profilePickerVisible
    // Back for the picker is owned by TerminalToolbar (onBackDismiss), so it precedes collapsing the sheet.
    val tabHeight = sessionTabHeight()
    val effects = MaterialTheme.motionScheme.defaultEffectsSpec<Float>()
    val spatial = MaterialTheme.motionScheme.defaultSpatialSpec<IntOffset>()
    val pageTransition = updateTransition(profilePickerVisible, label = "sessionsPage")
    var pageWidth by remember { mutableIntStateOf(0) }
    val sessionOffset = pageTransition.animateIntOffset(transitionSpec = { spatial }, label = "sessionPageOffset") {
        IntOffset(if (it) -pageWidth else 0, 0)
    }
    val sessionAlpha = pageTransition.animateFloat(transitionSpec = { effects }, label = "sessionPageAlpha") {
        if (it) 0f else 1f
    }
    val progressState = LocalToolbarExpansionProgress.current
    val preparedProgress by remember(progressState) { derivedStateOf { if (progressState.value == 1f) 1f else 0f } }
    val sessionPageVisible = !profilePickerVisible || pageTransition.currentState != pageTransition.targetState
    Box(Modifier.fillMaxSize().clipToBounds().onSizeChanged { pageWidth = it.width }) {
        pageTransition.AnimatedContent(modifier = Modifier.fillMaxSize().zIndex(1f),
            transitionSpec = {
                val direction = if (targetState) AnimatedContentTransitionScope.SlideDirection.Start
                    else AnimatedContentTransitionScope.SlideDirection.End
                ((slideIntoContainer(direction, spatial) + fadeIn(effects)) togetherWith
                    (slideOutOfContainer(direction, spatial) + fadeOut(effects))).using(null)
            },
        ) { pickingProfile ->
            if (pickingProfile) {
                val expandedHeight = LocalToolbarExpandedContentHeight.current
                // Reveal the final-sized list through the animated sheet instead of remeasuring it every frame.
                val viewport = if (expandedHeight != null) Modifier.fillMaxWidth()
                    .wrapContentHeight(Alignment.Top, unbounded = true).height(expandedHeight)
                    else Modifier.fillMaxSize()
                SessionProfilePicker(viewport, active && profilePickerVisible, colors, profileScroll, workspaceState,
                    profiles, profileEnvironments, profileInstallationStatuses, onSelectProfile, onAddProfile,
                    onLaunchWorkspace, onDismissProfilePicker)
            } else Spacer(Modifier.fillMaxSize())
        }
        // Keep the session page ready for Back, including its compact header after a handle drag.
        // While covered, observe only the expanded/compact boundary instead of every height frame.
        Column(Modifier.fillMaxSize().offset { sessionOffset.value }.graphicsLayer { alpha = sessionAlpha.value }) {
            val progress = (expansionProgress ?: if (sessionPageVisible) progressState.value else preparedProgress).coerceIn(0f, 1f)
            val tabsActive = sessionsActive && progress == 1f
            // IME/anchor updates can briefly lower progress before the Expanded mode is published.
            // Keep near-expanded drags eligible through that geometry change.
            val tabsDraggable = sessionsActive && (progress >= 0.95f || LocalToolbarExpandedContentHeight.current != null)
            val showWorkspaceName = progress == 1f || displayedSessions.isEmpty()
            val selectedWorkspace = workspaceState.workspaces.firstOrNull { it.id == workspaceState.selected }
            val emptyPermanentWorkspace = selectedWorkspace?.takeIf { !it.temporary && sessions.isEmpty() }
            val emptyTemporaryWorkspace = selectedWorkspace
                ?.takeIf { it.temporary && workspaceSessionStateKnown && sessions.isEmpty() &&
                    it.id !in workspaceState.memberships.values }
            // Use the sheet's spatial motion directly; a second animation would lag behind dragging.
            val defaultHeight = LocalToolbarDefaultContentHeight.current
            val headerHeight = defaultHeight + (48.dp - defaultHeight) * progress
            val headerPadding = 4.dp + 4.dp * progress
            // Isolate the header's changing tab/Workspace structure from the body slots.
            // Otherwise the gap-buffer composer can count the header twice when the picker closes.
            key(workspaceState.selected) { Row(Modifier.fillMaxWidth().height(headerHeight).padding(horizontal = headerPadding),
                verticalAlignment = Alignment.CenterVertically) {
                if (onClose != null) IconButton(onClick = {
                    haptics.performHapticFeedback(HapticFeedbackType.KeyboardTap)
                    onClose()
                }, enabled = sessionsActive, shapes = IconButtonDefaults.shapes()) {
                    Icon(painterResource(R.drawable.ic_term_arrow_back),
                        stringResource(R.string.session_tab_switcher_close), tint = colors.appBarIcon)
                }
                // Taller tabs at large font scales are clamped to the header by its constraints.
                Row(Modifier.weight(1f).height(tabHeight),
                    verticalAlignment = Alignment.CenterVertically) {
                    WorkspaceSelector(workspaceState, sessionsActive, onSelectWorkspace, onCreateWorkspace,
                        colors.appBarIcon,
                        showName = showWorkspaceName,
                        modifier = if (showWorkspaceName) Modifier.weight(1f) else Modifier)
                    if (progress < 1f && displayedSessions.isNotEmpty()) {
                        Box(Modifier.weight(1f).height(tabHeight).clipToBounds().graphicsLayer { alpha = 1f - progress }) {
                            CompactSessionTabs(displayedSessions, activeSessionId, presentation.pair,
                                headerTabScroll, colors, Modifier.fillMaxSize(), tabExits, tabHeight) { session, segment, expansion ->
                                SessionToolTab(session, session.id == activeSessionId, sessionsActive && progress == 0f && session.id !in exitingIds,
                                    terminatingSessionIds, onSelect, onRename, onMove, onTerminate, colors,
                                    itemModifier = Modifier.sessionTabExit(tabExits[session.id], session.id in exitingIds),
                                    height = tabHeight,
                                    onInfo = onInfo, horizontal = true,
                                    paneState = paneState, canSplit = canSplit(session), onSplit = onSplit,
                                    onUnsplit = onUnsplit, onSplitDirection = onSplitDirection, groupedPosition = segment,
                                    compactExpansion = expansion, inactiveSplitGroup = !paneState.split && segment != null)
                            }
                            ScrollEdgeFade(headerTabScroll.canScrollBackward,
                                Brush.horizontalGradient(if (rtl) listOf(surface.copy(alpha = 0f), surface)
                                    else listOf(surface, surface.copy(alpha = 0f))),
                                Modifier.align(Alignment.CenterStart).fillMaxHeight().width(20.dp))
                            ScrollEdgeFade(headerTabScroll.canScrollForward,
                                Brush.horizontalGradient(if (rtl) listOf(surface, surface.copy(alpha = 0f))
                                    else listOf(surface.copy(alpha = 0f), surface)),
                                Modifier.align(Alignment.CenterEnd).fillMaxHeight().width(20.dp))
                        }
                    }
                    // Offer the run action only when the workspace has default sessions to start.
                    if (emptyPermanentWorkspace != null) {
                        if (workspaceState.startupLaunches().isNotEmpty()) IconButton(onClick = {
                            haptics.performHapticFeedback(HapticFeedbackType.Confirm)
                            onRunWorkspaceStartups()
                        }, enabled = sessionsActive && workspaceSessionStateKnown,
                            shapes = IconButtonDefaults.shapes()) {
                            Icon(painterResource(R.drawable.ic_term_play_arrow),
                                stringResource(R.string.workspace_run_default_sessions), tint = colors.appBarIcon)
                        }
                    }
                    else if (progress == 1f && (sessions.isNotEmpty() || emptyTemporaryWorkspace != null)) IconButton(onClick = {
                        haptics.performHapticFeedback(HapticFeedbackType.KeyboardTap)
                        if (emptyTemporaryWorkspace != null) onDeleteEmptyTemporaryWorkspace(emptyTemporaryWorkspace.id)
                        else onCloseWorkspaceSessions()
                    }, enabled = tabsActive && (emptyTemporaryWorkspace != null || sessions.any {
                        it.id !in terminatingSessionIds && (!it.pendingLaunch || it.launchError != null)
                    }), shapes = IconButtonDefaults.shapes()) {
                        Icon(painterResource(if (emptyTemporaryWorkspace != null) R.drawable.ic_term_delete
                            else R.drawable.ic_term_close),
                            if (emptyTemporaryWorkspace != null)
                                stringResource(R.string.workspace_delete_temporary_description, emptyTemporaryWorkspace.name)
                            else stringResource(R.string.workspace_close_sessions_description, workspaceFilterName(workspaceState)),
                            tint = colors.appBarIcon)
                    }
                }
                IconButton(onClick = {
                    haptics.performHapticFeedback(HapticFeedbackType.KeyboardTap)
                    onNew()
                }, enabled = sessionsActive, shapes = IconButtonDefaults.shapes()) {
                    Icon(painterResource(R.drawable.ic_term_add), stringResource(R.string.new_session), tint = colors.appBarIcon)
                }
                TerminalSettingsButton(onSettings, enabled = sessionsActive, tint = colors.appBarIcon)
            } }
            Spacer(Modifier.height(8.dp * progress))
            if (progress > 0f) ReorderableSessionTabs(displayedSessions, activeSessionId, tabsDraggable, onReorder,
                Modifier.weight(1f).fillMaxWidth().graphicsLayer { alpha = progress }, scroll = tabScroll,
                paneState = paneState, canPair = canPair, onPair = onPair, colors = colors,
                displayPair = presentation.pair, tabExits = tabExits, rowHeight = tabHeight,
                canStart = exitingIds.isEmpty(),
                splitActions = { modifier, enabled, inactiveGroup ->
                    sessions.firstOrNull { it.id == paneState.splitSessionIds.getOrNull(paneState.focus) }?.let { session ->
                        SplitTabActions(session, modifier, enabled && tabsActive && session.id !in terminatingSessionIds,
                            colors, paneState, onRename, onMove, onInfo, onSplit, onUnsplit, onSplitDirection, inactiveGroup)
                    }
                }) { session, itemModifier, dragging, lifted, segment, inactiveGroup ->
                SessionToolTab(session, session.id == activeSessionId, tabsActive && !dragging && session.id !in exitingIds,
                    terminatingSessionIds, onSelect, onRename, onMove, onTerminate, colors,
                    itemModifier.sessionTabExit(tabExits[session.id], session.id in exitingIds), lifted, onInfo = onInfo,
                    height = tabHeight, paneState = paneState, canSplit = canSplit(session), onSplit = onSplit,
                    onUnsplit = onUnsplit, onSplitDirection = onSplitDirection,
                    groupedPosition = segment,
                    inactiveSplitGroup = inactiveGroup)
            }
        }
    }
}

/**
 * The session controls floating at the top of the terminal: the Workspace button, the horizontal
 * tabs, the tab switcher button (in place of new session) and settings each float on their own
 * surface; the row itself has no background, so the terminal shows between them.
 */
@Composable
internal fun FloatingSessionBar(
    // Any touch on a floating control (not the gaps between them), e.g. to keep the bar shown.
    onInteraction: () -> Unit = {},
    // Tabs show only their icon and buttons; double tapping the active tab toggles it.
    tabsCollapsed: Boolean = false,
    onToggleTabsCollapsed: () -> Unit = {},
    sessions: List<SessionUi>,
    activeSessionId: String?,
    active: Boolean,
    terminatingSessionIds: Set<String>,
    onSelect: (String) -> Unit,
    onRename: (SessionUi) -> Unit,
    onMove: (SessionUi) -> Unit,
    onTerminate: (SessionUi) -> Unit,
    onTabs: () -> Unit,
    onSettings: () -> Unit,
    colors: TerminalChromeColors,
    workspaceState: dev.terminal.runtime.workspace.WorkspaceRegistry.State,
    onSelectWorkspace: (String) -> Unit,
    onCreateWorkspace: (String) -> Unit,
    workspaceSessionStateKnown: Boolean,
    onRunWorkspaceStartups: () -> Unit,
    onInfo: (SessionUi) -> Unit,
    paneState: TerminalPaneState,
    canSplit: (SessionUi) -> Boolean,
    onSplit: (SessionUi) -> Unit,
    onUnsplit: () -> Unit,
    onSplitDirection: (SplitDirection) -> Unit,
    modifier: Modifier = Modifier,
    profiles: List<SessionProfile> = emptyList(),
    profileInstallationStatuses: Map<EnvironmentId, ProfileInstallationStatus> = emptyMap(),
    // Refreshes profile choices; false keeps the menu closed (for example, no runtime yet).
    onPrepareNewSessionMenu: () -> Boolean = { false },
    onSelectProfile: (SessionProfile) -> Unit = {},
    onLaunchWorkspace: (dev.terminal.runtime.workspace.WorkspaceLaunch) -> Unit = {},
) {
    // A stable observer keeps the touch watchers running across recompositions.
    val currentInteraction by rememberUpdatedState(onInteraction)
    val interaction = remember { { currentInteraction() } }
    val haptics = LocalTerminalHaptics.current
    // One spatial motion narrows tab slots, padding and titles together, in both directions.
    val collapseMotion by animateFloatAsState(if (tabsCollapsed) 1f else 0f,
        MaterialTheme.motionScheme.defaultSpatialSpec(), label = "Floating tab titles")
    // The spatial spring may overshoot; widths, padding and alpha stay within their two states.
    val collapse = collapseMotion.coerceIn(0f, 1f)
    val collapseLabel = stringResource(if (tabsCollapsed) R.string.session_tabs_expand else R.string.session_tabs_collapse)
    var newSessionMenu by remember { mutableStateOf(false) }
    // Screen y of the new-session button's bottom edge, the new-session menu's top.
    var newSessionButtonBottom by remember { mutableFloatStateOf(0f) }
    val view = LocalView.current
    // Material's menu placement fits menus within the visible display frame's height (system
    // bars excluded) minus its vertical margin, measured against the anchor's screen position.
    val visibleHeight = remember(newSessionMenu) {
        android.graphics.Rect().also(view::getWindowVisibleDisplayFrame).height()
    }
    val density = LocalDensity.current
    val presentation = rememberSessionTabPresentation(sessions, paneState.splitSessionIds, workspaceState.selected)
    val tabExits = sessionTabExits(presentation)
    val displayed = presentation.displayed
    val tabScroll = rememberScrollState()
    val tabHeight = sessionTabHeight()
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val selectedWorkspace = workspaceState.workspaces.firstOrNull { it.id == workspaceState.selected }
    val runStartups = selectedWorkspace != null && !selectedWorkspace.temporary && sessions.isEmpty() &&
        workspaceState.startupLaunches().isNotEmpty()
    CompositionLocalProvider(LocalToolbarColors provides colors, LocalToolbarSurface provides colors.sheetBackground) {
        Row(modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            // Only the Workspace-specific tabs restart per Workspace; the trailing pill persists so
            // its actions can animate as the Workspace changes.
            if (displayed.isEmpty()) {
                // Without tabs the Workspace name has room, as in the former empty header. The button
                // stays composed across Workspaces so its width can follow each name.
                Box(Modifier.weight(1f)) {
                    FloatingSessionSurface(colors, RoundedCornerShape(24.dp), Modifier.observeTouch(interaction)) {
                        AnimatedWorkspaceSelector(workspaceState, active, onSelectWorkspace, onCreateWorkspace,
                            colors.appBarIcon)
                    }
                }
            } else key(workspaceState.selected) {
                // With tabs the Workspace button is hidden and the tabs use its space; Workspaces
                // are still switched from the tab overview.
                // No box around the tabs: each tab is its own pill, and the scroll edges fade the
                // tabs themselves to transparent so the terminal behind continues through them.
                val fadeBackward by animateFloatAsState(if (tabScroll.canScrollBackward) 1f else 0f,
                    MaterialTheme.motionScheme.defaultEffectsSpec(), label = "floatingTabsStartFade")
                val fadeForward by animateFloatAsState(if (tabScroll.canScrollForward) 1f else 0f,
                    MaterialTheme.motionScheme.defaultEffectsSpec(), label = "floatingTabsEndFade")
                // The offscreen layer (for the edge fades) draws past the row's height so the tab
                // shadows are not cut; the layout height stays the tab height.
                Box(Modifier.weight(1f).height(tabHeight).requiredHeight(tabHeight + FloatingTabShadowRoom * 2)
                    .observeTouch(interaction)
                    .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
                    .drawWithContent {
                        drawContent()
                        val width = SessionTabEdgeFade.toPx().coerceAtMost(size.width / 2)
                        val left = if (rtl) fadeForward else fadeBackward
                        val right = if (rtl) fadeBackward else fadeForward
                        if (left > 0f) drawRect(Brush.horizontalGradient(
                            listOf(Color.Black.copy(alpha = 1f - left), Color.Black), startX = 0f, endX = width),
                            size = Size(width, size.height), blendMode = BlendMode.DstIn)
                        if (right > 0f) drawRect(Brush.horizontalGradient(
                            listOf(Color.Black, Color.Black.copy(alpha = 1f - right)),
                            startX = size.width - width, endX = size.width),
                            topLeft = Offset(size.width - width, 0f), size = Size(width, size.height),
                            blendMode = BlendMode.DstIn)
                    }) {
                    CompactSessionTabs(displayed, activeSessionId, presentation.pair, tabScroll, colors,
                        Modifier.fillMaxSize(), tabExits, tabHeight, floating = true,
                        shadowRoom = FloatingTabShadowRoom, collapse = collapse) { session, segment, expansion ->
                        SessionToolTab(session, session.id == activeSessionId,
                            active && session.id !in presentation.exitingIds,
                            terminatingSessionIds, onSelect, onRename, onMove, onTerminate, colors,
                            itemModifier = Modifier.sessionTabExit(tabExits[session.id], session.id in presentation.exitingIds),
                            height = tabHeight, onInfo = onInfo, horizontal = true,
                            paneState = paneState, canSplit = canSplit(session), onSplit = onSplit,
                            onUnsplit = onUnsplit, onSplitDirection = onSplitDirection, groupedPosition = segment,
                            compactExpansion = expansion, inactiveSplitGroup = !paneState.split && segment != null,
                            floating = true, titleCollapse = collapse,
                            onDoubleClick = if (session.id == activeSessionId) onToggleTabsCollapsed else null,
                            doubleClickLabel = collapseLabel)
                    }
                }
            }
            // The trailing actions share one pill. Running the Workspace's startup launches grows in
            // from the pill's start (and shrinks away) as Workspaces change; the pill follows its width.
            FloatingSessionSurface(colors, RoundedCornerShape(50), Modifier.observeTouch(interaction)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    AnimatedVisibility(runStartups,
                        enter = fadeIn(MaterialTheme.motionScheme.defaultEffectsSpec()) +
                            expandHorizontally(MaterialTheme.motionScheme.defaultSpatialSpec(), expandFrom = Alignment.Start),
                        exit = fadeOut(MaterialTheme.motionScheme.fastEffectsSpec()) +
                            shrinkHorizontally(MaterialTheme.motionScheme.defaultSpatialSpec(), shrinkTowards = Alignment.Start)) {
                        IconButton(onClick = {
                            haptics.performHapticFeedback(HapticFeedbackType.Confirm)
                            onRunWorkspaceStartups()
                        }, enabled = active && workspaceSessionStateKnown && runStartups, shapes = chromeIconButtonShapes()) {
                            Icon(painterResource(R.drawable.ic_term_play_arrow),
                                stringResource(R.string.workspace_run_default_sessions), tint = colors.appBarIcon)
                        }
                    }
                    Box(Modifier.onGloballyPositioned { newSessionButtonBottom = it.positionOnScreen().y + it.size.height }) {
                        IconButton(onClick = {
                            haptics.performHapticFeedback(HapticFeedbackType.KeyboardTap)
                            if (onPrepareNewSessionMenu()) newSessionMenu = true
                        }, enabled = active, shapes = chromeIconButtonShapes()) {
                            Icon(painterResource(R.drawable.ic_term_add),
                                stringResource(R.string.new_session), tint = colors.appBarIcon)
                        }
                        NewSessionMenu(newSessionMenu && active, { newSessionMenu = false }, selectedWorkspace,
                            profiles, profileInstallationStatuses,
                            onLaunchWorkspace = { launch ->
                                haptics.performHapticFeedback(HapticFeedbackType.Confirm)
                                onLaunchWorkspace(launch)
                            }, onSelectProfile = { profile ->
                                haptics.performHapticFeedback(HapticFeedbackType.Confirm)
                                onSelectProfile(profile)
                            },
                            // Open below the button and keep Material's bottom margin.
                            maxHeight = (with(density) { (visibleHeight - newSessionButtonBottom).toDp() } -
                                NewSessionMenuVerticalMargin - SessionMenuGap).coerceAtLeast(48.dp))
                    }
                    // Without tabs there is nothing to switch between (new sessions start from + beside it);
                    // it folds away as settings unfold in its place, and returns with the first tab.
                    AnimatedVisibility(displayed.isNotEmpty(),
                        enter = fadeIn(MaterialTheme.motionScheme.defaultEffectsSpec()) +
                            expandHorizontally(MaterialTheme.motionScheme.defaultSpatialSpec(), expandFrom = Alignment.End),
                        exit = fadeOut(MaterialTheme.motionScheme.fastEffectsSpec()) +
                            shrinkHorizontally(MaterialTheme.motionScheme.defaultSpatialSpec(), shrinkTowards = Alignment.End)) {
                        TabSwitcherButton(sessions.size, active && displayed.isNotEmpty(), colors.appBarIcon) {
                            haptics.performHapticFeedback(HapticFeedbackType.KeyboardTap)
                            onTabs()
                        }
                    }
                    // Like the Workspace button, settings leave the session area while the filter has
                    // tabs (the tab overview keeps its own settings button); the pill shrinks from its end.
                    AnimatedVisibility(displayed.isEmpty(),
                        enter = fadeIn(MaterialTheme.motionScheme.defaultEffectsSpec()) +
                            expandHorizontally(MaterialTheme.motionScheme.defaultSpatialSpec(), expandFrom = Alignment.End),
                        exit = fadeOut(MaterialTheme.motionScheme.fastEffectsSpec()) +
                            shrinkHorizontally(MaterialTheme.motionScheme.defaultSpatialSpec(), shrinkTowards = Alignment.End)) {
                        TerminalSettingsButton(onSettings, enabled = active && displayed.isEmpty(), tint = colors.appBarIcon)
                    }
                }
            }
        }
    }
}

/** Shadow of every floating session area and tab overview element over the terminal. */
internal val FloatingSessionShadow = 3.dp
/** Room above and below floating tabs so their clipped slots keep the whole shadow. */
private val FloatingTabShadowRoom = 6.dp

/**
 * The Workspace selector with its name, sized to the name: switching Workspaces resizes it with
 * the theme's spatial motion. Inside a floating surface, the surface's outline follows the width.
 */
@Composable
internal fun AnimatedWorkspaceSelector(state: dev.terminal.runtime.workspace.WorkspaceRegistry.State, enabled: Boolean,
    select: (String) -> Unit, create: (String) -> Unit, tint: Color) {
    Box(Modifier.animateContentSize(MaterialTheme.motionScheme.defaultSpatialSpec()).width(IntrinsicSize.Max)) {
        WorkspaceSelector(state, enabled, select, create, tint, showName = true)
    }
}

/** Reports each touch that starts on this element before its children handle it; consumes nothing. */
private fun Modifier.observeTouch(onTouch: () -> Unit): Modifier = pointerInput(onTouch) {
    awaitEachGesture {
        awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
        onTouch()
    }
}

/** One floating element: its own surface and shadow over the terminal, 48dp tall at minimum. */
@Composable
internal fun FloatingSessionSurface(colors: TerminalChromeColors, shape: androidx.compose.ui.graphics.Shape,
    modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Surface(modifier.heightIn(min = 48.dp), shape = shape, color = colors.sheetBackground,
        contentColor = colors.foreground, shadowElevation = FloatingSessionShadow) {
        CompositionLocalProvider(LocalFloatingChrome provides true) {
            Box(Modifier.heightIn(min = 48.dp), contentAlignment = Alignment.Center) { content() }
        }
    }
}

/** True inside a [FloatingSessionSurface]: its buttons keep the surface's round outline. */
internal val LocalFloatingChrome = androidx.compose.runtime.staticCompositionLocalOf { false }

/**
 * Icon button shapes for header chrome. On a round floating surface the pressed state stays a
 * circle, so hover and press highlights never turn into the default squarer pressed shape.
 */
@Composable
internal fun chromeIconButtonShapes(): IconButtonShapes =
    if (LocalFloatingChrome.current) IconButtonShapes(CircleShape, CircleShape) else IconButtonDefaults.shapes()

/** Button shapes for header chrome; on floating surfaces they match the 24dp surface corners in every state. */
@Composable
internal fun chromeButtonShapes(): ButtonShapes =
    if (LocalFloatingChrome.current) ButtonShapes(RoundedCornerShape(24.dp), RoundedCornerShape(24.dp))
    else ButtonDefaults.shapes()

/** Chrome-style tab switcher button: the open tab count inside a rounded square. */
@Composable
internal fun TabSwitcherButton(count: Int, enabled: Boolean, tint: Color, onClick: () -> Unit) {
    val label = androidx.compose.ui.res.pluralStringResource(R.plurals.session_tab_switcher_open, count, count)
    IconButton(onClick = onClick, enabled = enabled, shapes = chromeIconButtonShapes(),
        modifier = Modifier.semantics { contentDescription = label }) {
        val color = if (enabled) tint else tint.copy(alpha = 0.38f)
        Box(Modifier.size(22.dp).border(2.dp, color, RoundedCornerShape(6.dp)), contentAlignment = Alignment.Center) {
            Text(if (count > 99) ":D" else count.toString(), color = color, maxLines = 1,
                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold,
                    fontSize = if (count > 9) 10.sp else 12.sp, lineHeight = 12.sp),
                modifier = Modifier.clearAndSetSemantics { })
        }
    }
}

/** The new-session page: Workspace launch configurations, then profiles and profile creation. */
@Composable
internal fun SessionProfilePicker(
    modifier: Modifier,
    enabled: Boolean,
    colors: TerminalChromeColors,
    profileScroll: androidx.compose.foundation.lazy.LazyListState,
    workspaceState: dev.terminal.runtime.workspace.WorkspaceRegistry.State,
    profiles: List<SessionProfile>,
    profileEnvironments: Map<EnvironmentId, dev.terminal.runtime.session.Environment>,
    profileInstallationStatuses: Map<EnvironmentId, ProfileInstallationStatus>,
    onSelectProfile: (SessionProfile) -> Unit,
    onAddProfile: () -> Unit,
    onLaunchWorkspace: (dev.terminal.runtime.workspace.WorkspaceLaunch) -> Unit,
    onDismissProfilePicker: () -> Unit,
) {
    val haptics = LocalTerminalHaptics.current
    Column(modifier) {
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = {
                haptics.performHapticFeedback(HapticFeedbackType.KeyboardTap)
                onDismissProfilePicker()
            }, enabled = enabled, shapes = IconButtonDefaults.shapes()) {
                Icon(painterResource(R.drawable.ic_term_arrow_back),
                    stringResource(R.string.back), tint = colors.appBarIcon)
            }
            Text(stringResource(R.string.new_session), style = MaterialTheme.typography.titleMedium,
                color = colors.foreground)
        }
        ToolbarScrollEdges(profileScroll.canScrollBackward, profileScroll.canScrollForward,
            Modifier.weight(1f).fillMaxWidth()) {
            LazyColumn(Modifier.fillMaxSize(), state = profileScroll,
                contentPadding = PaddingValues(bottom = 8.dp)) {
                val workspace = workspaceState.workspaces.firstOrNull { it.id == workspaceState.selected }
                workspaceLaunchItems(workspace, profiles, profileInstallationStatuses,
                    enabled = enabled, accent = colors.accent,
                    foreground = colors.foreground, supporting = colors.unselectedTabContent,
                    onSelect = { launch ->
                        haptics.performHapticFeedback(HapticFeedbackType.Confirm)
                        onLaunchWorkspace(launch)
                    })
                item {
                    Text(stringResource(if (workspace?.launches?.isNotEmpty() == true) R.string.profiles else R.string.select_profile),
                        Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
                        style = MaterialTheme.typography.labelLarge, color = colors.foreground)
                }
                items(profiles, key = { it.id }) { profile ->
                    ListItem(onClick = {
                        haptics.performHapticFeedback(HapticFeedbackType.Confirm)
                        onSelectProfile(profile)
                    }, enabled = enabled,
                        leadingContent = {
                            ProfilePickerIcon(profile, profileInstallationStatuses, tint = colors.accent)
                        }, supportingContent = {
                            ProfileSupportingContent(profile, profileEnvironments)
                        }, verticalAlignment = Alignment.CenterVertically,
                        shapes = terminalListItemShapes(),
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent,
                            contentColor = colors.foreground, supportingContentColor = colors.unselectedTabContent,
                            leadingContentColor = colors.accent),
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text(profile.name) }
                }
                item {
                    TextButton(onClick = {
                        haptics.performHapticFeedback(HapticFeedbackType.KeyboardTap)
                        onAddProfile()
                    }, enabled = enabled, shapes = ButtonDefaults.shapes(),
                        colors = ButtonDefaults.textButtonColors(contentColor = colors.foreground),
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                        Icon(painterResource(R.drawable.ic_term_add), null)
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.create_profile))
                    }
                }
            }
        }
    }
}

/**
 * Scales a title's intrinsic width so a tab sized to its contents narrows as titles collapse; the
 * title itself still measures in the width its row gives it and fades out separately.
 */
private class TitleWidthFraction(private val fraction: () -> Float) : LayoutModifier {
    override fun MeasureScope.measure(measurable: Measurable, constraints: Constraints): MeasureResult {
        val placeable = measurable.measure(constraints)
        return layout(placeable.width, placeable.height) { placeable.placeRelative(0, 0) }
    }
    override fun IntrinsicMeasureScope.maxIntrinsicWidth(measurable: IntrinsicMeasurable, height: Int): Int =
        (measurable.maxIntrinsicWidth(height) * fraction().coerceIn(0f, 1f)).roundToInt()
    override fun IntrinsicMeasureScope.minIntrinsicWidth(measurable: IntrinsicMeasurable, height: Int): Int =
        (measurable.minIntrinsicWidth(height) * fraction().coerceIn(0f, 1f)).roundToInt()
}

private val SessionTabMinWidth = 96.dp
/** Width over which floating tabs fade into the terminal at a scrollable edge. */
private val SessionTabEdgeFade = 24.dp
/** Keep the revealed tab clear of the 20dp edge fade. */
private val SessionTabRevealMargin = 20.dp
private const val SessionTabRevealMillis = 1_000L

/** Tab height that grows with the font scale so the title and supporting line are never clipped. */
@Composable
internal fun sessionTabHeight(): Dp {
    val typography = MaterialTheme.typography
    val text = with(LocalDensity.current) {
        listOf(typography.labelMedium.lineHeight, typography.labelSmall.lineHeight)
            .fold(0.dp) { total, line -> total + if (line.isSp) line.toDp() else 16.dp }
    }
    return maxOf(48.dp, text + 12.dp)
}

@Composable
private fun CompactSessionTabs(sessions: List<SessionUi>, activeSessionId: String?, pair: List<String>,
    scroll: ScrollState, colors: TerminalChromeColors,
    modifier: Modifier, tabExits: Map<String, SessionTabExit>, tabHeight: Dp,
    // Floating pill tabs are separated by their own surfaces; no dividers between them.
    floating: Boolean = false,
    // Vertical room inside each clipped tab slot for floating tab shadows.
    shadowRoom: Dp = 0.dp,
    // 0 shows titles; 1 narrows every tab to its icon (and the active tab's close button).
    collapse: Float = 0f,
    content: @Composable (SessionUi, Int?, Float?) -> Unit) {
    val rows = sessionTabRows(sessions.map { it.id }, pair)
    val byId = sessions.associateBy { it.id }
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    // Content-space bounds of each tab slot, used to bring the active tab fully into view.
    val tabBounds = remember { mutableStateMapOf<String, IntRange>() }
    val ids = sessions.map { it.id }
    LaunchedEffect(ids) { tabBounds.keys.filter { it !in ids }.forEach { tabBounds.remove(it) } }
    val revealMargin = with(LocalDensity.current) { SessionTabRevealMargin.roundToPx() }
    val revealMotion = MaterialTheme.motionScheme.defaultSpatialSpec<Float>()
    LaunchedEffect(activeSessionId, scroll, rtl) {
        val id = activeSessionId ?: return@LaunchedEffect
        // Follow briefly while a new tab is placed and neighbours finish closing, then let the user scroll.
        withTimeoutOrNull(SessionTabRevealMillis) {
            snapshotFlow { tabBounds[id]?.let { Triple(it, scroll.maxValue, scroll.viewportSize) } }
                .filterNotNull().distinctUntilChanged().collectLatest { (bounds, maximum, viewport) ->
                    val target = sessionTabRevealOffset(bounds.first, bounds.last + 1, maximum + viewport,
                        viewport, scroll.value, maximum, rtl, revealMargin)
                    if (target != scroll.value) scroll.animateScrollTo(target, revealMotion)
                }
        }
    }
    val listGesture = remember(scroll, rtl) {
        object : NestedScrollConnection {
            private var startedForward = false
            private var startedBackward = false
            fun start() {
                startedForward = scroll.canScrollForward
                startedBackward = scroll.canScrollBackward
            }
            private fun keepInList(x: Float): Boolean = when {
                x == 0f -> false
                (x > 0f) == rtl -> startedForward
                else -> startedBackward
            }
            override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset =
                // Let fling overflow reach the pager's cancellation path; pretending it moved
                // keeps an invisible decay alive at the edge and consumes the next tap.
                if (source == NestedScrollSource.UserInput && keepInList(available.x)) Offset(available.x, 0f)
                else Offset.Zero

            override suspend fun onPostFling(consumed: Velocity, available: Velocity): Velocity =
                if (keepInList(available.x)) Velocity(available.x, 0f) else Velocity.Zero
        }
    }
    BoxWithConstraints(modifier) {
        // Resolve the width in this measurement, before ScrollState can clamp to a stale minimum.
        // A collapsed focused pair keeps its partner's icon and the focused icon with its close button.
        val pairWidth = if (activeSessionId in pair) lerp(maxWidth.coerceIn(220.dp, 278.dp), 154.dp, collapse)
            else 106.dp
        // Finish scrolling the list before handing a fresh edge gesture to the tool pager.
        Row(Modifier.fillMaxSize().pointerInput(listGesture) {
            awaitEachGesture {
                awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                listGesture.start()
            }
        }.nestedScroll(listGesture).horizontalScroll(scroll).selectableGroup(), verticalAlignment = Alignment.CenterVertically) {
            rows.forEachIndexed { index, row -> key(row) {
                Box(Modifier.sessionTabExitWidth { row.maxOf { tabExits[it]?.fraction ?: 1f } }.height(tabHeight + shadowRoom * 2)
                    .onPlaced { coordinates ->
                        val x = coordinates.positionInParent().x.roundToInt()
                        val bounds = x until x + coordinates.size.width
                        row.forEach { if (tabBounds[it] != bounds) tabBounds[it] = bounds }
                    }.padding(vertical = shadowRoom)) {
                    if (row.size == 2) {
                        val firstExpansion by animateFloatAsState(if (activeSessionId == row.first()) 1f else 0f,
                            MaterialTheme.motionScheme.defaultSpatialSpec(), label = "Compact split tab focus")
                        val focusedPair = activeSessionId in row
                        val dividerAlpha by animateFloatAsState(if (focusedPair) 0f else 1f,
                            MaterialTheme.motionScheme.defaultEffectsSpec(), label = "Compact split tab divider")
                        val fraction = if (focusedPair) firstExpansion.coerceIn(0f, 1f) else 0f
                        // One fraction and one remaining-width slot keep the group's width fixed.
                        val firstWidth = 48.dp + (pairWidth - 106.dp) * fraction
                        Box(Modifier.width(pairWidth).padding(horizontal = 4.dp)) {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                                row.forEachIndexed { segment, id ->
                                    val size = if (segment == 0) Modifier.width(firstWidth) else Modifier.weight(1f)
                                    Box(size.height(tabHeight)) {
                                        content(byId.getValue(id), segment,
                                            if (!focusedPair) 0f else if (segment == 0) fraction else 1f - fraction)
                                    }
                                }
                            }
                            SplitTabDivider(Modifier.offset(x = firstWidth).width(2.dp), colors, dividerAlpha,
                                height = tabHeight)
                        }
                    } else {
                        val id = row.single()
                        // Size each tab to its title: wide titles stop at 220dp and ellipsize.
                        Box(Modifier.widthIn(min = lerp(SessionTabMinWidth, 48.dp, collapse), max = 220.dp)
                            .width(IntrinsicSize.Max)
                            .height(tabHeight)) {
                            content(byId.getValue(id), null, null)
                        }
                    }
                    if (!floating && index > 0 && activeSessionId !in row && activeSessionId !in rows[index - 1]) {
                        VerticalDivider(Modifier.align(Alignment.CenterStart).height(24.dp),
                            thickness = 1.dp, color = colors.divider)
                    }
                }
            } }
        }
    }
}

@Composable
private fun SessionToolTab(
    session: SessionUi,
    selected: Boolean,
    enabled: Boolean,
    terminatingSessionIds: Set<String>,
    onSelect: (String) -> Unit,
    onRename: (SessionUi) -> Unit,
    onMove: (SessionUi) -> Unit,
    onTerminate: (SessionUi) -> Unit,
    colors: TerminalChromeColors,
    itemModifier: Modifier = Modifier,
    lifted: Boolean = false,
    horizontal: Boolean = false,
    onInfo: (SessionUi) -> Unit = {},
    height: Dp = 48.dp,
    paneState: TerminalPaneState = TerminalPaneState(),
    canSplit: Boolean = false,
    onSplit: (SessionUi) -> Unit = {},
    onUnsplit: () -> Unit = {},
    onSplitDirection: (SplitDirection) -> Unit = {},
    groupedPosition: Int? = null,
    compactExpansion: Float? = null,
    inactiveSplitGroup: Boolean = false,
    // A floating tab is a fully rounded pill on its own surface over the terminal.
    floating: Boolean = false,
    // 0 shows the title and supporting line; 1 leaves only the icon and buttons.
    titleCollapse: Float = 0f,
    // Double tapping the body toggles collapsed titles; the label names it for accessibility.
    onDoubleClick: (() -> Unit)? = null,
    doubleClickLabel: String? = null,
) {
    val haptics = LocalTerminalHaptics.current
    val tabInteractionSource = remember(session.id) { MutableInteractionSource() }
    val tabPressed by tabInteractionSource.collectIsPressedAsState()
    // Match the empty-state Button: release/cancel immediately targets the resting shape.
    val cornerRadius by animateDpAsState(
        targetValue = if (floating) (if (tabPressed) 12.dp else height / 2) else if (tabPressed) 8.dp else 20.dp,
        animationSpec = MaterialTheme.motionScheme.defaultEffectsSpec(),
        label = "Session tab corner radius",
    )
    val sessionTitle = session.title.ifBlank { stringResource(R.string.shell_default_title) }
    val iconOnly = horizontal && groupedPosition != null && !selected
    val expansion = compactExpansion ?: 1f
    val contentsAlpha = if (compactExpansion != null) animateFloatAsState(if (iconOnly) 0f else 1f,
        MaterialTheme.motionScheme.defaultEffectsSpec(), label = "Compact split tab contents").value else 1f
    val status = sessionTabStatus(session.state, session.pendingLaunch, session.launchError != null,
        session.id in terminatingSessionIds)
    val statusLabel = when (status) {
        SessionTabStatus.Normal -> null
        SessionTabStatus.Preparing -> stringResource(R.string.avf_session_preparing_state)
        SessionTabStatus.Failed -> stringResource(R.string.avf_session_failed_state)
        SessionTabStatus.Exited -> stringResource(R.string.session_state_exited)
        SessionTabStatus.Terminating -> stringResource(R.string.toolbar_session_terminating)
    }
    val stateLabel = statusLabel ?: sessionStateLabel(session.state)
    val shownInOtherPane = !selected && session.id in paneState.sessionIds && paneState.split
    val splitStateLabel = stringResource(R.string.terminal_split_other_pane)
    val menuLabel = stringResource(R.string.workspace_session_menu, sessionTitle)
    var menuExpanded by remember(session.id) { mutableStateOf(false) }
    val menuEnabled = enabled && !session.pendingLaunch && session.id !in terminatingSessionIds
    val selectSession = {
        haptics.performHapticFeedback(HapticFeedbackType.KeyboardTap)
        onSelect(session.id)
    }
    // The body owns both gestures so releasing a long press cannot also select the tab.
    // Share the tab's pressed state and ripple; keep the close button outside this target.
    val bodyGestures = Modifier.combinedClickable(
        interactionSource = tabInteractionSource,
        indication = null,
        enabled = enabled,
        hapticFeedbackEnabled = false,
        onLongClickLabel = menuLabel,
        onLongClick = if (!horizontal || !menuEnabled) null else ({
            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
            menuExpanded = true
        }),
        onDoubleClick = onDoubleClick?.let { toggle -> {
            haptics.performHapticFeedback(HapticFeedbackType.KeyboardTap)
            toggle()
        } },
        onClick = selectSession,
    // The Tab node below is the single accessibility node: its label, state and actions
    // replace this inner touch target, so the title is not announced twice.
    ).semantics { hideFromAccessibility() }
    val startMorph by animateFloatAsState(if (groupedPosition == null || groupedPosition == 0) 0f else 1f,
        MaterialTheme.motionScheme.defaultEffectsSpec(), label = "Session tab start corners")
    val endMorph by animateFloatAsState(if (groupedPosition == null ||
        (groupedPosition == 1 && (horizontal || inactiveSplitGroup))) 0f else 1f,
        MaterialTheme.motionScheme.defaultEffectsSpec(), label = "Session tab end corners")
    val innerRadius by animateDpAsState(if (inactiveSplitGroup) 0.dp else 4.dp,
        MaterialTheme.motionScheme.defaultEffectsSpec(), label = "Split tab inner corners")
    val startRadius = cornerRadius + (innerRadius - cornerRadius) * startMorph
    val endRadius = cornerRadius + (innerRadius - cornerRadius) * endMorph
    val shape = RoundedCornerShape(topStart = startRadius, topEnd = endRadius, bottomStart = startRadius, bottomEnd = endRadius)
    val activeSplitGroup = groupedPosition != null && paneState.split && session.id in paneState.splitSessionIds
    val unfocusedContent = if (activeSplitGroup) colors.unfocusedSplitTabContent else colors.unselectedTabContent
    val targetContainer = when {
        selected || activeSplitGroup -> colors.selectedTabContainer
        lifted -> colors.container
        groupedPosition != null || floating -> colors.sheetBackground
        else -> Color.Transparent
    }
    val animatedContainer = if (groupedPosition != null) animateColorAsState(targetContainer,
        MaterialTheme.motionScheme.defaultEffectsSpec(), label = "Split tab background").value else targetContainer
    val targetForeground = if (selected) colors.selectedTabContent else unfocusedContent
    val animatedForeground = if (groupedPosition != null) animateColorAsState(targetForeground,
        MaterialTheme.motionScheme.defaultEffectsSpec(), label = "Split tab foreground").value else targetForeground
    // The visible subtitle (command or directory) is announced with the title unless a status
    // replaces it on screen; the status itself is the state description.
    val defaultSubtitle = stringResource(R.string.shell_default_title)
    val announcedSubtitle = if (statusLabel != null || iconOnly) null
        else session.subtitle?.ifBlank { defaultSubtitle }?.takeIf { it != sessionTitle }
    Tab(
        selected = selected,
        enabled = enabled,
        onClick = selectSession,
        modifier = itemModifier.fillMaxWidth().padding(horizontal = if (groupedPosition == null) 4.dp else 0.dp).height(height)
            // Floating tabs cast the same shadow as the other floating session area elements.
            .then(if (floating) Modifier.shadow(FloatingSessionShadow, shape) else Modifier)
            .clip(shape)
            .background(animatedContainer)
            .semantics {
                // One node per tab: the title once, the state separately, the menu as its long-press
                // action. The close button stays a separate, labelled button.
                contentDescription = listOfNotNull(sessionTitle, announcedSubtitle).joinToString(", ")
                stateDescription = if (shownInOtherPane) "$stateLabel, $splitStateLabel" else stateLabel
                if (menuEnabled) onLongClick(menuLabel) { menuExpanded = true; true }
                if (onDoubleClick != null && doubleClickLabel != null) customActions = listOf(
                    CustomAccessibilityAction(doubleClickLabel) { onDoubleClick(); true })
            },
        selectedContentColor = colors.selectedTabContent,
        unselectedContentColor = unfocusedContent,
        interactionSource = tabInteractionSource,
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) {
                Row(Modifier.fillMaxWidth().heightIn(min = if (horizontal) 48.dp else 40.dp)
                    .then(bodyGestures).padding(
                        // Collapsed titles center the icon in a 48dp slot.
                        start = if (compactExpansion != null) 14.dp - 2.dp * expansion * (1f - titleCollapse)
                            else 12.dp + 2.dp * titleCollapse,
                        end = if (compactExpansion != null) 14.dp * (1f - expansion)
                            else if (horizontal && !selected) 12.dp + 2.dp * titleCollapse else 0.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Start) {
                    ProfileIcon(session.launchSpec?.icon ?: "auto", session.runtime,
                        contentDescription = null, size = 20.dp, tint = animatedForeground)
                    if (!iconOnly || expansion > 0f || contentsAlpha > 0f) {
                        Spacer(Modifier.width(8.dp * expansion * (1f - titleCollapse)))
                        Column(Modifier.weight(1f).then(TitleWidthFraction { 1f - titleCollapse }).clipToBounds().graphicsLayer {
                            alpha = (if (compactExpansion != null) contentsAlpha else 1f) * (1f - titleCollapse)
                        }.then(if (iconOnly) Modifier.clearAndSetSemantics { } else Modifier)) {
                            Text(sessionTitle, color = animatedForeground, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                style = MaterialTheme.typography.labelMedium)
                            // An abnormal state replaces the subtitle so it is visible, not only announced.
                            val supporting = statusLabel
                                ?: session.subtitle?.ifBlank { stringResource(R.string.shell_default_title) }
                            if (supporting != null) {
                                val supportingColor = if (selected) colors.selectedTabSupporting else unfocusedContent
                                val surface = if (targetContainer == Color.Transparent)
                                    LocalToolbarSurface.current ?: colors.sheetBackground else targetContainer
                                Text(supporting, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = if (statusLabel != null) FontWeight.Medium else null,
                                    color = if (status == SessionTabStatus.Failed)
                                        toolbarErrorColor(surface, supportingColor) else supportingColor)
                            }
                        }
                    }
                }
                if (horizontal || groupedPosition != null) SessionWorkspaceMenu(
                    expanded = menuExpanded && menuEnabled,
                    onRename = { menuExpanded = false; onRename(session) },
                    onMove = { menuExpanded = false; onMove(session) },
                    onInfo = { menuExpanded = false; onInfo(session) },
                    onDismiss = { menuExpanded = false },
                    splitContent = { SplitSessionMenu(session, paneState, canSplit,
                        onSplit = { menuExpanded = false; onSplit(session) },
                        onUnsplit = { menuExpanded = false; onUnsplit() },
                        onDirection = { menuExpanded = false; onSplitDirection(it) }) },
                )
            }
            // Every expanded tab offers its menu; opening it does not select the tab.
            if (!horizontal && groupedPosition == null) Box {
                IconButton(
                    onClick = {
                        haptics.performHapticFeedback(HapticFeedbackType.KeyboardTap)
                        menuExpanded = true
                    },
                    shape = CircleShape,
                    enabled = menuEnabled,
                ) {
                    Icon(painterResource(R.drawable.ic_term_more_vert), menuLabel)
                }
                SessionWorkspaceMenu(
                    expanded = menuExpanded && menuEnabled,
                    onRename = { menuExpanded = false; onRename(session) },
                    onMove = { menuExpanded = false; onMove(session) },
                    onInfo = { menuExpanded = false; onInfo(session) },
                    onDismiss = { menuExpanded = false },
                    splitContent = { SplitSessionMenu(session, paneState, canSplit,
                        onSplit = { menuExpanded = false; onSplit(session) },
                        onUnsplit = { menuExpanded = false; onUnsplit() },
                        onDirection = { menuExpanded = false; onSplitDirection(it) }) },
                )
            }
            if (!horizontal || selected || (compactExpansion != null && expansion > 0f)) Box(
                if (compactExpansion != null) Modifier.width(48.dp * expansion).clipToBounds().graphicsLayer {
                    alpha = contentsAlpha
                }.then(if (!selected) Modifier.clearAndSetSemantics { } else Modifier) else Modifier,
                contentAlignment = Alignment.CenterEnd,
            ) { IconButton(
                modifier = if (compactExpansion != null) Modifier.requiredSize(48.dp) else Modifier,
                onClick = {
                    haptics.performHapticFeedback(HapticFeedbackType.KeyboardTap)
                    onTerminate(session)
                },
                shape = CircleShape,
                // A preparing AVF launch can be cancelled from its tab.
                enabled = enabled && (compactExpansion == null || selected) && session.id !in terminatingSessionIds,
            ) {
                Icon(painterResource(R.drawable.ic_term_close), stringResource(R.string.terminate_session_description, sessionTitle))
            } }
        }
    }
}

@Composable
private fun SplitTabActions(session: SessionUi, modifier: Modifier, enabled: Boolean,
    colors: TerminalChromeColors, state: TerminalPaneState, onRename: (SessionUi) -> Unit,
    onMove: (SessionUi) -> Unit, onInfo: (SessionUi) -> Unit, onSplit: (SessionUi) -> Unit,
    onUnsplit: () -> Unit, onDirection: (SplitDirection) -> Unit, inactiveSplitGroup: Boolean) {
    var expanded by remember(session.id) { mutableStateOf(false) }
    LaunchedEffect(enabled) { if (!enabled) expanded = false }
    val label = stringResource(R.string.workspace_session_menu, session.title.ifBlank { stringResource(R.string.shell_default_title) })
    val haptics = LocalTerminalHaptics.current
    val innerRadius by animateDpAsState(if (inactiveSplitGroup) 0.dp else 4.dp,
        MaterialTheme.motionScheme.defaultEffectsSpec(), label = "Split tab menu inner corners")
    val shape = RoundedCornerShape(topStart = innerRadius, topEnd = 20.dp, bottomStart = innerRadius, bottomEnd = 20.dp)
    val container by animateColorAsState(if (state.split) colors.selectedTabContainer else colors.sheetBackground,
        MaterialTheme.motionScheme.defaultEffectsSpec(), label = "Split tab menu background")
    val foreground by animateColorAsState(if (state.split) colors.unfocusedSplitTabContent else colors.unselectedTabContent,
        MaterialTheme.motionScheme.defaultEffectsSpec(), label = "Split tab menu foreground")
    Box(modifier.clip(shape).background(container)) {
        IconButton(onClick = { haptics.performHapticFeedback(HapticFeedbackType.KeyboardTap); expanded = true },
            modifier = Modifier.fillMaxSize(), enabled = enabled, shape = CircleShape) {
            Icon(painterResource(R.drawable.ic_term_more_vert), label, tint = foreground)
        }
        SessionWorkspaceMenu(expanded = expanded && enabled,
            onRename = { expanded = false; onRename(session) }, onMove = { expanded = false; onMove(session) },
            onInfo = { expanded = false; onInfo(session) }, onDismiss = { expanded = false },
            splitContent = { SplitSessionMenu(session, state, false,
                onSplit = { expanded = false; onSplit(session) },
                onUnsplit = { expanded = false; onUnsplit() },
                onDirection = { expanded = false; onDirection(it) }) })
    }
}

@Composable
internal fun SplitSessionMenu(session: SessionUi, state: TerminalPaneState, canSplit: Boolean,
    onSplit: () -> Unit, onUnsplit: () -> Unit, onDirection: (SplitDirection) -> Unit) {
    val showing = session.id in state.splitSessionIds
    DropdownMenuGroup(shapes = MenuDefaults.groupShape(1, 2), modifier = Modifier.fillMaxWidth()) {
        if (showing) {
            SplitPaneActions(state.direction, onDirection, onUnsplit)
        } else {
            DropdownMenuItem(shape = MaterialTheme.shapes.extraLarge,
                text = { Text(stringResource(R.string.terminal_open_split)) }, enabled = canSplit,
                leadingIcon = { Icon(painterResource(R.drawable.ic_term_terminal_split), null,
                    Modifier.size(MenuDefaults.LeadingIconSize)) }, onClick = onSplit)
        }
    }
}

@Composable
internal fun SplitPaneActions(selectedDirection: SplitDirection, onDirection: (SplitDirection) -> Unit,
    onUnsplit: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(4.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceEvenly) {
        SplitDirection.entries.forEach { direction ->
            val label = stringResource(if (direction == SplitDirection.SideBySide)
                R.string.terminal_split_side_by_side else R.string.terminal_split_stacked)
            SplitMenuTooltip(label) {
                IconToggleButton(checked = selectedDirection == direction,
                    onCheckedChange = { onDirection(direction) }, modifier = Modifier.size(48.dp),
                    shapes = IconButtonDefaults.toggleableShapes(),
                    colors = IconButtonDefaults.iconToggleButtonColors(
                        checkedContainerColor = MaterialTheme.colorScheme.secondaryContainer,
                        checkedContentColor = MaterialTheme.colorScheme.onSecondaryContainer)) {
                    Icon(painterResource(R.drawable.ic_term_terminal_split), label,
                        Modifier.size(24.dp).rotate(if (direction == SplitDirection.Stacked) 90f else 0f))
                }
            }
        }
        val unsplitLabel = stringResource(R.string.terminal_unsplit)
        SplitMenuTooltip(unsplitLabel) {
            IconButton(onClick = onUnsplit, modifier = Modifier.size(48.dp), shapes = IconButtonDefaults.shapes()) {
                Icon(painterResource(R.drawable.ic_term_terminal_single), unsplitLabel, Modifier.size(24.dp))
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SplitMenuTooltip(label: String, content: @Composable () -> Unit) {
    TooltipBox(positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Above),
        tooltip = { PlainTooltip { Text(label) } }, state = rememberTooltipState(), content = content)
}
