@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)
package dev.terminal.app

import dev.terminal.app.ui.TermLoadingIndicator
import dev.terminal.runtime.backup.BackupErrorCode
import android.content.*
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.text.format.DateUtils
import android.text.format.Formatter
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import dev.terminal.app.ui.*
import dev.terminal.runtime.backup.*
import dev.terminal.runtime.ipc.IRuntimeChangeListener
import dev.terminal.runtime.ipc.IRuntimeService
import dev.terminal.runtime.session.*
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.UUID

/** SAF and presentation only. All archive IO, cancellation and activation belong to :vmhost. */
class EnvironmentBackupActivity : TerminalActivity() {
    private var runtime by mutableStateOf<IRuntimeService?>(null)
    // Refresh requests from runtime change notifications; the first follows each registration in
    // onStart, which also re-checks the local workspace directory. Conflated, one consumer each.
    private val environmentRefreshes = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED)
    private val backupRefreshes = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED)
    // True after the binding failed or the runtime process went away, until it connects again.
    private var runtimeUnavailable by mutableStateOf(false)
    @Suppress("unused") private val runtimeBinding = RuntimeServiceBinding(this,
        onConnected = {
            runtime = it
            runtimeUnavailable = false
            environmentRefreshes.trySend(Unit)
            backupRefreshes.trySend(Unit)
        },
        onDisconnected = { runtime = null; runtimeUnavailable = true },
        onBindFailed = { runtimeUnavailable = true },
        changeTopics = IRuntimeChangeListener.TOPIC_ENVIRONMENTS or IRuntimeChangeListener.TOPIC_BACKUP_JOBS,
        onRuntimeChanged = { topics ->
            if (topics and IRuntimeChangeListener.TOPIC_ENVIRONMENTS != 0) environmentRefreshes.trySend(Unit)
            if (topics and IRuntimeChangeListener.TOPIC_BACKUP_JOBS != 0) backupRefreshes.trySend(Unit)
        })
    private var selectedUri by mutableStateOf<String?>(null)
    private var selectedName by mutableStateOf("")
    private var operationId by mutableStateOf<String?>(null)
    private var error by mutableStateOf<String?>(null)
    private var submitting by mutableStateOf(false)
    // Deliberately excluded from saved state, preferences and operation journals.
    private var password by mutableStateOf("")
    private var confirmation by mutableStateOf("")
    private val picker = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode != RESULT_OK) return@registerForActivityResult
        val data = result.data ?: return@registerForActivityResult
        val uri = data.data ?: return@registerForActivityResult
        try {
            val flags = data.flags and (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            contentResolver.takePersistableUriPermission(uri, flags)
            selectedUri = uri.toString(); operationId = null; error = null
            lifecycleScope.launch {
                // Without a display name the row shows the generic file label.
                selectedName = withContext(Dispatchers.IO) {
                    runCatching {
                        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                            if (it.moveToFirst()) it.getString(0)?.take(256) else null
                        }
                    }.getOrNull().orEmpty()
                }
            }
        } catch (failure: Exception) { error = getString(R.string.backup_location_unavailable) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        selectedUri = savedInstanceState?.getString("backupUri")
        selectedName = savedInstanceState?.getString("backupName").orEmpty()
        operationId = savedInstanceState?.getString("backupOperation")
        val environmentId = intent.getStringExtra("environmentId")
        compose {
            var environment by remember { mutableStateOf<EnvironmentItem?>(null) }
            // True once the environment list was read; until then the page shows progress or the failure.
            var environmentLoaded by remember { mutableStateOf(false) }
            var environmentLoadError by remember { mutableStateOf<String?>(null) }
            var environmentNames by remember { mutableStateOf(emptyMap<String, String>()) }
            var workspaceAvailable by remember { mutableStateOf(false) }
            var records by remember { mutableStateOf(emptyList<JSONObject>()) }
            var adopted by rememberSaveable { mutableStateOf(operationId != null) }
            var full by rememberSaveable { mutableStateOf(false) }
            var workspace by rememberSaveable { mutableStateOf(false) }
            var sharedConsent by rememberSaveable { mutableStateOf(false) }
            var profiles by rememberSaveable { mutableStateOf(true) }
            var encrypted by rememberSaveable { mutableStateOf(true) }
            var importProfiles by rememberSaveable { mutableStateOf(false) }
            var trusted by rememberSaveable { mutableStateOf(false) }
            var restoredName by rememberSaveable { mutableStateOf("") }
            // The inspection whose name/trust defaults were applied; recreation must not reapply them.
            var initializedPreview by rememberSaveable { mutableStateOf<String?>(null) }
            LaunchedEffect(Unit) { for (request in environmentRefreshes) {
                val service = runtime ?: continue
                runStorageOperation { withContext(Dispatchers.IO) {
                    val rows = EnvironmentItem.parse(service.environmentsJson)
                    val row = environmentId?.let { id -> rows.firstOrNull { it.id == id } }
                    val available = row?.let {
                        val root = SessionStorage.root(filesDir.canonicalFile, it.environment.sessionRuntime, it.storageId).toPath()
                        val shared = it.environment.runtime == EnvironmentRuntime.ROOTLESS && (it.storageId == "legacy" || it.migratedLegacy)
                        Files.isDirectory(if (shared) filesDir.canonicalFile.toPath().resolve("workspace") else root.resolve("workspace"), NOFOLLOW_LINKS)
                    } == true
                    Triple(rows.associate { it.id to it.name }, row, available)
                } }.onSuccess { (names, row, available) ->
                    environmentNames = names; environment = row; workspaceAvailable = available
                    environmentLoaded = true; environmentLoadError = null
                }.onFailure { failure ->
                    val message = userFacingMessage(failure, R.string.env_load_failed)
                    if (environmentLoaded) error = message else environmentLoadError = message
                }
            } }
            // A submission also requests a read so its job appears without waiting for a notification.
            LaunchedEffect(submitting) { backupRefreshes.trySend(Unit) }
            LaunchedEffect(Unit) { for (request in backupRefreshes) {
                val service = runtime ?: continue
                runStorageOperation { withContext(Dispatchers.IO) { JSONArray(service.environmentBackupsJson).let { array ->
                    List(array.length()) { array.getJSONObject(it) }
                } } }.onSuccess { loaded ->
                    records = loaded
                    if (!adopted) {
                        operationId = loaded.firstOrNull { it.getJSONObject("request").optString("environmentId") == environmentId.orEmpty() ||
                            environmentId == null }?.getString("id")
                        adopted = true
                    }
                }.onFailure { error = userFacingMessage(it, R.string.env_backup_load_failed) }
            } }
            val operation = records.firstOrNull { it.getString("id") == operationId }
            val running = submitting || records.any { it.optString("state") == "RUNNING" }
            val row = environment
            val legacyWorkspace = row?.environment?.runtime == EnvironmentRuntime.ROOTLESS && (row.storageId == "legacy" || row.migratedLegacy)
            val preview = operation?.takeIf { it.optString("state") == "SUCCEEDED" &&
                it.getJSONObject("request").getString("operation") == "INSPECT" }?.optJSONObject("manifest")
            LaunchedEffect(operationId, preview != null) {
                if (preview != null && operationId != null && initializedPreview != operationId) {
                    restoredName = preview.getJSONObject("source").getString("name")
                    trusted = false
                    initializedPreview = operationId
                }
            }
            SettingsPageScaffold(stringResource(if (environmentId == null) R.string.backup_title else R.string.backup_create), { finish() },
                snackbarMessage = error, onSnackbarMessageShown = { error = null }) { padding ->
                // The scaffold's padding already includes the keyboard.
                Column(Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(20.dp)) {
                    Text(stringResource(R.string.backup_sensitive), Modifier.padding(horizontal = 4.dp),
                        style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (environmentId != null) {
                        if (row == null) {
                            val loadError = environmentLoadError
                                ?: if (runtimeUnavailable && !environmentLoaded) stringResource(R.string.runtime_disconnected) else null
                            when {
                                loadError != null -> BackupLoadError(loadError) {
                                    environmentLoadError = null
                                    if (runtime == null) recreate() else environmentRefreshes.trySend(Unit)
                                }
                                environmentLoaded -> SettingsOperationError(stringResource(R.string.storage_missing))
                                else -> BackupLoading()
                            }
                        } else {
                            ProfileSection(R.string.backup_contents) {
                                BackupInfo(R.string.storage_name, row.name)
                                val typeSummary = stringResource(if (full) R.string.backup_full_summary else R.string.backup_data_summary)
                                if (!running) SettingsChoiceRow(stringResource(R.string.backup_type), typeSummary,
                                    buildList {
                                        add(SettingsChoice(stringResource(R.string.backup_data), "DATA"))
                                        if (row.environment.runtime == EnvironmentRuntime.ROOTLESS) add(SettingsChoice(stringResource(R.string.backup_full), "FULL"))
                                    }, if (full) "FULL" else "DATA", onChange = { full = it == "FULL" })
                                else BackupInfo(R.string.backup_type,
                                    stringResource(if (full) R.string.backup_full else R.string.backup_data) + "\n" + typeSummary)
                                BackupToggle(R.string.backup_profiles, R.string.backup_profiles_summary, profiles, !running) { profiles = it }
                                BackupToggle(R.string.backup_workspace, if (legacyWorkspace) R.string.backup_workspace_shared else R.string.backup_workspace_private,
                                    workspace, !running && workspaceAvailable) { workspace = it; sharedConsent = false }
                                if (workspace && legacyWorkspace) BackupToggle(R.string.backup_shared_consent, R.string.backup_shared_warning,
                                    sharedConsent, !running) { sharedConsent = it }
                            }
                            Text(stringResource(R.string.backup_idle_required), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            ProfileSection(R.string.backup_security) {
                                BackupToggle(R.string.backup_encrypt, R.string.backup_encrypt_summary, encrypted, !running) { encrypted = it }
                                if (encrypted) {
                                    val short = pluralStringResource(R.plurals.env_backup_password_short, BackupPasswordMinLength, BackupPasswordMinLength)
                                    val mismatch = stringResource(R.string.env_backup_password_mismatch)
                                    // Field errors appear once the user has typed, not on an empty form.
                                    PasswordField(password, { password = it }, R.string.backup_password, !running,
                                        error = short.takeIf { password.isNotEmpty() && password.length < BackupPasswordMinLength })
                                    PasswordField(confirmation, { confirmation = it }, R.string.backup_password_confirm, !running,
                                        error = mismatch.takeIf { confirmation.isNotEmpty() && confirmation != password })
                                }
                            }
                            ProfileSection(R.string.backup_location) {
                                EnvironmentActionSetting(R.string.backup_choose_destination, icon = null, enabled = !running) {
                                    chooseFile(create = true, title = backupFileName(row.name))
                                }
                                selectedUri?.let { BackupInfo(R.string.backup_selected_file, selectedName.ifBlank { getString(R.string.backup_file) }) }
                            }
                        }
                    } else {
                        ProfileSection(R.string.backup_import) {
                            EnvironmentActionSetting(R.string.backup_choose_source, R.drawable.ic_material_symbol_download_24, !running) {
                                trusted = false; chooseFile(create = false)
                            }
                            selectedUri?.let { BackupInfo(R.string.backup_selected_file, selectedName.ifBlank { getString(R.string.backup_file) }) }
                            PasswordField(password, { password = it }, R.string.backup_password_optional, !running)
                            EnvironmentActionSetting(R.string.backup_inspect, R.drawable.ic_material_symbol_search_24,
                                runtime != null && !running && selectedUri != null) {
                                adopted = true
                                submit(JSONObject().put("operation", "INSPECT").put("uri", selectedUri), password)
                            }
                        }
                        if (preview != null && selectedUri == operation?.getJSONObject("request")?.optString("uri")) {
                            ProfileSection(R.string.backup_preview) {
                                BackupInfo(R.string.backup_type, stringResource(if (preview.getString("kind") == "FULL") R.string.backup_full else R.string.backup_data))
                                BackupInfo(R.string.profile_runtime, environmentDescription(Environment.fromJson(preview.getJSONObject("source"))))
                                BackupInfo(R.string.backup_compatibility, preview.getString("architecture") + " · TERM " + preview.getString("termVersion"))
                                BackupInfo(R.string.backup_size, Formatter.formatShortFileSize(this@EnvironmentBackupActivity, preview.getLong("bytes")))
                                BackupInfo(R.string.backup_workspace, stringResource(when (preview.getString("workspace")) {
                                    "ENVIRONMENT" -> R.string.backup_workspace_environment
                                    "LEGACY_SHARED" -> R.string.backup_workspace_legacy
                                    else -> R.string.backup_workspace_none
                                }))
                                OutlinedTextField(restoredName, { restoredName = it.take(StorageRegistry.MAX_NAME_LENGTH).filterNot(Char::isISOControl) },
                                    label = { Text(stringResource(R.string.backup_new_name)) }, enabled = !running, singleLine = true,
                                    modifier = Modifier.settingsItemSurface().fillMaxWidth().padding(16.dp))
                                BackupToggle(R.string.backup_import_profiles, R.string.backup_import_profiles_summary, importProfiles, !running) { importProfiles = it }
                                BackupToggle(R.string.backup_trusted, R.string.backup_trusted_summary, trusted, !running) { trusted = it }
                                EnvironmentActionSetting(R.string.backup_restore_new, R.drawable.ic_material_symbol_download_24,
                                    runtime != null && !running && trusted && restoredName.isNotBlank()) {
                                    submit(JSONObject().put("operation", "RESTORE").put("uri", selectedUri).put("profiles", importProfiles).put("name", restoredName), password)
                                }
                            }
                            Text(stringResource(R.string.backup_preview_note), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        ProfileSection(R.string.backup_create) {
                            EnvironmentActionSetting(R.string.backup_open_environments, R.drawable.ic_material_symbol_deployed_code_24, !running) {
                                startActivity(Intent(this@EnvironmentBackupActivity, EnvironmentActivity::class.java))
                            }
                        }
                    }
                    operation?.let { record ->
                        ProfileSection(R.string.backup_result) {
                            BackupResult(record)
                            val state = record.getString("state")
                            if (state == "RUNNING") EnvironmentActionSetting(R.string.cancel, R.drawable.ic_material_symbol_close_24,
                                runtime != null && record.optString("phase") !in setOf("CANCELLING", "ACTIVATING")) {
                                lifecycleScope.launch { runStorageOperation { withContext(Dispatchers.IO) {
                                    requireRuntime(runtime).cancelEnvironmentBackup(record.getString("id"))
                                } }.onFailure { error = userFacingMessage(it, R.string.env_backup_cancel_failed) } }
                            }
                            record.optString("resultEnvironmentId").takeIf(String::isNotEmpty)?.let { id ->
                                EnvironmentActionSetting(R.string.backup_open_restored, R.drawable.ic_material_symbol_deployed_code_24, true) {
                                    startActivity(EnvironmentDetailActivity.intent(this@EnvironmentBackupActivity, id))
                                }
                            }
                            if (state in setOf("FAILED", "CANCELLED", "INTERRUPTED")) EnvironmentActionSetting(R.string.backup_retry,
                                R.drawable.ic_material_symbol_refresh_24, !running) {
                                operationId = null; error = null
                                val request = record.getJSONObject("request")
                                if (request.getString("operation") == "EXPORT") {
                                    selectedUri = null
                                    chooseFile(create = true, title = backupFileName(environmentNames[request.optString("environmentId")]))
                                } else {
                                    selectedUri = record.getJSONObject("request").getString("uri")
                                }
                            }
                        }
                    }
                    if (environmentId == null && records.isNotEmpty()) ProfileSection(R.string.backup_history) {
                        records.take(20).forEach { record ->
                            // What, which environment, when, and how it ended.
                            val details = listOfNotNull(backupRecordSubject(record, environmentNames),
                                record.optLong("createdAt").takeIf { it > 0 }?.let { createdAt ->
                                    DateUtils.formatDateTime(this@EnvironmentBackupActivity, createdAt,
                                        DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_ABBREV_MONTH)
                                }, stringResource(backupPhase(record.getString("phase"))))
                            ListItem(onClick = { operationId = record.getString("id"); adopted = true },
                                supportingContent = { Text(details.joinToString(" · ")) },
                                shapes = terminalListItemShapes(), colors = terminalSettingsListItemColors(), modifier = Modifier.fillMaxWidth()) {
                                Text(stringResource(when (record.getJSONObject("request").getString("operation")) {
                                    "EXPORT" -> R.string.backup_create; "INSPECT" -> R.string.backup_inspect; else -> R.string.backup_restore_new
                                }))
                            }
                        }
                    }
                    Text(stringResource(R.string.backup_scope), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (environmentId != null && row != null) {
                        val problem = backupExportProblem(destinationSelected = selectedUri != null,
                            sharedConsentRequired = workspace && legacyWorkspace && !sharedConsent,
                            encrypted = encrypted, password = password, confirmation = confirmation)
                        Button(onClick = {
                            adopted = true
                            submit(JSONObject().put("operation", "EXPORT").put("uri", selectedUri).put("environmentId", row.id)
                                .put("kind", if (full) "FULL" else "DATA").put("profiles", profiles)
                                .put("defaultProfiles", JSONArray(SessionProfiles(this@EnvironmentBackupActivity).all()
                                    .filter { it.builtIn && it.environmentId == row.environment.id }.map { it.resolve(row.environment).toJson() }))
                                .put("workspace", if (!workspace) "NONE" else if (legacyWorkspace) "LEGACY_SHARED" else "ENVIRONMENT"),
                                if (encrypted) password else "")
                        }, enabled = runtime != null && !running && problem == null,
                            modifier = Modifier.fillMaxWidth(), shapes = ButtonDefaults.shapes()) {
                            Text(stringResource(R.string.backup_start))
                        }
                        // Say why Start is unavailable instead of leaving it silently disabled.
                        val reason = when (problem) {
                            BackupExportProblem.Destination -> stringResource(R.string.env_backup_need_destination)
                            BackupExportProblem.SharedConsent -> stringResource(R.string.env_backup_need_consent)
                            BackupExportProblem.PasswordShort ->
                                pluralStringResource(R.plurals.env_backup_need_password, BackupPasswordMinLength, BackupPasswordMinLength)
                            BackupExportProblem.PasswordMismatch -> stringResource(R.string.env_backup_need_match)
                            null -> if (runtime == null && !running) stringResource(R.string.runtime_disconnected) else null
                        }
                        if (!running) reason?.let {
                            Text(it, Modifier.padding(horizontal = 4.dp), style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
        }
    }
    private fun chooseFile(create: Boolean, title: String = "TERM.termbackup") {
        picker.launch(Intent(if (create) Intent.ACTION_CREATE_DOCUMENT else Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = if (create) "application/octet-stream" else "*/*"
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
            if (create) { addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION); putExtra(Intent.EXTRA_TITLE, title) }
        })
    }
    private fun submit(request: JSONObject, value: String) {
        val service = runtime ?: return
        val id = UUID.randomUUID().toString()
        operationId = id; submitting = true; error = null
        val secret = value.toCharArray()
        lifecycleScope.launch {
            try {
                runStorageOperation { withContext(Dispatchers.IO) { service.startEnvironmentBackup(id, request.toString(), secret) } }
                    .onSuccess {
                        // Clear only once the runtime accepted the job; a failed start keeps them for a retry.
                        if (request.getString("operation") != "INSPECT") { password = ""; confirmation = "" }
                    }
                    .onFailure { error = userFacingMessage(it, R.string.env_backup_start_failed) }
            } finally { secret.fill('\u0000'); submitting = false }
        }
    }
    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("backupUri", selectedUri); outState.putString("backupName", selectedName); outState.putString("backupOperation", operationId)
        super.onSaveInstanceState(outState)
    }
    override fun onStop() {
        runtime = null
        super.onStop()
    }
    companion object {
        fun createIntent(context: Context, environmentId: String) = Intent(context, EnvironmentBackupActivity::class.java).putExtra("environmentId", environmentId)
    }
}

@Composable private fun BackupInfo(title: Int, value: String) {
    ListItem(supportingContent = { Text(value) }, colors = terminalSettingsListItemColors(), modifier = Modifier.settingsItemSurface()) { Text(stringResource(title)) }
}
@Composable private fun BackupToggle(title: Int, summary: Int, checked: Boolean, enabled: Boolean, change: (Boolean) -> Unit) {
    ListItem(onClick = { change(!checked) }, enabled = enabled, supportingContent = { Text(stringResource(summary)) },
        trailingContent = { Switch(checked, onCheckedChange = null, enabled = enabled) },
        shapes = terminalListItemShapes(), colors = terminalSettingsListItemColors(), verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth().semantics { role = Role.Switch; toggleableState = ToggleableState(checked) }) { Text(stringResource(title)) }
}
/** A password entry with a show/hide toggle; [error] appears under the field. */
@Composable private fun PasswordField(value: String, change: (String) -> Unit, title: Int, enabled: Boolean, error: String? = null) {
    // Only the visibility choice is saved, never the password itself.
    var visible by rememberSaveable { mutableStateOf(false) }
    OutlinedTextField(value, { change(it.take(BackupPasswordMaxLength)) }, enabled = enabled, singleLine = true,
        label = { Text(stringResource(title)) },
        visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
        // Always a password field for the keyboard, so it never learns or suggests the password;
        // showing it only changes how it is drawn.
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password,
            autoCorrectEnabled = false, imeAction = ImeAction.Next),
        isError = error != null, supportingText = error?.let { { Text(it) } },
        trailingIcon = {
            IconButton(onClick = { visible = !visible }, enabled = enabled, shapes = IconButtonDefaults.shapes()) {
                Icon(painterResource(if (visible) R.drawable.ic_material_symbol_visibility_off_24 else R.drawable.ic_material_symbol_visibility_24),
                    stringResource(if (visible) R.string.env_backup_password_hide else R.string.env_backup_password_show))
            }
        },
        modifier = Modifier.settingsItemSurface().fillMaxWidth().padding(16.dp))
}
@Composable private fun BackupLoading() {
    ListItem(modifier = Modifier.settingsItemSurface(), colors = terminalSettingsListItemColors(),
        leadingContent = { TermLoadingIndicator(Modifier.size(32.dp)) }, verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(R.string.env_backup_loading))
    }
}
/** The environment could not be read: its reason and a way to try again. */
@Composable private fun BackupLoadError(message: String, onRetry: () -> Unit) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        SettingsOperationError(message)
        OutlinedButton(onClick = onRetry, shapes = ButtonDefaults.shapes(), modifier = Modifier.align(Alignment.End)) {
            Text(stringResource(R.string.retry))
        }
    }
}
@Composable private fun BackupResult(record: JSONObject) {
    val running = record.getString("state") == "RUNNING"
    val total = record.optLong("total")
    val bytes = record.optLong("bytes")
    val context = androidx.compose.ui.platform.LocalContext.current
    Column(Modifier.settingsItemSurface().fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(backupPhase(record.getString("phase"))), style = MaterialTheme.typography.titleMedium)
        if (total > 0) Text(stringResource(R.string.backup_processed, Formatter.formatShortFileSize(context, bytes), Formatter.formatShortFileSize(context, total)))
        else if (bytes > 0) Text(Formatter.formatShortFileSize(context, bytes))
        if (running) {
            if (total > 0 && record.optString("phase") in setOf("WRITING", "EXTRACTING"))
                LinearWavyProgressIndicator(progress = { (bytes.toFloat() / total).coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
            else LinearWavyProgressIndicator(modifier = Modifier.fillMaxWidth())
        }
        // The runtime's own error text is developer detail; explain the failure for this operation instead.
        backupFailureMessage(record.optString("state"), record.optJSONObject("request")?.optString("operation").orEmpty(),
            record.optString("errorCode"))?.let {
            Text(stringResource(it), color = MaterialTheme.colorScheme.error)
        }
    }
}

internal const val BackupPasswordMinLength = 8
internal const val BackupPasswordMaxLength = 1024

/** Why an export cannot start yet, in the order the user should fix it; null when it can. */
internal enum class BackupExportProblem { Destination, SharedConsent, PasswordShort, PasswordMismatch }

internal fun backupExportProblem(destinationSelected: Boolean, sharedConsentRequired: Boolean, encrypted: Boolean,
    password: String, confirmation: String): BackupExportProblem? = when {
    !destinationSelected -> BackupExportProblem.Destination
    sharedConsentRequired -> BackupExportProblem.SharedConsent
    encrypted && password.length < BackupPasswordMinLength -> BackupExportProblem.PasswordShort
    encrypted && password != confirmation -> BackupExportProblem.PasswordMismatch
    else -> null
}

/** The suggested file name for an environment's backup. */
internal fun backupFileName(environmentName: String?): String =
    environmentName?.replace(Regex("[^\\p{L}\\p{N} _-]"), "_")?.take(64)?.trim()?.takeIf(String::isNotEmpty)
        ?.let { "TERM-$it.termbackup" } ?: "TERM.termbackup"

/** The environment a backup record is about: the exported one, the restored name, or the backup's source. */
internal fun backupRecordSubject(record: JSONObject, environmentNames: Map<String, String>): String? {
    val request = record.optJSONObject("request") ?: return null
    val source = record.optJSONObject("manifest")?.optJSONObject("source")?.optString("name")?.takeIf(String::isNotBlank)
    return when (request.optString("operation")) {
        "EXPORT" -> environmentNames[request.optString("environmentId")]
        "RESTORE" -> request.optString("name").takeIf(String::isNotBlank) ?: source
        else -> source
    }
}

/** A localized explanation for a failed or interrupted record; null while it runs or after success. */
@StringRes internal fun backupFailureMessage(state: String, operation: String, errorCode: String = ""): Int? = when {
    state == "INTERRUPTED" -> R.string.env_backup_interrupted
    state != "FAILED" -> null
    // A specific cause first (see the runtime's BackupErrorCode); unknown codes keep the operation's text.
    errorCode == BackupErrorCode.INCOMPATIBLE -> R.string.env_backup_error_incompatible
    errorCode == BackupErrorCode.UNSUPPORTED_FORMAT -> R.string.env_backup_error_unsupported_format
    errorCode == BackupErrorCode.WRONG_PASSWORD -> R.string.env_backup_error_wrong_password
    errorCode == BackupErrorCode.DAMAGED -> R.string.env_backup_error_damaged
    errorCode == BackupErrorCode.BUSY -> R.string.env_backup_error_busy
    operation == "EXPORT" -> R.string.env_backup_export_failed
    operation == "INSPECT" -> R.string.env_backup_inspect_failed
    else -> R.string.env_backup_restore_failed
}
private fun backupPhase(value: String): Int = when (value) {
    "QUEUED" -> R.string.backup_phase_queued
    "SCANNING" -> R.string.backup_phase_scanning
    "WRITING" -> R.string.backup_phase_writing
    "EXTRACTING" -> R.string.backup_phase_extracting
    "VERIFYING" -> R.string.backup_phase_verifying
    "ACTIVATING" -> R.string.backup_phase_activating
    "COMPLETE" -> R.string.backup_phase_complete
    "CANCELLED" -> R.string.backup_phase_cancelled
    "CANCELLING" -> R.string.backup_phase_cancelling
    "INTERRUPTED" -> R.string.backup_phase_interrupted
    else -> R.string.backup_phase_failed
}
