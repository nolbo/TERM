package dev.terminal.runtime.rootless

import dev.terminal.runtime.checkUser
import dev.terminal.runtime.R
import dev.terminal.runtime.requireUser
import android.util.Log
import dev.terminal.emulator.PtyProcess
import dev.terminal.emulator.KittyGraphicsTransport
import dev.terminal.runtime.session.GraphicsMediaResolver
import dev.terminal.runtime.session.PtySessionHost
import dev.terminal.protocol.SessionConnectionState
import dev.terminal.protocol.SessionController
import dev.terminal.protocol.SessionDescriptor
import dev.terminal.protocol.SessionEvent
import dev.terminal.protocol.SessionStatus
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runInterruptible

/** PTY owner for Rootless sessions. Detach never closes the PTY or the engine process. */
class RootlessSessionController(
    private val layout: RootlessDebianLayout,
    private val engine: RootlessEngine,
    private val sharedStorage: () -> File? = { null },
    private val usbBroker: dev.terminal.runtime.usb.UsbBroker? = null,
    private val cacheDirectory: File = layout.tmp,
    private val resolverFile: () -> File? = { null },
    private val sharedFolders: () -> List<dev.terminal.runtime.storage.SharedFolderBinding> = { emptyList() },
) : SessionController, dev.terminal.runtime.session.SessionMemorySource {
    init {
        when (engine) {
            is RootlessEngine.Proot -> {
                require(engine.proot.isFile && engine.proot.canExecute()) { "Packaged PRoot is not executable" }
                require(engine.loader.isFile && engine.loader.canExecute()) { "Packaged PRoot loader is not executable" }
            }
            is RootlessEngine.Ue2 -> require(engine.executable.isFile && engine.executable.canExecute()) {
                "Packaged ue2 engine is not executable"
            }
        }
    }

    private val host = PtySessionHost(TAG)
    private var nssCache: RootlessNssCache? = null
    private var cacheClosed = false
    @Synchronized private fun cache(): RootlessNssCache? {
        check(!cacheClosed) { "Rootless controller closed" }
        // The NSS cache is a PRoot acceleration; ue2 sessions never start one.
        val proot = engine as? RootlessEngine.Proot
        if (nssCache == null && proot != null && dev.terminal.runtime.BuildConfig.ROOTLESS_ACCELERATION &&
            layout.distribution == RootlessDistribution.DEBIAN &&
            resolveRootlessFile(layout.rootfs, "usr/sbin/nscd")?.canExecute() == true) {
            nssCache = runCatching { RootlessNssCache(layout, proot, cacheDirectory) }
                .onFailure { Log.w(TAG, "NSS cache unavailable", it) }.getOrNull()
        }
        return nssCache
    }
    override val events: SharedFlow<SessionEvent> get() = host.events
    override val connectionState: StateFlow<SessionConnectionState> get() = host.connectionState

    override fun memoryRoots() = host.memoryRoots()

    override suspend fun create(shell: String, cwd: String, env: Map<String, String>, rows: UShort, cols: UShort): Result<SessionDescriptor> = runCatching {
        layout.validateInstalledRootfs().getOrThrow()
        val resolver = resolverFile()
        val cache = cache()
        if (cache != null) {
            val ready = runInterruptible(Dispatchers.IO) {
                try { cache.ensureStarted() } catch (error: java.io.IOException) {
                    Log.w(TAG, "NSS cache process unavailable", error)
                    false
                }
            }
            if (!ready) Log.w(TAG, "NSS cache startup failed; using direct lookups")
        }
        val id = "${layout.distribution.runtime.idPrefix}${UUID.randomUUID()}"
        val storage = sharedStorage()
        val shares = sharedFolders()
        val pinnedShares = mutableListOf<dev.terminal.runtime.storage.ScopedDirectory>()
        try { shares.forEach { pinnedShares += dev.terminal.runtime.storage.ScopedDirectory.open(it.directory) } }
        catch (failure: Exception) { pinnedShares.forEach { it.close() }; throw failure }
        val graphicsShm = rootlessSharedMemoryDirectory(layout.tmp)
        val media = GraphicsMediaResolver(
            buildList {
                add(GraphicsMediaResolver.Mapping("/", layout.rootfs))
                add(GraphicsMediaResolver.Mapping("/root", layout.home))
                shares.forEach { add(GraphicsMediaResolver.Mapping(it.folder.guestPath, it.directory)) }
                add(GraphicsMediaResolver.Mapping("/dev/shm", graphicsShm))
                storage?.let { add(GraphicsMediaResolver.Mapping("/sdcard", it)) }
            }, setOf("/tmp", "/dev/shm"), "/dev/shm",
            linkStore = Ue2LinkStore.storeFor(layout.rootfs).takeIf { engine is RootlessEngine.Ue2 },
        )
        val transport = KittyGraphicsTransport(media)
        val usbEnvironment = usbBroker?.register(id, layout.distribution.displayName).orEmpty()
        val launch = try { buildRootlessLaunchSpec(layout, engine, shell, cwd, env, storage,
            usbBroker?.clientFile, usbEnvironment,
            accelerationLibrary = rootlessAccelerationLibrary(engine),
            nssBindings = cache?.bindings.orEmpty(), resolverFile = resolver, shares = shares)
        } catch (error: Exception) { pinnedShares.forEach { it.close() }; usbBroker?.unregister(id); throw error }
        val descriptor = try { synchronized(this) {
            check(!cacheClosed) { "Rootless controller closed" }
            val process = PtyProcess.start(
            launch.command,
            launch.hostCwd,
            launch.arguments,
            launch.hostEnvironment,
            rows.toInt(),
            cols.toInt(),
            0,
            0,
            )
            val descriptor = SessionDescriptor(id, layout.distribution.displayName, launch.guestShell, launch.guestCwd, System.currentTimeMillis(), rows, cols, SessionStatus.RUNNING)
            host.start(descriptor, process, transport) {
                pinnedShares.forEach { it.close() }
                usbBroker?.unregister(id)
            }
            descriptor
        } } catch (error: Exception) { pinnedShares.forEach { it.close() }; usbBroker?.unregister(id); throw error }
        descriptor
    }

    override suspend fun list(): Result<List<SessionDescriptor>> = Result.success(host.list())
    override suspend fun attach(sessionId: String): Result<SessionDescriptor> = runCatching { host.attach(sessionId) }
    override suspend fun detach(sessionId: String): Result<Unit> = host.detach(sessionId)
    override suspend fun resize(sessionId: String, rows: UShort, cols: UShort): Result<SessionDescriptor> =
        runCatching { host.resize(sessionId, rows, cols) }
    override val supportsOrderedResize = true
    override suspend fun resizeOrdered(sessionId: String, rows: UShort, cols: UShort, barrier: Any): Result<SessionDescriptor> =
        runCatching { host.resizeOrdered(sessionId, rows, cols, barrier) }
    override suspend fun write(sessionId: String, bytes: ByteArray): Result<Int> = runCatching { host.write(sessionId, bytes) }
    override suspend fun terminate(sessionId: String, signal: Int): Result<Unit> = runCatching {
        val entry = host.entry(sessionId)
        if (engine is RootlessEngine.Ue2 && signal == SIGKILL) {
            // The root pid is ue2's --supervise process. SIGKILL would end only its main child
            // and leave adopted daemons behind; SIGTERM is forwarded to the whole session first.
            // An interactive shell ignores SIGTERM, so also hang up as a closed terminal would.
            entry.process.terminate(SIGHUP)
            entry.process.terminate(SIGTERM)
            val ended = runInterruptible(Dispatchers.IO) {
                entry.exited.await(UE2_TERMINATE_GRACE_MS, TimeUnit.MILLISECONDS)
            }
            if (!ended) killUe2Session(entry.process)
        } else entry.process.terminate(signal)
        // USB access ends with the explicit close; shared folders are released once it is reaped.
        usbBroker?.unregister(sessionId)
        host.remove(sessionId, entry)
        entry.process.close()
    }

    /**
     * Never blocks its caller (the service may close from the main thread). ue2 sessions get the
     * same SIGHUP/SIGTERM grace as terminate(); the bounded wait and final kill run on a
     * teardown thread. Everything else is released immediately.
     */
    @Synchronized override fun close() {
        if (cacheClosed) return
        cacheClosed = true
        val closing = host.detachAll()
        closing.forEach { usbBroker?.unregister(it.descriptor.id) }
        val cache = nssCache.also { nssCache = null }
        val finish = {
            closing.forEach {
                if (engine is RootlessEngine.Ue2) killUe2Session(it.process) else it.process.terminate(SIGKILL)
                it.process.close(); it.release()
            }
            host.shutdown()
            cache?.close()
        }
        if (engine !is RootlessEngine.Ue2 || closing.isEmpty()) { finish(); return }
        closing.forEach { it.process.terminate(SIGHUP); it.process.terminate(SIGTERM) }
        Thread({
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(UE2_TERMINATE_GRACE_MS)
            closing.forEach { runCatching { it.exited.await(maxOf(0L, deadline - System.nanoTime()), TimeUnit.NANOSECONDS) } }
            finish()
        }, "ue2-session-teardown").apply { isDaemon = true }.start()
    }

    /**
     * Ends a ue2 session as PRoot's exit-kill would: every process still in it (daemons included,
     * which the supervisor has adopted), then the supervisor. A SIGKILL to the supervisor alone
     * would end only its first child.
     */
    private fun killUe2Session(process: dev.terminal.emulator.PtyProcess) {
        val supervisor = process.runningProcessId()
        if (supervisor > 0) Ue2SessionTree.killDescendants(supervisor, { android.os.Process.sendSignal(it, SIGKILL) })
        process.terminate(SIGKILL)
    }

    private companion object {
        const val TAG = "RootlessSessionController"
        const val SIGKILL = 9
        const val SIGTERM = 15
        const val SIGHUP = 1
        /** Grace for ue2's supervisor to end the session after SIGTERM, as for setup commands. */
        const val UE2_TERMINATE_GRACE_MS = 2_000L
    }
}

internal data class RootlessLaunchSpec(
    val command: String,
    val hostCwd: String,
    val arguments: Array<String>,
    val hostEnvironment: Array<String>,
    val guestShell: String,
    val guestCwd: String,
)

/** PRoot's packaged acceleration library, when this build includes it. ue2 never uses it. */
internal fun rootlessAccelerationLibrary(engine: RootlessEngine): File? =
    if (engine is RootlessEngine.Proot && dev.terminal.runtime.BuildConfig.ROOTLESS_ACCELERATION)
        File(engine.proot.parentFile, "libproot-faststat.so") else null

/**
 * One host-selected binding of the shared launch plan. [share] marks storage other owners also use.
 * [bare] keeps PRoot's historical single-path form (`-b /dev`) for the kernel file systems only.
 */
internal data class RootlessBind(val host: String, val guest: String, val share: Boolean = false, val bare: Boolean = false)

internal fun buildRootlessLaunchSpec(
    layout: RootlessDebianLayout,
    engine: RootlessEngine,
    shell: String,
    cwd: String,
    env: Map<String, String>,
    sharedStorage: File? = null,
    usbClientFile: File? = null,
    usbEnvironment: Map<String, String> = emptyMap(),
    accelerationLibrary: File? = null,
    nssBindings: List<String> = emptyList(),
    resolverFile: File? = null,
    shares: List<dev.terminal.runtime.storage.SharedFolderBinding> = emptyList(),
    /** A finite maintenance command. The caller inserts --kill-on-exit; ue2 then omits --supervise. */
    maintenance: Boolean = false,
    /** Whether the debug-only `--emulate-links` marker is honoured; release builds ignore it. */
    debugBuild: Boolean = dev.terminal.runtime.BuildConfig.DEBUG,
): RootlessLaunchSpec {
    checkUser(!RootlessNativeMigration.pending(layout.root.parentFile.toPath()), RootlessNativeMigration.PENDING_MESSAGE)
    val format = RootlessStorageFormat.resolveForLaunch(layout.rootfs.toPath())
    val argv = dev.terminal.runtime.session.SessionCommand.decode(env)
    val guestCwd = cwd.takeIf { it.startsWith('/') } ?: "/root"
    val guestShell = shell.takeIf { it.startsWith('/') } ?: "/bin/sh"
    // The plan both engines render: bindings in a fixed order, the guest cwd and the env -i tail.
    val binds = buildList {
        add(RootlessBind("/dev", "/dev", bare = true))
        add(RootlessBind("/proc", "/proc", bare = true))
        add(RootlessBind("/sys", "/sys", bare = true))
        add(RootlessBind(File(layout.tmp, "graphics-shm").absolutePath, "/dev/shm"))
        add(RootlessBind(layout.home.absolutePath, "/root"))
        shares.forEach { binding ->
            require(binding.directory.isDirectory && binding.directory.absoluteFile == binding.directory.canonicalFile) { "Unsafe Shared Directory binding" }
            // PRoot canonicalizes bind sources. A release owner's /proc/PID/fd is
            // inaccessible to its children; use the validated, stable UUID path.
            // The controller still retains the directory FD for session lifetime.
            add(RootlessBind(binding.directory.absolutePath, binding.folder.guestPath, share = true))
        }
        resolverFile?.let { add(RootlessBind(it.absolutePath, "/etc/resolv.conf")) }
        sharedStorage?.let { add(RootlessBind(it.absolutePath, "/sdcard", share = true)) }
        usbClientFile?.let { add(RootlessBind(it.absolutePath, "/usr/local/bin/terminal-usb")) }
    }
    fun guestTail(acceleration: RootlessAccelerationProfile?, prootVariables: Boolean) = buildList {
        add("HOME=/root")
        add("USER=root")
        rootlessLocaleEnvironment(layout).forEach { (key, value) -> add("$key=$value") }
        add("TERM=${env["TERM"] ?: "xterm-256color"}")
        add("PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin")
        env.filterKeys { it.matches(ENV_KEY) && it !in RESERVED_ENV &&
            (acceleration == null || (it != "LD_PRELOAD" && !it.startsWith("PROOT_"))) &&
            (prootVariables || !it.startsWith("PROOT_")) }.forEach { (key, value) -> add("$key=$value") }
        acceleration?.guestEnvironment(env["LD_PRELOAD"])?.forEach { (key, value) -> add("$key=$value") }
        usbEnvironment.filterKeys { it in setOf("TERMINAL_USB_SOCKET", "TERMINAL_USB_TOKEN") }
            .forEach { (key, value) -> add("$key=$value") }
        if (argv != null) addAll(argv) else {
            add(guestShell)
            if (env["DROID_LOGIN_SHELL"]?.toBooleanStrictOrNull() != false) add("-l")
        }
    }
    return when (engine) {
        is RootlessEngine.Proot -> {
            // PRoot cannot read ue2's link stubs; such an Environment is never reopened with PRoot.
            requireUser(format != RootlessStorageFormat.LaunchFormat.UE2_LINK_STORE, R.string.l10n_rt_ue2_link_store_proot_refused)
            val nativeLinks = format == RootlessStorageFormat.LaunchFormat.NATIVE
            accelerationLibrary?.let {
                require(it.isFile && it.canRead()) { "Packaged Rootless acceleration library is missing" }
            }
            val acceleration = accelerationLibrary?.let { RootlessAccelerationProfile(it) }
            val arguments = buildList {
                // PtyProcess passes this array directly to execvp(), so argv[0] is explicit.
                add(engine.proot.absolutePath)
                if (!nativeLinks) add("--link2symlink")
                addAll(listOf("-0", "-r", layout.rootfs.absolutePath))
                binds.forEach { addAll(listOf("-b", if (it.bare) it.host else "${it.host}:${it.guest}")) }
                acceleration?.let { addAll(listOf("-b", it.binding)) }
                nssBindings.forEach { addAll(listOf("-b", it)) }
                addAll(listOf("-w", guestCwd, "/usr/bin/env", "-i"))
                addAll(guestTail(acceleration, prootVariables = true))
            }.toTypedArray()
            RootlessLaunchSpec(
                command = engine.proot.absolutePath,
                hostCwd = layout.root.absolutePath,
                arguments = arguments,
                hostEnvironment = arrayOf(
                    "HOME=${layout.home.absolutePath}",
                    "TMPDIR=${layout.tmp.absolutePath}",
                    "PROOT_TMP_DIR=${layout.tmp.absolutePath}",
                    "PROOT_LOADER=${engine.loader.absolutePath}",
                ) + (acceleration?.hostEnvironment ?: emptyArray()),
                guestShell = guestShell,
                guestCwd = guestCwd,
            )
        }
        is RootlessEngine.Ue2 -> {
            requireUser(format == RootlessStorageFormat.LaunchFormat.NATIVE || format == RootlessStorageFormat.LaunchFormat.UE2_LINK_STORE,
                R.string.l10n_rt_ue2_format_unsupported, format.name)
            requireUser(accelerationLibrary == null && nssBindings.isEmpty(), R.string.l10n_rt_ue2_proot_acceleration_refused)
            val rootfs = ue2CleanPath(layout.rootfs.absolutePath, "rootfs")
            val bindOptions = ue2BindOptions(binds)
            // A link-store Environment always names its store; without it ue2 would neither read
            // nor create stubs. Native-hardlinks Environments launch without one, as before.
            val linkStore = if (format == RootlessStorageFormat.LaunchFormat.UE2_LINK_STORE) {
                val store = Ue2LinkStore.directory(layout.root.absoluteFile)
                requireUser(java.nio.file.Files.isDirectory(store.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS),
                    R.string.l10n_rt_ue2_link_store_missing, store.name)
                listOf("--link-store", ue2CleanPath(store.absolutePath, "link store")) +
                    if (Ue2LinkStore.forcedEmulation(store, debugBuild)) listOf("--emulate-links") else emptyList()
            } else emptyList()
            val arguments = buildList {
                add(engine.executable.absolutePath)
                addAll(listOf("--rootfs", rootfs))
                addAll(bindOptions)
                addAll(linkStore)
                addAll(listOf("--cwd", guestCwd))
                // Like PRoot, an interactive session lasts until its last process exits.
                if (!maintenance) add("--supervise")
                addAll(listOf("--", "/usr/bin/env", "-i"))
                addAll(guestTail(null, prootVariables = false))
            }.toTypedArray()
            RootlessLaunchSpec(
                command = engine.executable.absolutePath,
                hostCwd = layout.root.absolutePath,
                arguments = arguments,
                // ue2 reads no environment variables; these only serve the host process itself.
                hostEnvironment = arrayOf("HOME=${layout.home.absolutePath}", "TMPDIR=${layout.tmp.absolutePath}"),
                guestShell = guestShell,
                guestCwd = guestCwd,
            )
        }
    }
}

/**
 * Renders ue2's --bind/--share options. ue2 splits HOST:GUEST at the last ':', accepts at most
 * [UE2_MAX_BINDS] and refuses unclean paths; each is refused here with a reason, never truncated.
 * Shared storage (--share) keeps host semantics: no ownership records or link emulation there.
 */
internal fun ue2BindOptions(binds: List<RootlessBind>): List<String> {
    requireUser(binds.size <= UE2_MAX_BINDS, R.string.l10n_rt_ue2_bind_limit, UE2_MAX_BINDS, binds.size)
    return binds.flatMap {
        requireUser(':' !in it.guest, R.string.l10n_rt_ue2_bind_colon, it.guest)
        listOf(if (it.share) "--share" else "--bind", "${ue2CleanPath(it.host, "bind source")}:${ue2CleanPath(it.guest, "guest")}")
    }
}

/** ue2 compares paths byte for byte and refuses unclean ones; refuse them here with a reason. */
internal fun ue2CleanPath(path: String, role: String): String {
    // java.io.File already drops repeated and trailing separators; '.' and '..' must not remain.
    val normalized = File(path).path
    require(normalized.startsWith('/') && '\u0000' !in normalized &&
        normalized.split('/').none { it == "." || it == ".." }) {
        "ue2 $role path must be absolute without '.' or '..': $path"
    }
    return normalized
}

/**
 * The host directory bound at the guest's /dev/shm, with the mode Linux gives /dev/shm (1777).
 * The app's umask would make it 0700, which ue2 shows as root-only to non-root guest users.
 */
internal fun rootlessSharedMemoryDirectory(tmp: File): File {
    val directory = File(tmp, "graphics-shm").apply { mkdirs() }
    java.nio.file.Files.setAttribute(directory.toPath(), "unix:mode", SHARED_MEMORY_MODE, java.nio.file.LinkOption.NOFOLLOW_LINKS)
    return directory
}

private const val SHARED_MEMORY_MODE = 1023 // 01777

/** ue2's MAX_BINDS: --bind and --share together. Never truncated. */
internal const val UE2_MAX_BINDS = 32

private val ENV_KEY = Regex("[A-Za-z_][A-Za-z0-9_]{0,63}")
private val RESERVED_ENV = setOf("HOME", "PATH", "USER", "TMPDIR", "PROOT_TMP_DIR", "PROOT_LOADER", "DROID_LOGIN_SHELL", "DROID_SESSION_ARGV",
    "TERMINAL_USB_SOCKET", "TERMINAL_USB_TOKEN")
