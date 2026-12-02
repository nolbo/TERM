package dev.terminal.runtime.rootless

import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.xz.XZCompressorInputStream
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.attribute.PosixFilePermission
import java.security.MessageDigest

/** A tar hard link inside the extraction root: [link] is the new name of the regular file [target]. */
data class RootlessHardLink(val link: Path, val target: Path)

/** Creates an archive's hard links some other way than host `link(2)`. */
internal fun interface RootlessHardLinkWriter {
    /** [links] are host paths below [root], in an order where every target already exists. */
    fun write(root: Path, links: List<RootlessHardLink>)
}

/** Pure, fixture-testable verifier and extractor for the catalog-pinned rootfs. */
internal class RootlessArchiveExtractor(
    private val archiveRoot: String,
    private val maxExtractedBytes: Long,
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
    private val checkCancellation: () -> Unit = {},
) {
    fun verifySha256(archive: Path, expected: String, progress: (Long, Long) -> Unit = { _, _ -> }) {
        val total = Files.size(archive)
        var completed = 0L
        val actual = Files.newInputStream(archive).use { input ->
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(BUFFER_SIZE)
            while (true) {
                checkCancellation()
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
                completed += count
                progress(completed, total)
            }
            digest.digest().joinToString("") { "%02x".format(it) }
        }
        require(actual == expected) { "Rootless archive SHA-256 mismatch" }
    }

    /**
     * Extracts [archive] into [destination]. Tar hard links become host hard links unless
     * [hardLinks] is given: then they are validated, ordered and handed to it in one call, after
     * every file exists and before directory modes are restored (ue2's link store, where the
     * engine creates them; docs/RUNTIMES.md).
     */
    fun extract(archive: Path, destination: Path, hardLinks: RootlessHardLinkWriter? = null,
        progress: (Int, Long) -> Unit = { _, _ -> }) {
        val directoryModes = linkedMapOf<Path, Int>()
        val pendingHardLinks = mutableListOf<PendingHardLink>()
        var extractedBytes = 0L
        var entryCount = 0
        BufferedInputStream(Files.newInputStream(archive)).use { compressed ->
            XZCompressorInputStream(compressed).use { xz ->
                TarArchiveInputStream(xz).use { tar ->
                    while (true) {
                        checkCancellation()
                        val entry = tar.nextEntry ?: break
                        entryCount++
                        require(entryCount <= maxEntries) { "Rootless archive contains too many entries" }
                        require(entry.name.length <= MAX_PATH_CHARACTERS) { "Rootless archive path is too long" }
                        val target = safeTarget(destination, entry.name)
                        when {
                            entry.isCharacterDevice && isGuestDevPath(destination, target) -> {
                                // The catalog contains inert /dev placeholders. The live host /dev is
                                // explicitly bound by PRoot, so never materialize archive device nodes.
                            }
                            entry.isBlockDevice || entry.isFIFO || entry.isCharacterDevice ->
                                error("Rootless archive contains an unsupported special file: ${entry.name}")
                            entry.isDirectory -> createDirectory(destination, target, entry.mode, directoryModes)
                            entry.isSymbolicLink -> createSafeSymbolicLink(destination, target, entry.linkName)
                            entry.isLink -> pendingHardLinks += PendingHardLink(target, safeTarget(destination, entry.linkName))
                            entry.isFile -> {
                                require(entry.size in 0..maxExtractedBytes) { "Invalid Rootless archive entry size" }
                                extractedBytes += entry.size
                                require(extractedBytes <= maxExtractedBytes) { "Rootless rootfs exceeds the approved size" }
                                createFile(destination, target, entry, tar)
                            }
                            else -> error("Rootless archive contains an unsupported special file: ${entry.name}")
                        }
                        progress(entryCount, extractedBytes)
                    }
                }
            }
        }
        if (hardLinks == null) resolveHardLinks(destination, pendingHardLinks)
        else orderHardLinks(destination, pendingHardLinks).takeIf { it.isNotEmpty() }?.let { hardLinks.write(destination, it) }
        directoryModes.entries.sortedByDescending { it.key.nameCount }
            .forEach { (path, mode) -> setPermissions(path, mode) }
    }

    private fun createDirectory(root: Path, target: Path, mode: Int, modes: MutableMap<Path, Int>) {
        ensureNoSymlinkAncestors(root, target)
        if (Files.exists(target, NOFOLLOW_LINKS)) {
            require(Files.isDirectory(target, NOFOLLOW_LINKS)) { "Duplicate Rootless archive path" }
        } else {
            Files.createDirectories(target)
        }
        modes[target] = mode
    }

    private fun createFile(root: Path, target: Path, entry: TarArchiveEntry, tar: TarArchiveInputStream) {
        require(!Files.exists(target, NOFOLLOW_LINKS)) { "Duplicate Rootless archive path" }
        val parent = requireNotNull(target.parent)
        ensureNoSymlinkAncestors(root, parent)
        Files.createDirectories(parent)
        BufferedOutputStream(Files.newOutputStream(target, CREATE_NEW)).use { output ->
            val buffer = ByteArray(BUFFER_SIZE)
            var copied = 0L
            while (true) {
                checkCancellation()
                val count = tar.read(buffer)
                if (count < 0) break
                output.write(buffer, 0, count)
                copied += count
            }
            require(copied == entry.size) { "Truncated Rootless archive entry" }
        }
        setPermissions(target, entry.mode)
    }

    private fun createSafeSymbolicLink(root: Path, target: Path, linkName: String) {
        require(!Files.exists(target, NOFOLLOW_LINKS)) { "Duplicate Rootless archive path" }
        require(linkName.isNotEmpty()) { "Rootless archive contains an empty symbolic link" }
        val parent = requireNotNull(target.parent)
        ensureNoSymlinkAncestors(root, parent)
        val link = Path.of(linkName)
        val resolved = if (link.isAbsolute) {
            root.resolve(link.normalize().toString().removePrefix("/")).normalize()
        } else {
            parent.resolve(link).normalize()
        }
        require(resolved.startsWith(root)) { "Rootless archive contains an unsafe symbolic link" }
        Files.createDirectories(parent)
        Files.createSymbolicLink(target, parent.relativize(resolved))
    }

    private fun resolveHardLinks(root: Path, links: MutableList<PendingHardLink>) {
        while (links.isNotEmpty()) {
            checkCancellation()
            var progress = false
            val iterator = links.iterator()
            while (iterator.hasNext()) {
                val link = iterator.next()
                if (!Files.isRegularFile(link.source, NOFOLLOW_LINKS)) continue
                require(!Files.exists(link.target, NOFOLLOW_LINKS)) { "Duplicate Rootless archive path" }
                val parent = requireNotNull(link.target.parent)
                ensureNoSymlinkAncestors(root, parent)
                Files.createDirectories(parent)
                Files.createLink(link.target, link.source)
                iterator.remove()
                progress = true
            }
            require(progress) { "Rootless archive contains an unresolved hard link" }
        }
    }

    /**
     * The same checks as [resolveHardLinks] without creating anything: each name is new, its
     * parent exists without symbolic-link ancestors, and its source is a regular file that
     * exists or is an earlier link. The result is in creation order.
     */
    private fun orderHardLinks(root: Path, links: MutableList<PendingHardLink>): List<RootlessHardLink> {
        val ordered = mutableListOf<RootlessHardLink>()
        val linked = mutableSetOf<Path>()
        while (links.isNotEmpty()) {
            checkCancellation()
            var progress = false
            val iterator = links.iterator()
            while (iterator.hasNext()) {
                val link = iterator.next()
                if (link.source !in linked && !Files.isRegularFile(link.source, NOFOLLOW_LINKS)) continue
                require(link.target !in linked && !Files.exists(link.target, NOFOLLOW_LINKS)) { "Duplicate Rootless archive path" }
                val parent = requireNotNull(link.target.parent)
                ensureNoSymlinkAncestors(root, parent)
                Files.createDirectories(parent)
                ordered += RootlessHardLink(link = link.target, target = link.source)
                linked.add(link.target)
                iterator.remove()
                progress = true
            }
            require(progress) { "Rootless archive contains an unresolved hard link" }
        }
        return ordered
    }

    private fun safeTarget(root: Path, name: String): Path {
        require(name == archiveRoot || name.startsWith("$archiveRoot/")) { "Unexpected Rootless archive layout" }
        val relativeText = name.removePrefix(archiveRoot).removePrefix("/")
        val relative = checkedRelative(relativeText, "path")
        val target = root.resolve(relative).normalize()
        require(target.startsWith(root)) { "Rootless archive escaped its rootfs" }
        return target
    }

    private fun isGuestDevPath(root: Path, target: Path): Boolean =
        root.relativize(target).firstOrNull()?.toString() == "dev"

    private fun checkedRelative(value: String, kind: String): Path {
        val path = Path.of(value)
        require(!path.isAbsolute && path.none { it.toString() == ".." }) { "Rootless archive contains an unsafe $kind" }
        return path.normalize()
    }

    private fun ensureNoSymlinkAncestors(root: Path, target: Path) {
        require(target.normalize().startsWith(root)) { "Rootless archive escaped its rootfs" }
        var current = root
        root.relativize(target).forEach { part ->
            current = current.resolve(part)
            require(!Files.isSymbolicLink(current)) { "Rootless archive path traverses a symbolic link" }
        }
    }

    private fun setPermissions(path: Path, mode: Int) {
        val permissions = mutableSetOf<PosixFilePermission>()
        MODE_PERMISSIONS.forEach { (bit, permission) -> if (mode and bit != 0) permissions += permission }
        Files.setPosixFilePermissions(path, permissions)
    }

    private data class PendingHardLink(val target: Path, val source: Path)

    private companion object {
        const val BUFFER_SIZE = 64 * 1024
        const val DEFAULT_MAX_ENTRIES = 100_000
        const val MAX_PATH_CHARACTERS = 4096
        val MODE_PERMISSIONS = listOf(
            0b100_000_000 to PosixFilePermission.OWNER_READ,
            0b010_000_000 to PosixFilePermission.OWNER_WRITE,
            0b001_000_000 to PosixFilePermission.OWNER_EXECUTE,
            0b000_100_000 to PosixFilePermission.GROUP_READ,
            0b000_010_000 to PosixFilePermission.GROUP_WRITE,
            0b000_001_000 to PosixFilePermission.GROUP_EXECUTE,
            0b000_000_100 to PosixFilePermission.OTHERS_READ,
            0b000_000_010 to PosixFilePermission.OTHERS_WRITE,
            0b000_000_001 to PosixFilePermission.OTHERS_EXECUTE,
        )
    }
}
