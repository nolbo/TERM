package dev.terminal.runtime.rootless

import dev.terminal.runtime.userError
import dev.terminal.runtime.R
import dev.terminal.runtime.RuntimeUserArgumentException
import dev.terminal.runtime.checkUser
import dev.terminal.runtime.runtimeText
import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.TimeUnit

/**
 * The app side of ue2's emulated hard links (`ue2_core::links`, decision I17 in
 * docs/USERSPACE_ENGINE_V2_IMPLEMENTATION.md). An Environment in the `ue2-link-store-1` storage
 * format keeps the data of every file with several names in `<environment root>/ue2-links`; each
 * guest name is a *stub*, an empty-looking regular file of mode `01000` whose size is the object
 * number and whose modification time (seconds) is its slot. Only ue2 creates or changes stubs and
 * store objects. Kotlin reads them, and only to find the data a stub stands for.
 */
internal object Ue2LinkStore {
    /** Sibling of `rootfs` and `home`, outside every bind. */
    const val DIRECTORY = "ue2-links"

    /**
     * Debug builds only: present when the Environment was installed under [DEBUG_PROPERTY], so that
     * every launch adds `--emulate-links`. It lives in the store and goes away with it; the engine
     * names its objects with hexadecimal numbers, so a dot name never meets one.
     */
    const val FORCE_MARKER = ".emulate-links"

    /** Test-only switch for emulators that allow hard links. Release builds never read it. */
    const val DEBUG_PROPERTY = "debug.term.ue2.emulate_links"

    /** `ue2_core::links::STUB_MODE` (octal 01000): sticky bit, no permissions. */
    const val STUB_MODE = 512
    private const val S_IFMT = 61440 // 0170000
    private const val S_IFREG = 32768 // 0100000

    /** One file of [hardLinkCommand] in the staging rootfs: pairs of guest paths, one per line. */
    const val HARD_LINK_LIST = ".terminal-hardlinks"

    /** Reads target and link lines with `read -r`, so backslashes and blanks stay literal. */
    const val HARD_LINK_SCRIPT =
        "while IFS= read -r target && IFS= read -r link; do ln -- \"\$target\" \"\$link\" || exit 1; done < \"\$1\""

    data class Stub(val objectNumber: Long, val slot: Long)

    fun directory(environmentRoot: File) = File(environmentRoot, DIRECTORY)
    fun directory(environmentRoot: Path): Path = environmentRoot.resolve(DIRECTORY)

    /**
     * `<environment root>/tmp/graphics-shm`, bound at /dev/shm without `--share`. Besides home it is
     * the only private bind where ue2 can leave stubs, so it never outlives the store.
     */
    fun sharedMemory(environmentRoot: Path): Path = environmentRoot.resolve("tmp").resolve("graphics-shm")

    /** The stub at [path], or null for anything else, including a missing file. */
    fun stubOf(path: Path, followLinks: Boolean = false): Stub? = try {
        val attributes = if (followLinks) Files.readAttributes(path, "unix:mode,size,lastModifiedTime")
        else Files.readAttributes(path, "unix:mode,size,lastModifiedTime", NOFOLLOW_LINKS)
        val mode = attributes["mode"] as Int
        val size = attributes["size"] as Long
        val slot = (attributes["lastModifiedTime"] as FileTime).to(TimeUnit.SECONDS)
        // ue2 refuses a stub without an object number the same way (Stub::from_stat).
        if (mode and S_IFMT == S_IFREG && mode and 4095 == STUB_MODE && size > 0 && slot >= 0) Stub(size, slot) else null
    } catch (_: IOException) {
        null
    }

    /** Where ue2 keeps the data of [stub]: `<store>/<object in lower-case hexadecimal>/data`. */
    fun dataPath(store: Path, stub: Stub): Path = store.resolve(java.lang.Long.toHexString(stub.objectNumber)).resolve("data")

    /**
     * [file] itself, or the data in [store] when [file] (after host symbolic links) is a stub.
     * Read-only; a null [store] means the Environment has no link store and nothing is a stub.
     */
    fun hostFile(store: File?, file: File): File {
        if (store == null) return file
        val stub = stubOf(file.toPath(), followLinks = true) ?: return file
        return dataPath(store.toPath(), stub).toFile()
    }

    /** The store of the Environment whose rootfs is [rootfs], when that rootfs uses one. */
    fun storeFor(rootfs: File): File? {
        val root = rootfs.absoluteFile.parentFile ?: return null
        return if (RootlessStorageFormat.usesUe2LinkStore(rootfs.toPath())) directory(root) else null
    }

    /** Whether this store's Environment launches with `--emulate-links` (debug builds only). */
    fun forcedEmulation(store: File, debugBuild: Boolean = dev.terminal.runtime.BuildConfig.DEBUG): Boolean =
        debugBuild && Files.isRegularFile(File(store, FORCE_MARKER).toPath(), NOFOLLOW_LINKS)

    /** [DEBUG_PROPERTY] is "1" in a debug build. A release build never reads the property. */
    fun debugOverrideRequested(debugBuild: Boolean = dev.terminal.runtime.BuildConfig.DEBUG,
        property: (String) -> String? = ::systemProperty): Boolean = debugBuild && property(DEBUG_PROPERTY) == "1"

    /** `SystemProperties.get` by reflection, else the platform's `getprop`; null when neither answers. */
    private fun systemProperty(name: String): String? = try {
        Class.forName("android.os.SystemProperties").getMethod("get", String::class.java).invoke(null, name) as? String
    } catch (_: ReflectiveOperationException) {
        getprop(name)
    } catch (_: RuntimeException) {
        getprop(name)
    }

    private fun getprop(name: String): String? = try {
        val tool = File("/system/bin/getprop")
        if (!tool.canExecute()) null else {
            val process = ProcessBuilder(tool.path, name).redirectErrorStream(true).start()
            process.outputStream.close()
            val value = process.inputStream.bufferedReader().use { it.readLine() }
            if (process.waitFor(2, TimeUnit.SECONDS) && process.exitValue() == 0) value?.trim() else {
                process.destroyForcibly()
                null
            }
        }
    } catch (_: IOException) {
        null
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
        null
    }

    /** Creates a new, empty store (mode 0700) before the installation's first engine command. */
    fun create(store: Path, forceEmulation: Boolean) {
        val owner = PosixFilePermissions.fromString("rwx------")
        Files.createDirectory(store, PosixFilePermissions.asFileAttribute(owner))
        Files.setPosixFilePermissions(store, owner)
        if (forceEmulation) Files.write(store.resolve(FORCE_MARKER), byteArrayOf(), CREATE_NEW)
    }

    /**
     * The storage format of a new ue2 installation. A restored data pin wins and must be one ue2
     * opens; otherwise native hard links when the host keeps them, else the link store. The debug
     * override selects the link store even where hard links work.
     */
    fun selectFormat(restored: RootlessStorageFormat.LaunchFormat?, forceEmulation: Boolean,
        keepsHardLinks: () -> Boolean): RootlessStorageFormat.LaunchFormat = when (restored) {
        null -> if (!forceEmulation && keepsHardLinks()) RootlessStorageFormat.LaunchFormat.NATIVE
            else RootlessStorageFormat.LaunchFormat.UE2_LINK_STORE
        RootlessStorageFormat.LaunchFormat.NATIVE -> {
            checkUser(keepsHardLinks(), UE2_RESTORED_NATIVE_REFUSED)
            RootlessStorageFormat.LaunchFormat.NATIVE
        }
        else -> throw RuntimeUserArgumentException(UE2_RESTORED_FORMAT_UNSUPPORTED)
    }

    /**
     * Turns every stub below [tree] back into an ordinary file holding its data from [store], so
     * that [tree] can outlive the store (a home kept when its distribution is removed or
     * reinstalled). Names of one object become independent copies; the data is kept. Each file
     * is written beside the stub and renamed over it, so an interruption leaves either the stub
     * or the copy. Fails, changing nothing further, when the data of a stub is missing.
     */
    fun materialize(tree: Path, store: Path) {
        if (!Files.isDirectory(tree, NOFOLLOW_LINKS)) return
        val stubs = mutableListOf<Pair<Path, Stub>>()
        Files.walkFileTree(tree, object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attributes: BasicFileAttributes): FileVisitResult {
                if (attributes.isRegularFile) stubOf(file)?.let { stubs += file to it }
                return FileVisitResult.CONTINUE
            }
        })
        for ((file, stub) in stubs) {
            val data = dataPath(store, stub)
            checkUser(Files.isRegularFile(data, NOFOLLOW_LINKS), HOME_STUBS_REFUSED)
            val copy = file.resolveSibling(".ue2-materialize-${file.fileName}-${System.nanoTime()}")
            try {
                Files.copy(data, copy, java.nio.file.StandardCopyOption.COPY_ATTRIBUTES)
                // The sticky bit marks an ownership record, an extended attribute that is not copied.
                val mode = (Files.getAttribute(copy, "unix:mode", NOFOLLOW_LINKS) as Int) and 4095
                Files.setAttribute(copy, "unix:mode", (mode and STUB_MODE.inv()) or 384, NOFOLLOW_LINKS)
                Files.move(copy, file, java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            } finally {
                Files.deleteIfExists(copy)
            }
        }
    }

    /** Whether any file below [tree] is a stub. Unreadable directories count as stubs (fail closed). */
    fun containsStubs(tree: Path): Boolean {
        if (!Files.isDirectory(tree, NOFOLLOW_LINKS)) return stubOf(tree) != null
        var found = false
        Files.walkFileTree(tree, object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attributes: BasicFileAttributes): FileVisitResult {
                if (attributes.isRegularFile && stubOf(file) != null) found = true
                return if (found) FileVisitResult.TERMINATE else FileVisitResult.CONTINUE
            }
            override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult {
                found = true
                return FileVisitResult.TERMINATE
            }
        })
        return found
    }

    /** The guest path of [path] below the extraction [root]; one line of [HARD_LINK_LIST]. */
    fun guestPath(root: Path, path: Path): String {
        require(path.isAbsolute && path.normalize() == path && path.startsWith(root) && path != root) {
            "Rootless archive hard link escaped its rootfs"
        }
        val text = "/" + root.relativize(path).joinToString("/")
        if ('\n' in text || '\u0000' in text) throw RuntimeUserArgumentException(R.string.l10n_rt_ue2_link_name_newline, text.replace("\n", "\\n"))
        return text
    }

    /** Two lines per link: the existing name, then the new one. */
    fun hardLinkList(root: Path, links: List<RootlessHardLink>): String = buildString {
        links.forEach { append(guestPath(root, it.target)).append('\n').append(guestPath(root, it.link)).append('\n') }
    }

    /** One finite ue2 command that creates every listed link in the staging [rootfs]. */
    fun hardLinkCommand(engine: RootlessEngine.Ue2, rootfs: Path, store: Path, forceEmulation: Boolean): List<String> = buildList {
        add(engine.executable.absolutePath)
        addAll(listOf("--rootfs", ue2CleanPath(rootfs.toString(), "rootfs")))
        addAll(listOf("--link-store", ue2CleanPath(store.toString(), "link store")))
        if (forceEmulation) add("--emulate-links")
        addAll(listOf("--kill-on-exit", "--cwd", "/", "--", "/bin/sh", "-c", HARD_LINK_SCRIPT, "terminal-hardlinks", "/$HARD_LINK_LIST"))
    }

    /**
     * Creates [links] in the staging [rootfs] through ue2, which emulates each one the host refuses
     * (or every one when [forceEmulation]). The list file is removed afterwards; each new name must
     * then exist as a regular file (a stub or a real link). Fails with the command's output tail.
     */
    fun applyHardLinks(engine: RootlessEngine.Ue2, rootfs: Path, store: Path, links: List<RootlessHardLink>,
        forceEmulation: Boolean, checkCancellation: () -> Unit = {}, timeoutMs: Long = HARD_LINK_TIMEOUT_MS) {
        if (links.isEmpty()) return
        val list = rootfs.resolve(HARD_LINK_LIST)
        Files.write(list, hardLinkList(rootfs, links).toByteArray(Charsets.UTF_8), CREATE_NEW)
        try {
            runEngineCommand(hardLinkCommand(engine, rootfs, store, forceEmulation), rootfs, checkCancellation, timeoutMs,
                runtimeText(R.string.l10n_rt_ue2_link_timeout)) { code, tail ->
                runtimeText(R.string.l10n_rt_ue2_link_failed, links.size, code, tail)
            }
        } finally {
            Files.deleteIfExists(list)
        }
        links.forEach { link ->
            if (!Files.isRegularFile(link.link, NOFOLLOW_LINKS)) userError(R.string.l10n_rt_ue2_link_not_created, guestPath(rootfs, link.link))
        }
    }

    /**
     * Runs one finite ue2 maintenance [command] with an empty host environment in [directory] and
     * fails, with the tail of its output, unless it exits 0 before [timeoutMs]. Cancellation and the
     * timeout end the whole command (`--kill-on-exit` forwards SIGTERM to it).
     */
    fun runEngineCommand(command: List<String>, directory: Path, checkCancellation: () -> Unit, timeoutMs: Long,
        timeoutMessage: String, failure: (Int, String) -> String) {
        val process = ProcessBuilder(command).directory(directory.toFile()).redirectErrorStream(true).apply {
            environment().clear()
            environment()["PATH"] = "/usr/sbin:/usr/bin:/sbin:/bin"
            environment()["LC_ALL"] = "C"
        }.start()
        process.outputStream.close()
        val tail = StringBuilder()
        val reader = Thread {
            runCatching {
                process.inputStream.reader().use { input ->
                    val buffer = CharArray(1024)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        synchronized(tail) {
                            tail.append(buffer, 0, count)
                            if (tail.length > 2000) tail.delete(0, tail.length - 2000)
                        }
                    }
                }
            }
        }.apply { isDaemon = true; start() }
        val code = try {
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
            while (!process.waitFor(200, TimeUnit.MILLISECONDS)) {
                checkCancellation()
                check(System.nanoTime() < deadline) { timeoutMessage }
            }
            process.exitValue()
        } finally {
            if (process.isAlive) {
                process.destroy() // --kill-on-exit forwards SIGTERM to the whole command.
                if (!process.waitFor(2, TimeUnit.SECONDS)) process.destroyForcibly()
            }
            reader.join(2_000)
            process.inputStream.close()
        }
        check(code == 0) { failure(code, synchronized(tail) { tail.toString().trim() }) }
    }

    const val HARD_LINK_TIMEOUT_MS = 10 * 60 * 1000L

    /** User-facing refusals (runtime string resources). */
    val UE2_RESTORED_NATIVE_REFUSED = R.string.l10n_rt_ue2_restored_native_refused
    val UE2_RESTORED_FORMAT_UNSUPPORTED = R.string.l10n_rt_ue2_restored_format_unsupported
    val HOME_STUBS_REFUSED = R.string.l10n_rt_ue2_home_stubs_refused
}
