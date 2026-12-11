package dev.terminal.runtime.rootless

import dev.terminal.runtime.userError
import dev.terminal.runtime.R
import dev.terminal.runtime.RuntimeUserStateException
import dev.terminal.runtime.checkUser
import dev.terminal.runtime.requireUser
import dev.terminal.runtime.runtimeStatusText
import dev.terminal.runtime.runtimeText
import android.content.Context
import android.os.Environment
import dev.terminal.runtime.api.GuestConnection
import dev.terminal.runtime.api.RuntimeBackend
import dev.terminal.runtime.api.RuntimeConfig
import dev.terminal.runtime.api.RuntimeState
import dev.terminal.runtime.api.StopMode
import dev.terminal.runtime.native.ApkNativeExecutableLoader
import dev.terminal.runtime.native.NativeExecutableLoader
import dev.terminal.protocol.SessionController
import java.io.File
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.CancellationException

/** Permissionless distribution/glibc runtime. Its engine (PRoot and its loader, or ue2) must be immutable APK payloads. */
class RootlessDebianBackend(
    context: Context,
    private val executableLoader: NativeExecutableLoader = ApkNativeExecutableLoader(context),
    private val distribution: RootlessDistribution = RootlessDistribution.DEBIAN,
    private val usbBroker: dev.terminal.runtime.usb.UsbBroker? = null,
    storageRoot: File? = null,
    private val internalStorageAccess: () -> Boolean = { false },
    private val sharedFolders: () -> List<dev.terminal.runtime.storage.SharedFolderBinding> = { emptyList() },
    /** The Environment's recorded engine: null is PRoot, [RootlessEngine.UE2] is ue2. Never swapped. */
    private val engineKind: String? = null,
    reporter: RootlessProgressReporter = RootlessProgressReporter.NONE,
) : RuntimeBackend {
    init {
        require(RootlessEngine.isKnown(engineKind)) { "Unknown Rootless engine" }
    }
    private val appContext = context.applicationContext
    private val state = MutableStateFlow<RuntimeState>(RuntimeState.Stopped)
    private val progressTracker = RootlessProgressTracker(android.os.SystemClock::elapsedRealtime)
    private val installation = RootlessInstallation()
    /** The report for the latest failed preparation; cleared when preparation starts again. */
    @Volatile private var failureReportId: String? = null
    private val timeline = RootlessInstallTimeline(android.os.SystemClock::elapsedRealtime)
    private val progressReporter = object : RootlessProgressReporter {
        override fun report(phase: RootlessPhase, detail: String) = update(RootlessProgressUpdate(phase, detail))
        override fun update(progress: RootlessProgressUpdate) {
            installation.ensureActive()
            timeline.record(progress.phase)
            if (progressTracker.record(progress)) reporter.report(progress.phase, progressTracker.latest!!.update.detail)
        }
    }
    private val layout = RootlessDebianLayout(storageRoot ?: File(appContext.filesDir, "rootless/${distribution.directory}"), distribution,
        workspaceRoot = storageRoot?.let {
            if (it.canonicalFile == dev.terminal.runtime.session.SessionStorage.legacyRoot(appContext.filesDir, distribution.runtime).canonicalFile)
                File(appContext.filesDir, "workspace") else File(it, "workspace")
        })
    private val bootstrapper = RootlessBootstrapper(appContext, layout, progressReporter,
        checkCancellation = installation::ensureActive,
        // prepare() resolves the engine before installIfNeeded(); a ue2 Environment never uses PRoot.
        ue2Engine = if (engineKind == RootlessEngine.UE2) {
            { engine as? RootlessEngine.Ue2 ?: userError(RootlessEngine.UE2_UNAVAILABLE) }
        } else null)
    private val dns = RootlessDnsStore(appContext)
    private val prepareMutex = Mutex()
    private var controller: RootlessSessionController? = null
    private var engine: RootlessEngine? = null

    /** Resolves this Environment's engine from the APK. A ue2 Environment never falls back to PRoot. */
    private fun resolveEngine(): Result<RootlessEngine> = runCatching {
        if (engineKind == RootlessEngine.UE2) {
            RootlessEngine.Ue2(executableLoader.resolvePackagedExecutable(RootlessEngine.UE2_EXECUTABLE).getOrElse {
                throw RuntimeUserStateException(R.string.l10n_rt_ue2_engine_unavailable, cause = it)
            })
        } else RootlessEngine.Proot(executableLoader.resolvePackagedExecutable("proot").getOrThrow(),
            executableLoader.resolvePackagedExecutable("proot-loader").getOrThrow())
    }

    suspend fun prepare(): Result<Unit> = prepare(RuntimeConfig(imageDirectory = layout.root.path))

    override suspend fun prepare(config: RuntimeConfig): Result<Unit> = prepareMutex.withLock {
        // Do not run package operations or replace a controller underneath live sessions.
        if (RootlessEnvironmentProfile.validate(layout).isFailure && controller?.list()?.getOrThrow().orEmpty().isNotEmpty()) {
            return@withLock Result.failure(dev.terminal.runtime.RuntimeUserStateException(dev.terminal.runtime.R.string.l10n_rt_environment_has_sessions))
        }
        try {
            installation.run {
                checkUser(!RootlessNativeMigration.pending(layout.root.parentFile.toPath()), RootlessNativeMigration.PENDING_MESSAGE)
                if (progressTracker.latest?.update?.phase != RootlessPhase.WAITING) progressTracker.reset()
                failureReportId = null
                state.value = RuntimeState.Preparing
                timeline.reset()
                layout.createHostDirectories()
                progressReporter.report(RootlessPhase.EXECUTABLE, runtimeText(R.string.l10n_rt_progress_executable))
                dev.terminal.runtime.requireUser("arm64-v8a" in android.os.Build.SUPPORTED_ABIS, dev.terminal.runtime.R.string.l10n_rt_unsupported_abi)
                engine = resolveEngine().getOrElse {
                    throw RootlessSetupException(RootlessPhase.EXECUTABLE, it)
                }
                bootstrapper.installIfNeeded().getOrThrow()
                layout.validateInstalledRootfs().getOrThrow()
                if (RootlessEnvironmentProfile.validate(layout).isFailure) {
                    controller?.close()
                    controller = null
                    RootlessEnvironmentSetup(appContext, layout, requireNotNull(engine), progressReporter,
                        resolverFile = dns.resolverFile(layout)).prepare()
                } else configureRootlessLoginHome(layout)
                state.value = if (controller == null) RuntimeState.Stopped else RuntimeState.Ready
                if (timeline.installedSomething()) timeline.write(layout.rootfs,
                    timeline.entry(if (engine is RootlessEngine.Ue2) "ue2" else "proot", System.currentTimeMillis()))
                progressReporter.report(RootlessPhase.READY, runtimeText(R.string.l10n_rt_progress_ready, distribution.displayName))
                progressTracker.finish()
            }
            Result.success(Unit)
        } catch (cancelled: CancellationException) {
            engine = null
            state.value = RuntimeState.Stopped
            progressReporter.report(RootlessPhase.CANCELLED, runtimeText(RootlessInstallation.CANCELLED_MESSAGE))
            progressTracker.finish()
            throw cancelled
        } catch (error: Exception) {
            val failedEngine = engine
            engine = null
            val reason = error.runtimeStatusText(R.string.l10n_rt_setup_failed, distribution.displayName)
            progressTracker.finish()
            failureReportId = recordFailureReport(error, reason, failedEngine)
            state.value = RuntimeState.Failed(reason)
            Result.failure(error)
        }
    }

    /** Whether this distribution owns an interrupted old native-hardlink conversion journal. */
    fun hasInterruptedMigration(): Boolean = RootlessNativeMigration.pending(layout.root.parentFile.toPath()) &&
        RootlessNativeMigration.pendingOwner(layout.root.parentFile.toPath()) == distribution

    /**
     * Completes or rolls back an interrupted old conversion with the journal's own recovery
     * (STAGING/PUBLISHING restore the originals, COMMITTED finishes cleanup). No new conversion
     * is started. The service calls this automatically while every runtime is idle.
     */
    suspend fun recoverInterruptedMigration(): Result<Unit> = prepareMutex.withLock {
        runCatching {
            dev.terminal.runtime.checkUser(controller?.list()?.getOrThrow().orEmpty().isEmpty(), dev.terminal.runtime.R.string.l10n_rt_environment_has_sessions)
            state.value = RuntimeState.Preparing
            progressTracker.reset()
            progressReporter.report(RootlessPhase.MIGRATE, runtimeText(R.string.l10n_rt_progress_migration_recovery))
            controller?.close()
            controller = null
            val migration = RootlessNativeMigration(layout)
            migration.recover()
            layout.validateInstalledRootfs().getOrThrow()
            state.value = RuntimeState.Stopped
            progressReporter.report(RootlessPhase.READY, runtimeText(R.string.l10n_rt_progress_migration_recovered))
        }.onFailure { state.value = RuntimeState.Failed(it.runtimeStatusText(R.string.l10n_rt_migration_recovery_failed)) }
            .also { progressTracker.finish() }
    }

    // The service excludes controller startup/session creation while removing an image.
    suspend fun remove(removeHome: Boolean = false): Result<Unit> = prepareMutex.withLock {
        val sessions = controller?.list() ?: Result.success(emptyList())
        if (sessions.isFailure) return@withLock Result.failure(requireNotNull(sessions.exceptionOrNull()))
        if (sessions.getOrThrow().isNotEmpty()) return@withLock Result.failure(
            dev.terminal.runtime.RuntimeUserStateException(dev.terminal.runtime.R.string.l10n_rt_environment_has_sessions))
        state.value = RuntimeState.Preparing
        progressTracker.reset()
        controller?.close()
        controller = null
        engine = null
        bootstrapper.remove(removeHome).also { state.value = RuntimeState.Stopped }
    }

    override suspend fun start(): Result<Unit> = runCatching {
        if (controller != null) {
            state.value = RuntimeState.Ready
            return@runCatching
        }
        val prepared = engine ?: error("${distribution.displayName} must be prepared before start")
        controller = RootlessSessionController(layout, prepared, usbBroker = usbBroker,
            sharedFolders = sharedFolders,
            cacheDirectory = appContext.cacheDir, resolverFile = { dns.resolverFile(layout) }, sharedStorage = {
            // Query at session creation, including after returning from system settings.
            // The host-owned choice controls the bind, independently of guest launch variables.
            if (internalStorageAccess() && Environment.isExternalStorageManager()) Environment.getExternalStorageDirectory() else null
        })
        state.value = RuntimeState.Ready
    }.onFailure { state.value = RuntimeState.Failed(it.runtimeStatusText(R.string.l10n_rt_startup_failed, distribution.displayName)) }

    override suspend fun stop(mode: StopMode): Result<Unit> = runCatching {
        controller?.close()
        controller = null
        state.value = RuntimeState.Stopped
    }
    override fun observeState(): Flow<RuntimeState> = state.asStateFlow()
    override suspend fun connectGuestAgent(): Result<GuestConnection> = Result.failure(UnsupportedOperationException("Userspace Linux uses local IPC"))

    fun sessionController(): SessionController? = controller
    /** The stored report for the current failed status, if one was recorded. */
    fun failureReportId(): String? = failureReportId.takeIf { state.value is RuntimeState.Failed }

    private fun recordFailureReport(error: Exception, reason: String, failedEngine: RootlessEngine?): String? {
        val progress = progressTracker.latest
        val update = progress?.update
        return dev.terminal.runtime.diagnostics.InstallFailureReports.record(appContext,
            "Userspace Linux installation failed", listOf(
                "Operation" to "Userspace Linux preparation",
                "Distribution" to "${distribution.displayName} (${distribution.name}, release ${distribution.release})",
                "Engine" to (failedEngine?.javaClass?.simpleName ?: (engineKind ?: "proot") + " (not resolved)"),
                "Environment root" to layout.root,
                "Rootfs installed" to runCatching { layout.validateInstalledRootfs().isSuccess }.getOrNull(),
                "Phase" to update?.phase?.name,
                "Phase detail" to update?.detail,
                "Progress" to update?.let { u -> u.completedBytes?.let { "$it of ${u.totalBytes ?: "unknown"} bytes" } },
                "Elapsed" to progress?.let { "${((it.finishedAtElapsedMs ?: it.updatedAtElapsedMs) - it.startedAtElapsedMs) / 1000} s" },
                "Shown to user" to reason,
            ), error)
    }
    fun installProgress(): RootlessInstallProgress? = progressTracker.latest
    fun isInstallationActive(): Boolean = installation.active
    fun canCancelInstallation(): Boolean = installation.cancellable
    fun cancelInstallation(): Boolean = installation.cancel()

    /** Called only when the service queues preparation behind another runtime operation. */
    fun reportPreparationWaiting() {
        if (state.value == RuntimeState.Preparing) return
        progressTracker.reset()
        progressReporter.report(RootlessPhase.WAITING, runtimeText(R.string.l10n_rt_progress_waiting))
    }
    fun clearPreparationWaiting() {
        if (progressTracker.latest?.update?.phase == RootlessPhase.WAITING) progressTracker.reset()
    }
    /** Installation can supply a rootfs, but cannot fix an unsupported ABI or missing APK tools. */
    fun canInstall(): Boolean = "arm64-v8a" in android.os.Build.SUPPORTED_ABIS && resolveEngine().isSuccess

    fun hasInstalledImage(): Boolean = java.nio.file.Files.isDirectory(layout.rootfs.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS) &&
        layout.validateInstalledRootfs().isSuccess
    fun hasSoftwareData(): Boolean = java.nio.file.Files.exists(layout.rootfs.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS) ||
        java.nio.file.Files.isDirectory(layout.root.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS) &&
        layout.root.listFiles()?.any { it.name.startsWith(".rootfs-install-") } == true

    fun status(): RootlessStatus = if (progressTracker.latest?.let {
        it.update.phase == RootlessPhase.WAITING && it.finishedAtElapsedMs == null
    } == true) RootlessStatus.Checking else when (val current = state.value) {
        RuntimeState.Preparing, RuntimeState.Booting -> RootlessStatus.Checking
        is RuntimeState.Failed -> RootlessStatus.Error(current.reason)
        else -> if (engineKind == RootlessEngine.UE2) ue2Status() else layout.validateInstalledRootfs().fold(
            onSuccess = {
                executableLoader.resolvePackagedExecutable("proot").fold(
                    onSuccess = {
                        executableLoader.resolvePackagedExecutable("proot-loader").fold(
                            onSuccess = {
                                RootlessEnvironmentProfile.validate(layout).fold(
                                    onSuccess = { RootlessStatus.Ready },
                                    onFailure = { RootlessStatus.EnvironmentRequired(it.runtimeStatusText(R.string.l10n_rt_rootless_environment_required)) },
                                )
                            },
                            onFailure = { RootlessStatus.SetupRequired(it.runtimeStatusText(R.string.l10n_rt_rootless_proot_loader_required)) },
                        )
                    },
                    onFailure = { RootlessStatus.SetupRequired(it.runtimeStatusText(R.string.l10n_rt_rootless_proot_required)) },
                )
            },
            onFailure = { RootlessStatus.SetupRequired(it.runtimeStatusText(R.string.l10n_rt_rootless_rootfs_required, distribution.displayName)) },
        )
    }

    /** The engine is checked first: without ue2 in the APK nothing can install or run here. */
    private fun ue2Status(): RootlessStatus = resolveEngine().fold(
        onSuccess = {
            layout.validateInstalledRootfs().fold(
                onSuccess = {
                    RootlessEnvironmentProfile.validate(layout).fold(
                        onSuccess = { RootlessStatus.Ready },
                        onFailure = { RootlessStatus.EnvironmentRequired(it.runtimeStatusText(R.string.l10n_rt_rootless_environment_required)) },
                    )
                },
                onFailure = { RootlessStatus.SetupRequired(it.runtimeStatusText(R.string.l10n_rt_rootless_rootfs_required, distribution.displayName)) },
            )
        },
        onFailure = { RootlessStatus.SetupRequired(it.runtimeStatusText(RootlessEngine.UE2_UNAVAILABLE)) },
    )
}

sealed interface RootlessStatus {
    data object Checking : RootlessStatus
    data object Ready : RootlessStatus
    data class Error(val reason: String) : RootlessStatus
    data class SetupRequired(val reason: String) : RootlessStatus
    data class EnvironmentRequired(val reason: String) : RootlessStatus
}

class RootlessDebianLayout(val root: File, val distribution: RootlessDistribution = RootlessDistribution.DEBIAN,
    workspaceRoot: File? = null) {
    val rootfs = File(root, "rootfs")
    val home = File(root, "home")
    val tmp = File(root, "tmp")
    /** ue2's link store; used only when the rootfs is in the `ue2-link-store-1` format. */
    val ue2LinkStore = Ue2LinkStore.directory(root)
    val workspace = workspaceRoot ?: File(requireNotNull(root.parentFile?.parentFile) { "Rootless root must have an application parent" }, "workspace")

    /** UUID environments cannot overwrite another instance's download/staging cache. */
    internal fun downloadDirectory(cache: File): File {
        val independent = root.name != "legacy" && runCatching { dev.terminal.runtime.session.SessionStorage.validate(root.name) }.isSuccess
        return File(cache, if (independent) "rootless-downloads/environments/${distribution.directory}/${root.name}"
            else "rootless-downloads/${distribution.directory}")
    }

    fun createHostDirectories() {
        listOf(root, home, tmp).forEach { require(it.mkdirs() || it.isDirectory) { "Cannot create ${it.path}" } }
    }

    fun validateInstalledRootfs(): Result<Unit> = runCatching {
        requireUser(rootfs.isDirectory, R.string.l10n_rt_rootless_rootfs_missing, distribution.displayName)
        // A ue2 link-store rootfs may hold these as stubs; their data in the store is what runs.
        val linkStore = Ue2LinkStore.storeFor(rootfs)
        requireUser(Ue2LinkStore.hostFile(linkStore, File(rootfs, "bin/sh")).canExecute(), R.string.l10n_rt_rootless_shell_missing, distribution.displayName)
        requireUser(distribution.packageExecutables.any { Ue2LinkStore.hostFile(linkStore, File(rootfs, it)).canExecute() },
            R.string.l10n_rt_rootless_package_manager_missing, distribution.displayName)
    }
}
