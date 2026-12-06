package dev.terminal.runtime.backup

import dev.terminal.runtime.userError
import dev.terminal.runtime.R
import dev.terminal.runtime.RuntimeUserArgumentException
import dev.terminal.runtime.RuntimeUserStateException
import dev.terminal.runtime.checkUser
import dev.terminal.runtime.requireUser
import dev.terminal.runtime.runtimeText
import dev.terminal.runtime.rootless.RootlessBind
import dev.terminal.runtime.rootless.RootlessEngine
import dev.terminal.runtime.rootless.RootlessStorageFormat
import dev.terminal.runtime.rootless.Ue2LinkStore
import dev.terminal.runtime.rootless.rootlessStorageKeepsHardLinks
import dev.terminal.runtime.rootless.ue2BindOptions
import dev.terminal.runtime.rootless.ue2CleanPath
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.BasicFileAttributeView
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime

/**
 * The guest's view of one inode of a ue2 Environment (`ue2_core::meta::Meta`): owner, group, the
 * full `st_mode` (type and permission bits) and the device number. Backups of ue2 Environments
 * carry this view, never ue2's host representation (sticky marker, `user.ue2.m`, link stubs).
 */
internal data class Ue2GuestMeta(val uid: Long, val gid: Long, val mode: Int, val rdev: Long) {
    init {
        require(uid in 0..ID_MASK && gid in 0..ID_MASK) { "Invalid ue2 owner" }
    }
    val kind: Int get() = mode and S_IFMT
    val permissions: Int get() = mode and PERMISSIONS
    val isDevice: Boolean get() = kind == S_IFCHR || kind == S_IFBLK

    /** `ue2_core::meta::host_form`'s decision: whether a host inode of [hostKind] needs a record. */
    fun needsRecord(hostKind: Int): Boolean = when (hostKind) {
        S_IFDIR -> uid != 0L || gid != 0L || permissions and OWNER_DIRECTORY != OWNER_DIRECTORY
        // A regular file whose permissions are the sticky bit alone would read as a link stub.
        S_IFREG -> uid != 0L || gid != 0L || isDevice || permissions == MARK
        else -> false
    }

    /** `Meta::encode`: "UE2M", then uid, gid, mode (u32) and rdev (u64), little-endian. */
    fun encode(): ByteArray = ByteBuffer.allocate(RECORD_LEN).order(ByteOrder.LITTLE_ENDIAN)
        .put(MAGIC).putInt(uid.toInt()).putInt(gid.toInt()).putInt(mode).putLong(rdev).array()

    /** The kernel's dev_t split, as ue2's `decode_dev`: what `mknod NAME TYPE MAJOR MINOR` takes. */
    val major: Long get() = (rdev and 0xfff00L) shr 8
    val minor: Long get() = (rdev and 0xffL) or ((rdev shr 12) and 0xfff00L)

    companion object {
        const val NAME = "user.ue2.m"
        const val RECORD_LEN = 24
        const val MARK = 512 // 01000, the marker and link-stub sticky bit
        const val S_IFMT = 61440 // 0170000
        const val S_IFDIR = 16384 // 0040000
        const val S_IFREG = 32768 // 0100000
        const val S_IFCHR = 8192 // 0020000
        const val S_IFBLK = 24576 // 0060000
        const val PERMISSIONS = 4095 // 07777
        private const val OWNER_DIRECTORY = 448 // 0700
        const val ID_MASK = 0xffffffffL
        private val MAGIC = "UE2M".toByteArray(Charsets.US_ASCII)

        /** `Meta::decode`: null for anything but exactly 24 bytes that start with the magic. */
        fun decode(bytes: ByteArray?): Ue2GuestMeta? {
            if (bytes == null || bytes.size != RECORD_LEN || !bytes.copyOfRange(0, 4).contentEquals(MAGIC)) return null
            val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            buffer.position(4)
            return Ue2GuestMeta(buffer.int.toLong() and ID_MASK, buffer.int.toLong() and ID_MASK, buffer.int, buffer.long)
        }

        /** `meta::marked`: the sticky bit on a directory or regular file that is not a link stub. */
        fun marked(hostMode: Int): Boolean = hostMode and MARK != 0 &&
            (hostMode and S_IFMT == S_IFDIR || hostMode and S_IFMT == S_IFREG) &&
            !(hostMode and S_IFMT == S_IFREG && hostMode and PERMISSIONS == Ue2LinkStore.STUB_MODE)

        /** `meta::recorded_mode`: the type from the record for a device, else from the host. */
        fun recordedMode(hostMode: Int, record: Ue2GuestMeta): Int =
            (if (record.isDevice) record.kind else hostMode and S_IFMT) or record.permissions
    }
}

/** Reads and writes ue2's attributes. Callers never pass a symbolic link (they cannot carry one). */
internal interface Ue2Xattrs {
    /** The value of [name] on [path]; null when it has none. Any other failure throws. */
    fun read(path: Path, name: String = Ue2GuestMeta.NAME): ByteArray?

    /** Sets [name] on [path] to [value]. */
    fun write(path: Path, name: String, value: ByteArray)

    companion object {
        /** `getxattr(2)`/`setxattr(2)` through Android's libcore; ENODATA is the only "absent" answer. */
        val ANDROID = object : Ue2Xattrs {
            override fun read(path: Path, name: String): ByteArray? = try {
                android.system.Os.getxattr(path.toString(), name)
            } catch (failure: android.system.ErrnoException) {
                if (failure.errno == android.system.OsConstants.ENODATA) null
                else throw IOException(runtimeText(R.string.l10n_rt_ue2_record_unreadable, path.fileName, failure.message.orEmpty()), failure)
            }

            override fun write(path: Path, name: String, value: ByteArray) {
                try {
                    android.system.Os.setxattr(path.toString(), name, value, 0)
                } catch (failure: android.system.ErrnoException) {
                    throw IOException(runtimeText(R.string.l10n_rt_ue2_record_unreadable, path.fileName, failure.message.orEmpty()), failure)
                }
            }
        }
    }
}

/**
 * The guest's file capabilities (`security.capability`), which ue2 keeps in `user.ue2.c` with the
 * modification time and size the file had when they were set (`ue2_core::caps::Record`). A regular
 * file written since has none, as Linux drops them on a write; a directory keeps them.
 */
internal object Ue2Capabilities {
    const val NAME = "user.ue2.c"
    private val MAGIC = "UE2C".toByteArray(Charsets.US_ASCII)
    private const val HEADER = 24
    private const val REVISION_MASK = -0x1000000 // 0xff000000
    private const val REVISION_2 = 0x02000000
    private const val REVISION_3 = 0x03000000

    /** A value as `setxattr` stores it: revision 2 (20 bytes) or revision 3 (24 bytes). */
    fun isValidValue(value: ByteArray): Boolean {
        if (value.size != 20 && value.size != 24) return false
        val revision = ByteBuffer.wrap(value).order(ByteOrder.LITTLE_ENDIAN).int and REVISION_MASK
        return (value.size == 20 && revision == REVISION_2) || (value.size == 24 && revision == REVISION_3)
    }

    private fun fingerprint(attributes: BasicFileAttributes): Pair<Long, Long> {
        val nanos = attributes.lastModifiedTime().to(java.util.concurrent.TimeUnit.NANOSECONDS)
        return Math.floorDiv(nanos, 1_000_000_000L) to Math.floorMod(nanos, 1_000_000_000L)
    }

    /** The value a record holds for a file with [attributes], or null when none applies. */
    fun decode(record: ByteArray?, attributes: BasicFileAttributes): ByteArray? {
        if (record == null || record.size <= HEADER || !record.copyOfRange(0, 4).contentEquals(MAGIC)) return null
        val buffer = ByteBuffer.wrap(record).order(ByteOrder.LITTLE_ENDIAN)
        val nanos = buffer.getInt(4).toLong() and 0xffffffffL
        val seconds = buffer.getLong(8)
        val size = buffer.getLong(16)
        val value = record.copyOfRange(HEADER, record.size)
        if (!isValidValue(value)) return null
        if (attributes.isRegularFile && (seconds to nanos != fingerprint(attributes) || size != attributes.size())) return null
        return value
    }

    /** The record for [value] on a file with [attributes]. */
    fun encode(value: ByteArray, attributes: BasicFileAttributes): ByteArray {
        val (seconds, nanos) = fingerprint(attributes)
        return ByteBuffer.allocate(HEADER + value.size).order(ByteOrder.LITTLE_ENDIAN).put(MAGIC).putInt(nanos.toInt())
            .putLong(seconds).putLong(attributes.size()).put(value).array()
    }
}

/**
 * What the guest of one ue2 Environment sees for a host file, computed like ue2's `meta::view`:
 * from the record when the host mode carries the marker and the record exists, otherwise owned by
 * root (the app's own uid/gid read as 0) with the host mode. With a [store], a link stub stands
 * for its object's data, which carries the content, times and record of every name.
 */
class Ue2GuestView internal constructor(val store: Path?, private val realUid: Long, private val realGid: Long,
    private val xattrs: Ue2Xattrs) {
    /**
     * [content] holds the data; [identity] groups the names of one file (object or inode);
     * [capabilities] is the guest's `security.capability` value, if any.
     */
    internal class Entry(val content: Path, val identity: Any, val attributes: BasicFileAttributes, val meta: Ue2GuestMeta,
        val hostKind: Int, val capabilities: ByteArray? = null) {
        val needsRecord: Boolean get() = meta.needsRecord(hostKind)
        /** Whether a restore must apply something to it: a record or capabilities. */
        val needsRestore: Boolean get() = needsRecord || capabilities != null
    }

    internal fun entry(path: Path, attributes: BasicFileAttributes): Entry {
        require(attributes.isDirectory || attributes.isRegularFile)
        if (attributes.isRegularFile && store != null) Ue2LinkStore.stubOf(path)?.let { stub ->
            val data = Ue2LinkStore.dataPath(store, stub)
            val dataAttributes = try {
                Files.readAttributes(data, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            } catch (_: IOException) { null }
            requireUser(dataAttributes?.isRegularFile == true, R.string.l10n_rt_ue2_link_data_missing, path.fileName)
            return Entry(data, "ue2-object:${stub.objectNumber}", dataAttributes!!, view(data), Ue2GuestMeta.S_IFREG,
                capabilities(data, dataAttributes))
        }
        val kind = if (attributes.isDirectory) Ue2GuestMeta.S_IFDIR else Ue2GuestMeta.S_IFREG
        return Entry(path, attributes.fileKey() ?: path, attributes, view(path), kind, capabilities(path, attributes))
    }

    /**
     * The guest's capabilities on a file of the Environment, as the engine's `caps::current`:
     * only with the marker, which every file with capabilities carries, and owner read.
     */
    internal fun capabilities(path: Path, attributes: BasicFileAttributes): ByteArray? {
        val unix = Files.readAttributes(path, "unix:mode,uid", NOFOLLOW_LINKS)
        val mode = unix["mode"] as Int
        val uid = (unix["uid"] as Int).toLong() and Ue2GuestMeta.ID_MASK
        if (uid != realUid || !Ue2GuestMeta.marked(mode) || mode and OWNER_READ == 0) return null
        return Ue2Capabilities.decode(xattrs.read(path, Ue2Capabilities.NAME), attributes)
    }

    internal fun view(path: Path): Ue2GuestMeta {
        val unix = Files.readAttributes(path, "unix:mode,uid,gid,rdev", NOFOLLOW_LINKS)
        val mode = unix["mode"] as Int
        // Without owner read, the engine's own getxattr fails with EACCES and it shows the default
        // view (host_form always gives a recorded inode owner read), so the attribute is not read.
        if (Ue2GuestMeta.marked(mode) && mode and OWNER_READ != 0) Ue2GuestMeta.decode(xattrs.read(path))?.let { record ->
            return record.copy(mode = Ue2GuestMeta.recordedMode(mode, record))
        }
        val uid = (unix["uid"] as Int).toLong() and Ue2GuestMeta.ID_MASK
        val gid = (unix["gid"] as Int).toLong() and Ue2GuestMeta.ID_MASK
        return Ue2GuestMeta(if (uid == realUid) 0 else uid, if (gid == realGid) 0 else gid, mode, unix["rdev"] as Long)
    }

    private companion object {
        const val OWNER_READ = 256 // 0400
    }
}

/**
 * The guest metadata and hard links a ue2 restore applies with one engine command, after Kotlin
 * has extracted every entry as an ordinary file. Names are archive names (`home/...`, `rootfs/...`).
 * Only entries whose guest view differs from the default (those that need a record) and the extra
 * names of hard-link groups appear here.
 */
internal class Ue2RestorePlan {
    /** existing name to new name, in archive order. */
    val links = mutableListOf<Pair<String, String>>()
    /** Entries that need a record, with the guest view to give them. */
    val records = linkedMapOf<String, Ue2GuestMeta>()
    /** Every extracted directory and its time, set again after the command changed their entries. */
    val directories = mutableListOf<Pair<Path, Long>>()
    /** Device nodes, which ue2 creates during the command, and their archived times. */
    val deviceTimes = linkedMapOf<String, Long>()
    /** File capabilities, applied once every time is final (see [Ue2Capabilities]). */
    val capabilities = linkedMapOf<String, ByteArray>()
    /** Nothing for the engine command to do. */
    val commandIsEmpty: Boolean get() = links.isEmpty() && records.isEmpty()
    val isEmpty: Boolean get() = commandIsEmpty && capabilities.isEmpty()

    fun capabilities(name: String, value: ByteArray) {
        require(Ue2Capabilities.isValidValue(value) && records[name]?.isDevice != true) { "Invalid ue2 capabilities: $name" }
        guestPath(name)
        capabilities[name] = value
    }

    /** The host mode Kotlin gives a directory record; 0700 when ue2 still has to apply [guest]. */
    fun directory(name: String, permissions: Int, guest: Ue2GuestMeta?): Int {
        if (guest == null) {
            require(permissions and 448 == 448) { "Non-canonical ue2 directory permissions: $name" }
            return permissions
        }
        require(guest.kind == Ue2GuestMeta.S_IFDIR && guest.permissions == permissions && guest.rdev == 0L &&
            guest.needsRecord(Ue2GuestMeta.S_IFDIR)) { "Invalid ue2 directory metadata: $name" }
        guestPath(name)
        records[name] = guest
        return 448
    }

    /** The host mode for a file record, or null for a device node, which ue2 creates instead. */
    fun file(name: String, permissions: Int, size: Long, guest: Ue2GuestMeta?): Int? {
        if (guest == null) {
            require(permissions != Ue2GuestMeta.MARK) { "Non-canonical ue2 file permissions: $name" }
            return permissions
        }
        require((guest.kind == Ue2GuestMeta.S_IFREG || guest.isDevice) && guest.permissions == permissions &&
            (guest.isDevice || guest.rdev == 0L) && guest.needsRecord(Ue2GuestMeta.S_IFREG)) { "Invalid ue2 file metadata: $name" }
        require(!guest.isDevice || size == 0L) { "A ue2 device node cannot carry data: $name" }
        guestPath(name)
        records[name] = guest
        return if (guest.isDevice) null else 384
    }

    fun link(existing: String, name: String) {
        requireUser(records[existing]?.isDevice != true, UE2_DEVICE_LINK)
        checkLink(existing, name)
        links += existing to name
    }

    /** The list the restore command reads, as one string (tests); [writeList] streams it. */
    fun list(): String = buildString { writeList(this) }

    /**
     * Writes the list the restore command reads: ln, then mknod, then chown, then chmod. It is
     * streamed to [output] (the list file), so its repeated names are never held in memory at once.
     */
    fun writeList(output: Appendable) {
        links.forEach { (existing, name) -> output.append("ln\n").append(guestPath(existing)).append('\n').append(guestPath(name)).append('\n') }
        records.forEach { (name, meta) ->
            if (meta.isDevice) output.append("mknod\n").append(if (meta.kind == Ue2GuestMeta.S_IFCHR) "c" else "b").append('\n')
                .append(meta.major.toString()).append('\n').append(meta.minor.toString()).append('\n').append(guestPath(name)).append('\n')
        }
        // chown clears set-user-ID (and group-executable set-group-ID), so every chmod comes after it.
        records.forEach { (name, meta) ->
            if (meta.uid != 0L || meta.gid != 0L) output.append("chown\n+").append(meta.uid.toString()).append(":+")
                .append(meta.gid.toString()).append('\n').append(guestPath(name)).append('\n')
        }
        records.forEach { (name, meta) -> output.append("chmod\n").append("%05o".format(meta.permissions)).append('\n').append(guestPath(name)).append('\n') }
    }

    companion object {
        /** The list file, written in the restored rootfs and removed after the command. */
        const val LIST = ".terminal-ue2-restore"

        /**
         * Reads one operation name, then its arguments, one per line with `read -r`, so blanks and
         * backslashes stay literal. Names are never followed: lists hold no symbolic links, ue2's
         * chown gets -h, and an unknown or truncated record stops the command with an error.
         */
        const val SCRIPT = "while IFS= read -r op; do case \"\$op\" in " +
            "ln) IFS= read -r a && IFS= read -r b && ln -- \"\$a\" \"\$b\" ;; " +
            "mknod) IFS= read -r t && IFS= read -r x && IFS= read -r y && IFS= read -r p && mknod -- \"\$p\" \"\$t\" \"\$x\" \"\$y\" ;; " +
            "chown) IFS= read -r o && IFS= read -r p && chown -h -- \"\$o\" \"\$p\" ;; " +
            "chmod) IFS= read -r m && IFS= read -r p && chmod -- \"\$m\" \"\$p\" ;; " +
            "*) false ;; esac || exit 1; done < \"\$1\""

        /** The guest path of an archive name: home is bound at /root, rootfs is /. */
        fun guestPath(name: String): String {
            if ('\n' in name || '\u0000' in name) throw RuntimeUserArgumentException(R.string.l10n_rt_ue2_restore_name_newline, name.replace("\n", "\\n"))
            return when {
                name == "home" -> "/root"
                name.startsWith("home/") -> "/root/" + name.removePrefix("home/")
                name == "rootfs/root" || name.startsWith("rootfs/root/") -> throw RuntimeUserArgumentException(
                    R.string.l10n_rt_ue2_rootfs_root_hidden, name.removePrefix("rootfs"))
                name == "rootfs" -> "/"
                name.startsWith("rootfs/") -> "/" + name.removePrefix("rootfs/")
                else -> throw RuntimeUserArgumentException(R.string.l10n_rt_ue2_backup_components, name)
            }
        }

        /** A hard link joins two names of one component; ue2 refuses links across its binds. */
        fun checkLink(existing: String, name: String) {
            requireUser(existing.substringBefore('/') == name.substringBefore('/'), UE2_CROSS_LINK)
            guestPath(existing)
            guestPath(name)
        }

        /** One finite ue2 command in the restored [rootfs], with [home] at /root and the store when used. */
        fun command(engine: RootlessEngine.Ue2, rootfs: Path, home: Path, store: Path?, forceEmulation: Boolean): List<String> = buildList {
            add(engine.executable.absolutePath)
            addAll(listOf("--rootfs", ue2CleanPath(rootfs.toString(), "rootfs")))
            addAll(ue2BindOptions(listOf(RootlessBind(home.toString(), "/root"))))
            if (store != null) addAll(listOf("--link-store", ue2CleanPath(store.toString(), "link store")))
            if (forceEmulation) add("--emulate-links")
            addAll(listOf("--kill-on-exit", "--cwd", "/", "--", "/bin/sh", "-c", SCRIPT, "terminal-ue2-restore", "/$LIST"))
        }
    }
}

/**
 * What a ue2 restore needs from this app build: the engine, the device's hard-link behaviour and
 * the identities its guest view is computed with. Absent (null) in builds without ue2.
 */
class Ue2RestoreSupport internal constructor(
    private val engine: () -> RootlessEngine.Ue2,
    private val realUid: Long,
    private val realGid: Long,
    private val xattrs: Ue2Xattrs,
    private val forceEmulation: () -> Boolean = { Ue2LinkStore.debugOverrideRequested() },
    private val keepsHardLinks: (Path) -> Boolean = { rootlessStorageKeepsHardLinks(it) },
    private val run: (List<String>, Path, () -> Unit) -> Unit = { command, rootfs, checkCancellation ->
        Ue2LinkStore.runEngineCommand(command, rootfs, checkCancellation, Ue2LinkStore.HARD_LINK_TIMEOUT_MS,
            runtimeText(R.string.l10n_rt_ue2_restore_timeout)) { code, tail -> runtimeText(R.string.l10n_rt_ue2_restore_failed, code, tail) }
    },
) {
    /**
     * Gives the extracted, verified, unpublished Environment at [root] the storage format of a fresh
     * ue2 installation (native hard links when the device keeps them, otherwise the link store),
     * then applies [plan] with one engine command and checks the result through the guest view.
     */
    internal fun prepare(root: Path, plan: Ue2RestorePlan, checkCancellation: () -> Unit) {
        val rootfs = root.resolve("rootfs")
        val home = root.resolve("home")
        val requested = forceEmulation()
        val format = Ue2LinkStore.selectFormat(null, requested) { keepsHardLinks(root) }
        val linkStore = format == RootlessStorageFormat.LaunchFormat.UE2_LINK_STORE
        val forced = requested && linkStore
        val store = Ue2LinkStore.directory(root)
        val rootfsMode = Files.getAttribute(rootfs, "unix:mode", NOFOLLOW_LINKS) as Int and Ue2GuestMeta.PERMISSIONS
        try {
            if (linkStore) {
                Ue2LinkStore.create(store, forced)
                RootlessStorageFormat.prepareUe2LinkStoreInstallation(rootfs)
            } else try {
                RootlessStorageFormat.prepareNewInstallation(rootfs, RootlessStorageFormat.LaunchFormat.NATIVE)
            } catch (refused: IllegalArgumentException) {
                throw RuntimeUserStateException(Ue2LinkStore.UE2_RESTORED_NATIVE_REFUSED, cause = refused)
            }
        } finally {
            // Those helpers restore only the rwx bits; keep any special bits of the rootfs.
            Files.setAttribute(rootfs, "unix:mode", rootfsMode)
        }
        checkCancellation()
        if (!plan.commandIsEmpty) {
            val list = rootfs.resolve(Ue2RestorePlan.LIST)
            try {
                Files.newBufferedWriter(list, Charsets.UTF_8, CREATE_NEW, WRITE).use(plan::writeList)
                run(Ue2RestorePlan.command(engine(), rootfs, home, store.takeIf { linkStore }, forced), rootfs, checkCancellation)
            } finally {
                Files.deleteIfExists(list)
            }
            // The archive's own /bin/sh has just run here: from now on the tree is untrusted, so no
            // name is resolved through a symbolic link and no time is set through one.
            plan.links.forEach { (_, name) ->
                if (untrusted(root, root.resolve(name))?.isRegularFile != true) userError(R.string.l10n_rt_ue2_link_not_created, Ue2RestorePlan.guestPath(name))
            }
            val view = Ue2GuestView(store.takeIf { linkStore }, realUid, realGid, xattrs)
            plan.records.forEach { (name, expected) ->
                checkCancellation()
                val path = root.resolve(name)
                val attributes = untrusted(root, path)?.takeIf { it.isDirectory || it.isRegularFile }
                val actual = attributes?.let { view.entry(path, it).meta }
                if (!(actual != null && actual.uid == expected.uid && actual.gid == expected.gid && actual.mode == expected.mode &&
                    (!expected.isDevice || actual.rdev == expected.rdev))) userError(R.string.l10n_rt_ue2_meta_not_restored, Ue2RestorePlan.guestPath(name))
            }
        }
        // A device node is never a stub (devices are never hard-linked), so its time can be set here.
        plan.deviceTimes.forEach { (name, time) -> setTime(root, root.resolve(name), time, directory = false) }
        // The marker, the list and new names changed directory times; ue2 never stubs a directory.
        plan.directories.asReversed().forEach { (directory, time) -> setTime(root, directory, time, directory = true) }
        // Last, as a record names the file's time and size: give each file its capabilities and the
        // marker that tells the engine to look for them, keeping the guest view it has.
        val view = Ue2GuestView(store.takeIf { linkStore }, realUid, realGid, xattrs)
        plan.capabilities.forEach { (name, value) ->
            checkCancellation()
            val path = root.resolve(name)
            val attributes = untrusted(root, path)?.takeIf { it.isDirectory || it.isRegularFile }
                ?: userError(R.string.l10n_rt_ue2_meta_not_restored, Ue2RestorePlan.guestPath(name))
            val entry = view.entry(path, attributes)
            val mode = Files.getAttribute(entry.content, "unix:mode", NOFOLLOW_LINKS) as Int
            if (!Ue2GuestMeta.marked(mode)) {
                // The marked host mode first: it gives the owner the write access a user attribute
                // needs, and a marked file without a record still shows the same default view.
                val owner = if (entry.hostKind == Ue2GuestMeta.S_IFDIR) OWNER_DIRECTORY else OWNER_READ_WRITE
                Files.setAttribute(entry.content, "unix:mode", entry.meta.permissions or owner or Ue2GuestMeta.MARK)
                xattrs.write(entry.content, Ue2GuestMeta.NAME, entry.meta.encode())
            }
            val now = Files.readAttributes(entry.content, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            xattrs.write(entry.content, Ue2Capabilities.NAME, Ue2Capabilities.encode(value, now))
            val restored = view.entry(path, untrusted(root, path)!!)
            if (!(restored.capabilities contentEquals value && restored.meta == entry.meta))
                userError(R.string.l10n_rt_ue2_meta_not_restored, Ue2RestorePlan.guestPath(name))
        }
    }

    private companion object {
        const val OWNER_DIRECTORY = 448 // 0700
        const val OWNER_READ_WRITE = 384 // 0600

        /**
         * The attributes of [path] below [root], read without following it, or null when it is
         * missing. Fails when any directory on the way is not a real directory (a symbolic link).
         */
        fun untrusted(root: Path, path: Path): BasicFileAttributes? {
            checkUser(path.normalize() == path && path.startsWith(root), UE2_RESTORE_TREE_CHANGED)
            var part = root
            root.relativize(path).toList().dropLast(1).forEach { component ->
                part = part.resolve(component)
                checkUser(Files.isDirectory(part, NOFOLLOW_LINKS), UE2_RESTORE_TREE_CHANGED)
            }
            return try {
                Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            } catch (_: NoSuchFileException) {
                null
            }
        }

        /** Sets the time of a directory (or a device's regular host file) without following links. */
        fun setTime(root: Path, path: Path, time: Long, directory: Boolean) {
            val attributes = if (path == root) Files.readAttributes(root, BasicFileAttributes::class.java, NOFOLLOW_LINKS) else untrusted(root, path)
            checkUser(attributes != null && if (directory) attributes.isDirectory else attributes.isRegularFile, UE2_RESTORE_TREE_CHANGED)
            Files.getFileAttributeView(path, BasicFileAttributeView::class.java, NOFOLLOW_LINKS).setTimes(FileTime.fromMillis(time), null, null)
        }
    }
}

/** User-facing refusals of ue2 backups and restores (runtime string resources). */
internal val UE2_DATA_NEEDS_FULL = R.string.l10n_rt_ue2_data_needs_full
internal val UE2_RESTORE_TREE_CHANGED = R.string.l10n_rt_ue2_restore_tree_changed
internal val UE2_STORE_MISSING = R.string.l10n_rt_ue2_store_missing
internal val UE2_STORE_AMBIGUOUS = R.string.l10n_rt_ue2_store_ambiguous
internal val UE2_CROSS_LINK = R.string.l10n_rt_ue2_cross_link
internal val UE2_DEVICE_LINK = R.string.l10n_rt_ue2_device_link
internal val UE2_WORKSPACE_REFUSED = R.string.l10n_rt_ue2_workspace_refused
internal val UE2_RESTORE_UNAVAILABLE = R.string.l10n_rt_ue2_restore_unavailable
