package dev.terminal.app.ui

import dev.terminal.app.R
import dev.terminal.runtime.rootless.RootlessEngine
import dev.terminal.runtime.session.Environment
import dev.terminal.runtime.session.EnvironmentRuntime
import dev.terminal.runtime.session.SessionRuntime
import org.junit.Assert.assertEquals
import org.junit.Test

class RuntimeLabelsTest {
    private fun label(environment: Environment) =
        environmentRuntimeTitleResource(environment.runtime, environment.runtimeMetadata.engine)

    @Test fun ue2EnvironmentsAreNamedApartFromPRootEnvironments() {
        assertEquals(R.string.runtime_rootless_title, label(Environment.create(SessionRuntime.ROOTLESS, "PRoot")))
        assertEquals(R.string.runtime_rootless_ue2_title,
            label(Environment.create(SessionRuntime.ROOTLESS_ARCH, "ue2", rootlessEngine = RootlessEngine.UE2)))
        assertEquals(R.string.runtime_native_title, label(Environment.create(SessionRuntime.NATIVE, "Native")))
        assertEquals(R.string.environment_runtime_avf, label(Environment.create(SessionRuntime.AVF, "AVF")))
    }

    @Test fun profilesUseTheirEnvironmentEngine() {
        assertEquals(R.string.runtime_rootless_ue2_title, profileRuntimeTitleResource(SessionRuntime.ROOTLESS, RootlessEngine.UE2))
        assertEquals(R.string.runtime_rootless_title, profileRuntimeTitleResource(SessionRuntime.ROOTLESS_UBUNTU, null))
        assertEquals(R.string.runtime_avf_title, profileRuntimeTitleResource(SessionRuntime.AVF, null))
        assertEquals(R.string.runtime_native_title, profileRuntimeTitleResource(SessionRuntime.NATIVE, null))
        assertEquals(R.string.runtime_rootless_title, environmentRuntimeTitleResource(EnvironmentRuntime.ROOTLESS, null))
    }
}
