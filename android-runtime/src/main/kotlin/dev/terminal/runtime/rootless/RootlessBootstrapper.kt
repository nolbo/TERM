package dev.terminal.runtime.rootless

import android.content.Context
import android.os.StatFs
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

enum class RootlessPhase(val displayName: String) {
    WAITING("다른 설치 작업 완료 대기"),
    EXECUTABLE("실행 파일 확인"),
    STORAGE("저장 공간 확인"),
    DOWNLOAD("배포판 이미지 다운로드"),
    CHECKSUM("무결성 검증"),
    EXTRACT("안전한 압축 해제"),
    ACTIVATE("설치 활성화"),
    MIGRATE("가속 형식 이전"),
    PACKAGES("배포판 기본 구성 설치"),
    PACKAGE_INDEX("패키지 저장소 목록 갱신"),
    PACKAGE_RECOVERY("이전 패키지 작업 확인·복구"),
    PACKAGE_PLAN("기본 패키지와 의존성 확인"),
    PACKAGE_DOWNLOAD("패키지 다운로드"),
    PACKAGE_INSTALL("패키지 압축 해제·설치"),
    PACKAGE_UPGRADE("기존 패키지 업그레이드"),
    PACKAGE_CHECK("패키지 무결성·의존성 확인"),
    PACKAGE_HOOKS("패키지 설치 후처리"),
    CONFIGURE("배포판 초기 설정"),
    LOCALE("로케일 생성"),
    TIMEZONE("시간대 설정 확인"),
    HOME("사용자 셸 설정 보완"),
    VERIFY("기본 환경 동작 검증"),
    VERIFY_PACKAGES("패키지 데이터베이스 검증"),
    VERIFY_COMMANDS("기본 명령 실행 검증"),
    VERIFY_LOCALE("로케일·홈·시간대 검증"),
    READY("Rootless 준비 완료"),
    CANCELLED("설치 취소됨"),
}

class RootlessSetupException(
    val phase: RootlessPhase,
    cause: Throwable,
) : IllegalStateException("${phase.displayName} 실패: ${cause.message ?: cause.javaClass.simpleName}", cause)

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
                IllegalStateException("중단된 가속 형식 이전을 먼저 복구하세요"))
            layout.validateInstalledRootfs().fold(
                onSuccess = { Result.success(Unit) },
                onFailure = { install() },
            )
        }
    }

    suspend fun remove(removeHome: Boolean = false): Result<Unit> = withContext(Dispatchers.IO) {
        installMutex.withLock {
            runCatching {
                check(!RootlessNativeMigration.pending(layout.root.parentFile.toPath())) { "중단된 가속 형식 이전을 먼저 복구하세요" }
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
        phase(RootlessPhase.STORAGE, "ARM64 지원과 설치 여유 공간을 확인하고 있습니다.") {
            require(ANDROID_ARM64 in android.os.Build.SUPPORTED_ABIS) {
                "지원되지 않는 ABI입니다: ${android.os.Build.SUPPORTED_ABIS.joinToString()} (필요: $ANDROID_ARM64)"
            }
            // installIfNeeded() reaches install() only for an invalid rootfs. Reclaim
            // interrupted app-owned state before measuring free space for the retry.
            cleanupIncompleteRootlessInstall(rootfs, downloadDirectory)
            require(StatFs(context.filesDir.path).availableBytes >= distribution.minimumFreeMiB * 1024 * 1024) {
                "최소 ${distribution.minimumFreeMiB} MiB의 여유 공간이 필요합니다"
            }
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
            phase(RootlessPhase.DOWNLOAD, "고정된 ${distribution.displayName} ARM64 이미지를 내려받고 있습니다.") {
                downloadPinnedArchive(archive)
            }
            phase(RootlessPhase.CHECKSUM, "내려받은 이미지의 SHA-256을 검증하고 있습니다.") {
                extractor.verifySha256(archive, distribution.sha256) { completed, total ->
                    reporter.update(RootlessProgressUpdate(RootlessPhase.CHECKSUM, "이미지 SHA-256을 검증하고 있습니다",
                        if (total > 0) completed.toFloat() / total else null, completed, total))
                }
            }
            phase(RootlessPhase.EXTRACT, "검증된 이미지를 격리된 설치 디렉터리에 풀고 있습니다.") {
                Files.createDirectory(staging)
                // The store exists before the first engine command, which may already emulate links.
                if (linkStore) {
                    reporter.report(RootlessPhase.EXTRACT, "하드링크를 사용할 수 없어 ue2 링크 저장소로 하드링크를 에뮬레이션합니다")
                    Ue2LinkStore.create(store, forceEmulation)
                }
                val hardLinks = if (linkStore) RootlessHardLinkWriter { root, links ->
                    applyUe2HardLinks(requireNotNull(ue2Engine).invoke(), root, store, links, forceEmulation)
                } else null
                extractor.extract(archive, staging, hardLinks) { entries, bytes ->
                    reporter.update(RootlessProgressUpdate(RootlessPhase.EXTRACT,
                        "파일 $entries 개 처리 · ${bytes / (1024 * 1024)} MiB 압축 해제"))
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
                        throw IllegalStateException(UE2_NATIVE_LINKS_CHANGED, refused)
                    }
                }
                if (RootlessStorageFormat.usesEmulatedLinks(staging)) {
                    reporter.report(RootlessPhase.EXTRACT, "하드링크를 사용할 수 없어 PRoot 링크 에뮬레이션으로 설치합니다. 파일 가속은 비활성화됩니다")
                }
                val stubs = if (linkStore) store.toFile() else null
                require(Ue2LinkStore.hostFile(stubs, staging.resolve("bin/sh").toFile()).canExecute()) {
                    "${distribution.displayName} archive does not contain an executable /bin/sh"
                }
                require(distribution.packageExecutables.any { Ue2LinkStore.hostFile(stubs, staging.resolve(it).toFile()).canExecute() }) {
                    "${distribution.displayName} archive does not contain its package manager"
                }
            }
            phase(RootlessPhase.ACTIVATE, "완성된 rootfs를 원자적으로 활성화하고 있습니다.") {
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
                        reporter.update(RootlessProgressUpdate(RootlessPhase.DOWNLOAD, "${distribution.displayName} 이미지를 내려받고 있습니다",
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
        const val UE2_NATIVE_LINKS_CHANGED = "설치 중 이 기기 저장소의 하드링크 동작이 바뀌어 Userspace 엔진 v2(ue2) 실행환경을 완성하지 못했습니다. " +
            "다시 시도하세요"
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
 * ue2's link store goes with the rootfs. Keeping a home that still has stubs in it is refused
 * before anything is deleted: their data lives in that store. The store is deleted last, after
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
    if (hasStore && !removeHome) check(!Ue2LinkStore.containsStubs(home ?: rootfs.parent.resolve("home"))) { Ue2LinkStore.HOME_STUBS_REFUSED }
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
    check(!Files.exists(Ue2LinkStore.directory(environmentRoot), NOFOLLOW_LINKS)) { "ue2 링크 저장소가 이미 있습니다" }
    check(!Ue2LinkStore.containsStubs(environmentRoot.resolve("home"))) { UE2_STALE_HOME_STUBS }
    deleteRootlessTreeIfPresent(Ue2LinkStore.sharedMemory(environmentRoot))
}

/**
 * Removes only invalid/incomplete app-owned installation state before a retry. A ue2 link store
 * whose rootfs is gone is stale and is removed too, unless home still has stubs that need it:
 * then nothing is removed and the retry is refused.
 */
internal fun cleanupIncompleteRootlessInstall(rootfs: Path, downloadDirectory: Path) {
    val hasStore = Files.exists(Ue2LinkStore.directory(rootfs.parent), NOFOLLOW_LINKS)
    if (hasStore) {
        check(!Ue2LinkStore.containsStubs(rootfs.parent.resolve("home"))) { UE2_HOME_STUBS_REINSTALL }
    }
    if (Files.exists(rootfs)) deleteRootlessTree(rootfs)
    Files.list(downloadDirectory).use { files -> files.forEach(::deleteRootlessTreeIfPresent) }
    Files.list(rootfs.parent).use { files ->
        files.filter { it.fileName.toString().startsWith(".rootfs-install-") }
            .forEach(::deleteRootlessTreeIfPresent)
    }
    if (hasStore) deleteUe2LinkStore(rootfs.parent)
}

private const val UE2_HOME_STUBS_REINSTALL = "홈에 ue2가 에뮬레이션한 하드링크가 있어 rootfs를 다시 설치할 수 없습니다. " +
    "그 데이터는 다시 설치할 때 지워지는 ue2 링크 저장소에 있습니다. 홈까지 함께 제거한 뒤 설치하세요"

internal const val UE2_STALE_HOME_STUBS = "홈에 이전 ue2 링크 저장소를 가리키던 하드링크가 남아 있어 새 링크 저장소로 설치할 수 없습니다. " +
    "그 데이터는 이미 지워졌습니다. 홈까지 함께 제거한 뒤 설치하세요"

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
