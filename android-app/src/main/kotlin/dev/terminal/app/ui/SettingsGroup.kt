package dev.terminal.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.annotation.StringRes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

internal val SettingsItemSpacing = 2.dp
internal val SettingsItemShape = RoundedCornerShape(4.dp)
internal val LocalSettingsGroup = staticCompositionLocalOf { false }

/** Transparent gaps separate row surfaces; clipping preserves the group's outer corners. */
@Composable
internal fun SettingsGroup(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    CompositionLocalProvider(LocalSettingsGroup provides true) {
        Column(modifier.fillMaxWidth().clip(MaterialTheme.shapes.extraLarge),
            verticalArrangement = Arrangement.spacedBy(SettingsItemSpacing), content = content)
    }
}

/**
 * Surface of settings rows and cards: surfaceContainer, one step above the page background so rows
 * stay distinct from it on the very dark TERM surfaces.
 */
internal val settingsItemColor: Color
    @Composable get() = MaterialTheme.colorScheme.surfaceContainer

@Composable
internal fun settingsItemContainerColor(): Color =
    if (LocalSettingsGroup.current) settingsItemColor else Color.Transparent

/** Read-only rows use the same surface without adding click semantics. */
@Composable
internal fun Modifier.settingsItemSurface(): Modifier = if (LocalSettingsGroup.current) {
    clip(SettingsItemShape).background(settingsItemColor)
} else this

/**
 * Section title above a [SettingsGroup]: `labelLarge` in `primary`, 16dp start and 8dp bottom
 * padding, exposed to accessibility services as a heading so screen readers can jump by section.
 */
@Composable
internal fun SettingsSectionTitle(text: String, modifier: Modifier = Modifier) {
    Text(text, modifier.padding(start = 16.dp, bottom = 8.dp).semantics { heading() },
        style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
}

@Composable
internal fun SettingsSectionTitle(@StringRes text: Int, modifier: Modifier = Modifier) =
    SettingsSectionTitle(stringResource(text), modifier)
