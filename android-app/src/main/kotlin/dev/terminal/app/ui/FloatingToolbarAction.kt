package dev.terminal.app.ui

import androidx.annotation.DrawableRes
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics

/**
 * Shadow of every floating toolbar (`expandedShadowElevation`): the same 3dp as the other floating
 * elements (session area, tab screen toolbar, back button), since Material's default draws none.
 */
internal val FloatingToolbarShadow = FloatingSessionShadow

/**
 * Icon-only action for a `HorizontalFloatingToolbar`: 48dp circular target, [label] as the
 * content description and as a tooltip on long-press/hover. [destructive] tints it `error`;
 * place destructive actions last, after [FloatingToolbarSeparator].
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun FloatingToolbarAction(
    label: String,
    @DrawableRes icon: Int,
    enabled: Boolean,
    onClick: () -> Unit,
    destructive: Boolean = false,
    iconSize: Dp = 24.dp,
    loading: Boolean = false,
) {
    // Material3 1.5.0-alpha27 can retain the anchor's merged disabled semantics after
    // its IconButton becomes enabled. Recreate the anchor when availability changes.
    key(enabled) {
        TooltipBox(
            positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Above),
            tooltip = {
                PlainTooltip(modifier = Modifier.semantics {
                    liveRegion = LiveRegionMode.Assertive
                    paneTitle = label
                }) { Text(label) }
            },
            state = rememberTooltipState(),
        ) {
            IconButton(
                onClick = onClick,
                enabled = enabled,
                modifier = Modifier.size(48.dp),
                shape = CircleShape,
                colors = if (destructive) IconButtonDefaults.iconButtonColors(contentColor = MaterialTheme.colorScheme.error)
                    else IconButtonDefaults.iconButtonColors(),
            ) {
                if (loading) {
                    CircularProgressIndicator(Modifier.size(24.dp).semantics { contentDescription = label }, strokeWidth = 2.dp)
                } else {
                    Icon(painterResource(icon), contentDescription = label, modifier = Modifier.size(iconSize))
                }
            }
        }
    }
}

/**
 * Separates destructive toolbar actions (e.g. Delete) from the others so they are not
 * adjacent-identical to Save. A 24dp `outlineVariant` divider with 4dp side spacing.
 */
@Composable
internal fun FloatingToolbarSeparator() {
    Box(Modifier.height(48.dp).padding(horizontal = 4.dp), contentAlignment = Alignment.Center) {
        VerticalDivider(Modifier.height(24.dp), color = MaterialTheme.colorScheme.outlineVariant)
    }
}
