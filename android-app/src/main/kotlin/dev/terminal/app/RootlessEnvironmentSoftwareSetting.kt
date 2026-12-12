@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)
package dev.terminal.app

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import dev.terminal.app.ui.RootlessInstallProgress
import dev.terminal.app.ui.parseRootlessProgress
import dev.terminal.app.ui.settingsItemSurface
import dev.terminal.app.ui.terminalSettingsListItemColors
import org.json.JSONObject

/** The status and actions belong to this environment, independently of terminal sessions. */
@Composable internal fun RootlessEnvironmentSoftwareSetting(status: JSONObject?, enabled: Boolean,
    onInstall: () -> Unit, onRemove: () -> Unit, onCancelInstall: () -> Unit = {}, cancelling: Boolean = false) {
    val busy = status?.optBoolean("busy") == true
    val state = status?.optString("state").orEmpty()
    val failedOrCancelled = state == "ERROR" || state == "CANCELLED"
    val installed = status?.optBoolean("installed") == true
    EnvironmentSection(R.string.environment_distribution_installation) {
        // One status row: installation and readiness, with the service's explanation below.
        val detail = status?.optString("detail").orEmpty().takeIf { it.isNotBlank() && !busy && !failedOrCancelled }
        ListItem(modifier = Modifier.settingsItemSurface(), colors = terminalSettingsListItemColors(),
            supportingContent = { Column {
                Text(stringResource(when {
                    status == null || state == "CHECKING" -> R.string.rootless_checking
                    state == "READY" -> R.string.rootless_ready
                    state == "ENVIRONMENT_REQUIRED" -> R.string.rootless_environment_required
                    installed -> R.string.avf_image_installed
                    else -> R.string.avf_image_not_installed
                }))
                detail?.let { Text(it) }
            } }) { Text(stringResource(R.string.environment_software_status)) }
        if (status != null && (busy || failedOrCancelled)) {
            val progress = parseRootlessProgress(status)
            RootlessInstallProgress(title = stringResource(R.string.environment_distribution_installation),
                status = progress?.label ?: stringResource(when (state) {
                    "ERROR" -> R.string.rootless_install_failed
                    "CANCELLED" -> R.string.install_cancelled
                    else -> R.string.rootless_checking
                }), detail = status.optString("detail"), running = busy,
                progress = progress, error = status.optString("detail").takeIf { state == "ERROR" },
                onCancelInstall = onCancelInstall.takeIf { status.optBoolean("canCancel") || status.optBoolean("cancelling") },
                cancelling = cancelling || status.optBoolean("cancelling"), cancelled = state == "CANCELLED",
                reportId = status.optString("reportId").takeIf { state == "ERROR" && it.isNotBlank() })
        }
        EnvironmentActionSetting(
            title = when {
                failedOrCancelled -> R.string.retry
                installed -> R.string.rootless_complete_environment
                else -> R.string.environment_distribution_install
            },
            icon = if (failedOrCancelled || installed) R.drawable.ic_term_refresh else R.drawable.ic_term_download,
            supporting = if (installed) R.string.rootless_complete_environment_support else null,
            enabled = enabled && status?.optBoolean("canInstall") == true, onClick = onInstall)
        // Nothing to remove before an installation leaves files, as in the AVF image section.
        if (status?.optBoolean("hasData") == true || installed) {
            val canRemove = enabled && status?.optBoolean("canRemove") == true
            EnvironmentActionSetting(R.string.environment_distribution_remove, R.drawable.ic_term_delete,
                enabled = canRemove, supporting = if (canRemove) R.string.environment_distribution_remove_summary
                    else R.string.environment_software_protected, destructive = true, onClick = onRemove)
        }
    }
}
