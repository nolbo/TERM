package dev.terminal.app

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.*
import org.junit.Test

class BugreportAvfExtractorTest {
    private fun zipBytes(vararg entries: Pair<String, ByteArray>): ByteArray {
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { zip ->
            for ((name, data) in entries) { zip.putNextEntry(ZipEntry(name)); zip.write(data); zip.closeEntry() }
        }
        return bytes.toByteArray()
    }
    private fun extract(bytes: ByteArray, maxLines: Int = 1_500, maxChars: Int = 120_000) =
        BugreportAvfExtractor.extract({ ByteArrayInputStream(bytes) }, "picked.txt", maxLines, maxChars)
    private fun gzip(text: String) = ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(text.toByteArray()) } }.toByteArray()

    private val report = listOf("== dumpstate", "------ SYSTEM LOG (logcat -v threadtime) ------",
        "12-11 19:40:15.500  1234  1234 I ActivityManager: Start proc for user account@example.com",
        "12-11 19:40:15.501  5678  5678 E crosvm  : failed to configure tap device: Operation not permitted",
        "12-11 19:40:15.502  5600  5600 W virtmgr : crosvm exited with status 1",
        "------ EVENT LOG ------", "unrelated").joinToString("\n")

    @Test fun keepsOnlyVirtualizationLinesWithTheirFileAndLogSection() {
        val result = extract(zipBytes("version.txt" to "1".toByteArray(), "FS/data/proto.pb" to "crosvm".toByteArray(),
            "bugreport-m2s-CP4A-2026-12-11.txt" to report.toByteArray()))
        assertTrue(result.isZip)
        assertEquals(2, result.matchedLines)
        assertEquals(listOf("=== Key lines (VM launches and exits)",
            "12-11 19:40:15.502  5600  5600 W virtmgr : crosvm exited with status 1", "",
            "=== bugreport-m2s-CP4A-2026-12-11.txt", "------ SYSTEM LOG (logcat -v threadtime) ------",
            "12-11 19:40:15.501  5678  5678 E crosvm  : failed to configure tap device: Operation not permitted",
            "12-11 19:40:15.502  5600  5600 W virtmgr : crosvm exited with status 1"), result.text.lines())
        assertFalse(result.text.contains("account@example.com"))
    }

    @Test fun findsReportsInFoldersNestedZipsGzipAndPlainText() {
        assertEquals(2, extract(zipBytes("dumpState_SM-S947N/dumpstate.log" to report.toByteArray())).matchedLines)
        val nested = extract(zipBytes("dumpState.zip" to zipBytes("main/bugreport.txt" to report.toByteArray())))
        assertEquals(listOf("dumpState.zip!/main/bugreport.txt"), nested.scannedFiles)
        assertEquals(2, nested.matchedLines)
        assertEquals(2, extract(zipBytes("logs/logcat.log.gz" to gzip(report))).matchedLines)
        val plain = extract(report.toByteArray())
        assertFalse(plain.isZip)
        assertEquals(listOf("picked.txt"), plain.scannedFiles)
        assertEquals(2, plain.matchedLines)
    }

    @Test fun anArchiveWithoutTextListsItsEntries() {
        val result = extract(zipBytes("FS/a.pb" to ByteArray(4), "proto/b.bin" to ByteArray(4)))
        assertTrue(result.scannedFiles.isEmpty())
        assertEquals(listOf("FS/a.pb", "proto/b.bin"), result.archiveEntries)
    }

    @Test fun keepsAFullCrosvmCommandLine() {
        val args = "I virtmgr : Running crosvm with args: [" + (1..120).joinToString(", ") { "\"--arg$it\"" } + ", \"--net\", \"tap-fd=31\"]"
        assertTrue(args.length > 1_000)
        val result = extract(zipBytes("dumpstate.txt" to args.toByteArray()))
        assertTrue(result.text.endsWith("\"tap-fd=31\"]"))
    }

    @Test fun vmLaunchLinesSurviveLaterNoise() {
        val launch = "20:40:04 I virtmgr : Running crosvm with args: [\"run\", \"--net\", \"tap-fd=9\"]"
        val noise = (1..500).joinToString("\n") { "dumpsys avf_tap_2058 update $it ${"x".repeat(100)}" }
        val result = extract(zipBytes("dumpstate.txt" to "$launch\n$noise".toByteArray()), maxChars = 5_000)
        assertTrue(result.text.startsWith("=== Key lines (VM launches and exits)\n$launch\n"))
        assertTrue(result.text.length <= 5_000)
    }

    @Test fun boundsOutputToTheNewestLines() {
        val text = (1..50).joinToString("\n") { "line $it crosvm ${"x".repeat(20)}" }
        val result = extract(zipBytes("bugreport-a.txt" to text.toByteArray()), maxLines = 10, maxChars = 200)
        assertEquals(50, result.matchedLines)
        assertTrue(result.text.length <= 200)
        assertTrue(result.text.lines().last().startsWith("line 50 "))
    }
}
