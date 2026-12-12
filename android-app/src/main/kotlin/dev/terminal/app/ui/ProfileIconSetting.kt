@file:OptIn(androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)
package dev.terminal.app.ui

import android.util.Log
import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.terminal.app.ProfileIconStore
import dev.terminal.app.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun ProfileIconSetting(value: String, runtime: String, onChange: (String) -> Unit) {
    val context = LocalContext.current
    val store = remember { ProfileIconStore(context) }
    var visible by rememberSaveable { mutableStateOf(false) }
    var draft by rememberSaveable { mutableStateOf(value) }
    var query by rememberSaveable { mutableStateOf("") }
    var imported by rememberSaveable { mutableStateOf(emptyList<String>()) }
    var loadFailed by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    // Shown inside the delete confirmation, where the user is looking; not restored after recreation.
    var removeError by remember { mutableStateOf<String?>(null) }
    var pendingRemoval by rememberSaveable { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val removeFailed = stringResource(R.string.profile_icon_delete_error)
    LaunchedEffect(visible) {
        if (!visible) return@LaunchedEffect
        loadFailed = false
        try {
            imported = withContext(Dispatchers.IO) { store.all() }
        } catch (failure: Exception) {
            if (failure is kotlinx.coroutines.CancellationException) throw failure
            Log.w("TERM", "Could not list imported icons", failure)
            loadFailed = true
        }
    }
    val matches = rememberBuiltInIconFilter(query)
    // Imported images have no names, so they are listed only while no filter is typed.
    val importedShown = if (query.isBlank()) imported else emptyList()
    ListItem(onClick = { draft = value; query = ""; visible = true },
        trailingContent = { ProfileIcon(value, runtime, tint = TerminalStatusBlue, contentDescription = iconChoiceLabel(value)) },
        verticalAlignment = Alignment.CenterVertically,
        shapes = terminalListItemShapes(), colors = terminalSettingsListItemColors(),
        modifier = Modifier.fillMaxWidth(),
    ) { Text(stringResource(R.string.profile_icon)) }
    if (visible) AlertDialog(onDismissRequest = { if (!busy) visible = false },
        title = { Text(stringResource(R.string.profile_icon)) },
        text = {
            Column(Modifier.fillMaxWidth()) {
                ListFilterField(query, { query = it }, stringResource(R.string.profile_icon_filter),
                    Modifier.padding(bottom = 8.dp), containerColor = ListFilterFieldInDialogColor)
                LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false)) {
                    if (query.isBlank()) item { Text(stringResource(R.string.profile_icon_help), style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(bottom = 4.dp)) }
                    if (loadFailed) item(key = "imported-error") {
                        Text(stringResource(R.string.profile_icons_load_failed), style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(vertical = 4.dp))
                    }
                    if (matches != null && matches.isEmpty()) item(key = "no-results") {
                        Text(stringResource(R.string.profile_icon_no_results), style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.fillMaxWidth().padding(vertical = 24.dp)
                                .semantics { liveRegion = LiveRegionMode.Polite })
                    }
                    builtInIconChoiceItems(matches) { icon, modifier ->
                        IconChoiceTile(icon, selected = draft == icon, modifier = modifier,
                            enabled = !busy, runtime = runtime, onSelect = { draft = icon })
                    }
                    // Previously imported images keep their select/delete controls after the built-in categories.
                    if (importedShown.isNotEmpty()) item(key = "imported-title") {
                        Text(stringResource(R.string.icon_category_imported), style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(top = 12.dp, bottom = 4.dp).semantics { heading() })
                    }
                    items(importedShown.chunked(ICON_CHOICE_COLUMNS), key = { "imported-row:${it.first()}" }) { row ->
                        IconChoiceRow(row) { icon, modifier ->
                            Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
                                IconChoiceTile(icon, selected = draft == icon, modifier = Modifier.fillMaxWidth(),
                                    enabled = !busy, runtime = runtime, onSelect = { draft = icon })
                                val deleteLabel = stringResource(R.string.profile_icon_delete)
                                // Avoid Material 3's child-semantics node when lazy rows detach.
                                Box(Modifier.size(48.dp).clip(CircleShape)
                                    .clickable(enabled = !busy, role = Role.Button) { removeError = null; pendingRemoval = icon }
                                    .semantics { contentDescription = deleteLabel },
                                    contentAlignment = Alignment.Center) {
                                    Icon(painterResource(R.drawable.ic_term_delete),
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.error)
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { Button(onClick = { onChange(draft); visible = false }, enabled = !busy,
            shapes = ButtonDefaults.shapes()) { Text(stringResource(R.string.confirm)) } },
        dismissButton = { TextButton(onClick = { visible = false }, enabled = !busy,
            shapes = ButtonDefaults.shapes()) { Text(stringResource(R.string.cancel)) } },
    )
    pendingRemoval?.let { icon ->
        DestructiveConfirmDialog(
            title = stringResource(R.string.profile_icon_delete_title),
            message = stringResource(R.string.profile_icon_delete_message),
            confirmLabel = stringResource(R.string.delete),
            onConfirm = {
                busy = true; removeError = null
                scope.launch {
                    try {
                        withContext(Dispatchers.IO) { store.removeFromLibrary(icon) }
                        imported = imported.filterNot { it == icon }
                        if (draft == icon) draft = "auto"
                        pendingRemoval = null
                    } catch (failure: Exception) {
                        if (failure is kotlinx.coroutines.CancellationException) throw failure
                        Log.w("TERM", "Could not remove an imported icon", failure)
                        // Keep the confirmation open so the failure is shown where the user is looking.
                        removeError = removeFailed
                    } finally {
                        busy = false
                    }
                }
            },
            onDismiss = { pendingRemoval = null; removeError = null },
            inProgress = busy,
        ) {
            ProfileIcon(icon, runtime, size = 48.dp, modifier = Modifier.align(Alignment.CenterHorizontally))
            removeError?.let {
                Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            }
        }
    }
}
