@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)
package dev.terminal.app

import dev.terminal.app.ui.TermLoadingIndicator
import dev.terminal.app.ui.settingsItemColor
import dev.terminal.app.ui.SettingsChevron
import kotlinx.coroutines.launch
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModel
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.text.format.Formatter
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CornerSize
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.shrinkHorizontally
import dev.terminal.app.ui.DestructiveConfirmDialog
import dev.terminal.app.ui.ProfileIcon
import dev.terminal.app.ui.FloatingToolbarAction
import dev.terminal.app.ui.FloatingToolbarShadow
import dev.terminal.app.ui.FloatingToolbarSeparator
import dev.terminal.app.ui.LocalPageSnackbar
import dev.terminal.app.ui.SettingsDescription
import dev.terminal.app.ui.SettingsOperationError
import dev.terminal.app.ui.SettingsPageScaffold
import dev.terminal.app.ui.LocalSettingsToolbarInset
import dev.terminal.app.ui.scrollViewport
import dev.terminal.app.ui.SettingsSectionTitle
import dev.terminal.app.ui.SettingsTextEntryDialog
import dev.terminal.app.ui.SettingsValueListItem
import dev.terminal.app.ui.TerminalActivity
import dev.terminal.app.ui.copyToClipboard
import dev.terminal.app.ui.requireRuntime
import dev.terminal.app.ui.runtimeResultMessage
import dev.terminal.app.ui.userFacingMessage
import dev.terminal.app.ui.SettingsItemSpacing
import dev.terminal.app.ui.settingsItemSurface
import dev.terminal.app.ui.terminalSettingsListItemColors
import dev.terminal.app.ui.terminalListItemShapes
import dev.terminal.app.ui.settingsValueMaxLines
import androidx.compose.ui.text.style.TextOverflow
import dev.terminal.runtime.ipc.IRuntimeChangeListener
import dev.terminal.runtime.ipc.IRuntimeService
import dev.terminal.runtime.session.StorageRegistry
import dev.terminal.runtime.session.Environment
import dev.terminal.runtime.session.EnvironmentId
import dev.terminal.runtime.session.EnvironmentRuntime
import dev.terminal.runtime.session.EnvironmentDistribution
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale

private val storageSizeUnit = Regex("(?<![\\p{L}])[kmgtpe]?b(?![\\p{L}])", RegexOption.IGNORE_CASE)

internal data class EnvironmentItem(val environment: Environment, val bytes: Long?,
    val profiles: List<Pair<String, String>>, val sessions: List<Pair<String, String>>,
    val runtimeState: String, val canDelete: Boolean, val incomplete: Boolean = false, val migratedLegacy: Boolean = false) {
    val runtime get() = environment.sessionRuntime.wireName
    val id get() = environment.id.value
    val storageId get() = environment.storage.id
    val name get() = environment.name
    val key get() = id
    val used get() = profiles.isNotEmpty() || sessions.isNotEmpty()
    val canStop get() = sessions.isEmpty() && runtimeState in setOf("READY", "ACTIVE")
    val canStart get() = runtimeState in setOf("STOPPED", "UNKNOWN")
    companion object {
        fun parse(encoded: String): List<EnvironmentItem> = JSONArray(encoded).let { array ->
            List(array.length()) { index -> array.getJSONObject(index).let { row ->
                fun names(field: String, title: String) = row.getJSONArray(field).let { entries ->
                    List(entries.length()) { i -> entries.getJSONObject(i).let { it.getString("id") to it.getString(title) } }
                }
                EnvironmentItem(Environment.fromJson(row), if (row.isNull("bytes")) null else row.getLong("bytes"),
                    names("profiles", "name"), names("sessions", "title"), row.getString("runtimeState"), row.getBoolean("canDelete"), row.optBoolean("incomplete"), row.optBoolean("migratedLegacy"))
            } }
        }
    }
}

/** Why an environment name draft cannot be saved, or null when it can. */
internal enum class EnvironmentNameProblem { Empty, TooLong, ControlCharacter }

internal fun environmentNameProblem(value: String, maxLength: Int = StorageRegistry.MAX_NAME_LENGTH): EnvironmentNameProblem? = when {
    value.isBlank() -> EnvironmentNameProblem.Empty
    value.any(Char::isISOControl) -> EnvironmentNameProblem.ControlCharacter
    value.trim().length > maxLength -> EnvironmentNameProblem.TooLong
    else -> null
}

/** A session's visible name: its title, never its internal ID. */
internal fun environmentSessionTitle(title: String, untitled: String): String = title.trim().ifEmpty { untitled }

/**
 * The last environment list this app read. Reading it crosses into the runtime process, which
 * resolves every environment's state and can take a second or more, so screens show this copy at
 * once and replace it when the fresh list arrives. It holds only what the list already shows and
 * stays in the app's private cache directory.
 */
internal object EnvironmentListCache {
    private const val FILE = "environment-list.json"
    /** A list read this recently (e.g. by the list screen just before its detail opens) is acted on directly. */
    const val CURRENT_FOR_MS = 15_000L
    @Volatile private var memory: String? = null
    @Volatile private var readAt = 0L

    /** The copy already in memory; safe on the main thread. */
    fun cached(): String? = memory

    /** True when the memory copy came from the runtime within [CURRENT_FOR_MS]. */
    fun current(now: Long = android.os.SystemClock.elapsedRealtime()): Boolean =
        memory != null && readAt != 0L && now - readAt in 0..CURRENT_FOR_MS

    /** Marks the copy as no longer current, after a change this app made elsewhere. */
    fun invalidate() { readAt = 0L }

    /** The memory copy or, after a process restart, the disk copy. Call off the main thread. */
    fun load(context: Context): String? = memory ?: runCatching {
        File(context.cacheDir, FILE).takeIf(File::isFile)?.readText()
    }.getOrNull()?.also { memory = it }

    /** Call off the main thread. A failed write only loses the instant display next time. */
    fun store(context: Context, encoded: String) {
        readAt = android.os.SystemClock.elapsedRealtime()
        if (memory == encoded) return
        memory = encoded
        runCatching {
            val staging = File.createTempFile(".environment-list-", ".part", context.cacheDir)
            try {
                staging.writeText(encoded)
                if (!staging.renameTo(File(context.cacheDir, FILE))) staging.delete()
            } finally {
                if (staging.exists()) staging.delete()
            }
        }
    }
}

@Composable private fun environmentRuntimeTitle(environment: Environment): String =
    stringResource(dev.terminal.app.ui.environmentRuntimeTitleResource(environment.runtime, environment.runtimeMetadata.engine,
        dev.terminal.runtime.rootless.RootlessEnginePolicy.deviceDefaultEngine))

@Composable internal fun environmentDescription(environment: Environment): String {
    val runtime = environmentRuntimeTitle(environment)
    val distribution = environment.distribution?.let { stringResource(when (it) {
        EnvironmentDistribution.DEBIAN -> R.string.runtime_debian_title
        EnvironmentDistribution.UBUNTU -> R.string.runtime_ubuntu_title
        EnvironmentDistribution.ARCH -> R.string.runtime_arch_title
    }) }
    return listOfNotNull(runtime, distribution).joinToString(" · ")
}

@Composable private fun environmentState(state: String): String = stringResource(when (state) {
    "STOPPED" -> R.string.environment_stopped
    "ACTIVE" -> R.string.environment_active
    "READY" -> R.string.environment_ready
    "PREPARING", "BOOTING", "STOPPING" -> R.string.environment_preparing
    else -> R.string.environment_unknown
})

class EnvironmentActivity : EnvironmentScreenActivity()

/** Environment presentation and service operations; each screen owns its Activity lifecycle. */
abstract class EnvironmentScreenActivity : TerminalActivity() {
    protected open val titleResource: Int get() = R.string.storage_title
    protected open fun selectedEnvironment(): EnvironmentId? = null
    private var runtime by mutableStateOf<IRuntimeService?>(null)
    private var imageInstallations by mutableStateOf(emptyList<dev.terminal.runtime.image.AvfImageInstallSnapshot>())
    private var installingImage by mutableStateOf<EnvironmentItem?>(null)
    // Refresh requests: runtime change notifications (the first follows each registration in
    // onStart), local operations and image-work transitions. Conflated and read by one consumer
    // each, so at most one snapshot read is in flight and one more is pending per screen.
    private val environmentRefreshes = Channel<Unit>(Channel.CONFLATED)
    private val softwareRefreshes = Channel<Unit>(Channel.CONFLATED)
    // True after the binding failed or the runtime process went away, until it connects again.
    private var runtimeUnavailable by mutableStateOf(false)
    @Suppress("unused") private val runtimeBinding = RuntimeServiceBinding(this,
        onConnected = {
            runtime = it
            runtimeUnavailable = false
            // Read now instead of waiting for the change listener's first notification.
            environmentRefreshes.trySend(Unit)
            softwareRefreshes.trySend(Unit)
        },
        onDisconnected = { runtime = null; runtimeUnavailable = true },
        onBindFailed = { runtimeUnavailable = true },
        changeTopics = IRuntimeChangeListener.TOPIC_ENVIRONMENTS or IRuntimeChangeListener.TOPIC_ENVIRONMENT_SOFTWARE,
        onRuntimeChanged = { topics ->
            if (topics and IRuntimeChangeListener.TOPIC_ENVIRONMENTS != 0) environmentRefreshes.trySend(Unit)
            if (topics and IRuntimeChangeListener.TOPIC_ENVIRONMENT_SOFTWARE != 0) softwareRefreshes.trySend(Unit)
        })
    private var storagePermissionGranted by mutableStateOf(false)
    override fun onResume() {
        super.onResume()
        storagePermissionGranted = android.os.Environment.isExternalStorageManager()
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        dev.terminal.runtime.image.AvfImageInstallMonitor(this).observe(this) { imageInstallations = it }
        val selected = try {
            selectedEnvironment()?.value
        } catch (_: IllegalArgumentException) {
            finish()
            return
        } catch (_: IllegalStateException) {
            finish()
            return
        }
        compose { EnvironmentScreen(selected) }
    }

    @Composable private fun EnvironmentScreen(selected: String?) {
        var selectedKey by remember { mutableStateOf(selected) }
        val listOrder = remember { SettingsListOrder(this, SettingsListOrder.ENVIRONMENTS) }
        // The last list this app read is shown at once; actions wait for this screen's own read.
        var entries by remember { mutableStateOf(EnvironmentListCache.cached()?.let { cached ->
            runCatching { listOrder.apply(EnvironmentItem.parse(cached)) { it.id } }.getOrNull()
        }) }
        // A copy read seconds ago (the list screen before this detail) is acted on directly.
        // A detail whose environment is not in that copy (just created elsewhere) waits for its own read.
        var fresh by remember { mutableStateOf(entries != null && EnvironmentListCache.current() &&
            (selected == null || entries?.any { it.key == selected } == true)) }
        var loadError by remember { mutableStateOf<String?>(null) }
        var confirmDeleteId by rememberSaveable { mutableStateOf<String?>(null) }
        // Delete and environment operations run in a ViewModel: a rotation neither re-sends them nor
        // loses their result, and their dialogs stay in progress until the result arrives.
        val mutations = remember { ViewModelProvider(this@EnvironmentScreenActivity)[EnvironmentMutations::class.java] }
        val deleting = mutations.deletingId
        var editingName by rememberSaveable { mutableStateOf(false) }
        val operating = mutations.operating
        var cancellingInstallation by remember { mutableStateOf<EnvironmentItem?>(null) }
        var software by remember { mutableStateOf<JSONObject?>(null) }
        // A failed software status read, shown in the software section with Retry.
        var softwareError by remember { mutableStateOf<String?>(null) }
        var removeSoftwareTargetId by rememberSaveable { mutableStateOf<String?>(null) }
        var installRootlessTargetId by rememberSaveable { mutableStateOf<String?>(null) }
        var removeHome by rememberSaveable { mutableStateOf(false) }
        var deleteProfiles by rememberSaveable { mutableStateOf(false) }
        var imageInstallTargetId by rememberSaveable { mutableStateOf<String?>(null) }
        val imageInstallTarget = entries?.firstOrNull { it.id == imageInstallTargetId }
        var requestImageConfirmation by rememberSaveable { mutableStateOf(intent.getBooleanExtra(ProfileEditActivity.EXTRA_CONFIRM_IMAGE_INSTALL, false)) }
        var renaming by remember { mutableStateOf<Pair<EnvironmentItem, String>?>(null) }
        var changingStorageAccess by remember { mutableStateOf<Pair<EnvironmentItem, Boolean>?>(null) }
        // A transient operation failure, shown once on the page snackbar.
        var error by remember { mutableStateOf<String?>(null) }
        var revision by remember { mutableIntStateOf(0) }
        val measurement = remember { Semaphore(1) }
        val scrollState = rememberLazyListState()
        var editing by rememberSaveable { mutableStateOf(false) }
        // Browsing keeps rows lazy so sizes are measured per visible row; reordering needs the whole
        // group measured. The reorder list stays mounted while its handles slide back out, and shows
        // the sizes the lazy rows already measured instead of measuring every row again.
        var reorderMounted by rememberSaveable { mutableStateOf(editing) }
        val sizeLabels = remember { mutableStateMapOf<String, String>() }
        LaunchedEffect(editing) {
            if (editing) reorderMounted = true
            else if (reorderMounted) {
                // Follow the system animation scale, as the reorder list's own motion does.
                val scale = coroutineContext[MotionDurationScale]?.scaleFactor ?: 1f
                delay((EDIT_MODE_EXIT_MILLIS * scale).toLong())
                reorderMounted = false
            }
        }
        var viewport by remember { mutableStateOf<Rect?>(null) }
        // AVF image work runs in WorkManager in this process; the runtime cannot report its transitions.
        val imageInstallKey = imageInstallations.map { it.workId to it.state }
        LaunchedEffect(revision, imageInstallKey) {
            environmentRefreshes.trySend(Unit)
            softwareRefreshes.trySend(Unit)
        }
        LaunchedEffect(Unit) {
            // After a process restart the memory copy is empty; the disk copy still beats waiting.
            if (entries != null) return@LaunchedEffect
            val cached = withContext(Dispatchers.IO) { EnvironmentListCache.load(applicationContext) } ?: return@LaunchedEffect
            if (!fresh && entries == null) runCatching { EnvironmentItem.parse(cached) }
                .onSuccess { rows -> entries = listOrder.apply(rows) { it.id } }
        }
        LaunchedEffect(Unit) {
            for (request in environmentRefreshes) {
                val service = runtime ?: continue
                runStorageOperation { withContext(Dispatchers.IO) {
                    val encoded = service.environmentsJson
                    EnvironmentItem.parse(encoded).also { EnvironmentListCache.store(applicationContext, encoded) }
                } }.onSuccess { rows ->
                    entries = listOrder.apply(rows) { it.id }
                    fresh = true
                    loadError = null
                }.onFailure { loadError = userFacingMessage(it, R.string.env_load_failed) }
            }
        }
        LaunchedEffect(installingImage) {
            val row = installingImage ?: return@LaunchedEffect
            runStorageOperation { withContext(Dispatchers.IO) {
                dev.terminal.runtime.image.RuntimeSetupCoordinator(applicationContext).requestImageInstallation(row.storageId)
            } }.onSuccess { revision++ }.onFailure { error = userFacingMessage(it, R.string.env_image_install_failed) }
            installingImage = null
        }
        LaunchedEffect(mutations.deleteResult) {
            val result = mutations.deleteResult ?: return@LaunchedEffect
            mutations.deleteResult = null
            val message = runtimeResultMessage(result, R.string.env_delete_failed)
            if (message == null) {
                EnvironmentListCache.invalidate()
                // Deleted profiles may have been the last users of an imported SSH key.
                withContext(Dispatchers.IO) { SshKeyCleanup.run(applicationContext) }
                finish()
            } else {
                // The dialog stayed open with progress; a failure closes it and shows the reason.
                confirmDeleteId = null
                error = message
            }
        }
        LaunchedEffect(renaming) {
            val (row, value) = renaming ?: return@LaunchedEffect
            val result = runStorageOperation { withContext(Dispatchers.IO) { requireRuntime(runtime).renameEnvironment(row.id, value) } }
            val message = runtimeResultMessage(result, R.string.env_rename_failed)
            if (message == null) {
                entries = entries?.map { if (it.key == row.key) it.copy(environment = it.environment.copy(name = value.trim())) else it }
                revision++
            } else error = message
            renaming = null
        }
        LaunchedEffect(changingStorageAccess) {
            val (row, enabled) = changingStorageAccess ?: return@LaunchedEffect
            val result = runStorageOperation { withContext(Dispatchers.IO) {
                requireRuntime(runtime).setEnvironmentInternalStorageAccess(row.id, enabled)
            } }
            val message = runtimeResultMessage(result, R.string.env_storage_access_failed)
            if (message == null) {
                entries = entries?.map { if (it.key == row.key) it.copy(environment = it.environment.copy(internalStorageAccess = enabled)) else it }
                revision++
            } else error = message
            changingStorageAccess = null
        }
        LaunchedEffect(mutations.operationResult) {
            val (operation, result) = mutations.operationResult ?: return@LaunchedEffect
            mutations.operationResult = null
            val message = runtimeResultMessage(result, R.string.env_operation_failed)
            if (message == null) revision++ else error = message
            // The removal dialog stays open with progress until its operation ends.
            if (operation.startsWith("REMOVE_SOFTWARE")) removeSoftwareTargetId = null
        }
        LaunchedEffect(cancellingInstallation) {
            val row = cancellingInstallation ?: return@LaunchedEffect
            runStorageOperation { withContext(Dispatchers.IO) {
                requireRuntime(runtime).cancelRootlessInstallation(row.runtime, row.storageId)
            } }.onSuccess { revision++ }.onFailure { error = userFacingMessage(it, R.string.env_cancel_install_failed) }
            cancellingInstallation = null
        }
        val detail = entries?.firstOrNull { it.key == selectedKey }
        val currentDetail by rememberUpdatedState(detail)
        LaunchedEffect(detail?.id) {
            // Keep the current status while refreshing the same Environment; never show another's.
            if (software?.optString("environmentId") != detail?.id) {
                software = null
                softwareError = null
            }
            softwareRefreshes.trySend(Unit)
        }
        LaunchedEffect(Unit) {
            for (request in softwareRefreshes) {
                val service = runtime ?: continue
                val row = currentDetail?.takeUnless { it.environment.runtime == EnvironmentRuntime.NATIVE } ?: continue
                runStorageOperation { withContext(Dispatchers.IO) { JSONObject(service.getEnvironmentSoftwareJson(row.id)) } }
                    .onSuccess { status -> if (currentDetail?.id == row.id) { software = status; softwareError = null } }
                    // Keep the last status of this environment; say why it may be out of date.
                    .onFailure { if (currentDetail?.id == row.id) softwareError = userFacingMessage(it, R.string.env_operation_failed) }
            }
        }
        val softwareBusy = software?.optBoolean("busy") == true
        LaunchedEffect(detail?.id, requestImageConfirmation) {
            if (requestImageConfirmation && detail != null) {
                imageInstallTargetId = detail.id
                requestImageConfirmation = false
            }
        }
        // Actions act on this screen's own read, never on the cached copy shown before it.
        val ready = runtime != null && fresh
        val loadProblem = loadError ?: if (runtimeUnavailable && !fresh) stringResource(R.string.runtime_disconnected) else null
        val detailStarting = detail != null && detail.environment.runtime == EnvironmentRuntime.AVF &&
            ((operating?.first == detail.id && operating.second == "START") ||
                detail.runtimeState in setOf("PREPARING", "BOOTING"))
        // Rename, run and delete wait for any other change to this Environment to finish.
        val detailActionsEnabled = ready && renaming == null && deleting == null && operating == null && !softwareBusy && !detailStarting
        SettingsPageScaffold(stringResource(titleResource), { finish() },
            floatingActionButtonPosition = if (selectedKey == null) FabPosition.End else FabPosition.Center,
            snackbarMessage = error, onSnackbarMessageShown = { error = null },
            floatingActionButton = {
                if (selectedKey == null && !entries.isNullOrEmpty()) SettingsEditFab(editing, { editing = it })
                detail?.let { row ->
                    EnvironmentActions(
                        enabled = detailActionsEnabled,
                        canStart = row.canStart, canStop = row.canStop, starting = detailStarting,
                        onStart = { mutations.operate(runtime, row.id, "START") }, onStop = { mutations.operate(runtime, row.id, "STOP") },
                        canDelete = row.canDelete,
                        onDelete = { deleteProfiles = false; confirmDeleteId = row.id },
                    )
                }
            }) { padding ->
            // Scrolled content reserves the floating toolbar or FAB so rows stay visible around it.
            LazyColumn(Modifier.fillMaxSize().padding(padding.scrollViewport()).onGloballyPositioned { viewport = it.boundsInRoot() },
                state = scrollState,
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 16.dp + LocalSettingsToolbarInset.current)) {
                item(key = "description") {
                    SettingsDescription(stringResource(if (selectedKey == null && editing) R.string.environments_edit_summary else R.string.storage_summary))
                }
                // Reading the list failed: say why and offer Retry. Any cached rows stay below.
                loadProblem?.let { message -> item(key = "load-error") {
                    EnvironmentLoadError(message, onRetry = {
                        loadError = null
                        if (runtime == null) recreate() else environmentRefreshes.trySend(Unit)
                    })
                } }
                if (selectedKey == null) item(key = "backup-restore") {
                    EnvironmentSection(R.string.backup_title) {
                        ListItem(onClick = {
                            startActivity(Intent(this@EnvironmentScreenActivity, EnvironmentBackupActivity::class.java))
                        }, supportingContent = { Text(stringResource(R.string.backup_import_summary)) },
                            trailingContent = { EnvironmentChevron() }, verticalAlignment = Alignment.CenterVertically,
                            shapes = terminalListItemShapes(), colors = terminalSettingsListItemColors(),
                            modifier = Modifier.fillMaxWidth()) {
                            Text(stringResource(R.string.backup_import))
                        }
                    }
                }
                // Only shown until a list exists: a cached copy is replaced in place, without a spinner.
                val waiting = entries == null || (selectedKey != null && detail == null && !fresh)
                if (waiting && loadProblem == null) item(key = "loading") {
                    EnvironmentSection(R.string.storage_title) {
                        ListItem(modifier = Modifier.settingsItemSurface(), colors = terminalSettingsListItemColors(),
                            leadingContent = { TermLoadingIndicator(Modifier.size(32.dp)) },
                            verticalAlignment = Alignment.CenterVertically) {
                            Text(stringResource(R.string.storage_loading))
                        }
                    }
                }
                if (selectedKey != null && fresh && detail == null) item(key = "missing") {
                    EnvironmentSection(R.string.storage_title) { EnvironmentEmpty(R.string.storage_missing) }
                } else if (detail != null) {
                    item(key = "information") { EnvironmentSection(R.string.storage_information) {
                        EnvironmentNameRow(detail.name ?: stringResource(R.string.profile_not_set), enabled = detailActionsEnabled,
                            onClick = { editingName = true })
                        EnvironmentInfoRow(R.string.profile_runtime, environmentDescription(detail.environment))
                        EnvironmentInfoRow(R.string.environment_runtime_state, environmentState(detail.runtimeState))
                        EnvironmentCopyableRow(R.string.storage_id, detail.id)
                        EnvironmentInfoRow(R.string.storage_size, environmentSize(detail, runtime, measurement, fresh, revision))
                        EnvironmentInfoRow(R.string.storage_profile_count, pluralStringResource(R.plurals.storage_count_value, detail.profiles.size, detail.profiles.size))
                        EnvironmentInfoRow(R.string.storage_session_count, pluralStringResource(R.plurals.storage_count_value, detail.sessions.size, detail.sessions.size))
                        detail.environment.runtimeMetadata.vmInstanceId?.let { instance ->
                            EnvironmentCopyableRow(R.string.environment_vm_identity, "droid-$instance")
                            EnvironmentInfoRow(R.string.environment_disks, "system.img · home.img · config.img")
                        }
                    } }
                    if (detail.environment.runtime != EnvironmentRuntime.AVF) item(key = "permissions") {
                        EnvironmentSection(R.string.environment_permissions) {
                            EnvironmentStorageAccessSettings(detail.environment.runtime, detail.environment.internalStorageAccess,
                                storagePermissionGranted, ready && changingStorageAccess == null && operating == null && deleting == null,
                                onChange = { changingStorageAccess = detail to it },
                                onOpenSettings = { openInternalStorageSettings(this@EnvironmentScreenActivity) })
                        }
                    }
                    if (detail.environment.runtime != EnvironmentRuntime.AVF) item(key = "backup") {
                        EnvironmentSection(R.string.backup_title) {
                            EnvironmentActionSetting(R.string.backup_create, icon = null,
                                enabled = ready && operating == null && deleting == null,
                                supporting = R.string.backup_summary) {
                                startActivity(EnvironmentBackupActivity.createIntent(this@EnvironmentScreenActivity, detail.id))
                            }
                        }
                    }
                    item(key = "profiles") {
                        EnvironmentSection(R.string.storage_profiles) {
                            if (detail.profiles.isEmpty()) EnvironmentEmpty()
                            detail.profiles.forEach { profile ->
                                ListItem(onClick = { startActivity(Intent(this@EnvironmentScreenActivity, ProfileEditActivity::class.java).putExtra("profileId", profile.first)) },
                                    leadingContent = { ProfileIcon("auto", detail.runtime) },
                                    trailingContent = { EnvironmentChevron() }, verticalAlignment = Alignment.CenterVertically,
                                    colors = terminalSettingsListItemColors(),
                                    shapes = terminalListItemShapes(), modifier = Modifier.fillMaxWidth()) { Text(profile.second) }
                            }
                        }
                    }
                    if (detail.sessions.isNotEmpty()) item(key = "sessions") {
                        EnvironmentSection(R.string.storage_sessions) {
                            val untitled = stringResource(R.string.env_session_untitled)
                            detail.sessions.forEach { session ->
                                ListItem(modifier = Modifier.settingsItemSurface(), colors = terminalSettingsListItemColors(),
                                    verticalAlignment = Alignment.CenterVertically) { Text(environmentSessionTitle(session.second, untitled)) }
                            }
                        }
                    }
                    if (detail.environment.runtime == EnvironmentRuntime.ROOTLESS) item(key = "rootless-software") {
                        Column(Modifier.fillMaxWidth()) {
                            RootlessEnvironmentSoftwareSetting(software, ready && operating == null && deleting == null,
                                onInstall = { installRootlessTargetId = detail.id },
                                onRemove = { removeHome = false; removeSoftwareTargetId = detail.id },
                                onCancelInstall = { cancellingInstallation = detail },
                                cancelling = cancellingInstallation?.id == detail.id)
                            softwareError?.let { EnvironmentLoadError(it) { softwareError = null; softwareRefreshes.trySend(Unit) } }
                        }
                    }
                    if (detail.environment.runtime == EnvironmentRuntime.AVF) item(key = "avf-image") {
                        AvfEnvironmentImageSetting(detail.storageId, requireNotNull(detail.environment.distribution).avfDistribution, imageInstallations.firstOrNull {
                            it.storageId == detail.storageId || detail.migratedLegacy && it.storageId == "legacy"
                        },
                            revision, savedStorage = true, requesting = imageInstallTarget != null,
                            onInstall = { imageInstallTargetId = detail.id },
                            canRemove = ready && software?.optBoolean("canRemove") == true && operating == null && deleting == null,
                            hasData = software?.optBoolean("hasData") == true,
                            onRemove = { removeHome = false; removeSoftwareTargetId = detail.id },
                            canManage = ready && operating == null && deleting == null && software?.optBoolean("busy") != true,
                            onManage = { mutations.operate(runtime, detail.id, it) })
                    }
                    if (detail.environment.runtime == EnvironmentRuntime.AVF) softwareError?.let { message ->
                        item(key = "avf-software-error") {
                            EnvironmentLoadError(message) { softwareError = null; softwareRefreshes.trySend(Unit) }
                        }
                    }
                } else if (selectedKey == null && entries != null) {
                    listOf(true, false).forEach { used ->
                        val group = entries.orEmpty().filter { it.used == used }
                        if (!used && group.isEmpty()) return@forEach
                        val title = if (used) R.string.storage_used else R.string.storage_unused
                        item(key = "group:$used") { SettingsSectionTitle(title, Modifier.padding(top = 20.dp)) }
                        if (group.isEmpty()) item(key = "empty:$used") { EnvironmentGroupCard(true, true) { EnvironmentEmpty() } }
                        // Reordering needs the whole group measured; ordinary browsing keeps each row lazy.
                        if ((editing || reorderMounted) && group.isNotEmpty()) item(key = "reorder:$used") {
                            val titles = group.associate { it.id to environmentRuntimeTitle(it.environment) }
                            // Mount with the handles hidden for one frame so they slide in like other lists.
                            var entered by remember { mutableStateOf(false) }
                            val sizeSpatial = MaterialTheme.motionScheme.defaultSpatialSpec<IntSize>()
                            LaunchedEffect(Unit) { entered = true }
                            SettingsReorderList(group, editing = editing && entered, scrollState, { viewport },
                                onReorder = { ids ->
                                    val current = entries.orEmpty()
                                    listOrder.reorder(current.map { it.id }, ids)
                                    entries = listOrder.apply(current) { it.id }
                                },
                                onEdit = null, itemId = { it.id }, itemName = { it.name ?: titles.getValue(it.id) },
                                leadingIcon = null, supportingContent = { Text(titles.getValue(it.id)) },
                                trailingContent = { row ->
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                        // The size folds away while reordering so long names keep their width.
                                        AnimatedVisibility(!(editing && entered), enter = expandHorizontally(sizeSpatial, Alignment.Start),
                                            exit = shrinkHorizontally(sizeSpatial, Alignment.Start)) {
                                            sizeLabels[row.id]?.let { Text(it, style = MaterialTheme.typography.labelLarge) }
                                        }
                                        EnvironmentChevron()
                                    }
                                })
                        } else itemsIndexed(group, key = { _, row -> row.key }) { index, row ->
                            EnvironmentGroupCard(index == 0, index == group.lastIndex) {
                                EnvironmentRow(row, runtime, measurement, fresh, sizeLabels[row.id], onSize = { sizeLabels[row.id] = it }) {
                                    startActivity(EnvironmentDetailActivity.intent(this@EnvironmentScreenActivity, row.id))
                                }
                            }
                        }
                    }
                }
            }
        }
        entries?.firstOrNull { it.key == selectedKey }?.let { row ->
            if (editingName) RenameEnvironmentDialog(row.name.orEmpty(),
                onSave = { value -> renaming = row to value.trim(); editingName = false }, onDismiss = { editingName = false })
        }
        imageInstallTarget?.let { row -> dev.terminal.app.ui.InstallationConfirmationDialog(
            title = stringResource(R.string.avf_image_install_confirm_title),
            message = stringResource(R.string.avf_image_install_confirm_message, row.name, requireNotNull(row.environment.distribution).avfDistribution.displayName),
            onInstall = {
                imageInstallTargetId = null
                installingImage = row
            },
            onDismiss = { imageInstallTargetId = null },
            installLabel = stringResource(R.string.avf_image_install),
            dismissLabel = stringResource(R.string.avf_image_install_later)) }
        entries?.firstOrNull { it.id == installRootlessTargetId }?.let { row ->
            dev.terminal.app.ui.InstallationConfirmationDialog(
                title = stringResource(R.string.environment_distribution_install),
                message = row.name + "\n\n" + stringResource(R.string.rootless_install_note),
                onInstall = { installRootlessTargetId = null; mutations.operate(runtime, row.id, "INSTALL") },
                onDismiss = { installRootlessTargetId = null },
                installLabel = stringResource(R.string.environment_distribution_install))
        }
        entries?.firstOrNull { it.id == removeSoftwareTargetId }?.let { row ->
            RemoveSoftwareDialog(row, removeHome, { removeHome = it },
                inProgress = operating?.let { (target, operation) -> target == row.id && operation.startsWith("REMOVE_SOFTWARE") } == true,
                // Only on this screen's own read, never on a list restored from the cache.
                onRemove = { operation -> if (ready) mutations.operate(runtime, row.id, operation) },
                onDismiss = { removeSoftwareTargetId = null })
        }
        entries?.firstOrNull { it.id == confirmDeleteId }?.let { row ->
            DeleteEnvironmentDialog(row, deleteProfiles, { deleteProfiles = it }, inProgress = deleting == row.id,
                onDelete = { if (ready) mutations.delete(runtime, row.id, if (deleteProfiles) row.profiles.map { it.first } else emptyList()) },
                onDismiss = { confirmDeleteId = null })
        }
    }
    @Composable private fun RenameEnvironmentDialog(initial: String, onSave: (String) -> Unit, onDismiss: () -> Unit) {
        val empty = stringResource(R.string.env_name_empty)
        val tooLong = pluralStringResource(R.plurals.env_name_too_long, StorageRegistry.MAX_NAME_LENGTH, StorageRegistry.MAX_NAME_LENGTH)
        val control = stringResource(R.string.env_name_control)
        SettingsTextEntryDialog(stringResource(R.string.storage_rename), initial, onConfirm = onSave, onDismiss = onDismiss,
            validate = { value ->
                when (environmentNameProblem(value)) {
                    EnvironmentNameProblem.Empty -> empty
                    EnvironmentNameProblem.TooLong -> tooLong
                    EnvironmentNameProblem.ControlCharacter -> control
                    null -> null
                }
            }, label = stringResource(R.string.storage_name), hint = stringResource(R.string.storage_name_hint))
    }
    /** [onRemove] receives the environment operation to run; the dialog stays open while it runs. */
    @Composable private fun RemoveSoftwareDialog(row: EnvironmentItem, removeHome: Boolean, onRemoveHome: (Boolean) -> Unit,
        inProgress: Boolean, onRemove: (String) -> Unit, onDismiss: () -> Unit) {
        val rootless = row.environment.runtime == EnvironmentRuntime.ROOTLESS
        DestructiveConfirmDialog(
            title = stringResource(R.string.env_remove_software_title),
            message = row.name + "\n\n" + stringResource(if (rootless) R.string.environment_distribution_remove_message else R.string.environment_debian_remove_message),
            confirmLabel = stringResource(R.string.env_remove_software_confirm),
            onConfirm = { onRemove(if (rootless && removeHome) "REMOVE_SOFTWARE_AND_HOME" else "REMOVE_SOFTWARE") },
            onDismiss = onDismiss, inProgress = inProgress,
            content = if (rootless) { {
                // The whole row toggles the option, not only the checkbox.
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(value = removeHome, enabled = !inProgress,
                    role = Role.Checkbox, onValueChange = onRemoveHome), verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = removeHome, onCheckedChange = null, enabled = !inProgress)
                    Spacer(Modifier.width(12.dp))
                    Text(stringResource(R.string.rootless_remove_home), Modifier.weight(1f))
                }
            } } else null)
    }
    /**
     * A profile cannot exist without its Environment, so linked profiles must be deleted with it:
     * the checkbox lists them and Delete stays disabled until it is checked.
     */
    @Composable private fun DeleteEnvironmentDialog(row: EnvironmentItem, deleteProfiles: Boolean, onDeleteProfiles: (Boolean) -> Unit,
        inProgress: Boolean, onDelete: () -> Unit, onDismiss: () -> Unit) {
        val linked = row.profiles.isNotEmpty()
        DestructiveConfirmDialog(
            title = stringResource(R.string.env_delete_title),
            message = stringResource(when (row.environment.runtime) {
                EnvironmentRuntime.ROOTLESS -> R.string.environment_delete_rootless_confirm
                EnvironmentRuntime.AVF -> R.string.environment_delete_avf_confirm
                EnvironmentRuntime.NATIVE -> R.string.storage_delete_confirm
            }, row.name),
            confirmLabel = stringResource(R.string.delete),
            onConfirm = onDelete, onDismiss = onDismiss, inProgress = inProgress, confirmEnabled = !linked || deleteProfiles,
            content = if (linked) { {
                // The whole row toggles the option, not only the checkbox.
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(value = deleteProfiles, enabled = !inProgress,
                    role = Role.Checkbox, onValueChange = onDeleteProfiles), verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = deleteProfiles, onCheckedChange = null, enabled = !inProgress)
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(pluralStringResource(R.plurals.env_delete_profiles, row.profiles.size, row.profiles.size))
                        Text(row.profiles.joinToString { it.second }, style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                if (!deleteProfiles) Text(stringResource(R.string.env_delete_profiles_required), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            } } else null)
    }
    /** The list could not be read: a persistent state with its reason and a way to try again. */
    @Composable private fun EnvironmentLoadError(message: String, onRetry: () -> Unit) {
        Column(Modifier.fillMaxWidth().padding(top = 20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            SettingsOperationError(message)
            OutlinedButton(onClick = onRetry, shapes = ButtonDefaults.shapes(), modifier = Modifier.align(Alignment.End)) {
                Text(stringResource(R.string.retry))
            }
        }
    }
    /**
     * [ready] is false while [row] may come from the cached list. Measuring walks the whole storage
     * and holds the environment's preparation lock, so a size the runtime measured within the last
     * minute (fresh [EnvironmentItem.bytes]) is shown as is and measured again only later.
     */
    @Composable private fun environmentSize(row: EnvironmentItem, service: IRuntimeService?, measurement: Semaphore,
        ready: Boolean, revision: Int = 0): String {
        var state by remember(row.key) { mutableStateOf(StorageSizeState(row.bytes?.let { StorageRegistry.Usage(it, row.incomplete) })) }
        LaunchedEffect(row.key, service, revision, ready) {
            val owner = service ?: return@LaunchedEffect
            if (!ready) return@LaunchedEffect
            if (revision == 0) row.bytes?.let { bytes ->
                state = StorageSizeState(StorageRegistry.Usage(bytes, row.incomplete))
                delay(60_000)
            }
            while (true) {
                val result = runStorageOperation { measurement.withPermit { withContext(Dispatchers.IO) {
                    StorageRegistry.Usage.parse(owner.measureEnvironmentUsageJson(row.id))
                } } }
                state = state.updated(result)
                delay(60_000)
            }
        }
        val usage = state.usage ?: return stringResource(if (state.failed) R.string.storage_size_unknown else R.string.storage_size_calculating)
        val formatted = Formatter.formatShortFileSize(this, usage.bytes).replace(storageSizeUnit) { unit ->
            unit.value.uppercase(Locale.ROOT)
        }
        return if (usage.incomplete) stringResource(R.string.storage_size_partial, formatted) else formatted
    }
    @Composable private fun EnvironmentRow(row: EnvironmentItem, service: IRuntimeService?, measurement: Semaphore, ready: Boolean,
        knownSize: String?, onSize: (String) -> Unit, click: () -> Unit) {
        // A row recreated after edit mode keeps the size it already showed instead of "calculating".
        val calculating = stringResource(R.string.storage_size_calculating)
        val measured = environmentSize(row, service, measurement, ready)
        val size = if (measured == calculating) knownSize ?: measured else measured
        SideEffect { if (measured != calculating) onSize(measured) }
        val runtimeTitle = environmentRuntimeTitle(row.environment)
        val colors = terminalSettingsListItemColors()
        ListItem(onClick = click, supportingContent = { Text(runtimeTitle) },
            trailingContent = { Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(size, style = MaterialTheme.typography.labelLarge)
                EnvironmentChevron()
            } }, verticalAlignment = Alignment.CenterVertically,
            // Same padding as SettingsReorderList rows, so switching edit mode does not shift multi-line rows.
            contentPadding = PaddingValues(horizontal = 16.dp),
            shapes = terminalListItemShapes(), modifier = Modifier.fillMaxWidth(), colors = colors) { Text(row.name ?: runtimeTitle) }
    }
    /** The name is edited in place: tapping its row opens the rename dialog. */
    @Composable private fun EnvironmentNameRow(value: String, enabled: Boolean, onClick: () -> Unit) {
        ListItem(onClick = onClick, enabled = enabled,
            supportingContent = { Text(value, maxLines = settingsValueMaxLines(true), overflow = TextOverflow.Ellipsis) },
            verticalAlignment = Alignment.CenterVertically, shapes = terminalListItemShapes(),
            colors = terminalSettingsListItemColors(), modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.storage_name)) }
    }
    @Composable private fun EnvironmentInfoRow(label: Int, value: String) {
        SettingsValueListItem(stringResource(label), null, value)
    }
    /** An identifier the user may need elsewhere: selectable, with a copy action. */
    @Composable private fun EnvironmentCopyableRow(label: Int, value: String) {
        val context = LocalContext.current
        val snackbar = LocalPageSnackbar.current
        val title = stringResource(label)
        ListItem(modifier = Modifier.settingsItemSurface(), colors = terminalSettingsListItemColors(),
            supportingContent = { SelectionContainer { Text(value) } },
            trailingContent = {
                IconButton(onClick = { copyToClipboard(context, title, value, snackbar) }, shapes = IconButtonDefaults.shapes()) {
                    Icon(painterResource(R.drawable.ic_term_content_copy), stringResource(R.string.env_copy_value, title))
                }
            }, verticalAlignment = Alignment.CenterVertically) { Text(title) }
    }
    /** Run actions, then the destructive action after a separator. The name is edited from its row. */
    @Composable private fun EnvironmentActions(enabled: Boolean, canDelete: Boolean, canStart: Boolean, canStop: Boolean, starting: Boolean,
        onStart: () -> Unit, onStop: () -> Unit, onDelete: () -> Unit) {
        HorizontalFloatingToolbar(expanded = true, expandedShadowElevation = FloatingToolbarShadow) {
            if (canStart || starting) FloatingToolbarAction(
                stringResource(if (starting) R.string.environment_starting else R.string.environment_start),
                R.drawable.ic_term_play_arrow,
                enabled = enabled && !starting, onClick = onStart, loading = starting)
            if (canStop && !starting) FloatingToolbarAction(stringResource(R.string.environment_stop), R.drawable.ic_term_stop,
                enabled = enabled, onClick = onStop)
            // Only separates Delete from run actions; it never leads the toolbar.
            if (canStart || canStop || starting) FloatingToolbarSeparator()
            FloatingToolbarAction(stringResource(R.string.storage_delete), R.drawable.ic_term_delete,
                enabled = enabled && canDelete, onClick = onDelete, destructive = true)
        }
    }
    @Composable private fun EnvironmentGroupCard(first: Boolean, last: Boolean, content: @Composable ColumnScope.() -> Unit) {
        val corners = MaterialTheme.shapes.extraLarge
        Card(Modifier.fillMaxWidth().padding(bottom = if (last) 0.dp else SettingsItemSpacing), shape = corners.copy(
            topStart = if (first) corners.topStart else CornerSize(4.dp),
            topEnd = if (first) corners.topEnd else CornerSize(4.dp),
            bottomStart = if (last) corners.bottomStart else CornerSize(4.dp),
            bottomEnd = if (last) corners.bottomEnd else CornerSize(4.dp)),
            colors = CardDefaults.cardColors(containerColor = settingsItemColor), content = content)
    }
    @Composable private fun EnvironmentEmpty(message: Int = R.string.storage_none) {
        ListItem(modifier = Modifier.settingsItemSurface(), colors = terminalSettingsListItemColors()) {
            Text(stringResource(message), color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
    @Composable private fun EnvironmentChevron() {
        SettingsChevron()
    }

    override fun onStop() {
        runtime = null
        super.onStop()
    }
}

/**
 * Environment delete and operate calls, held across Activity recreation so a rotation neither
 * cancels their result nor lets the user send them twice. One of each runs at a time; the
 * screen consumes each result once.
 */
internal class EnvironmentMutations : ViewModel() {
    var deletingId by mutableStateOf<String?>(null)
        private set
    /** Environment ID and operation name of the running operation. */
    var operating by mutableStateOf<Pair<String, String>?>(null)
        private set
    var deleteResult by mutableStateOf<Result<String?>?>(null)
    /** Operation name and its result. */
    var operationResult by mutableStateOf<Pair<String, Result<String?>>?>(null)

    /** [profileIds]: linked profiles the user chose to delete with the Environment. */
    fun delete(service: IRuntimeService?, id: String, profileIds: List<String> = emptyList()) {
        if (deletingId != null) return
        deletingId = id
        viewModelScope.launch {
            val result = runStorageOperation { withContext(Dispatchers.IO) {
                requireRuntime(service).deleteEnvironmentWithProfiles(id, JSONArray(profileIds).toString())
            } }
            deletingId = null
            deleteResult = result
        }
    }

    fun operate(service: IRuntimeService?, id: String, operation: String) {
        if (operating != null) return
        operating = id to operation
        viewModelScope.launch {
            val result = runStorageOperation { withContext(Dispatchers.IO) { requireRuntime(service).operateEnvironment(id, operation) } }
            operating = null
            operationResult = operation to result
        }
    }
}
