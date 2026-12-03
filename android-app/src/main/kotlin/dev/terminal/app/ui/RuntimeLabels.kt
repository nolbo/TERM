package dev.terminal.app.ui

import androidx.annotation.StringRes
import dev.terminal.app.R
import dev.terminal.runtime.rootless.RootlessEngine
import dev.terminal.runtime.session.EnvironmentRuntime
import dev.terminal.runtime.session.SessionRuntime

/**
 * The runtime name of an Environment wherever it is shown (environment list and details,
 * profile editor, new-session profiles). [defaultEngine] is the device's default engine for new
 * Userspace Linux Environments (RootlessEnginePolicy): Environments on that engine are plainly
 * "Userspace Linux" and the other engine is marked. On 4 KiB devices (ue2 default) PRoot
 * Environments are "Userspace Linux (PRoot)"; elsewhere ue2 Environments are "Userspace Linux (ue2)".
 */
@StringRes
internal fun environmentRuntimeTitleResource(runtime: EnvironmentRuntime, engine: String?, defaultEngine: String?): Int = when (runtime) {
    EnvironmentRuntime.NATIVE -> R.string.runtime_native_title
    EnvironmentRuntime.ROOTLESS -> rootlessRuntimeTitleResource(engine, defaultEngine)
    EnvironmentRuntime.AVF -> R.string.environment_runtime_avf
}

/** Same naming for a profile's runtime, using its Environment's engine when it is known. */
@StringRes
internal fun profileRuntimeTitleResource(runtime: SessionRuntime, engine: String?, defaultEngine: String?): Int = when (runtime) {
    SessionRuntime.NATIVE -> R.string.runtime_native_title
    SessionRuntime.AVF -> R.string.runtime_avf_title
    else -> rootlessRuntimeTitleResource(engine, defaultEngine)
}

/** The Userspace Linux name for one engine: unmarked for the device default, marked otherwise. */
@StringRes
internal fun rootlessRuntimeTitleResource(engine: String?, defaultEngine: String?): Int = when {
    engine == defaultEngine -> R.string.runtime_rootless_title
    engine == RootlessEngine.UE2 -> R.string.runtime_rootless_ue2_title
    else -> R.string.runtime_rootless_proot_title
}
