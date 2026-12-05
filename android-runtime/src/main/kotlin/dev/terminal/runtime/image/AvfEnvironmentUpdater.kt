package dev.terminal.runtime.image

import dev.terminal.image.*
import dev.terminal.runtime.api.AvfMaintenanceBoot
import dev.terminal.runtime.api.RuntimeConfig
import dev.terminal.runtime.api.StopMode
import dev.terminal.runtime.avf.AvfBackend
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.util.UUID
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** The caller holds this storage's preparation lease and excludes sessions. No host filesystem mounts. */
internal class AvfEnvironmentUpdater(private val backend: AvfBackend, private val catalog: AvfImageCatalog = BundledAvfImageCatalog,
    private val copyFile: (Path, Path, () -> Unit) -> AvfSparseFiles.CopyResult = AndroidAvfSparseFiles::copy) {
    private fun maintenanceId(instanceId: String) = "maintenance-" +
        UUID.nameUUIDFromBytes(instanceId.toByteArray(Charsets.UTF_8)).toString().replace("-", "")

    suspend fun recover(root: Path, instanceId: String) {
        val maintenance = root.resolve(AvfImageTransitions.MAINTENANCE)
        if (Files.exists(maintenance, NOFOLLOW_LINKS) || AvfImageTransitions.interrupted(root)) {
            backend.verifyStoppedInstance(instanceId).getOrThrow()
            backend.discardMaintenance(maintenanceId(instanceId)).getOrThrow()
            AvfImageTransitions.recover(root)
            AvfImageTransitions.deleteTree(maintenance)
        }
    }

    suspend fun update(root: Path, instanceId: String, distribution: AvfDistribution, downloaded: Path,
        operation: String, progress: (AvfImageInstallPhase) -> Unit, activate: (() -> Unit) -> Unit) {
        require(operation in setOf("components", "rebase"))
        recover(root, instanceId)
        backend.verifyStoppedInstance(instanceId).getOrThrow()
        val old = AvfImageVerifier.verifyInstalled(root, distribution) as? ImageVerification.Ready
            ?: dev.terminal.runtime.userError(dev.terminal.runtime.R.string.l10n_rt_image_integrity_installed)
        val next = AvfImageVerifier.verify(downloaded, distribution) as? ImageVerification.Ready
            ?: dev.terminal.runtime.userError(dev.terminal.runtime.R.string.l10n_rt_image_integrity_new)
        dev.terminal.runtime.checkUser(AvfImageVerifier.sha256(downloaded.resolve(AvfImageLayout.MANIFEST_FILE)) ==
            catalog.find(distribution.releaseId)?.manifestSha256, dev.terminal.runtime.R.string.l10n_rt_image_catalog_mismatch)
        dev.terminal.runtime.checkUser(next.manifest.maintenanceVersion == 1, dev.terminal.runtime.R.string.l10n_rt_image_no_maintenance)
        dev.terminal.runtime.checkUser(next.manifest.formatVersion >= old.manifest.formatVersion, dev.terminal.runtime.R.string.l10n_rt_image_older_format)
        if (operation == "components") dev.terminal.runtime.checkUser(AvfImageUpdateChecker.kind(old.manifest, next.manifest) == AvfImageUpdateKind.COMPONENTS,
            dev.terminal.runtime.R.string.l10n_rt_image_full_update_required)
        val work = Files.createDirectory(root.resolve(AvfImageTransitions.MAINTENANCE))
        val candidate = work.resolve("candidate")
        var stopped = false
        val coroutine = currentCoroutineContext()
        val checkCancellation = { coroutine.ensureActive() }
        try {
            Files.move(downloaded, candidate)
            // prepare() owns full startup verification and records the installation receipt.
            progress(AvfImageInstallPhase.INSTALL)
            val state = work.resolve("old-state.img")
            copyFile(root.resolve("home.img"), state, checkCancellation)
            val id = maintenanceId(instanceId)
            backend.prepare(RuntimeConfig(instanceId = id, imageDirectory = candidate.toString(),
                imageDistribution = distribution.id, avfMaintenance = AvfMaintenanceBoot(operation,
                    root.resolve("system.img").toString(), state.toString(), old.manifest.formatVersion))).getOrThrow()
            progress(AvfImageInstallPhase.BOOT)
            backend.start().getOrThrow()
            progress(AvfImageInstallPhase.UPDATE)
            AvfPackageInitializer.initialize(backend.connectImageInitializer().getOrThrow(),
                timeoutMillis = 1_860_000, maintenance = true)
            withContext(NonCancellable) {
                backend.stop(StopMode.GRACEFUL).getOrThrow()
                backend.discardMaintenance(id).getOrThrow()
                stopped = true
            }
            checkCancellation()
            val result = if (operation == "rebase") candidate else {
                val result = Files.createDirectory(work.resolve("result"))
                for (name in AvfImageTransitions.payload.filter { it != "home.img" }) {
                    val source = root.resolve(name)
                    if (Files.exists(source, NOFOLLOW_LINKS)) {
                        require(Files.isRegularFile(source, NOFOLLOW_LINKS))
                        copyFile(source, result.resolve(name), checkCancellation)
                    }
                }
                Files.move(state, result.resolve("home.img"))
                AvfGuestComponents.record(result, candidate)
                result
            }
            stopped = false
            backend.prepare(RuntimeConfig(instanceId = id, imageDirectory = result.toString(), imageDistribution = distribution.id)).getOrThrow()
            progress(AvfImageInstallPhase.BOOT)
            backend.start().getOrThrow()
            AvfPackageInitializer.initialize(backend.connectImageInitializer().getOrThrow(), healthCheck = true)
            withContext(NonCancellable) {
                backend.stop(StopMode.GRACEFUL).getOrThrow()
                backend.discardMaintenance(id).getOrThrow()
                stopped = true
            }
            progress(AvfImageInstallPhase.INSTALL)
            // Full checks run outside the registry lock. The fence rechecks generation before moving files.
            AvfImageTransitions.activate(root, result, distribution, activate = { promote ->
                checkCancellation(); activate(promote)
            })
        } finally {
            withContext(NonCancellable) {
                if (!stopped) {
                    backend.discardMaintenance(maintenanceId(instanceId)).getOrThrow()
                    stopped = true
                }
                if (stopped) {
                    AvfImageTransitions.recover(root)
                    AvfImageTransitions.deleteTree(work)
                }
            }
        }
    }
}
