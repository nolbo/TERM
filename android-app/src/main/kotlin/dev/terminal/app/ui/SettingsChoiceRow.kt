@file:OptIn(androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)
package dev.terminal.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import dev.terminal.app.R

internal data class SettingsChoice(val label: String, val value: String)

/** Shared by language, terminal type and profile choices. Changes apply only on confirmation. */
@Composable
internal fun SettingsChoiceRow(title: String, supporting: String?, choices: List<SettingsChoice>,
    selected: String, selectedLabel: String? = null, confirmLabel: Int = R.string.save, onChange: (String) -> Unit) {
    var draft by rememberSaveable(selected) { mutableStateOf(selected) }
    var visible by rememberSaveable { mutableStateOf(false) }
    val label = choices.firstOrNull { it.value == selected }?.label ?: selectedLabel.orEmpty()
    SettingsValueListItem(title, supporting, label, onClick = { draft = selected; visible = true })
    if (visible) AlertDialog(
        onDismissRequest = { visible = false }, title = { Text(title) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()).selectableGroup()) {
                choices.forEach { choice ->
                    Row(Modifier.fillMaxWidth().selectable(selected = draft == choice.value,
                        role = Role.RadioButton, onClick = { draft = choice.value }).heightIn(min = 48.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(selected = draft == choice.value, onClick = null)
                        Spacer(Modifier.width(8.dp))
                        Text(choice.label)
                    }
                }
            }
        },
        confirmButton = { Button(onClick = { onChange(draft); visible = false },
            enabled = choices.any { it.value == draft }, shapes = ButtonDefaults.shapes()) {
            Text(stringResource(confirmLabel))
        } },
        dismissButton = { TextButton(onClick = { visible = false }, shapes = ButtonDefaults.shapes()) {
            Text(stringResource(R.string.cancel))
        } },
    )
}

/** Trailing values never take more than this, nor more than [SettingsTrailingValueFraction] of the row. */
internal val SettingsTrailingValueMaxWidth = 160.dp
internal const val SettingsTrailingValueFraction = 0.4f

/**
 * True when a value of [valueWidth] does not fit the trailing slot of a row [rowWidth] wide
 * (both in px) and should be shown under the title instead.
 */
internal fun settingsValueBelowTitle(valueWidth: Float, rowWidth: Float, maxTrailingWidth: Float): Boolean =
    valueWidth > minOf(maxTrailingWidth, rowWidth * SettingsTrailingValueFraction)

/**
 * Settings row with a current value. Short values sit at the end in `labelLarge`; a value too
 * wide for the capped trailing slot (long text, narrow screen, large font) moves under the
 * title and description so it never squeezes them. [onClick] null makes a read-only row.
 */
@Composable
internal fun SettingsValueListItem(title: String, supporting: String?, value: String, onClick: (() -> Unit)? = null,
    enabled: Boolean = true, leadingContent: (@Composable () -> Unit)? = null) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val measurer = rememberTextMeasurer()
        val style = MaterialTheme.typography.labelLarge
        val density = LocalDensity.current
        val rowWidth = constraints.maxWidth.toFloat()
        val below = remember(value, style, rowWidth, density) {
            value.isNotEmpty() && settingsValueBelowTitle(
                measurer.measure(value, style, maxLines = 1, softWrap = false).size.width.toFloat(),
                rowWidth, with(density) { SettingsTrailingValueMaxWidth.toPx() })
        }
        val supportingContent: (@Composable () -> Unit)? = when {
            below -> { {
                Column {
                    supporting?.let { Text(it) }
                    Text(value, style = style)
                }
            } }
            supporting != null -> { { Text(supporting) } }
            else -> null
        }
        val trailingContent: (@Composable () -> Unit)? = if (below || value.isEmpty()) null else { {
            Text(value, style = style, modifier = Modifier.widthIn(max = SettingsTrailingValueMaxWidth))
        } }
        if (onClick != null) ListItem(onClick = onClick, enabled = enabled,
            supportingContent = supportingContent, trailingContent = trailingContent, leadingContent = leadingContent,
            verticalAlignment = Alignment.CenterVertically, shapes = terminalListItemShapes(),
            colors = terminalSettingsListItemColors(), modifier = Modifier.fillMaxWidth(),
        ) { Text(title) }
        else ListItem(supportingContent = supportingContent, trailingContent = trailingContent,
            leadingContent = leadingContent, verticalAlignment = Alignment.CenterVertically,
            colors = terminalSettingsListItemColors(), modifier = Modifier.fillMaxWidth().settingsItemSurface(),
        ) { Text(title) }
    }
}
