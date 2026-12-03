package dev.terminal.app

import dev.terminal.runtime.rootless.RootlessEngine
import dev.terminal.runtime.session.Environment
import dev.terminal.runtime.session.EnvironmentDistribution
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

    // 4 KiB-page devices: ue2 is the default engine (RootlessEnginePolicy).
    private val ue2Default: String? = RootlessEngine.UE2
    private val proot = NewEnvironmentRuntime.PROOT

    @Test fun onUe2DefaultDevicesUserspaceLinuxIsUe2AndPRootIsAlwaysOfferedRightAfterIt() {
        for (labs in listOf(false, true)) {
            assertEquals(listOf("NATIVE", "ROOTLESS", proot),
                NewEnvironmentRuntime.choices(false, ue2Available = labs, defaultEngine = ue2Default))
            assertEquals(listOf("NATIVE", "ROOTLESS", proot, "AVF"),
                NewEnvironmentRuntime.choices(true, ue2Available = labs, ue2Selected = true, defaultEngine = ue2Default))
        }
        assertEquals(R.string.runtime_rootless_proot_title, NewEnvironmentRuntime.titleResource(proot))
        assertEquals(R.string.runtime_rootless_title, NewEnvironmentRuntime.titleResource("ROOTLESS"))
    }

    @Test fun aNewDraftStartsOnTheDeviceDefaultEngine() {
        assertTrue(NewEnvironmentRuntime.initialUe2(ue2Default))
        assertFalse(NewEnvironmentRuntime.initialUe2(null))
        assertEquals("ROOTLESS", NewEnvironmentRuntime.selected(SessionRuntime.ROOTLESS, NewEnvironmentRuntime.initialUe2(ue2Default), ue2Default))
        assertEquals("ROOTLESS", NewEnvironmentRuntime.selected(SessionRuntime.ROOTLESS, NewEnvironmentRuntime.initialUe2(null), null))
    }

    @Test fun onUe2DefaultDevicesEachChoiceCreatesItsEngine() {
        fun created(choice: String, current: SessionRuntime = SessionRuntime.NATIVE): Environment {
            val runtime = NewEnvironmentRuntime.runtimeFor(choice, current)
            val ue2Selected = NewEnvironmentRuntime.ue2After(choice, ue2Default)
            assertEquals(choice, NewEnvironmentRuntime.selected(runtime, ue2Selected, ue2Default))
            return Environment.create(runtime, "env", rootlessEngine = NewEnvironmentRuntime.engine(runtime, ue2Selected))
        }
        assertEquals(RootlessEngine.UE2, created("ROOTLESS").runtimeMetadata.engine)
        assertNull(created(proot).runtimeMetadata.engine)
        assertEquals(EnvironmentRuntime.ROOTLESS, created(proot).runtime)
        // The distribution is kept when switching engines.
        assertEquals(SessionRuntime.ROOTLESS_ARCH, NewEnvironmentRuntime.runtimeFor(proot, SessionRuntime.ROOTLESS_ARCH))
        assertEquals(EnvironmentDistribution.ARCH, created(proot, SessionRuntime.ROOTLESS_ARCH).distribution)
        assertEquals(EnvironmentRuntime.NATIVE, created("NATIVE").runtime)
        assertNull(created("NATIVE").runtimeMetadata.engine)
    }

    @Test fun elsewhereEachChoiceCreatesItsEngineAsBefore() {
        assertTrue(NewEnvironmentRuntime.ue2After(ue2, null))
        assertFalse(NewEnvironmentRuntime.ue2After("ROOTLESS", null))
        assertFalse(NewEnvironmentRuntime.ue2After("NATIVE", null))
        assertNull(NewEnvironmentRuntime.engine(SessionRuntime.ROOTLESS, NewEnvironmentRuntime.ue2After("ROOTLESS", null)))
        assertEquals(RootlessEngine.UE2, NewEnvironmentRuntime.engine(SessionRuntime.ROOTLESS_UBUNTU, NewEnvironmentRuntime.ue2After(ue2, null)))
        // Choosing Native and coming back returns "Userspace Linux" to the device default.
        assertTrue(NewEnvironmentRuntime.ue2After("NATIVE", ue2Default))
        assertTrue(NewEnvironmentRuntime.ue2After("ROOTLESS", ue2Default))
        assertFalse(NewEnvironmentRuntime.ue2After(proot, ue2Default))
    }
}
