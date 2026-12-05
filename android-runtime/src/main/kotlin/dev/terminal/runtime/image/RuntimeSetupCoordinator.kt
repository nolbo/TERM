package dev.terminal.runtime.image

import android.content.Context
import androidx.work.WorkInfo
import androidx.work.WorkQuery
import androidx.work.multiprocess.RemoteWorkManager
import dev.terminal.image.BundledAvfImageCatalog
import java.nio.file.Path
import java.nio.file.Files
import java.nio.file.LinkOption
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Explicit installation downloads the selected distribution and requests service-owned initialization. */
class RuntimeSetupCoordinator(private val context: Context) {
    init { dev.terminal.runtime.RuntimeUserText.install(context) }
    /** Explicit Environment action only; never called from session startup. */
    suspend fun requestImageUpdate(storageId: String, operation: String) {
        require(operation in setOf("components", "rebase"))
        val distribution = distributionForStorage(context, storageId)
        dev.terminal.runtime.checkUser(BundledAvfImageCatalog.find(distribution) != null, dev.terminal.runtime.R.string.l10n_rt_image_not_approved)
        dev.terminal.runtime.session.StorageRegistry(context.filesDir).transaction {
            val key = dev.terminal.runtime.session.StorageRegistry.Key(dev.terminal.runtime.session.SessionRuntime.AVF, storageId)
            validateConnection(key)
            kotlinx.coroutines.runBlocking {
                val manager = RemoteWorkManager.getInstance(context)
                dev.terminal.runtime.checkUser(manager.getWorkInfos(WorkQuery.fromUniqueWorkNames(installationWorkNames(storageId)))
                    .awaitImageOperation().none { !it.state.isFinished }, dev.terminal.runtime.R.string.l10n_rt_image_operation_active)
                manager.enqueueUniqueWork(DebianImageDownloadWorker.workName(storageId), androidx.work.ExistingWorkPolicy.KEEP,
                    listOf(DebianImageDownloadWorker.request(distribution.releaseId, storageId, imageGeneration(key), operation)))
                    .awaitImageOperation()
            }
        }
    }
    /** Called only after installation consent, including the initial VM/package preparation. */
    suspend fun requestImageInstallation(storageId: String, releaseId: String? = null) {
        if (releaseId != null) dev.terminal.runtime.checkUser(BundledAvfImageCatalog.find(releaseId) != null, dev.terminal.runtime.R.string.l10n_rt_image_not_bundled)
        val distribution = distributionForStorage(context, storageId)
        val selectedReleaseId = releaseId ?: distribution.releaseId
        dev.terminal.runtime.checkUser(BundledAvfImageCatalog.find(selectedReleaseId)?.distribution == distribution,
            dev.terminal.runtime.R.string.l10n_rt_image_not_bundled)
        val imageRoot = dev.terminal.runtime.session.SessionStorage.root(context.filesDir,
            dev.terminal.runtime.session.SessionRuntime.AVF, storageId).toPath()
        dev.terminal.runtime.session.StorageRegistry(context.filesDir) {
            context.getSharedPreferences("session-profiles", Context.MODE_PRIVATE).all.mapValues { it.value as String }
        }.transaction {
            validateConnection(dev.terminal.runtime.session.StorageRegistry.Key(dev.terminal.runtime.session.SessionRuntime.AVF, storageId))
            val installed = dev.terminal.image.AvfImageVerifier.hasInstalledImage(imageRoot, distribution)
            val pending = dev.terminal.image.AvfPackageInitialization.isRequired(imageRoot) &&
                dev.terminal.image.AvfPackageInitialization.completedAt(imageRoot) == null
            if (!installed || pending) {
                dev.terminal.runtime.checkUser(installed || !Files.exists(imageRoot, LinkOption.NOFOLLOW_LINKS),
                    dev.terminal.runtime.R.string.l10n_rt_image_storage_occupied)
                // Enqueue and removal use the same process-shared lock; no late request can
                // recreate an image between the remover's final work check and file deletion.
                kotlinx.coroutines.runBlocking {
                    val manager = RemoteWorkManager.getInstance(context)
                    if (manager.getWorkInfos(WorkQuery.fromUniqueWorkNames(installationWorkNames(storageId)))
                            .awaitImageOperation().any { !it.state.isFinished }) return@runBlocking
                    manager.enqueueUniqueWork(DebianImageDownloadWorker.workName(storageId),
                        androidx.work.ExistingWorkPolicy.KEEP, listOf(DebianImageDownloadWorker.request(selectedReleaseId, storageId,
                            imageGeneration(dev.terminal.runtime.session.StorageRegistry.Key(dev.terminal.runtime.session.SessionRuntime.AVF, storageId)))))
                        .awaitImageOperation()
                }
            }
        }
    }

    suspend fun isInstallationActive(storageId: String): Boolean = RemoteWorkManager.getInstance(context)
        .getWorkInfos(WorkQuery.fromUniqueWorkNames(installationWorkNames(storageId)))
        .awaitImageOperation().any { !it.state.isFinished }

    /** Cancel the observed attempt only, so a stale view cannot cancel a later retry. */
    suspend fun cancelImageInstallation(workId: String) {
        RemoteWorkManager.getInstance(context).cancelWorkById(java.util.UUID.fromString(workId))
            .awaitImageOperation()
    }

    /**
     * Storage IDs among [storageIds] with an unfinished installation, from one WorkManager query.
     * An Environment list would otherwise make one cross-process call per AVF Environment.
     */
    suspend fun activeInstallations(storageIds: Collection<String>): Set<String> {
        val sources = storageIds.distinct().associateWith(::installationStorageIds)
        if (sources.isEmpty()) return emptySet()
        val unfinished = RemoteWorkManager.getInstance(context)
            .getWorkInfos(WorkQuery.fromUniqueWorkNames(sources.values.flatten().distinct().map(DebianImageDownloadWorker::workName)))
            .awaitImageOperation().filter { !it.state.isFinished }.map { it.tags }
        return activeInstallationStorages(sources, unfinished)
            ?: sources.keys.filterTo(mutableSetOf()) { isInstallationActive(it) }
    }

    /** Metadata adoption never renames an already-enqueued legacy installation. */
    internal fun installationWorkNames(storageId: String): List<String> =
        installationStorageIds(storageId).map(DebianImageDownloadWorker::workName)

    /** The storage IDs whose installation work belongs to [storageId] (a migrated legacy storage keeps "legacy"). */
    private fun installationStorageIds(storageId: String): List<String> = buildList {
        add(storageId)
        if (storageId != "legacy" && dev.terminal.runtime.session.SessionStorage.isMigratedLegacy(context.filesDir,
                dev.terminal.runtime.session.SessionRuntime.AVF, storageId)) add("legacy")
    }

    /** Wait only for an installation already requested by the user; never enqueue from session startup. */
    suspend fun awaitInstalledImage(imageRoot: Path, storageId: String = "legacy") {
        // Leave existing images untouched, including invalid entries. Driver preparation
        // performs the authoritative checksum check instead of reading the image twice.
        if (Files.exists(imageRoot, LinkOption.NOFOLLOW_LINKS)) return
        val manager = RemoteWorkManager.getInstance(context)
        val workNames = installationWorkNames(storageId)
        while (true) {
            // Initialization may need the storage lease held by the launching
            // service. Once activated, that launch performs/joins package setup
            // itself instead of waiting on a worker blocked on the same lease.
            if (Files.exists(imageRoot, LinkOption.NOFOLLOW_LINKS)) return
            val history = manager.getWorkInfos(WorkQuery.fromUniqueWorkNames(workNames)).awaitImageOperation()
            val work = history.firstOrNull { !it.state.isFinished } ?: history.maxByOrNull { info ->
                info.tags.firstOrNull { it.startsWith(AvfImageInstallMonitor.REQUESTED_TAG) }
                    ?.removePrefix(AvfImageInstallMonitor.REQUESTED_TAG)?.toLongOrNull() ?: 0L
            }
            when (work?.state) {
                WorkInfo.State.SUCCEEDED -> {
                    dev.terminal.runtime.checkUser(Files.exists(imageRoot, LinkOption.NOFOLLOW_LINKS), dev.terminal.runtime.R.string.l10n_rt_image_install_required)
                    return
                }
                // The worker stores localized text for the app; reuse it, or the generic installation failure.
                WorkInfo.State.FAILED -> throw work.outputData.getString(DebianImageDownloadWorker.KEY_ERROR)
                    ?.takeIf(String::isNotBlank)?.let { dev.terminal.runtime.RuntimeLocalizedTextException(it) }
                    ?: dev.terminal.runtime.RuntimeUserStateException(dev.terminal.runtime.R.string.l10n_rt_image_install_failed)
                WorkInfo.State.CANCELLED -> dev.terminal.runtime.userError(dev.terminal.runtime.R.string.l10n_rt_image_install_cancelled)
                null -> dev.terminal.runtime.userError(dev.terminal.runtime.R.string.l10n_rt_image_install_required)
                else -> delay(1_000)
            }
        }
    }
}

/** Resolve authoritative storage metadata rather than accepting a caller's distribution. */
internal fun distributionForStorage(context: Context, storageId: String): dev.terminal.image.AvfDistribution =
    dev.terminal.runtime.session.EnvironmentRegistry(context.filesDir) {
        context.getSharedPreferences("session-profiles", Context.MODE_PRIVATE).all.mapValues { it.value as String }
    }.transaction {
        requireNotNull(forStorage(dev.terminal.runtime.session.StorageRegistry.Key(
            dev.terminal.runtime.session.SessionRuntime.AVF, storageId)).distribution).avfDistribution
    }

/**
 * [sources] maps each storage ID to the storage IDs its installation work is tagged with; [unfinishedTags]
 * are the tags of unfinished work. Null when a work item has no storage tag (enqueued before tags existed),
 * so the caller falls back to per-storage queries.
 */
internal fun activeInstallationStorages(sources: Map<String, List<String>>, unfinishedTags: List<Set<String>>): Set<String>? {
    val active = mutableSetOf<String>()
    for (tags in unfinishedTags) {
        active += tags.firstOrNull { it.startsWith(AvfImageInstallMonitor.STORAGE_TAG) }
            ?.removePrefix(AvfImageInstallMonitor.STORAGE_TAG) ?: return null
    }
    return sources.filterValues { ids -> ids.any { it in active } }.keys
}

private suspend fun <T> com.google.common.util.concurrent.ListenableFuture<T>.awaitImageOperation(): T =
    suspendCancellableCoroutine { continuation ->
        addListener({
            try { continuation.resume(get()) }
            catch (error: Exception) { continuation.resumeWithException(error.cause ?: error) }
        }, java.util.concurrent.Executor { it.run() })
        continuation.invokeOnCancellation { cancel(false) }
    }
