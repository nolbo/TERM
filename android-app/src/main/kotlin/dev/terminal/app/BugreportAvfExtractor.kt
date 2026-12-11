package dev.terminal.app

import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import java.util.zip.ZipInputStream

/**
 * Reads an Android bug report zip on the device and keeps only virtualization lines, so the
 * crosvm/virtmgr cause of an AVF failure can be shared without the report's personal data.
 * Streams the archive; nothing is extracted to storage.
 */
internal object BugreportAvfExtractor {
    data class Result(val entry: String?, val scannedLines: Long, val matchedLines: Int, val text: String)

    private val KEYWORDS = listOf("crosvm", "virtmgr", "virtualizationservice", "virtualizationmanager",
        "virtualmachine", "vmnic", "avf_tap", "tunsetiff", "termavfdriver")
    private val MAIN_ENTRY = Regex("""bugreport-[^/]*\.txt""")
    private const val MAX_LINE_CHARS = 1_000

    fun extract(input: InputStream, maxLines: Int = 1_500, maxChars: Int = 120_000): Result {
        val kept = ArrayDeque<String>()
        var entryName: String? = null
        var scanned = 0L
        var matched = 0
        val zip = ZipInputStream(input)
        while (true) {
            val entry = zip.nextEntry ?: break
            if (entry.isDirectory || !MAIN_ENTRY.matches(entry.name)) continue
            entryName = entry.name
            // Do not close this reader: it would close the zip stream.
            val reader = BufferedReader(InputStreamReader(zip, Charsets.UTF_8), 64 * 1024)
            var section: String? = null
            var sectionEmitted = false
            while (true) {
                val line = reader.readLine() ?: break
                scanned++
                if (line.startsWith("------ ")) { section = line.take(MAX_LINE_CHARS); sectionEmitted = false; continue }
                val lower = line.lowercase()
                if (KEYWORDS.none { it in lower }) continue
                matched++
                if (!sectionEmitted && section != null) { kept.addLast(section); sectionEmitted = true }
                kept.addLast(line.take(MAX_LINE_CHARS))
                while (kept.size > maxLines) kept.removeFirst()
            }
            break
        }
        // Keep the newest lines within the clipboard-safe size.
        val selected = ArrayDeque<String>()
        var chars = 0
        for (line in kept.reversed()) {
            if (chars + line.length + 1 > maxChars) break
            selected.addFirst(line)
            chars += line.length + 1
        }
        return Result(entryName, scanned, matched, selected.joinToString("\n"))
    }
}
