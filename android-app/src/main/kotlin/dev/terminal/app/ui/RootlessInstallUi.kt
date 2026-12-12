package dev.terminal.app.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import dev.terminal.app.R

@Composable
internal fun RootlessInstallProgress(
    title: String?,
    status: String,
    detail: String,
    running: Boolean,
    progress: RootlessProgressUi?,
    error: String? = null,
    onCancelInstall: (() -> Unit)? = null,
    cancelling: Boolean = false,
    cancelled: Boolean = false,
    onRetry: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
    onDismiss: (() -> Unit)? = null,
    reportId: String? = null,
) {
    val wasCancelled = cancelled || progress?.phase == "CANCELLED"
    val active = running && error == null && !wasCancelled
    InstallationProgress(
        title = title,
        status = when {
            active && cancelling -> stringResource(R.string.install_cancelling)
            wasCancelled -> stringResource(R.string.install_cancelled)
            error != null -> stringResource(R.string.rootless_install_failed)
            else -> status
        },
        detail = detail,
        active = active,
        progress = progress,
        note = when {
            active && onDismiss != null -> stringResource(R.string.install_background_note)
            active -> stringResource(R.string.rootless_setup_description) + "\n\n" + stringResource(R.string.rootless_install_note)
            wasCancelled -> stringResource(R.string.rootless_install_cancelled_note)
            error != null -> stringResource(R.string.rootless_install_note)
            progress?.phase == "READY" -> stringResource(R.string.rootless_install_complete_note)
            else -> stringResource(R.string.rootless_install_note)
        },
        error = error,
        onCancel = onCancelInstall,
        cancelling = cancelling,
        onRetry = onRetry?.takeIf { error != null || wasCancelled },
        modifier = modifier,
        onDismiss = onDismiss,
        reportId = reportId,
    )
}
