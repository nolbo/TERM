package dev.terminal.app

import java.io.BufferedReader
import java.io.FilterInputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.util.zip.ZipInputStream

/**
 * Reads an Android bug report on the device and keeps only virtualization lines, so the
 * crosvm/virtmgr cause of an AVF failure can be shared without the report's personal data.
 * Vendors package reports differently, so every text or log file (also gzip-compressed) is scanned
 * at any depth, including one level of nested zip, and a plain text report is accepted too. Nothing is
 * extracted to storage.
 */
internal object BugreportAvfExtractor {
    data class Result(
        /** Text files scanned, in archive order. Empty when nothing readable was found. */
        val scannedFiles: List<String>,
        val scannedLines: Long,
        val matchedLines: Int,
        val text: String,
        /** Entry names seen in the archive, bounded, to explain an unexpected layout. */
        val archiveEntries: List<String>,
        val isZip: Boolean,
    )

    private val KEYWORDS = listOf("crosvm", "virtmgr", "virtualizationservice", "virtualizationmanager",
        "virtualmachine", "vmnic", "avf_tap", "tunsetiff", "termavfdriver")
    /** Long enough for virtmgr's full "Running crosvm with args" line (several KB). */
    private const val MAX_LINE_CHARS = 8_000
    private const val MAX_LISTED_ENTRIES = 60
    /**
     * VM launches and their failures, kept ahead of the size limit: later dumpsys sections match
     * many tethering lines and would otherwise push the decisive lines out.
     */
    private val KEY_LINES = listOf("Running crosvm with args", "arg parsing failed", "exited with status",
        "Vhost user device", "Created TAP network interface", "Non-protected virtual machine")
    private const val MAX_KEY_LINES = 80
    private const val MAX_KEY_CHARS = 80_000

    /** [open] is called again to read a plain text report when the first stream is not a zip. */
    fun extract(open: () -> InputStream, name: String = "report", maxLines: Int = 1_500,
        maxChars: Int = 200_000): Result {
        val scan = Scan(maxLines)
        val isZip = open().use { scanZip(it, "", 0, scan) }
        if (!isZip) open().use { scan.text(name, it) }
        val keyLines = newest(ArrayDeque(scan.key), minOf(MAX_KEY_CHARS, maxChars))
        val key = if (keyLines.isEmpty()) "" else "=== Key lines (VM launches and exits)\n$keyLines\n\n"
        return Result(scan.files, scan.lines, scan.matched, key + newest(scan.kept, maxChars - key.length), scan.entries, isZip)
    }

    /** Whether [input] contained any zip entry. */
    private fun scanZip(input: InputStream, prefix: String, depth: Int, scan: Scan): Boolean {
        val zip = ZipInputStream(input)
        var any = false
        while (true) {
            val entry = runCatching { zip.nextEntry }.getOrNull() ?: break
            any = true
            val path = prefix + entry.name
            if (scan.entries.size < MAX_LISTED_ENTRIES) scan.entries += path
            if (entry.isDirectory) continue
            val lower = entry.name.lowercase()
            val body = object : FilterInputStream(zip) { override fun close() {} } // never close the outer zip
            when {
                lower.endsWith(".zip") && depth == 0 -> scanZip(body, "$path!/", depth + 1, scan)
                lower.endsWith(".txt") || lower.endsWith(".log") -> scan.text(path, body)
                lower.endsWith(".txt.gz") || lower.endsWith(".log.gz") ->
                    runCatching { scan.text(path, java.util.zip.GZIPInputStream(body)) }
            }
        }
        return any
    }

    private class Scan(private val maxLines: Int) {
        val kept = ArrayDeque<String>()
        val key = ArrayDeque<String>()
        val files = mutableListOf<String>()
        val entries = mutableListOf<String>()
        var lines = 0L
        var matched = 0

        fun text(name: String, input: InputStream) {
            files += name
            val reader = BufferedReader(InputStreamReader(input, Charsets.UTF_8), 64 * 1024)
            var section: String? = null
            var fileEmitted = false
            var sectionEmitted = false
            while (true) {
                val line = reader.readLine() ?: break
                lines++
                if (line.startsWith("------ ")) { section = line.take(MAX_LINE_CHARS); sectionEmitted = false; continue }
                val lower = line.lowercase()
                if (KEYWORDS.none { it in lower }) continue
                matched++
                if (KEY_LINES.any { it in line } && line !in key) {
                    key.addLast(line.take(MAX_LINE_CHARS))
                    while (key.size > MAX_KEY_LINES) key.removeFirst()
                }
                if (!fileEmitted) { add("=== $name"); fileEmitted = true }
                if (!sectionEmitted && section != null) { add(section); sectionEmitted = true }
                add(line.take(MAX_LINE_CHARS))
            }
        }

        private fun add(line: String) {
            kept.addLast(line)
            while (kept.size > maxLines) kept.removeFirst()
        }
    }

    /** The newest lines within the clipboard-safe size. */
    private fun newest(kept: ArrayDeque<String>, maxChars: Int): String {
        val selected = ArrayDeque<String>()
        var chars = 0
        for (line in kept.reversed()) {
            if (chars + line.length + 1 > maxChars) break
            selected.addFirst(line)
            chars += line.length + 1
        }
        return selected.joinToString("\n")
    }
}
