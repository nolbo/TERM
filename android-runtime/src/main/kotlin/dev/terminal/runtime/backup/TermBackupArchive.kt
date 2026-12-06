package dev.terminal.runtime.backup

import dev.terminal.runtime.requireUser
import dev.terminal.runtime.rootless.RootlessEngine
import dev.terminal.runtime.rootless.RootlessStorageFormat
import dev.terminal.runtime.session.EnvironmentRuntime
import java.io.*
import java.nio.file.*
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.security.DigestInputStream
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.zip.GZIPOutputStream
import org.json.JSONObject

/** TERM v1: bounded binary records in gzip, inside authenticated (or plain) streaming frames.
 * No tar/PAX paths, device nodes, serialized objects, executables or archive-selected host roots.
 * Extraction never follows links; all links are created after file data and checksum verification.
 */
class TermBackupArchive(
    private val checkCancellation: () -> Unit = {},
    private val progress: (BackupProgress) -> Unit = {},
    // Android's Unix provider rejects getFileStore(); File delegates to the supported statvfs path.
    private val availableBytes: (Path) -> Long = { it.toFile().usableSpace },
    private val metadataLimit: Long = BackupLimits.MAX_METADATA,
) {
    data class Source(val roots: Map<String, Path>, val included: Set<String>, val rootless: Boolean,
        /** Only old-format fixtures/sources had a special guest /workspace mount. */
        val legacyWorkspaceBinding: Boolean = false,
        /** Set for a ue2 Environment: entries are archived as its guest sees them. */
        val ue2: Ue2GuestView? = null) {
        init {
            require(roots.keys == setOf("home", "rootfs", "workspace"))
            require("home" in included && included.all { it in roots })
            requireUser(ue2 == null || rootless && "workspace" !in included, UE2_WORKSPACE_REFUSED)
        }
    }
    /**
     * [ue2Commands]: entries a ue2 restore must give guest metadata or capabilities, plus extra
     * hard-link names; [ue2Capabilities]: entries with file capabilities, which need the
     * [BackupManifest.UE2_GUEST_VIEW_CAPABILITIES] format.
     */
    data class Inventory(val bytes: Long, val entries: Int, val ue2Commands: Int = 0, val ue2Capabilities: Int = 0)

    fun inventory(source: Source): Inventory {
        var bytes = 0L
        var entries = 0
        var commands = 0
        var capabilities = 0
        val inodes = hashMapOf<Any, String>()
        walk(source) { path, name, attrs ->
            require(++entries <= BackupLimits.MAX_ENTRIES) { "Too many backup entries" }
            val guest = source.ue2?.takeIf { attrs.isDirectory || attrs.isRegularFile }?.entry(path, attrs)
            val existing = if (attrs.isRegularFile) inodes.putIfAbsent(guest?.identity ?: identity(path, attrs), name) else null
            if (attrs.isRegularFile && existing == null) bytes = Math.addExact(bytes, (guest?.attributes ?: attrs).size())
            if (guest != null) commands += checkUe2(source, name, guest, existing)
            if (guest?.capabilities != null && existing == null) capabilities++
            require(bytes <= BackupLimits.MAX_BYTES) { "Backup exceeds the size limit" }
            progress(BackupProgress("SCANNING", bytes, entries = entries))
        }
        return Inventory(bytes, entries, commands, capabilities)
    }

    /**
     * Refuses what a ue2 restore cannot reproduce and counts what its engine command must do:
     * metadata that needs a record, and every name after the first of a hard-link group.
     */
    private fun checkUe2(source: Source, name: String, guest: Ue2GuestView.Entry, linkedTo: String?): Int {
        if (guest.meta.isDevice) require(guest.attributes.size() == 0L) { "A ue2 device node unexpectedly holds data: $name" }
        val record = guest.needsRestore && linkedTo == null
        if (!record && linkedTo == null) return 0
        // A Data restore has no rootfs to run the engine in.
        requireUser("rootfs" in source.included, UE2_DATA_NEEDS_FULL)
        if (linkedTo != null) {
            requireUser(!guest.meta.isDevice, UE2_DEVICE_LINK)
            Ue2RestorePlan.checkLink(linkedTo, name)
        } else Ue2RestorePlan.guestPath(name)
        return 1
    }

    fun write(output: OutputStream, password: CharArray, manifest: BackupManifest, source: Source,
        beforeFinish: () -> Unit = {}) {
        require(("rootfs" in source.included) == (manifest.kind == BackupKind.FULL))
        require(("workspace" in source.included) == (manifest.workspace != BackupWorkspace.NONE))
        BackupTransport.Writer(output, password).use { transport ->
            val gzip = GZIPOutputStream(transport, BackupLimits.BUFFER)
            val hash = MessageDigest.getInstance("SHA-256").apply { update(transport.fingerprint) }
            val digest = DigestOutputStream(gzip, hash)
            val data = DataOutputStream(digest)
            writeText(data, manifest.toJson().toString(), BackupLimits.MAX_MANIFEST)
            val inodes = hashMapOf<Any, String>()
            val emittedFiles = hashSetOf<String>()
            val symbolic = hashMapOf<String, String>()
            val budget = MetadataBudget(metadataLimit)
            val buffer = ByteArray(BackupLimits.BUFFER)
            var completed = 0L
            var entries = 0
            require((manifest.engine == RootlessEngine.UE2) == (source.ue2 != null)) { "Backup source does not match its engine" }
            walk(source) { path, name, attrs ->
                checkCancellation()
                if (++entries > manifest.entries) throw EnvironmentChangedDuringBackupException("Environment changed during backup")
                budget.entry(name)
                // ue2: the guest's view; a link stub stands for its object's data, times and record.
                val guest = source.ue2?.takeIf { attrs.isDirectory || attrs.isRegularFile }?.entry(path, attrs)
                val content = guest?.attributes ?: attrs
                val contentPath = guest?.content ?: path
                val mode = guest?.meta?.permissions ?: ((Files.getAttribute(path, "unix:mode", NOFOLLOW_LINKS) as Int) and 4095)
                val existing = if (attrs.isRegularFile) inodes.putIfAbsent(guest?.identity ?: identity(path, attrs), name) else null
                val type = when {
                    attrs.isDirectory -> DIRECTORY
                    attrs.isSymbolicLink -> SYMLINK
                    attrs.isRegularFile -> if (existing == null) FILE else HARDLINK
                    else -> error("Unsupported special file in backup: $name")
                }
                if (guest != null) {
                    checkUe2(source, name, guest, existing)
                    // Only what differs from the default view; it precedes the entry it describes.
                    if (type != HARDLINK && guest.needsRecord) {
                        val meta = guest.meta
                        data.writeByte(GUEST); data.writeInt(meta.uid.toInt()); data.writeInt(meta.gid.toInt())
                        data.writeInt(meta.mode); data.writeLong(if (meta.isDevice) meta.rdev else 0L)
                    }
                    val capabilities = guest.capabilities
                    if (type != HARDLINK && capabilities != null) {
                        // Only the capabilities format can carry them; one that appeared after the
                        // inventory chose the older format is a change during the backup.
                        if (manifest.storageFormat != BackupManifest.UE2_GUEST_VIEW_CAPABILITIES)
                            throw EnvironmentChangedDuringBackupException("Environment changed during backup")
                        data.writeByte(CAPABILITIES); data.writeShort(capabilities.size); data.write(capabilities)
                    }
                }
                data.writeByte(type); writeText(data, name)
                data.writeInt(mode); data.writeLong(content.lastModifiedTime().toMillis())
                when (type) {
                    SYMLINK -> {
                        // ue2 stores the guest's target verbatim and shows it as is (readlink is not
                        // translated), so its archives keep that literal target; PRoot targets are relocated.
                        val target = if (source.ue2 != null) ue2LinkTarget(path, name) else relocateLink(source, path)
                        budget.text(target)
                        if (source.ue2 == null) symbolic[name] = target
                        writeText(data, target)
                    }
                    HARDLINK -> { emittedFiles += name; budget.text(requireNotNull(existing)); writeText(data, existing) }
                    FILE -> {
                        emittedFiles += name
                        val size = content.size()
                        if (size < 0 || size > manifest.bytes - completed)
                            throw EnvironmentChangedDuringBackupException("Environment grew during backup")
                        data.writeLong(size)
                        if (size > 0) readable(contentPath, source.ue2 != null) {
                            Files.newInputStream(contentPath, NOFOLLOW_LINKS).use { input ->
                                copyExactly(input, data, size, buffer) { amount ->
                                    completed += amount
                                    progress(BackupProgress("WRITING", completed, manifest.bytes, entries))
                                }
                                if (input.read() != -1) throw EnvironmentChangedDuringBackupException("File grew during backup: $name")
                            }
                        }
                        val after = Files.readAttributes(contentPath, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
                        if (!(after.isRegularFile && after.fileKey() == content.fileKey() && after.size() == size &&
                            after.lastModifiedTime() == content.lastModifiedTime()))
                            throw EnvironmentChangedDuringBackupException("File changed during backup: $name")
                    }
                }
            }
            if (entries != manifest.entries || completed != manifest.bytes)
                throw EnvironmentChangedDuringBackupException("Environment changed during backup")
            // A .l2s chain must be wholly contained in the selected data; dangling user links are allowed.
            validateEmulatedLinks(symbolic, emittedFiles)
            checkCancellation(); beforeFinish(); checkCancellation()
            data.writeByte(END); data.flush()
            digest.on(false); data.write(hash.digest()); data.flush()
            gzip.finish(); transport.finish(); gzip.close()
        }
    }

    /** Preview is bounded and unauthoritative until extract verifies the complete archive. */
    fun inspect(input: InputStream, password: CharArray): BackupManifest =
        BackupTransport.Reader(input, password).use { transport ->
            gzip(transport).use { compressed -> readManifest(DataInputStream(compressed)) }
        }

    fun extract(input: InputStream, password: CharArray, destination: Path, hostArchitecture: String): BackupManifest =
        extractDetailed(input, password, destination, hostArchitecture).manifest

    /** [ue2] is set for a ue2 archive: the guest metadata and hard links its engine command applies. */
    internal data class Extracted(val manifest: BackupManifest, val ue2: Ue2RestorePlan?)

    /** A ue2 archive is extracted as ordinary files only: no host hard links, records or markers. */
    internal fun extractDetailed(input: InputStream, password: CharArray, destination: Path, hostArchitecture: String): Extracted {
        require(Files.isDirectory(destination, NOFOLLOW_LINKS) && destination.toRealPath() == destination.toAbsolutePath().normalize())
        require(Files.newDirectoryStream(destination).use { !it.iterator().hasNext() }) { "Restore staging must be empty" }
        val root = destination.toAbsolutePath().normalize()
        BackupTransport.Reader(input, password).use { transport ->
            gzip(transport).use { compressed ->
                val hash = MessageDigest.getInstance("SHA-256").apply { update(transport.fingerprint) }
                val digest = DigestInputStream(compressed, hash)
                val data = DataInputStream(digest)
                val manifest = readManifest(data).also { it.checkCompatibility(hostArchitecture) }
                // Free space is measured once here and again only every SPACE_CHECK_BYTES written (or when a
                // file might not fit the conservative estimate), not once per file.
                var free = availableBytes(root)
                var writtenSinceCheck = 0L
                require(manifest.bytes <= free - BackupLimits.RESERVE) { "Not enough storage for restore" }
                val buffer = ByteArray(BackupLimits.BUFFER)
                val directories: MutableSet<Path> = linkedSetOf(root)
                if (manifest.storageFormat == "native-hardlinks-1") probeHardlinks(root)
                val paths = hashSetOf<String>()
                val regular = hashSetOf<String>()
                val links = mutableListOf<Link>()
                val symbolic = hashMapOf<String, String>()
                val metadata = mutableListOf<Metadata>()
                val budget = MetadataBudget(metadataLimit)
                val plan = if (manifest.engine == RootlessEngine.UE2) Ue2RestorePlan() else null
                var guest: Ue2GuestMeta? = null
                var capabilities: ByteArray? = null
                var completed = 0L
                var count = 0
                while (true) {
                    checkCancellation()
                    val type = data.readUnsignedByte()
                    if (type == END) { require(guest == null && capabilities == null) { "Dangling ue2 metadata record" }; break }
                    if (type == CAPABILITIES) {
                        // Only in the capabilities format, at most one before the directory/file it describes.
                        require(plan != null && capabilities == null && manifest.storageFormat == BackupManifest.UE2_GUEST_VIEW_CAPABILITIES) {
                            "Invalid or excessive backup entries"
                        }
                        budget.entry("")
                        val length = data.readUnsignedShort()
                        require(length == 20 || length == 24) { "Invalid ue2 capabilities record" }
                        capabilities = ByteArray(length).also(data::readFully)
                        continue
                    }
                    if (type == GUEST) {
                        // Only in ue2 archives, and at most one before the directory/file it describes.
                        require(plan != null && guest == null) { "Invalid or excessive backup entries" }
                        budget.entry("")
                        guest = Ue2GuestMeta(data.readInt().toLong() and Ue2GuestMeta.ID_MASK,
                            data.readInt().toLong() and Ue2GuestMeta.ID_MASK, data.readInt(), data.readLong())
                        continue
                    }
                    require(type in DIRECTORY..HARDLINK && ++count <= manifest.entries) { "Invalid or excessive backup entries" }
                    val described = guest.also { guest = null }
                    val describedCapabilities = capabilities.also { capabilities = null }
                    require((described == null && describedCapabilities == null) || type == DIRECTORY || type == FILE) {
                        "ue2 metadata must precede a directory or file"
                    }
                    val name = readText(data)
                    budget.entry(name)
                    val target = target(root, name, manifest)
                    require(paths.add(name)) { "Duplicate archive path" }
                    // The app writes a ue2 Environment's storage marker itself after choosing the format.
                    require(plan == null || name != "rootfs/${RootlessStorageFormat.MARKER}") { "Unexpected storage marker in a ue2 backup" }
                    val mode = data.readInt().also { require(it in 0..4095) { "Invalid file permissions" } }
                    val time = data.readLong().also { require(it >= 0) { "Invalid file timestamp" } }
                    noSymlinkParents(root, target.parent)
                    Files.createDirectories(target.parent)
                    when (type) {
                        DIRECTORY -> {
                            require(Files.notExists(target, NOFOLLOW_LINKS) || Files.isDirectory(target, NOFOLLOW_LINKS))
                            Files.createDirectories(target)
                            directories.add(target)
                            metadata += Metadata(target, plan?.directory(name, mode, described) ?: mode, time)
                            plan?.directories?.add(target to time)
                        }
                        FILE -> {
                            val size = data.readLong()
                            require(size >= 0 && size <= manifest.bytes - completed) { "Expanded backup exceeds its declared size" }
                            if (writtenSinceCheck >= SPACE_CHECK_BYTES || size > free - writtenSinceCheck - BackupLimits.RESERVE) {
                                free = availableBytes(root); writtenSinceCheck = 0
                            }
                            require(size <= free - writtenSinceCheck - BackupLimits.RESERVE) { "Not enough storage for restore" }
                            // ue2 creates device nodes itself; everything else is an ordinary file here.
                            val hostMode = if (plan == null) mode else plan.file(name, mode, size, described)
                            if (hostMode != null) {
                                // Durability is one batched pass before activation (below), not an fsync per file.
                                FileOutputStream(Files.createFile(target).toFile()).use { output ->
                                    copyExactly(data, output, size, buffer) { amount ->
                                        completed += amount
                                        progress(BackupProgress("EXTRACTING", completed, manifest.bytes, count))
                                    }
                                }
                                writtenSinceCheck += size
                                regular += name
                                metadata += Metadata(target, hostMode, time)
                            } else plan?.deviceTimes?.put(name, time)
                        }
                        SYMLINK, HARDLINK -> {
                            require(Files.notExists(target, NOFOLLOW_LINKS)) { "Link collides with an archive directory" }
                            val sourceName = readText(data)
                            budget.text(sourceName)
                            if (type == SYMLINK && plan != null) {
                                // ue2: the guest's literal target, created as is and never resolved on the host.
                                require(sourceName.isNotEmpty() && '\u0000' !in sourceName) { "Invalid symbolic link target" }
                                links += Link(target, target, false, mode, time, literal = sourceName)
                                progress(BackupProgress("EXTRACTING", completed, manifest.bytes, count))
                                continue
                            }
                            val source = linkTarget(root, sourceName)
                            if (type == HARDLINK) {
                                require(sourceName in regular || plan?.records?.get(sourceName)?.isDevice == true) {
                                    "Hardlink must reference a preceding regular file"
                                }
                                plan?.link(sourceName, name)
                            } else symbolic[name] = sourceName
                            links += Link(target, source, type == HARDLINK, mode, time)
                        }
                    }
                    // After the entry's guest record, which says whether it is a device node.
                    describedCapabilities?.let { plan?.capabilities(name, it) }
                    progress(BackupProgress("EXTRACTING", completed, manifest.bytes, count))
                }
                // A Data restore has no rootfs in which the engine could apply anything.
                requireUser(plan == null || manifest.kind == BackupKind.FULL || plan.isEmpty, UE2_DATA_NEEDS_FULL)
                require(count == manifest.entries && completed == manifest.bytes && "home" in paths &&
                    (manifest.kind != BackupKind.FULL || "rootfs" in paths) &&
                    (manifest.workspace == BackupWorkspace.NONE || "workspace" in paths)) { "Incomplete backup contents" }
                digest.on(false)
                val expected = ByteArray(32).also(data::readFully)
                require(MessageDigest.isEqual(expected, hash.digest())) { "Backup integrity check failed" }
                require(data.read() == -1) { "Unexpected expanded data after backup checksum" }
                transport.verifyEnd()
                validateEmulatedLinks(symbolic, regular)
                progress(BackupProgress("VERIFYING", completed, manifest.bytes, count))
                val metadataByPath = metadata.associateBy { it.path }
                links.forEach { link ->
                    checkCancellation()
                    noSymlinkParents(root, link.target.parent)
                    require(Files.notExists(link.target, NOFOLLOW_LINKS)) { "Link path collides with extracted data" }
                    if (link.literal != null) {
                        createLiteralSymbolicLink(link.target, link.literal)
                        setSymbolicLinkTime(link.target, FileTime.fromMillis(link.time))
                    } else if (link.hard) {
                        noSymlinkParents(root, link.source.parent)
                        require(Files.isRegularFile(link.source, NOFOLLOW_LINKS))
                        val original = metadataByPath.getValue(link.source)
                        // A ue2 record's host mode is a placeholder; compare the archived guest permissions.
                        val originalMode = plan?.records?.get(root.relativize(link.source).joinToString("/"))?.permissions ?: original.mode
                        require(link.mode == originalMode && link.time == original.time) { "Conflicting hardlink metadata" }
                        // ue2 creates the extra names itself, as stubs where the host refuses links.
                        if (plan == null) Files.createLink(link.target, link.source)
                    } else {
                        val from = root.relativize(link.target).first().toString()
                        val to = root.relativize(link.source).first().toString()
                        val relationship = if (manifest.source.runtime == EnvironmentRuntime.ROOTLESS && from != to && !specialLink(link.source)) {
                            // Component bind points have guest names (/root, /workspace, /), not host names.
                            guestPath(to, root.resolve(to).relativize(link.source))
                        } else link.target.parent.relativize(link.source)
                        Files.createSymbolicLink(link.target, relationship)
                        setSymbolicLinkTime(link.target, FileTime.fromMillis(link.time))
                    }
                }
                // No following of symlinks when verifying emulated-link chains or later rootfs identity.
                links.filter { !it.hard && it.literal == null && specialLink(it.source) }.forEach {
                    require(it.source.startsWith(root) && Files.exists(it.source, NOFOLLOW_LINKS)) { "Missing emulated hardlink data" }
                }
                // Make the staged tree durable before the caller renames it into place: file data,
                // then every directory's entries (links included). Done while modes are still the
                // owner-accessible creation defaults; archived modes are applied afterwards.
                metadata.forEach { if (it.path !in directories) { checkCancellation(); syncPath(it.path) } }
                directories.sortedByDescending { it.nameCount }.forEach { checkCancellation(); syncPath(it) }
                metadata.sortedByDescending { it.path.nameCount }.forEach {
                    checkCancellation()
                    Files.setLastModifiedTime(it.path, FileTime.fromMillis(it.time))
                    Files.setAttribute(it.path, "unix:mode", it.mode)
                }
                checkCancellation()
                return Extracted(manifest, plan)
            }
        }
    }

    private fun walk(source: Source, visit: (Path, String, BasicFileAttributes) -> Unit) {
        source.included.sorted().forEach { component ->
            val base = source.roots.getValue(component).toAbsolutePath().normalize()
            require(Files.isDirectory(base, NOFOLLOW_LINKS) && base.toRealPath() == base) { "Backup source must be a real directory: $component" }
            Files.walkFileTree(base, object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                    checkCancellation()
                    val name = listOf(component, base.relativize(dir).toString()).filter { it.isNotEmpty() }.joinToString("/")
                    visit(dir, name, attrs)
                    return if (excluded(name)) FileVisitResult.SKIP_SUBTREE else FileVisitResult.CONTINUE
                }
                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    checkCancellation()
                    val name = "$component/${base.relativize(file)}"
                    // A ue2 restore chooses its storage format afresh and writes this marker itself.
                    val marker = source.ue2 != null && name == "rootfs/${RootlessStorageFormat.MARKER}"
                    if (!excluded(name) && !marker) visit(file, name, attrs)
                    return FileVisitResult.CONTINUE
                }
            })
        }
    }

    private fun identity(path: Path, attrs: BasicFileAttributes): Any = attrs.fileKey() ?: path

    private fun validateEmulatedLinks(symbolic: Map<String, String>, regular: Set<String>) {
        val members = symbolic.filter { (_, target) -> specialLink(Paths.get(target)) && target in symbolic }
            .entries.groupBy({ it.value }, { it.key })
        members.forEach { (intermediate, aliases) ->
            val data = symbolic.getValue(intermediate)
            require(data in regular && data.substringBeforeLast('/') == intermediate.substringBeforeLast('/') &&
                data.startsWith("$intermediate.") && data.removePrefix("$intermediate.").matches(Regex("[0-9]{4,6}")) &&
                data.removePrefix("$intermediate.").toInt() == aliases.size) {
                "An emulated hardlink group is incomplete; include its Workspace or use a full backup"
            }
        }
        val aliases = members.values.flatten().toSet()
        symbolic.filterValues { specialLink(Paths.get(it)) }.keys.forEach {
            require(it in aliases || it in members) { "Missing or invalid emulated hardlink chain" }
        }
    }

    /** The target text exactly as readlink(2) returns it, which is what the ue2 guest reads. */
    private fun ue2LinkTarget(path: Path, name: String): String =
        Files.readSymbolicLink(path).toString().also { require(it.isNotEmpty()) { "Empty symbolic link target: $name" } }

    /**
     * Opens [path] for reading even when its host mode lacks owner read (a ue2 guest file of mode
     * 0000, 0200, ...): owner read is added for the copy and the exact mode is put back afterwards.
     * The app owns every file of its Environments and the backup lease excludes their writers.
     */
    private fun <T> readable(path: Path, ue2: Boolean, block: () -> T): T {
        val mode = if (ue2) (Files.getAttribute(path, "unix:mode", NOFOLLOW_LINKS) as Int) and 4095 else OWNER_READ
        if (mode and OWNER_READ != 0) return block()
        // NIO's no-follow chmod opens the file first, which owner read is missing for; chmod(2) by
        // name is used on this regular file (just read without following; the lease stops writers).
        require(Files.isRegularFile(path, NOFOLLOW_LINKS)) { "File changed during backup: ${path.fileName}" }
        Files.setAttribute(path, "unix:mode", mode or OWNER_READ)
        try {
            return block()
        } finally {
            Files.setAttribute(path, "unix:mode", mode)
        }
    }

    private fun relocateLink(source: Source, path: Path): String {
        val link = Files.readSymbolicLink(path)
        fun guestTarget(guest: Path): String {
            val normalized = guest.normalize().toString()
            val component = when {
                normalized == "/root" || normalized.startsWith("/root/") -> "home"
                source.legacyWorkspaceBinding && (normalized == "/workspace" || normalized.startsWith("/workspace/")) -> "workspace"
                else -> "rootfs"
            }
            val prefix = when (component) { "home" -> "/root"; "workspace" -> "/workspace"; else -> "" }
            return listOf(component, normalized.removePrefix(prefix).removePrefix("/")).filter(String::isNotEmpty).joinToString("/")
        }
        if (source.rootless && !link.isAbsolute) {
            val (component, base) = source.roots.entries.first { path.startsWith(it.value) }
            if (component != "workspace" || source.legacyWorkspaceBinding)
                return guestTarget(guestPath(component, base.relativize(path)).parent.resolve(link))
        }
        val host = (if (link.isAbsolute) link else path.parent.resolve(link)).normalize()
        fun mapped(candidate: Path): String? = source.roots.entries.firstOrNull { candidate.startsWith(it.value) }?.let { (name, root) ->
            listOf(name, root.relativize(candidate).toString()).filter { it.isNotEmpty() }.joinToString("/")
        }
        mapped(host)?.let { return it }
        // /data/data and /data/user/0 aliases: canonicalize the parent, never the final link.
        if (link.isAbsolute) runCatching { host.parent.toRealPath().resolve(host.fileName) }.getOrNull()?.let {
            mapped(it)?.let { target -> return target }
        }
        if (source.rootless && link.isAbsolute && !link.startsWith("/data") && !link.startsWith("/storage") && !link.startsWith("/sdcard")) {
            return guestTarget(link)
        }
        error("Symbolic link points outside this environment: ${path.fileName}")
    }

    private fun target(root: Path, name: String, manifest: BackupManifest): Path {
        val target = linkTarget(root, name)
        val component = name.substringBefore('/')
        require(component == "home" || component == "rootfs" && manifest.kind == BackupKind.FULL ||
            component == "workspace" && manifest.workspace != BackupWorkspace.NONE) { "Unexpected backup component" }
        return target
    }
    private fun linkTarget(root: Path, name: String): Path {
        require(name.isNotEmpty() && name.length <= BackupLimits.MAX_TEXT && !name.startsWith('/') && '\u0000' !in name &&
            // A backslash is an ordinary character in a Linux name (systemd units such as
            // system-systemd\x2dcryptsetup.slice); names are length-prefixed, never escaped.
            name.split('/').size <= 128 && name.split('/').all { it.isNotEmpty() && it != "." && it != ".." }) { "Unsafe backup path" }
        require(name.substringBefore('/') in setOf("home", "rootfs", "workspace")) { "Unsafe link component" }
        return root.resolve(name).normalize().also { require(it.startsWith(root)) }
    }
    private fun noSymlinkParents(root: Path, parent: Path) {
        require(parent.startsWith(root))
        var part = root
        root.relativize(parent).forEach { suffix ->
            part = part.resolve(suffix)
            require(!Files.isSymbolicLink(part)) { "Archive path traverses a symlink" }
        }
    }
    private fun copyExactly(input: InputStream, output: OutputStream, size: Long, buffer: ByteArray, copied: (Int) -> Unit) {
        var left = size
        while (left > 0) {
            checkCancellation()
            val count = input.read(buffer, 0, minOf(left, buffer.size.toLong()).toInt())
            if (count < 0) throw EOFException("Truncated backup file data")
            if (count == 0) continue
            output.write(buffer, 0, count); left -= count; copied(count)
        }
    }
    private fun readManifest(input: DataInputStream): BackupManifest = BackupManifest.fromJson(JSONObject(readText(input, BackupLimits.MAX_MANIFEST)))
    private fun writeText(output: DataOutputStream, value: String, max: Int = BackupLimits.MAX_TEXT) {
        val bytes = value.toByteArray(Charsets.UTF_8)
        require(bytes.size <= max) { "Backup text exceeds limit" }
        output.writeInt(bytes.size); output.write(bytes)
    }
    private fun readText(input: DataInputStream, max: Int = BackupLimits.MAX_TEXT): String {
        val size = input.readInt()
        require(size in 0..max) { "Invalid backup text length" }
        val bytes = ByteArray(size).also(input::readFully)
        return Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString()
    }
    private fun gzip(input: InputStream): InputStream = BackupGzipInputStream(input)
    private fun probeHardlinks(root: Path) {
        val original = Files.createFile(root.resolve(".link-probe"))
        val linked = root.resolve(".link-probe-copy")
        try { Files.createLink(linked, original) }
        catch (failure: IOException) { throw IOException("This device cannot preserve native hardlinks", failure) }
        finally { Files.deleteIfExists(linked); Files.deleteIfExists(original) }
    }
    /** [literal]: a ue2 symbolic link's target text, created verbatim (then [source] is unused). */
    private data class Link(val target: Path, val source: Path, val hard: Boolean, val mode: Int, val time: Long,
        val literal: String? = null)
    private data class Metadata(val path: Path, val mode: Int, val time: Long)
    /** Bound attacker-controlled identity/link maps as well as file expansion. The fixed charge
     * accounts for per-entry objects; four bytes per UTF-16 unit accounts for retained path copies.
     */
    private class MetadataBudget(private val maximum: Long) {
        private var used = 0L
        fun entry(name: String) { add(512); text(name) }
        fun text(value: String) = add(value.length.toLong() * 4)
        private fun add(amount: Long) { used += amount; require(used <= maximum) { "Backup metadata exceeds its safety limit" } }
    }
    companion object {
        private fun guestPath(component: String, relative: Path): Path =
            Paths.get(when (component) { "home" -> "/root"; "workspace" -> "/workspace"; else -> "/" }).resolve(relative)
        private const val END = 0
        private const val DIRECTORY = 1
        private const val FILE = 2
        private const val SYMLINK = 3
        private const val HARDLINK = 4
        /** ue2 archives only: uid, gid, full st_mode and rdev of the following directory/file record. */
        private const val GUEST = 5
        /** ue2 file capabilities: a length, then the `security.capability` value. */
        private const val CAPABILITIES = 6
        private const val OWNER_READ = 256 // 0400
        /** Free space is re-read after this much restored data even when the estimate still fits. */
        private const val SPACE_CHECK_BYTES = 256L * 1024 * 1024

        private fun syncPath(path: Path) = java.nio.channels.FileChannel.open(path, StandardOpenOption.READ).use { it.force(true) }

        /**
         * NIO collapses repeated slashes and drops a trailing one when it parses a path, so a target
         * it would change is created with symlink(2) directly (Android only; unit tests use NIO).
         */
        private fun createLiteralSymbolicLink(link: Path, target: String) {
            val parsed = Paths.get(target)
            if (parsed.toString() == target) Files.createSymbolicLink(link, parsed)
            else android.system.Os.symlink(target, link.toString())
        }
        private fun specialLink(path: Path) = path.fileName?.toString().orEmpty().let { it.startsWith(".l2s.") || it.startsWith(".proot.l2s.") }
        private fun excluded(name: String): Boolean {
            val volatile = listOf("rootfs/tmp", "rootfs/var/tmp", "rootfs/run", "rootfs/proc", "rootfs/sys", "rootfs/dev",
                "rootfs/var/cache", "rootfs/var/lib/apt/lists", "home/.cache", "home/.npm/_cacache", "home/.cargo/registry/cache",
                "home/.gradle/caches", "home/.local/share/Trash")
            return volatile.any { name == it || name.startsWith("$it/") }
        }
    }
}
