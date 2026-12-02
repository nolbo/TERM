package dev.terminal.runtime.rootless

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RootlessInstallTimelineTest {
    @Test fun phasesAreTimedFromTheirFirstReportToTheNextPhase() {
        var now = 0L
        val timeline = RootlessInstallTimeline { now }
        timeline.record(RootlessPhase.EXECUTABLE)
        assertFalse(timeline.installedSomething())
        now = 500; timeline.record(RootlessPhase.DOWNLOAD)
        now = 1_500; timeline.record(RootlessPhase.DOWNLOAD) // a progress update, same phase
        now = 12_500; timeline.record(RootlessPhase.EXTRACT)
        now = 20_000; timeline.record(RootlessPhase.PACKAGE_INSTALL)
        assertTrue(timeline.installedSomething())
        assertEquals("# 1700000000 engine=ue2\nEXECUTABLE 0.5\nDOWNLOAD 12.0\nEXTRACT 7.5\nPACKAGE_INSTALL 10.0\nTOTAL 30.0\n",
            timeline.entry("ue2", 1_700_000_000_000L, end = 30_000))
        timeline.reset()
        assertFalse(timeline.installedSomething())
    }

    @Test fun entriesAreAppendedOnlyToAnOrdinaryFileInTheStateDirectory() {
        val rootfs = Files.createTempDirectory("rootfs").toFile()
        val timeline = RootlessInstallTimeline { 0 }
        timeline.write(rootfs, "a\n") // no state directory yet: nothing is created
        assertFalse(File(rootfs, RootlessInstallTimeline.FILE).exists())
        File(rootfs, RootlessInstallTimeline.FILE).parentFile!!.mkdirs()
        timeline.write(rootfs, "a\n"); timeline.write(rootfs, "b\n")
        assertEquals("a\nb\n", File(rootfs, RootlessInstallTimeline.FILE).readText())
        // A symbolic link a guest left in its place is not followed.
        val target = File(rootfs, "elsewhere").apply { writeText("x") }
        File(rootfs, RootlessInstallTimeline.FILE).delete()
        Files.createSymbolicLink(File(rootfs, RootlessInstallTimeline.FILE).toPath(), target.toPath())
        timeline.write(rootfs, "c\n")
        assertEquals("x", target.readText())
    }
}
