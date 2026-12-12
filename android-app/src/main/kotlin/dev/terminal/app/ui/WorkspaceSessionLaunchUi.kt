@file:OptIn(androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)

package dev.terminal.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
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
 * Rows stay one line (names only) so the menu remains a quick list.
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
    val menuPosition = MenuDefaults.rememberDropdownMenuPopupPositionProvider(MenuAnchorPosition.Below)
    DropdownMenuPopup(expanded && groups > 0, onDismiss, popupPositionProvider = menuPosition) {
        // A long list scrolls inside the menu instead of growing over its anchor and the status bar.
        Column(Modifier.widthIn(min = minOf(240.dp, menuMaxWidth), max = menuMaxWidth)
            .heightIn(max = maxHeight).width(IntrinsicSize.Max).verticalScroll(rememberScrollState())) {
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
                    MenuDefaults.DropdownMenuGroupLabel {
                        Text(stringResource(if (launches.isNotEmpty()) R.string.profiles else R.string.new_session))
                    }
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
    if (missing) Icon(painterResource(R.drawable.ic_material_symbol_download_24),
        stringResource(R.string.profile_installation_missing), Modifier.size(MenuDefaults.LeadingIconSize))
}

/** Material's menu margin from the window's top and bottom edges (`MenuVerticalMargin`). */
internal val NewSessionMenuVerticalMargin = 48.dp
