package dev.terminal.runtime.avf.system

import java.io.File
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test

class AvfBootExperimentsTest {
    @Test fun defaultsAreTheProductConfigurationAndRemoveTheFile() {
        val dir = Files.createTempDirectory("avf-exp").toFile()
        try {
            assertEquals(AvfBootExperiments.Settings(), AvfBootExperiments.read(dir))
            val changed = AvfBootExperiments.Settings(debugLevelFull = true, autoMemoryBalloon = false)
            AvfBootExperiments.write(dir, changed)
            assertEquals(changed, AvfBootExperiments.read(dir))
            AvfBootExperiments.write(dir, AvfBootExperiments.Settings())
            assertFalse(File(dir, "avf-boot-experiments.properties").exists())
            assertFalse(AvfBootExperiments.read(dir).active)
        } finally { dir.deleteRecursively() }
    }

    @Test fun damagedFilesFallBackToTheProductConfiguration() {
        val dir = Files.createTempDirectory("avf-exp").toFile()
        try {
            File(dir, "avf-boot-experiments.properties").writeText("x".repeat(2048))
            assertEquals(AvfBootExperiments.Settings(), AvfBootExperiments.read(dir))
        } finally { dir.deleteRecursively() }
    }
}
