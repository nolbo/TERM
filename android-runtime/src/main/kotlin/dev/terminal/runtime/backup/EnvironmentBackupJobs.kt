package dev.terminal.runtime.backup

import dev.terminal.runtime.R
import dev.terminal.runtime.RuntimeUserArgumentException
import dev.terminal.runtime.RuntimeUserStateException
import dev.terminal.runtime.requireUser
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.system.Os
import dev.terminal.runtime.native.ApkNativeExecutableLoader
import dev.terminal.runtime.rootless.RootlessEngine
import dev.terminal.runtime.rootless.RootlessStorageFormat
import dev.terminal.runtime.rootless.Ue2LinkStore
import dev.terminal.runtime.session.*
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/** Owned by :vmhost. Activities only submit, observe persisted snapshots and explicitly cancel.
 * Passwords are memory-only and cleared on all paths. Process death requires a user retry.
 */
internal class EnvironmentBackupJobs(
    private val context: Context,
    private val registry: EnvironmentRegistry,
    private val defaults: () -> List<SessionProfile>,
    private val scope: CoroutineScope,
    private val tracked: suspend (suspend () -> Unit) -> Unit,
    private val withLease: suspend (Environment, BackupWorkspace, suspend (() -> Unit) -> Unit) -> Unit,
    /** Runs after every persisted record change (progress is already limited to 4 Hz); must not block. */
    private val changed: () -> Unit = {},
) {
    private val files = context.filesDir.canonicalFile
    private val journal = File(context.noBackupFilesDir, "environment-backups")
    private val monitor = Any()
    private val records = linkedMapOf<String, JSONObject>()
    private var initialized = false
    private var active: String? = null
    private var cancellation: AtomicBoolean? = null
    private var activeJob: Job? = null
    private var activeResource: java.io.Closeable? = null

    fun snapshots(): String = synchronized(monitor) {
        recover()
        JSONArray(records.values.toList().asReversed()).toString()
    }
    fun submit(id: String, encoded: String, password: CharArray): String = synchronized(monitor) {
        try {
            recover()
            require(UUID.fromString(id).toString() == id)
            records[id]?.let { return it.toString() } // Safe resubmission after an uncertain Binder reply.
            check(active == null) { "Another backup/restore operation is running" }
            require(encoded.toByteArray().size <= 16_384)
            val request = JSONObject(encoded)
            require(request.getString("operation") in setOf("EXPORT", "INSPECT", "RESTORE"))
            val uri = Uri.parse(request.getString("uri"))
            require(uri.scheme == "content") { "Choose a file using the Android document picker" }
            require(password.size <= 1024)
            request.optString("name").takeIf(String::isNotEmpty)?.let {
                require(it.isNotBlank() && it.length <= StorageRegistry.MAX_NAME_LENGTH && it.none(Char::isISOControl))
            }
            if (request.getString("operation") == "EXPORT") {
                EnvironmentId(request.getString("environmentId"))
                BackupKind.valueOf(request.getString("kind")); BackupWorkspace.valueOf(request.getString("workspace"))
            }
            val record = JSONObject().put("id", id).put("request", request).put("state", "RUNNING").put("phase", "QUEUED")
                .put("bytes", 0L).put("total", 0L).put("entries", 0).put("error", "").put("createdAt", System.currentTimeMillis())
            records[id] = record
            persist(record)
            active = id
            val cancelled = AtomicBoolean(false).also { cancellation = it }
            val secret = password.copyOf()
            val worker = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
                try {
                    tracked {
                        val job = currentCoroutineContext()
                        val check = { job.ensureActive(); if (cancelled.get()) throw BackupCancelledException() }
                        var lastUpdate = 0L
                        var lastPhase = ""
                        val update: (BackupProgress) -> Unit = { value ->
                            val now = System.nanoTime()
                            if (value.phase != lastPhase || now - lastUpdate >= 250_000_000) {
                                synchronized(monitor) {
                                    record.put("phase", value.phase).put("bytes", value.bytes).put("total", value.total).put("entries", value.entries)
                                    persist(record)
                                }
                                lastUpdate = now; lastPhase = value.phase
                            }
                        }
                        check()
                        val archive = TermBackupArchive(check, update)
                        when (request.getString("operation")) {
                            "EXPORT" -> export(uri, request, secret, archive, check, update)
                            "INSPECT" -> withResource(context.contentResolver.openInputStream(uri)) { input ->
                                val manifest = archive.inspect(input, secret)
                                manifest.checkCompatibility(architecture())
                                synchronized(monitor) { record.put("manifest", summary(manifest)) }
                            }
                            "RESTORE" -> {
                                val restored = withResource(context.contentResolver.openInputStream(uri)) { input ->
                                    EnvironmentRestore(files, registry, defaults(), check, update, archive = archive, ue2 = ue2RestoreSupport())
                                        .restore(id, input, secret, architecture(), request.optBoolean("profiles", false), request.optString("name"))
                                }
                                synchronized(monitor) { record.put("resultEnvironmentId", restored.id.value) }
                            }
                        }
                        synchronized(monitor) {
                            record.put("state", "SUCCEEDED").put("phase", "COMPLETE").put("bytes", record.optLong("total"))
                            persist(record)
                        }
                    }
                } catch (failure: Exception) {
                    val interrupted = cancelled.get() || failure is CancellationException || failure is BackupCancelledException
                    if (request.getString("operation") == "EXPORT") deletePartialDocument(uri)
                    synchronized(monitor) {
                        record.put("state", if (interrupted) "CANCELLED" else "FAILED").put("phase", if (interrupted) "CANCELLED" else "FAILED")
                            .put("error", (failure.message ?: failure.javaClass.simpleName).take(2048))
                            .put("errorCode", if (interrupted) "" else backupErrorCode(failure))
                        persist(record)
                    }
                } finally {
                    secret.fill('\u0000')
                    synchronized(monitor) { if (active == id) { active = null; cancellation = null; activeJob = null } }
                }
            }
            activeJob = worker
            worker.invokeOnCompletion { failure ->
                secret.fill('\u0000')
                synchronized(monitor) {
                    if (record.optString("state") == "RUNNING") {
                        record.put("state", if (failure is CancellationException || cancelled.get()) "CANCELLED" else "FAILED")
                            .put("phase", if (failure is CancellationException || cancelled.get()) "CANCELLED" else "FAILED")
                            .put("error", failure?.message.orEmpty().take(2048))
                        persist(record)
                        if (request.getString("operation") == "EXPORT") deletePartialDocument(uri)
                    }
                    if (active == id) { active = null; activeJob = null; cancellation = null }
                }
            }
            worker.start()
            record.toString()
        } finally { password.fill('\u0000') }
    }

    fun cancel(id: String): Boolean = synchronized(monitor) {
        if (id != active || records[id]?.optString("state") != "RUNNING" || records[id]?.optString("phase") == "ACTIVATING") false
        else {
            cancellation?.set(true)
            records[id]?.put("phase", "CANCELLING")?.let(::persist)
            val resource = activeResource
            scope.launch(Dispatchers.IO) { runCatching { resource?.close() } }
            activeJob?.cancel()
            true
        }
    }

    private suspend fun export(uri: Uri, request: JSONObject, password: CharArray, archive: TermBackupArchive,
        check: () -> Unit, update: (BackupProgress) -> Unit) {
        val environment = registry.transaction(defaults()) { requireEnvironment(EnvironmentId(request.getString("environmentId"))) }
        requireBackupSupported(environment)
        val kind = BackupKind.valueOf(request.getString("kind"))
        require(kind != BackupKind.FULL || environment.runtime == EnvironmentRuntime.ROOTLESS) { "Full backups require Userspace Linux" }
        val workspace = BackupWorkspace.valueOf(request.getString("workspace"))
        val legacyStorage = environment.storage.id == "legacy" || SessionStorage.isMigratedLegacy(files, environment.sessionRuntime, environment.storage.id)
        val legacy = environment.runtime == EnvironmentRuntime.ROOTLESS && legacyStorage
        val ue2 = environment.runtimeMetadata.engine == RootlessEngine.UE2
        requireUser(!ue2 || workspace == BackupWorkspace.NONE, UE2_WORKSPACE_REFUSED)
        require(workspace == BackupWorkspace.NONE || (workspace == BackupWorkspace.LEGACY_SHARED) == legacy) { "Workspace selection does not match this environment" }
        withLease(environment, workspace) { verifyWriters ->
            check(); verifyWriters()
            val root = SessionStorage.root(files, environment.sessionRuntime, environment.storage.id).toPath()
            // ue2: archive the guest view. Stubs (home included) resolve through the store when there is one.
            val view = if (ue2) Ue2GuestView(ue2BackupStore(root), Os.getuid().toLong() and Ue2GuestMeta.ID_MASK,
                Os.getgid().toLong() and Ue2GuestMeta.ID_MASK, Ue2Xattrs.ANDROID) else null
            val source = TermBackupArchive.Source(mapOf("home" to root.resolve("home"), "rootfs" to root.resolve("rootfs"),
                "workspace" to if (legacy) File(files, "workspace").toPath() else root.resolve("workspace")),
                buildSet { add("home"); if (kind == BackupKind.FULL) add("rootfs"); if (workspace != BackupWorkspace.NONE) add("workspace") },
                environment.runtime == EnvironmentRuntime.ROOTLESS, ue2 = view)
            val inventory = archive.inventory(source)
            val format = if (environment.runtime == EnvironmentRuntime.NATIVE) "native-data-1"
            else if (ue2) {
                // Archives without capabilities stay readable by apps that do not know them.
                if (inventory.ue2Capabilities > 0) BackupManifest.UE2_GUEST_VIEW_CAPABILITIES else BackupManifest.UE2_GUEST_VIEW
            } else {
                val restored = if (Files.notExists(root.resolve("rootfs"), NOFOLLOW_LINKS)) RootlessStorageFormat.restoredDataFormat(root) else null
                when (restored ?: RootlessStorageFormat.resolveForLaunch(root.resolve("rootfs"))) {
                    RootlessStorageFormat.LaunchFormat.NATIVE -> "native-hardlinks-1"
                    RootlessStorageFormat.LaunchFormat.EMULATED -> "emulated-hardlinks-1"
                    RootlessStorageFormat.LaunchFormat.LEGACY_EMULATED -> "legacy-emulated-hardlinks"
                    // Only a ue2 Environment has a link store; a PRoot record never points at one.
                    RootlessStorageFormat.LaunchFormat.UE2_LINK_STORE -> throw RuntimeUserArgumentException(R.string.l10n_rt_ue2_link_store_proot_backup)
                }
            }
            // Refused before the document is written: a Data restore has no rootfs to apply these in.
            requireUser(!ue2 || kind == BackupKind.FULL || inventory.ue2Commands == 0, UE2_DATA_NEEDS_FULL)
            // The host UI resolves dynamic built-in defaults (including the Native shell choice).
            // Saved overrides remain authoritative inside the shared manifest transaction.
            val builtIns = request.optJSONArray("defaultProfiles")?.let { encoded ->
                require(encoded.length() <= SessionRuntime.entries.size)
                List(encoded.length()) { SessionLaunchSpec.fromJson(encoded.getJSONObject(it).toString()).toProfile().also { profile ->
                    require(profile.builtIn && profile.environmentId == environment.id && profile.runtime == environment.sessionRuntime &&
                        profile.storageId == environment.storage.id) { "Invalid backup default profile" }
                } }
            }
            val profiles = if (request.optBoolean("profiles", true)) registry.transaction(builtIns ?: defaults()) {
                profiles().filter { it.environmentId == environment.id }
            } else emptyList()
            val version = context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty().ifBlank { "unknown" }
            val manifest = BackupManifest(kind, environment, architecture(), version, format, workspace, profiles, inventory.bytes, inventory.entries,
                sourceLegacyLayout = legacyStorage)
            update(BackupProgress("WRITING", total = manifest.bytes))
            withResource(context.contentResolver.openOutputStream(uri, "wt")) { output ->
                archive.write(output, password, manifest, source) { verifyWriters() }
                output.flush()
            }
        }
    }

    private fun recover() {
        if (initialized) return
        journal.mkdirs()
        EnvironmentRestore(files, registry, defaults()).recover()
        journal.listFiles()?.filter { it.extension == "json" && it.length() <= 2 * 1024 * 1024 }
            ?.sortedBy { it.name }?.forEach { file ->
                val record = JSONObject(file.readText())
                val id = record.getString("id")
                require(UUID.fromString(id).toString() == id)
                if (record.getString("state") == "RUNNING") {
                    val committed = registry.transaction(defaults()) { completedRestore(id) }
                    if (committed != null) record.put("state", "SUCCEEDED").put("phase", "COMPLETE").put("resultEnvironmentId", committed.id.value)
                    else {
                        record.put("state", "INTERRUPTED").put("phase", "INTERRUPTED").put("error", "The runtime process stopped. Retry with the selected file and password.")
                        if (record.getJSONObject("request").getString("operation") == "EXPORT")
                            deletePartialDocument(Uri.parse(record.getJSONObject("request").getString("uri")))
                    }
                    persist(record)
                }
                records[id] = record
            }
        val ordered = records.values.sortedBy { it.optLong("createdAt") }
        records.clear(); ordered.takeLast(20).forEach { records[it.getString("id")] = it }
        ordered.dropLast(20).forEach { File(journal, "${it.getString("id")}.json").delete() }
        initialized = true
    }
    private fun persist(record: JSONObject) {
        journal.mkdirs()
        val id = record.getString("id")
        val temporary = File(journal, "$id.tmp")
        FileOutputStream(temporary).use { output -> output.write(record.toString().toByteArray()); output.fd.sync() }
        Files.move(temporary.toPath(), File(journal, "$id.json").toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        changed()
    }
    private inline fun <T : java.io.Closeable, R> withResource(resource: T?, block: (T) -> R): R {
        requireNotNull(resource) { "Cannot open the selected document" }
        synchronized(monitor) { activeResource = resource }
        return try { resource.use(block) } finally { synchronized(monitor) { if (activeResource === resource) activeResource = null } }
    }
    private fun deletePartialDocument(uri: Uri) { runCatching { DocumentsContract.deleteDocument(context.contentResolver, uri) } }
    private fun architecture() = android.os.Build.SUPPORTED_ABIS.firstOrNull() ?: "unknown"
    /** Every build packages ue2; the engine is resolved when a restore command runs. */
    private fun ue2RestoreSupport(): Ue2RestoreSupport =
        Ue2RestoreSupport({
            RootlessEngine.Ue2(ApkNativeExecutableLoader(context).resolvePackagedExecutable(RootlessEngine.UE2_EXECUTABLE).getOrElse {
                throw RuntimeUserStateException(R.string.l10n_rt_ue2_engine_unavailable, cause = it)
            })
        }, Os.getuid().toLong() and Ue2GuestMeta.ID_MASK, Os.getgid().toLong() and Ue2GuestMeta.ID_MASK, Ue2Xattrs.ANDROID)
    private fun summary(manifest: BackupManifest): JSONObject = manifest.toJson().apply {
        remove("profiles"); put("profileCount", manifest.profiles.size)
    }
    private class BackupCancelledException : java.io.IOException("Backup operation cancelled")
}

/**
 * The link store a backup of the ue2 Environment at [root] resolves stubs through, decided by the
 * rootfs storage format as the engine's launch is (`--link-store` only for `ue2-link-store-1`), never
 * by whether the directory happens to exist. A link-store Environment without its store, or a store
 * left without a rootfs (home stubs could not be told from files), fails the backup.
 */
internal fun ue2BackupStore(root: java.nio.file.Path): java.nio.file.Path? {
    val rootfs = root.resolve("rootfs")
    val store = Ue2LinkStore.directory(root)
    if (RootlessStorageFormat.usesUe2LinkStore(rootfs)) {
        requireUser(Files.isDirectory(store, NOFOLLOW_LINKS), UE2_STORE_MISSING)
        return store
    }
    requireUser(Files.exists(rootfs, NOFOLLOW_LINKS) || Files.notExists(store, NOFOLLOW_LINKS), UE2_STORE_AMBIGUOUS)
    return null
}

/** ue2 Environments are archived as their guest sees them (manifest version 2); AVF is not archived. */
internal fun requireBackupSupported(environment: dev.terminal.runtime.session.Environment) {
    require(environment.runtime != EnvironmentRuntime.AVF) { "AVF backups are not supported" }
    require(RootlessEngine.isKnown(environment.runtimeMetadata.engine)) { "Unknown Rootless engine" }
}
