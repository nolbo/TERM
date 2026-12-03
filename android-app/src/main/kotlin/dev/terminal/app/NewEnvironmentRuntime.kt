package dev.terminal.app

import androidx.annotation.StringRes
import dev.terminal.runtime.rootless.RootlessEngine
import dev.terminal.runtime.session.SessionRuntime

/**
 * Runtime choices for a NEW Environment (profile editor, "새 실행환경 만들기"). "Userspace Linux"
 * creates an Environment on the device's default engine (`defaultEngine`, RootlessEnginePolicy:
 * ue2 on 4 KiB-page devices, otherwise PRoot). The other engine is a marked choice right after it:
 * "Userspace Linux (PRoot)" is always offered where ue2 is the default; "Userspace Linux (ue2)"
 * elsewhere only when Labs enables it and the build includes the engine. Existing Environments never
 * change engine.
 */
internal object NewEnvironmentRuntime {
    const val UE2 = "ROOTLESS_UE2"
    const val PROOT = "ROOTLESS_PROOT"

    private val rootlessRuntimes = setOf(SessionRuntime.ROOTLESS, SessionRuntime.ROOTLESS_UBUNTU, SessionRuntime.ROOTLESS_ARCH)

    /** The Labs switch reveals the choice; a build without the engine never offers it. */
    fun ue2Available(labsEnabled: Boolean, engineIncluded: Boolean): Boolean = labsEnabled && engineIncluded

    /** A new draft starts on the device's default engine. */
    fun initialUe2(defaultEngine: String?): Boolean = defaultEngine == RootlessEngine.UE2

    /**
     * Android Native, Userspace Linux, [Userspace Linux (PRoot) | Userspace Linux (ue2)], [AVF Linux].
     * Where PRoot is the default, a draft that already selected ue2 keeps the choice listed until the
     * user changes it, even after Labs turns it off.
     */
    fun choices(hasAvfPrivileges: Boolean, ue2Available: Boolean, ue2Selected: Boolean = false,
        defaultEngine: String? = null): List<String> = buildList {
        add(SessionRuntime.NATIVE.wireName)
        add(SessionRuntime.ROOTLESS.wireName)
        if (defaultEngine == RootlessEngine.UE2) add(PROOT)
        else if (ue2Available || ue2Selected) add(UE2)
        if (hasAvfPrivileges) add(SessionRuntime.AVF.wireName)
    }

    /** The radio value for the draft: every Rootless distribution is "Userspace Linux" or its marked variant. */
    fun selected(runtime: SessionRuntime, ue2Selected: Boolean, defaultEngine: String? = null): String = when {
        runtime !in rootlessRuntimes -> runtime.wireName
        ue2Selected == initialUe2(defaultEngine) -> SessionRuntime.ROOTLESS.wireName
        ue2Selected -> UE2
        else -> PROOT
    }

    /** The draft engine after choosing [choice]; "Userspace Linux" and non-Rootless choices return to the default. */
    fun ue2After(choice: String, defaultEngine: String? = null): Boolean = when (choice) {
        UE2 -> true
        PROOT -> false
        else -> initialUe2(defaultEngine)
    }

    /** Choosing a value keeps the current Rootless distribution when the draft is already Rootless. */
    fun runtimeFor(choice: String, current: SessionRuntime): SessionRuntime = when (choice) {
        UE2, PROOT, SessionRuntime.ROOTLESS.wireName -> if (current in rootlessRuntimes) current else SessionRuntime.ROOTLESS
        else -> SessionRuntime.valueOf(choice)
    }

    /** The engine recorded once, when the Environment is created; null is PRoot. */
    fun engine(runtime: SessionRuntime, ue2Selected: Boolean): String? =
        if (ue2Selected && runtime in rootlessRuntimes) RootlessEngine.UE2 else null

    @StringRes
    fun titleResource(choice: String): Int = when (choice) {
        UE2 -> R.string.runtime_rootless_ue2_title
        PROOT -> R.string.runtime_rootless_proot_title
        SessionRuntime.ROOTLESS.wireName -> R.string.runtime_rootless_title
        SessionRuntime.AVF.wireName -> R.string.runtime_avf_title
        else -> R.string.runtime_native_title
    }
}
