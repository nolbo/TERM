package dev.terminal.app.ui

import android.os.SystemClock
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.terminal.app.R
import kotlinx.coroutines.delay

/**
 * Renders a service-owned creation request, without a terminal renderer or input connection.
 * A preparing request shows its status, elapsed time and a cancel action; a failed request
 * shows the failure with Retry and Close.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun AvfSessionLaunchPane(
    session: SessionUi,
    startedAtElapsedMs: Long?,
    onCancel: () -> Unit,
    onRetry: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    BoxWithConstraints(modifier) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).heightIn(min = maxHeight)
                .padding(horizontal = 32.dp, vertical = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
        ) {
            val error = session.launchError
            if (error == null) {
                val loadingDescription = stringResource(R.string.avf_session_loading)
                TermLoadingIndicator(Modifier.size(64.dp).semantics { contentDescription = loadingDescription })
                Text(loadingDescription, style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                // Restored requests without a recorded start count from their first display.
                val fallbackStart = rememberSaveable(session.id) { SystemClock.elapsedRealtime() }
                val start = startedAtElapsedMs ?: fallbackStart
                var now by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
                LaunchedEffect(start) {
                    while (true) {
                        now = SystemClock.elapsedRealtime()
                        delay(1000)
                    }
                }
                val seconds = ((now - start).coerceAtLeast(0) / 1000).toInt()
                Text(stringResource(R.string.rootless_elapsed, seconds / 60, seconds % 60),
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                OutlinedButton(onClick = onCancel, shapes = ButtonDefaults.shapes()) {
                    Text(stringResource(R.string.term_avf_launch_cancel))
                }
            } else {
                Text(stringResource(R.string.avf_session_start_failed), style = MaterialTheme.typography.titleMedium,
                    textAlign = TextAlign.Center, modifier = Modifier.semantics { heading() })
                Text(stringResource(R.string.term_avf_launch_failed_message), style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error, textAlign = TextAlign.Center)
                if (error.isNotBlank()) SelectionContainer {
                    Text(error, style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = onClose, shapes = ButtonDefaults.shapes()) { Text(stringResource(R.string.close)) }
                    Button(onClick = onRetry, shapes = ButtonDefaults.shapes(), enabled = session.launchSpec != null) {
                        Text(stringResource(R.string.retry))
                    }
                }
            }
        }
    }
}
