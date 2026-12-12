package dev.terminal.runtime.lifecycle

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.IBinder
import android.os.RemoteCallbackList
import android.util.Log
import dev.terminal.bridge.AndroidCapabilityBroker
import dev.terminal.bridge.BridgeHostServer
import dev.terminal.bridge.Capability
import dev.terminal.bridge.CapabilityGrant
import dev.terminal.bridge.SharedPreferencesCapabilityGrantStore
import dev.terminal.runtime.image.RuntimeSetupCoordinator
import dev.terminal.runtime.R
import dev.terminal.runtime.RuntimeUserText
import dev.terminal.runtime.checkUser
import dev.terminal.runtime.requireUser
import dev.terminal.runtime.runtimeFailureText
import dev.terminal.runtime.userError
import dev.terminal.runtime.api.RuntimeConfig
import dev.terminal.runtime.session.EnvironmentRuntime
import dev.terminal.runtime.api.RuntimeState
import dev.terminal.runtime.api.StopMode
import dev.terminal.runtime.api.connectSessionClient
import dev.terminal.runtime.api.RuntimeBackend
import dev.terminal.runtime.avf.AvfBackend
import dev.terminal.runtime.avf.AvfPlatformEvent
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CancellationException
import dev.terminal.runtime.native.NativeBackend
import dev.terminal.runtime.rootless.RootlessDebianBackend
import dev.terminal.runtime.rootless.RootlessDistribution
import dev.terminal.runtime.rootless.RootlessStatus
import dev.terminal.runtime.session.Environment
import dev.terminal.runtime.session.EnvironmentId
import dev.terminal.runtime.session.EnvironmentRegistry
import dev.terminal.runtime.session.SessionLaunchSpec
import dev.terminal.runtime.session.SessionRuntime
import kotlinx.coroutines.flow.first
import dev.terminal.runtime.session.UnifiedSessionRegistry
import dev.terminal.runtime.forwarding.LocalhostPortForwarder
import dev.terminal.runtime.power.RuntimeWakeController
import dev.terminal.runtime.power.WakePolicyStore
import dev.terminal.runtime.ipc.IRuntimeService
import dev.terminal.runtime.ipc.IRuntimeChangeListener
import dev.terminal.runtime.ipc.IRuntimeStateListener
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import dev.terminal.protocol.SessionController
import dev.terminal.protocol.SessionDescriptor
import dev.terminal.protocol.SessionEvent
import dev.terminal.protocol.GuestWorkEvent
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.ConcurrentHashMap

/** Owns the runtime in :vmhost; activities only bind, observe, and unbind. */
class VmRuntimeService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    @Volatile private var destroying = false
    private var foreground = false // Accessed only on the main dispatcher.
    private var notificationUpdateJob: Job? = null
    private var lastNotificationContent: Pair<Int, String>? = null
    private val taskNotifications: dev.terminal.runtime.notifications.SessionTaskNotifications by lazy {
        dev.terminal.runtime.notifications.SessionTaskNotifications(this) {
            // Do not acquire listenerLock while holding the notification observer lock.
            scope.launch { broadcast { it.onSessionTaskCompletionsChanged(taskNotifications.completionsJson()) } }
        }
    }
    private val listenerLock = Any()
    private val notificationFocusByListener = mutableMapOf<android.os.IBinder, String?>()
    private val listeners = object : RemoteCallbackList<IRuntimeStateListener>() {
        override fun onCallbackDied(callback: IRuntimeStateListener) {
            listenerDeliveries.remove(callback.asBinder())?.close()
            clearSessionNotificationFocus(callback)
        }
    }
    private val broadcastLock = Any()
    private val callbackWorkers = java.util.concurrent.ThreadPoolExecutor(4, 4, 30,
        java.util.concurrent.TimeUnit.SECONDS, java.util.concurrent.ArrayBlockingQueue<Runnable>(128),
        { task -> Thread(null, task, "terminal-callback", 256 * 1024).apply { isDaemon = true } })
        .apply { allowCoreThreadTimeOut(true) }
    private val listenerDeliveries = ConcurrentHashMap<IBinder, BoundedCallbackQueue>()
    /** Invalidation-only observers: the registered topic mask is the callback cookie. */
    private val changeListeners = object : RemoteCallbackList<IRuntimeChangeListener>() {
        override fun onCallbackDied(callback: IRuntimeChangeListener) {
            changeDeliveries.remove(callback.asBinder())?.close()
        }
    }
    private val changeDeliveries = ConcurrentHashMap<IBinder, BoundedCallbackQueue>()
    private val stateChanges = RuntimeStateChanges(
        schedule = { delayMs, flush -> scope.launch { kotlinx.coroutines.delay(delayMs); flush() } },
        now = android.os.SystemClock::elapsedRealtime, publish = ::publishStateChanges)
    private fun stateChanged(topics: Int) { if (!destroying) stateChanges.signal(topics) }
    private val backendStateWatchers = ConcurrentHashMap<EnvironmentId, Pair<RuntimeBackend, Job>>()
    private lateinit var rootlessBackends: Map<SessionRuntime, RootlessDebianBackend>
    private val environmentBackends = java.util.concurrent.ConcurrentHashMap<EnvironmentId, dev.terminal.runtime.api.RuntimeBackend>()
    private val startedEnvironmentBackends = java.util.concurrent.ConcurrentHashMap.newKeySet<EnvironmentId>()
    // Explicit environment starts outlive UI bindings, including with no terminal sessions.
    private val explicitlyStartedEnvironments = java.util.concurrent.ConcurrentHashMap.newKeySet<EnvironmentId>()
    private val imageInitializationJobs = ConcurrentHashMap<String, Job>()
    private val sessionClientMutex = Mutex()
    // Not a change source by itself: reads (size measurement, status checks) take these locks too.
    // Busy transitions are reported by tracked operations, progress and backend state instead.
    private val preparationLocks = StoragePreparationLocks()
    private val terminalSinks = java.util.concurrent.ConcurrentHashMap<Pair<String, android.os.IBinder>, dev.terminal.runtime.session.QueuedTerminalSink>()
    private val terminalDeaths = java.util.concurrent.ConcurrentHashMap<Pair<String, android.os.IBinder>, android.os.IBinder.DeathRecipient>()
    private val terminalOperations = TerminalOperationQueue(CoroutineScope(scope.coroutineContext + Dispatchers.IO),
        onFailure = { notifyOperationError(getString(R.string.l10n_rt_op_terminal_update), it.userMessage()) })
    private fun terminalOperation(sessionId: String, operation: suspend () -> Unit) {
        check(terminalOperations.offer(sessionId, operation)) { "Terminal state queue is full or closed" }
    }
    private val latestResizeRequests = LatestSessionResizeRequests()
    @Volatile private var sessionClient: SessionController? = null
    private val sessionRegistryReady = kotlinx.coroutines.CompletableDeferred<Unit>()
    private fun awaitSessionRegistry() = kotlinx.coroutines.runBlocking {
        kotlinx.coroutines.withTimeout(5_000) { sessionRegistryReady.await() }
    }
    private var sessionExitReconciler: SessionExitReconciler? = null
    // Native PTY writes may block: input must not occupy the runtime's CPU dispatcher.
    private val orderedSessionInput = OrderedSessionInput(CoroutineScope(scope.coroutineContext + Dispatchers.IO),
        onFailure = { id, failure ->
            recordAvfSession("session.input.failed", id, error = failure, limited = true)
            notifyOperationError(getString(R.string.l10n_rt_op_input), failure.userMessage())
        })
    private var wakeExpiryJob: Job? = null
    private val reconnectJobs = ConcurrentHashMap<EnvironmentId, Pair<ReconnectBackoff, Job>>()
    private class AvfStopCheck(val environment: Environment)
    private val pendingAvfStopChecks = ConcurrentHashMap<EnvironmentId, AvfStopCheck>()
    private lateinit var wakeController: RuntimeWakeController
    private lateinit var wakePolicies: WakePolicyStore
    private lateinit var capabilityGrants: SharedPreferencesCapabilityGrantStore
    private lateinit var usbBroker: dev.terminal.runtime.usb.UsbBroker
    private val guestWorkEnvironments = ConcurrentHashMap.newKeySet<EnvironmentId>()
    private val bridgeObservers = ConcurrentHashMap<EnvironmentId, AvfBridgeObserver>()
    /** VM identity of each started AVF Environment, for ending its VM-run capability grants. */
    private val startedVmInstances = ConcurrentHashMap<EnvironmentId, String>()
    private val avfSessionNamespaces by lazy {
        val preferences = getSharedPreferences("avf-session-namespaces", MODE_PRIVATE)
        AvfSessionNamespaces({ preferences.getString(it, null) }, { key, value ->
            check(preferences.edit().putString(key, value).commit()) { "Cannot persist AVF session identity" }
        })
    }
    private val avfOwnerObservers = ConcurrentHashMap<EnvironmentId, Pair<AvfBackend, Job>>()
    private data class AvfConnectionIssue(val message: String, val requiresNewBoot: Boolean)
    private val avfConnectionIssues = ConcurrentHashMap<EnvironmentId, AvfConnectionIssue>()
    private val localServices by lazy {
        val preferences = getSharedPreferences("local-services", MODE_PRIVATE)
        dev.terminal.runtime.forwarding.LocalServiceManager(
            read = { preferences.getString("state", null) },
            write = { check(preferences.edit().putString("state", it).commit()) { "STORAGE_FAILED" } })
    }
    private val localServiceListeners = RemoteCallbackList<dev.terminal.runtime.ipc.ILocalServicesListener>()
    private val localServiceBroadcastLock = Any()
    private val portObservers = ConcurrentHashMap<EnvironmentId, Pair<RuntimeBackend, dev.terminal.runtime.forwarding.AvfPortObserver>>()
    private val portConnectionBudget = java.util.concurrent.Semaphore(64)
    private val portListenerBudget = java.util.concurrent.Semaphore(128)
    @Volatile private var publishedSessions = PublishedSessions(0L, "[]", 0)
    @Volatile private var liveAvfEnvironments: Set<EnvironmentId> = emptySet()
    private val sessionSnapshots = SessionSnapshotPipeline(::publishSessionSnapshot,
        launchTitle = { id -> (sessionClient as? UnifiedSessionRegistry)?.launchOf(id)?.tabTitle },
        projection = { (it as? UnifiedSessionRegistry)?.cachedSessions() })
    private val pendingAvfLaunches = PendingAvfSessionLaunches()
    private val hostBackgroundOperationCount = AtomicInteger(0)

    @Volatile private var focusedSession: String? = null
    private val kitty by lazy {
        KittyRemoteCoordinator(registry = { sessionClient as? UnifiedSessionRegistry }, snapshots = sessionSnapshots,
            nextWindowId = { dev.terminal.runtime.session.KittyWindowIds(
                getSharedPreferences("kitty-window-identities", MODE_PRIVATE)).allocate().toInt() },
            remoteEnabled = { getSharedPreferences(RUNTIME_SETTINGS, MODE_PRIVATE).getBoolean(KEY_KITTY_REMOTE, false) },
            focused = { focusedSession },
            requestFocus = { id -> focusedSession = id; broadcast { it.onSessionFocusRequested(id) } },
            childEnvironment = { id, env, args ->
                val preferences = getSharedPreferences(RUNTIME_SETTINGS, MODE_PRIVATE)
                env.toMutableMap().apply {
                    put("TERM", preferences.getString(KEY_NATIVE_TERM, "xterm-256color").orEmpty())
                    put("DROID_LOGIN_SHELL", preferences.getBoolean(KEY_NATIVE_LOGIN, true).toString())
                    put("KITTY_WINDOW_ID", id.toString())
                    if (args.isNotEmpty()) put("DROID_SESSION_ARGV", dev.terminal.runtime.session.SessionCommand.encode(args))
                }
            })
    }

    private val storageRegistry by lazy {
        dev.terminal.runtime.session.StorageRegistry(filesDir, onCommit = { stateChanged(ENVIRONMENT_TOPICS) }) {
            getSharedPreferences("session-profiles", MODE_PRIVATE).all.mapValues { it.value as String }
        }
    }
    private val environmentRegistry by lazy { EnvironmentRegistry(storageRegistry) }
    private val workspaces by lazy {
        val preferences = getSharedPreferences("workspaces", MODE_PRIVATE)
        dev.terminal.runtime.workspace.WorkspaceRegistry(
            read = { preferences.getString("state", null) },
            write = { check(preferences.edit().putString("state", it).commit()) { "Workspace save failed" } })
    }
    private val workspaceLaunches = ConcurrentHashMap<String, String>()
    /** Serializes Shared Directory edits. A coroutine lock: no thread monitor is held while awaiting preparation locks. */
    private val sharedFolderManagement = Mutex()
    private val avfSharedDirectoryVerifier by lazy {
        ((applicationContext as? RuntimeBackendProvider)?.createAvfBackend(applicationContext)
            as? dev.terminal.runtime.avf.AvfBackend) ?: error("Cannot verify AVF shared directory users")
    }
    private val sharedStorageAppOps by lazy { checkNotNull(getSystemService(android.app.AppOpsManager::class.java)) }
    private val sharedStorageOp by lazy {
        checkNotNull(android.app.AppOpsManager.permissionToOp(android.Manifest.permission.MANAGE_EXTERNAL_STORAGE))
    }
    private val sharedStorageWatcher = android.app.AppOpsManager.OnOpChangedListener { op, _ ->
        if (op == sharedStorageOp && !destroying) checkAvfStoragePermission()
    }

    private fun checkAvfStoragePermission() {
        scope.launch(Dispatchers.IO) {
            runCatching {
                if (android.os.Environment.isExternalStorageManager()) return@runCatching
                val owners = dev.terminal.runtime.storage.AvfSharedDirectoryLeases(filesDir).androidStorageOwners()
                if (owners.isEmpty()) return@runCatching
                avfSharedDirectoryVerifier.revokeSharedStorage().getOrThrow()
                // Stop first; do not wait behind a boot's sessiond handshake to revoke access.
                preparationLocks.withAll {
                    val stopped = owners.filter { avfSharedDirectoryVerifier.verifyStoppedInstance(it).isSuccess }.toSet()
                    environmentRegistry.transaction(storageDefaults()) { all() }.forEach { environment ->
                        if (environment.runtimeMetadata.vmInstanceId in stopped) {
                            (environmentBackends[environment.id] as? dev.terminal.runtime.avf.AvfBackend)
                                ?.confirmSharedStorageRevocation(stopped)
                            clearEnvironmentStart(environment.id)
                        }
                    }
                }
                updateWakeState()
                updateServiceLifetime()
            }.onFailure { notifyOperationError(getString(R.string.l10n_rt_op_avf_storage_revoke), it.userMessage()) }
        }
    }
    private val sharedFolders by lazy {
        val preferences = getSharedPreferences("shared-folders", MODE_PRIVATE)
        dev.terminal.runtime.storage.SharedFolderRegistry(filesDir.canonicalFile, { preferences.getString("folders", null) },
            { check(preferences.edit().putString("folders", it).commit()) { "Shared Directory save failed" } },
            { dev.terminal.runtime.storage.AndroidSharedFolderStorage.root(applicationContext) },
            android.os.Environment::isExternalStorageManager)
    }
    private fun legacyWorkspaceSources() = dev.terminal.runtime.storage.LegacyWorkspaces.sources(filesDir,
        environmentRegistry.transaction(storageDefaults()) { all() })
    /** Preparation locks and sharedFolderManagement must both be held by the caller. */
    private suspend fun verifySharedFolderIdle(id: String, directory: java.io.File?) {
        val registry = ensureSessionRegistry() ?: userError(R.string.l10n_rt_sessions_unverified)
        checkUser(registry.verifiedWorkspaceSessions(workspaces.snapshot().memberships.keys)?.isEmpty() == true,
            R.string.l10n_rt_shared_switch_close_sessions)
        dev.terminal.runtime.storage.AvfSharedDirectoryLeases(filesDir).owners(id).forEach {
            avfSharedDirectoryVerifier.verifyStoppedInstance(it).getOrThrow()
        }
        if (directory != null) dev.terminal.runtime.backup.EnvironmentWriterProbe(android.os.Process.myUid(), android.os.Process.myPid())
            .verify(listOf(directory.toPath(), java.io.File(sharedFolders.root, id).toPath(),
                java.io.File(dev.terminal.runtime.storage.AndroidSharedFolderStorage.root(applicationContext),
                "shared-folders/$id").toPath()))
    }
    private val sharedFolderJobs by lazy {
        dev.terminal.runtime.storage.SharedFolderJobs(applicationContext, scope, sharedFolders, ::legacyWorkspaceSources,
            withLegacyLease = ::withLegacyWorkspaceLease,
            tracked = { work -> trackedEnvironmentOperation { work() } })
    }
    /** Long copies reserve only owners of the selected old folder, never logical Workspaces. */
    private suspend fun withLegacyWorkspaceLease(source: dev.terminal.runtime.storage.LegacyWorkspaces.Source, work: suspend () -> Unit) {
        val client = ensureSessionRegistry() ?: error("Cannot verify sessions")
        var selected = emptyList<Environment>()
        preparationLocks.withStorages(resolve = {
            selected = dev.terminal.runtime.storage.LegacyWorkspaces.users(filesDir.canonicalFile, source,
                environmentRegistry.transaction(storageDefaults()) { all() })
            // Include the fixed old storage even after its Environment has been tombstoned.
            selected.map { it.sessionRuntime to it.storage.id } +
                if (source.id.startsWith("retained:") && source.directory.name == "workspace") {
                    val key = source.id.substringAfter(':')
                    SessionRuntime.entries.firstOrNull { key.startsWith(it.wireName + "-") }?.let {
                        listOf(it to key.removePrefix(it.wireName + "-"))
                    }.orEmpty()
                } else emptyList()
        }) {
            dev.terminal.runtime.storage.LegacyWorkspaces.verifyNoPendingMigration(filesDir.canonicalFile, source)
            selected.forEach { environment ->
                check(client.verifiedSessions(environment).getOrThrow().none { it.state != dev.terminal.protocol.SessionStatus.EXITED }) {
                    "Close this environment's sessions before copying old /workspace data: ${environment.name}"
                }
                val owner = environmentBackends[environment.id] ?: rootlessBackends[environment.sessionRuntime]
                    ?.takeIf { environment.storage.id == legacyStorageId(environment.sessionRuntime) }
                check(owner == null || owner.observeState().first() is RuntimeState.Stopped) { "Stop this environment before copying old /workspace data: ${environment.name}" }
                check((owner as? RootlessDebianBackend)?.isInstallationActive() != true) { "Environment installation is running" }
                if (environment.runtime == dev.terminal.runtime.session.EnvironmentRuntime.AVF)
                    check(!RuntimeSetupCoordinator(applicationContext).isInstallationActive(environment.storage.id)) { "Environment installation is running" }
            }
            dev.terminal.runtime.backup.EnvironmentWriterProbe(android.os.Process.myUid(), android.os.Process.myPid()).verify(listOf(source.directory.toPath()))
            work()
        }
    }

    private suspend fun collectTemporaryWorkspaces() {
        val registry = sessionClient as? UnifiedSessionRegistry ?: return
        workspaces.reconcile(registry.verifiedWorkspaceSessions(workspaces.snapshot().memberships.keys), workspaceLaunches.values.toSet())
    }
    private val backupJobs by lazy {
        dev.terminal.runtime.backup.EnvironmentBackupJobs(applicationContext, environmentRegistry, ::storageDefaults, scope,
            tracked = { work -> trackedEnvironmentOperation { work() } }, withLease = ::withEnvironmentBackupLease,
            changed = { stateChanged(IRuntimeChangeListener.TOPIC_BACKUP_JOBS) })
    }
    private fun environmentForStorage(runtime: SessionRuntime, storageId: String): Environment =
        environmentRegistry.transaction(storageDefaults()) { forStorage(dev.terminal.runtime.session.StorageRegistry.Key(runtime, storageId)) }

    private fun storageDefaults(): List<dev.terminal.runtime.session.SessionProfile> = SessionRuntime.entries
        .filter { it != SessionRuntime.AVF || (checkSelfPermission("android.permission.MANAGE_VIRTUAL_MACHINE") == android.content.pm.PackageManager.PERMISSION_GRANTED &&
            checkSelfPermission("android.permission.USE_CUSTOM_VIRTUAL_MACHINE") == android.content.pm.PackageManager.PERMISSION_GRANTED) }
        .map { dev.terminal.runtime.session.SessionProfile(dev.terminal.runtime.session.SessionProfile.builtInId(it),
            when (it) { SessionRuntime.ROOTLESS -> "Debian"; SessionRuntime.ROOTLESS_UBUNTU -> "Ubuntu";
                SessionRuntime.ROOTLESS_ARCH -> "Arch"; SessionRuntime.NATIVE -> "Native"; SessionRuntime.AVF -> "AVF" }, it, "/bin/sh") }

    private val binder = object : IRuntimeService.Stub() {
        // One gate for every interface method; same-process calls never reach onTransact.
        override fun onTransact(code: Int, data: android.os.Parcel, reply: android.os.Parcel?, flags: Int): Boolean {
            if (code in IBinder.FIRST_CALL_TRANSACTION..IBinder.LAST_CALL_TRANSACTION) enforceHostToolUi()
            return super.onTransact(code, data, reply, flags)
        }

        override fun getSharedFoldersJson(): String {
            val environments = environmentRegistry.transaction(storageDefaults()) { all() }
            return JSONObject().put("folders", JSONArray(sharedFolders.all().map { folder -> folder.json().put("hostPath", sharedFolders.path(folder).path) }))
                .put("environments", JSONArray(environments.filter { it.runtime != EnvironmentRuntime.AVF }.map { it.toJson() }))
                .put("legacySources", JSONArray(legacyWorkspaceSources().map { it.json() }))
                .put("operations", JSONArray(sharedFolderJobs.snapshots())).toString()
        }
        override fun saveSharedFolder(folderJson: String): String {
            return runCatching { kotlinx.coroutines.runBlocking(Dispatchers.IO) { sharedFolderManagement.withLock {
                requireUser(folderJson.toByteArray().size <= 16 * 1024, R.string.l10n_rt_shared_settings_too_large)
                val requested = dev.terminal.runtime.storage.SharedFolder.parse(JSONObject(folderJson))
                val environments = environmentRegistry.transaction(storageDefaults()) { all() }
                requireUser(requested.environments.all { id -> environments.any { it.id == id } }, R.string.l10n_rt_environment_removed)
                requireUser(requested.environments.none { id -> environments.any { it.id == id && it.runtime == EnvironmentRuntime.AVF } },
                    R.string.l10n_rt_shared_avf_unsupported)
                // Backing storage is host-owned metadata; an edit cannot move it back or invent a path.
                val existing = sharedFolders.all().firstOrNull { it.id == requested.id }
                val folder = requested.copy(androidStorage = existing?.androidStorage == true)
                if (folder.androidStorage) {
                    checkUser(android.os.Environment.isExternalStorageManager(), R.string.l10n_rt_shared_restore_permission_required)
                    checkUser(!sharedFolderJobs.hasActive(), R.string.l10n_rt_shared_switch_finish_jobs)
                    preparationLocks.withAll {
                        verifySharedFolderIdle(folder.id, existing?.let { sharedFolders.directory(it) })
                        sharedFolders.restorePrivateStorage(folder)
                    }
                } else {
                    sharedFolderJobs.revokeFolder(folder.id)
                    sharedFolders.save(folder)
                }
            } }; "" }.exceptionOrNull()?.userMessage().orEmpty()
        }
        override fun deleteSharedFolder(folderId: String): String {
            return runCatching { kotlinx.coroutines.runBlocking(Dispatchers.IO) { sharedFolderManagement.withLock {
                checkUser(!sharedFolderJobs.hasActive(), R.string.l10n_rt_shared_delete_finish_jobs)
                preparationLocks.withAll {
                    val registry = ensureSessionRegistry() ?: userError(R.string.l10n_rt_sessions_unverified)
                    checkUser(registry.verifiedWorkspaceSessions(workspaces.snapshot().memberships.keys)?.isEmpty() == true,
                        R.string.l10n_rt_shared_delete_close_sessions)
                    val leases = dev.terminal.runtime.storage.AvfSharedDirectoryLeases(filesDir)
                    val owners = leases.owners(folderId)
                    if (owners.isNotEmpty()) {
                        val avf = environmentBackends.values.filterIsInstance<dev.terminal.runtime.avf.AvfBackend>().firstOrNull()
                            ?: avfSharedDirectoryVerifier
                        owners.forEach { avf.verifyStoppedInstance(it).getOrThrow() }
                    }
                    // Cover active public data, its retained original, and an interrupted conversion.
                    sharedFolders.requireFolder(folderId)
                    dev.terminal.runtime.backup.EnvironmentWriterProbe(android.os.Process.myUid(), android.os.Process.myPid())
                        .verify(listOf(java.io.File(sharedFolders.root, folderId).toPath(),
                            java.io.File(sharedFolders.root, ".private-$folderId").toPath(),
                            java.io.File(sharedFolders.root, ".original-$folderId").toPath(),
                            java.io.File(dev.terminal.runtime.storage.AndroidSharedFolderStorage.root(applicationContext),
                                "shared-folders/$folderId").toPath()))
                    sharedFolders.delete(folderId)
                } }
            }; "" }.exceptionOrNull()?.userMessage().orEmpty()
        }
        override fun startSharedFolderOperation(requestId: String, requestJson: String): String {
            return kotlinx.coroutines.runBlocking { sharedFolderManagement.withLock { sharedFolderJobs.submit(requestId, requestJson) } }
        }
        override fun getWorkspacesJson(): String {
            val snapshot = workspaces.snapshot()
            // All accepted creation requests occupy their Workspace, including Native/Rootless
            // preparation before a real session ID exists. This projection is never persisted.
            return snapshot.copy(memberships = snapshot.memberships + workspaceLaunches.entries.associate {
                (if (pendingAvfLaunches.containsRequest(it.key)) "avf-launch:${it.key}" else "workspace-launch:${it.key}") to it.value
            }
                .filterValues { id -> snapshot.workspaces.any { it.id == id } }).json().toString()
        }
        override fun saveWorkspace(workspaceJson: String): String {
            return runCatching {
                requireUser(workspaceJson.toByteArray().size <= 64 * 1024, R.string.l10n_rt_workspace_too_large)
                val workspace = dev.terminal.runtime.workspace.Workspace.parse(JSONObject(workspaceJson))
                val profiles = environmentRegistry.transaction(storageDefaults()) { profiles() }.mapTo(mutableSetOf()) { it.id }
                requireUser(workspace.launches.all { it.profileId in profiles }, R.string.l10n_rt_workspace_profile_removed)
                workspaces.save(workspace)
                ""
            }.exceptionOrNull()?.userMessage().orEmpty()
        }
        override fun deleteWorkspace(workspaceId: String): String {
            return runCatching { workspaces.delete(workspaceId); "" }.exceptionOrNull()?.userMessage().orEmpty()
        }
        override fun reorderWorkspaces(workspaceIdsJson: String): String {
            return runCatching {
                require(workspaceIdsJson.toByteArray().size <= 16 * 1024) { "Workspace order is too large" }
                val ids = JSONArray(workspaceIdsJson)
                requireUser(ids.length() <= 128, R.string.l10n_rt_workspace_limit)
                workspaces.reorder(List(ids.length()) { ids.getString(it) })
                ""
            }.exceptionOrNull()?.userMessage().orEmpty()
        }
        override fun deleteEmptyTemporaryWorkspace(workspaceId: String): String {
            return runCatching {
                kotlinx.coroutines.runBlocking(Dispatchers.IO) {
                    val registry = sessionClient as? UnifiedSessionRegistry ?: userError(R.string.l10n_rt_sessions_unverified)
                    val liveIds = registry.verifiedWorkspaceSessions(workspaces.snapshot().memberships.keys)
                    workspaces.deleteEmptyTemporary(workspaceId, liveIds, workspaceLaunches.values.toSet())
                }
                ""
            }.exceptionOrNull()?.userMessage().orEmpty()
        }
        override fun selectWorkspace(filter: String): String {
            return runCatching {
                workspaces.select(filter)
                scope.launch { collectTemporaryWorkspaces(); sessionSnapshots.republish() }
                ""
            }.exceptionOrNull()?.userMessage().orEmpty()
        }
        override fun moveSessionToWorkspace(sessionId: String, workspaceId: String?): String {
            return runCatching {
                val registry = sessionClient as? UnifiedSessionRegistry ?: userError(R.string.l10n_rt_session_service_unavailable)
                checkUser(registry.launchOf(sessionId) != null || registry.storageOf(sessionId) != null, R.string.l10n_rt_session_not_found)
                workspaces.move(sessionId, workspaceId)
                scope.launch { collectTemporaryWorkspaces(); sessionSnapshots.republish() }
                ""
            }.exceptionOrNull()?.userMessage().orEmpty()
        }
        override fun createSessionInWorkspace(launchSpecJson: String, requestId: String, workspaceId: String?, installationConsent: Boolean, rows: Int, cols: Int) {
            require(java.util.UUID.fromString(requestId).toString() == requestId)
            require(workspaceId == null || workspaces.snapshot().workspaces.any { it.id == workspaceId }) { "Workspace not found" }
            createResolvedSession(launchSpecJson, rows, cols, requestId, installationConsent, workspaceId)
        }
        override fun startEnvironmentBackup(requestId: String, requestJson: String, password: CharArray): String {
            return backupJobs.submit(requestId, requestJson, password)
        }
        override fun getEnvironmentBackupsJson(): String {
            return backupJobs.snapshots()
        }
        override fun cancelEnvironmentBackup(operationId: String): Boolean {
            return backupJobs.cancel(operationId)
        }
        override fun getEnvironmentsJson(): String {
            return kotlinx.coroutines.runBlocking(Dispatchers.IO) { environmentsJson() }
        }
        override fun getEnvironmentSoftwareJson(environmentId: String): String {
            return kotlinx.coroutines.runBlocking(Dispatchers.IO) {
                val environment = environmentRegistry.transaction(storageDefaults()) { requireEnvironment(EnvironmentId(environmentId)) }
                val sessions = (sessionClient as? UnifiedSessionRegistry)?.verifiedSessions(environment)
                val idle = sessions?.getOrNull()?.none { it.state != dev.terminal.protocol.SessionStatus.EXITED } ?: (sessions == null)
                val busy = preparationLocks.isLocked(environment.sessionRuntime, environment.storage.id)
                when (environment.runtime) {
                    dev.terminal.runtime.session.EnvironmentRuntime.ROOTLESS -> {
                        val owner = rootlessEnvironmentBackend(environment)
                        val ownerIdle = runCatching { verifyRootlessOwnerIdle(owner) }.isSuccess
                        rootlessStatusJson(owner, RootlessDistribution.entries.first { it.runtime == environment.sessionRuntime }).apply {
                            put("canInstall", idle && ownerIdle && !busy && getBoolean("installable"))
                            put("canRemove", idle && ownerIdle && !busy && getBoolean("hasData"))
                            put("busy", busy || owner.isInstallationActive())
                        }
                    }
                    dev.terminal.runtime.session.EnvironmentRuntime.AVF -> {
                        val installing = RuntimeSetupCoordinator(applicationContext).isInstallationActive(environment.storage.id)
                        val root = dev.terminal.runtime.session.SessionStorage.root(filesDir, environment.sessionRuntime, environment.storage.id).toPath()
                        val state = environmentRuntimeState(environment, sessionClient as? UnifiedSessionRegistry)
                        val hasData = java.nio.file.Files.exists(root, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                        JSONObject().put("installed", dev.terminal.image.AvfImageVerifier.hasInstalledImage(root,
                            requireNotNull(environment.distribution).avfDistribution))
                            .put("hasData", hasData).put("busy", busy || installing)
                            .put("canRemove", idle && !busy && !installing && hasData && environment.storage.id != "legacy" &&
                                (state != null || environmentBackends[environment.id] == null && hasAvfPrivileges()))
                    }
                    else -> JSONObject()
                }.put("environmentId", environment.id.value).toString()
            }
        }
        override fun cancelRootlessInstallation(runtimeType: String, storageId: String): Boolean {
            val selected = requireNotNull(SessionRuntime.fromWireName(runtimeType)) { "Unknown runtime" }
            check(selected in rootlessBackends) { "Only Userspace Linux installations can be cancelled here" }
            dev.terminal.runtime.session.SessionStorage.validate(storageId)
            // Cancellation must not acquire the preparation lock held by the installer.
            val environment = environmentRegistry.transaction(storageDefaults()) {
                all().firstOrNull { it.sessionRuntime == selected && it.storage.id == storageId }
            }
            val owner = environment?.let { environmentBackends[it.id] as? RootlessDebianBackend }
                ?: rootlessBackends[selected]?.takeIf { storageId == "legacy" || storageId == legacyStorageId(selected) }
            return owner?.cancelInstallation() == true
        }
        override fun initializeAvfImage(storageId: String, requestId: String,
            callback: dev.terminal.runtime.ipc.IAvfImageInitializationCallback) {
            dev.terminal.runtime.session.SessionStorage.validate(storageId)
            java.util.UUID.fromString(requestId)
            val job = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
                var error = ""
                try {
                    trackedEnvironmentOperation {
                        kotlinx.coroutines.withTimeout(420_000) {
                            initializeAvfEnvironment(storageId) { phase ->
                                runCatching { callback.onProgress(phase.name) }.getOrThrow()
                            }
                        }
                    }
                } catch (failure: Exception) {
                    error = if (failure is kotlinx.coroutines.CancellationException) getString(R.string.l10n_rt_package_init_cancelled)
                        else failure.userMessage()
                    if (failure !is kotlinx.coroutines.CancellationException) sendFailureDetail(callback, failure)
                } finally {
                    imageInitializationJobs.remove(requestId)
                    runCatching { callback.onComplete(error) }
                }
            }
            check(imageInitializationJobs.putIfAbsent(requestId, job) == null) { "Duplicate initialization request" }
            job.start()
        }
        /** The installer's failure report needs the service-side cause; the localized error alone hides it. */
        private fun sendFailureDetail(callback: dev.terminal.runtime.ipc.IAvfImageInitializationCallback, failure: Exception) {
            runCatching { callback.onFailureDetail(failure.stackTraceToString().take(32_000)) }
        }
        override fun cancelAvfImageInitialization(requestId: String) {
            imageInitializationJobs[requestId]?.cancel()
        }
        override fun updateAvfImage(storageId: String, requestId: String, generation: Long, operation: String,
            callback: dev.terminal.runtime.ipc.IAvfImageInitializationCallback) {
            dev.terminal.runtime.session.SessionStorage.validate(storageId)
            val workId = java.util.UUID.fromString(requestId)
            require(workId.toString() == requestId && operation in setOf("components", "rebase"))
            val job = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
                var error = ""
                try {
                    trackedEnvironmentOperation {
                        preparationLocks.withStorage(SessionRuntime.AVF, storageId) {
                            val environment = environmentForStorage(SessionRuntime.AVF, storageId)
                            val client = ensureSessionRegistry() ?: userError(R.string.l10n_rt_session_service_unavailable)
                            client.deleteStorageIfIdle(SessionRuntime.AVF, storageId) { release ->
                                val owner = newAvfMaintenanceBackend()
                                val instance = requireNotNull(environment.runtimeMetadata.vmInstanceId)
                                owner.verifyStoppedInstance(instance).getOrThrow()
                                storageRegistry.transaction { validateImageGeneration(environment.storageKey, generation) }
                                release(); clearEnvironmentStart(environment.id)
                                environmentBackends.remove(environment.id)
                                val root = dev.terminal.runtime.session.SessionStorage.root(filesDir, SessionRuntime.AVF, storageId).toPath()
                                dev.terminal.runtime.image.AvfEnvironmentUpdater(owner).update(root, instance,
                                    requireNotNull(environment.distribution).avfDistribution,
                                    dev.terminal.runtime.image.AvfImageDownloadStaging.path(root, workId), operation,
                                    progress = { callback.onProgress(it.name) }, activate = { promote ->
                                        storageRegistry.transaction {
                                            validateImageGeneration(environment.storageKey, generation)
                                            promote()
                                        }
                                    })
                            }
                        }
                    }
                } catch (failure: Exception) {
                    error = if (failure is kotlinx.coroutines.CancellationException) getString(R.string.l10n_rt_image_update_cancelled)
                        else failure.userMessage()
                    if (failure !is kotlinx.coroutines.CancellationException) sendFailureDetail(callback, failure)
                } finally {
                    imageInitializationJobs.remove(requestId)
                    runCatching { callback.onComplete(error) }
                }
            }
            check(imageInitializationJobs.putIfAbsent(requestId, job) == null) { "Duplicate update request" }
            job.start()
        }
        override fun measureEnvironmentUsageJson(environmentId: String): String {
            val environment = environmentRegistry.transaction(storageDefaults()) { requireEnvironment(EnvironmentId(environmentId)) }
            return measureStorageUsageJson(environment.sessionRuntime.wireName, environment.storage.id)
        }
        override fun renameEnvironment(environmentId: String, name: String): String {
            return runCatching {
                environmentRegistry.transaction(storageDefaults()) { rename(EnvironmentId(environmentId), name) }
                ""
            }.exceptionOrNull()?.userMessage().orEmpty()
        }
        override fun setEnvironmentInternalStorageAccess(environmentId: String, enabled: Boolean): String {
            return runCatching {
                environmentRegistry.transaction(storageDefaults()) {
                    val id = EnvironmentId(environmentId)
                    requireUser(!enabled || requireEnvironment(id).runtime != EnvironmentRuntime.AVF, R.string.l10n_rt_environment_android_storage_avf)
                    setInternalStorageAccess(id, enabled)
                }
                ""
            }.exceptionOrNull()?.userMessage().orEmpty()
        }
        override fun deleteEnvironment(environmentId: String): String = deleteEnvironmentWithProfiles(environmentId, "[]")
        override fun deleteEnvironmentWithProfiles(environmentId: String, profileIdsJson: String): String {
            return runCatching {
                val profiles = JSONArray(profileIdsJson).let { ids -> List(ids.length()) { ids.getString(it) } }.toSet()
                kotlinx.coroutines.runBlocking(Dispatchers.IO) {
                    trackedEnvironmentOperation { removeEnvironment(EnvironmentId(environmentId), profiles) }
                }; ""
            }.exceptionOrNull()?.userMessage().orEmpty()
        }
        override fun operateEnvironment(environmentId: String, operation: String): String {
            return runCatching { kotlinx.coroutines.runBlocking(Dispatchers.IO) {
                trackedEnvironmentOperation {
                    val environment = environmentRegistry.transaction(storageDefaults()) { requireEnvironment(EnvironmentId(environmentId)) }
                    val client = ensureSessionRegistry() ?: userError(R.string.l10n_rt_session_service_unavailable)
                    when (operation) {
                        "START" -> {
                            val profile = dev.terminal.runtime.session.SessionProfile("environment:${environment.id}", environment.name,
                                environment.sessionRuntime, if (environment.sessionRuntime == SessionRuntime.NATIVE) "/system/bin/sh" else "/bin/bash",
                                environmentId = environment.id)
                            preparationLocks.withStorage(
                                resolve = { environmentRegistry.transaction(storageDefaults()) { resolveLaunch(profile.resolve(environment)) } },
                                key = { it.runtime to it.storageId },
                            ) { spec ->
                                checkUser(ensureEnvironmentControllerLocked(spec, client), R.string.l10n_rt_environment_start_failed)
                                explicitlyStartedEnvironments.add(environment.id)
                            }
                        }
                        "STOP" -> preparationLocks.withStorage(environment.sessionRuntime, environment.storage.id) {
                            checkUser(environmentRuntimeState(environment, client) != null, R.string.l10n_rt_environment_state_unknown)
                            val owner = environmentBackends[environment.id]
                            sessionSnapshots.mutateAndRefresh(client) { runCatching {
                                client.stopEnvironmentIfIdle(environment) { owner?.stop(StopMode.GRACEFUL)?.getOrThrow() }
                            } }.operation.getOrThrow()
                            clearEnvironmentStart(environment.id)
                            avfConnectionIssues.remove(environment.id)
                        }
                        "INSTALL", "REPAIR" -> installRootlessEnvironment(environment, client)
                        "UPDATE_COMPONENTS", "UPDATE_IMAGE" -> {
                            check(environment.sessionRuntime == SessionRuntime.AVF && hasAvfPrivileges())
                            checkUser(!getSharedPreferences(RUNTIME_SETTINGS, MODE_PRIVATE).getBoolean(KEY_AVF_PROTECTED, false),
                                R.string.l10n_rt_image_update_protected)
                            RuntimeSetupCoordinator(applicationContext).requestImageUpdate(environment.storage.id,
                                if (operation == "UPDATE_COMPONENTS") "components" else "rebase")
                        }
                        "REMOVE_SOFTWARE", "REMOVE_SOFTWARE_AND_HOME" -> removeEnvironmentSoftware(environment, client,
                            removeHome = operation == "REMOVE_SOFTWARE_AND_HOME")
                        "ROLLBACK_IMAGE", "DISCARD_IMAGE_HISTORY" -> {
                            check(environment.sessionRuntime == SessionRuntime.AVF)
                            preparationLocks.withStorage(SessionRuntime.AVF, environment.storage.id) {
                                checkUser(!RuntimeSetupCoordinator(applicationContext).isInstallationActive(environment.storage.id), R.string.l10n_rt_image_operation_active)
                                client.deleteStorageIfIdle(SessionRuntime.AVF, environment.storage.id) { release ->
                                    val owner = newAvfMaintenanceBackend()
                                    val instance = requireNotNull(environment.runtimeMetadata.vmInstanceId)
                                    owner.verifyStoppedInstance(instance).getOrThrow()
                                    val root = dev.terminal.runtime.session.SessionStorage.root(filesDir, SessionRuntime.AVF, environment.storage.id).toPath()
                                    dev.terminal.runtime.image.AvfEnvironmentUpdater(owner).recover(root, instance)
                                    release(); clearEnvironmentStart(environment.id)
                                    environmentBackends.remove(environment.id)
                                    if (operation == "ROLLBACK_IMAGE") dev.terminal.image.AvfImageTransitions.rollback(root,
                                        requireNotNull(environment.distribution).avfDistribution)
                                    else dev.terminal.image.AvfImageTransitions.discardHistory(root)
                                }
                            }
                        }
                        else -> error("Unsupported environment operation")
                    }
                    if (operation != "STOP") refreshSessions(client)
                }
            }; "" }.exceptionOrNull()?.takeUnless {
                it is dev.terminal.runtime.rootless.RootlessInstallationCancelledException
            }?.userMessage().orEmpty()
        }
        override fun measureStorage(runtimeType: String, storageId: String): Long =
            JSONObject(measureStorageUsageJson(runtimeType, storageId)).getLong("bytes")
        override fun measureStorageUsageJson(runtimeType: String, storageId: String): String {
            val key = dev.terminal.runtime.session.StorageRegistry.Key(requireNotNull(SessionRuntime.fromWireName(runtimeType)), storageId)
            return kotlinx.coroutines.runBlocking(Dispatchers.IO) {
                // Measuring a large tree must not report the Environment as busy and disable its actions.
                preparationLocks.withMeasurement(key.runtime, key.storageId) {
                    storageRegistry.transaction { check(key in keys() || key.storageId == "legacy") { "Storage not found" } }
                    try {
                        storageRegistry.measureUsage(key).json().toString()
                    } catch (failure: java.io.IOException) {
                        // Binder only marshals supported runtime exceptions; a checked NIO
                        // exception can otherwise leave an empty reply (zero for a long RPC).
                        throw IllegalStateException("Storage size unavailable", failure)
                    }
                }
            }
        }
        override fun deleteStorage(runtimeType: String, storageId: String): String {
            return runCatching { deleteEnvironment(environmentForStorage(requireNotNull(SessionRuntime.fromWireName(runtimeType)), storageId).id.value) }
                .getOrElse { it.userMessage() }
        }
        override fun getSessionMemoryJson(sessionId: String): String {
            val measured = (sessionClient as? UnifiedSessionRegistry)?.sessionMemory(sessionId)
            return JSONObject().put("rssBytes", measured?.get(sessionId) ?: JSONObject.NULL).toString()
        }

        override fun getRuntimeAppMemoryJson(): String {
            return (dev.terminal.runtime.session.currentAppProcessMemory() ?: JSONObject()).apply {
                put("avf", (sessionClient as? UnifiedSessionRegistry)?.avfResourceSnapshots() ?: JSONArray())
            }.toString()
        }
        override fun getUsbStateJson(): String = usbBroker.state()
        override fun approveUsbRequest(requestId: String): String = usbBroker.approve(requestId)
        override fun denyUsbRequest(requestId: String) = usbBroker.deny(requestId)
        override fun revokeUsbSession(sessionId: String) = usbBroker.revokeSession(sessionId)
        override fun addUsbStorageTree(uri: String, flags: Int): String = usbBroker.addStorageTree(uri, flags)
        override fun removeUsbStorageTree(id: String) = usbBroker.removeStorageTree(id)
        override fun getRuntimeStatusJson(): String = runtimeStatusJson()

        override fun getSessionsJson(): String {
            awaitSessionRegistry()
            return pendingAvfLaunches.project(publishedSessions.json)
        }

        override fun getLocalServicesJson(): String {
            return localServices.snapshot(environmentRegistry.transaction(storageDefaults()) { all() })
        }
        override fun updateLocalServiceForwarding(serviceId: String, hostPort: Int, applicationProtocol: String): String {
            return localServices.updateForwarding(serviceId, hostPort, applicationProtocol)
        }
        override fun registerLocalServicesListener(listener: dev.terminal.runtime.ipc.ILocalServicesListener) {
            localServiceListeners.register(listener)
            pinCaller(listener.asBinder())
            runCatching { listener.onServicesChanged() }
        }
        override fun unregisterLocalServicesListener(listener: dev.terminal.runtime.ipc.ILocalServicesListener) {
            localServiceListeners.unregister(listener)
        }

        override fun registerChangeListener(topics: Int, listener: IRuntimeChangeListener) {
            require(topics != 0 && topics and ALL_CHANGE_TOPICS.inv() == 0) { "Unknown change topics" }
            pinCaller(listener.asBinder())
            synchronized(listenerLock) {
                val key = listener.asBinder()
                check(changeDeliveries.containsKey(key) || observerCount() < 64) { "Too many runtime observers" }
                lateinit var delivery: BoundedCallbackQueue
                delivery = BoundedCallbackQueue(callbackWorkers, { error ->
                    ConnectionDiagnostics.record("runtime.change.delivery.failed", code = error.javaClass.simpleName)
                    if (changeDeliveries.remove(key, delivery)) {
                        synchronized(listenerLock) { changeListeners.unregister(listener) }
                        runCatching { listener.onStateChanged(topics or IRuntimeChangeListener.RESYNC_REQUIRED) }
                    }
                })
                changeDeliveries.put(key, delivery)?.close()
                // Re-registration replaces the topic mask (the RemoteCallbackList cookie).
                changeListeners.unregister(listener)
                changeListeners.register(listener, topics)
                // The client reads its snapshot after this first notification, so no change is lost
                // between registration and the read.
                delivery.offer { listener.onStateChanged(topics) }
            }
        }

        override fun unregisterChangeListener(listener: IRuntimeChangeListener) {
            synchronized(listenerLock) {
                changeDeliveries.remove(listener.asBinder())?.close()
                changeListeners.unregister(listener)
            }
        }

        override fun getWakePolicy(): String = wakePolicies.get().name

        override fun getCapabilityGrant(environmentId: String, capability: String): String = runCatching {
            capabilityGrants.get(capabilityOwner(environmentId), Capability.entries.first { it.wireName == capability }).name
        }.getOrDefault(CapabilityGrant.ASK.name)

        override fun createSessionFromSpec(launchSpecJson: String, rows: Int, cols: Int) =
            createResolvedSession(launchSpecJson, rows, cols)

        override fun createSessionFromSpecWithRequestId(launchSpecJson: String, requestId: String, rows: Int, cols: Int) =
            createResolvedSession(launchSpecJson, rows, cols, requestId)

        override fun createSessionFromSpecWithInstallationConsent(launchSpecJson: String, requestId: String, rows: Int, cols: Int) {
            createResolvedSession(launchSpecJson, rows, cols, requestId, installationApproved = true)
        }

        override fun createSession(runtimeType: String, shell: String, cwd: String, rows: Int, cols: Int) {
            val selected = SessionRuntime.fromWireName(runtimeType)
            if (selected == null) {
                launchRuntimeOperation { throw IllegalArgumentException("Unknown runtime: $runtimeType") }
                return
            }
            val preferences = getSharedPreferences(RUNTIME_SETTINGS, MODE_PRIVATE)
            val profile = dev.terminal.runtime.session.SessionProfile(
                dev.terminal.runtime.session.SessionProfile.builtInId(selected), selected.wireName, selected, shell,
                if (selected != SessionRuntime.AVF && preferences.getBoolean(KEY_NATIVE_LOGIN, true)) listOf("-l") else emptyList(), cwd)
            createResolvedSession(profile.resolve().toJson().toString(), rows, cols)
        }

        private fun createResolvedSession(encoded: String, rows: Int, cols: Int, requestId: String? = null,
            installationApproved: Boolean = false, workspaceId: String? = null) {
            val parsed = runCatching { dev.terminal.runtime.session.SessionLaunchSpec.fromJson(encoded) }
            val launch = parsed.getOrNull()?.takeIf { it.runtime == SessionRuntime.AVF }?.let {
                PendingAvfSessionLaunches.Launch(requestId ?: java.util.UUID.randomUUID().toString(), it)
            }
            if (launch != null && !pendingAvfLaunches.begin(launch)) return
            val workspaceRequest = requestId ?: java.util.UUID.randomUUID().toString()
            if (workspaceId != null) workspaceLaunches[workspaceRequest] = workspaceId
            val operation = "${RuntimeOperations.SESSION_CREATE}:${parsed.getOrNull()?.runtime?.wireName ?: "UNKNOWN"}:${parsed.getOrNull()?.storageId ?: "legacy"}" +
                (launch?.let { ":${it.requestId}" } ?: "")
            launchRuntimeOperation(trackAsWork = true, errorOperation = operation) {
                try {
                    if (launch != null) sessionSnapshots.republish()
                    val client = ensureSessionRegistry()
                        ?: userError(R.string.l10n_rt_session_service_unavailable)
                    migrateLegacyStorages(client)
                    recoverInterruptedRootlessMigration(client)
                    preparationLocks.withStorage(
                        resolve = { environmentRegistry.transaction(storageDefaults()) { resolveLaunch(parsed.getOrThrow()) } },
                        key = { it.runtime to it.storageId },
                    ) { spec ->
                        val requestedRuntime = spec.runtime
                        // Resolved before any runtime starts; the content never enters the stored launch snapshot.
                        val sshIdentity = spec.ssh?.identityKey?.takeIf(String::isNotEmpty)?.let { id ->
                            dev.terminal.runtime.session.SshKeyStore.inFilesDir(filesDir).read(id)
                                ?: userError(R.string.l10n_rt_ssh_key_missing)
                        }
                        if (requestedRuntime == SessionRuntime.AVF) ConnectionDiagnostics.record("session.launch.request",
                            spec.environmentId?.value, details = mapOf("storage" to spec.storageId,
                                "rows" to rows.toString(), "cols" to cols.toString()))
                        Log.i(TAG, "session.create runtime=${requestedRuntime.wireName}")
                        if (!ensureEnvironmentControllerLocked(spec, client, installationApproved)) {
                            if (launch != null) {
                                pendingAvfLaunches.fail(launch, runtimeUnavailableReason(requestedRuntime))
                                sessionSnapshots.republish()
                            }
                            notifyOperationError("${RuntimeOperations.SESSION_CREATE}:${requestedRuntime.wireName}:${spec.storageId}", runtimeUnavailableReason(requestedRuntime))
                            return@withStorage
                        }
                        val preferences = getSharedPreferences(RUNTIME_SETTINGS, MODE_PRIVATE)
                        val kittyId = kitty.nextId()
                        val grantKitty = preferences.getBoolean(KEY_KITTY_REMOTE, false)
                        val result = sessionSnapshots.mutateAndRefresh(client) {
                            client.create(
                                spec,
                                runtimeEnvironment = buildMap {
                                    if ("TERM" !in spec.environment) put("TERM", preferences.getString(KEY_NATIVE_TERM, "xterm-256color").orEmpty())
                                    sshIdentity?.let { put(dev.terminal.runtime.session.SshConnection.IDENTITY_ENV, it) }
                                    if (spec.runtime == SessionRuntime.NATIVE) put("TERM_SHARED_FOLDERS", JSONObject(sharedFolders.bindings(checkNotNull(spec.environmentId))
                                        .associate { binding -> binding.folder.name to binding.directory.path }).toString())
                                    if (preferences.getBoolean(KEY_KITTY_GRAPHICS, false) || grantKitty) {
                                        put("KITTY_WINDOW_ID", kittyId.toString())
                                    }
                                },
                                rows = rows.toUShortDimension(),
                                cols = cols.toUShortDimension(),
                            ).onSuccess {
                                if (workspaceId != null && workspaces.snapshot().workspaces.any { row -> row.id == workspaceId }) workspaces.move(it.id, workspaceId)
                                if (launch != null) {
                                    getSharedPreferences("session-launch-requests", MODE_PRIVATE).edit()
                                        .putString(it.id, launch.requestId).apply()
                                    pendingAvfLaunches.complete(launch.requestId)
                                }
                                kitty.created(it.id, kittyId, grant = grantKitty)
                            }
                        }
                        result.operation
                            .onSuccess { created ->
                                recordAvfSession("session.created", created.id)
                                // Publish the new session before requesting focus so the UI
                                // can attach its renderer and move keyboard input to it.
                                if (result.snapshot?.isSuccess == true) {
                                    focusedSession = created.id
                                    broadcast { it.onSessionFocusRequested(created.id) }
                                }
                            }
                            .onFailure {
                                if (requestedRuntime == SessionRuntime.AVF) ConnectionDiagnostics.record("session.launch.failed",
                                    spec.environmentId?.value, error = it, details = mapOf("storage" to spec.storageId))
                                if (launch != null) {
                                    pendingAvfLaunches.fail(launch, it.userMessage())
                                    sessionSnapshots.republish()
                                }
                                Log.e(TAG, "session.create failed runtime=${requestedRuntime.wireName} cause=${it.javaClass.simpleName}: ${it.logMessage()}")
                                notifyOperationError(if (launch != null) operation else "${RuntimeOperations.SESSION_CREATE}:${requestedRuntime.wireName}:${spec.storageId}", it.userMessage())
                            }
                        result.snapshot?.onFailure {
                            if (launch != null) {
                                pendingAvfLaunches.fail(launch, it.userMessage())
                                sessionSnapshots.republish()
                            }
                            notifyOperationError(if (launch != null) operation else getString(R.string.l10n_rt_op_session_refresh), it.userMessage())
                        }
                    }
                } catch (failure: Throwable) {
                    if (launch != null) runCatching {
                        pendingAvfLaunches.fail(launch, failure.userMessage())
                        sessionSnapshots.republish()
                    }
                    throw failure
                } finally {
                    workspaceLaunches.remove(workspaceRequest)
                    collectTemporaryWorkspaces()
                }
            }
        }

        override fun attachTerminal(sessionId: String, listener: dev.terminal.runtime.ipc.ITerminalStateListener,
            rows: Int, cols: Int, cellWidth: Int, cellHeight: Int, paletteJson: String) = terminalOperation(sessionId) {
            val key = sessionId to listener.asBinder()
            try {
                val registry = ensureSessionRegistry() ?: userError(R.string.l10n_rt_session_service_unavailable)
                lateinit var sink: dev.terminal.runtime.session.QueuedTerminalSink
                sink = dev.terminal.runtime.session.QueuedTerminalSink(cacheDir, listener, callbackWorkers) { error ->
                    ConnectionDiagnostics.record("terminal.delivery.failed", code = error.javaClass.simpleName)
                    if (terminalSinks.remove(key, sink)) {
                        terminalDeaths.remove(key)?.let { runCatching { key.second.unlinkToDeath(it, 0) } }
                        scope.launch { registry.terminalStates.withSession(sessionId) { registry.terminalStates.unsubscribe(sessionId, sink) } }
                        runCatching { listener.onError(BoundedCallbackQueue.RESYNC_REQUIRED) }
                    }
                }
                val previous = synchronized(listenerLock) {
                    check(terminalSinks.containsKey(key) || observerCount() < 64) { "Too many terminal observers" }
                    terminalSinks.put(key, sink)
                }
                previous?.let { old ->
                    old.close()
                    registry.terminalStates.withSession(sessionId) { registry.terminalStates.unsubscribe(sessionId, old) }
                }
                val death = android.os.IBinder.DeathRecipient {
                    if (terminalSinks.remove(key, sink)) {
                        sink.close()
                        terminalDeaths.remove(key)
                        scope.launch { registry.terminalStates.withSession(sessionId) { registry.terminalStates.unsubscribe(sessionId, sink) } }
                    }
                }
                terminalDeaths.put(key, death)?.let { listener.asBinder().unlinkToDeath(it, 0) }
                listener.asBinder().linkToDeath(death, 0)
                registry.configureTerminal(sessionId, rows, cols, cellWidth, cellHeight, terminalPalette(paletteJson), sink)
            } catch (error: Exception) {
                terminalDeaths.remove(key)?.let { runCatching { key.second.unlinkToDeath(it, 0) } }
                terminalSinks.remove(key)?.let { sink ->
                    sink.close()
                    (sessionClient as? UnifiedSessionRegistry)?.let { registry ->
                        registry.terminalStates.withSession(sessionId) { registry.terminalStates.unsubscribe(sessionId, sink) }
                    }
                }
                runCatching { listener.onError(error.userMessage()) }
            }
        }

        override fun detachTerminal(sessionId: String, listener: dev.terminal.runtime.ipc.ITerminalStateListener) = terminalOperation(sessionId) {
            val registry = sessionClient as? UnifiedSessionRegistry ?: return@terminalOperation
            val key = sessionId to listener.asBinder()
            terminalDeaths.remove(key)?.let { key.second.unlinkToDeath(it, 0) }
            terminalSinks.remove(key)?.let { sink ->
                sink.close()
                registry.terminalStates.withSession(sessionId) { registry.terminalStates.unsubscribe(sessionId, sink) }
            }
        }

        override fun configureTerminal(sessionId: String, rows: Int, cols: Int, cellWidth: Int, cellHeight: Int,
            paletteJson: String) = terminalOperation(sessionId) {
            val registry = sessionClient as? UnifiedSessionRegistry ?: userError(R.string.l10n_rt_session_service_unavailable)
            registry.configureTerminal(sessionId, rows, cols, cellWidth, cellHeight, terminalPalette(paletteJson))
        }

        override fun setTerminalViewport(sessionId: String, row: Int, offset: Float, transcriptShift: Long) = terminalOperation(sessionId) {
            require(row in -50_000..0 && offset.isFinite() && offset in 0f..1f)
            val registry = sessionClient as? UnifiedSessionRegistry ?: return@terminalOperation
            registry.terminalStates.withSession(sessionId) {
                registry.terminalStates.viewport(sessionId, dev.terminal.runtime.session.RuntimeTerminalState.Viewport(row, offset, transcriptShift))
            }
        }

        override fun attachSession(sessionId: String) = launchRuntimeOperation {
            recordAvfSession("session.attach.request", sessionId)
            resetReconnectBackoff()
            focusedSession = sessionId
            val client = ensureSessionClient()
                ?: userError(R.string.l10n_rt_session_service_unavailable)
            val result = sessionSnapshots.mutateAndRefresh(client) { client.attach(sessionId) }
            result.operation
                .onFailure { notifyOperationError(getString(R.string.l10n_rt_op_session_attach), it.userMessage()) }
            result.snapshot?.onFailure { notifyOperationError(getString(R.string.l10n_rt_op_session_refresh), it.userMessage()) }
        }

        override fun detachSession(sessionId: String) = launchRuntimeOperation {
            recordAvfSession("session.detach.request", sessionId)
            val client = sessionClient
                ?: userError(R.string.l10n_rt_session_service_unavailable)
            val result = sessionSnapshots.mutateAndRefresh(client) { client.detach(sessionId) }
            result.operation
                .onFailure { notifyOperationError(getString(R.string.l10n_rt_op_session_detach), it.userMessage()) }
            result.snapshot?.onFailure { notifyOperationError(getString(R.string.l10n_rt_op_session_refresh), it.userMessage()) }
        }

        override fun writeSessionInput(sessionId: String, bytes: ByteArray) {
            // Per keystroke: only touch the service-wide reconnect monitors when a retry is backed off.
            resetPendingReconnectBackoff()
            val target = (sessionClient as? UnifiedSessionRegistry)?.inputTarget(sessionId)
            val admission = target?.let { orderedSessionInput.offerResult(it, bytes) }
            if (admission != OrderedSessionInput.Admission.ACCEPTED) {
                recordAvfSession("session.input.rejected", sessionId, admission?.name ?: "UNAVAILABLE", limited = true,
                    details = orderedSessionInput.diagnostics() + ("bytes" to bytes.size.toString()))
                notifyOperationError(getString(R.string.l10n_rt_op_input), getString(R.string.l10n_rt_input_unavailable))
            }
        }

        override fun resizeSession(sessionId: String, rows: Int, cols: Int) {
            val request = latestResizeRequests.record(sessionId, rows, cols)
            terminalOperation(sessionId) {
                if (!latestResizeRequests.isLatest(request)) return@terminalOperation
                val client = sessionClient
                    ?: userError(R.string.l10n_rt_session_service_unavailable)
                client.resize(sessionId, rows.toUShortDimension(), cols.toUShortDimension())
                    .onFailure { notifyOperationError(getString(R.string.l10n_rt_op_terminal_resize), it.userMessage()) }
            }
        }

        override fun renameSession(sessionId: String, title: String) = launchRuntimeOperation {
            sessionSnapshots.rename(sessionId, title)
                .onSuccess { if (title.isBlank()) kitty.titleCleared(sessionId) else kitty.renamed(sessionId, title) }
                .onFailure { notifyOperationError(getString(R.string.l10n_rt_op_session_rename), it.userMessage()) }
        }

        override fun terminateSession(sessionId: String) = launchRuntimeOperation {
            recordAvfSession("session.terminate.request", sessionId)
            if (pendingAvfLaunches.dismiss(sessionId)) {
                sessionSnapshots.republish()
                return@launchRuntimeOperation
            }
            val client = sessionClient
            if (client == null) {
                notifySessionTerminationFailed(sessionId, getString(R.string.l10n_rt_session_service_unavailable))
                return@launchRuntimeOperation
            }
            val runtime = (client as? UnifiedSessionRegistry)?.runtimeOf(sessionId)?.wireName ?: "UNKNOWN"
            Log.i(TAG, "session.terminate start id=$sessionId runtime=$runtime")
            taskNotifications.forget(sessionId)
            val result = sessionSnapshots.mutateAndRefresh(client) { client.terminate(sessionId, SIGKILL).onSuccess { workspaces.move(sessionId, null) } }
            result.operation
                .onSuccess {
                    forgetSessionMetadata(sessionId)
                    val snapshot = result.snapshot?.getOrNull()
                    Log.i(TAG, "session.terminate success id=$sessionId runtime=$runtime revision=${snapshot?.revision} count=${snapshot?.sessions?.size}")
                }
                .onFailure {
                    Log.w(TAG, "session.terminate failed id=$sessionId runtime=$runtime cause=${it.javaClass.simpleName}: ${it.logMessage()}")
                    notifySessionTerminationFailed(sessionId, it.userMessage())
                }
            result.snapshot?.onFailure { notifyOperationError(getString(R.string.l10n_rt_op_session_refresh), it.userMessage()) }
        }

        override fun setWakePolicy(policy: String) {
            val parsed = runCatching { RuntimeWakeController.WakePolicy.valueOf(policy) }.getOrNull() ?: return
            wakePolicies.set(parsed)
            updateWakeState()
        }

        override fun setAvfSettings(memoryMib: Int, cpuCount: Int, protectedVm: Boolean, enableNetwork: Boolean) {
            getSharedPreferences(RUNTIME_SETTINGS, MODE_PRIVATE).edit()
                .putInt(KEY_AVF_MEMORY, if (memoryMib == 0) 0 else memoryMib.coerceIn(512, 32768))
                .putInt(KEY_AVF_CPU, dev.terminal.runtime.avf.AvfResourcePolicy.cpuTopology(cpuCount))
                .putBoolean(KEY_AVF_PROTECTED, protectedVm)
                .putBoolean(KEY_AVF_NETWORK, enableNetwork)
                .apply()
        }

        override fun setNativeSessionSettings(terminalType: String, loginShell: Boolean) {
            val validatedTerminalType = terminalType.takeIf { it in SUPPORTED_TERMINAL_TYPES } ?: DEFAULT_TERMINAL_TYPE
            getSharedPreferences(RUNTIME_SETTINGS, MODE_PRIVATE).edit()
                .putString(KEY_NATIVE_TERM, validatedTerminalType)
                .putBoolean(KEY_NATIVE_LOGIN, loginShell)
                .apply()
        }

        override fun getUserspaceLinuxSettingsJson(): String {
            val policy = dev.terminal.runtime.rootless.RootlessDnsStore(applicationContext).policy()
            return JSONObject().put("dnsMode", policy.mode).put("dnsServers", policy.servers.joinToString("\n")).toString()
        }

        override fun setUserspaceLinuxDns(mode: String, servers: String): String {
            return runCatching {
                dev.terminal.runtime.rootless.RootlessDnsStore(applicationContext)
                    .save(dev.terminal.runtime.rootless.RootlessDnsPolicy.parse(mode, servers))
            }.exceptionOrNull()?.userMessage().orEmpty()
        }

        override fun setKittyGraphicsCompatibility(enabled: Boolean) {
            getSharedPreferences(RUNTIME_SETTINGS, MODE_PRIVATE).edit()
                .putBoolean(KEY_KITTY_GRAPHICS, enabled).apply()
        }

        override fun setSessionTaskNotifications(enabled: Boolean) = taskNotifications.setEnabled(enabled)
        override fun acknowledgeSessionTaskCompletion(completionId: Long) = taskNotifications.acknowledgeCompletion(completionId)

        override fun setKittyRemoteControl(enabled: Boolean) {
            getSharedPreferences(RUNTIME_SETTINGS, MODE_PRIVATE).edit().putBoolean(KEY_KITTY_REMOTE, enabled).apply()
            if (!enabled) kitty.remoteDisabled()
        }

        override fun prepareRootless(runtimeType: String) = launchRuntimeOperation(trackAsWork = true, errorOperation = "$ROOTLESS_SETUP_OPERATION:$runtimeType") {
            val selected = SessionRuntime.fromWireName(runtimeType)
            val rootless = rootlessBackends[selected]
                ?: throw IllegalArgumentException("Unknown Userspace Linux runtime: $runtimeType")
            migrateLegacyStorages(ensureSessionRegistry())
            recoverInterruptedRootlessMigration(sessionClient as? UnifiedSessionRegistry)
            val storageId = legacyStorageId(requireNotNull(selected))
            storageRegistry.transaction { validateConnection(dev.terminal.runtime.session.StorageRegistry.Key(selected, storageId)) }
            if (preparationLocks.isLocked(requireNotNull(selected)) && rootless.status() !is RootlessStatus.Ready) rootless.reportPreparationWaiting()
            preparationLocks.withStorage(requireNotNull(selected), storageId) {
                try {
                    val registry = sessionClient as? UnifiedSessionRegistry
                    if (registry != null && rootless.status() !is RootlessStatus.Ready) {
                        registry.removeIfIdle(requireNotNull(selected), storageId) { rootless.prepare().getOrThrow() }
                    } else rootless.prepare().getOrThrow()
                } finally {
                    rootless.clearPreparationWaiting()
                    notifyRuntimeChoices()
                }
            }
        }

        override fun removeRootless(runtimeType: String, removeHome: Boolean) = launchRuntimeOperation(trackAsWork = true, errorOperation = "ROOTLESS_REMOVE:$runtimeType") {
            val selected = SessionRuntime.fromWireName(runtimeType)
            val rootless = rootlessBackends[selected]
                ?: throw IllegalArgumentException("Unknown Userspace Linux runtime: $runtimeType")
            preparationLocks.withStorage(requireNotNull(selected), legacyStorageId(selected)) {
                try {
                    // Image management does not require starting an Environment.
                    // The backend also checks its PTY owner when there is no registry.
                    val registry = sessionClient as? UnifiedSessionRegistry
                    if (registry != null) {
                        registry.removeIfIdle(requireNotNull(selected), legacyStorageId(selected)) { rootless.remove(removeHome).getOrThrow() }
                    } else {
                        rootless.remove(removeHome).getOrThrow()
                    }
                } finally {
                    notifyRuntimeChoices()
                }
            }
        }

        override fun setCapabilityGrant(environmentId: String, capability: String, grant: String) {
            val owner = capabilityOwner(environmentId)
            val requestedCapability = Capability.entries.firstOrNull { it.wireName == capability } ?: return
            val requestedGrant = runCatching { CapabilityGrant.valueOf(grant) }.getOrNull() ?: return
            capabilityGrants.set(owner, requestedCapability, requestedGrant)
        }

        override fun registerListener(listener: IRuntimeStateListener) {
            pinCaller(listener.asBinder())
            // Reconcile dead local memberships before the initial session replay.
            awaitSessionRegistry()
            val initialized = java.util.concurrent.CountDownLatch(1)
            synchronized(listenerLock) {
                val key = listener.asBinder()
                check(listenerDeliveries.containsKey(key) || observerCount() < 64) { "Too many runtime observers" }
                lateinit var delivery: BoundedCallbackQueue
                delivery = BoundedCallbackQueue(callbackWorkers, { error ->
                    ConnectionDiagnostics.record("runtime.delivery.failed", code = error.javaClass.simpleName)
                    if (listenerDeliveries.remove(key, delivery)) {
                        synchronized(listenerLock) { listeners.unregister(listener); clearSessionNotificationFocus(listener) }
                        runCatching { listener.onOperationError(BoundedCallbackQueue.RESYNC_REQUIRED, BoundedCallbackQueue.RESYNC_REQUIRED) }
                    }
                })
                listenerDeliveries.put(key, delivery)?.close()
                if (listeners.register(listener)) notificationFocusByListener.putIfAbsent(listener.asBinder(), null)
                val snapshot = publishedSessions
                val sessions = pendingAvfLaunches.project(snapshot.json)
                val focus = focusedSession
                delivery.offer {
                    try {
                        listener.onSessionsChanged(snapshot.revision, sessions)
                        listener.onSessionTaskCompletionsChanged(taskNotifications.completionsJson())
                        focus?.let { listener.onSessionFocusRequested(it) }
                        avfConnectionIssues.values.take(16).forEach { listener.onOperationError(getString(R.string.l10n_rt_op_avf_connection), it.message) }
                    } finally { initialized.countDown() }
                }
            }
            // Preserve registration's initial-replay boundary for UI selection restoration.
            // Only this Binder caller waits; no runtime or emulator lock is held.
            if (!initialized.await(5, java.util.concurrent.TimeUnit.SECONDS)) {
                unregisterListener(listener)
                error("Runtime observer initialization timed out")
            }
        }

        override fun unregisterListener(listener: IRuntimeStateListener) {
            synchronized(listenerLock) {
                listenerDeliveries.remove(listener.asBinder())?.close()
                listeners.unregister(listener)
                clearSessionNotificationFocus(listener)
            }
        }

        override fun setSessionNotificationFocus(sessionId: String?, listener: IRuntimeStateListener) {
            synchronized(listenerLock) {
                val client = listener.asBinder()
                if (!notificationFocusByListener.containsKey(client) || notificationFocusByListener[client] == sessionId) return
                notificationFocusByListener[client] = sessionId
                taskNotifications.setFocusedSessions(notificationFocusByListener.values.filterNotNull().toSet())
            }
        }
    }

    private fun clearSessionNotificationFocus(listener: IRuntimeStateListener) = synchronized(listenerLock) {
        notificationFocusByListener.remove(listener.asBinder())
        taskNotifications.setFocusedSessions(notificationFocusByListener.values.filterNotNull().toSet())
    }

    /** Service text (AIDL messages, notifications) follows the app language before Android 13 too. */
    override fun getResources(): android.content.res.Resources =
        baseContext?.let { dev.terminal.runtime.RuntimeLanguage.localized(it).resources } ?: super.getResources()

    override fun onCreate() {
        super.onCreate()
        RuntimeUserText.install(this)
        ConnectionDiagnostics.initialize(filesDir)
        ConnectionDiagnostics.record("runtime.create")
        cacheDir.listFiles { file -> file.name.startsWith("terminal-checkpoint-") && file.name.endsWith(".tmp") }
            ?.forEach { it.delete() }
        getSharedPreferences("session-launches", MODE_PRIVATE).let { launches ->
            launches.edit().apply {
                launches.all.keys.filter { SessionRuntime.fromSessionId(it) != SessionRuntime.AVF }.forEach { remove(it) }
            }.apply()
        }
        createNotificationChannel()
        wakeController = RuntimeWakeController(applicationContext)
        scope.launch { localServices.registry.services.collect { notifyLocalServices() } }
        wakePolicies = WakePolicyStore(applicationContext)
        capabilityGrants = SharedPreferencesCapabilityGrantStore(applicationContext)
        // A new owner cannot prove that a VM kept running across the previous owner's death.
        capabilityGrants.endAllVmRuns()
        usbBroker = dev.terminal.runtime.usb.UsbBroker(applicationContext) { delta ->
            hostBackgroundOperationCount.addAndGet(delta)
            updateWakeState()
            updateServiceLifetime()
        }
        rootlessBackends = RootlessDistribution.entries.associate { distribution ->
            distribution.runtime to RootlessDebianBackend(applicationContext, distribution = distribution, usbBroker = usbBroker,
                internalStorageAccess = { environmentForStorage(distribution.runtime, legacyStorageId(distribution.runtime)).internalStorageAccess },
                sharedFolders = { sharedFolders.bindings(environmentForStorage(distribution.runtime, legacyStorageId(distribution.runtime)).id) }) { phase, detail ->
                Log.i(TAG, "rootless distribution=${distribution.directory} phase=${phase.name}")
                broadcast { it.onRootlessProgress(distribution.runtime.wireName, phase.displayName, detail) }
                stateChanged(ENVIRONMENT_TOPICS)
                val id = legacyStorageId(distribution.runtime)
                if (id != "legacy") broadcast { it.onRootlessProgress("${distribution.runtime.wireName}:$id", phase.displayName, detail) }
            }
        }
        sharedStorageAppOps.startWatchingMode(sharedStorageOp, packageName, sharedStorageWatcher)
        // Recover revoked exports even if Android killed :vmhost before its app-op callback.
        checkAvfStoragePermission()
        scope.launch {
            try { ensureSessionRegistry(); sessionRegistryReady.complete(Unit) }
            catch (error: Exception) { sessionRegistryReady.completeExceptionally(error); return@launch }
            // A fresh owner has no local PTYs, so an interrupted old conversion can usually be finished now.
            recoverInterruptedRootlessMigration(sessionClient as? UnifiedSessionRegistry)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        recordRuntime("runtime.start_command", details = mapOf("start_id" to startId.toString(), "flags" to flags.toString(),
            "action" to when (intent?.action) {
                ACTION_TERMINATE_ALL_SESSIONS -> "terminate_all"
                ACTION_RESTORE_SESSION_NOTIFICATION -> "restore_notification"
                null -> "none"
                else -> "other"
            }))
        if (intent?.action == ACTION_TERMINATE_ALL_SESSIONS) terminateAllSessions()
        // Android 14+ allows swiping ongoing notifications away. Invalidate the
        // cached content so the lifetime check reposts only while work is live.
        if (intent?.action == ACTION_RESTORE_SESSION_NOTIFICATION) lastNotificationContent = null
        updateServiceLifetime()
        // A killed PTY owner cannot restore sessions by restarting an empty service.
        return START_NOT_STICKY
    }

    private val callerVerifier by lazy {
        val manager = getSystemService(android.app.ActivityManager::class.java)
        HostUiCallerVerifier(android.os.Process.myUid(), isUiProcess = { pid, uid ->
            manager.runningAppProcesses.orEmpty().any { it.pid == pid && it.uid == uid && it.processName == packageName }
        })
    }

    /** Every IRuntimeService transaction is admitted only from this app's main UI process. */
    private fun enforceHostToolUi() =
        callerVerifier.enforce(android.os.Binder.getCallingUid(), android.os.Binder.getCallingPid())

    /** The caller registered [binder]; while it lives, its process (and PID) cannot be replaced. */
    private fun pinCaller(binder: IBinder) {
        callerVerifier.pin(android.os.Binder.getCallingPid(), binder::isBinderAlive) { died ->
            binder.linkToDeath({ died() }, 0)
        }
    }
    override fun onBind(intent: Intent?): IBinder { recordRuntime("runtime.bind"); return binder }

    override fun onUnbind(intent: Intent?): Boolean { recordRuntime("runtime.unbind"); return super.onUnbind(intent) }

    override fun onTrimMemory(level: Int) {
        recordRuntime("runtime.memory_pressure", details = mapOf("level" to level.toString()))
        super.onTrimMemory(level)
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        recordRuntime("runtime.task_removed")
        // Intentionally empty. Task removal must not own or stop the VM.
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        ConnectionDiagnostics.record("runtime.destroy", code = publishedSessions.runningCount.toString())
        destroying = true
        sharedStorageAppOps.stopWatchingMode(sharedStorageWatcher)
        terminalOperations.close()
        usbBroker.close()
        stopForeground(STOP_FOREGROUND_REMOVE)
        listenerDeliveries.values.forEach { it.close() }
        listenerDeliveries.clear()
        listeners.kill()
        changeDeliveries.values.forEach { it.close() }
        changeDeliveries.clear()
        changeListeners.kill()
        synchronized(backendStateWatchers) { backendStateWatchers.values.forEach { it.second.cancel() }; backendStateWatchers.clear() }
        closeSessionClient()
        localServiceListeners.kill()
        wakeController.release()
        scope.cancel()
        callbackWorkers.shutdownNow()
        super.onDestroy()
    }

    /** Holds only this environment's lease, so other runtimes remain usable during package/network waits. */
    private suspend fun initializeAvfEnvironment(storageId: String,
        progress: (dev.terminal.runtime.image.AvfImageInstallPhase) -> Unit) {
        preparationLocks.withStorage(SessionRuntime.AVF, storageId) {
            storageRegistry.transaction { validateConnection(dev.terminal.runtime.session.StorageRegistry.Key(SessionRuntime.AVF, storageId)) }
            val environment = environmentForStorage(SessionRuntime.AVF, storageId)
            val root = dev.terminal.runtime.session.SessionStorage.root(filesDir, SessionRuntime.AVF, storageId).toPath()
            if (dev.terminal.image.AvfPackageInitialization.completedAt(root) != null) return@withStorage
            checkUser(dev.terminal.image.AvfPackageInitialization.isRequired(root), R.string.l10n_rt_package_init_not_requested)
            val registry = ensureSessionRegistry() ?: error("Runtime unavailable")
            val wasStarted = environment.id in startedEnvironmentBackends
            val profile = dev.terminal.runtime.session.SessionProfile("image-init:${environment.id}", environment.name,
                SessionRuntime.AVF, "/bin/bash", environmentId = environment.id)
            val spec = environmentRegistry.transaction(storageDefaults()) { resolveLaunch(profile.resolve(environment)) }
            try {
                progress(dev.terminal.runtime.image.AvfImageInstallPhase.BOOT)
                checkUser(ensureEnvironmentControllerLocked(spec, registry, imageProgress = progress), R.string.l10n_rt_package_init_boot_failed)
                // Without guest networking the refresh stays pending for the next start with networking.
                checkUser(dev.terminal.image.AvfPackageInitialization.completedAt(root) != null || !avfGuestNetworkEnabled(),
                    R.string.l10n_rt_package_init_incomplete)
            } finally {
                withContext(kotlinx.coroutines.NonCancellable) {
                    val owner = environmentBackends[environment.id]
                    // A reconnect can reach a pre-existing VM with live PTYs. Stop
                    // only a VM actually booted here, and never an explicit start.
                    if (!wasStarted && owner is dev.terminal.runtime.avf.AvfBackend && owner.startedNewVm &&
                        environment.id !in explicitlyStartedEnvironments) {
                        if (registry.isRegistered(SessionRuntime.AVF, storageId)) {
                            registry.deleteStorageIfIdle(SessionRuntime.AVF, storageId) { release ->
                                owner.stop(StopMode.GRACEFUL).getOrThrow()
                                release()
                                clearEnvironmentStart(environment.id)
                            }
                        } else {
                            owner.stop(StopMode.GRACEFUL).getOrThrow()
                            clearEnvironmentStart(environment.id)
                        }
                    }
                }
            }
        }
    }

    private fun newAvfMaintenanceBackend(): dev.terminal.runtime.avf.AvfBackend {
        check(hasAvfPrivileges()) { "AVF requires privileged custom VM access" }
        return (applicationContext as? RuntimeBackendProvider)?.createAvfBackend(applicationContext)
            as? dev.terminal.runtime.avf.AvfBackend ?: error("AVF system runtime provider is unavailable")
    }

    private suspend fun ensureAvfPackageIndexes(owner: dev.terminal.runtime.api.RuntimeBackend, root: java.nio.file.Path,
        progress: (dev.terminal.runtime.image.AvfImageInstallPhase) -> Unit = {}) {
        if (!dev.terminal.image.AvfPackageInitialization.isRequired(root) ||
            dev.terminal.image.AvfPackageInitialization.completedAt(root) != null) return
        val avf = owner as? dev.terminal.runtime.avf.AvfBackend ?: error("No AVF initialization owner")
        if (!avfGuestNetworkEnabled()) {
            // A refresh without guest networking can only fail, and would block every session start.
            dev.terminal.runtime.lifecycle.ConnectionDiagnostics.record("image.package_refresh.deferred",
                root.fileName?.toString(), "guest_network_disabled")
            return
        }
        progress(dev.terminal.runtime.image.AvfImageInstallPhase.APT_REFRESH)
        val completedAt = try {
            dev.terminal.runtime.image.AvfPackageInitializer.initialize(avf.connectImageInitializer().getOrThrow())
        } catch (failure: dev.terminal.protocol.GuestRequestException) {
            if (dev.terminal.runtime.image.isGuestNetworkFailure(failure.message))
                throw dev.terminal.runtime.RuntimeUserStateException(R.string.l10n_rt_package_init_network, cause = failure)
            throw failure
        }
        dev.terminal.image.AvfPackageInitialization.markComplete(root, completedAt)
    }

    private fun avfGuestNetworkEnabled(): Boolean =
        getSharedPreferences(RUNTIME_SETTINGS, MODE_PRIVATE).getBoolean(KEY_AVF_NETWORK, true)

    private fun launchRuntimeOperation(trackAsWork: Boolean = false, errorOperation: String? = null, block: suspend () -> Unit) {
        scope.launch(Dispatchers.Main.immediate) {
            if (trackAsWork) {
                resetReconnectBackoff()
                hostBackgroundOperationCount.incrementAndGet()
                updateWakeState()
            }
            try {
                if (trackAsWork) updateServiceLifetime()
                runCatching { withContext(Dispatchers.Default) { block() } }
                    .onFailure {
                        if (it !is dev.terminal.runtime.rootless.RootlessInstallationCancelledException)
                            notifyOperationError(errorOperation ?: getString(R.string.l10n_rt_op_environment), it.userMessage())
                    }
            } finally {
                if (trackAsWork) {
                    hostBackgroundOperationCount.decrementAndGet()
                    updateWakeState()
                }
                if (trackAsWork) updateServiceLifetime()
            }
        }
    }

    /** Binder callers can detach while preparation continues; service work keeps its owner alive. */
    private suspend fun <T> trackedEnvironmentOperation(block: suspend () -> T): T {
        withContext(Dispatchers.Main.immediate) {
            resetReconnectBackoff()
            hostBackgroundOperationCount.incrementAndGet()
            updateWakeState()
            updateServiceLifetime()
        }
        stateChanged(ENVIRONMENT_TOPICS)
        return try { block() } finally {
            withContext(kotlinx.coroutines.NonCancellable + Dispatchers.Main.immediate) {
                hostBackgroundOperationCount.decrementAndGet()
                updateWakeState()
                updateServiceLifetime()
            }
            stateChanged(ENVIRONMENT_TOPICS)
        }
    }

    private fun terminateAllSessions() = launchRuntimeOperation(trackAsWork = true) {
        // The service remains alive until the whole batch and its snapshot finish,
        // including when no Activity is bound. Never stop a backend to close tabs.
        val client = sessionClient ?: return@launchRuntimeOperation
        val result = sessionSnapshots.mutateAndRefresh(client) {
            val sessions = client.list().getOrThrow()
            sessions.filter { it.state != dev.terminal.protocol.SessionStatus.EXITED }.forEach { session ->
                taskNotifications.forget(session.id)
                runCatching { client.terminate(session.id, SIGKILL).getOrThrow() }
                    .onSuccess { latestResizeRequests.forget(session.id) }
                    .onFailure {
                        Log.w(TAG, "session.terminateAll failed id=${session.id}", it)
                        notifySessionTerminationFailed(session.id, it.userMessage())
                    }
            }
            // Refresh even if one termination failed; surviving sessions retain
            // their notification and may be retried with the same action.
            Result.success(Unit)
        }
        result.operation.onFailure { notifyOperationError(getString(R.string.l10n_rt_op_end_all_sessions), it.userMessage()) }
        result.snapshot?.onFailure { notifyOperationError(getString(R.string.l10n_rt_op_session_refresh), it.userMessage()) }
    }

    private fun notifyRuntimeChoices() {
        broadcast { it.onRuntimeChoicesChanged() }
        stateChanged(ENVIRONMENT_TOPICS)
    }

    private suspend fun ensureSessionRegistry(): UnifiedSessionRegistry? = sessionClientMutex.withLock {
        (sessionClient as? UnifiedSessionRegistry)?.let {
            return@withLock it
        }
        run {
            val registry = UnifiedSessionRegistry(onDisconnected = { runtime, storageId ->
                stateChanged(ENVIRONMENT_TOPICS)
                if (runtime == SessionRuntime.AVF) {
                    recordRuntime("session.owner.disconnected", storageId)
                    runCatching { portObservers[environmentForStorage(runtime, storageId).id]?.second?.invalidate() }
                    scheduleGuestReconnect()
                }
            }, onInput = { id, bytes ->
                taskNotifications.input(id, bytes)
                updateWakeState()
            }, onOutputActivity = { id, events ->
                if (taskNotifications.activity(id, events) { sessionNotificationTitle(id) }) updateWakeState()
            }, onRemoved = { ids -> ids.forEach { id ->
                runCatching { forgetSessionMetadata(id) }.onFailure {
                    notifyOperationError(getString(R.string.l10n_rt_op_session_cleanup), it.userMessage())
                }
            } }, restoreLaunch = { id -> getSharedPreferences("session-launches", MODE_PRIVATE).getString(id, null)
                ?.let { runCatching { SessionLaunchSpec.fromJson(it) }.getOrNull() } }, recordLaunch = { id, spec ->
                resetReconnectBackoff()
                getSharedPreferences("session-launches", MODE_PRIVATE).edit().putString(id, spec.toJson().toString()).commit()
            }, beforeCreate = {
                dev.terminal.runtime.checkUser(!dev.terminal.runtime.rootless.RootlessNativeMigration.pending(java.io.File(filesDir, "rootless").toPath()),
                    dev.terminal.runtime.rootless.RootlessNativeMigration.PENDING_MESSAGE)
            }, remoteCommand = { source, command -> kitty.execute(source, command) },
                terminalStates = dev.terminal.runtime.session.RuntimeTerminalState(
                    getSharedPreferences("terminal-ui", MODE_PRIVATE).getInt("scrollback-rows", 10_000)),
                initialPalette = { spec ->
                    val preferences = getSharedPreferences("terminal-ui", MODE_PRIVATE)
                    dev.terminal.runtime.session.TerminalPalette.asProperties(
                        dev.terminal.runtime.session.TerminalPalette.resolve({ key, fallback -> preferences.getString(key, fallback).orEmpty() }, spec.palette))
                })
            // The new owner has no surviving local PTYs. Prune their old memberships
            // before publication even when an unrecovered AVF owner blocks collection.
            workspaces.reconcileAfterOwnerRestart(registry.cachedSessions().mapTo(mutableSetOf()) { it.id })
            sessionClient = registry
            val exitReconciler = SessionExitReconciler(scope, reconcile = {
                refreshSessions(registry)
                migrateLegacyStorages(registry)
            }, onFailure = { Log.w(TAG, "Session exit reconciliation failed", it) })
            sessionExitReconciler = exitReconciler
            scope.launch {
                registry.events.collect { event ->
                    when (event) {
                        is SessionEvent.OutputGap -> if (registry.hasSessionOwner(event.sessionId)) {
                            recordAvfSession("session.output.gap", event.sessionId, event.droppedBytes.toString())
                            notifyOperationError(getString(R.string.l10n_rt_op_output_dropped), if (event.droppedBytes < 0)
                                getString(R.string.l10n_rt_output_dropped_reconnect)
                                else resources.getQuantityString(R.plurals.l10n_rt_output_dropped_bytes,
                                    event.droppedBytes.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(), event.droppedBytes))
                        }
                        is SessionEvent.Resized -> Unit // Consumed inside the registry before forwarding.
                        is SessionEvent.Output -> if (registry.hasSessionOwner(event.sessionId))
                            notifyTerminalOutput(event.sessionId, event.bytes, event.replay)
                        is SessionEvent.Exited -> {
                            recordAvfSession("session.exited", event.sessionId, event.exitCode.toString())
                            workspaces.move(event.sessionId, null)
                            taskNotifications.exited(event.sessionId, event.exitCode, sessionNotificationTitle(event.sessionId))
                            kitty.exited(event.sessionId)
                            broadcast { it.onSessionExited(event.sessionId, event.exitCode) }
                            exitReconciler.request()
                        }
                    }
                }
            }
            refreshSessions(registry)
            registry
        }
    }

    private suspend fun ensureSessionClient(): SessionController? = ensureSessionRegistry()

    /** A failed/disconnected owner is unknown, never evidence that deletion is safe. */
    private suspend fun environmentRuntimeState(environment: Environment, client: UnifiedSessionRegistry?): RuntimeState? {
        if (client?.verifiedSessions(environment)?.isFailure == true) return null
        val owner = environmentBackends[environment.id]
        if (owner == null) return if (environment.sessionRuntime == SessionRuntime.AVF) null else RuntimeState.Stopped
        return kotlinx.coroutines.withTimeoutOrNull(1000) { owner.observeState().first() }
            ?.takeUnless { it is RuntimeState.Failed }
    }

    private suspend fun environmentsJson(): String {
        val client = ensureSessionRegistry()
        val sessions = client?.cachedSessions().orEmpty().filter { it.state != dev.terminal.protocol.SessionStatus.EXITED }
        val (environments, profiles) = environmentRegistry.transaction(storageDefaults()) { all() to profiles() }
        // One installation query for every AVF Environment keeps this binder call quick.
        val installing = RuntimeSetupCoordinator(applicationContext).activeInstallations(
            environments.filter { it.sessionRuntime == SessionRuntime.AVF }.map { it.storage.id })
        return JSONArray(environments.sortedWith(compareBy({ it.runtime.ordinal }, { it.name }, { it.id.value })).map { environment ->
            val linked = profiles.filter { it.environmentId == environment.id }
            val active = sessions.filter { client?.environmentOf(it.id) == environment.id }
            // UI projection must not issue a guest RPC or wait through its recovery budget.
            val disconnected = environment.storage.id in client?.disconnectedStorages(environment.sessionRuntime).orEmpty()
            val owner = environmentBackends[environment.id]
            val state = when {
                disconnected -> null
                owner == null -> if (environment.sessionRuntime == SessionRuntime.AVF) null else RuntimeState.Stopped
                else -> owner.observeState().first().takeUnless { it is RuntimeState.Failed }
            }
            val busy = preparationLocks.isLocked(environment.sessionRuntime, environment.storage.id) ||
                (environment.sessionRuntime == SessionRuntime.AVF && environment.storage.id in installing)
            val removableState = state != null && state !is RuntimeState.Preparing && state !is RuntimeState.Booting && state !is RuntimeState.Stopping
            val usage = storageRegistry.cachedUsage(environment.storageKey)
            environment.toJson().put("environmentId", environment.id.value).put("sessionRuntime", environment.sessionRuntime.wireName)
                .put("runtimeState", if (state == null) "UNKNOWN" else if (active.isNotEmpty()) "ACTIVE" else state.wireName)
                // Linked profiles do not block: the UI offers deleting them with the Environment.
                .put("canDelete", active.isEmpty() && !busy &&
                    (removableState || canVerifyPersistedAvfRemoval(environment, client) || hasNoAvfInstance(environment, client)) &&
                    environment.storage.id != "legacy")
                .put("bytes", usage?.bytes ?: JSONObject.NULL).put("incomplete", usage?.incomplete ?: false)
                .put("migratedLegacy", dev.terminal.runtime.session.SessionStorage.isMigratedLegacy(filesDir, environment.sessionRuntime, environment.storage.id))
                .put("profiles", JSONArray(linked.map { JSONObject().put("id", it.id).put("name", it.name) }))
                .put("sessions", JSONArray(active.map { JSONObject().put("id", it.id).put("title", it.title) }))
        }).toString()
    }

    private fun hasAvfPrivileges() = checkSelfPermission("android.permission.MANAGE_VIRTUAL_MACHINE") == android.content.pm.PackageManager.PERMISSION_GRANTED &&
        checkSelfPermission("android.permission.USE_CUSTOM_VIRTUAL_MACHINE") == android.content.pm.PackageManager.PERMISSION_GRANTED

    /**
     * A VM instance and its disks are only created from an installed image inside the storage root.
     * An AVF Environment whose root was never created (or was fully removed) has nothing to stop or
     * verify, so deleting its record needs neither AVF privileges nor a runtime owner.
     */
    private fun hasNoAvfInstance(environment: Environment, client: UnifiedSessionRegistry?): Boolean =
        environment.sessionRuntime == SessionRuntime.AVF && environment.storage.id != "legacy" &&
            environmentBackends[environment.id] == null &&
            client?.isRegistered(environment.sessionRuntime, environment.storage.id) != true &&
            !dev.terminal.runtime.session.SessionStorage.isMigratedLegacy(filesDir, SessionRuntime.AVF, environment.storage.id) &&
            !java.nio.file.Files.exists(dev.terminal.runtime.session.SessionStorage.root(filesDir, SessionRuntime.AVF,
                environment.storage.id).toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)

    private fun canVerifyPersistedAvfRemoval(environment: Environment, client: UnifiedSessionRegistry?): Boolean =
        environment.sessionRuntime == SessionRuntime.AVF && environmentBackends[environment.id] == null &&
            client?.isRegistered(environment.sessionRuntime, environment.storage.id) != true && hasAvfPrivileges()

    private fun newRootlessEnvironmentBackend(environment: Environment): RootlessDebianBackend =
        RootlessDebianBackend(applicationContext,
            distribution = RootlessDistribution.entries.first { it.runtime == environment.sessionRuntime },
            usbBroker = usbBroker,
            storageRoot = dev.terminal.runtime.session.SessionStorage.root(filesDir, environment.sessionRuntime, environment.storage.id),
            internalStorageAccess = { environmentRegistry.transaction(storageDefaults()) { requireEnvironment(environment.id).internalStorageAccess } },
            sharedFolders = { sharedFolders.bindings(environment.id) },
            // Immutable per Environment; a ue2 Environment never falls back to PRoot.
            engineKind = environment.runtimeMetadata.engine) { phase, detail ->
            broadcast { it.onRootlessProgress("${environment.sessionRuntime.wireName}:${environment.storage.id}", phase.displayName, detail) }
            stateChanged(ENVIRONMENT_TOPICS)
        }

    /** The per-distribution legacy backends have no engine choice: they only serve PRoot Environments. */
    private fun legacyRootlessBackend(environment: Environment): RootlessDebianBackend {
        check(environment.runtimeMetadata.engine == null) { "Legacy Userspace Linux storage cannot run a ue2 environment" }
        return rootlessBackends.getValue(environment.sessionRuntime)
    }

    private fun rootlessEnvironmentBackend(environment: Environment): RootlessDebianBackend {
        check(environment.runtime == dev.terminal.runtime.session.EnvironmentRuntime.ROOTLESS)
        return (environmentBackends.getOrPut(environment.id) {
            if (environment.storage.id == legacyStorageId(environment.sessionRuntime)) legacyRootlessBackend(environment)
            else newRootlessEnvironmentBackend(environment)
        } as RootlessDebianBackend).also { watchBackendState(environment.id, it) }
    }

    private fun clearEnvironmentStart(id: EnvironmentId) {
        avfSessionNamespaces.retire(id)
        bridgeObservers.remove(id)?.close()
        // Every VM stop, explicit or observed, ends that VM's ALLOW_WHILE_VM_RUNNING grants.
        startedVmInstances.remove(id)?.let { instance -> runCatching { capabilityGrants.endVmRun(instance) } }
        guestWorkEnvironments.remove(id)
        portObservers.remove(id)?.second?.close()
        localServices.detach(id.value)
        startedEnvironmentBackends.remove(id)
        explicitlyStartedEnvironments.remove(id)
    }

    private suspend fun verifyRootlessOwnerIdle(owner: RootlessDebianBackend) {
        val controller = owner.sessionController() ?: return
        check(controller.connectionState.value != dev.terminal.protocol.SessionConnectionState.DISCONNECTED) { "Cannot verify environment sessions" }
        check(controller.list().getOrThrow().none { it.state != dev.terminal.protocol.SessionStatus.EXITED }) { "Environment has active sessions" }
    }

    /** Reserve only the selected persistence, plus all users of an explicitly selected legacy Workspace.
     * No stop, signal or prepare action is performed for backup. Other independent owners keep running.
     */
    private suspend fun withEnvironmentBackupLease(environment: Environment,
        workspace: dev.terminal.runtime.backup.BackupWorkspace, work: suspend (() -> Unit) -> Unit) {
        val client = ensureSessionRegistry() ?: error("Cannot verify environment runtime state")
        var selected = emptyList<Environment>()
        preparationLocks.withStorages(resolve = {
            selected = environmentRegistry.transaction(storageDefaults()) {
                val current = requireEnvironment(environment.id)
                check(current.storage == environment.storage && current.runtimeMetadata == environment.runtimeMetadata &&
                    current.sessionRuntime == environment.sessionRuntime) { "Environment identity changed before backup" }
                if (workspace == dev.terminal.runtime.backup.BackupWorkspace.LEGACY_SHARED) all().filter {
                    it.runtime == dev.terminal.runtime.session.EnvironmentRuntime.ROOTLESS &&
                        (it.storage.id == "legacy" || dev.terminal.runtime.session.SessionStorage.isMigratedLegacy(filesDir, it.sessionRuntime, it.storage.id))
                } else listOf(current)
            }
            selected.map { it.sessionRuntime to it.storage.id }
        }) {
            selected.forEach { current ->
                check(client.verifiedSessions(current).getOrThrow().none { it.state != dev.terminal.protocol.SessionStatus.EXITED }) {
                    "Close this environment's sessions before backup: ${current.name}"
                }
                val owner = environmentBackends[current.id] ?: if (current.storage.id == legacyStorageId(current.sessionRuntime))
                    rootlessBackends[current.sessionRuntime] else null
                val state = owner?.observeState()?.first() ?: RuntimeState.Stopped
                check(state !is RuntimeState.Failed && state !is RuntimeState.Preparing && state !is RuntimeState.Booting && state !is RuntimeState.Stopping) {
                    "Cannot verify a stable environment runtime state: ${current.name}"
                }
                if (current.runtime == dev.terminal.runtime.session.EnvironmentRuntime.ROOTLESS) {
                    check(state is RuntimeState.Stopped) { "Stop this environment before backup: ${current.name}" }
                    val rootless = owner as? RootlessDebianBackend
                    check(rootless?.isInstallationActive() != true) { "Environment installation is running" }
                    if (rootless != null) verifyRootlessOwnerIdle(rootless)
                    val root = dev.terminal.runtime.session.SessionStorage.root(filesDir.canonicalFile, current.sessionRuntime, current.storage.id)
                    check(!dev.terminal.runtime.rootless.RootlessNativeMigration.pending(root.parentFile.toPath())) {
                        "Recover interrupted storage migration before backup"
                    }
                }
            }
            val roots = selected.map { dev.terminal.runtime.session.SessionStorage.root(filesDir.canonicalFile, it.sessionRuntime, it.storage.id).toPath() } +
                if (workspace == dev.terminal.runtime.backup.BackupWorkspace.LEGACY_SHARED) listOf(java.io.File(filesDir.canonicalFile, "workspace").toPath()) else emptyList()
            val probe = dev.terminal.runtime.backup.EnvironmentWriterProbe(android.os.Process.myUid(), android.os.Process.myPid())
            val verify = { probe.verify(roots) }
            verify()
            work(verify)
        }
    }

    /** Preparation has no session/foreground lease after completion; launch starts the prepared owner. */
    private suspend fun installRootlessEnvironment(environment: Environment, client: UnifiedSessionRegistry) {
        check(environment.runtime == dev.terminal.runtime.session.EnvironmentRuntime.ROOTLESS) { "Only Rootless distributions use this installation operation" }
        preparationLocks.withStorage(environment.sessionRuntime, environment.storage.id) {
            environmentRegistry.transaction(storageDefaults()) { requireEnvironment(environment.id) }
            val owner = rootlessEnvironmentBackend(environment)
            client.deleteStorageIfIdle(environment.sessionRuntime, environment.storage.id) { release ->
                verifyRootlessOwnerIdle(owner)
                owner.stop(StopMode.GRACEFUL).getOrThrow()
                release()
                clearEnvironmentStart(environment.id)
                owner.prepare().getOrThrow()
            }
        }
    }

    private suspend fun removeEnvironmentSoftware(environment: Environment, client: UnifiedSessionRegistry, removeHome: Boolean) {
        check(environment.runtime != dev.terminal.runtime.session.EnvironmentRuntime.NATIVE) { "Native has no removable distribution image" }
        check(!removeHome || environment.runtime == dev.terminal.runtime.session.EnvironmentRuntime.ROOTLESS)
        preparationLocks.withAll {
            client.deleteStorageIfIdle(environment.sessionRuntime, environment.storage.id) { release ->
                environmentRegistry.transaction(storageDefaults()) {
                    removeSoftware(environment.id, removeHome) { current ->
                        kotlinx.coroutines.runBlocking {
                            removeEnvironmentSoftwareOwner(current, client, removeHome, release)
                        }
                    }
                }
            }
        }
    }

    /** Shared by software removal and full deletion; the manifest lock excludes late installs. */
    private suspend fun removeEnvironmentSoftwareOwner(environment: Environment, client: UnifiedSessionRegistry?,
        removeHome: Boolean, release: suspend () -> Unit) {
        if (environment.sessionRuntime == SessionRuntime.AVF) {
            checkUser(!RuntimeSetupCoordinator(applicationContext).isInstallationActive(environment.storage.id), R.string.l10n_rt_environment_remove_while_installing)
            check(environment.storage.id != "legacy") { "Legacy VM identity must be adopted before removing Debian" }
            val owner = environmentBackends[environment.id]
            if (owner != null) {
                val state = environmentRuntimeState(environment, client)
                check(state != null && (state is RuntimeState.Stopped || client?.isRegistered(environment.sessionRuntime, environment.storage.id) == true)) { "Cannot verify environment runtime state" }
                owner.stop(StopMode.GRACEFUL).getOrThrow()
            }
            val avf = owner ?: (applicationContext as? RuntimeBackendProvider)?.createAvfBackend(applicationContext)
            check(avf is dev.terminal.runtime.avf.AvfBackend) { "AVF removal requires a privileged runtime provider" }
            dev.terminal.runtime.image.AvfEnvironmentUpdater(avf).recover(
                dev.terminal.runtime.session.SessionStorage.root(filesDir, SessionRuntime.AVF, environment.storage.id).toPath(),
                requireNotNull(environment.runtimeMetadata.vmInstanceId))
            // The platform must prove the persisted VM stopped before either deletion path touches disks.
            avf.deleteStorage(environment.storage.id).getOrThrow()
            release()
        } else {
            val rootless = rootlessEnvironmentBackend(environment)
            verifyRootlessOwnerIdle(rootless)
            rootless.stop(StopMode.GRACEFUL).getOrThrow()
            release()
            rootless.remove(removeHome).getOrThrow()
        }
        clearEnvironmentStart(environment.id)
    }

    /** [confirmedProfiles]: linked profile IDs the user chose to delete with the Environment. */
    private suspend fun removeEnvironment(id: EnvironmentId, confirmedProfiles: Set<String> = emptySet()) {
        val client = ensureSessionRegistry()
        val environment = environmentRegistry.transaction(storageDefaults()) { requireEnvironment(id) }
        preparationLocks.withAll {
            if (environment.sessionRuntime == SessionRuntime.AVF) {
                checkUser(!RuntimeSetupCoordinator(applicationContext).isInstallationActive(environment.storage.id), R.string.l10n_rt_environment_remove_while_installing)
            }
            val state = environmentRuntimeState(environment, client)
            check(canVerifyPersistedAvfRemoval(environment, client) || hasNoAvfInstance(environment, client) ||
                state != null && state !is RuntimeState.Preparing && state !is RuntimeState.Booting && state !is RuntimeState.Stopping) {
                "Cannot verify environment runtime state"
            }
            val remove: suspend (suspend () -> Unit) -> Unit = { release ->
                environmentRegistry.transaction(storageDefaults()) {
                    // Hold the process-shared lock through the final reference check and removal.
                    delete(id, confirmedProfiles) { current ->
                        val oldWorkspace = java.io.File(dev.terminal.runtime.session.SessionStorage.root(filesDir.canonicalFile, current.sessionRuntime, current.storage.id), "workspace")
                        if (oldWorkspace.exists()) dev.terminal.runtime.backup.EnvironmentWriterProbe(android.os.Process.myUid(), android.os.Process.myPid()).verify(listOf(oldWorkspace.toPath()))
                        dev.terminal.runtime.storage.LegacyWorkspaces.preserveBeforeDelete(filesDir, current.storageKey)
                        kotlinx.coroutines.runBlocking {
                            if (hasNoAvfInstance(current, client) &&
                                !RuntimeSetupCoordinator(applicationContext).isInstallationActive(current.storage.id)) {
                                // Re-checked under the registry lock: no image, disk or VM instance exists.
                                release()
                                clearEnvironmentStart(id)
                            } else if (current.runtime != dev.terminal.runtime.session.EnvironmentRuntime.NATIVE) {
                                removeEnvironmentSoftwareOwner(current, client,
                                    removeHome = current.runtime == dev.terminal.runtime.session.EnvironmentRuntime.ROOTLESS, release = release)
                            } else {
                                val owner = environmentBackends[id]
                                val controller = (owner as? NativeBackend)?.sessionController()
                                check(controller?.list()?.getOrThrow().orEmpty().none { it.state != dev.terminal.protocol.SessionStatus.EXITED }) { "Environment has active sessions" }
                                owner?.stop(StopMode.GRACEFUL)?.getOrThrow()
                                release()
                                clearEnvironmentStart(id)
                            }
                        }
                    }
                    environmentBackends.remove(id)
                    avfOwnerObservers.remove(id)?.second?.cancel()
                    pendingAvfStopChecks.remove(id)
                    reconnectJobs.remove(id)?.second?.cancel()
                    avfConnectionIssues.remove(id)
                }
            }
            if (client != null) client.deleteStorageIfIdle(environment.sessionRuntime, environment.storage.id, remove)
            else {
                check(environmentBackends[id] == null) { "Cannot verify environment sessions" }
                remove {}
            }
            if (client != null) refreshSessions(client)
        }
        // Never invert preparation/environment locks against the shared-folder UI lock.
        sharedFolderManagement.withLock {
            sharedFolderJobs.revokeEnvironment(id)
            sharedFolders.disconnectEnvironment(id)
        }
    }

    /**
     * An interrupted old native-hardlink conversion (docs/ROOTLESS_MIGRATION.md) blocks every new
     * session. Recover it with its journal while all runtimes are idle, under the same exclusion
     * the conversion used, instead of asking for a settings action that no longer exists. Failure
     * (for example, a session is still open) leaves the journal for the next attempt.
     */
    private suspend fun recoverInterruptedRootlessMigration(registry: UnifiedSessionRegistry?) {
        val parent = java.io.File(filesDir, "rootless").toPath()
        val owners = rootlessBackends.mapValues { (_, backend) ->
            object : dev.terminal.runtime.rootless.InterruptedMigrationRecovery.Owner {
                override fun hasInterruptedMigration() = backend.hasInterruptedMigration()
                override suspend fun recover() = backend.recoverInterruptedMigration()
            }
        }
        val outcome = dev.terminal.runtime.rootless.InterruptedMigrationRecovery.run(
            pending = { dev.terminal.runtime.rootless.RootlessNativeMigration.pending(parent) }, owners = owners,
            exclusive = { runtime, recover ->
                preparationLocks.withAll {
                    if (registry != null) registry.migrateIfAllIdle(runtime, legacyStorageId(runtime), recover) else recover()
                }
            },
            recovered = { runtime ->
                // Recovery closed this backend's controller; the next launch must start it again.
                val backend = rootlessBackends.getValue(runtime)
                environmentBackends.filterValues { it === backend }.keys.forEach(::clearEnvironmentStart)
                Log.i(TAG, "Recovered interrupted Rootless migration runtime=${runtime.wireName}")
            },
            deferred = { Log.w(TAG, "Interrupted Rootless migration recovery deferred: ${it.logMessage()}") })
        when (outcome) {
            dev.terminal.runtime.rootless.InterruptedMigrationRecovery.Outcome.NONE -> Unit
            dev.terminal.runtime.rootless.InterruptedMigrationRecovery.Outcome.UNKNOWN_OWNER ->
                Log.w(TAG, "Interrupted Rootless migration has no recognizable owner; leaving it for inspection")
            else -> notifyRuntimeChoices()
        }
    }

    private fun legacyStorageId(runtime: SessionRuntime): String =
        dev.terminal.runtime.session.SessionStorage.migratedLegacyId(filesDir, runtime) ?: "legacy"

    /** Runs on service IO/default dispatchers. No UI lifetime owns or stops an environment. */
    private suspend fun migrateLegacyStorages(client: UnifiedSessionRegistry?) {
        preparationLocks.tryWithAll {
            val defaults = storageDefaults()
            for (runtime in SessionRuntime.entries) {
                try {
                    val pending = storageRegistry.transaction {
                        migratedLegacyId(runtime) == null &&
                            dev.terminal.runtime.session.StorageRegistry.Key(runtime, "legacy") in
                            (keys() + profiles(defaults).map { dev.terminal.runtime.session.StorageRegistry.Key(it.runtime, it.storageId) })
                    }
                    if (pending) {
                        val localOwner = environmentBackends[environmentForStorage(runtime, "legacy").id]
                        val localController = when (localOwner) {
                            is NativeBackend -> localOwner.sessionController()
                            is RootlessDebianBackend -> localOwner.sessionController()
                            else -> rootlessBackends[runtime]?.sessionController()
                        }
                        if (localController?.list()?.getOrThrow().orEmpty().any { it.state != dev.terminal.protocol.SessionStatus.EXITED }) continue
                        // An unattached persistent VM may still be running after host restart.
                        // Only its reachable PTY owner can prove that changing registration is safe.
                        if (runtime == SessionRuntime.AVF &&
                            (localOwner !is dev.terminal.runtime.avf.AvfBackend || client?.isRegistered(runtime) != true)) continue
                        val adopt = { environmentRegistry.transaction(defaults) { migrateLegacy(runtime).storageId } }
                        if (client != null) {
                            if (!client.adoptLegacyStorageIfIdle(runtime, adopt)) continue
                        } else adopt()
                    }
                    val id = legacyStorageId(runtime)
                    if (id != "legacy" && storageRegistry.transaction { dev.terminal.runtime.session.StorageRegistry.Key(runtime, id) in keys() }) {
                        val migrated = environmentForStorage(runtime, id)
                        if (migrated.runtimeMetadata.engine == null) rootlessBackends[runtime]?.let {
                            environmentBackends[migrated.id] = it
                            watchBackendState(migrated.id, it)
                        }
                    }
                } catch (failure: Exception) {
                    if (failure is kotlinx.coroutines.CancellationException) throw failure
                    Log.w(TAG, "Legacy storage migration deferred: ${runtime.wireName}", failure)
                }
            }
        }
    }

    /** Caller holds the resolved storage lease through registration and session creation. */
    private suspend fun ensureEnvironmentControllerLocked(spec: dev.terminal.runtime.session.SessionLaunchSpec,
        registry: UnifiedSessionRegistry, installationApproved: Boolean = false,
        imageProgress: (dev.terminal.runtime.image.AvfImageInstallPhase) -> Unit = {}): Boolean {
        val executionEnvironment = requireNotNull(spec.executionEnvironment)
        if (spec.runtime in rootlessBackends && !installationApproved &&
            !rootlessEnvironmentBackend(executionEnvironment).hasInstalledImage()) {
            userError(R.string.l10n_rt_environment_not_installed)
        }
        if (spec.runtime == SessionRuntime.AVF && installationApproved) {
            require(checkSelfPermission("android.permission.MANAGE_VIRTUAL_MACHINE") == android.content.pm.PackageManager.PERMISSION_GRANTED &&
                checkSelfPermission("android.permission.USE_CUSTOM_VIRTUAL_MACHINE") == android.content.pm.PackageManager.PERMISSION_GRANTED) {
                "AVF requires privileged custom VM access"
            }
            val imageRoot = dev.terminal.runtime.session.SessionStorage.root(filesDir, spec.runtime, spec.storageId).toPath()
            if (!dev.terminal.image.AvfImageVerifier.hasInstalledImage(imageRoot,
                    requireNotNull(executionEnvironment.distribution).avfDistribution)) {
                RuntimeSetupCoordinator(applicationContext).requestImageInstallation(spec.storageId)
            }
        }
        storageRegistry.transaction { validateConnection(dev.terminal.runtime.session.StorageRegistry.Key(spec.runtime, spec.storageId)) }
        environmentBackends[executionEnvironment.id]?.observeState()?.first()?.let { state ->
            if (state is RuntimeState.Stopped || state is RuntimeState.Failed) startedEnvironmentBackends.remove(executionEnvironment.id)
        }
        if (executionEnvironment.id in startedEnvironmentBackends && registry.isRegistered(spec.runtime, spec.storageId) && spec.storageId !in registry.disconnectedStorages(spec.runtime)) {
            if (spec.runtime == SessionRuntime.AVF) ensureAvfPackageIndexes(
                requireNotNull(environmentBackends[executionEnvironment.id]),
                dev.terminal.runtime.session.SessionStorage.root(filesDir, spec.runtime, spec.storageId).toPath(), imageProgress)
            return true
        }
        val key = executionEnvironment.id
        val previousStopCheck = pendingAvfStopChecks[key]
        val root = dev.terminal.runtime.session.SessionStorage.root(filesDir, spec.runtime, spec.storageId)
        val owner = environmentBackends.getOrPut(key) {
            when (spec.runtime) {
                SessionRuntime.NATIVE -> NativeBackend(applicationContext, root).also { native ->
                    native.configureUsbTooling({ id ->
                        usbBroker.register(id, SessionRuntime.NATIVE.wireName) +
                            dev.terminal.runtime.native.ApkNativeExecutableLoader(applicationContext)
                                .resolvePackagedExecutable("terminal-usb").getOrNull()?.let {
                                    mapOf("TERMINAL_USB_CLIENT" to it.absolutePath)
                                }.orEmpty()
                    }, usbBroker::unregister)
                }
                SessionRuntime.ROOTLESS, SessionRuntime.ROOTLESS_UBUNTU, SessionRuntime.ROOTLESS_ARCH ->
                    if (spec.storageId == legacyStorageId(spec.runtime)) legacyRootlessBackend(executionEnvironment)
                    else newRootlessEnvironmentBackend(executionEnvironment)
                SessionRuntime.AVF -> {
                    require(checkSelfPermission("android.permission.MANAGE_VIRTUAL_MACHINE") == android.content.pm.PackageManager.PERMISSION_GRANTED &&
                        checkSelfPermission("android.permission.USE_CUSTOM_VIRTUAL_MACHINE") == android.content.pm.PackageManager.PERMISSION_GRANTED) {
                        "AVF requires privileged custom VM access"
                    }
                    val provider = applicationContext as? RuntimeBackendProvider
                        ?: error("AVF system runtime provider is unavailable")
                    provider.createAvfBackend(applicationContext).also {
                        check(it is dev.terminal.runtime.avf.AvfBackend && environmentBackends.values.none { existing -> existing === it }) {
                            "AVF provider must create an independent backend for each storage"
                        }
                    }
                }
            }
        }
        watchBackendState(key, owner)
        if (owner is AvfBackend) observeAvfOwner(executionEnvironment, owner)
        if (spec.runtime == SessionRuntime.AVF && key !in startedEnvironmentBackends) {
            RuntimeSetupCoordinator(applicationContext).awaitInstalledImage(root.toPath(), spec.storageId)
            dev.terminal.runtime.image.AvfEnvironmentUpdater(owner as dev.terminal.runtime.avf.AvfBackend).recover(
                root.toPath(), requireNotNull(executionEnvironment.runtimeMetadata.vmInstanceId))
        }
        val preferences = getSharedPreferences(RUNTIME_SETTINGS, MODE_PRIVATE)
        var startedForInitialization = false
        if (key !in startedEnvironmentBackends) {
            owner.prepare(RuntimeConfig(
                instanceId = if (spec.runtime == SessionRuntime.AVF)
                    requireNotNull(executionEnvironment.runtimeMetadata.vmInstanceId) else spec.storageId,
                imageDirectory = root.path,
                imageDistribution = executionEnvironment.distribution?.avfDistribution?.id ?: "debian",
                memoryMib = if (spec.runtime != SessionRuntime.AVF) 2048 else android.app.ActivityManager.MemoryInfo().also {
                    getSystemService(android.app.ActivityManager::class.java).getMemoryInfo(it)
                }.let { dev.terminal.runtime.avf.AvfResourcePolicy.memoryMib(preferences.getInt(KEY_AVF_MEMORY, 0), it.totalMem, it.availMem) },
                cpuCount = dev.terminal.runtime.avf.AvfResourcePolicy.cpuTopology(preferences.getInt(KEY_AVF_CPU, 1)),
                protectedVm = preferences.getBoolean(KEY_AVF_PROTECTED, false),
                enableNetwork = preferences.getBoolean(KEY_AVF_NETWORK, true),
            )).getOrThrow()
            owner.start().getOrThrow()
            if (owner is AvfBackend) executionEnvironment.runtimeMetadata.vmInstanceId?.let { startedVmInstances[key] = it }
            if ((owner as? AvfBackend)?.startedNewVm == true) avfConnectionIssues.remove(key)
            startedEnvironmentBackends.add(key)
            startedForInitialization = spec.runtime == SessionRuntime.AVF &&
                dev.terminal.image.AvfPackageInitialization.isRequired(root.toPath()) &&
                dev.terminal.image.AvfPackageInitialization.completedAt(root.toPath()) == null
        }
        try { if (spec.runtime == SessionRuntime.AVF) ensureAvfPackageIndexes(owner, root.toPath(), imageProgress) }
        catch (failure: Exception) {
            if (startedForInitialization && (owner as? dev.terminal.runtime.avf.AvfBackend)?.startedNewVm == true) {
                withContext(kotlinx.coroutines.NonCancellable) {
                    runCatching { owner.stop(StopMode.GRACEFUL).getOrThrow(); clearEnvironmentStart(key) }
                        .exceptionOrNull()?.let(failure::addSuppressed)
                }
            }
            throw failure
        }
        val controller = when (owner) {
            is NativeBackend -> requireNotNull(owner.sessionController())
            is RootlessDebianBackend -> requireNotNull(owner.sessionController())
            else -> owner.connectSessionClient(spec.storageId, avfSessionNamespaces.get(key)).getOrThrow()
        }
        registry.register(executionEnvironment, controller)
        previousStopCheck?.let { pendingAvfStopChecks.remove(key, it) }
        observeAvfPorts(executionEnvironment, owner)
        return true
    }

    private fun hasReconnectWork() = reconnectNeeded(publishedSessions.runningCount,
        hostBackgroundOperationCount.get(), guestWorkEnvironments.isNotEmpty(), explicitlyStartedEnvironments.size)

    private fun resetPendingReconnectBackoff() {
        if (reconnectJobs.values.any { it.first.backedOff } || bridgeObservers.values.any { it.backedOff }) resetReconnectBackoff()
    }

    private fun resetReconnectBackoff() {
        reconnectJobs.values.forEach { it.first.reset() }
        bridgeObservers.values.forEach { it.resetBackoff() }
        updateReconnectWork()
    }

    private fun hasEnvironmentDemand(id: EnvironmentId): Boolean =
        id in explicitlyStartedEnvironments || id in liveAvfEnvironments ||
            id in guestWorkEnvironments || hostBackgroundOperationCount.get() > 0

    @Synchronized private fun updateReconnectWork() {
        portObservers.values.forEach { it.second.reconcile() }
        bridgeObservers.values.forEach { it.reconcile() }
        reconnectJobs.forEach { (id, work) ->
            if (!hasEnvironmentDemand(id) && !pendingAvfStopChecks.containsKey(id)) work.second.cancel()
        }
        scheduleGuestReconnect()
    }

    @Synchronized private fun scheduleGuestReconnect() {
        if (destroying) return
        val registry = sessionClient as? UnifiedSessionRegistry ?: return
        val environments = (registry.disconnectedStorages(SessionRuntime.AVF).map {
            environmentForStorage(SessionRuntime.AVF, it)
        } + pendingAvfStopChecks.values.map { it.environment }).distinctBy { it.id }
        for (environment in environments) {
            val id = environment.id
            if (reconnectJobs[id]?.second?.isActive == true ||
                (!hasEnvironmentDemand(id) && !pendingAvfStopChecks.containsKey(id))) continue
            val retry = ReconnectBackoff()
            val job = scope.launch(start = CoroutineStart.LAZY) {
                while (!destroying) {
                    val owner = environmentBackends[id] as? AvfBackend ?: break
                    val stopCheck = pendingAvfStopChecks[id]
                    if (stopCheck != null) {
                        try {
                            reconcileStoppedAvfOwner(environment, owner)
                            pendingAvfStopChecks.remove(id, stopCheck)
                        } catch (cancelled: CancellationException) { throw cancelled }
                        catch (error: Exception) {
                            ConnectionDiagnostics.record("vm.owner.reconcile.failed", id.value, error = error)
                            reportAvfIssue(environment, getString(R.string.l10n_rt_avf_status_unknown, environment.name), false)
                        }
                    }
                    if (hasEnvironmentDemand(id) && environment.storage.id in registry.disconnectedStorages(SessionRuntime.AVF)) {
                        reconnectAvfSessions(registry,
                            environmentForStorage = { environment },
                            connect = { owner.connectSessionClient(environment.storage.id, avfSessionNamespaces.get(id)).getOrNull() },
                            onConnected = {
                                // Successful LIST/ATTACH proves this owner is alive again.
                                if (stopCheck != null) pendingAvfStopChecks.remove(id, stopCheck)
                                if (avfConnectionIssues[id]?.requiresNewBoot == false) avfConnectionIssues.remove(id)
                            },
                            canReconnect = { hasEnvironmentDemand(id) },
                            withEnvironmentLease = { _, work ->
                                preparationLocks.withStorage(environment.sessionRuntime, environment.storage.id) { work() }
                            }, storageIds = listOf(environment.storage.id))
                    }
                    if (!pendingAvfStopChecks.containsKey(id) && (!hasEnvironmentDemand(id) ||
                            environment.storage.id !in registry.disconnectedStorages(SessionRuntime.AVF))) break
                    retry.awaitRetry { delay -> recordRuntime("session.reconnect.wait", details =
                        mapOf("environment" to id.value, "delay_ms" to delay.toString())) }
                }
                // Publish the already reconciled projection without querying other owners.
                sessionSnapshots.mutateAndRefresh(registry) { Result.success(Unit) }
            }
            val entry = retry to job
            reconnectJobs[id] = entry
            job.invokeOnCompletion {
                if (reconnectJobs.remove(id, entry)) scheduleGuestReconnect()
            }
            job.start()
        }
    }

    @Synchronized private fun observeAvfOwner(environment: Environment, owner: AvfBackend) {
        if (avfOwnerObservers[environment.id]?.first === owner) return
        avfOwnerObservers.remove(environment.id)?.second?.cancel()
        val job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            owner.observeEvents().collect { event ->
                try {
                    when (event) {
                        is AvfPlatformEvent.SharingUnavailable -> reportAvfIssue(environment,
                            getString(R.string.l10n_rt_avf_share_recovery_failed, environment.name), true)
                        AvfPlatformEvent.Stopped, is AvfPlatformEvent.Failed -> {
                            pendingAvfStopChecks[environment.id] = AvfStopCheck(environment)
                            reconnectJobs[environment.id]?.first?.reset()
                            scheduleGuestReconnect()
                        }
                    }
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (error: Exception) {
                    ConnectionDiagnostics.record("vm.owner.reconcile.failed", environment.id.value, error = error)
                    reportAvfIssue(environment, getString(R.string.l10n_rt_avf_status_unknown, environment.name), false)
                }
            }
        }
        avfOwnerObservers[environment.id] = owner to job
    }

    private fun reportAvfIssue(environment: Environment, message: String, requiresNewBoot: Boolean) {
        val issue = AvfConnectionIssue(message, requiresNewBoot)
        var changed = false
        avfConnectionIssues.compute(environment.id) { _, previous ->
            if (previous?.requiresNewBoot == true && !requiresNewBoot) previous
            else issue.also { changed = previous != issue }
        }
        if (changed) notifyOperationError(getString(R.string.l10n_rt_op_avf_connection), message)
    }

    private suspend fun reconcileStoppedAvfOwner(environment: Environment, owner: AvfBackend) {
        preparationLocks.withStorage(environment.sessionRuntime, environment.storage.id) {
            if (destroying || environmentBackends[environment.id] !== owner) return@withStorage
            val registry = sessionClient as? UnifiedSessionRegistry ?: return@withStorage
            if (environment.id !in startedEnvironmentBackends &&
                !registry.isRegistered(environment.sessionRuntime, environment.storage.id)) return@withStorage
            val activeIds = registry.cachedSessions().filter {
                registry.environmentOf(it.id) == environment.id && it.state != dev.terminal.protocol.SessionStatus.EXITED
            }.mapTo(mutableSetOf()) { it.id }
            val hadBackgroundWork = environment.id in explicitlyStartedEnvironments || environment.id in guestWorkEnvironments
            val removed = sessionSnapshots.mutateAndRefresh(registry) { runCatching {
                registry.forgetStoppedEnvironment(environment) {
                    owner.verifyStoppedInstance(requireNotNull(environment.runtimeMetadata.vmInstanceId)).getOrThrow()
                }
            } }.operation.getOrThrow()
            clearEnvironmentStart(environment.id)
            val lostCount = removed.count { it in activeIds }
            ConnectionDiagnostics.record("vm.owner.lost", environment.id.value, lostCount.toString())
            if (lostCount > 0 || hadBackgroundWork) reportAvfIssue(environment,
                if (lostCount > 0) resources.getQuantityString(R.plurals.l10n_rt_avf_vm_stopped_sessions, lostCount, environment.name, lostCount)
                else getString(R.string.l10n_rt_avf_vm_stopped, environment.name), true)
            updateWakeState()
            updateServiceLifetime()
            notifyRuntimeChoices()
        }
    }

    private fun capabilityOwner(environmentId: String): String {
        val environment = environmentRegistry.transaction(storageDefaults()) { requireEnvironment(EnvironmentId(environmentId)) }
        require(environment.sessionRuntime == SessionRuntime.AVF) { "Android guest capabilities require an AVF Environment" }
        return requireNotNull(environment.runtimeMetadata.vmInstanceId)
    }

    private fun observeAvfBridge(environment: Environment, owner: RuntimeBackend) {
        if (bridgeObservers.containsKey(environment.id)) return
        val instance = requireNotNull(environment.runtimeMetadata.vmInstanceId)
        val broker = AndroidCapabilityBroker(applicationContext, instance, capabilityGrants)
        startedVmInstances[environment.id] = instance
        bridgeObservers[environment.id] = AvfBridgeObserver(scope, environment.id.value, owner,
            canReconnect = { hasEnvironmentDemand(environment.id) },
            onWorkChanged = { active ->
                if (active) guestWorkEnvironments.add(environment.id) else guestWorkEnvironments.remove(environment.id)
                // Observer callbacks may hold their own lock. Reconcile other owners outside it.
                scope.launch { updateWakeState(); updateServiceLifetime() }
            },
            serve = { transport, work -> BridgeHostServer(broker) { event ->
                work(event == GuestWorkEvent.WORK_ACTIVE)
            }.serve(transport) })
    }

    private fun recordAvfSession(event: String, sessionId: String, code: String? = null,
        error: Throwable? = null, limited: Boolean = false, details: Map<String, String> = emptyMap()) {
        val registry = sessionClient as? UnifiedSessionRegistry ?: return
        if (registry.runtimeOf(sessionId) != SessionRuntime.AVF) return
        val fields = buildMap {
            registry.environmentOf(sessionId)?.let { put("environment", it.value) }
            registry.storageOf(sessionId)?.let { put("storage", it) }
            putAll(details)
        }
        if (limited) ConnectionDiagnostics.recordLimited(event, sessionId, code, error, fields)
        else ConnectionDiagnostics.record(event, sessionId, code, error, fields)
    }

    private fun recordRuntime(event: String, owner: String? = null, details: Map<String, String> = emptyMap()) {
        val fields = buildMap {
            put("running_sessions", publishedSessions.runningCount.toString())
            put("host_work", hostBackgroundOperationCount.get().toString())
            put("guest_work", guestWorkEnvironments.size.toString())
            put("started_environments", explicitlyStartedEnvironments.size.toString())
            runCatching {
                getSystemService(android.os.PowerManager::class.java)?.let { power ->
                    put("device_idle", power.isDeviceIdleMode.toString()); put("power_save", power.isPowerSaveMode.toString())
                    put("interactive", power.isInteractive.toString())
                    put("battery_exempt", power.isIgnoringBatteryOptimizations(packageName).toString())
                }
            }
            putAll(details)
        }
        ConnectionDiagnostics.record(event, owner, details = fields)
    }

    private fun notifyLocalServices() = synchronized(localServiceBroadcastLock) {
        val count = localServiceListeners.beginBroadcast()
        try { for (index in 0 until count) runCatching { localServiceListeners.getBroadcastItem(index).onServicesChanged() } }
        finally { localServiceListeners.finishBroadcast() }
    }

    @Synchronized private fun observeAvfPorts(environment: Environment, owner: RuntimeBackend) {
        if (destroying || environment.sessionRuntime != SessionRuntime.AVF || portObservers[environment.id]?.first === owner) return
        portObservers.remove(environment.id)?.second?.close()
        localServices.attach(environment.id.value, LocalhostPortForwarder(
            openGuestStream = { address, port -> owner.openGuestTcpForward(address, port) },
            connectionBudget = portConnectionBudget,
            listenerBudget = portListenerBudget,
            onFailure = { id, hostPort, listenerFailed -> localServices.forwardingFailure(environment.id.value, id, hostPort, listenerFailed) }))
        observeAvfBridge(environment, owner)
        val observer = dev.terminal.runtime.forwarding.AvfPortObserver(scope, environment.id.value, owner, localServices,
            canReconnect = { hasEnvironmentDemand(environment.id) }, changed = ::notifyLocalServices)
        portObservers[environment.id] = owner to observer
    }

    @Synchronized private fun closePortObservers() {
        portObservers.values.forEach { it.second.close() }
        portObservers.clear()
        localServices.close()
    }

    private suspend fun refreshSessions(client: SessionController) {
        collectTemporaryWorkspaces()
        sessionSnapshots.refresh(client)
            .onFailure { Log.w(TAG, "session.refresh failed cause=${it.javaClass.simpleName}: ${it.logMessage()}") }
    }

    private fun publishSessionSnapshot(snapshot: SessionSnapshot) {
        val json = snapshot.sessions.toJson(snapshot.explicitTitleIds, snapshot.initialTitles)
        val published = PublishedSessions(
            revision = snapshot.revision,
            json = json,
            runningCount = snapshot.sessions.count { it.state == dev.terminal.protocol.SessionStatus.RUNNING },
        )
        taskNotifications.running(snapshot.sessions.filter { it.state == dev.terminal.protocol.SessionStatus.RUNNING }
            .mapTo(mutableSetOf()) { it.id })
        publishedSessions = published
        val registry = sessionClient as? UnifiedSessionRegistry
        liveAvfEnvironments = snapshot.sessions.filter { it.state == dev.terminal.protocol.SessionStatus.RUNNING &&
            registry?.runtimeOf(it.id) == SessionRuntime.AVF }.mapNotNull { registry?.environmentOf(it.id) }.toSet()
        updateWakeState()
        updateServiceLifetime()
        Log.d(TAG, "session.snapshot revision=${published.revision} count=${snapshot.sessions.size}")
        broadcast { it.onSessionsChanged(published.revision, published.json) }
        stateChanged(ENVIRONMENT_TOPICS)
    }

    private fun sessionNotificationTitle(sessionId: String): String =
        kitty.title(sessionId) ?: getSharedPreferences("session-launches", MODE_PRIVATE).getString(sessionId, null)
            ?.let { runCatching { JSONObject(it).getString("name") }.getOrNull() }
            ?: SessionRuntime.fromSessionId(sessionId)?.wireName.orEmpty()

    /** The same metadata and callback cleanup applies to Close and execution-owner loss. */
    private fun forgetSessionMetadata(sessionId: String) {
        taskNotifications.forget(sessionId)
        getSharedPreferences("session-launches", MODE_PRIVATE).edit().remove(sessionId).apply()
        getSharedPreferences("session-launch-requests", MODE_PRIVATE).edit().remove(sessionId).apply()
        kitty.forget(sessionId)
        latestResizeRequests.forget(sessionId)
        terminalSinks.keys.filter { it.first == sessionId }.forEach { key ->
            terminalSinks.remove(key)?.close()
            terminalDeaths.remove(key)?.let { runCatching { key.second.unlinkToDeath(it, 0) } }
        }
        if (focusedSession == sessionId) focusedSession = null
        workspaces.move(sessionId, null)
    }

    private fun notifyTerminalOutput(sessionId: String, bytes: ByteArray, replay: Boolean) {
        synchronized(broadcastLock) {
            callbackTargets().forEach { (target, delivery) ->
                delivery.offerOutput(bytes, sessionId to replay) { target.onTerminalOutput(sessionId, it, replay) }
            }
        }
    }

    private fun notifyOperationError(operation: String, message: String) {
        broadcast { it.onOperationError(operation, message) }
    }

    private fun notifySessionTerminationFailed(sessionId: String, message: String) {
        broadcast { it.onSessionTerminationFailed(sessionId, message) }
    }

    private fun callbackTargets(): List<Pair<IRuntimeStateListener, BoundedCallbackQueue>> = synchronized(listenerLock) {
        val count = listeners.beginBroadcast()
        try { List(count) { listeners.getBroadcastItem(it) }.mapNotNull { target ->
            listenerDeliveries[target.asBinder()]?.let { target to it }
        } } finally { listeners.finishBroadcast() }
    }

    private fun observerCount() = terminalSinks.size + listenerDeliveries.size + changeDeliveries.size

    /** Runs on a coalescing flush, never under a producer's lock. */
    private fun publishStateChanges(topics: Int) {
        val targets = synchronized(listenerLock) {
            val count = changeListeners.beginBroadcast()
            try { List(count) { changeListeners.getBroadcastItem(it) to changeListeners.getBroadcastCookie(it) as Int } }
            finally { changeListeners.finishBroadcast() }
        }
        targets.forEach { (target, mask) ->
            val selected = topics and mask
            if (selected != 0) changeDeliveries[target.asBinder()]?.offer { target.onStateChanged(selected) }
        }
    }

    /** Backend state transitions (preparing, booting, ready, stopping, stopped) change the Environment projection. */
    private fun watchBackendState(id: EnvironmentId, owner: RuntimeBackend) {
        synchronized(backendStateWatchers) {
            if (destroying || backendStateWatchers[id]?.first === owner) return
            backendStateWatchers.remove(id)?.second?.cancel()
            backendStateWatchers.entries.removeAll { (environment, watcher) ->
                (environmentBackends[environment] !== watcher.first).also { stale -> if (stale) watcher.second.cancel() }
            }
            backendStateWatchers[id] = owner to scope.launch { owner.observeState().collect { stateChanged(ENVIRONMENT_TOPICS) } }
        }
    }

    private fun broadcast(action: (IRuntimeStateListener) -> Unit) {
        synchronized(broadcastLock) {
            callbackTargets().forEach { (target, delivery) -> delivery.offer { action(target) } }
        }
    }

    private fun terminalPalette(json: String): java.util.Properties {
        require(json.length <= 16_384) { "Palette exceeds limit" }
        val value = JSONObject(json)
        require(value.length() <= 259)
        return java.util.Properties().apply {
            value.keys().forEach { key ->
                require(key.length <= 32)
                val color = value.getString(key)
                require(color.length <= 32)
                setProperty(key, color)
            }
        }
    }

    private fun closeSessionClient() {
        sessionExitReconciler?.close()
        sessionExitReconciler = null
        orderedSessionInput.close()
        terminalDeaths.forEach { (key, death) -> runCatching { key.second.unlinkToDeath(death, 0) } }
        terminalDeaths.clear()
        terminalSinks.values.forEach { it.close() }
        terminalSinks.clear()
        kitty.clear()
        focusedSession = null
        reconnectJobs.values.forEach { it.second.cancel() }
        reconnectJobs.clear()
        pendingAvfStopChecks.clear()
        bridgeObservers.values.forEach { it.close() }
        bridgeObservers.clear()
        closePortObservers()
        val client = sessionClient
        sessionClient = null
        client?.close()
        guestWorkEnvironments.clear()
    }

    /** Localized text for the user; internal failures are logged and reported generically. */
    private fun Throwable.userMessage(): String = runtimeFailureText(this)
    /** Diagnostic text for logs only; never sent to the app. */
    private fun Throwable.logMessage(): String = message?.takeIf { it.isNotBlank() } ?: javaClass.simpleName

    @Synchronized private fun updateWakeState() {
        wakeController.update(wakePolicies.get(), environmentWorkState(
            hasWork = hasReconnectWork(), sessionWorkActive = taskNotifications.workActive(),
            guestReportedWorkActive = guestWorkEnvironments.isNotEmpty(),
            hostBackgroundWorkActive = hostBackgroundOperationCount.get() > 0))
        // One expiry job for unknown-shell leases, never a permanent polling loop.
        if (taskNotifications.nextExpiryMs() == null) {
            wakeExpiryJob?.cancel()
            wakeExpiryJob = null
        } else if (wakeExpiryJob?.isActive != true) {
            wakeExpiryJob = scope.launch {
                while (true) {
                    val wait = taskNotifications.nextExpiryMs() ?: break
                    delay(wait)
                    updateWakeState()
                }
            }
        }
    }

    private fun List<SessionDescriptor>.toJson(explicitTitleIds: Set<String> = emptySet(), initialTitles: Map<String, String> = emptyMap()): String = pendingAvfLaunches.project(JSONArray().apply {
        forEach { session -> put(JSONObject().apply {
            put("id", session.id)
            getSharedPreferences("session-launches", MODE_PRIVATE).getString(session.id, null)?.let {
                val spec = JSONObject(it)
                put("profileId", spec.getString("profileId"))
                put("launchSpec", spec)
            }
            getSharedPreferences("session-launch-requests", MODE_PRIVATE).getString(session.id, null)?.let {
                put("launchRequestId", it)
            }
            put("runtime", (sessionClient as? UnifiedSessionRegistry)?.runtimeOf(session.id)?.wireName
                ?: SessionRuntime.fromSessionId(session.id)?.wireName
                ?: error("Session has no runtime owner"))
            put("storageId", (sessionClient as? UnifiedSessionRegistry)?.storageOf(session.id) ?: "legacy")
            put("environmentId", (sessionClient as? UnifiedSessionRegistry)?.environmentOf(session.id)?.value ?: JSONObject.NULL)
            put("title", session.title)
            put("explicitTitle", session.id in explicitTitleIds)
            put("initialTitle", initialTitles[session.id] ?: session.title)
            put("command", session.command)
            put("cwd", session.cwd)
            put("rows", session.rows.toInt())
            put("cols", session.cols.toInt())
            put("state", session.state.name)
            if (session.state == dev.terminal.protocol.SessionStatus.EXITED) {
                put("exitCode", session.exitCode)
            }
        }) }
    }.toString())

    private fun rootlessStatusJson(rootlessBackend: RootlessDebianBackend, distribution: RootlessDistribution): JSONObject {
        val rootless = rootlessBackend.status()
        val progress = rootlessBackend.installProgress()
        return JSONObject().apply {
            put("hasData", rootlessBackend.hasSoftwareData())
            put("available", rootless is RootlessStatus.Ready)
            put("installed", rootlessBackend.hasInstalledImage())
            put("installable", rootlessBackend.canInstall())
            put("canCancel", rootlessBackend.canCancelInstallation())
            put("cancelling", rootlessBackend.isInstallationActive() && !rootlessBackend.canCancelInstallation())
            val cancelled = progress?.update?.phase == dev.terminal.runtime.rootless.RootlessPhase.CANCELLED
            put("state", if (cancelled) "CANCELLED" else when (rootless) {
                RootlessStatus.Checking -> "CHECKING"
                RootlessStatus.Ready -> "READY"
                is RootlessStatus.Error -> "ERROR"
                is RootlessStatus.SetupRequired -> "SETUP_REQUIRED"
                is RootlessStatus.EnvironmentRequired -> "ENVIRONMENT_REQUIRED"
            })
            put("detail", if (cancelled) progress!!.update.detail else when (rootless) {
                RootlessStatus.Checking -> progress?.update?.detail ?: getString(R.string.l10n_rt_status_checking, distribution.displayName)
                RootlessStatus.Ready -> getString(R.string.l10n_rt_status_ready, distribution.displayName)
                is RootlessStatus.Error -> rootless.reason
                is RootlessStatus.SetupRequired -> rootless.reason
                is RootlessStatus.EnvironmentRequired -> rootless.reason
            })
            if (rootless is RootlessStatus.Error) rootlessBackend.failureReportId()?.let { put("reportId", it) }
            if (progress != null) put("progress", JSONObject().apply {
                put("phase", progress.update.phase.name)
                put("label", progress.update.phase.displayName)
                put("detail", progress.update.detail)
                put("fraction", progress.update.fraction)
                put("completedBytes", progress.update.completedBytes)
                put("totalBytes", progress.update.totalBytes)
                put("startedAtElapsedMs", progress.startedAtElapsedMs)
                put("updatedAtElapsedMs", progress.updatedAtElapsedMs)
                put("finishedAtElapsedMs", progress.finishedAtElapsedMs)
            })
        }
    }

    private fun runtimeStatusJson(): String = JSONObject().apply {
        put(SessionRuntime.NATIVE.wireName, JSONObject().apply {
            put("available", true)
            put("detail", getString(R.string.l10n_rt_status_native_ready))
        })
        RootlessDistribution.entries.forEach { distribution ->
            put(distribution.runtime.wireName, rootlessStatusJson(rootlessBackends.getValue(distribution.runtime), distribution))
        }
        val avf = avfRuntimeAvailability(environmentBackends.values)
        put(SessionRuntime.AVF.wireName, JSONObject().apply {
            put("available", avf.available)
            put("detail", avf.detail)
        })
    }.toString()

    private fun runtimeUnavailableReason(runtime: SessionRuntime): String = when (runtime) {
        SessionRuntime.NATIVE -> getString(R.string.l10n_rt_unavailable_native)
        SessionRuntime.ROOTLESS, SessionRuntime.ROOTLESS_UBUNTU, SessionRuntime.ROOTLESS_ARCH -> when (val status = rootlessBackends.getValue(runtime).status()) {
            RootlessStatus.Checking -> getString(R.string.l10n_rt_unavailable_userspace_checking)
            RootlessStatus.Ready -> getString(R.string.l10n_rt_unavailable_userspace_ready)
            is RootlessStatus.Error -> status.reason
            is RootlessStatus.SetupRequired -> status.reason
            is RootlessStatus.EnvironmentRequired -> status.reason
        }
        SessionRuntime.AVF -> getString(R.string.l10n_rt_unavailable_avf)
    }

    private fun Int.toUShortDimension(): UShort {
        require(this in 1..UShort.MAX_VALUE.toInt()) { "Terminal dimensions must be between 1 and 65535" }
        return toUShort()
    }

    private fun updateServiceLifetime() {
        updateReconnectWork()
        scope.launch(Dispatchers.Main.immediate) {
            // Read current state here, not a captured snapshot from a worker thread.
            val keepAlive = hasReconnectWork()
            if (keepAlive) {
                if (!foreground) {
                    // Binding alone must not own a live PTY after the Activity detaches.
                    startService(Intent(this@VmRuntimeService, VmRuntimeService::class.java))
                    startForeground(NOTIFICATION_ID, notification())
                    lastNotificationContent = notificationContent()
                    foreground = true
                } else if (notificationUpdateJob?.isActive != true) {
                    // Coalesce bursts of snapshots/operation completion. Android
                    // otherwise drops updates when the enqueue rate is exceeded.
                    notificationUpdateJob = scope.launch(Dispatchers.Main.immediate) {
                        delay(500)
                        val content = notificationContent()
                        if (foreground && content != lastNotificationContent) {
                            getSystemService(NotificationManager::class.java)
                                .notify(NOTIFICATION_ID, notification())
                            lastNotificationContent = content
                        }
                    }
                }
            } else {
                notificationUpdateJob?.cancel()
                notificationUpdateJob = null
                lastNotificationContent = null
                stopForeground(STOP_FOREGROUND_REMOVE)
                foreground = false
                wakeController.release()
                // A visible bound UI can still create the next session. Once it
                // unbinds Android destroys this idle service normally.
                stopSelf()
            }
        }
    }

    private fun notificationContent(): Pair<Int, String> = publishedSessions.runningCount.let { count ->
        count to if (count > 0) "" else if (explicitlyStartedEnvironments.isNotEmpty())
            resources.getQuantityString(R.plurals.l10n_rt_notification_environments, explicitlyStartedEnvironments.size,
                explicitlyStartedEnvironments.size) else getString(R.string.l10n_rt_notification_working)
    }

    private fun createNotificationChannel() {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL_ID, getString(R.string.l10n_rt_notification_channel), NotificationManager.IMPORTANCE_LOW),
        )
    }

    private fun notification(): Notification {
        val launchIntent = packageManager.getLaunchIntentForPackage(packageName)
        val contentIntent = launchIntent?.let {
            PendingIntent.getActivity(
                this,
                0,
                it.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }
        return Notification.Builder(this, CHANNEL_ID)
        .setSmallIcon(R.drawable.ic_notification_terminal)
        .setContentTitle(
            if (publishedSessions.runningCount > 0) resources.getQuantityString(R.plurals.l10n_rt_notification_sessions,
                publishedSessions.runningCount, publishedSessions.runningCount)
            else if (explicitlyStartedEnvironments.isNotEmpty()) resources.getQuantityString(R.plurals.l10n_rt_notification_environments,
                explicitlyStartedEnvironments.size, explicitlyStartedEnvironments.size)
            else getString(R.string.l10n_rt_notification_working),
        )
        .setContentText(
            getString(if (publishedSessions.runningCount > 0) R.string.l10n_rt_notification_sessions_text
                else if (explicitlyStartedEnvironments.isNotEmpty()) R.string.l10n_rt_notification_environments_text
                else R.string.l10n_rt_notification_working_text),
        )
        .setOngoing(true)
        .setAutoCancel(false)
        .setDeleteIntent(PendingIntent.getService(
            this,
            2,
            Intent(this, VmRuntimeService::class.java).setAction(ACTION_RESTORE_SESSION_NOTIFICATION),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        ))
        .setOnlyAlertOnce(true)
        .setContentIntent(contentIntent)
        .apply {
            if (publishedSessions.runningCount > 0) {
                val terminateIntent = PendingIntent.getService(
                    this@VmRuntimeService,
                    1,
                    Intent(this@VmRuntimeService, VmRuntimeService::class.java)
                        .setAction(ACTION_TERMINATE_ALL_SESSIONS),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
                addAction(Notification.Action.Builder(
                    android.graphics.drawable.Icon.createWithResource(this@VmRuntimeService, android.R.drawable.ic_menu_close_clear_cancel),
                    getString(R.string.l10n_rt_notification_end_all),
                    terminateIntent,
                ).build())
            }
        }
        .build()
    }

    private companion object {
        const val TAG = "VmRuntimeService"
        const val ACTION_TERMINATE_ALL_SESSIONS = "dev.terminal.runtime.action.TERMINATE_ALL_SESSIONS"
        const val ACTION_RESTORE_SESSION_NOTIFICATION = "dev.terminal.runtime.action.RESTORE_SESSION_NOTIFICATION"
        const val CHANNEL_ID = "linux_runtime"
        const val NOTIFICATION_ID = 1001
        const val SIGKILL = 9
        const val RUNTIME_SETTINGS = "runtime-settings"
        const val KEY_AVF_MEMORY = "avf-memory-mib"
        const val KEY_AVF_CPU = "avf-cpu-count"
        const val KEY_AVF_PROTECTED = "avf-protected"
        const val KEY_AVF_NETWORK = "avf-network"
        const val KEY_NATIVE_TERM = "native-term"
        const val KEY_NATIVE_LOGIN = "native-login-shell"
        const val KEY_KITTY_REMOTE = "kitty-remote-control"
        const val KEY_KITTY_GRAPHICS = "kitty-graphics-compatibility"
        const val DEFAULT_TERMINAL_TYPE = "xterm-256color"
        const val ROOTLESS_SETUP_OPERATION = "ROOTLESS_SETUP"
        /** Environment projections derive install/busy state, so both topics change together. */
        const val ENVIRONMENT_TOPICS = IRuntimeChangeListener.TOPIC_ENVIRONMENTS or IRuntimeChangeListener.TOPIC_ENVIRONMENT_SOFTWARE
        const val ALL_CHANGE_TOPICS = ENVIRONMENT_TOPICS or IRuntimeChangeListener.TOPIC_BACKUP_JOBS
        val SUPPORTED_TERMINAL_TYPES = setOf("xterm-256color", "xterm", "screen-256color")
    }

    private data class PublishedSessions(
        val revision: Long,
        val json: String,
        val runningCount: Int,
    )
}

internal data class SessionResizeRequest(
    val sessionId: String,
    val rows: Int,
    val cols: Int,
    val sequence: Long,
)

/** Keeps stale asynchronous Binder resize calls from overriding the newest terminal geometry. */
internal class LatestSessionResizeRequests {
    private val sequence = AtomicLong()
    private val latest = ConcurrentHashMap<String, SessionResizeRequest>()

    fun record(sessionId: String, rows: Int, cols: Int): SessionResizeRequest =
        SessionResizeRequest(sessionId, rows, cols, sequence.incrementAndGet()).also {
            latest[sessionId] = it
        }

    fun isLatest(request: SessionResizeRequest): Boolean = latest[request.sessionId] == request

    fun forget(sessionId: String) {
        latest.remove(sessionId)
    }
}

internal fun environmentWorkState(
    hasWork: Boolean,
    sessionWorkActive: Boolean,
    guestReportedWorkActive: Boolean,
    hostBackgroundWorkActive: Boolean,
): RuntimeWakeController.GuestWorkState = when {
    !hasWork -> RuntimeWakeController.GuestWorkState.STOPPED
    hostBackgroundWorkActive || sessionWorkActive || guestReportedWorkActive -> RuntimeWakeController.GuestWorkState.ACTIVE
    else -> RuntimeWakeController.GuestWorkState.IDLE
}
