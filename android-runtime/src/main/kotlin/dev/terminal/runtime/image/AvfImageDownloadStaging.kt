package dev.terminal.runtime.image

import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.util.Comparator
import java.util.UUID

/** Work IDs distinguish resumable downloads from offline imports and other environments. */
internal object AvfImageDownloadStaging {
    fun path(destination: Path, workId: UUID): Path =
        destination.resolveSibling(".${destination.fileName}.install-work-$workId")

    fun cachePath(destination: Path, workId: UUID): Path =
        destination.resolveSibling(".${destination.fileName}.install-cache-work-$workId")

    /**
     * [keep] retains the attempt's staging and resumable cache for a later run of the same work:
     * an explicit retry, or a system stop (lost network, job timeout, foreground-service limit)
     * after which WorkManager reschedules the same work ID. Cancellation and completion remove them.
     */
    fun finish(destination: Path, workId: UUID, keep: Boolean) {
        if (keep) return
        remove(path(destination, workId))
        remove(cachePath(destination, workId))
    }

    /**
     * Counts network failures retried by this work. WorkManager's run attempt count also grows on
     * every system stop and reschedule, which must not use up the network retry budget.
     */
    fun recordRetry(destination: Path, workId: UUID): Int {
        val cache = cachePath(destination, workId)
        Files.createDirectories(cache)
        val file = cache.resolve(RETRY_FILE)
        val count = (runCatching { Files.readString(file, Charsets.US_ASCII).trim().toInt() }.getOrDefault(0)
            .coerceAtLeast(0)) + 1
        Files.writeString(file, count.toString(), Charsets.US_ASCII)
        return count
    }

    /** Network failures retried so far by this work, for failure reports. */
    fun retries(destination: Path, workId: UUID): Int = runCatching {
        Files.readString(cachePath(destination, workId).resolve(RETRY_FILE), Charsets.US_ASCII).trim().toInt()
    }.getOrDefault(0)

    private const val RETRY_FILE = "network-retries"

    fun clean(destination: Path, currentWorkId: UUID, preserveCurrent: Boolean = false, isActive: (UUID) -> Boolean) {
        val parent = destination.parent
        if (!Files.isDirectory(parent, NOFOLLOW_LINKS)) return
        val prefixes = listOf(".${destination.fileName}.install-work-", ".${destination.fileName}.install-cache-work-")
        Files.list(parent).use { children ->
            children.forEach { child ->
                val prefix = prefixes.firstOrNull { child.fileName.toString().startsWith(it) } ?: return@forEach
                val suffix = child.fileName.toString().removePrefix(prefix)
                val workId = runCatching { UUID.fromString(suffix) }.getOrNull() ?: return@forEach
                if (workId.toString() != suffix || (workId != currentWorkId && isActive(workId))) return@forEach
                if (workId == currentWorkId && preserveCurrent && Files.isDirectory(child, NOFOLLOW_LINKS)) return@forEach
                // A stopped/retried attempt cannot own the installed destination.
                remove(child)
            }
        }
    }

    private fun remove(root: Path) {
        try {
            Files.walk(root).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) } }
        } catch (_: java.nio.file.NoSuchFileException) {
            // An adopted staging directory or cancelled worker can already have removed it.
        }
    }
}
