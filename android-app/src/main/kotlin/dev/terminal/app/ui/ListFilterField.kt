@file:OptIn(androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)

package dev.terminal.app.ui

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import dev.terminal.app.R

/** Lists longer than this get a filter field (profile list). */
internal const val LIST_FILTER_THRESHOLD = 8

/**
 * True when [query] is blank or every whitespace-separated term occurs in one of [texts],
 * ignoring case. Used to filter long lists by their visible labels.
 */
internal fun matchesListFilter(query: String, vararg texts: String?): Boolean {
    val terms = query.trim().split(Regex("\\s+")).filter(String::isNotEmpty)
    if (terms.isEmpty()) return true
    val haystack = texts.filterNotNull()
    return terms.all { term -> haystack.any { it.contains(term, ignoreCase = true) } }
}

/**
 * Search-style filter field matching the settings home search: pill shape, search icon and a clear button.
 * [containerColor] must differ from the surface behind it: pages use surfaceContainerHigh, while dialogs
 * (whose own container is surfaceContainerHigh) pass [ListFilterFieldInDialogColor].
 */
@Composable
internal fun ListFilterField(query: String, onQueryChange: (String) -> Unit, placeholder: String,
    modifier: Modifier = Modifier, containerColor: Color = MaterialTheme.colorScheme.surfaceContainerHigh) {
    val focusManager = LocalFocusManager.current
    TextField(
        value = query,
        onValueChange = onQueryChange,
        modifier = modifier.fillMaxWidth(),
        singleLine = true,
        shape = CircleShape,
        placeholder = { Text(placeholder) },
        leadingIcon = { Icon(painterResource(R.drawable.ic_term_search), contentDescription = null) },
        trailingIcon = {
            if (query.isNotEmpty()) {
                IconButton(onClick = { onQueryChange("") }, shapes = IconButtonDefaults.shapes()) {
                    Icon(painterResource(R.drawable.ic_term_close), stringResource(R.string.settings_search_clear))
                }
            }
        },
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(onSearch = { focusManager.clearFocus() }),
        colors = TextFieldDefaults.colors(
            focusedContainerColor = containerColor,
            unfocusedContainerColor = containerColor,
            focusedIndicatorColor = Color.Transparent,
            unfocusedIndicatorColor = Color.Transparent,
        ),
    )
}

/** Filter field container inside a dialog: one step above the dialog's surfaceContainerHigh. */
internal val ListFilterFieldInDialogColor: Color
    @Composable get() = MaterialTheme.colorScheme.surfaceContainerHighest
