package dev.terminal.app.ui

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layout
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.terminal.app.R
import dev.terminal.runtime.lifecycle.RuntimeOperations

/** Non-blocking progress shown over a visible terminal, e.g. while the runtime reconnects. */
@Composable
internal fun TerminalStatusChip(text: String, modifier: Modifier = Modifier) {
    Surface(
        modifier.semantics { liveRegion = LiveRegionMode.Polite },
        shape = CircleShape,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        contentColor = MaterialTheme.colorScheme.onSurface,
        shadowElevation = 3.dp,
    ) {
        Row(Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            CircularProgressIndicator(Modifier.size(16.dp), color = TerminalStatusBlue, strokeWidth = 2.dp)
            Text(text, style = MaterialTheme.typography.labelLarge)
        }
    }
}

/**
 * Wraps the toolbar sheet so overlays can stay above it. Reports the sheet's measured height
 * (its visible part, including the navigation bar) and forwards the sheet's terminal inset to
 * [TerminalToolbarLayout] unchanged.
 */
@Composable
internal fun ToolbarHeightReporter(onHeight: (Int) -> Unit, content: @Composable () -> Unit) {
    val childInset = remember { arrayOfNulls<ToolbarContentInset>(1) }
    val forwarded = remember { ToolbarContentInset { measured -> childInset[0]?.height?.invoke(measured) ?: measured } }
    val report by rememberUpdatedState(onHeight)
    Layout(content = content, modifier = forwarded) { measurables, constraints ->
        childInset[0] = measurables.firstNotNullOfOrNull { it.parentData as? ToolbarContentInset }
        val placeables = measurables.map { it.measure(constraints) }
        val width = placeables.maxOfOrNull { it.width } ?: constraints.minWidth
        val height = placeables.maxOfOrNull { it.height } ?: constraints.minHeight
        layout(width, height) {
            report(height)
            placeables.forEach { it.placeRelative(0, 0) }
        }
    }
}

/** Limits the content to the area above a bottom-anchored element of height [bottom] (pixels). */
internal fun Modifier.aboveBottomInset(bottom: () -> Int): Modifier = layout { measurable, constraints ->
    val height = (constraints.maxHeight - bottom()).coerceIn(0, constraints.maxHeight)
    val placeable = measurable.measure(constraints.copy(minHeight = minOf(constraints.minHeight, height), maxHeight = height))
    layout(placeable.width, constraints.maxHeight) { placeable.placeRelative(0, 0) }
}

/** What the session rename dialog submits. */
internal sealed interface SessionRenameRequest {
    data class Rename(val title: String) : SessionRenameRequest
    /** Drops the explicit name so the tab follows its automatic title again. */
    data object Reset : SessionRenameRequest
}

/** `null` when nothing valid can be submitted: an invalid name, or an empty name without an explicit one. */
internal fun sessionRenameRequest(draft: String, hasExplicitTitle: Boolean): SessionRenameRequest? =
    if (draft.isBlank()) SessionRenameRequest.Reset.takeIf { hasExplicitTitle }
    else validatedSessionTitle(draft)?.let { SessionRenameRequest.Rename(it) }

/** Why an environment's installation status could not be read before a launch. */
internal enum class ProfileStatusFailure { RuntimeDisconnected, EnvironmentMissing, Unknown }

/** The service rejects an unknown environment with an [IllegalArgumentException] across Binder. */
internal fun classifyProfileStatusFailure(failure: Throwable): ProfileStatusFailure = when {
    classifyFailure(failure) == UserFacingError.RuntimeDisconnected -> ProfileStatusFailure.RuntimeDisconnected
    failure is IllegalArgumentException -> ProfileStatusFailure.EnvironmentMissing
    else -> ProfileStatusFailure.Unknown
}

@StringRes
internal fun profileStatusFailureMessage(failure: ProfileStatusFailure): Int = when (failure) {
    ProfileStatusFailure.RuntimeDisconnected -> R.string.runtime_disconnected
    ProfileStatusFailure.EnvironmentMissing -> R.string.term_profile_environment_missing
    ProfileStatusFailure.Unknown -> R.string.term_profile_status_failed
}

private val RUNTIME_OPERATION_CODE = Regex("[A-Z][A-Z0-9_]*")

/**
 * Localized name for the leading code of `onOperationError`. Returns `null` when the service
 * already sent a readable operation name instead of a code.
 */
@StringRes
internal fun runtimeOperationLabel(code: String): Int? = when (code) {
    RuntimeOperations.SESSION_CREATE -> R.string.operation_session_create
    "ROOTLESS_SETUP" -> R.string.term_operation_rootless_setup
    "ROOTLESS_REMOVE" -> R.string.term_operation_rootless_remove
    else -> if (RUNTIME_OPERATION_CODE.matches(code)) R.string.term_operation_runtime else null
}
