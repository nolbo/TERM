package dev.terminal.app.ui

import dev.terminal.app.R
import dev.terminal.runtime.rootless.RootlessEngine
import dev.terminal.runtime.session.Environment
import dev.terminal.runtime.session.EnvironmentRuntime
import dev.terminal.runtime.session.SessionRuntime
import org.junit.Assert.assertEquals
import org.junit.Test

class RuntimeLabelsTest {
    private val ue2Default: String? = RootlessEngine.UE2 // 4 KiB-page device
    private val prootDefault: String? = null // every other page size

    private fun label(environment: Environment, defaultEngine: String? = prootDefault) =
        environmentRuntimeTitleResource(environment.runtime, environment.runtimeMetadata.engine, defaultEngine)

    @Test fun ue2EnvironmentsAreNamedApartFromPRootEnvironments() {
        assertEquals(R.string.runtime_rootless_title, label(Environment.create(SessionRuntime.ROOTLESS, "PRoot")))
        assertEquals(R.string.runtime_rootless_ue2_title,
            label(Environment.create(SessionRuntime.ROOTLESS_ARCH, "ue2", rootlessEngine = RootlessEngine.UE2)))
        assertEquals(R.string.runtime_native_title, label(Environment.create(SessionRuntime.NATIVE, "Native")))
        assertEquals(R.string.environment_runtime_avf, label(Environment.create(SessionRuntime.AVF, "AVF")))
    }

    @Test fun profilesUseTheirEnvironmentEngine() {
        assertEquals(R.string.runtime_rootless_ue2_title, profileRuntimeTitleResource(SessionRuntime.ROOTLESS, RootlessEngine.UE2, prootDefault))
        assertEquals(R.string.runtime_rootless_title, profileRuntimeTitleResource(SessionRuntime.ROOTLESS_UBUNTU, null, prootDefault))
        assertEquals(R.string.runtime_avf_title, profileRuntimeTitleResource(SessionRuntime.AVF, null, prootDefault))
        assertEquals(R.string.runtime_native_title, profileRuntimeTitleResource(SessionRuntime.NATIVE, null, prootDefault))
        assertEquals(R.string.runtime_rootless_title, environmentRuntimeTitleResource(EnvironmentRuntime.ROOTLESS, null, prootDefault))
    }

    @Test fun onUe2DefaultDevicesPRootIsTheMarkedEngine() {
        assertEquals(R.string.runtime_rootless_proot_title, label(Environment.create(SessionRuntime.ROOTLESS, "PRoot"), ue2Default))
        assertEquals(R.string.runtime_rootless_title,
            label(Environment.create(SessionRuntime.ROOTLESS_UBUNTU, "ue2", rootlessEngine = RootlessEngine.UE2), ue2Default))
        assertEquals(R.string.runtime_rootless_proot_title, profileRuntimeTitleResource(SessionRuntime.ROOTLESS_ARCH, null, ue2Default))
        assertEquals(R.string.runtime_rootless_title, profileRuntimeTitleResource(SessionRuntime.ROOTLESS, RootlessEngine.UE2, ue2Default))
        // Native and AVF names never depend on the engine policy.
        assertEquals(R.string.runtime_native_title, label(Environment.create(SessionRuntime.NATIVE, "Native"), ue2Default))
        assertEquals(R.string.environment_runtime_avf, label(Environment.create(SessionRuntime.AVF, "AVF"), ue2Default))
        assertEquals(R.string.runtime_avf_title, profileRuntimeTitleResource(SessionRuntime.AVF, null, ue2Default))
    }
}
