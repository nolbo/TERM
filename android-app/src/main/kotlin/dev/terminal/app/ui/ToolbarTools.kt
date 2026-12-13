@file:OptIn(androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)

package dev.terminal.app.ui

import android.content.SharedPreferences
import androidx.compose.foundation.layout.*
import androidx.compose.ui.Alignment
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.terminal.app.*
import dev.terminal.app.R

/** Settings of a toolbar tool or the top session area when it has its own preferences. */
@Composable
internal fun ToolbarToolSettings(screen: String, preferences: SharedPreferences, onBack: () -> Unit) {
    val tool = (toolbarTools + sessionAreaTool).first { it.settings == screen }
    var skipCloseConfirmation by remember {
        mutableStateOf(preferences.getBoolean(KEY_SKIP_SESSION_CLOSE_CONFIRMATION, false))
    }
    var pinned by remember { mutableStateOf(preferences.getBoolean(KEY_SESSION_AREA_PINNED, false)) }
    SettingsPageScaffold(stringResource(tool.title), onBack) { padding ->
        Column(Modifier.fillMaxSize().padding(padding.scrollViewport()).verticalScroll(rememberScrollState())
            .padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 16.dp + LocalSettingsToolbarInset.current),
            verticalArrangement = Arrangement.spacedBy(16.dp)) {
            if (tool.id == SESSIONS_TOOL) SettingsGroup {
                ToolSwitchRow(pinned, R.string.session_area_pinned, R.string.session_area_pinned_summary) {
                    pinned = !pinned
                    preferences.edit().putBoolean(KEY_SESSION_AREA_PINNED, pinned).apply()
                }
                ListItem(onClick = {
                    skipCloseConfirmation = !skipCloseConfirmation
                    preferences.edit().putBoolean(KEY_SKIP_SESSION_CLOSE_CONFIRMATION, skipCloseConfirmation).apply()
                }, supportingContent = { Text(stringResource(R.string.session_skip_close_confirmation_summary)) },
                    trailingContent = { Switch(skipCloseConfirmation, onCheckedChange = null) },
                    modifier = Modifier.fillMaxWidth().semantics {
                        role = Role.Switch
                        toggleableState = if (skipCloseConfirmation) ToggleableState.On else ToggleableState.Off
                    },
                    colors = ListItemDefaults.colors(containerColor = settingsItemContainerColor()),
                    verticalAlignment = Alignment.CenterVertically, shapes = terminalListItemShapes()) {
                    Text(stringResource(R.string.session_skip_close_confirmation))
                }
            }
        }
    }
}

@Composable
private fun ToolSwitchRow(checked: Boolean, title: Int, summary: Int, onToggle: () -> Unit) {
    ListItem(onClick = onToggle, supportingContent = { Text(stringResource(summary)) },
        trailingContent = { Switch(checked, onCheckedChange = null) },
        modifier = Modifier.fillMaxWidth().semantics {
            role = Role.Switch
            toggleableState = if (checked) ToggleableState.On else ToggleableState.Off
        },
        colors = ListItemDefaults.colors(containerColor = settingsItemContainerColor()),
        verticalAlignment = Alignment.CenterVertically, shapes = terminalListItemShapes()) {
        Text(stringResource(title))
    }
}
