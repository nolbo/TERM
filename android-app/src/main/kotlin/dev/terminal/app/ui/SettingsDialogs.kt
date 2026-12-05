@file:OptIn(androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)

package dev.terminal.app.ui

import androidx.annotation.DrawableRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.AlertDialogDefaults
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.window.DialogProperties
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.terminal.app.R

/**
 * AlertDialog for typing a value. Its window keeps clear of the system bars and the keyboard, and the
 * [title] scrolls with [content] above the buttons, so the actions stay visible and tappable even when
 * the keyboard leaves little height (landscape); the focused field is scrolled into view.
 */
@Composable
internal fun TextEntryAlertDialog(
    onDismissRequest: () -> Unit,
    title: String,
    confirmButton: @Composable () -> Unit,
    dismissButton: @Composable (() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    AlertDialog(onDismissRequest = onDismissRequest, confirmButton = confirmButton, dismissButton = dismissButton,
        modifier = Modifier.windowInsetsPadding(WindowInsets.safeDrawing),
        properties = DialogProperties(decorFitsSystemWindows = false),
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(title, Modifier.padding(bottom = 16.dp).semantics { heading() },
                    color = AlertDialogDefaults.titleContentColor, style = MaterialTheme.typography.headlineSmall)
                content()
            }
        })
}

/**
 * The one confirmation for leaving an editor with unsaved changes. "버리기" leaves without
 * saving; "계속 편집", Back and an outside tap keep the draft. Keep its visibility in
 * `rememberSaveable` so it survives recreation.
 */
@Composable
internal fun DiscardChangesDialog(onDiscard: () -> Unit, onDismiss: () -> Unit, message: String? = null) {
    AlertDialog(onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.base_discard_title)) },
        text = { Text(message ?: stringResource(R.string.base_discard_message)) },
        confirmButton = {
            TextButton(onClick = onDiscard, shapes = ButtonDefaults.shapes(),
                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) {
                Text(stringResource(R.string.base_discard_confirm))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, shapes = ButtonDefaults.shapes()) { Text(stringResource(R.string.base_keep_editing)) }
        })
}

/**
 * Confirmation for a destructive action (delete, end session, uninstall...).
 *
 * [confirmLabel] names the action ("삭제", "세션 종료"), never a generic "확인". While
 * [inProgress] is true the confirm button shows progress, both buttons are disabled and
 * Back/outside taps are ignored; the caller closes the dialog on success and shows failures
 * on the page snackbar. [content] adds options (e.g. a checkbox) below [message].
 */
@Composable
internal fun DestructiveConfirmDialog(
    title: String,
    message: String,
    confirmLabel: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    inProgress: Boolean = false,
    confirmEnabled: Boolean = true,
    @DrawableRes icon: Int? = null,
    content: (@Composable ColumnScope.() -> Unit)? = null,
) {
    AlertDialog(onDismissRequest = { if (!inProgress) onDismiss() },
        icon = icon?.let { { Icon(painterResource(it), contentDescription = null) } },
        title = { Text(title) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(message)
                content?.invoke(this)
            }
        },
        confirmButton = {
            TextButton(onClick = onConfirm, enabled = confirmEnabled && !inProgress, shapes = ButtonDefaults.shapes(),
                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (inProgress) CircularProgressIndicator(Modifier.size(16.dp), color = LocalContentColor.current,
                        strokeWidth = 2.dp)
                    Text(confirmLabel)
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !inProgress, shapes = ButtonDefaults.shapes()) {
                Text(stringResource(R.string.cancel))
            }
        })
}
