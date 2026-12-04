package dev.terminal.runtime.usb

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class UsbClientFileTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun oneFixedClientFileIsReplacedAndOldRandomFilesAreSwept() {
        val directory = temporary.newFolder()
        // Left by earlier builds whose :vmhost died before close().
        val stale = listOf(File(directory, "terminal-usb-123.py"), File(directory, "terminal-usb-456.py")).onEach { it.writeText("old") }
        val unrelated = File(directory, "terminal-usb.json").apply { writeText("keep") }
        val staleStage = File(directory, ".${UsbBroker.CLIENT_FILE}.1.tmp").apply { writeText("x"); setLastModified(0) }
        val freshStage = File(directory, ".${UsbBroker.CLIENT_FILE}.2.tmp").apply { writeText("in progress elsewhere") }

        val first = UsbBroker.installClientFile(directory) { it.write("v1".toByteArray()) }
        val second = UsbBroker.installClientFile(directory) { it.write("v2".toByteArray()) }

        assertEquals(File(directory, UsbBroker.CLIENT_FILE), first)
        assertEquals(first, second)
        assertEquals("v2", second.readText())
        assertTrue(second.canExecute())
        stale.forEach { assertFalse(it.exists()) }
        assertFalse(staleStage.exists())
        assertTrue(freshStage.exists())
        assertTrue(unrelated.exists())
        // Only the fixed file and the concurrent writer's fresh stage remain besides unrelated files.
        assertEquals(setOf(UsbBroker.CLIENT_FILE, freshStage.name, unrelated.name), directory.list()!!.toSet())
    }
}
