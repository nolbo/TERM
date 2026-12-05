package dev.terminal.runtime.rootless

import android.content.Context
import android.os.StatFs
import androidx.annotation.StringRes
import dev.terminal.runtime.R
import dev.terminal.runtime.RuntimeUserStateException
import dev.terminal.runtime.checkUser
import dev.terminal.runtime.RuntimeUserText
import dev.terminal.runtime.runtimeText
import dev.terminal.runtime.runtimeUserMessage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.net.HttpURLConnection
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.attribute.PosixFilePermission
import java.util.ArrayDeque
import java.util.UUID

fun interface RootlessProgressReporter {
    fun report(phase: RootlessPhase, detail: String)
    fun update(progress: RootlessProgressUpdate) = report(progress.phase, progress.detail)

    companion object {
        val NONE = RootlessProgressReporter { _, _ -> }
    }
}

/**
 * Install/setup phases. [displayName] is localized text; it is also the phase value of
 * `onRootlessProgress`, which the app compares only within the same APK and language.
 */
enum class RootlessPhase(@StringRes private val labelRes: Int) {
    WAITING(R.string.l10n_rt_phase_waiting),
    EXECUTABLE(R.string.l10n_rt_phase_executable),
    STORAGE(R.string.l10n_rt_phase_storage),
    DOWNLOAD(R.string.l10n_rt_phase_download),
    CHECKSUM(R.string.l10n_rt_phase_checksum),
    EXTRACT(R.string.l10n_rt_phase_extract),
    ACTIVATE(R.string.l10n_rt_phase_activate),
    MIGRATE(R.string.l10n_rt_phase_migrate),
    PACKAGES(R.string.l10n_rt_phase_packages),
    PACKAGE_INDEX(R.string.l10n_rt_phase_package_index),
    PACKAGE_RECOVERY(R.string.l10n_rt_phase_package_recovery),
    PACKAGE_PLAN(R.string.l10n_rt_phase_package_plan),
    PACKAGE_DOWNLOAD(R.string.l10n_rt_phase_package_download),
    PACKAGE_INSTALL(R.string.l10n_rt_phase_package_install),
    PACKAGE_UPGRADE(R.string.l10n_rt_phase_package_upgrade),
    PACKAGE_CHECK(R.string.l10n_rt_phase_package_check),
    PACKAGE_HOOKS(R.string.l10n_rt_phase_package_hooks),
    CONFIGURE(R.string.l10n_rt_phase_configure),
    LOCALE(R.string.l10n_rt_phase_locale),
    TIMEZONE(R.string.l10n_rt_phase_timezone),
    HOME(R.string.l10n_rt_phase_home),
    VERIFY(R.string.l10n_rt_phase_verify),
    VERIFY_PACKAGES(R.string.l10n_rt_phase_verify_packages),
    VERIFY_COMMANDS(R.string.l10n_rt_phase_verify_commands),
    VERIFY_LOCALE(R.string.l10n_rt_phase_verify_locale),
    READY(R.string.l10n_rt_phase_ready),
    CANCELLED(R.string.l10n_rt_phase_cancelled);

    val displayName: String get() = runtimeText(labelRes)
}

/**
 * A failed setup phase. Its text names the phase and, when the cause is a user-facing failure,
 * that reason; any other cause stays in the logs, never in the text.
 */
class RootlessSetupException(
    val phase: RootlessPhase,
    cause: Throwable,
) : IllegalStateException(null as String?, cause), dev.terminal.runtime.RuntimeUserMessage {
    private val reason: String? = cause.runtimeUserMessage()?.let { RuntimeUserText.format(it.messageRes, it.formatArgs) }
    override val messageRes: Int = if (reason != null) R.string.l10n_rt_phase_failed else R.string.l10n_rt_phase_failed_plain
    override val formatArgs: List<Any> = listOfNotNull(phase.displayName, reason)
    override val message: String get() = RuntimeUserText.format(messageRes, formatArgs)
}

/** Installs approved distribution rootfs archives; host PRoot executables stay in the APK. */
class RootlessBootstrapper(
    private val context: Context,
    private val layout: RootlessDebianLayout,
    private val reporter: RootlessProgressReporter = RootlessProgressReporter.NONE,
    private val createHardLink: (Path, Path) -> Path = Files::createLink,
    private val checkCancellation: () -> Unit = {},
    /**
     * Set only for a ue2 Environment. It then gets native hard links where the storage keeps them
     * and ue2's link store otherwise, never PRoot's emulated-links format. The engine creates the
     * archive's hard links in a link-store installation.
     */
    private val ue2Engine: (() -> RootlessEngine.Ue2)? = null,
    /** Debug builds only (docs/RUNTIMES.md): install a ue2 Environment with forced link emulation. */
    private val forceUe2LinkEmulation: () -> Boolean = { Ue2LinkStore.debugOverrideRequested() },
    private val applyUe2HardLinks: (RootlessEngine.Ue2, Path, Path, List<RootlessHardLink>, Boolean) -> Unit =
        { engine, rootfs, store, links, force -> Ue2LinkStore.applyHardLinks(engine, rootfs, store, links, force, checkCancellation) },
) {
    private val installMutex = Mutex()
    private val distribution = layout.distribution
    private val extractor = RootlessArchiveExtractor(distribution.archiveRoot, MAX_EXTRACTED_BYTES,
        checkCancellation = checkCancellation)

    suspend fun installIfNeeded(): Result<Unit> = withContext(Dispatchers.IO) {
        installMutex.withLock {
            if (RootlessNativeMigration.pending(layout.root.parentFile.toPath())) return@withLock Result.failure(
                RuntimeUserStateException(RootlessNativeMigration.PENDING_MESSAGE))
            layout.validateInstalledRootfs().fold(
                onSuccess = { Result.success(Unit) },
                onFailure = { install() },
            )
        }
    }

    suspend fun remove(removeHome: Boolean = false): Result<Unit> = withContext(Dispatchers.IO) {
        installMutex.withLock {
            runCatching {
                checkUser(!RootlessNativeMigration.pending(layout.root.parentFile.toPath()), RootlessNativeMigration.PENDING_MESSAGE)
                validateRemovalPath(layout.root.toPath(), context.filesDir, "Unsafe environment root")
                val downloads = layout.downloadDirectory(context.cacheDir).toPath()
                validateRemovalPath(downloads.parent, context.cacheDir, "Unsafe download cache parent")
                removeRootlessImage(
                    layout.rootfs.toPath(),
                    downloads,
                    layout.home.toPath(),
                    removeHome,
                )
            }
        }
    }

    private fun validateRemovalPath(path: Path, base: java.io.File, message: String) {
        // Android's app data directory may itself use a platform alias such as /data/user/0.
        // Resolve that trusted base while rejecting links below it into another environment.
        val absolute = path.toAbsolutePath().normalize()
        val basePath = base.toPath().toAbsolutePath().normalize()
        val canonicalBase = base.canonicalFile.toPath()
        val expected = when {
            absolute.startsWith(basePath) -> canonicalBase.resolve(basePath.relativize(absolute))
            absolute.startsWith(canonicalBase) -> absolute
            else -> error(message)
        }
        check(path.toFile().canonicalFile.toPath() == expected) { message }
    }

    private fun install(): Result<Unit> = runCatching {
        val rootfs = layout.rootfs.toPath()
        val store = layout.ue2LinkStore.toPath()
        val downloadDirectory = layout.downloadDirectory(context.cacheDir).toPath()
        Files.createDirectories(downloadDirectory)
        // ue2 only: NATIVE or UE2_LINK_STORE, decided before anything is extracted.
        var ue2Format: RootlessStorageFormat.LaunchFormat? = null
        var forceEmulation = false
        phase(RootlessPhase.STORAGE, runtimeText(R.string.l10n_rt_progress_storage)) {
            dev.terminal.runtime.requireUser(ANDROID_ARM64 in android.os.Build.SUPPORTED_ABIS, dev.terminal.runtime.R.string.l10n_rt_unsupported_abi)
            // installIfNeeded() reaches install() only for an invalid rootfs. Reclaim
            // interrupted app-owned state before measuring free space for the retry.
            cleanupIncompleteRootlessInstall(rootfs, downloadDirectory)
            dev.terminal.runtime.requireUser(StatFs(context.filesDir.path).availableBytes >= distribution.minimumFreeMiB * 1024 * 1024,
                dev.terminal.runtime.R.string.l10n_rt_free_space_required,
                android.text.format.Formatter.formatShortFileSize(context, distribution.minimumFreeMiB * 1024L * 1024L))
            if (ue2Engine != null) {
                // Before the download: the extractor must know whether to create hard links itself.
                val requested = forceUe2LinkEmulation()
                ue2Format = Ue2LinkStore.selectFormat(RootlessStorageFormat.restoredDataFormat(layout.root.toPath()), requested) {
                    rootlessStorageKeepsHardLinks(rootfs.parent, createHardLink)
                }
                forceEmulation = requested && ue2Format == RootlessStorageFormat.LaunchFormat.UE2_LINK_STORE
                // Refuse stubs that outlived an earlier store before anything is downloaded.
                if (ue2Format == RootlessStorageFormat.LaunchFormat.UE2_LINK_STORE) prepareUe2LinkStoreLocation(rootfs.parent)
            }
        }
        val linkStore = ue2Format == RootlessStorageFormat.LaunchFormat.UE2_LINK_STORE

        val archive = downloadDirectory.resolve("${distribution.directory}-${UUID.randomUUID()}.tar.xz")
        val staging = rootfs.parent.resolve(".rootfs-install-${UUID.randomUUID()}")
        var published = false
        try {
            phase(RootlessPhase.DOWNLOAD, runtimeText(R.string.l10n_rt_progress_download_pinned, distribution.displayName)) {
                downloadPinnedArchive(archive)
            }
            phase(RootlessPhase.CHECKSUM, runtimeText(R.string.l10n_rt_progress_checksum)) {
                extractor.verifySha256(archive, distribution.sha256) { completed, total ->
                    reporter.update(RootlessProgressUpdate(RootlessPhase.CHECKSUM, runtimeText(R.string.l10n_rt_progress_checksum_running),
                        if (total > 0) completed.toFloat() / total else null, completed, total))
                }
            }
            phase(RootlessPhase.EXTRACT, runtimeText(R.string.l10n_rt_progress_extract)) {
                Files.createDirectory(staging)
                // The store exists before the first engine command, which may already emulate links.
                if (linkStore) {
                    reporter.report(RootlessPhase.EXTRACT, runtimeText(R.string.l10n_rt_progress_ue2_link_store))
                    Ue2LinkStore.create(store, forceEmulation)
                }
                val hardLinks = if (linkStore) RootlessHardLinkWriter { root, links ->
                    applyUe2HardLinks(requireNotNull(ue2Engine).invoke(), root, store, links, forceEmulation)
                } else null
                extractor.extract(archive, staging, hardLinks) { entries, bytes ->
                    reporter.update(RootlessProgressUpdate(RootlessPhase.EXTRACT,
                        runtimeText(R.string.l10n_rt_progress_extract_count, entries, bytes / (1024 * 1024))))
                }
                configureRootlessRootfs(staging, distribution)
                when {
                    ue2Engine == null -> RootlessStorageFormat.prepareNewInstallation(staging,
                        RootlessStorageFormat.restoredDataFormat(layout.root.toPath()), createHardLink)
                    linkStore -> RootlessStorageFormat.prepareUe2LinkStoreInstallation(staging)
                    else -> try {
                        RootlessStorageFormat.prepareNewInstallation(staging, RootlessStorageFormat.LaunchFormat.NATIVE, createHardLink)
                    } catch (refused: IllegalArgumentException) {
                        // The early probe passed; the storage stopped keeping hard links meanwhile.
                        throw RuntimeUserStateException(R.string.l10n_rt_ue2_native_links_changed, cause = refused)
                    }
                }
                if (RootlessStorageFormat.usesEmulatedLinks(staging)) {
                    reporter.report(RootlessPhase.EXTRACT, runtimeText(R.string.l10n_rt_progress_proot_link_emulation))
                }
                val stubs = if (linkStore) store.toFile() else null
                require(Ue2LinkStore.hostFile(stubs, staging.resolve("bin/sh").toFile()).canExecute()) {
                    "${distribution.displayName} archive does not contain an executable /bin/sh"
                }
                require(distribution.packageExecutables.any { Ue2LinkStore.hostFile(stubs, staging.resolve(it).toFile()).canExecute() }) {
                    "${distribution.displayName} archive does not contain its package manager"
                }
            }
            phase(RootlessPhase.ACTIVATE, runtimeText(R.string.l10n_rt_progress_activate)) {
                try {
                    Files.move(staging, rootfs, StandardCopyOption.ATOMIC_MOVE)
                } catch (_: AtomicMoveNotSupportedException) {
                    Files.move(staging, rootfs)
                }
                published = true
                layout.validateInstalledRootfs().getOrThrow()
            }
        } finally {
            runCatching { Files.deleteIfExists(archive) }
            runCatching { if (Files.exists(staging)) deleteRootlessTree(staging) }
            // Objects of an unpublished attempt belong to no rootfs; home cannot reach them yet.
            if (linkStore && !published) runCatching { deleteUe2LinkStore(rootfs.parent) }
        }
    }

    private inline fun <T> phase(phase: RootlessPhase, detail: String, block: () -> T): T {
        checkCancellation()
        reporter.report(phase, detail)
        return try {
            block()
        } catch (error: CancellationException) {
            throw error
        } catch (error: RootlessSetupException) {
            throw error
        } catch (error: Throwable) {
            throw RootlessSetupException(phase, error)
        }
    }

    private fun downloadPinnedArchive(destination: Path) {
        val maximumArchiveBytes = distribution.maximumArchiveMiB * 1024 * 1024
        val connection = (distribution.archiveUrl.toURL().openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            instanceFollowRedirects = true
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
        }
        try {
            checkCancellation()
            require(connection.responseCode in 200..299) { "HTTP ${connection.responseCode}" }
            require(connection.url.protocol.equals("https", ignoreCase = true)) { "download redirected outside HTTPS" }
            require(connection.contentLengthLong < 0 || connection.contentLengthLong <= maximumArchiveBytes) {
                "archive is larger than the approved ${distribution.maximumArchiveMiB} MiB limit"
            }
            val expected = connection.contentLengthLong.takeIf { it > 0 }
            BufferedInputStream(connection.inputStream).use { input ->
                BufferedOutputStream(Files.newOutputStream(destination)).use { output ->
                    val buffer = ByteArray(BUFFER_SIZE)
                    var total = 0L
                    while (true) {
                        checkCancellation()
                        val count = input.read(buffer)
                        if (count < 0) break
                        total += count
                        require(total <= maximumArchiveBytes) { "archive is larger than the approved ${distribution.maximumArchiveMiB} MiB limit" }
                        output.write(buffer, 0, count)
                        reporter.update(RootlessProgressUpdate(RootlessPhase.DOWNLOAD, runtimeText(R.string.l10n_rt_progress_download, distribution.displayName),
                            expected?.let { (total.toFloat() / it).coerceIn(0f, 1f) }, total, expected))
                    }
                }
            }
        } finally {
            connection.disconnect()
        }
    }

    private companion object {
        const val ANDROID_ARM64 = "arm64-v8a"
        const val MAX_EXTRACTED_BYTES = 2L * 1024 * 1024 * 1024
        const val CONNECT_TIMEOUT_MS = 20_000
        const val READ_TIMEOUT_MS = 30_000
        const val BUFFER_SIZE = 64 * 1024
    }
}

/**
 * Whether [directory] keeps a hard link after its original is unlinked. The probe lives in an
 * `.rootfs-install-` directory, so an interrupted probe is reclaimed like a partial install.
 */
internal fun rootlessStorageKeepsHardLinks(directory: Path, createHardLink: (Path, Path) -> Path = Files::createLink): Boolean {
    val probe = Files.createTempDirectory(directory, ".rootfs-install-link-probe-")
    return try {
        val original = Files.write(probe.resolve("original"), byteArrayOf(1))
        val linked = probe.resolve("linked")
        try {
            createHardLink(linked, original)
        } catch (_: java.io.IOException) {
            return false
        } catch (_: UnsupportedOperationException) {
            return false
        }
        Files.delete(original)
        Files.readAllBytes(linked).contentEquals(byteArrayOf(1))
    } finally {
        deleteRootlessTreeIfPresent(probe)
    }
}

/**
 * Deletes image data and, only when explicitly requested, that distribution's separate home.
 * ue2's link store goes with the rootfs. A kept home first gets its stubs turned back into
 * ordinary files from that store (refused before anything is deleted if their data is missing). The store is deleted last, after
 * home and `tmp/graphics-shm` (the other private bind where ue2 can leave stubs), so an
 * interrupted removal always leaves the store behind as the sign that stubs may remain.
 */
internal fun removeRootlessImage(rootfs: Path, downloadDirectory: Path? = null, home: Path? = null, removeHome: Boolean = false) {
    if (removeHome) {
        requireNotNull(home) { "A distribution home is required when removing home data" }
        require(home.normalize().parent == rootfs.normalize().parent) { "Home must belong to the removed distribution" }
    }
    val store = Ue2LinkStore.directory(rootfs.parent)
    val hasStore = Files.exists(store, NOFOLLOW_LINKS)
    if (hasStore && !removeHome) Ue2LinkStore.materialize(home ?: rootfs.parent.resolve("home"), store)
    deleteRootlessTreeIfPresent(rootfs)
    downloadDirectory?.let(::deleteRootlessTreeIfPresent)
    if (Files.isDirectory(rootfs.parent, NOFOLLOW_LINKS)) {
        Files.list(rootfs.parent).use { files ->
            files.filter { it.fileName.toString().startsWith(".rootfs-install-") }
                .forEach(::deleteRootlessTreeIfPresent)
        }
    }
    if (removeHome) deleteRootlessTreeIfPresent(requireNotNull(home))
    if (hasStore) deleteUe2LinkStore(rootfs.parent)
}

/**
 * Deletes ue2's link store of [environmentRoot] together with `tmp/graphics-shm`, which is bound
 * at /dev/shm without `--share`, so ue2 may have left stubs there. That directory is scratch space
 * that sessions recreate. The store goes last.
 */
private fun deleteUe2LinkStore(environmentRoot: Path) {
    deleteRootlessTreeIfPresent(Ue2LinkStore.sharedMemory(environmentRoot))
    deleteRootlessTreeIfPresent(Ue2LinkStore.directory(environmentRoot))
}

/**
 * Before a new link store is created in [environmentRoot]: stubs that outlived an earlier store
 * would name objects of the new one, because ue2 numbers objects by host inode numbers, which the
 * file system reuses. Stubs left in home refuse the installation; `tmp/graphics-shm` is scratch
 * space and is cleared.
 */
internal fun prepareUe2LinkStoreLocation(environmentRoot: Path) {
    check(!Files.exists(Ue2LinkStore.directory(environmentRoot), NOFOLLOW_LINKS)) { "ue2 link store already exists" }
    checkUser(!Ue2LinkStore.containsStubs(environmentRoot.resolve("home")), UE2_STALE_HOME_STUBS)
    deleteRootlessTreeIfPresent(Ue2LinkStore.sharedMemory(environmentRoot))
}

/**
 * Removes only invalid/incomplete app-owned installation state before a retry. A ue2 link store
 * whose rootfs is gone is stale and is removed too, after home's stubs are turned back into
 * ordinary files from it (refused before anything is removed if their data is missing).
 */
internal fun cleanupIncompleteRootlessInstall(rootfs: Path, downloadDirectory: Path) {
    val hasStore = Files.exists(Ue2LinkStore.directory(rootfs.parent), NOFOLLOW_LINKS)
    if (hasStore) Ue2LinkStore.materialize(rootfs.parent.resolve("home"), Ue2LinkStore.directory(rootfs.parent))
    if (Files.exists(rootfs)) deleteRootlessTree(rootfs)
    Files.list(downloadDirectory).use { files -> files.forEach(::deleteRootlessTreeIfPresent) }
    Files.list(rootfs.parent).use { files ->
        files.filter { it.fileName.toString().startsWith(".rootfs-install-") }
            .forEach(::deleteRootlessTreeIfPresent)
    }
    if (hasStore) deleteUe2LinkStore(rootfs.parent)
}


internal val UE2_STALE_HOME_STUBS = R.string.l10n_rt_ue2_stale_home_stubs

private fun deleteRootlessTreeIfPresent(path: Path) {
    if (Files.isDirectory(path, NOFOLLOW_LINKS)) deleteRootlessTree(path) else Files.deleteIfExists(path)
}

internal fun deleteRootlessTree(root: Path) {
    // Distribution archives may contain read-only directories. Restore only owner
    // access within the discarded tree, and never follow links outside that tree.
    val pending = ArrayDeque<Pair<Path, Boolean>>()
    pending.addLast(root to false)
    while (pending.isNotEmpty()) {
        val (path, visited) = pending.removeLast()
        if (!visited && Files.isDirectory(path, NOFOLLOW_LINKS)) {
            val permissions = Files.getPosixFilePermissions(path, NOFOLLOW_LINKS).toMutableSet()
            permissions.addAll(listOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE))
            Files.setPosixFilePermissions(path, permissions)
            pending.addLast(path to true)
            Files.list(path).use { children -> children.forEach { pending.addLast(it to false) } }
        } else {
            Files.deleteIfExists(path)
        }
    }
}

internal fun configureRootlessRootfs(rootfs: Path, distribution: RootlessDistribution) {
    val etc = rootfs.resolve("etc")
    Files.createDirectories(etc)
    listOf(
        "resolv.conf" to "# DNS is supplied by the TERM Userspace Linux engine.\n",
        "hosts" to "127.0.0.1 localhost\n::1 localhost\n",
    ).forEach { (name, content) ->
        val target = etc.resolve(name)
        Files.deleteIfExists(target)
        Files.newBufferedWriter(target).use { it.write(content) }
    }
    if (distribution == RootlessDistribution.ARCH) {
        // The image contains old repository indexes. Extraction gives files a new
        // mtime, which can make pacman accept HTTP 304 and request removed packages.
        // Discard only bundled sync indexes, never the installed-package database.
        val sync = rootfs.resolve("var/lib/pacman/sync")
        if (Files.isDirectory(sync)) {
            Files.list(sync).use { entries -> entries.forEach(Files::delete) }
        }
    }
}
