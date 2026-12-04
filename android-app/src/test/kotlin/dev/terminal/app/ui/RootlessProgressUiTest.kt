package dev.terminal.app.ui

import org.junit.Assert.*
import org.junit.Test

class RootlessProgressUiTest {
    @Test fun reconnectSnapshotRetainsDistributionPhaseAndMeasuredProgress() {
        val json = """{"ROOTLESS_UBUNTU":{"state":"CHECKING","installed":true,"installable":true,"detail":"bash 설치",
          "progress":{"phase":"PACKAGE_INSTALL","label":"패키지 설치","detail":"bash 설치","fraction":0.42,
          "startedAtElapsedMs":1000,"updatedAtElapsedMs":5000}},"ROOTLESS_ARCH":{"state":"READY","available":true}}"""
        val choices = parseRuntimeChoices(json)
        val ubuntu = choices.single { it.id == "ROOTLESS_UBUNTU" }
        assertEquals("CHECKING", ubuntu.state)
        assertEquals("PACKAGE_INSTALL", ubuntu.progress!!.phase)
        assertEquals(.42f, ubuntu.progress.fraction)
        assertNull(choices.single { it.id == "ROOTLESS_ARCH" }.progress)
    }

    @Test fun unknownTotalsAndLegacyStatusesDoNotProduceFakePercentages() {
        val unknown = """{"ROOTLESS":{"state":"CHECKING","progress":{"phase":"EXTRACT","label":"압축 해제",
          "startedAtElapsedMs":100,"updatedAtElapsedMs":200,"fraction":200}}}"""
        assertNull(parseRuntimeChoices(unknown).single { it.id == "ROOTLESS" }.progress!!.fraction)
        assertNull(parseRuntimeChoices("""{"ROOTLESS":{"state":"CHECKING"}}""").single { it.id == "ROOTLESS" }.progress)
    }
}
