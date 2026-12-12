@file:OptIn(androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)

package dev.terminal.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.remember
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.terminal.app.R
import dev.terminal.runtime.session.EnvironmentId
import dev.terminal.runtime.session.SessionRuntime
import dev.terminal.runtime.session.SessionProfile
import dev.terminal.runtime.workspace.Workspace
import dev.terminal.runtime.workspace.WorkspaceLaunch

/** Both new-session surfaces share the same Workspace category and Profile installation state. */
internal fun LazyListScope.workspaceLaunchItems(workspace: Workspace?, profiles: List<SessionProfile>,
    installationStatuses: Map<EnvironmentId, ProfileInstallationStatus>,
    enabled: Boolean = true, accent: Color, foreground: Color, supporting: Color, largeHeading: Boolean = false,
    onSelect: (WorkspaceLaunch) -> Unit) {
    if (workspace == null || workspace.launches.isEmpty()) return
    item(key = "workspace-launch-heading:${workspace.id}") {
        Text(stringResource(R.string.workspace_new_session_group, workspace.name),
            Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
            style = if (largeHeading) MaterialTheme.typography.titleLarge else MaterialTheme.typography.labelLarge,
            color = foreground)
    }
    items(workspace.launches, key = { "workspace-launch:${it.id}" }) { launch ->
        val profile = profiles.firstOrNull { it.id == launch.profileId }
        ListItem(onClick = { onSelect(launch) }, enabled = enabled && profile != null,
            leadingContent = {
                if (profile != null) ProfilePickerIcon(profile, installationStatuses, tint = accent)
                else Box(Modifier.size(32.dp), contentAlignment = Alignment.Center) { WorkspaceIcon(workspace.icon, tint = accent) }
            }, supportingContent = when {
                profile == null -> { { Text(stringResource(R.string.workspace_profile_missing)) } }
                launch.name.isNotBlank() -> { { Text(profile.name) } }
                else -> null
            }, verticalAlignment = Alignment.CenterVertically, shapes = terminalListItemShapes(),
            colors = ListItemDefaults.colors(containerColor = Color.Transparent,
                contentColor = foreground, supportingContentColor = supporting, leadingContentColor = accent),
            modifier = Modifier.fillMaxWidth()) { Text(workspaceLaunchName(launch, profile)) }
    }
}

/**
 * The quick new-session menu opened by the session area's new-session button: the current
 * Workspace's launch configurations, then profiles, without opening the new-session page.
 * Rows stay one line (names only) so the menu remains a quick list; the profile group has no label.
 */
@Composable
internal fun NewSessionMenu(expanded: Boolean, onDismiss: () -> Unit, workspace: Workspace?,
    profiles: List<SessionProfile>,
    installationStatuses: Map<EnvironmentId, ProfileInstallationStatus>,
    onLaunchWorkspace: (WorkspaceLaunch) -> Unit, onSelectProfile: (SessionProfile) -> Unit,
    maxHeight: Dp = Dp.Unspecified) {
    val launches = workspace?.launches.orEmpty()
    val groups = (if (launches.isNotEmpty()) 1 else 0) + (if (profiles.isNotEmpty()) 1 else 0)
    val menuMaxWidth = (LocalConfiguration.current.screenWidthDp.dp - 32.dp).coerceAtLeast(48.dp)
    // Open below the button; [maxHeight] makes a long list fit there instead of covering it.
    val menuPosition = rememberGappedMenuPosition(MenuDefaults.rememberDropdownMenuPopupPositionProvider(MenuAnchorPosition.Below),
        shadowInset = MenuShadowInset)
    DropdownMenuPopup(expanded && groups > 0, onDismiss, popupPositionProvider = menuPosition) {
        // A long list scrolls inside the menu instead of growing over its anchor and the status bar.
        // The scroll container clips, so the groups sit inset by [MenuShadowInset] to keep their shadows.
        // [maxHeight] bounds the whole popup, inset included, so it still fits below the button.
        Column(Modifier.widthIn(min = minOf(240.dp, menuMaxWidth) + MenuShadowInset * 2, max = menuMaxWidth + MenuShadowInset * 2)
            .heightIn(max = maxHeight).width(IntrinsicSize.Max).verticalScroll(rememberScrollState())
            .padding(MenuShadowInset)) {
            if (workspace != null && launches.isNotEmpty()) {
                DropdownMenuGroup(shapes = MenuDefaults.groupShape(0, groups), modifier = Modifier.fillMaxWidth()) {
                    MenuDefaults.DropdownMenuGroupLabel {
                        Text(stringResource(R.string.workspace_new_session_group, workspace.name))
                    }
                    launches.forEachIndexed { index, launch ->
                        val profile = profiles.firstOrNull { it.id == launch.profileId }
                        DropdownMenuItem(onClick = { onDismiss(); onLaunchWorkspace(launch) },
                            text = { Text(workspaceLaunchName(launch, profile)) },
                            shape = MenuDefaults.itemShape(index, launches.size).shape,
                            leadingIcon = {
                                if (profile != null) ProfileIcon(profile.icon, profile.runtime.wireName,
                                    size = MenuDefaults.LeadingIconSize)
                                else WorkspaceIcon(workspace.icon, size = MenuDefaults.LeadingIconSize)
                            },
                            trailingContent = profile?.let { { ProfileMissingInstallationIcon(it, installationStatuses) } },
                            supportingText = when {
                                profile == null -> { { Text(stringResource(R.string.workspace_profile_missing)) } }
                                launch.name.isNotBlank() -> { { Text(profile.name) } }
                                else -> null
                            },
                            enabled = profile != null)
                    }
                }
            }
            if (profiles.isNotEmpty()) {
                if (groups > 1) Spacer(Modifier.height(MenuDefaults.GroupSpacing))
                DropdownMenuGroup(shapes = MenuDefaults.groupShape(groups - 1, groups), modifier = Modifier.fillMaxWidth()) {
                    profiles.forEachIndexed { index, profile ->
                        DropdownMenuItem(onClick = { onDismiss(); onSelectProfile(profile) },
                            text = { Text(profile.name) },
                            shape = MenuDefaults.itemShape(index, profiles.size).shape,
                            leadingIcon = { ProfileIcon(profile.icon, profile.runtime.wireName,
                                size = MenuDefaults.LeadingIconSize) },
                            trailingContent = { ProfileMissingInstallationIcon(profile, installationStatuses) })
                    }
                }
            }
        }
    }
}

/** Menus show only a confirmed missing installation, as the profile picker badge does. */
@Composable
private fun ProfileMissingInstallationIcon(profile: SessionProfile,
    installationStatuses: Map<EnvironmentId, ProfileInstallationStatus>) {
    val missing = profile.runtime != SessionRuntime.NATIVE &&
        profile.environmentId?.let { installationStatuses[it]?.state } == ProfileInstallationState.MISSING
    if (missing) Icon(painterResource(R.drawable.ic_term_download),
        stringResource(R.string.profile_installation_missing), Modifier.size(MenuDefaults.LeadingIconSize))
}

/** Space between a session-area button and the menu it opens. */
internal val SessionMenuGap = 8.dp

/**
 * Transparent room around the groups of a scrolling menu. A scroll container clips its content, which
 * would cut the groups' shadows (Material's 3 dp menu elevation) at the menu's edges.
 */
internal val MenuShadowInset = 8.dp

/**
 * Wraps a menu position so the menu keeps [SessionMenuGap] from its anchor: pushed down when it opens
 * below, up when it opens above, and still kept inside the window. With [shadowInset] the popup carries
 * that transparent margin around its visible groups; the position is offset by it so the groups, not
 * the popup bounds, line up with the anchor and keep the gap.
 */
@Composable
internal fun rememberGappedMenuPosition(base: DropdownMenuPopupPositionProvider,
    shadowInset: androidx.compose.ui.unit.Dp = 0.dp): DropdownMenuPopupPositionProvider {
    val density = androidx.compose.ui.platform.LocalDensity.current
    val gap = with(density) { SessionMenuGap.roundToPx() }
    val inset = with(density) { shadowInset.roundToPx() }
    return remember(base, gap, inset) {
        object : DropdownMenuPopupPositionProvider {
            override val transformOrigin get() = base.transformOrigin
            override fun calculatePosition(anchorBounds: androidx.compose.ui.unit.IntRect, windowSize: androidx.compose.ui.unit.IntSize,
                layoutDirection: androidx.compose.ui.unit.LayoutDirection, popupContentSize: androidx.compose.ui.unit.IntSize): androidx.compose.ui.unit.IntOffset =
                gappedMenuPosition(base.calculatePosition(anchorBounds, windowSize, layoutDirection, popupContentSize),
                    anchorBounds, windowSize, popupContentSize, gap, inset)
        }
    }
}

/** [rememberGappedMenuPosition]'s arithmetic: [base] is the position Material computed for the popup bounds. */
internal fun gappedMenuPosition(base: androidx.compose.ui.unit.IntOffset, anchorBounds: androidx.compose.ui.unit.IntRect,
    windowSize: androidx.compose.ui.unit.IntSize, popupContentSize: androidx.compose.ui.unit.IntSize, gap: Int, inset: Int,
): androidx.compose.ui.unit.IntOffset {
    val y = when {
        base.y >= anchorBounds.bottom - 1 -> base.y + gap - inset
        base.y + popupContentSize.height <= anchorBounds.top + 1 -> base.y - gap + inset
        else -> base.y
    }
    // A start- or end-aligned menu keeps that edge of its groups on the anchor's edge.
    val x = when (base.x) {
        anchorBounds.left -> base.x - inset
        anchorBounds.right - popupContentSize.width -> base.x + inset
        else -> base.x
    }
    return androidx.compose.ui.unit.IntOffset(x.coerceIn(0, (windowSize.width - popupContentSize.width).coerceAtLeast(0)),
        y.coerceIn(0, (windowSize.height - popupContentSize.height).coerceAtLeast(0)))
}

/** Material's menu margin from the window's top and bottom edges (`MenuVerticalMargin`). */
internal val NewSessionMenuVerticalMargin = 48.dp
