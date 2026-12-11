package dev.terminal.runtime.image

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkerParameters
import dev.terminal.image.BundledAvfImageCatalog
import dev.terminal.runtime.runtimeFailureText
import dev.terminal.image.AvfImageInstaller
import dev.terminal.image.AvfImageLayout
import dev.terminal.image.AvfImageRelease
import dev.terminal.image.AvfImageVerifier
import dev.terminal.image.ImageInstallResult
import dev.terminal.image.ImageVerification
import dev.terminal.image.AvfArtifactDownloader
import dev.terminal.runtime.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.pm.ServiceInfo
import androidx.core.app.NotificationCompat
import androidx.work.ForegroundInfo
import androidx.work.Constraints
import androidx.work.NetworkType
import androidx.work.WorkInfo
import androidx.work.WorkManager
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/** Distribution-independent worker. Class/work names retain persisted Debian work compatibility. */
class DebianImageDownloadWorker(
    appContext: Context,
    workerParams: WorkerParameters,
) : CoroutineWorker(appContext, workerParams) {
    private var startedAt = 0L
    private var lastProgress = Data.EMPTY
    private var lastReportedAt = -1L
    private var notificationChannelCreated = false
    private var foreground = false
    private var imageTarget: Path? = null
    private var workContext: kotlin.coroutines.CoroutineContext? = null

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        workContext = currentCoroutineContext()
        dev.terminal.runtime.RuntimeUserText.install(applicationContext)
        startedAt = android.os.SystemClock.elapsedRealtime()
        val releaseId = inputData.getString(KEY_RELEASE_ID) ?: return@withContext failure("Missing release ID")
        val release = BundledAvfImageCatalog.find(releaseId) ?: return@withContext failure("Unknown approved AVF release")
        val storageId = inputData.getString(KEY_STORAGE_ID) ?: "legacy"
        val generation = inputData.getLong(KEY_IMAGE_GENERATION, 0L)
        val operation = inputData.getString(KEY_OPERATION) ?: "install"
        if (operation !in setOf("install", "components", "rebase")) return@withContext failure("Invalid image operation")
        dev.terminal.runtime.lifecycle.ConnectionDiagnostics.record("image.work", storageId,
            "${release.distribution.id}.$operation.attempt:$runAttemptCount")
        val target = runCatching {
            dev.terminal.runtime.session.SessionStorage.root(applicationContext.filesDir,
                dev.terminal.runtime.session.SessionRuntime.AVF, storageId).toPath()
        }.getOrElse { return@withContext failure("Invalid storage ID", error = it) }
        imageTarget = target
        val stagingRoot = AvfImageDownloadStaging.path(target, id)
        val cacheRoot = AvfImageDownloadStaging.cachePath(target, id)
        var retryDownload = false
        return@withContext try {
            check(distributionForStorage(applicationContext, storageId) == release.distribution) { "AVF catalog distribution differs from environment" }
            dev.terminal.runtime.session.StorageRegistry(applicationContext.filesDir).transaction {
                validateImageGeneration(dev.terminal.runtime.session.StorageRegistry.Key(dev.terminal.runtime.session.SessionRuntime.AVF, storageId), generation)
            }
            report(AvfImageInstallPhase.PREPARING) // Starts the foreground service when Android allows it.
            AvfImageDownloadStaging.clean(target, id, preserveCurrent = true) { previousId ->
                val previous = WorkManager.getInstance(applicationContext).getWorkInfoById(previousId)
                    .get(10, TimeUnit.SECONDS)
                previous != null && !previous.state.isFinished
            }
            if (operation == "install" && Files.exists(target)) {
                report(AvfImageInstallPhase.VERIFY)
                val existing = AvfImageVerifier.verifyInstalled(target, release.distribution, ::checkCancellation)
                return@withContext if (existing is ImageVerification.Ready) {
                    initializeInstalledImage(storageId)
                } else failure("Existing AVF image is invalid; refusing replacement: ${(existing as ImageVerification.Invalid).reason}")
            }
            Files.createDirectories(target.parent)
            Files.createDirectories(stagingRoot)
            report(AvfImageInstallPhase.MANIFEST)
            AvfArtifactDownloader { isStopped }.downloadVerified(release.manifestUri,
                stagingRoot.resolve(AvfImageLayout.MANIFEST_FILE), 64 * 1024, release.manifestSha256, cacheRoot)
            if (AvfImageVerifier.sha256(stagingRoot.resolve(AvfImageLayout.MANIFEST_FILE), ::checkCancellation) != release.manifestSha256) {
                return@withContext failure("Downloaded manifest checksum does not match catalog",
                    dev.terminal.runtime.RuntimeLanguage.localized(applicationContext).getString(dev.terminal.runtime.R.string.l10n_rt_image_catalog_mismatch))
            }
            val manifest = AvfImageVerifier.parse(stagingRoot.resolve(AvfImageLayout.MANIFEST_FILE))
            check(manifest.guestDistribution == release.distribution) {
                "Downloaded manifest distribution differs from catalog"
            }
            listOf(AvfImageLayout.KERNEL_IMAGE to manifest.kernelSha256, AvfImageLayout.INITRD_IMAGE to manifest.initrdSha256,
                AvfImageLayout.SYSTEM_IMAGE to manifest.systemSha256, AvfImageLayout.HOME_IMAGE to manifest.homeSha256,
                AvfImageLayout.CONFIG_IMAGE to manifest.configSha256)
                .forEachIndexed { index, (name, hash) -> downloadArtifact(release, name, hash, stagingRoot, cacheRoot, index + 1) }
            report(AvfImageInstallPhase.VERIFY)
            // The installer/service hashes the stored files at its ownership boundary. The worker
            // has already checked the expanded stream hashes; do not read every disk again here.
            if (operation != "install") {
                initializeAvfImage(applicationContext, storageId, id.toString(), generation, operation) { report(it) }
                success("updated")
            } else when (
                val installed = installImage(stagingRoot, target, storageId, generation, release.distribution)
            ) {
                is ImageInstallResult.Installed -> initializeInstalledImage(storageId)
                is ImageInstallResult.AlreadyInstalled -> if (installed.verification is ImageVerification.Ready)
                    initializeInstalledImage(storageId)
                    else failure("Existing AVF image is invalid; refusing replacement: " +
                        (installed.verification as ImageVerification.Invalid).reason)
                is ImageInstallResult.Failed -> failure(installed.reason, error = installed.cause)
            }
        } catch (error: CancellationException) {
            dev.terminal.runtime.lifecycle.ConnectionDiagnostics.record("image.cancelled", storageId)
            throw error
        } catch (error: java.io.IOException) {
            val retries = runCatching { AvfImageDownloadStaging.recordRetry(target, id) }.getOrDefault(runAttemptCount + 1)
            if (retries <= MAX_RETRIES) {
                retryDownload = true
                dev.terminal.runtime.lifecycle.ConnectionDiagnostics.record("image.retry", storageId, error = error)
                Result.retry()
            } else failure(error.message ?: "Download failed",
                dev.terminal.runtime.RuntimeLanguage.localized(applicationContext).getString(dev.terminal.runtime.R.string.l10n_rt_image_download_failed),
                error)
        } catch (error: Exception) {
            dev.terminal.runtime.lifecycle.ConnectionDiagnostics.record("image.failed", storageId, error = error)
            failure(error.message ?: error.javaClass.simpleName, applicationContext.runtimeFailureText(error), error)
        } finally {
            val cancelled = isStopped && stopReason == WorkInfo.STOP_REASON_CANCELLED_BY_APP
            AvfImageDownloadStaging.finish(target, id, keep = !cancelled && (retryDownload || isStopped))
        }
    }

    private fun installImage(stagingRoot: Path, target: Path, storageId: String, generation: Long,
        distribution: dev.terminal.image.AvfDistribution): ImageInstallResult {
        report(AvfImageInstallPhase.INSTALL)
        val registry = dev.terminal.runtime.session.StorageRegistry(applicationContext.filesDir) {
            applicationContext.getSharedPreferences("session-profiles", Context.MODE_PRIVATE).all.mapValues { it.value as String }
        }
        return AvfImageInstaller.install(stagingRoot, target, activate = { promote ->
            registry.transaction {
                validateImageGeneration(dev.terminal.runtime.session.StorageRegistry.Key(dev.terminal.runtime.session.SessionRuntime.AVF, storageId), generation)
                promote()
            }
        }, checkCancellation = ::checkCancellation, initializePackageIndexes = true, expectedDistribution = distribution,
            consumeStagingDirectory = true)
    }

    private suspend fun initializeInstalledImage(storageId: String): Result {
        val root = dev.terminal.runtime.session.SessionStorage.root(applicationContext.filesDir,
            dev.terminal.runtime.session.SessionRuntime.AVF, storageId).toPath()
        // Legacy image releases and pre-upgrade installs have no initialization request.
        if (!dev.terminal.image.AvfPackageInitialization.isRequired(root)) return success("already_installed")
        report(AvfImageInstallPhase.BOOT)
        initializeAvfImage(applicationContext, storageId) { phase -> report(phase) }
        // The service leaves the refresh pending when guest networking is off.
        return success(if (dev.terminal.image.AvfPackageInitialization.completedAt(root) == null)
            STATUS_REFRESH_DEFERRED else "initialized")
    }

    private fun downloadArtifact(release: AvfImageRelease, name: String, hash: String, stagingRoot: Path, cacheRoot: Path, index: Int) {
        val artifactUri = release.manifestUri.resolve(if (release.gzipArtifacts) "$name.gz" else name)
        report(AvfImageInstallPhase.DOWNLOAD, index)
        AvfArtifactDownloader { isStopped }.downloadVerified(artifactUri, stagingRoot.resolve(name),
            release.maxArtifactBytes, hash, cacheRoot, release.gzipArtifacts) { bytes, total ->
                report(AvfImageInstallPhase.DOWNLOAD, index, bytes, total)
            }
    }

    /**
     * Android 12+ refuses to start a foreground service while the app is in the background. A
     * retried, rescheduled or constraint-delayed run often starts there, so a refusal continues
     * the installation as an ordinary job instead of failing it; later phases ask again.
     */
    @Synchronized private fun promoteToForeground() {
        if (foreground) return
        foreground = try {
            setForegroundAsync(foregroundInfo()).get()
            true
        } catch (error: java.util.concurrent.ExecutionException) {
            val cause = error.cause as? IllegalStateException ?: throw error
            checkCancellation()
            dev.terminal.runtime.lifecycle.ConnectionDiagnostics.record("image.background",
                inputData.getString(KEY_STORAGE_ID) ?: "legacy", error = cause)
            android.util.Log.i("TERM", "AVF image work continues without a foreground service: ${cause.javaClass.simpleName}")
            false
        }
    }

    @Synchronized private fun report(phase: AvfImageInstallPhase, artifact: Int = 0, bytes: Long? = null, total: Long? = null) {
        checkCancellation()
        val stepChanged = lastProgress.getString(AvfImageInstallMonitor.KEY_PHASE) != phase.name ||
            lastProgress.getInt(AvfImageInstallMonitor.KEY_ARTIFACT, 0) != artifact
        if (stepChanged) {
            dev.terminal.runtime.lifecycle.ConnectionDiagnostics.record("image.phase", inputData.getString(KEY_STORAGE_ID) ?: "legacy",
                "${phase.name}.artifact:$artifact")
        }
        val now = android.os.SystemClock.elapsedRealtime()
        if (lastProgress.getString(AvfImageInstallMonitor.KEY_PHASE) == phase.name &&
            lastProgress.getInt(AvfImageInstallMonitor.KEY_ARTIFACT, 0) == artifact &&
            now - lastReportedAt < 500 && (total == null || bytes != total)) return
        lastProgress = Data.Builder()
            .putString(AvfImageInstallMonitor.KEY_STORAGE, inputData.getString(KEY_STORAGE_ID) ?: "legacy")
            .putString(AvfImageInstallMonitor.KEY_PHASE, phase.name)
            .putInt(AvfImageInstallMonitor.KEY_ARTIFACT, artifact)
            .putLong(AvfImageInstallMonitor.KEY_BYTES, bytes ?: -1)
            .putLong(AvfImageInstallMonitor.KEY_TOTAL, total ?: -1)
            .putLong(AvfImageInstallMonitor.KEY_STARTED, startedAt)
            .putLong(AvfImageInstallMonitor.KEY_UPDATED, now).build()
        // Blocking callbacks run only on Dispatchers.IO. Persist each throttled update in order.
        setProgressAsync(lastProgress).get()
        lastReportedAt = now
        // The user may have returned to the app since a background start; ask again once per step.
        if (stepChanged && phase != AvfImageInstallPhase.COMPLETE) promoteToForeground()
        // Without the foreground service nothing removes an ongoing notification when the work ends.
        if (foreground) applicationContext.getSystemService(NotificationManager::class.java)
            .notify(id.hashCode() and Int.MAX_VALUE, foregroundInfo().notification)
    }

    private fun success(status: String): Result {
        report(AvfImageInstallPhase.COMPLETE)
        // WorkManager clears running progress at completion; outputData retains the final snapshot.
        return Result.success(Data.Builder().putAll(lastProgress).putString(KEY_STATUS, status).build())
    }

    private fun checkCancellation() {
        workContext?.ensureActive()
        if (isStopped) throw CancellationException("AVF image installation cancelled")
    }

    private fun foregroundInfo(): ForegroundInfo {
        val manager = applicationContext.getSystemService(NotificationManager::class.java)
        if (!notificationChannelCreated) {
            manager.createNotificationChannel(NotificationChannel(CHANNEL_ID,
                dev.terminal.runtime.RuntimeLanguage.localized(applicationContext).getString(dev.terminal.runtime.R.string.l10n_rt_image_notification_channel), NotificationManager.IMPORTANCE_LOW))
            notificationChannelCreated = true
        }
        val notification = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification_terminal)
            .setContentTitle(dev.terminal.runtime.RuntimeLanguage.localized(applicationContext).getString(dev.terminal.runtime.R.string.l10n_rt_image_notification_title))
            .setContentText(applicationContext.getString(when (lastProgress.getString(AvfImageInstallMonitor.KEY_PHASE)) {
                "MANIFEST" -> dev.terminal.runtime.R.string.l10n_rt_image_notification_manifest
                "DOWNLOAD" -> dev.terminal.runtime.R.string.l10n_rt_image_notification_download
                "VERIFY" -> dev.terminal.runtime.R.string.l10n_rt_image_notification_verify
                "INSTALL" -> dev.terminal.runtime.R.string.l10n_rt_image_notification_install
                "BOOT" -> dev.terminal.runtime.R.string.l10n_rt_image_notification_boot
                "APT_REFRESH" -> dev.terminal.runtime.R.string.l10n_rt_image_notification_apt_refresh
                "UPDATE" -> dev.terminal.runtime.R.string.l10n_rt_image_notification_update
                "COMPLETE" -> dev.terminal.runtime.R.string.l10n_rt_image_notification_complete
                else -> dev.terminal.runtime.R.string.l10n_rt_image_notification_preparing
            }))
            .setOngoing(true).setProgress(0, 0, true).build()
        return ForegroundInfo(id.hashCode() and Int.MAX_VALUE, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
    }

    /** [diagnostic] is logged only; the app shows [message], which is always localized. */
    private fun failure(diagnostic: String,
        message: String = dev.terminal.runtime.RuntimeLanguage.localized(applicationContext).getString(dev.terminal.runtime.R.string.l10n_rt_image_install_failed),
        error: Throwable? = null): Result {
        android.util.Log.w("TERM", "AVF image work failed: $diagnostic", error)
        dev.terminal.runtime.lifecycle.ConnectionDiagnostics.record("image.failed", inputData.getString(KEY_STORAGE_ID),
            lastProgress.getString(AvfImageInstallMonitor.KEY_PHASE))
        val reportId = dev.terminal.runtime.diagnostics.InstallFailureReports.record(applicationContext,
            "AVF image installation failed", reportFields(diagnostic), error,
            diagnosticOwner = inputData.getString(KEY_STORAGE_ID) ?: "legacy")
        return Result.failure(failureData(lastProgress, message, reportId))
    }

    /** Everything this attempt knows about where it stopped; [diagnostic] is the untranslated cause. */
    private fun reportFields(diagnostic: String): List<Pair<String, Any?>> {
        val releaseId = inputData.getString(KEY_RELEASE_ID)
        val release = releaseId?.let { runCatching { BundledAvfImageCatalog.find(it) }.getOrNull() }
        val artifact = lastProgress.getInt(AvfImageInstallMonitor.KEY_ARTIFACT, 0)
        val bytes = lastProgress.getLong(AvfImageInstallMonitor.KEY_BYTES, -1)
        val total = lastProgress.getLong(AvfImageInstallMonitor.KEY_TOTAL, -1)
        return listOf(
            "Operation" to "AVF image ${inputData.getString(KEY_OPERATION) ?: "install"}",
            "Environment storage" to (inputData.getString(KEY_STORAGE_ID) ?: "legacy"),
            "Release" to releaseId,
            "Distribution" to release?.distribution?.id,
            "Manifest" to release?.manifestUri,
            "Image generation" to inputData.getLong(KEY_IMAGE_GENERATION, 0L),
            "Phase" to (lastProgress.getString(AvfImageInstallMonitor.KEY_PHASE) ?: "not started"),
            "Artifact" to ARTIFACTS.getOrNull(artifact - 1)?.let { "$artifact/${ARTIFACTS.size} $it" },
            "Downloaded" to if (bytes >= 0) "$bytes of ${if (total >= 0) total else "unknown"} bytes" else null,
            "Elapsed" to if (startedAt > 0) "${(android.os.SystemClock.elapsedRealtime() - startedAt) / 1000} s" else null,
            "Work" to "$id run ${runAttemptCount + 1}",
            "Network retries" to imageTarget?.let { runCatching { AvfImageDownloadStaging.retries(it, id) }.getOrNull() },
            "Foreground service" to if (foreground) "running" else "not running (refused by Android or not yet requested)",
            "Detail" to diagnostic,
        )
    }

    companion object {
        private const val KEY_RELEASE_ID = "release_id"
        private const val KEY_STORAGE_ID = "storage_id"
        private const val KEY_IMAGE_GENERATION = "image_generation"
        private const val KEY_OPERATION = "image_operation"
        internal const val KEY_STATUS = "status"
        internal const val STATUS_REFRESH_DEFERRED = "package_refresh_deferred"
        internal const val KEY_ERROR = "error"
        internal const val KEY_REPORT_ID = "report_id"
        private val ARTIFACTS = listOf(AvfImageLayout.KERNEL_IMAGE, AvfImageLayout.INITRD_IMAGE,
            AvfImageLayout.SYSTEM_IMAGE, AvfImageLayout.HOME_IMAGE, AvfImageLayout.CONFIG_IMAGE)
        // WorkManager Data is limited to 10 KiB, including progress and serialized string overhead.
        internal const val MAX_ERROR_CHARACTERS = 2048
        private const val MAX_RETRIES = 3
        private const val CHANNEL_ID = "avf-image-install"
        private const val UNIQUE_WORK_NAME = "debian-image-download"

        internal fun failureData(progress: Data, message: String, reportId: String? = null): Data {
            val detail = if (message.length <= MAX_ERROR_CHARACTERS) message
                else message.take(MAX_ERROR_CHARACTERS - 1) + "…"
            return Data.Builder().putAll(progress).putString(KEY_ERROR, detail)
                .apply { if (reportId != null) putString(KEY_REPORT_ID, reportId) }.build()
        }

        internal fun workName(storageId: String): String {
            dev.terminal.runtime.session.SessionStorage.validate(storageId)
            return if (storageId == "legacy") UNIQUE_WORK_NAME else "$UNIQUE_WORK_NAME-$storageId"
        }

        internal fun request(releaseId: String, storageId: String, generation: Long = 0L,
            operation: String = "install"): androidx.work.OneTimeWorkRequest {
            dev.terminal.runtime.session.SessionStorage.validate(storageId)
            return OneTimeWorkRequestBuilder<DebianImageDownloadWorker>()
                .addTag("${AvfImageInstallMonitor.OPERATION_TAG}$operation")
                .addTag("${AvfImageInstallMonitor.STORAGE_TAG}$storageId")
                .addTag("${AvfImageInstallMonitor.REQUESTED_TAG}${System.currentTimeMillis()}")
                .setInputData(Data.Builder().putString(KEY_RELEASE_ID, releaseId).putString(KEY_STORAGE_ID, storageId)
                    .putLong(KEY_IMAGE_GENERATION, generation).putString(KEY_OPERATION, operation).build())
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
        }
    }
}
