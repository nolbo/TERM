package dev.terminal.app

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.*
import org.junit.Test

class BugreportAvfExtractorTest {
    private fun zip(vararg entries: Pair<String, String>): ByteArrayInputStream {
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { zip ->
            for ((name, text) in entries) { zip.putNextEntry(ZipEntry(name)); zip.write(text.toByteArray()); zip.closeEntry() }
        }
        return ByteArrayInputStream(bytes.toByteArray())
    }

    @Test fun keepsOnlyVirtualizationLinesWithTheirLogSection() {
        val report = listOf("== dumpstate", "------ SYSTEM LOG (logcat -v threadtime) ------",
            "12-11 19:40:15.500  1234  1234 I ActivityManager: Start proc for user account@example.com",
            "12-11 19:40:15.501  5678  5678 E crosvm  : failed to configure tap device: Operation not permitted",
            "12-11 19:40:15.502  5600  5600 W virtmgr : crosvm exited with status 1",
            "------ EVENT LOG ------", "unrelated").joinToString("\n")
        val result = BugreportAvfExtractor.extract(zip("version.txt" to "1", "FS/data/x.txt" to "crosvm elsewhere",
            "bugreport-m2s-CP4A-2026-12-11.txt" to report))
        assertEquals("bugreport-m2s-CP4A-2026-12-11.txt", result.entry)
        assertEquals(2, result.matchedLines)
        assertEquals(listOf("------ SYSTEM LOG (logcat -v threadtime) ------",
            "12-11 19:40:15.501  5678  5678 E crosvm  : failed to configure tap device: Operation not permitted",
            "12-11 19:40:15.502  5600  5600 W virtmgr : crosvm exited with status 1"), result.text.lines())
        assertFalse(result.text.contains("account@example.com"))
    }

    @Test fun boundsOutputToTheNewestLines() {
        val report = (1..50).joinToString("\n") { "line $it crosvm ${"x".repeat(20)}" }
        val result = BugreportAvfExtractor.extract(zip("bugreport-a.txt" to report), maxLines = 10, maxChars = 200)
        assertEquals(50, result.matchedLines)
        assertTrue(result.text.length <= 200)
        assertTrue(result.text.lines().last().startsWith("line 50 "))
    }

    @Test fun aZipWithoutTheMainReportSaysSo() {
        assertNull(BugreportAvfExtractor.extract(zip("notes.txt" to "crosvm")).entry)
    }
}
