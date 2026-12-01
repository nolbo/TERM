package dev.terminal.app.ui

import androidx.annotation.StringRes
import dev.terminal.app.R
import dev.terminal.runtime.rootless.RootlessEngine
import dev.terminal.runtime.session.EnvironmentRuntime
import dev.terminal.runtime.session.SessionRuntime

/**
 * The runtime name of an Environment wherever it is shown (environment list and details,
 * profile editor, new-session profiles). A Rootless Environment recorded for the ue2 engine is
 * "Userspace Linux (ue2)"; every other Rootless Environment (PRoot) stays "Userspace Linux".
 */
@StringRes
internal fun environmentRuntimeTitleResource(runtime: EnvironmentRuntime, engine: String?): Int = when (runtime) {
    EnvironmentRuntime.NATIVE -> R.string.runtime_native_title
    EnvironmentRuntime.ROOTLESS -> rootlessRuntimeTitleResource(engine)
    EnvironmentRuntime.AVF -> R.string.environment_runtime_avf
}

/** Same naming for a profile's runtime, using its Environment's engine when it is known. */
@StringRes
internal fun profileRuntimeTitleResource(runtime: SessionRuntime, engine: String?): Int = when (runtime) {
    SessionRuntime.NATIVE -> R.string.runtime_native_title
    SessionRuntime.AVF -> R.string.runtime_avf_title
    else -> rootlessRuntimeTitleResource(engine)
}

@StringRes
private fun rootlessRuntimeTitleResource(engine: String?): Int =
    if (engine == RootlessEngine.UE2) R.string.runtime_rootless_ue2_title else R.string.runtime_rootless_title
