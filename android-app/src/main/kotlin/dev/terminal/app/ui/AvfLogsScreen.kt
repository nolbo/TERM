@file:OptIn(androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)
package dev.terminal.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import dev.terminal.app.R
import dev.terminal.app.avfLogText
import dev.terminal.runtime.lifecycle.ConnectionLogSnapshot
import dev.terminal.runtime.lifecycle.ConnectionLogStore

@Composable
internal fun AvfLogsScreen(snapshot: ConnectionLogSnapshot?, loading: Boolean, changing: Boolean, error: String?,
    onBack: () -> Unit, onRefresh: () -> Unit, onEnabled: (Boolean) -> Unit, onClear: () -> Unit,
    onCopy: ((String) -> Unit)? = null, onErrorShown: () -> Unit = {}) {
    var query by rememberSaveable { mutableStateOf("") }
    var confirmingClear by rememberSaveable { mutableStateOf(false) }
    // Set when Delete is pressed; the dialog stays open (in progress) until the clear finishes.
    var clearRequested by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(clearRequested, changing) {
        if (clearRequested && !changing) { clearRequested = false; confirmingClear = false }
    }
    val context = LocalContext.current
    val copyLabel = stringResource(R.string.avf_logs_title)
    val zone = java.time.ZoneId.systemDefault()
    val logText = remember(snapshot, query, zone) { avfLogText(snapshot?.entries.orEmpty(), query, zone) }
    val busy = loading || changing
    SettingsPageScaffold(stringResource(R.string.avf_logs_title), onBack,
        snackbarMessage = error, onSnackbarMessageShown = onErrorShown,
        floatingActionButtonPosition = FabPosition.Center,
        floatingActionButton = {
            val snackbar = LocalPageSnackbar.current
            // The scaffold does not lift FABs; keep the toolbar above the search field's keyboard.
            HorizontalFloatingToolbar(expanded = true, expandedShadowElevation = FloatingToolbarShadow,
                modifier = Modifier.windowInsetsPadding(WindowInsets.ime.exclude(WindowInsets.systemBars))) {
                FloatingToolbarAction(stringResource(if (loading) R.string.diagnostics_refreshing else R.string.refresh),
                    R.drawable.ic_term_refresh, enabled = !busy, loading = loading, onClick = onRefresh)
                FloatingToolbarAction(stringResource(R.string.avf_logs_copy), R.drawable.ic_term_content_copy,
                    enabled = !busy && logText.isNotEmpty(), onClick = {
                        if (onCopy != null) onCopy(logText) else copyToClipboard(context, copyLabel, logText, snackbar)
                    })
                FloatingToolbarSeparator()
                FloatingToolbarAction(stringResource(R.string.avf_logs_clear), R.drawable.ic_term_delete,
                    enabled = !busy && (snapshot == null || snapshot.entries.isNotEmpty()), destructive = true,
                    onClick = { confirmingClear = true })
            }
        }) { padding ->
        // Scrolled content reserves the floating toolbar so rows stay visible around it.
        LazyColumn(Modifier.fillMaxSize().padding(padding.scrollViewport()),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 16.dp + LocalSettingsToolbarInset.current),
            verticalArrangement = Arrangement.spacedBy(20.dp)) {
            item { SettingsDescription(stringResource(R.string.avf_logs_description)) }
            item { SettingsGroup {
                val enabled = snapshot?.enabled
                ListItem(supportingContent = { Text(stringResource(R.string.avf_logs_recording_support)) },
                    trailingContent = {
                        if (enabled != null) Switch(enabled, onCheckedChange = null, enabled = !busy)
                        else if (loading) TermLoadingIndicator(Modifier.size(24.dp))
                        else Text(stringResource(R.string.diagnostics_unknown))
                    }, verticalAlignment = Alignment.CenterVertically, colors = terminalSettingsListItemColors(),
                    modifier = Modifier.fillMaxWidth().settingsItemSurface().then(if (enabled == null) Modifier else
                        Modifier.toggleable(enabled, enabled = !busy, role = Role.Switch) { onEnabled(it) })) {
                    Text(stringResource(R.string.avf_logs_recording))
                }
            } }
            item { Text(pluralStringResource(R.plurals.avf_logs_retention, ConnectionLogStore.MAX_RECORDS,
                ConnectionLogStore.MAX_RECORDS, ConnectionLogStore.MAX_BYTES / 1024),
                Modifier.padding(horizontal = 4.dp), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant) }
            item { OutlinedTextField(query, { query = it }, label = { Text(stringResource(R.string.avf_logs_search)) },
                singleLine = true, modifier = Modifier.fillMaxWidth()) }
            if (!loading && snapshot != null && logText.isEmpty()) item {
                Text(stringResource(if (query.isEmpty()) R.string.avf_logs_empty else R.string.avf_logs_no_matches),
                    style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (logText.isNotEmpty()) item {
                SelectionContainer {
                    Text(logText, Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), softWrap = false,
                        fontFamily = LocalTerminalMonospaceFontFamily.current, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
    if (confirmingClear) DestructiveConfirmDialog(stringResource(R.string.misc_avf_logs_clear_title),
        stringResource(R.string.misc_avf_logs_clear_message), stringResource(R.string.delete),
        onConfirm = { clearRequested = true; onClear() }, onDismiss = { confirmingClear = false },
        inProgress = changing, confirmEnabled = !loading)
}
