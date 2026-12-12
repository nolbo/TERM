@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)
package dev.terminal.app

import android.os.Bundle
import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import dev.terminal.app.ui.SettingsChoice
import dev.terminal.app.ui.SettingsChoiceRow
import androidx.compose.ui.Alignment
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import dev.terminal.app.ui.DestructiveConfirmDialog
import dev.terminal.app.ui.DiscardChangesDialog
import dev.terminal.app.ui.LocalPageSnackbar
import dev.terminal.app.ui.SettingsGroup
import dev.terminal.app.ui.SettingsItemSpacing
import dev.terminal.app.ui.SettingsSectionTitle
import dev.terminal.app.ui.SettingsTextEntryDialog
import dev.terminal.app.ui.UserFacingException
import dev.terminal.app.ui.settingsItemSurface
import dev.terminal.app.ui.settingsValueMaxLines
import dev.terminal.app.ui.terminalSettingsListItemColors
import dev.terminal.app.ui.terminalListItemShapes
import dev.terminal.app.ui.userFacingMessage
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.unit.dp
import dev.terminal.app.ui.FloatingToolbarAction
import dev.terminal.app.ui.FloatingToolbarShadow
import dev.terminal.app.ui.FloatingToolbarSeparator
import dev.terminal.app.ui.SettingsPageScaffold
import dev.terminal.app.ui.LocalSettingsToolbarInset
import dev.terminal.app.ui.scrollViewport
import dev.terminal.app.ui.TerminalActivity
import dev.terminal.app.ui.runtimeTitleResource
import dev.terminal.runtime.session.SessionProfile
import dev.terminal.runtime.session.SessionRuntime
import dev.terminal.runtime.session.SshConnection
import dev.terminal.runtime.session.SshKeyStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import dev.terminal.runtime.session.Environment
import dev.terminal.runtime.session.EnvironmentDistribution
import dev.terminal.runtime.session.EnvironmentId
import dev.terminal.runtime.session.EnvironmentRegistry
import kotlin.math.roundToInt

class ProfileEditActivity : TerminalActivity() {
    private var hasAvfPrivileges by mutableStateOf(false)
    private var environmentRevision by mutableIntStateOf(0)
    private var storagePermissionGranted by mutableStateOf(false)
    /** Labs may change while this editor is in the back stack; re-read on every resume. */
    private var ue2Available by mutableStateOf(false)
    /** The device's default engine for a new Userspace Linux Environment (ue2 on 4 KiB-page devices). */
    private val defaultEngine = dev.terminal.runtime.rootless.RootlessEnginePolicy.deviceDefaultEngine
    private fun refreshUe2Available() {
        ue2Available = NewEnvironmentRuntime.ue2Available(LabsSettings.ue2Enabled(LabsSettings.preferences(this)))
    }
    override fun onResume() {
        super.onResume()
        hasAvfPrivileges = SessionProfiles(this).hasAvfPrivileges()
        refreshUe2Available()
        storagePermissionGranted = android.os.Environment.isExternalStorageManager()
        environmentRevision++
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val store = SessionProfiles(this)
        hasAvfPrivileges = store.hasAvfPrivileges()
        refreshUe2Available()
        val requestedId = intent.getStringExtra("profileId")
        val source = requestedId?.let(store::find)
        if (requestedId != null && source == null) { finish(); return }
        if (intent.getBooleanExtra(EXTRA_CONFIRM_IMAGE_INSTALL, false) && source?.environmentId != null) {
            startActivity(EnvironmentDetailActivity.intent(this, requireNotNull(source.environmentId).value).putExtra(EXTRA_CONFIRM_IMAGE_INSTALL, true))
            finish()
            return
        }
        val initial = if (source == null) store.duplicate(store.builtIns().first())
            else if (intent.getBooleanExtra("duplicate", false)) store.duplicate(source).copy(
                storageId = source.storageId, environmentId = source.environmentId) else source
        compose {
            val id = rememberSaveable { initial.id }
            val otherProfiles = remember { store.all().filter { it.id != id } }
            var runtime by rememberSaveable { mutableStateOf(initial.runtime.wireName) }
            // Draft engine of a new Rootless Environment, starting on the device default; kept if Labs is turned off meanwhile.
            var ue2 by rememberSaveable { mutableStateOf(NewEnvironmentRuntime.initialUe2(defaultEngine)) }
            var avfDistribution by rememberSaveable { mutableStateOf((source?.environmentId ?: initial.environmentId)?.let {
                store.environments().firstOrNull { environment -> environment.id == it }?.distribution?.name
            } ?: "DEBIAN") }
            var nameIsAutomatic by rememberSaveable { mutableStateOf(source == null) }
            var name by rememberSaveable { mutableStateOf(if (source == null)
                defaultProfileName(initial.runtime, EnvironmentDistribution.valueOf(avfDistribution), otherProfiles.map { it.name })
                else initial.name) }
            var shell by rememberSaveable { mutableStateOf(initial.shell) }
            // Edited as shell-style words; the profile still stores the literal argument list.
            var arguments by rememberSaveable { mutableStateOf(formatShellWords(initial.shellArguments)) }
            var cwd by rememberSaveable { mutableStateOf(initial.workingDirectory) }
            var startup by rememberSaveable { mutableStateOf(initial.startupCommand) }
            var environment by rememberSaveable { mutableStateOf(initial.environment.entries.joinToString("\n") { "${it.key}=${it.value}" }) }
            var sshEnabled by rememberSaveable { mutableStateOf(initial.ssh != null) }
            var sshHost by rememberSaveable { mutableStateOf(initial.ssh?.host.orEmpty()) }
            var sshPort by rememberSaveable { mutableStateOf(initial.ssh?.port?.toString().orEmpty()) }
            var sshUser by rememberSaveable { mutableStateOf(initial.ssh?.user.orEmpty()) }
            var sshIdentity by rememberSaveable { mutableStateOf(initial.ssh?.identityFile.orEmpty()) }
            var sshKeySource by rememberSaveable { mutableStateOf(when {
                initial.ssh?.identityKey?.isNotEmpty() == true -> SSH_KEY_DEVICE
                initial.ssh?.identityFile?.isNotBlank() == true -> SSH_KEY_PATH
                else -> SSH_KEY_NONE
            }) }
            var sshIdentityKey by rememberSaveable { mutableStateOf(initial.ssh?.identityKey.orEmpty()) }
            var sshIdentityKeyName by rememberSaveable { mutableStateOf(initial.ssh?.identityKeyName.orEmpty()) }
            var sshKeyError by rememberSaveable { mutableStateOf<String?>(null) }
            var importingKey by remember { mutableStateOf(false) }
            var sshOptions by rememberSaveable { mutableStateOf(initial.ssh?.options.orEmpty()) }
            var sshLocalCommand by rememberSaveable { mutableStateOf(initial.ssh?.localCommand.orEmpty()) }
            var sshRemoteCommand by rememberSaveable { mutableStateOf(initial.ssh?.remoteCommand.orEmpty()) }
            // Operation failures, shown once on the page snackbar.
            var error by remember { mutableStateOf<String?>(null) }
            var storageId by rememberSaveable { mutableStateOf(initial.storageId) }
            var storageChoice by rememberSaveable { mutableStateOf(when {
                source == null -> "fresh"
                initial.id == source.id -> "keep"
                else -> "existing"
            }) }
            var freshStorageId by rememberSaveable { mutableStateOf(if (storageChoice == "fresh") initial.storageId else java.util.UUID.randomUUID().toString()) }
            var freshEnvironmentId by rememberSaveable { mutableStateOf(java.util.UUID.randomUUID().toString()) }
            var selectedEnvironmentId by rememberSaveable { mutableStateOf(initial.environmentId?.value.orEmpty()) }
            var freshStorageName by rememberSaveable { mutableStateOf("") }
            var freshInternalStorageAccess by rememberSaveable { mutableStateOf(false) }
            // Null while the first load is running.
            var environments by remember { mutableStateOf<List<Environment>?>(null) }
            var environmentsFailed by remember { mutableStateOf(false) }
            var environmentReload by remember { mutableIntStateOf(0) }
            val scope = rememberCoroutineScope()
            var saving by remember { mutableStateOf(false) }
            LaunchedEffect(environmentRevision, environmentReload) {
                environmentsFailed = false
                runStorageOperation { withContext(Dispatchers.IO) { store.environments() } }
                    .onSuccess { environments = it }
                    .onFailure {
                        environmentsFailed = true
                        error = userFacingMessage(it, R.string.profile_environments_failed)
                    }
            }
            var icon by rememberSaveable { mutableStateOf(initial.icon) }
            var palette by rememberSaveable { mutableStateOf(initial.palette?.joinToString(",")) }
            var lightPalette by rememberSaveable { mutableStateOf(initial.lightPalette?.joinToString(",")) }
            var useLightPalette by rememberSaveable { mutableStateOf(ProfileLightPaletteUse.encode(initial.useLightPalette)) }
            var dirty by rememberSaveable { mutableStateOf(false) }
            var discard by rememberSaveable { mutableStateOf(false) }
            var confirmDelete by rememberSaveable { mutableStateOf(false) }
            var deleting by remember { mutableStateOf(false) }
            // After the first blocked Save, invalid rows show their problem until fixed.
            var showFieldErrors by rememberSaveable { mutableStateOf(false) }
            val scroll = rememberScrollState()
            val anchors = remember { ProfileFieldAnchors() }
            val revealMargin = with(LocalDensity.current) { 24.dp.toPx() }
            fun anchor(field: ProfileInputField): Modifier =
                Modifier.onGloballyPositioned { anchors.rows[field] = it.positionInRoot().y }
            fun reveal(field: ProfileInputField) {
                val top = anchors.rows[field] ?: return
                // A collapsed header leaves the viewport under the status bar and floating back button.
                val visibleTop = maxOf(anchors.viewportTop, anchors.headerBottom)
                scope.launch { scroll.animateScrollTo((scroll.value + top - visibleTop - revealMargin).roundToInt().coerceAtLeast(0)) }
            }
            val message: (ProfileInputError?) -> String? = { problem -> problem?.let { profileInputMessage(it) } }
            val keyPicker = androidx.activity.compose.rememberLauncherForActivityResult(
                androidx.activity.result.contract.ActivityResultContracts.OpenDocument()) { uri ->
                if (uri == null) return@rememberLauncherForActivityResult
                importingKey = true
                sshKeyError = null
                scope.launch {
                    try {
                        runStorageOperation { withContext(Dispatchers.IO) { importSshKey(this@ProfileEditActivity, uri) } }
                            .onSuccess { (keyId, keyName) ->
                                sshIdentityKey = keyId
                                sshIdentityKeyName = keyName
                                dirty = true
                            }.onFailure { sshKeyError = userFacingMessage(it, R.string.profile_ssh_key_import_failed) }
                    } finally {
                        importingKey = false
                    }
                }
            }
            val editing = source != null && initial.id == source.id
            val back = { if (!saving && !deleting) { if (dirty) discard = true else finish() } }
            fun updateAutomaticName(environmentName: String? = null) {
                if (nameIsAutomatic) name = defaultProfileName(SessionRuntime.valueOf(runtime),
                    EnvironmentDistribution.valueOf(avfDistribution), otherProfiles.map { it.name }, environmentName)
            }
            val updateRuntime: (SessionRuntime) -> Unit = { option ->
                val old = store.builtIns().first { it.runtime.wireName == runtime }
                val new = store.builtIns().first { it.runtime == option }
                if (shell == old.shell) shell = new.shell
                if (cwd == old.workingDirectory) cwd = new.workingDirectory
                if (arguments == formatShellWords(old.shellArguments)) arguments = formatShellWords(new.shellArguments)
                runtime = option.wireName
                dirty = true
            }
            val selectRuntime: (SessionRuntime) -> Unit = { option ->
                if (runtime != option.wireName) {
                    freshStorageId = java.util.UUID.randomUUID().toString()
                    storageId = freshStorageId
                    storageChoice = "fresh"
                    selectedEnvironmentId = ""
                    freshEnvironmentId = java.util.UUID.randomUUID().toString()
                }
                updateRuntime(option)
                updateAutomaticName()
            }
            val selectEnvironment: (Environment) -> Unit = { selected ->
                updateRuntime(selected.sessionRuntime)
                avfDistribution = selected.distribution?.name ?: "DEBIAN"
                selectedEnvironmentId = selected.id.value
                storageId = selected.storage.id
                updateAutomaticName(selected.name)
            }
            val rootless = runtime in listOf("ROOTLESS", "ROOTLESS_UBUNTU", "ROOTLESS_ARCH")
            val problems = validateProfileDraft(ProfileDraftInput(
                name = name, storageSelected = storageId.isNotEmpty(), sshEnabled = sshEnabled,
                sshHost = sshHost, sshPort = sshPort, sshUser = sshUser,
                sshDeviceKeyMissing = sshKeySource == SSH_KEY_DEVICE && sshIdentityKey.isEmpty(),
                sshIdentityPath = if (sshKeySource == SSH_KEY_PATH) sshIdentity else null,
                sshIdentityKey = if (sshKeySource == SSH_KEY_DEVICE) sshIdentityKey else "",
                sshOptions = sshOptions, sshLocalCommand = sshLocalCommand, sshRemoteCommand = sshRemoteCommand,
                shell = shell, arguments = arguments, directory = cwd, startup = startup, environment = environment))
            fun fieldError(field: ProfileInputField): String? =
                if (showFieldErrors) message(problems.firstOrNull { it.first == field }?.second) else null
            val saveProfile: () -> Unit = save@{
                if (saving) return@save
                // Pre-check the whole draft so the reason is shown where the user is, not at the end of the page.
                problems.firstOrNull()?.let { (field, problem) ->
                    showFieldErrors = true
                    error = message(problem)
                    reveal(field)
                    return@save
                }
                saving = true
                error = null
                scope.launch {
                    try {
                        val fresh = storageChoice == "fresh"
                        val environmentName = freshStorageName.ifBlank {
                            defaultEnvironmentName(name, environments.orEmpty().map { it.name })
                        }
                        runStorageOperation {
                            val profile = try {
                                SessionProfile(id, name.trim(), SessionRuntime.valueOf(runtime), shell,
                                    parseProfileArguments(arguments), cwd, parseProfileEnvironment(environment), startup, storageId, icon, palette?.split(','),
                                    if (fresh) null else selectedEnvironmentId.takeIf(String::isNotEmpty)?.let(::EnvironmentId),
                                    if (!sshEnabled) null else SshConnection(sshHost.trim(), sshPort.trim().takeIf(String::isNotEmpty)?.toInt(),
                                        sshUser.trim(), if (sshKeySource == SSH_KEY_PATH) sshIdentity.trim() else "",
                                        sshOptions.trim(), sshLocalCommand, sshRemoteCommand,
                                        if (sshKeySource == SSH_KEY_DEVICE) sshIdentityKey else "",
                                        if (sshKeySource == SSH_KEY_DEVICE) sshIdentityKeyName else ""),
                                    lightPalette = lightPalette?.split(','),
                                    useLightPalette = ProfileLightPaletteUse.decode(useLightPalette))
                                    .also { candidate ->
                                        // Build the launch spec with the environment the profile is saved for,
                                        // so that version's size limit applies; field checks covered the command.
                                        val target = if (fresh) EnvironmentId(freshEnvironmentId) else candidate.environmentId
                                        candidate.copy(environmentId = target).resolve()
                                    }
                            } catch (invalid: IllegalArgumentException) {
                                // Each field and the launch command passed their checks; what remains is the
                                // overall size of the launch settings.
                                throw UserFacingException(getString(R.string.profile_save_too_large), invalid)
                            }
                            withContext(Dispatchers.IO) {
                                if (fresh) store.save(profile, Environment.create(profile.runtime,
                                    environmentName, freshStorageId, EnvironmentId(freshEnvironmentId),
                                    internalStorageAccess = freshInternalStorageAccess,
                                    avfDistribution = EnvironmentDistribution.valueOf(avfDistribution),
                                    rootlessEngine = NewEnvironmentRuntime.engine(profile.runtime, ue2)))
                                else { store.save(profile); requireNotNull(store.find(profile.id)) }
                            }
                        }.onSuccess { profile ->
                            // The cached environment list no longer has the new environment.
                            if (fresh) EnvironmentListCache.invalidate()
                            if (fresh && profile.runtime == SessionRuntime.AVF) {
                                startActivity(EnvironmentDetailActivity.intent(this@ProfileEditActivity, requireNotNull(profile.environmentId).value)
                                    .putExtra(EXTRA_CONFIRM_IMAGE_INSTALL, true))
                            }
                            finish()
                        }.onFailure { error = userFacingMessage(it, R.string.profile_save_failed) }
                    } finally {
                        saving = false
                    }
                }
            }
            BackHandler { back() }
            SettingsPageScaffold(
                stringResource(if (editing) R.string.profile_settings else R.string.add_profile), back,
                floatingActionButtonPosition = FabPosition.Center,
                snackbarMessage = error, onSnackbarMessageShown = { error = null },
                floatingActionButton = {
                    if (editing) {
                        val snackbar = LocalPageSnackbar.current
                        val saveFirst = stringResource(R.string.profile_duplicate_save_first)
                        ProfileActions(saving = saving || deleting, dirty = dirty,
                            onSave = saveProfile,
                            onDuplicate = {
                                // Duplicating copies the saved profile, so unsaved edits are explained instead.
                                if (dirty) snackbar?.show(saveFirst)
                                else startActivity(Intent(this@ProfileEditActivity, ProfileEditActivity::class.java)
                                    .putExtra("profileId", id).putExtra("duplicate", true))
                            },
                            onDelete = { confirmDelete = true })
                    }
                },
            ) { padding ->
                // Scrolled content reserves the floating toolbar so rows stay visible around it.
                val headerHeight = with(LocalDensity.current) { dev.terminal.app.ui.LocalSettingsHeaderHeight.current.toPx() }
                Column(Modifier.fillMaxSize().padding(padding.scrollViewport())
                    .onGloballyPositioned { anchors.viewportTop = it.positionInRoot().y; anchors.headerBottom = headerHeight }
                    .verticalScroll(scroll)
                    .padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 16.dp + LocalSettingsToolbarInset.current),
                    verticalArrangement = Arrangement.spacedBy(20.dp)) {
                    Text(stringResource(R.string.profile_future_only), modifier = Modifier.padding(horizontal = 4.dp),
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    ProfileSection(R.string.profile_identity) {
                        ProfileField(R.string.profile_name, name, anchor(ProfileInputField.NAME),
                            invalid = fieldError(ProfileInputField.NAME),
                            validate = { message(validateProfileName(it)) }) {
                            if (it != name) nameIsAutomatic = false
                            name = it
                            dirty = true
                        }
                        dev.terminal.app.ui.ProfileIconSetting(icon, runtime) { icon = it; dirty = true }
                    }
                    ProfileSection(R.string.profile_palette) {
                        ProfilePaletteSetting(palette?.split(','), otherProfiles) {
                            palette = it?.joinToString(","); dirty = true
                        }
                        ProfileLightPaletteSetting(ProfileLightPaletteUse.decode(useLightPalette), lightPalette?.split(','),
                            changeUse = { useLightPalette = ProfileLightPaletteUse.encode(it); dirty = true }) {
                            lightPalette = it?.joinToString(","); dirty = true
                        }
                    }
                    ProfileSection(R.string.profile_storage) {
                        val loaded = environments
                        val loading = loaded == null && !environmentsFailed
                        val current = loaded?.firstOrNull { it.id.value == initial.environmentId?.value }
                        val targets = loaded.orEmpty().sortedBy { it.name }
                        val choices = buildList {
                            // Keep the current environment listed while the list is unknown (loading or failed);
                            // a successful load that no longer has it drops the choice.
                            if (editing && (current != null || storageChoice == "keep" ||
                                    (loaded == null && initial.environmentId != null)))
                                add(SettingsChoice(stringResource(R.string.profile_storage_current), "keep"))
                            add(SettingsChoice(stringResource(R.string.profile_storage_new), "fresh"))
                            add(SettingsChoice(stringResource(R.string.profile_storage_existing), "existing"))
                        }
                        SettingsChoiceRow(stringResource(R.string.profile_storage), null, choices, storageChoice,
                            confirmLabel = R.string.confirm) { selected ->
                            storageChoice = selected
                            when (selected) {
                                "keep" -> {
                                    selectedEnvironmentId = initial.environmentId?.value.orEmpty()
                                    storageId = initial.storageId
                                    current?.let(selectEnvironment)
                                }
                                "fresh" -> { selectedEnvironmentId = ""; storageId = freshStorageId; updateAutomaticName() }
                                else -> { selectedEnvironmentId = ""; storageId = ""; updateAutomaticName() }
                            }
                            dirty = true
                        }
                        if (storageChoice == "fresh") {
                            SettingsChoiceRow(stringResource(R.string.profile_runtime), null,
                                NewEnvironmentRuntime.choices(hasAvfPrivileges, ue2Available, ue2 && rootless, defaultEngine).map {
                                    SettingsChoice(stringResource(NewEnvironmentRuntime.titleResource(it)), it)
                                }, NewEnvironmentRuntime.selected(SessionRuntime.valueOf(runtime), ue2, defaultEngine),
                                selectedLabel = stringResource(runtimeTitleResource(runtime)), confirmLabel = R.string.confirm) {
                                ue2 = NewEnvironmentRuntime.ue2After(it, defaultEngine)
                                selectRuntime(NewEnvironmentRuntime.runtimeFor(it, SessionRuntime.valueOf(runtime)))
                            }
                            if (rootless) SettingsChoiceRow(stringResource(R.string.profile_distribution), null,
                                listOf(SessionRuntime.ROOTLESS, SessionRuntime.ROOTLESS_UBUNTU, SessionRuntime.ROOTLESS_ARCH).map {
                                    SettingsChoice(stringResource(runtimeTitleResource(it.wireName)), it.wireName)
                                }, runtime, confirmLabel = R.string.confirm) { selectRuntime(SessionRuntime.valueOf(it)) }
                            if (runtime == SessionRuntime.AVF.wireName) SettingsChoiceRow(stringResource(R.string.profile_distribution), null,
                                EnvironmentDistribution.entries.map {
                                    SettingsChoice(it.avfDistribution.displayName, it.name)
                                }, avfDistribution, confirmLabel = R.string.confirm) { selected ->
                                if (selected != avfDistribution) {
                                    avfDistribution = selected
                                    freshStorageId = java.util.UUID.randomUUID().toString()
                                    storageId = freshStorageId
                                    freshEnvironmentId = java.util.UUID.randomUUID().toString()
                                    updateAutomaticName()
                                    dirty = true
                                }
                            }
                            val suggestedName = defaultEnvironmentName(name, loaded.orEmpty().map { it.name })
                            ProfileField(R.string.profile_storage_name, freshStorageName.ifBlank { suggestedName },
                                hint = R.string.profile_storage_name_hint) {
                                val value = it.filterNot { char -> char.isISOControl() }.take(dev.terminal.runtime.session.StorageRegistry.MAX_NAME_LENGTH)
                                freshStorageName = if (value.trim() == suggestedName) "" else value
                                dirty = true
                            }
                        } else if (storageChoice == "existing") Column(Modifier.selectableGroup().then(anchor(ProfileInputField.STORAGE)),
                            verticalArrangement = Arrangement.spacedBy(SettingsItemSpacing)) {
                            when {
                                loading -> ProfileStatusRow(stringResource(R.string.profile_environments_loading), progress = true)
                                loaded == null -> ProfileStatusRow(stringResource(R.string.profile_environments_failed), isError = true) {
                                    TextButton(onClick = { environmentReload++ }, shapes = ButtonDefaults.shapes()) {
                                        Text(stringResource(R.string.retry))
                                    }
                                }
                                targets.isEmpty() -> ProfileStatusRow(stringResource(R.string.profile_storage_empty))
                                else -> {
                                    // Save needs one of these; say so instead of silently refusing.
                                    if (selectedEnvironmentId.isEmpty()) ProfileStatusRow(
                                        stringResource(R.string.profile_error_storage_missing),
                                        isError = fieldError(ProfileInputField.STORAGE) != null)
                                    targets.forEach { target ->
                                        ProfileEnvironmentRow(target.name, environmentDescription(target), selectedEnvironmentId == target.id.value) {
                                            selectEnvironment(target)
                                        }
                                    }
                                }
                            }
                        }
                        if (storageChoice == "keep") {
                            val selected = loaded?.firstOrNull { it.id.value == selectedEnvironmentId }
                            if (selected != null) ListItem(onClick = {
                                    startActivity(EnvironmentDetailActivity.intent(this@ProfileEditActivity, selected.id.value))
                                }, supportingContent = { Text(environmentDescription(selected)) }, shapes = terminalListItemShapes(),
                                colors = terminalSettingsListItemColors()) { Text(selected.name) }
                            else if (loading) ProfileStatusRow(stringResource(R.string.profile_environments_loading), progress = true)
                            else if (loaded == null) ProfileStatusRow(stringResource(R.string.profile_environments_failed), isError = true) {
                                TextButton(onClick = { environmentReload++ }, shapes = ButtonDefaults.shapes()) {
                                    Text(stringResource(R.string.retry))
                                }
                            }
                        }
                    }
                    Text(stringResource(R.string.profile_storage_hint), modifier = Modifier.padding(horizontal = 16.dp),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (storageChoice == "fresh" && runtime != SessionRuntime.AVF.wireName) ProfileSection(R.string.environment_permissions) {
                        EnvironmentStorageAccessSettings(
                            if (runtime == SessionRuntime.NATIVE.wireName) dev.terminal.runtime.session.EnvironmentRuntime.NATIVE
                            else if (runtime == SessionRuntime.AVF.wireName) dev.terminal.runtime.session.EnvironmentRuntime.AVF
                            else dev.terminal.runtime.session.EnvironmentRuntime.ROOTLESS,
                            freshInternalStorageAccess, storagePermissionGranted, !saving,
                            onChange = { freshInternalStorageAccess = it; dirty = true },
                            onOpenSettings = { openInternalStorageSettings(this@ProfileEditActivity) })
                    }
                    ProfileSection(R.string.profile_ssh) {
                        ProfileSwitch(R.string.profile_ssh_enabled, R.string.profile_ssh_enabled_support, sshEnabled) {
                            sshEnabled = it; dirty = true
                        }
                        if (sshEnabled) {
                            ProfileField(R.string.profile_ssh_host, sshHost, anchor(ProfileInputField.SSH_HOST),
                                hint = R.string.profile_ssh_host_hint, invalid = fieldError(ProfileInputField.SSH_HOST),
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                                validate = { message(validateSshHost(it)) }) { sshHost = it.trim(); dirty = true }
                            ProfileField(R.string.profile_ssh_port, sshPort, anchor(ProfileInputField.SSH_PORT),
                                hint = R.string.profile_ssh_port_hint, invalid = fieldError(ProfileInputField.SSH_PORT),
                                emptyValue = stringResource(R.string.profile_ssh_port_default),
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                validate = { message(validateSshPort(it)) }) { sshPort = it.trim(); dirty = true }
                            ProfileField(R.string.profile_ssh_user, sshUser, anchor(ProfileInputField.SSH_USER),
                                hint = R.string.profile_ssh_user_hint, invalid = fieldError(ProfileInputField.SSH_USER),
                                validate = { message(validateSshUser(it)) }) { sshUser = it.trim(); dirty = true }
                            ProfileChoiceField(R.string.profile_ssh_key, listOf(
                                SettingsChoice(stringResource(R.string.profile_ssh_key_none), SSH_KEY_NONE),
                                SettingsChoice(stringResource(R.string.profile_ssh_key_device), SSH_KEY_DEVICE),
                                SettingsChoice(stringResource(R.string.profile_ssh_key_path), SSH_KEY_PATH),
                            ), sshKeySource) {
                                if (it != sshKeySource) { sshKeySource = it; sshKeyError = null; dirty = true }
                            }
                            when (sshKeySource) {
                                SSH_KEY_DEVICE -> {
                                    val keyProblem = sshKeyError ?: fieldError(ProfileInputField.SSH_KEY)
                                    ListItem(onClick = { keyPicker.launch(arrayOf("*/*")) }, enabled = !importingKey && !saving,
                                        supportingContent = { Text(when {
                                            importingKey -> stringResource(R.string.profile_ssh_key_importing)
                                            keyProblem != null -> keyProblem
                                            sshIdentityKey.isEmpty() -> stringResource(R.string.profile_ssh_key_device_hint)
                                            else -> sshIdentityKeyName.ifBlank { stringResource(R.string.profile_ssh_key_imported) }
                                        }, color = if (keyProblem != null && !importingKey) MaterialTheme.colorScheme.error
                                            else androidx.compose.ui.graphics.Color.Unspecified) },
                                        verticalAlignment = Alignment.CenterVertically, shapes = terminalListItemShapes(),
                                        colors = terminalSettingsListItemColors(), modifier = Modifier.fillMaxWidth()
                                            .then(anchor(ProfileInputField.SSH_KEY))
                                            .semantics { if (keyProblem != null) this.error(keyProblem) }) {
                                        Text(stringResource(if (sshIdentityKey.isEmpty()) R.string.profile_ssh_key_choose else R.string.profile_ssh_key_change))
                                    }
                                }
                                SSH_KEY_PATH -> ProfileField(R.string.profile_ssh_identity, sshIdentity, anchor(ProfileInputField.SSH_IDENTITY),
                                    hint = R.string.profile_ssh_identity_hint, invalid = fieldError(ProfileInputField.SSH_IDENTITY),
                                    validate = { message(validateSshIdentityPath(it)) }) { sshIdentity = it.trim(); dirty = true }
                            }
                            ProfileField(R.string.profile_ssh_options, sshOptions, anchor(ProfileInputField.SSH_OPTIONS),
                                hint = R.string.profile_ssh_options_hint, invalid = fieldError(ProfileInputField.SSH_OPTIONS),
                                validate = { message(validateSshOptions(it)) }) { sshOptions = it.trim(); dirty = true }
                            ProfileField(R.string.profile_ssh_local_command, sshLocalCommand, anchor(ProfileInputField.SSH_LOCAL_COMMAND),
                                singleLine = false, hint = R.string.profile_ssh_local_command_hint,
                                invalid = fieldError(ProfileInputField.SSH_LOCAL_COMMAND),
                                validate = { message(validateCommandText(it)) }) { sshLocalCommand = it; dirty = true }
                            ProfileField(R.string.profile_ssh_remote_command, sshRemoteCommand, anchor(ProfileInputField.SSH_REMOTE_COMMAND),
                                singleLine = false, hint = R.string.profile_ssh_remote_command_hint,
                                invalid = fieldError(ProfileInputField.SSH_REMOTE_COMMAND),
                                validate = { message(validateCommandText(it)) }) { sshRemoteCommand = it; dirty = true }
                        }
                    }
                    ProfileSection(R.string.profile_launch) {
                        ProfileField(R.string.profile_shell, shell, anchor(ProfileInputField.SHELL),
                            invalid = fieldError(ProfileInputField.SHELL),
                            validate = { message(validateProfileShell(it)) }) { shell = it; dirty = true }
                        // Multi-line: quoted words may hold newlines, and backslash-newline continues a line.
                        ProfileField(R.string.profile_arguments, arguments, anchor(ProfileInputField.ARGUMENTS), singleLine = false,
                            hint = R.string.profile_arguments_hint, invalid = fieldError(ProfileInputField.ARGUMENTS),
                            validate = { message(validateShellArguments(it)) }) { arguments = it; dirty = true }
                        ProfileField(R.string.profile_directory, cwd, anchor(ProfileInputField.DIRECTORY),
                            invalid = fieldError(ProfileInputField.DIRECTORY),
                            validate = { message(validateWorkingDirectory(it)) }) { cwd = it; dirty = true }
                        ProfileField(R.string.profile_startup, startup, anchor(ProfileInputField.STARTUP), singleLine = false,
                            invalid = fieldError(ProfileInputField.STARTUP),
                            validate = { message(validateCommandText(it)) }) { startup = it; dirty = true }
                    }
                    ProfileSection(R.string.profile_environment) {
                        ProfileField(R.string.profile_environment, environment, anchor(ProfileInputField.ENVIRONMENT), singleLine = false,
                            hint = R.string.profile_environment_hint, invalid = fieldError(ProfileInputField.ENVIRONMENT),
                            validate = { message(validateEnvironmentText(it)) }) { environment = it; dirty = true }
                    }
                    if (!editing) Button(onClick = saveProfile, enabled = !saving,
                        modifier = Modifier.fillMaxWidth(), shapes = ButtonDefaults.shapes()) {
                        Text(stringResource(R.string.profile_save))
                    }
                }
            }
            if (confirmDelete) DestructiveConfirmDialog(
                title = stringResource(R.string.profile_delete_title),
                message = stringResource(R.string.profile_delete_message, source?.name.orEmpty()),
                confirmLabel = stringResource(R.string.profile_delete),
                onConfirm = {
                    deleting = true
                    scope.launch {
                        runStorageOperation { withContext(Dispatchers.IO) { store.delete(id) } }
                            .onSuccess { finish() }
                            .onFailure {
                                deleting = false
                                confirmDelete = false
                                error = userFacingMessage(it, R.string.profile_delete_failed)
                            }
                    }
                },
                onDismiss = { confirmDelete = false }, inProgress = deleting)
            if (discard) DiscardChangesDialog(onDiscard = { discard = false; finish() }, onDismiss = { discard = false })
        }
    }

    companion object {
        const val EXTRA_CONFIRM_IMAGE_INSTALL = "confirm_avf_image_install"
        private const val SSH_KEY_NONE = "none"
        private const val SSH_KEY_DEVICE = "device"
        private const val SSH_KEY_PATH = "path"
    }
}

/** Measured row positions used to scroll an invalid field into view; not state, so layout writes cause no recomposition. */
private class ProfileFieldAnchors {
    val rows = HashMap<ProfileInputField, Float>()
    var viewportTop = 0f
    /** Bottom of the band covered by the status bar and the floating back button. */
    var headerBottom = 0f
}

/** Save, Duplicate, separator, Delete. Labels are tooltips and content descriptions. */
@Composable private fun ProfileActions(
    saving: Boolean,
    dirty: Boolean,
    onSave: () -> Unit,
    onDuplicate: () -> Unit,
    onDelete: () -> Unit,
) {
    HorizontalFloatingToolbar(expanded = true, expandedShadowElevation = FloatingToolbarShadow) {
        FloatingToolbarAction(stringResource(R.string.profile_save), R.drawable.ic_term_save,
            enabled = dirty && !saving, onClick = onSave)
        // Stays enabled while there are unsaved edits so a tap can explain why it cannot copy yet.
        FloatingToolbarAction(stringResource(R.string.profile_duplicate), R.drawable.ic_term_content_copy,
            enabled = !saving, onClick = onDuplicate)
        FloatingToolbarSeparator()
        FloatingToolbarAction(stringResource(R.string.profile_delete), R.drawable.ic_term_delete,
            enabled = !saving, onClick = onDelete, destructive = true)
    }
}

@Composable private fun ProfileEnvironmentRow(title: String, supporting: String?, selected: Boolean, onClick: () -> Unit) {
    ListItem(onClick = onClick, supportingContent = supporting?.let { { Text(it, style = MaterialTheme.typography.bodySmall) } },
        trailingContent = { RadioButton(selected = selected, onClick = null) },
        verticalAlignment = Alignment.CenterVertically, shapes = terminalListItemShapes(),
        colors = terminalSettingsListItemColors(), modifier = Modifier.fillMaxWidth().semantics {
            role = Role.RadioButton
            this.selected = selected
        }) { Text(title) }
}

/** Read-only status line inside a settings group: loading, failure (with an action) or guidance. */
@Composable private fun ProfileStatusRow(text: String, progress: Boolean = false, isError: Boolean = false,
    action: (@Composable () -> Unit)? = null) {
    ListItem(modifier = Modifier.fillMaxWidth().settingsItemSurface(), colors = terminalSettingsListItemColors(),
        leadingContent = if (progress) { { CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp) } } else null,
        trailingContent = action, verticalAlignment = Alignment.CenterVertically) {
        Text(text, color = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable internal fun ProfileSection(title: Int, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth()) {
        SettingsSectionTitle(title)
        SettingsGroup(content = content)
    }
}

/**
 * A value row that edits a draft in [SettingsTextEntryDialog] (확인/취소). [validate] gives the
 * dialog's field error; [invalid] marks the row itself after a blocked Save. [emptyValue] replaces
 * "설정 안 함" when an empty value has a meaningful default.
 */
@Composable private fun ProfileField(label: Int, value: String, modifier: Modifier = Modifier, singleLine: Boolean = true,
    hint: Int? = null, invalid: String? = null, emptyValue: String? = null,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    validate: (String) -> String? = { null }, change: (String) -> Unit) {
    var visible by rememberSaveable { mutableStateOf(false) }
    val title = stringResource(label)
    ListItem(onClick = { visible = true },
        supportingContent = {
            Column {
                Text(value.ifBlank { emptyValue ?: stringResource(R.string.profile_not_set) },
                    maxLines = settingsValueMaxLines(singleLine), overflow = TextOverflow.Ellipsis)
                invalid?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            }
        },
        verticalAlignment = Alignment.CenterVertically, shapes = terminalListItemShapes(),
        colors = terminalSettingsListItemColors(),
        modifier = modifier.fillMaxWidth().semantics { if (invalid != null) this.error(invalid) }) { Text(title) }
    if (visible) SettingsTextEntryDialog(title = title, initial = value, onConfirm = { change(it); visible = false },
        onDismiss = { visible = false }, validate = validate, singleLine = singleLine,
        hint = hint?.let { stringResource(it) }, confirmLabel = stringResource(R.string.confirm),
        keyboardOptions = keyboardOptions)
}

/** Single choice whose current value is a subtitle, matching the text rows around it. Confirm changes the draft only. */
@Composable private fun ProfileChoiceField(title: Int, choices: List<SettingsChoice>, selected: String, onChange: (String) -> Unit) {
    var visible by rememberSaveable { mutableStateOf(false) }
    var draft by rememberSaveable(selected) { mutableStateOf(selected) }
    val titleText = stringResource(title)
    ListItem(onClick = { draft = selected; visible = true },
        supportingContent = { Text(choices.firstOrNull { it.value == selected }?.label.orEmpty()) },
        verticalAlignment = Alignment.CenterVertically, shapes = terminalListItemShapes(),
        colors = terminalSettingsListItemColors(), modifier = Modifier.fillMaxWidth()) { Text(titleText) }
    if (visible) AlertDialog(onDismissRequest = { visible = false }, title = { Text(titleText) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()).selectableGroup()) {
                choices.forEach { choice ->
                    Row(Modifier.fillMaxWidth().selectable(selected = draft == choice.value,
                        role = Role.RadioButton, onClick = { draft = choice.value }).heightIn(min = 48.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(selected = draft == choice.value, onClick = null)
                        Spacer(Modifier.width(8.dp))
                        Text(choice.label)
                    }
                }
            }
        },
        confirmButton = { Button(onClick = { onChange(draft); visible = false }, shapes = ButtonDefaults.shapes()) {
            Text(stringResource(R.string.confirm))
        } },
        dismissButton = { TextButton(onClick = { visible = false }, shapes = ButtonDefaults.shapes()) {
            Text(stringResource(R.string.cancel))
        } })
}

@Composable private fun ProfileSwitch(title: Int, supporting: Int, checked: Boolean, onChange: (Boolean) -> Unit) {
    ListItem(onClick = { onChange(!checked) }, supportingContent = { Text(stringResource(supporting)) },
        trailingContent = { Switch(checked = checked, onCheckedChange = null) },
        verticalAlignment = Alignment.CenterVertically, shapes = terminalListItemShapes(),
        colors = terminalSettingsListItemColors(), modifier = Modifier.fillMaxWidth().semantics {
            role = Role.Switch
            toggleableState = androidx.compose.ui.state.ToggleableState(checked)
        }) { Text(stringResource(title)) }
}

/** Copies a picked private key into the app-private store; returns its ID and display name. */
internal fun importSshKey(context: android.content.Context, uri: android.net.Uri): Pair<String, String> {
    val resolver = context.contentResolver
    val name = resolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
        if (it.moveToFirst()) it.getString(0) else null
    }.orEmpty().filterNot(Char::isISOControl).take(128)
    val stream = resolver.openInputStream(uri)
        ?: throw UserFacingException(context.getString(R.string.profile_ssh_key_import_failed))
    val bytes = stream.use { input ->
        val output = java.io.ByteArrayOutputStream()
        val chunk = ByteArray(1024)
        while (output.size() <= SshKeyStore.MAX_BYTES) {
            val read = input.read(chunk)
            if (read < 0) break
            output.write(chunk, 0, read)
        }
        val buffer = output.toByteArray()
        if (buffer.size > SshKeyStore.MAX_BYTES)
            throw UserFacingException(context.resources.getQuantityString(R.plurals.profile_ssh_key_too_large,
                SshKeyStore.MAX_BYTES, SshKeyStore.MAX_BYTES))
        buffer
    }
    val text = runCatching { SshKeyStore.normalize(bytes) }.getOrElse {
        throw UserFacingException(context.getString(R.string.profile_ssh_key_invalid), it)
    }
    return SshKeyStore.inFilesDir(context.filesDir).import(text.toByteArray()) to name
}

internal fun defaultProfileName(runtime: SessionRuntime, avfDistribution: EnvironmentDistribution,
    existingNames: Collection<String>, environmentName: String? = null): String {
    val base = environmentName ?: when (runtime) {
        SessionRuntime.NATIVE -> "Native"
        SessionRuntime.ROOTLESS -> EnvironmentDistribution.DEBIAN.avfDistribution.displayName
        SessionRuntime.ROOTLESS_UBUNTU -> EnvironmentDistribution.UBUNTU.avfDistribution.displayName
        SessionRuntime.ROOTLESS_ARCH -> EnvironmentDistribution.ARCH.avfDistribution.displayName
        SessionRuntime.AVF -> avfDistribution.avfDistribution.displayName
    }
    return EnvironmentRegistry.defaultName(base, existingNames)
}
