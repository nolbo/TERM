@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)

package dev.terminal.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import dev.terminal.app.R

/**
 * The same field/draft interaction used by Profile settings, with a Boolean validator.
 * When the draft is invalid the field shows [hint] (or a generic message) as its error.
 * Prefer the `validate` overload to show a specific message.
 */
@Composable
internal fun SettingsTextRow(label: Int, value: String, singleLine: Boolean = true, hint: Int? = null,
    enabled: Boolean = true, valid: (String) -> Boolean = { true }, confirmLabel: Int = R.string.save,
    fontFamily: FontFamily? = null, keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    placeholder: String? = null, suffix: String? = null, valueMaxLines: Int = settingsValueMaxLines(singleLine),
    onChange: (String) -> Unit) {
    val invalid = hint?.let { stringResource(it) } ?: stringResource(R.string.base_invalid_value)
    SettingsTextRow(label, value, validate = { if (valid(it)) null else invalid }, singleLine = singleLine, hint = hint,
        enabled = enabled, confirmLabel = confirmLabel, fontFamily = fontFamily, keyboardOptions = keyboardOptions,
        placeholder = placeholder, suffix = suffix, valueMaxLines = valueMaxLines, onChange = onChange)
}

/**
 * A value row that opens [SettingsTextEntryDialog]. [validate] returns a localized error for an
 * invalid draft, or null. The row shows up to [valueMaxLines] lines of the current value.
 */
@Composable
internal fun SettingsTextRow(label: Int, value: String, validate: (String) -> String?, singleLine: Boolean = true,
    hint: Int? = null, enabled: Boolean = true, confirmLabel: Int = R.string.save, fontFamily: FontFamily? = null,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default, placeholder: String? = null, suffix: String? = null,
    valueMaxLines: Int = settingsValueMaxLines(singleLine), onChange: (String) -> Unit) {
    var visible by rememberSaveable { mutableStateOf(false) }
    val title = stringResource(label)
    ListItem(onClick = { visible = true }, enabled = enabled,
        supportingContent = { Text(value.ifBlank { stringResource(R.string.profile_not_set) },
            maxLines = valueMaxLines, overflow = TextOverflow.Ellipsis, fontFamily = fontFamily) },
        verticalAlignment = Alignment.CenterVertically, shapes = terminalListItemShapes(),
        colors = terminalSettingsListItemColors(), modifier = Modifier.fillMaxWidth(),
    ) { Text(title) }
    if (visible) SettingsTextEntryDialog(title = title, initial = value, onConfirm = { onChange(it); visible = false },
        onDismiss = { visible = false }, validate = validate, singleLine = singleLine,
        hint = hint?.let { stringResource(it) }, confirmLabel = stringResource(confirmLabel), confirmEnabled = enabled,
        fontFamily = fontFamily, keyboardOptions = keyboardOptions, placeholder = placeholder, suffix = suffix)
}

/** Single-line values wrap up to three lines and multi-line values up to six before ellipsizing. */
internal fun settingsValueMaxLines(singleLine: Boolean): Int = if (singleLine) 3 else 6

/**
 * Single-value entry dialog. The draft starts from [initial] with the cursor at the end, the field
 * is focused when the dialog opens, and draft/edited state survive recreation.
 *
 * [validate] returns a localized error (shown under the field once the user has edited it) or
 * null; [hint] is shown while the draft is valid or untouched. Confirm and the IME Done action
 * (single-line fields) submit only when the draft is valid. [label] defaults to [title].
 */
@Composable
internal fun SettingsTextEntryDialog(
    title: String,
    initial: String,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit,
    validate: (String) -> String? = { null },
    singleLine: Boolean = true,
    label: String = title,
    hint: String? = null,
    confirmLabel: String = stringResource(R.string.save),
    confirmEnabled: Boolean = true,
    fontFamily: FontFamily? = null,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    placeholder: String? = null,
    suffix: String? = null,
    preview: (@Composable (draft: String) -> Unit)? = null,
) {
    var draft by rememberSaveable(stateSaver = TextFieldValue.Saver) {
        mutableStateOf(TextFieldValue(initial, TextRange(initial.length)))
    }
    var edited by rememberSaveable { mutableStateOf(false) }
    val error = validate(draft.text)
    val canConfirm = confirmEnabled && error == null
    val submit = { if (canConfirm) onConfirm(draft.text) }
    val focusRequester = remember { FocusRequester() }
    val options = if (singleLine && (keyboardOptions.imeAction == ImeAction.Unspecified || keyboardOptions.imeAction == ImeAction.Default))
        keyboardOptions.copy(imeAction = ImeAction.Done) else keyboardOptions
    val showError = edited && error != null
    TextEntryAlertDialog(onDismissRequest = onDismiss, title = title,
        content = {
            OutlinedTextField(draft, { next -> if (next.text != draft.text) edited = true; draft = next },
                label = { Text(label) }, singleLine = singleLine, isError = showError,
                supportingText = (if (showError) error else hint)?.let { text -> { Text(text) } },
                placeholder = placeholder?.let { text -> { Text(text) } },
                suffix = suffix?.let { text -> { Text(text) } },
                keyboardOptions = options,
                keyboardActions = KeyboardActions(onDone = { submit() }),
                modifier = Modifier.fillMaxWidth().focusRequester(focusRequester),
                textStyle = LocalTextStyle.current.merge(TextStyle(fontFamily = fontFamily)))
            preview?.invoke(draft.text)
            LaunchedEffect(Unit) { focusRequester.requestFocus() }
        },
        confirmButton = { Button(onClick = submit, enabled = canConfirm, shapes = ButtonDefaults.shapes()) { Text(confirmLabel) } },
        dismissButton = { TextButton(onClick = onDismiss, shapes = ButtonDefaults.shapes()) { Text(stringResource(R.string.cancel)) } })
}

@Composable
internal fun SettingsDescription(text: String) {
    // Edit modes swap the page description: fade between the texts and resize smoothly.
    val effects = MaterialTheme.motionScheme.fastEffectsSpec<Float>()
    val spatial = MaterialTheme.motionScheme.defaultSpatialSpec<IntSize>()
    AnimatedContent(text, Modifier.fillMaxWidth(), transitionSpec = {
        fadeIn(effects) togetherWith fadeOut(effects) using SizeTransform(clip = false) { _, _ -> spatial }
    }, contentAlignment = Alignment.TopStart, label = "settingsDescription") { value ->
        Text(value, Modifier.padding(horizontal = 4.dp), style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** Trailing navigation chevron of settings rows: smaller than a row icon so it reads as a hint, not an action. */
@Composable
internal fun SettingsChevron(modifier: Modifier = Modifier) {
    Icon(painterResource(R.drawable.ic_term_chevron_right), contentDescription = null, modifier = modifier.size(SettingsChevronSize))
}

internal val SettingsChevronSize = 18.dp

@Composable
internal fun SettingsNavigationRow(title: String, supporting: String? = null, enabled: Boolean = true,
    leadingIcon: Int? = null, onClick: () -> Unit) {
    ListItem(onClick = onClick, enabled = enabled,
        supportingContent = supporting?.let { { Text(it) } },
        leadingContent = leadingIcon?.let { { Icon(painterResource(it), contentDescription = null) } },
        trailingContent = { SettingsChevron() },
        verticalAlignment = Alignment.CenterVertically, shapes = terminalListItemShapes(),
        colors = terminalSettingsListItemColors(), modifier = Modifier.fillMaxWidth()) { Text(title) }
}

/**
 * Persistent problem card (e.g. the edited item no longer exists). Operation failures (save,
 * delete, load) go to the page snackbar instead: `SettingsPageScaffold(snackbarMessage = ...)`.
 */
@Composable
internal fun SettingsOperationError(error: String?) {
    error?.let {
        Card(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.extraLarge,
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)) {
            Text(it, Modifier.padding(16.dp), color = MaterialTheme.colorScheme.onErrorContainer)
        }
    }
}

/**
 * Existing items use the Profile-style bottom toolbar; new items use the full-width Save action.
 * [error] is an operation failure shown once on the page snackbar; [onErrorShown] lets the caller
 * clear it so an identical later failure is shown again.
 *
 * An [immediate] page saves each change itself: it has no Save action and nothing to discard, so
 * its toolbar holds only Delete and Back leaves at once.
 */
@Composable
internal fun SettingsEditorPage(title: String, description: String, error: String?, saving: Boolean,
    newItem: Boolean, dirty: Boolean, canSave: Boolean, onBack: () -> Unit, onSave: () -> Unit,
    onDelete: (() -> Unit)? = null, reorder: SettingsEditorReorder? = null, onErrorShown: () -> Unit = {},
    immediate: Boolean = false, content: @Composable ColumnScope.() -> Unit) {
    var discard by rememberSaveable { mutableStateOf(false) }
    // Back always works: a save in progress is owned by the runtime and finishes without this page.
    val back = { if (!immediate && dirty && !saving) discard = true else onBack() }
    BackHandler(onBack = back)
    // Registered after the page handler: Back first leaves list edit mode.
    reorder?.let { dev.terminal.app.SettingsEditBackHandler(it.editing) { it.onEditingChange(false) } }
    val toolbar = !newItem && (!immediate || onDelete != null)
    SettingsPageScaffold(title, back, floatingActionButtonPosition = FabPosition.Center,
        snackbarMessage = error, onSnackbarMessageShown = onErrorShown,
        floatingActionButton = {
            if (toolbar) HorizontalFloatingToolbar(expanded = true, expandedShadowElevation = FloatingToolbarShadow) {
                if (!immediate) FloatingToolbarAction(stringResource(R.string.save), R.drawable.ic_term_save,
                    enabled = !saving && canSave, onClick = onSave)
                // Destructive actions come last, after a separator.
                if (!newItem) onDelete?.let { remove ->
                    if (!immediate) FloatingToolbarSeparator()
                    FloatingToolbarAction(stringResource(R.string.delete), R.drawable.ic_term_delete,
                        enabled = !saving, destructive = true, onClick = remove)
                }
            }
        }) { padding ->
        // Scrolled content reserves the floating toolbar so rows stay visible around it.
        Column(Modifier.fillMaxSize().padding(padding.scrollViewport())
            .onGloballyPositioned { coordinates -> reorder?.onViewport?.invoke(coordinates.boundsInRoot()) }
            .verticalScroll(reorder?.scroll ?: rememberScrollState())
            .padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 16.dp + LocalSettingsToolbarInset.current),
            verticalArrangement = Arrangement.spacedBy(20.dp)) {
            SettingsDescription(description)
            content()
            if (newItem) Button(onClick = onSave, enabled = !saving && canSave,
                modifier = Modifier.fillMaxWidth(), shapes = ButtonDefaults.shapes()) { Text(stringResource(R.string.save)) }
        }
    }
    if (discard) DiscardChangesDialog(onDiscard = { discard = false; onBack() }, onDismiss = { discard = false })
}

/**
 * Optional list edit mode inside an editor page. The list toggles it with [dev.terminal.app.SettingsListEditButton]
 * in its section title; the page lets Back leave edit mode first and shares the scroll for drag auto-scroll.
 */
internal class SettingsEditorReorder(val editing: Boolean, val onEditingChange: (Boolean) -> Unit,
    val scroll: ScrollState, val onViewport: (Rect) -> Unit)
