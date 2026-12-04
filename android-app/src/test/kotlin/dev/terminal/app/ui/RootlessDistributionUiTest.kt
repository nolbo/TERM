package dev.terminal.app.ui

import dev.terminal.app.sessionShell
import org.junit.Assert.*
import org.junit.Test

class RootlessDistributionUiTest {
    @Test fun newDistributionsAreUnavailableUntilInstalledAndNeverUseNativeShell() {
        val choices = parseRuntimeChoices("{}")
        for (id in rootlessRuntimeIds) {
            assertFalse(choices.single { it.id == id }.available)
            assertEquals("/bin/bash", sessionShell(id))
        }
    }

    @Test fun installedButIncompleteEnvironmentIsReportedAsEnvironmentRequired() {
        val json = """{"ROOTLESS":{"state":"ENVIRONMENT_REQUIRED","installed":true,"available":false,"installable":true,"detail":"complete defaults"}}"""
        val choice = parseRuntimeChoices(json).single { it.id == "ROOTLESS" }
        assertTrue(choice.environmentRequired)
        assertTrue(choice.installable)
        assertFalse(choice.available)
    }

    @Test fun readinessAndDetailBelongToTheSelectedDistribution() {
        val json = """{"ROOTLESS":{"state":"READY","available":true,"detail":"Debian"},"ROOTLESS_UBUNTU":{"state":"CHECKING","available":false,"detail":"Ubuntu"},"ROOTLESS_ARCH":{"state":"ERROR","available":false,"detail":"Arch"}}"""
        val choices = parseRuntimeChoices(json)
        assertEquals("CHECKING", choices.single { it.id == "ROOTLESS_UBUNTU" }.state)
        assertEquals("Arch", choices.single { it.id == "ROOTLESS_ARCH" }.detail)
        assertTrue(choices.single { it.id == "ROOTLESS" }.available)
        assertFalse(choices.single { it.id == "ROOTLESS_ARCH" }.available)
    }
}
