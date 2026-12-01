package dev.terminal.app

import androidx.annotation.StringRes
import dev.terminal.runtime.rootless.RootlessEngine
import dev.terminal.runtime.session.SessionRuntime

/**
 * Runtime choices for a NEW Environment (profile editor, "새 실행환경 만들기"). "Userspace Linux (ue2)"
 * is Userspace Linux with the ue2 engine; it is offered only when Labs enables it and the build
 * includes the engine. Existing Environments never change engine.
 */
internal object NewEnvironmentRuntime {
    const val UE2 = "ROOTLESS_UE2"

    private val rootlessRuntimes = setOf(SessionRuntime.ROOTLESS, SessionRuntime.ROOTLESS_UBUNTU, SessionRuntime.ROOTLESS_ARCH)

    /** The Labs switch reveals the choice; a build without the engine never offers it. */
    fun ue2Available(labsEnabled: Boolean, engineIncluded: Boolean): Boolean = labsEnabled && engineIncluded

    /**
     * Android Native, Userspace Linux, [Userspace Linux (ue2)], [AVF Linux]. A draft that already
     * selected ue2 keeps the choice listed until the user changes it, even after Labs turns it off.
     */
    fun choices(hasAvfPrivileges: Boolean, ue2Available: Boolean, ue2Selected: Boolean = false): List<String> = buildList {
        add(SessionRuntime.NATIVE.wireName)
        add(SessionRuntime.ROOTLESS.wireName)
        if (ue2Available || ue2Selected) add(UE2)
        if (hasAvfPrivileges) add(SessionRuntime.AVF.wireName)
    }

    /** The radio value for the draft: every Rootless distribution is "Userspace Linux" or its ue2 variant. */
    fun selected(runtime: SessionRuntime, ue2Selected: Boolean): String = when {
        runtime in rootlessRuntimes && ue2Selected -> UE2
        runtime in rootlessRuntimes -> SessionRuntime.ROOTLESS.wireName
        else -> runtime.wireName
    }

    /** Choosing a value keeps the current Rootless distribution when the draft is already Rootless. */
    fun runtimeFor(choice: String, current: SessionRuntime): SessionRuntime = when (choice) {
        UE2, SessionRuntime.ROOTLESS.wireName -> if (current in rootlessRuntimes) current else SessionRuntime.ROOTLESS
        else -> SessionRuntime.valueOf(choice)
    }

    /** The engine recorded once, when the Environment is created; null is PRoot. */
    fun engine(runtime: SessionRuntime, ue2Selected: Boolean): String? =
        if (ue2Selected && runtime in rootlessRuntimes) RootlessEngine.UE2 else null

    @StringRes
    fun titleResource(choice: String): Int = when (choice) {
        UE2 -> R.string.runtime_rootless_ue2_title
        SessionRuntime.ROOTLESS.wireName -> R.string.runtime_rootless_title
        SessionRuntime.AVF.wireName -> R.string.runtime_avf_title
        else -> R.string.runtime_native_title
    }
}
