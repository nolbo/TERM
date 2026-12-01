package dev.terminal.app

import dev.terminal.runtime.rootless.RootlessEngine
import dev.terminal.runtime.session.Environment
import dev.terminal.runtime.session.EnvironmentRuntime
import dev.terminal.runtime.session.SessionRuntime
import org.junit.Assert.*
import org.junit.Test

class NewEnvironmentRuntimeTest {
    private val ue2 = NewEnvironmentRuntime.UE2

    @Test fun ue2ChoiceNeedsTheLabsSwitchAndTheEngineInTheBuild() {
        assertFalse(NewEnvironmentRuntime.ue2Available(labsEnabled = false, engineIncluded = true))
        assertFalse(NewEnvironmentRuntime.ue2Available(labsEnabled = true, engineIncluded = false))
        assertTrue(NewEnvironmentRuntime.ue2Available(labsEnabled = true, engineIncluded = true))
    }

    @Test fun choicesWithoutLabsHaveNoUe2() {
        assertEquals(listOf("NATIVE", "ROOTLESS"), NewEnvironmentRuntime.choices(hasAvfPrivileges = false, ue2Available = false))
        assertEquals(listOf("NATIVE", "ROOTLESS", "AVF"), NewEnvironmentRuntime.choices(hasAvfPrivileges = true, ue2Available = false))
    }

    @Test fun choicesWithLabsPlaceUe2RightAfterUserspaceLinux() {
        assertEquals(listOf("NATIVE", "ROOTLESS", ue2), NewEnvironmentRuntime.choices(false, ue2Available = true))
        assertEquals(listOf("NATIVE", "ROOTLESS", ue2, "AVF"), NewEnvironmentRuntime.choices(true, ue2Available = true))
        assertEquals(R.string.runtime_rootless_ue2_title, NewEnvironmentRuntime.titleResource(ue2))
        assertEquals(R.string.runtime_rootless_title, NewEnvironmentRuntime.titleResource("ROOTLESS"))
    }

    @Test fun aDraftOnUe2KeepsItsChoiceAfterLabsIsTurnedOff() {
        assertEquals(listOf("NATIVE", "ROOTLESS", ue2), NewEnvironmentRuntime.choices(false, ue2Available = false, ue2Selected = true))
        assertEquals(ue2, NewEnvironmentRuntime.selected(SessionRuntime.ROOTLESS_UBUNTU, ue2Selected = true))
        assertEquals("ROOTLESS", NewEnvironmentRuntime.selected(SessionRuntime.ROOTLESS_ARCH, ue2Selected = false))
        assertEquals("NATIVE", NewEnvironmentRuntime.selected(SessionRuntime.NATIVE, ue2Selected = true))
    }

    @Test fun ue2BehavesLikeUserspaceLinuxAndKeepsTheDistribution() {
        assertEquals(SessionRuntime.ROOTLESS, NewEnvironmentRuntime.runtimeFor(ue2, SessionRuntime.NATIVE))
        assertEquals(SessionRuntime.ROOTLESS_ARCH, NewEnvironmentRuntime.runtimeFor(ue2, SessionRuntime.ROOTLESS_ARCH))
        assertEquals(SessionRuntime.ROOTLESS_UBUNTU, NewEnvironmentRuntime.runtimeFor("ROOTLESS", SessionRuntime.ROOTLESS_UBUNTU))
        assertEquals(SessionRuntime.AVF, NewEnvironmentRuntime.runtimeFor("AVF", SessionRuntime.ROOTLESS))
    }

    @Test fun choosingUe2CreatesARootlessEnvironmentRecordedForUe2() {
        for (runtime in listOf(SessionRuntime.ROOTLESS, SessionRuntime.ROOTLESS_UBUNTU, SessionRuntime.ROOTLESS_ARCH)) {
            val engine = NewEnvironmentRuntime.engine(runtime, ue2Selected = true)
            assertEquals(RootlessEngine.UE2, engine)
            val environment = Environment.create(runtime, "env-ue2", rootlessEngine = engine)
            assertEquals(EnvironmentRuntime.ROOTLESS, environment.runtime)
            assertEquals(RootlessEngine.UE2, environment.runtimeMetadata.engine)
            assertNull(NewEnvironmentRuntime.engine(runtime, ue2Selected = false))
        }
        // A stale draft flag never gives a non-Rootless Environment an engine.
        assertNull(NewEnvironmentRuntime.engine(SessionRuntime.NATIVE, ue2Selected = true))
        assertNull(NewEnvironmentRuntime.engine(SessionRuntime.AVF, ue2Selected = true))
    }
}
