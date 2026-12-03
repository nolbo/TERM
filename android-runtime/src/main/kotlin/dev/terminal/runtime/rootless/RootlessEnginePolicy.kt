package dev.terminal.runtime.rootless

import android.system.Os
import android.system.OsConstants

/**
 * Which engine a NEW Userspace Linux Environment gets by default on this device. ue2 is the
 * default only on 4 KiB-page devices, where it has been checked on a real device; every other
 * page size (16 KiB, ...) keeps PRoot and offers ue2 through Labs. The policy only chooses for
 * Environments that do not exist yet: an Environment's recorded engine never changes.
 */
object RootlessEnginePolicy {
    const val UE2_DEFAULT_PAGE_SIZE = 4096L

    /** [RootlessEngine.UE2] or null (PRoot). A build without the ue2 payload always defaults to PRoot. */
    fun defaultEngine(pageSize: Long, ue2Included: Boolean): String? =
        if (ue2Included && pageSize == UE2_DEFAULT_PAGE_SIZE) RootlessEngine.UE2 else null

    /** The running kernel's page size, or 0 when it cannot be read (JVM unit tests), which means PRoot. */
    fun devicePageSize(): Long = runCatching { Os.sysconf(OsConstants._SC_PAGESIZE) }.getOrDefault(0L)

    /** This device's default engine for new Userspace Linux Environments. */
    val deviceDefaultEngine: String? by lazy {
        defaultEngine(devicePageSize(), dev.terminal.runtime.BuildConfig.ROOTLESS_ENGINE_V2)
    }
}
