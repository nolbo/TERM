package dev.terminal.runtime.lifecycle

import dev.terminal.runtime.R
import dev.terminal.runtime.runtimeText
import dev.terminal.runtime.api.RuntimeBackend
import dev.terminal.runtime.api.RuntimeState
import dev.terminal.runtime.avf.AvfBackend

internal data class AvfRuntimeAvailability(val available: Boolean, val detail: String)

/** Only the requested Environments' AVF owners contribute AVF readiness. */
internal fun avfRuntimeAvailability(
    storageOwners: Iterable<RuntimeBackend>,
): AvfRuntimeAvailability {
    val states = storageOwners.filterIsInstance<AvfBackend>()
        .map { it.observeState().value }
    if (states.any { it is RuntimeState.Ready }) {
        return AvfRuntimeAvailability(true, runtimeText(R.string.l10n_rt_avf_ready))
    }
    val pending = states.firstOrNull { it is RuntimeState.Preparing || it is RuntimeState.Booting }
    val state = pending ?: states.firstOrNull { it is RuntimeState.Failed } ?: states.firstOrNull()
    val detail = when (state) {
        RuntimeState.Preparing -> runtimeText(R.string.l10n_rt_avf_preparing)
        RuntimeState.Booting -> runtimeText(R.string.l10n_rt_avf_booting)
        RuntimeState.Stopping -> runtimeText(R.string.l10n_rt_avf_stopping)
        is RuntimeState.Failed -> state.reason
        else -> runtimeText(R.string.l10n_rt_avf_select_profile)
    }
    return AvfRuntimeAvailability(false, detail)
}
