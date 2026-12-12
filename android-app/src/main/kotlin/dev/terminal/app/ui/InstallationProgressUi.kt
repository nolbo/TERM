@file:OptIn(androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class,
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package dev.terminal.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.terminal.app.R

/** Runtime adapters supply observed state and commands; the UI never owns installation work. */
@Composable
internal fun InstallationProgress(
    title: String?,
    status: String,
    active: Boolean,
    progress: RootlessProgressUi?,
    /** Omitted below an active environment-detail card's cancel button. */
    note: String?,
    modifier: Modifier = Modifier,
    detail: String? = null,
    progressNote: String? = null,
    error: String? = null,
    onCancel: (() -> Unit)? = null,
    cancelling: Boolean = false,
    cancelError: String? = null,
    onRetry: (() -> Unit)? = null,
    onDismiss: (() -> Unit)? = null,
    /** The stored failure report; without one, the report action opens the report history. */
    reportId: String? = null,
) {
    val context = LocalContext.current
    val dialog = onDismiss != null
    val content: @Composable () -> Unit = {
        Column(if (dialog) modifier else Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (!dialog) title?.let { Text(it, style = MaterialTheme.typography.titleMedium) }
            Text(status, style = MaterialTheme.typography.bodyLarge,
                color = if (error != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
            (error ?: detail)?.takeIf { it.isNotBlank() && it != status }?.let {
                SelectionContainer {
                    Text(it, style = MaterialTheme.typography.bodyMedium,
                        color = if (error != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            error?.takeIf { it.isNotBlank() }?.let { message ->
                val clipLabel = stringResource(R.string.term_install_error_clip_label)
                val snackbar = LocalPageSnackbar.current
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = { copyToClipboard(context, clipLabel, message, snackbar) },
                        shapes = ButtonDefaults.shapes()) { Text(stringResource(R.string.copy_error)) }
                    TextButton(onClick = { context.startActivity(
                        if (reportId != null) dev.terminal.app.CrashReportActivity.intent(context, reportId)
                        else android.content.Intent(context, dev.terminal.app.CrashReportsActivity::class.java)) },
                        shapes = ButtonDefaults.shapes()) { Text(stringResource(R.string.install_report_open)) }
                }
            }
            if (progress != null) RootlessProgressIndicator(progress, running = active)
            else if (active) LinearWavyProgressIndicator(Modifier.fillMaxWidth())
            progressNote?.let { Text(it, style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant) }
            // Dialog actions remain fixed in the standard footer, outside the scrollable body.
            if (!dialog && active && onCancel != null) {
                OutlinedButton(onClick = onCancel, enabled = !cancelling,
                    modifier = Modifier.fillMaxWidth(), shapes = ButtonDefaults.shapes()) {
                    Text(stringResource(if (cancelling) R.string.install_cancelling else R.string.install_cancel))
                }
            } else if (!dialog && !active && onRetry != null) {
                Button(onClick = onRetry, modifier = Modifier.fillMaxWidth(), shapes = ButtonDefaults.shapes()) {
                    Text(stringResource(R.string.retry))
                }
            }
            cancelError?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
            note?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
    }
    if (onDismiss != null) {
        InstallationProgressDialog(title = requireNotNull(title), onDismiss = onDismiss,
            onCancel = onCancel.takeIf { active }, cancelling = cancelling,
            onRetry = onRetry.takeIf { !active }, content = content)
    } else {
        Card(modifier.fillMaxWidth(),
            shape = if (LocalSettingsGroup.current) SettingsItemShape else MaterialTheme.shapes.extraLarge,
            colors = if (LocalSettingsGroup.current)
                CardDefaults.cardColors(containerColor = settingsItemColor)
            else CardDefaults.cardColors()) { content() }
    }
}

@Composable
private fun InstallationProgressDialog(title: String, onDismiss: () -> Unit,
    onCancel: (() -> Unit)?, cancelling: Boolean, onRetry: (() -> Unit)?, content: @Composable () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(painterResource(R.drawable.ic_term_download), contentDescription = null) },
        title = { Text(title, modifier = Modifier.fillMaxWidth(), textAlign = TextAlign.Center) },
        text = {
            CompositionLocalProvider(LocalSettingsGroup provides false) {
                Column(Modifier.verticalScroll(rememberScrollState())) { content() }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss, shapes = ButtonDefaults.shapes()) { Text(stringResource(R.string.close)) }
        },
        dismissButton = {
            if (onCancel != null) {
                TextButton(onClick = onCancel, enabled = !cancelling, shapes = ButtonDefaults.shapes()) {
                    Text(stringResource(if (cancelling) R.string.install_cancelling else R.string.install_cancel))
                }
            } else if (onRetry != null) {
                TextButton(onClick = onRetry, shapes = ButtonDefaults.shapes()) { Text(stringResource(R.string.retry)) }
            }
        },
    )
}

@Composable
internal fun InstallationConfirmationDialog(
    title: String,
    message: String,
    onInstall: () -> Unit,
    onDismiss: () -> Unit,
    installLabel: String = stringResource(R.string.install),
    dismissLabel: String = stringResource(R.string.cancel),
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(painterResource(R.drawable.ic_term_download), contentDescription = null) },
        title = { Text(title, modifier = Modifier.fillMaxWidth(), textAlign = TextAlign.Center) },
        text = { Column(Modifier.verticalScroll(rememberScrollState())) {
            Text(message, style = MaterialTheme.typography.bodyMedium)
        } },
        confirmButton = {
            TextButton(onClick = onInstall, shapes = ButtonDefaults.shapes()) { Text(installLabel) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, shapes = ButtonDefaults.shapes()) { Text(dismissLabel) }
        },
    )
}
