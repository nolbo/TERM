package dev.terminal.runtime.backup

import dev.terminal.runtime.R
import dev.terminal.runtime.runtimeText
import dev.terminal.runtime.runtimeUserMessage
import dev.terminal.runtime.rootless.RootlessEngine
import dev.terminal.runtime.rootless.RootlessStorageFormat
import dev.terminal.runtime.rootless.Ue2LinkStore
import dev.terminal.runtime.session.*
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPOutputStream
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** ue2 backups record the guest view and restore it with one engine command (docs/BACKUP_RESTORE.md). */
class Ue2BackupTest {
    @get:Rule val temporary = TemporaryFolder()

    // Records follow the inode, as the extended attribute does.
    private val xattrs = hashMapOf<Any, ByteArray>()
    private fun key(path: Path): Any = Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS).fileKey()
    private val capabilityRecords = hashMapOf<Any, ByteArray>()
    private val reader = object : Ue2Xattrs {
        override fun read(path: Path, name: String): ByteArray? = when (name) {
            Ue2GuestMeta.NAME -> xattrs[key(path)]
            Ue2Capabilities.NAME -> capabilityRecords[key(path)]
            else -> null
        }
        override fun write(path: Path, name: String, value: ByteArray) {
            when (name) {
                Ue2GuestMeta.NAME -> xattrs[key(path)] = value
                Ue2Capabilities.NAME -> capabilityRecords[key(path)] = value
                else -> fail("unexpected attribute $name")
            }
        }
    }
    private val uid by lazy { (Files.getAttribute(temporary.root.toPath(), "unix:uid") as Int).toLong() }
    private val gid by lazy { (Files.getAttribute(temporary.root.toPath(), "unix:gid") as Int).toLong() }

    private fun meta(uid: Long, gid: Long, mode: Int, rdev: Long = 0) = Ue2GuestMeta(uid, gid, mode, rdev)
    private fun reg(mode: Int) = Ue2GuestMeta.S_IFREG or mode
    private fun dir(mode: Int) = Ue2GuestMeta.S_IFDIR or mode

    // --- ue2_core::meta in the test: what the engine writes for a guest view ---------------------

    private fun hostForm(hostKind: Int, meta: Ue2GuestMeta): Pair<Int, Boolean> {
        val guest = meta.permissions
        return when (hostKind) {
            Ue2GuestMeta.S_IFDIR -> {
                val record = meta.needsRecord(hostKind)
                (if (record) guest or 448 or 512 else guest or 448) to record
            }
            else -> {
                val record = meta.needsRecord(hostKind)
                (if (record) guest or 512 or 384 else guest) to record
            }
        }
    }
    private fun hostKind(path: Path) = if (Files.isDirectory(path, NOFOLLOW_LINKS)) Ue2GuestMeta.S_IFDIR else Ue2GuestMeta.S_IFREG
    private fun store(path: Path, meta: Ue2GuestMeta) {
        val (real, record) = hostForm(hostKind(path), meta)
        if (record) xattrs[key(path)] = meta.encode() else xattrs.remove(key(path))
        Files.setAttribute(path, "unix:mode", real)
    }
    private fun modeAfterChown(mode: Int): Int {
        if (mode and Ue2GuestMeta.S_IFMT != Ue2GuestMeta.S_IFREG) return mode
        var result = mode and 2048.inv()
        if (result and 8 != 0) result = result and 1024.inv()
        return result
    }
    private fun writeStub(path: Path, objectNumber: Long, slot: Long) {
        Files.deleteIfExists(path)
        RandomAccessFile(path.toFile(), "rw").use { it.setLength(objectNumber) }
        Files.setLastModifiedTime(path, FileTime.from(slot, TimeUnit.SECONDS))
        Files.setAttribute(path, "unix:mode", Ue2LinkStore.STUB_MODE)
    }

    /** Stands in for libue2: checks what Kotlin left, then performs the listed guest operations. */
    private inner class FakeEngine(private val skip: Set<String> = emptySet()) {
        var list = ""
        var command = emptyList<String>()
        private var nextObject = 0x100L
        private var slot = 1L
        fun run(command: List<String>, directory: Path, @Suppress("UNUSED_PARAMETER") cancel: () -> Unit) {
            this.command = command
            val rootfs = Path.of(command[command.indexOf("--rootfs") + 1])
            assertEquals(rootfs, directory)
            val bind = command[command.indexOf("--bind") + 1]
            assertEquals("/root", bind.substringAfterLast(':'))
            val home = Path.of(bind.substringBeforeLast(':'))
            val store = command.indexOf("--link-store").takeIf { it >= 0 }?.let { Path.of(command[it + 1]) }
            // Kotlin extracted ordinary files only: no records, no stubs, no host hard links. (Genuinely
            // sticky entries without a record, such as /tmp, keep their sticky bit.)
            for (tree in listOf(rootfs, home)) Files.walkFileTree(tree, object : SimpleFileVisitor<Path>() {
                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    if (attrs.isRegularFile) {
                        assertNotEquals(file.toString(), Ue2LinkStore.STUB_MODE, (Files.getAttribute(file, "unix:mode", NOFOLLOW_LINKS) as Int) and 4095)
                        assertEquals(file.toString(), 1, Files.getAttribute(file, "unix:nlink", NOFOLLOW_LINKS) as Int)
                    }
                    return FileVisitResult.CONTINUE
                }
            })
            assertTrue(xattrs.keys.none { key -> listOf(rootfs, home).any { tree -> Files.walk(tree).use { s -> s.anyMatch { key(it) == key } } } })
            list = Files.readString(rootfs.resolve(command.last().removePrefix("/")))
            fun host(guest: String): Path = if (guest == "/root" || guest.startsWith("/root/")) home.resolve(guest.removePrefix("/root").removePrefix("/"))
                else rootfs.resolve(guest.removePrefix("/"))
            fun data(path: Path): Path = store?.let { s -> Ue2LinkStore.stubOf(path)?.let { Ue2LinkStore.dataPath(s, it) } } ?: path
            val view = Ue2GuestView(null, uid, gid, reader)
            val lines = ArrayDeque(list.removeSuffix("\n").split("\n"))
            while (lines.isNotEmpty()) when (val op = lines.removeFirst()) {
                in skip -> repeat(if (op == "mknod") 4 else 2) { lines.removeFirst() }
                "ln" -> {
                    val existing = host(lines.removeFirst())
                    val name = host(lines.removeFirst())
                    if (store == null) Files.createLink(name, existing) else {
                        val objectNumber = Ue2LinkStore.stubOf(existing)?.objectNumber ?: nextObject++.also { number ->
                            val target = Files.createDirectories(store.resolve(java.lang.Long.toHexString(number))).resolve("data")
                            Files.move(existing, target)
                            writeStub(existing, number, slot++)
                        }
                        writeStub(name, objectNumber, slot++)
                    }
                }
                "mknod" -> {
                    val type = lines.removeFirst()
                    val major = lines.removeFirst().toLong()
                    val minor = lines.removeFirst().toLong()
                    val path = Files.createFile(host(lines.removeFirst()))
                    val rdev = (minor and 0xff) or ((major and 0xfff) shl 8) or ((minor and 0xff.toLong().inv()) shl 12)
                    store(path, meta(0, 0, (if (type == "c") Ue2GuestMeta.S_IFCHR else Ue2GuestMeta.S_IFBLK) or 420, rdev))
                }
                "chown" -> {
                    val owner = lines.removeFirst()
                    val path = data(host(lines.removeFirst()))
                    val current = view.view(path)
                    val (newUid, newGid) = owner.split(':').map { it.removePrefix("+").toLong() }
                    store(path, current.copy(uid = newUid, gid = newGid, mode = modeAfterChown(current.mode)))
                }
                "chmod" -> {
                    val mode = lines.removeFirst().toInt(8)
                    val path = data(host(lines.removeFirst()))
                    val current = view.view(path)
                    store(path, current.copy(mode = (current.mode and Ue2GuestMeta.S_IFMT) or mode))
                }
                else -> fail("unknown operation $op")
            }
        }
    }

    // --- Fixtures ------------------------------------------------------------------------------

    private class Fixture(val files: File, val registry: EnvironmentRegistry, val environment: Environment, val root: Path,
        val home: Path, val rootfs: Path, val store: Path?)

    private fun write(root: Path, name: String, text: String): Path {
        val path = root.resolve(name); Files.createDirectories(path.parent)
        return Files.writeString(path, text)
    }

    private fun fixture(linkStore: Boolean, full: Boolean = true): Fixture {
        val files = temporary.newFolder()
        val registry = EnvironmentRegistry(files)
        val environment = Environment.create(SessionRuntime.ROOTLESS, "ue2 Debian", rootlessEngine = RootlessEngine.UE2)
        registry.transaction { save(SessionProfile("source-profile", "Shell", SessionRuntime.ROOTLESS, "/bin/sh", environmentId = environment.id), environment) }
        val root = registry.storage.root(environment.storageKey).toPath()
        val home = Files.createDirectories(root.resolve("home"))
        val rootfs = Files.createDirectories(root.resolve("rootfs"))
        val store = if (linkStore) root.resolve(Ue2LinkStore.DIRECTORY).also { Ue2LinkStore.create(it, false) } else null
        write(home, ".profile", "export TEST=1\n")
        if (full) {
            write(rootfs, "etc/os-release", "ID=debian\n")
            for (name in listOf("bin/sh", "usr/bin/apt", "usr/bin/apt-get", "usr/bin/dpkg")) {
                val executable = write(rootfs, name, "")
                Files.write(executable, ByteArray(20).also { header -> byteArrayOf(127, 69, 76, 70, 2, 1).copyInto(header); header[18] = 183.toByte() })
                Files.setAttribute(executable, "unix:mode", 493)
            }
            write(rootfs, "var/lib/dpkg/status", "Package: bash\nStatus: install ok installed\n")
            write(rootfs, "root/.bashrc", "# hidden by the home bind\n")
            Files.createDirectories(rootfs.resolve("tmp"))
            write(rootfs, ".terminal-storage-format", if (linkStore) "ue2-link-store-1\n" else "native-hardlinks-1\n")
        }
        return Fixture(files, registry, environment, root, home, rootfs, store)
    }

    /** Guest metadata a Debian guest typically creates, in ue2's host representation. */
    private fun populate(f: Fixture) {
        store(write(f.rootfs, "etc/shadow", "root:*:1::::::\n"), meta(0, 42, reg(416))) // root:shadow 0640
        write(f.rootfs, "usr/bin/passwd", "setuid root").also { Files.setAttribute(it, "unix:mode", 2541) } // 04755, default view
        store(Files.createDirectories(f.rootfs.resolve("home/user")), meta(1000, 1000, dir(493)))
        write(f.rootfs, "home/user/notes", "user file").also { store(it, meta(1000, 1000, reg(420))) }
        store(Files.createDirectories(f.rootfs.resolve("srv/locked")), meta(0, 0, dir(320))) // 0500: owner rwx missing
        Files.setAttribute(f.rootfs.resolve("tmp"), "unix:mode", 1023) // genuinely sticky 01777, no record
        write(f.rootfs, "etc/sticky-file", "plain").also { Files.setAttribute(it, "unix:mode", 932) } // 01644 without record
        store(Files.createFile(f.rootfs.resolve("srv/null")), meta(0, 0, Ue2GuestMeta.S_IFCHR or 438, (1L shl 8) or 3))
        store(write(f.rootfs, "srv/exactly-sticky", "looks like a stub"), meta(0, 0, reg(512)))
        Files.createSymbolicLink(f.rootfs.resolve("usr/bin/view"), Path.of("passwd"))
        // Targets exactly as the guest wrote them: absolute, unnormalised, and guest paths below /data.
        Files.createSymbolicLink(f.rootfs.resolve("usr/bin/editor"), Path.of("/etc/alternatives/editor"))
        Files.createSymbolicLink(f.rootfs.resolve("usr/bin/dotted"), Path.of("./a/../passwd"))
        Files.createSymbolicLink(f.rootfs.resolve("usr/bin/data"), Path.of("/data/local/tool"))
        Files.createSymbolicLink(f.home.resolve("share"), Path.of("/usr/share"))
        // Root-owned files without owner read: host mode = guest mode, and a marked one has no readable record.
        write(f.rootfs, "srv/mode-zero", "unreadable").also { Files.setAttribute(it, "unix:mode", 0) }
        write(f.rootfs, "srv/marked-write-only", "marked").also { Files.setAttribute(it, "unix:mode", 640) } // 01200
        write(f.home, ".ssh/id", "key").also { Files.setAttribute(it, "unix:mode", 384) }
        // Hard links: a setuid group owned by 1000 in rootfs and an ordinary group in home.
        if (f.store != null) {
            val data = write(f.store, "2a/data", "linked setuid").also { store(it, meta(1000, 1000, reg(2536))) } // 04750
            listOf("usr/bin/linked-a", "usr/bin/linked-b").forEachIndexed { slot, name -> writeStub(f.rootfs.resolve(name), 0x2a, slot.toLong()) }
            write(f.store, "2b/data", "home linked")
            listOf("h1", "h2", "deep/h3").forEachIndexed { slot, name ->
                Files.createDirectories(f.home.resolve(name).parent); writeStub(f.home.resolve(name), 0x2b, slot.toLong())
            }
            assertTrue(Files.isRegularFile(data))
        } else {
            val first = write(f.rootfs, "usr/bin/linked-a", "linked setuid").also { store(it, meta(1000, 1000, reg(2536))) }
            Files.createLink(f.rootfs.resolve("usr/bin/linked-b"), first)
            val home = write(f.home, "h1", "home linked")
            Files.createLink(f.home.resolve("h2"), home)
            Files.createDirectories(f.home.resolve("deep")); Files.createLink(f.home.resolve("deep/h3"), home)
        }
    }

    private fun source(f: Fixture, full: Boolean = true) = TermBackupArchive.Source(
        mapOf("home" to f.home, "rootfs" to f.rootfs, "workspace" to f.root.resolve("workspace")),
        if (full) setOf("home", "rootfs") else setOf("home"), true, ue2 = Ue2GuestView(f.store, uid, gid, reader))

    private fun manifest(f: Fixture, full: Boolean = true): BackupManifest {
        val inventory = TermBackupArchive().inventory(source(f, full))
        val format = if (inventory.ue2Capabilities > 0) BackupManifest.UE2_GUEST_VIEW_CAPABILITIES else BackupManifest.UE2_GUEST_VIEW
        return BackupManifest(if (full) BackupKind.FULL else BackupKind.DATA, f.environment, "arm64-v8a", "0.15.0-test",
            format, BackupWorkspace.NONE, emptyList(), inventory.bytes, inventory.entries)
    }

    private fun backup(f: Fixture, full: Boolean = true, password: String = ""): ByteArray = ByteArrayOutputStream().also {
        TermBackupArchive().write(it, password.toCharArray(), manifest(f, full), source(f, full))
    }.toByteArray()

    private fun support(engine: FakeEngine, keepsHardLinks: Boolean) = Ue2RestoreSupport({ RootlessEngine.Ue2(File("/apk/lib/libue2.so")) },
        uid, gid, reader, forceEmulation = { false }, keepsHardLinks = { keepsHardLinks }, run = engine::run)

    private fun restore(f: Fixture, bytes: ByteArray, support: Ue2RestoreSupport?, password: String = ""): Environment =
        EnvironmentRestore(f.files, f.registry, ue2 = support).restore(UUID.randomUUID().toString(), ByteArrayInputStream(bytes),
            password.toCharArray(), "arm64-v8a", true)

    /** Reads a file the way the backup does, even without host owner read, and puts its mode back. */
    private fun readBytes(path: Path): ByteArray {
        val mode = Files.getAttribute(path, "unix:mode") as Int and 4095
        if (mode and 256 != 0) return Files.readAllBytes(path)
        Files.setAttribute(path, "unix:mode", mode or 256)
        try { return Files.readAllBytes(path) } finally { Files.setAttribute(path, "unix:mode", mode) }
    }

    /** Everything the guest sees below home (at /root) and rootfs (at /), by archive name. */
    private data class Seen(val kind: String, val meta: Ue2GuestMeta?, val time: Long?, val content: String?, val identity: Any?)
    private fun guestView(root: Path, store: Path?): Pair<Map<String, Seen>, Set<Set<String>>> {
        val view = Ue2GuestView(store, uid, gid, reader)
        val seen = sortedMapOf<String, Seen>()
        for (component in listOf("home", "rootfs")) {
            val base = root.resolve(component)
            Files.walkFileTree(base, object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                    val name = listOf(component, base.relativize(dir).toString()).filter(String::isNotEmpty).joinToString("/")
                    seen[name] = Seen("dir", view.entry(dir, attrs).meta, attrs.lastModifiedTime().toMillis(), null, null)
                    return if (name == "rootfs/tmp") FileVisitResult.SKIP_SUBTREE else FileVisitResult.CONTINUE
                }
                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    val name = "$component/${base.relativize(file)}"
                    if (name == "rootfs/${RootlessStorageFormat.MARKER}") return FileVisitResult.CONTINUE
                    seen[name] = if (attrs.isSymbolicLink) Seen("link", null, null, Files.readSymbolicLink(file).toString(), null) else {
                        val entry = view.entry(file, attrs)
                        Seen("file", entry.meta, entry.attributes.lastModifiedTime().toMillis(), java.util.Base64.getEncoder().encodeToString(readBytes(entry.content)), entry.identity)
                    }
                    return FileVisitResult.CONTINUE
                }
            })
        }
        val groups = seen.entries.filter { it.value.identity != null }.groupBy({ it.value.identity }, { it.key })
            .values.filter { it.size > 1 }.map { it.toSet() }.toSet()
        return seen.mapValues { it.value.copy(identity = null) } to groups
    }

    // --- Tests ---------------------------------------------------------------------------------

    @Test fun recordsDecodeExactlyAsMetaRsEncodesThem() {
        // meta.rs records_round_trip: Meta { uid: 1000, gid: 100, mode: S_IFCHR | 0o620, rdev: (4 << 8) | 1 }
        val bytes = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN).put("UE2M".toByteArray())
            .putInt(1000).putInt(100).putInt(Ue2GuestMeta.S_IFCHR or 400).putLong((4L shl 8) or 1).array()
        val decoded = Ue2GuestMeta.decode(bytes)
        assertEquals(meta(1000, 100, Ue2GuestMeta.S_IFCHR or 400, (4L shl 8) or 1), decoded)
        assertArrayEquals(bytes, decoded!!.encode())
        assertEquals(4L, decoded.major); assertEquals(1L, decoded.minor)
        // The kernel's dev_t split, as ue2's decode_dev: major 259, minor 65537.
        val large = meta(0, 0, Ue2GuestMeta.S_IFBLK or 432, 1L or (259L shl 8) or (65536L shl 12))
        assertEquals(259L, large.major); assertEquals(65537L, large.minor)
        assertEquals(4294967295L, Ue2GuestMeta.decode(meta(4294967295L, 0, reg(420)).encode())!!.uid)
        assertNull(Ue2GuestMeta.decode(ByteArray(24)))
        assertNull(Ue2GuestMeta.decode(bytes.copyOf(20)))
        assertNull(Ue2GuestMeta.decode(bytes.copyOf(25)))
        assertNull(Ue2GuestMeta.decode(null))
        // host_form's record decisions (meta.rs defaults_need_no_record / ..._are_recorded).
        assertFalse(meta(0, 0, reg(420)).needsRecord(Ue2GuestMeta.S_IFREG))
        assertFalse(meta(0, 0, reg(2541)).needsRecord(Ue2GuestMeta.S_IFREG))
        assertFalse(meta(0, 0, dir(1023)).needsRecord(Ue2GuestMeta.S_IFDIR))
        assertTrue(meta(1000, 1000, reg(384)).needsRecord(Ue2GuestMeta.S_IFREG))
        assertTrue(meta(0, 5, reg(0)).needsRecord(Ue2GuestMeta.S_IFREG))
        assertTrue(meta(0, 0, dir(0)).needsRecord(Ue2GuestMeta.S_IFDIR))
        assertTrue(meta(0, 0, reg(512)).needsRecord(Ue2GuestMeta.S_IFREG))
        assertTrue(meta(0, 0, Ue2GuestMeta.S_IFCHR or 438, 259).needsRecord(Ue2GuestMeta.S_IFREG))
        // meta::marked: the sticky bit on a directory or file that is not a stub.
        assertFalse(Ue2GuestMeta.marked(reg(420)))
        assertTrue(Ue2GuestMeta.marked(reg(896)))
        assertTrue(Ue2GuestMeta.marked(dir(1023)))
        assertFalse(Ue2GuestMeta.marked(reg(512)))
        assertFalse(Ue2GuestMeta.marked(4096 or 932))
        assertEquals(Ue2GuestMeta.S_IFCHR or 438, Ue2GuestMeta.recordedMode(reg(950), meta(0, 0, Ue2GuestMeta.S_IFCHR or 438, 259)))
        assertEquals(Ue2GuestMeta.S_IFDIR, Ue2GuestMeta.recordedMode(dir(960), meta(0, 0, Ue2GuestMeta.S_IFDIR)))
    }

    @Test fun defaultViewIsComputedLikeTheEngineAndUnreadableRecordsFailClosed() {
        val root = temporary.newFolder("view").toPath()
        val view = Ue2GuestView(null, uid, gid, reader)
        val plain = write(root, "plain", "x").also { Files.setAttribute(it, "unix:mode", 420) }
        assertEquals(meta(0, 0, reg(420)), view.view(plain))
        val sticky = write(root, "sticky", "x").also { Files.setAttribute(it, "unix:mode", 932) }
        assertEquals("a marker without a record is the plain host mode", meta(0, 0, reg(932)), view.view(sticky))
        val owned = write(root, "owned", "x").also { store(it, meta(1000, 1000, reg(416))) }
        assertEquals("host_form: guest | marker | owner rw", 928, (Files.getAttribute(owned, "unix:mode") as Int) and 4095) // 01640
        assertEquals(meta(1000, 1000, reg(416)), view.view(owned))
        val tmp = Files.createDirectory(root.resolve("tmp")).also { Files.setAttribute(it, "unix:mode", 1023) }
        assertEquals(meta(0, 0, dir(1023)), view.view(tmp))
        val home = Files.createDirectory(root.resolve("home")).also { store(it, meta(1000, 1000, dir(493))) }
        assertEquals(meta(1000, 1000, dir(493)), view.view(home))
        val device = Files.createFile(root.resolve("null")).also { store(it, meta(0, 0, Ue2GuestMeta.S_IFCHR or 438, 259)) }
        assertEquals(meta(0, 0, Ue2GuestMeta.S_IFCHR or 438, 259), view.view(device))
        // Like Meta::decode in the engine, a malformed record reads as no record.
        val malformed = write(root, "malformed", "x").also { Files.setAttribute(it, "unix:mode", 896 or 420); xattrs[key(it)] = ByteArray(24) }
        assertEquals(meta(0, 0, reg(932)), view.view(malformed))
        // Any failure other than "no record" stops the backup instead of dropping metadata.
        val failing = Ue2GuestView(null, uid, gid, object : Ue2Xattrs {
            override fun read(path: Path, name: String): ByteArray? = throw IOException("EACCES")
            override fun write(path: Path, name: String, value: ByteArray) = throw IOException("EACCES")
        })
        assertTrue(runCatching { failing.view(owned) }.exceptionOrNull() is IOException)
        assertEquals("unmarked files never read the attribute", meta(0, 0, reg(420)), failing.view(plain))
        // Without owner read the engine's getxattr fails with EACCES and it shows the default view.
        val writeOnly = write(root, "write-only", "x").also { Files.setAttribute(it, "unix:mode", 640) } // 01200
        assertEquals(meta(0, 0, reg(640)), failing.view(writeOnly))
        // Another host owner shows through, as in the engine's view.
        assertEquals(uid, Ue2GuestView(null, uid + 1, gid, reader).view(plain).uid)
    }

    @Test fun stubsAreBackedUpAsTheirDataWithOneBodyPerObject() {
        val f = fixture(linkStore = true)
        populate(f)
        val inventory = TermBackupArchive().inventory(source(f))
        val view = Ue2GuestView(f.store, uid, gid, reader)
        val stub = f.rootfs.resolve("usr/bin/linked-a")
        val entry = view.entry(stub, Files.readAttributes(stub, BasicFileAttributes::class.java, NOFOLLOW_LINKS))
        assertEquals(f.store!!.resolve("2a/data"), entry.content)
        assertEquals("ue2-object:42", entry.identity)
        assertEquals(meta(1000, 1000, reg(2536)), entry.meta)
        // Stub sizes are object numbers; each object's data counts once.
        val expected = listOf(".profile", ".ssh/id").sumOf { Files.size(f.home.resolve(it)) } +
            Files.walk(f.rootfs).use { paths -> paths.filter { Files.isRegularFile(it, NOFOLLOW_LINKS) && Ue2LinkStore.stubOf(it) == null &&
                f.rootfs.relativize(it).toString() != RootlessStorageFormat.MARKER }.mapToLong { Files.size(it) }.sum() } +
            "linked setuid".length + "home linked".length
        assertEquals(expected, inventory.bytes)
        // Guest metadata entries plus the extra names of both groups (1 + 2).
        assertEquals(7 + 3, inventory.ue2Commands)
        // A stub whose data is missing fails instead of archiving an empty file.
        Files.delete(f.store.resolve("2b/data"))
        assertEquals(R.string.l10n_rt_ue2_link_data_missing,
            runCatching { TermBackupArchive().inventory(source(f)) }.exceptionOrNull()?.runtimeUserMessage()?.messageRes)
    }

    @Test fun backupsFindTheLinkStoreFromTheStorageFormatOnly() {
        val linked = fixture(linkStore = true)
        assertEquals(linked.store, ue2BackupStore(linked.root))
        // A link-store Environment without its store never archives stubs as their zero-filled host size.
        Files.delete(linked.store!!)
        assertEquals(runtimeText(UE2_STORE_MISSING), runCatching { ue2BackupStore(linked.root) }.exceptionOrNull()?.message)
        // A leftover store beside a native rootfs is not used: the engine runs without --link-store there.
        val native = fixture(linkStore = false)
        Files.createDirectory(native.root.resolve(Ue2LinkStore.DIRECTORY))
        assertNull(ue2BackupStore(native.root))
        // Without a rootfs, a remaining store makes home stubs undecidable.
        val data = fixture(linkStore = false, full = false)
        Files.delete(data.rootfs)
        assertNull(ue2BackupStore(data.root))
        Files.createDirectory(data.root.resolve(Ue2LinkStore.DIRECTORY))
        assertEquals(runtimeText(UE2_STORE_AMBIGUOUS), runCatching { ue2BackupStore(data.root) }.exceptionOrNull()?.message)
    }

    @Test fun linkStoreBackupRoundTripsTheGuestViewIntoANewNativeEnvironment()= roundTrip(sourceLinkStore = true, keepsHardLinks = true)
    @Test fun nativeBackupRoundTripsTheGuestViewIntoANewLinkStoreEnvironment() = roundTrip(sourceLinkStore = false, keepsHardLinks = false)

    private fun roundTrip(sourceLinkStore: Boolean, keepsHardLinks: Boolean) {
        val f = fixture(sourceLinkStore)
        populate(f)
        val (before, groups) = guestView(f.root, f.store)
        assertEquals(setOf(setOf("rootfs/usr/bin/linked-a", "rootfs/usr/bin/linked-b"), setOf("home/h1", "home/h2", "home/deep/h3")), groups)
        val engine = FakeEngine()
        val bytes = backup(f, password = "correct horse")
        // Owner read was added only while copying.
        assertEquals(0, (Files.getAttribute(f.rootfs.resolve("srv/mode-zero"), "unix:mode") as Int) and 4095)
        assertEquals(640, (Files.getAttribute(f.rootfs.resolve("srv/marked-write-only"), "unix:mode") as Int) and 4095)
        val restored = restore(f, bytes, support(engine, keepsHardLinks), "correct horse")
        assertEquals(RootlessEngine.UE2, restored.runtimeMetadata.engine)
        assertNotEquals(f.environment.storage.id, restored.storage.id)
        val root = f.registry.storage.root(restored.storageKey).toPath()
        val store = root.resolve(Ue2LinkStore.DIRECTORY).takeIf { !keepsHardLinks }
        assertEquals(!keepsHardLinks, Files.isDirectory(root.resolve(Ue2LinkStore.DIRECTORY)))
        assertEquals(if (keepsHardLinks) RootlessStorageFormat.LaunchFormat.NATIVE else RootlessStorageFormat.LaunchFormat.UE2_LINK_STORE,
            RootlessStorageFormat.resolveForLaunch(root.resolve("rootfs")))
        assertFalse("a ue2 restore pins no data format", Files.exists(root.resolve(".terminal-data-storage-format")))
        assertFalse(Files.exists(root.resolve("rootfs/${Ue2RestorePlan.LIST}")))
        assertEquals(!keepsHardLinks, "--link-store" in engine.command)
        assertEquals("/apk/lib/libue2.so", engine.command.first())
        // One command: links, devices, owners, then modes (chown clears set-user-ID).
        val operations = engine.list.split("\n").filter { it in setOf("ln", "mknod", "chown", "chmod") }
        assertEquals(operations.sortedBy { listOf("ln", "mknod", "chown", "chmod").indexOf(it) }, operations)
        assertEquals(3, operations.count { it == "ln" })
        assertTrue(engine.list.contains("chown\n+0:+42\n/etc/shadow\n"))
        assertTrue(engine.list.contains("chmod\n00640\n/etc/shadow\n"))
        assertTrue(engine.list.contains("mknod\nc\n1\n3\n/srv/null\n"))
        assertTrue(engine.list.contains("chmod\n00500\n/srv/locked\n"))
        assertFalse("default views need no command", engine.list.contains("/usr/bin/passwd") || engine.list.contains("/tmp\n"))
        val (after, restoredGroups) = guestView(root, store)
        assertEquals(before, after)
        assertEquals(groups, restoredGroups)
        // Hidden rootfs /root data and default host modes are ordinary files.
        assertEquals(2541, (Files.getAttribute(root.resolve("rootfs/usr/bin/passwd"), "unix:mode") as Int) and 4095)
        assertEquals(Path.of("passwd"), Files.readSymbolicLink(root.resolve("rootfs/usr/bin/view")))
        assertEquals("/etc/alternatives/editor", Files.readSymbolicLink(root.resolve("rootfs/usr/bin/editor")).toString())
        assertEquals("./a/../passwd", Files.readSymbolicLink(root.resolve("rootfs/usr/bin/dotted")).toString())
        assertEquals("/usr/share", Files.readSymbolicLink(root.resolve("home/share")).toString())
        assertEquals("unreadable", String(readBytes(root.resolve("rootfs/srv/mode-zero"))))
        // Source isolation.
        Files.writeString(root.resolve("home/.profile"), "restored only")
        assertEquals("export TEST=1\n", Files.readString(f.home.resolve(".profile")))
        assertEquals(2, f.registry.transaction { all() }.size)
    }

    /** A `security.capability` value: revision 2, the effective flag and [permitted]. */
    private fun capabilityValue(permitted: Int): ByteArray = ByteBuffer.allocate(20).order(ByteOrder.LITTLE_ENDIAN)
        .putInt(0x02000001).putInt(permitted).putInt(0).putInt(0).putInt(0).array()

    /** What the engine's `caps::store` leaves: the marker with a record, then the capabilities. */
    private fun setCapabilities(path: Path, value: ByteArray) {
        val view = Ue2GuestView(null, uid, gid, reader)
        val meta = view.view(path)
        if (!Ue2GuestMeta.marked(Files.getAttribute(path, "unix:mode") as Int)) {
            xattrs[key(path)] = meta.encode()
            Files.setAttribute(path, "unix:mode", meta.permissions or 384 or Ue2GuestMeta.MARK)
        }
        capabilityRecords[key(path)] = Ue2Capabilities.encode(value, Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS))
    }

    @Test fun capabilitiesSurviveBackupAndRestoreAndNeedTheNewFormat() {
        val f = fixture(linkStore = false)
        val ping = write(f.rootfs, "usr/bin/ping", "ping").also { Files.setAttribute(it, "unix:mode", 365) } // 0555
        val raw = capabilityValue(1 shl 13)
        setCapabilities(ping, raw)
        val tool = write(f.rootfs, "usr/local/bin/tool", "tool").also { store(it, meta(1000, 1000, reg(488))) } // 1000:1000 0750
        val setuid = capabilityValue(1 shl 7)
        setCapabilities(tool, setuid)
        // Written after its capabilities were set: Linux has dropped them.
        val written = write(f.rootfs, "usr/bin/written", "before")
        setCapabilities(written, raw)
        Files.writeString(written, "after, longer")
        val view = Ue2GuestView(null, uid, gid, reader)
        assertArrayEquals(raw, view.capabilities(ping, Files.readAttributes(ping, BasicFileAttributes::class.java, NOFOLLOW_LINKS)))
        assertNull(view.capabilities(written, Files.readAttributes(written, BasicFileAttributes::class.java, NOFOLLOW_LINKS)))
        val inventory = TermBackupArchive().inventory(source(f))
        assertEquals(2, inventory.ue2Capabilities)
        val (before, _) = guestView(f.root, f.store)
        val bytes = backup(f)
        assertEquals(BackupManifest.UE2_GUEST_VIEW_CAPABILITIES, TermBackupArchive().inspect(ByteArrayInputStream(bytes), CharArray(0)).storageFormat)
        // The older format cannot carry them: writing it is refused rather than dropping them.
        val older = manifest(f).copy(storageFormat = BackupManifest.UE2_GUEST_VIEW)
        assertTrue(runCatching { TermBackupArchive().write(ByteArrayOutputStream(), CharArray(0), older, source(f)) }
            .exceptionOrNull() is EnvironmentChangedDuringBackupException)
        for (keepsHardLinks in listOf(true, false)) {
            val restored = restore(f, bytes, support(FakeEngine(), keepsHardLinks))
            val root = f.registry.storage.root(restored.storageKey).toPath()
            val store = root.resolve(Ue2LinkStore.DIRECTORY).takeIf { !keepsHardLinks }
            val after = Ue2GuestView(store, uid, gid, reader)
            fun capabilities(name: String): ByteArray? {
                val path = root.resolve(name)
                return after.entry(path, Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)).capabilities
            }
            assertArrayEquals(raw, capabilities("rootfs/usr/bin/ping"))
            assertArrayEquals(setuid, capabilities("rootfs/usr/local/bin/tool"))
            assertNull(capabilities("rootfs/usr/bin/written"))
            // The guest view is otherwise unchanged, and times are the archived ones.
            assertEquals(before, guestView(root, store).first)
        }
    }

    @Test fun dataBackupsKeepOnlyHomesWithoutGuestMetadataAndRestoreUninstalled() {
        val f = fixture(linkStore = true, full = false)
        write(f.home, "notes", "plain")
        val restored = restore(f, backup(f, full = false), support(FakeEngine(), true))
        assertEquals(RootlessEngine.UE2, restored.runtimeMetadata.engine)
        val root = f.registry.storage.root(restored.storageKey).toPath()
        assertEquals("plain", Files.readString(root.resolve("home/notes")))
        assertFalse(Files.exists(root.resolve("rootfs")))
        assertFalse(Files.exists(root.resolve(".terminal-data-storage-format")))
        // A home that needs the engine (a record or a hard link) has no rootfs to apply it in.
        store(write(f.home, "owned", "x"), meta(1000, 1000, reg(420)))
        assertEquals(runtimeText(UE2_DATA_NEEDS_FULL), runCatching { TermBackupArchive().inventory(source(f, full = false)) }.exceptionOrNull()?.message)
        Files.delete(f.home.resolve("owned"))
        write(f.store!!, "7/data", "linked")
        writeStub(f.home.resolve("a"), 7, 0); writeStub(f.home.resolve("b"), 7, 1)
        assertEquals(runtimeText(UE2_DATA_NEEDS_FULL), runCatching { backup(f, full = false) }.exceptionOrNull()?.message)
    }

    @Test fun unrestorableSourcesFailTheBackupClearly() {
        val f = fixture(linkStore = false)
        store(f.rootfs.resolve("root/.bashrc"), meta(1000, 1000, reg(420)))
        assertTrue(runCatching { TermBackupArchive().inventory(source(f)) }.exceptionOrNull()?.message.orEmpty().contains("/root"))
        store(f.rootfs.resolve("root/.bashrc"), meta(0, 0, reg(420)))
        Files.createLink(f.home.resolve("cross"), f.rootfs.resolve("etc/os-release"))
        assertEquals(runtimeText(UE2_CROSS_LINK), runCatching { TermBackupArchive().inventory(source(f)) }.exceptionOrNull()?.message)
        Files.delete(f.home.resolve("cross"))
        val device = Files.createFile(f.rootfs.resolve("dev-null")).also { store(it, meta(0, 0, Ue2GuestMeta.S_IFCHR or 438, 259)) }
        Files.createLink(f.rootfs.resolve("dev-alias"), device)
        assertEquals(runtimeText(UE2_DEVICE_LINK), runCatching { TermBackupArchive().inventory(source(f)) }.exceptionOrNull()?.message)
        Files.delete(f.rootfs.resolve("dev-alias"))
        TermBackupArchive().inventory(source(f))
        assertTrue(runCatching { source(f).copy(included = setOf("home", "rootfs", "workspace")) }.isFailure)
    }

    @Test fun restoreFailsClosedWithoutTheEngineOrWhenItsCommandFails() {
        val f = fixture(linkStore = true)
        populate(f)
        val bytes = backup(f)
        // Records the fake engine left on deleted staging inodes must not attach to reused inodes.
        val sourceRecords = HashMap(xattrs)
        fun failure(support: Ue2RestoreSupport): Throwable? =
            runCatching { restore(f, bytes, support) }.exceptionOrNull().also { xattrs.clear(); xattrs.putAll(sourceRecords) }
        // Builds without ue2 never turn the backup into a PRoot Environment.
        val missing = runCatching { restore(f, bytes, null) }.exceptionOrNull()
        assertEquals(runtimeText(UE2_RESTORE_UNAVAILABLE), missing?.message)
        val failing = Ue2RestoreSupport({ RootlessEngine.Ue2(File("/apk/lib/libue2.so")) }, uid, gid, reader, { false }, { true },
            run = { _, _, _ -> throw IllegalStateException(runtimeText(R.string.l10n_rt_ue2_restore_failed, 1, "")) })
        assertTrue(runCatching { restore(f, bytes, failing) }.exceptionOrNull()?.message.orEmpty().contains(runtimeText(R.string.l10n_rt_ue2_restore_failed, 1, "")))
        // An engine that exits 0 without applying part of the list is caught by the read-back checks.
        val noMetadata = failure(support(FakeEngine(skip = setOf("mknod", "chown", "chmod")), true))
        assertEquals(noMetadata?.message, R.string.l10n_rt_ue2_meta_not_restored, noMetadata?.runtimeUserMessage()?.messageRes)
        val noLinks = failure(support(FakeEngine(skip = setOf("ln")), true))
        assertEquals(noLinks?.message, R.string.l10n_rt_ue2_link_not_created, noLinks?.runtimeUserMessage()?.messageRes)
        // The archive's shell cannot make Kotlin set times through a symbolic link it left behind.
        val victim = temporary.newFolder("victim").toPath()
        Files.setLastModifiedTime(victim, FileTime.fromMillis(1_000))
        val swapping = FakeEngine()
        val swap = Ue2RestoreSupport({ RootlessEngine.Ue2(File("/apk/lib/libue2.so")) }, uid, gid, reader, { false }, { true },
            run = { command, rootfs, cancel ->
                swapping.run(command, rootfs, cancel)
                Files.move(rootfs.resolve("srv"), rootfs.resolve("srv-moved"))
                Files.createSymbolicLink(rootfs.resolve("srv"), victim)
            })
        assertEquals(runtimeText(UE2_RESTORE_TREE_CHANGED), failure(swap)?.message)
        assertEquals(1_000L, Files.getLastModifiedTime(victim).toMillis())
        assertEquals(listOf(f.environment), f.registry.transaction { all() })
        assertTrue(f.registry.storage.transaction { pendingRestores().isEmpty() })
        assertTrue(File(f.files, ".environment-restores").listFiles().orEmpty().isEmpty())
    }

    @Test fun manifestsOfUe2BackupsAreRejectedByOlderReaders() {
        val f = fixture(linkStore = true)
        val manifest = manifest(f)
        val json = manifest.toJson()
        assertEquals(2, json.getInt("version"))
        assertEquals("ue2", json.getString("engine"))
        assertEquals(BackupManifest.UE2_GUEST_VIEW, json.getString("storageFormat"))
        // Readers before this format accepted version 1 and these storage formats only.
        assertNotEquals(1, json.getInt("version"))
        assertFalse(json.getString("storageFormat") in setOf("native-data-1", "native-hardlinks-1", "emulated-hardlinks-1", "legacy-emulated-hardlinks"))
        assertEquals(manifest, BackupManifest.fromJson(JSONObject(json.toString())))
        assertTrue(runCatching { BackupManifest.fromJson(JSONObject(json.toString()).put("version", 1)) }.isFailure)
        assertTrue(runCatching { BackupManifest.fromJson(JSONObject(json.toString()).apply { remove("engine") }) }.isFailure)
        assertTrue(runCatching { BackupManifest.fromJson(JSONObject(json.toString()).put("version", 3)) }.isFailure)
        assertTrue(runCatching { manifest.copy(storageFormat = "native-hardlinks-1") }.isFailure)
        assertTrue(runCatching { manifest.copy(workspace = BackupWorkspace.ENVIRONMENT) }.isFailure)
        // PRoot manifests keep version 1 and carry no engine.
        val proot = manifest.copy(source = Environment.create(SessionRuntime.ROOTLESS, "PRoot"), storageFormat = "native-hardlinks-1")
        assertEquals(1, proot.toJson().getInt("version"))
        assertFalse(proot.toJson().has("engine"))
        assertTrue(runCatching { proot.copy(storageFormat = BackupManifest.UE2_GUEST_VIEW) }.isFailure)
        assertTrue(runCatching { BackupManifest.fromJson(proot.toJson().put("engine", "ue2")) }.isFailure)
    }

    @Test fun forgedGuestRecordsAreRejectedBeforeActivation() {
        val f = fixture(linkStore = true, full = false)
        val ue2 = manifest(f, full = false).copy(entries = 2, bytes = 0, profiles = emptyList())
        fun guest(out: DataOutputStream, mode: Int) { out.writeByte(5); out.writeInt(1000); out.writeInt(1000); out.writeInt(mode); out.writeLong(0) }
        fun home(out: DataOutputStream) { out.writeByte(1); text(out, "home"); out.writeInt(493); out.writeLong(0) }
        fun file(out: DataOutputStream, mode: Int) { out.writeByte(2); text(out, "home/f"); out.writeInt(mode); out.writeLong(0); out.writeLong(0) }
        val proot = ue2.copy(source = Environment.create(SessionRuntime.ROOTLESS, "PRoot"), storageFormat = "legacy-emulated-hardlinks")
        val attacks = listOf(
            forged(proot) { home(it); guest(it, reg(420)); file(it, 420) }, // v1 archives have no guest records
            forged(ue2) { home(it); file(it, 512) }, // a file that would read as a link stub
            forged(ue2) { home(it); guest(it, reg(384)); file(it, 420) }, // record and entry disagree
            forged(ue2) { home(it); guest(it, reg(420)); guest(it, reg(420)); file(it, 420) },
            forged(ue2) { home(it); file(it, 420); guest(it, reg(420)) }, // dangling record
            forged(ue2) { guest(it, dir(493)); home(it); file(it, 420) }, // Data restores cannot apply records
        )
        val expected = listOf("Invalid or excessive backup entries", "Non-canonical ue2 file permissions: home/f", "Invalid ue2 file metadata: home/f",
            "Invalid or excessive backup entries", "Dangling ue2 metadata record", runtimeText(UE2_DATA_NEEDS_FULL))
        attacks.forEachIndexed { index, bytes ->
            assertEquals("attack $index", expected[index], runCatching { restore(f, bytes, support(FakeEngine(), true)) }.exceptionOrNull()?.message)
        }
        assertEquals(listOf(f.environment), f.registry.transaction { all() })
        // The same frame without forgery restores.
        restore(f, forged(ue2) { home(it); file(it, 420) }, support(FakeEngine(), true))
    }

    @Test fun restoreListUsesGuestPathsOrderAndRefusesWhatALineCannotCarry() {
        val plan = Ue2RestorePlan()
        assertEquals(493, plan.directory("rootfs/srv", 493, null))
        assertEquals(448, plan.directory("rootfs/srv/www", 493, meta(33, 33, dir(493))))
        assertEquals(384, plan.file("rootfs/usr/bin/su", 2541, 3, meta(1000, 1000, reg(2541))))
        assertNull(plan.file("rootfs/srv/null", 438, 0, meta(0, 0, Ue2GuestMeta.S_IFCHR or 438, 259)))
        assertEquals(420, plan.file("home/-dash", 420, 1, null))
        assertEquals(384, plan.file("home/back\\slash", 0, 1, meta(0, 5, reg(0))))
        plan.link("home/-dash", "home/ lead")
        plan.link("home/-dash", "home/한글 \"quote'")
        assertEquals("""
            |ln
            |/root/-dash
            |/root/ lead
            |ln
            |/root/-dash
            |/root/한글 "quote'
            |mknod
            |c
            |1
            |3
            |/srv/null
            |chown
            |+33:+33
            |/srv/www
            |chown
            |+1000:+1000
            |/usr/bin/su
            |chown
            |+0:+5
            |/root/back\slash
            |chmod
            |00755
            |/srv/www
            |chmod
            |04755
            |/usr/bin/su
            |chmod
            |00666
            |/srv/null
            |chmod
            |00000
            |/root/back\slash
            |""".trimMargin(), plan.list())
        assertEquals("/", Ue2RestorePlan.guestPath("rootfs"))
        assertEquals("/root", Ue2RestorePlan.guestPath("home"))
        for (name in listOf("home/a\nb", "rootfs/root", "rootfs/root/.bashrc", "workspace/x")) {
            assertTrue(name, runCatching { Ue2RestorePlan.guestPath(name) }.isFailure)
        }
        assertEquals(runtimeText(UE2_CROSS_LINK), runCatching { plan.link("home/-dash", "rootfs/x") }.exceptionOrNull()?.message)
        assertEquals(runtimeText(UE2_DEVICE_LINK), runCatching { plan.link("rootfs/srv/null", "rootfs/srv/zero") }.exceptionOrNull()?.message)
        // Entries without a record must already be what the host mode says.
        assertTrue(runCatching { plan.file("home/stub-like", 512, 1, null) }.isFailure)
        assertTrue(runCatching { plan.directory("home/closed", 365, null) }.isFailure)
        assertTrue(runCatching { plan.file("home/x", 420, 1, meta(0, 0, reg(420))) }.isFailure) // no record needed
        assertTrue(runCatching { plan.file("home/x", 420, 1, meta(1000, 0, reg(384))) }.isFailure) // disagrees
        assertTrue(runCatching { plan.file("home/x", 420, 1, meta(0, 0, Ue2GuestMeta.S_IFCHR or 420, 259)) }.isFailure) // device data
        val command = Ue2RestorePlan.command(RootlessEngine.Ue2(File("/apk/lib/libue2.so")), Path.of("/data/env/rootfs"),
            Path.of("/data/env/home"), Path.of("/data/env/ue2-links"), forceEmulation = false)
        assertEquals(listOf("/apk/lib/libue2.so", "--rootfs", "/data/env/rootfs", "--bind", "/data/env/home:/root",
            "--link-store", "/data/env/ue2-links", "--kill-on-exit", "--cwd", "/", "--", "/bin/sh", "-c", Ue2RestorePlan.SCRIPT,
            "terminal-ue2-restore", "/${Ue2RestorePlan.LIST}"), command)
        assertFalse("--link-store" in Ue2RestorePlan.command(RootlessEngine.Ue2(File("/apk/lib/libue2.so")), Path.of("/data/env/rootfs"),
            Path.of("/data/env/home"), null, false))
    }

    @Test fun restoreScriptReadsNamesLiterallyAndStopsAtTheFirstFailure() {
        // The guest script, run by the host shell on host paths (no mknod: that needs ue2 or root).
        val root = temporary.newFolder("script").toPath()
        val tool = Files.write(root.resolve("tool"), "x".toByteArray())
        val names = listOf("-dash", " lead", "trail ", "back\\slash", "한글", "quote\"'")
        val list = buildString {
            names.forEach { append("ln\n$tool\n${root.resolve(it)}\n") }
            append("chown\n+$uid:+$gid\n${root.resolve("-dash")}\n")
            append("chmod\n04750\n${root.resolve("back\\slash")}\n")
        }
        val file = Files.writeString(root.resolve("list"), list)
        fun run() = ProcessBuilder("/bin/sh", "-c", Ue2RestorePlan.SCRIPT, "terminal-ue2-restore", file.toString())
            .redirectErrorStream(true).start().let { process -> process.inputStream.reader().readText() to process.waitFor() }
        val (output, code) = run()
        assertEquals(output, 0, code)
        names.forEach { assertTrue(it, Files.isSameFile(tool, root.resolve(it))) }
        assertEquals(2536, (Files.getAttribute(tool, "unix:mode") as Int) and 4095)
        for (bad in listOf("chmod\n00644\n", "rm\n$tool\n", "ln\n$tool\n${root.resolve("later")}\nbogus\n")) {
            Files.writeString(file, bad)
            assertNotEquals(bad, 0, run().second)
        }
        // A failing operation stops the list: the valid chmod after it never runs.
        Files.writeString(file, "ln\n$tool\n${root.resolve("-dash")}\nchmod\n00600\n$tool\n")
        assertNotEquals(0, run().second)
        assertEquals(2536, (Files.getAttribute(tool, "unix:mode") as Int) and 4095)
        assertTrue(Files.exists(tool))
    }

    private fun forged(manifest: BackupManifest, entries: (DataOutputStream) -> Unit): ByteArray {
        val buffer = ByteArrayOutputStream()
        BackupTransport.Writer(buffer, charArrayOf()).use { transport ->
            val gzip = GZIPOutputStream(transport)
            val hash = MessageDigest.getInstance("SHA-256").apply { update(transport.fingerprint) }
            val digest = DigestOutputStream(gzip, hash)
            val output = DataOutputStream(digest)
            text(output, manifest.toJson().toString()); entries(output); output.writeByte(0); output.flush()
            digest.on(false); output.write(hash.digest()); output.flush(); gzip.finish(); transport.finish(); gzip.close()
        }
        return buffer.toByteArray()
    }
    private fun text(out: DataOutputStream, value: String) { val bytes = value.toByteArray(); out.writeInt(bytes.size); out.write(bytes) }
}
