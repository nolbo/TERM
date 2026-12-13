@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)

package dev.terminal.app.ui

import android.app.Activity
import androidx.annotation.StringRes
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.collection.intListOf
import dev.terminal.app.R
import dev.terminal.app.ProfileSection
import dev.terminal.app.SettingsReorderList
import dev.terminal.app.WorkspaceLaunchEditActivity
import dev.terminal.runtime.session.EnvironmentRegistry
import dev.terminal.runtime.session.SessionProfile
import dev.terminal.runtime.workspace.*
import org.json.JSONObject
import org.json.JSONArray
import java.util.UUID

@Composable
internal fun WorkspaceSelector(state: WorkspaceRegistry.State, enabled: Boolean, select: (String) -> Unit,
    create: (String) -> Unit, tint: Color, showName: Boolean = false, modifier: Modifier = Modifier) {
    var expanded by remember { mutableStateOf(false) }
    var creating by rememberSaveable { mutableStateOf(false) }
    val title = workspaceFilterName(state)
    val selected = state.workspaces.firstOrNull { it.id == state.selected }
    val selectedIcon = when (state.selected) {
        WorkspaceRegistry.ALL, WorkspaceRegistry.UNASSIGNED -> R.drawable.ic_term_team_dashboard
        else -> workspaceIconDrawable(selected?.icon ?: WorkspaceIcon.DEFAULT)
    }
    val menuMaxWidth = (LocalConfiguration.current.screenWidthDp.dp - 32.dp).coerceAtLeast(48.dp)
    val menuEdgeMargin = with(LocalDensity.current) { 16.dp.roundToPx() }
    val abovePosition = MenuDefaults.rememberDropdownMenuPopupPositionProvider(MenuAnchorPosition.Above)
    val anchorPosition = remember(menuEdgeMargin, abovePosition) {
        MenuAnchorPosition.Custom(
            xCandidates = {
                // The menu's start edge lines up with the Workspace button's start edge; the window edge
                // only limits it when the button sits closer to the edge than the menu can.
                val start = if (layoutDirection == LayoutDirection.Ltr) anchorBounds.left
                    else anchorBounds.right - menuSize.width
                val end = (windowSize.width - menuSize.width).coerceAtLeast(0)
                // A single candidate keeps Material from falling back to the window centre.
                intListOf(start.coerceIn(0, end))
            },
            yCandidates = {
                intListOf(abovePosition.calculatePosition(anchorBounds, windowSize, layoutDirection, menuSize).y)
            })
    }
    val menuPosition = rememberGappedMenuPosition(MenuDefaults.rememberDropdownMenuPopupPositionProvider(anchorPosition),
        shadowInset = MenuShadowInset)
    Box(modifier) {
        Box {
            if (showName && selected != null) TextButton(onClick = { expanded = true }, enabled = enabled,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp), shapes = ButtonDefaults.shapes(),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                colors = ButtonDefaults.textButtonColors(contentColor = tint)) {
                Icon(painterResource(selectedIcon),
                    stringResource(R.string.workspace_selector, title))
                Spacer(Modifier.width(8.dp))
                Text(title, modifier = Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
            } else IconButton(onClick = { expanded = true }, enabled = enabled, shapes = IconButtonDefaults.shapes()) {
                Icon(painterResource(selectedIcon),
                    stringResource(R.string.workspace_selector, title), tint = tint)
            }
            DropdownMenuPopup(expanded && enabled, { expanded = false },
                popupPositionProvider = menuPosition) { PrimarySelectionColors {
                // The scroll container clips, so the groups sit inset by [MenuShadowInset] to keep their shadows.
                Column(Modifier.widthIn(min = minOf(240.dp, menuMaxWidth) + MenuShadowInset * 2, max = menuMaxWidth + MenuShadowInset * 2)
                    .width(IntrinsicSize.Max).verticalScroll(rememberScrollState()).padding(MenuShadowInset)) {
                    DropdownMenuGroup(shapes = MenuDefaults.groupShape(0, 2), modifier = Modifier.fillMaxWidth()) {
                        SelectableDropdownMenuItem(selected = state.selected == WorkspaceRegistry.UNASSIGNED, text = {
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Icon(painterResource(R.drawable.ic_term_team_dashboard), null,
                                    modifier = Modifier.size(MenuDefaults.LeadingIconSize))
                                Text(stringResource(R.string.workspace_unassigned), modifier = Modifier.weight(1f))
                            }
                        }, shapes = MenuDefaults.itemShape(0, state.workspaces.size + 1), onClick = { expanded = false; select(WorkspaceRegistry.UNASSIGNED) })
                        state.workspaces.forEachIndexed { index, workspace ->
                            SelectableDropdownMenuItem(selected = state.selected == workspace.id, shapes = MenuDefaults.itemShape(index + 1, state.workspaces.size + 1), text = {
                                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    WorkspaceIcon(workspace.icon, size = MenuDefaults.LeadingIconSize)
                                    Text(workspace.name + if (workspace.temporary) " · " + stringResource(R.string.workspace_temporary) else "",
                                        modifier = Modifier.weight(1f), softWrap = true)
                                }
                            }, onClick = { expanded = false; select(workspace.id) })
                        }
                    }
                    Spacer(Modifier.height(MenuDefaults.GroupSpacing))
                    DropdownMenuGroup(shapes = MenuDefaults.groupShape(1, 2), modifier = Modifier.fillMaxWidth()) {
                        DropdownMenuItem(shape = MenuDefaults.trailingItemShape,
                            text = { Text(stringResource(R.string.workspace_create_temporary)) },
                            leadingIcon = { Icon(painterResource(R.drawable.ic_term_add), null,
                                modifier = Modifier.size(MenuDefaults.LeadingIconSize)) },
                            onClick = { expanded = false; creating = true })
                    }
                }
            } }
        }
    }
    if (creating) WorkspaceNameDialog(R.string.workspace_create_temporary, onSave = { creating = false; create(it) }, onDismiss = { creating = false })
}

/** The built-in filter's label, or null for a named workspace. Shared by Compose and Activity code. */
@StringRes
internal fun workspaceFilterLabel(selected: String): Int? = when (selected) {
    WorkspaceRegistry.ALL -> R.string.workspace_all
    WorkspaceRegistry.UNASSIGNED -> R.string.workspace_unassigned
    else -> null
}

internal fun workspaceFilterName(state: WorkspaceRegistry.State, label: (Int) -> String): String =
    workspaceFilterLabel(state.selected)?.let(label)
        ?: state.workspaces.firstOrNull { it.id == state.selected }?.name.orEmpty()

@Composable
internal fun workspaceFilterName(state: WorkspaceRegistry.State): String {
    val builtIn = workspaceFilterLabel(state.selected)?.let { stringResource(it) }
    return workspaceFilterName(state) { builtIn.orEmpty() }
}

@Composable
internal fun SessionWorkspaceMenu(expanded: Boolean, onRename: () -> Unit, onMove: () -> Unit, onDismiss: () -> Unit,
    onInfo: () -> Unit = {}, splitContent: (@Composable () -> Unit)? = null) {
    // The scroll container clips, so the groups sit inside [MenuShadowInset] to keep their shadows; the
    // position compensates so the visible menu keeps Material's placement next to its anchor.
    val menuPosition = rememberGappedMenuPosition(MenuDefaults.rememberDropdownMenuPopupPositionProvider(MenuAnchorPosition.Below),
        shadowInset = MenuShadowInset)
    DropdownMenuPopup(expanded, onDismiss, popupPositionProvider = menuPosition) {
        Column(Modifier.width(IntrinsicSize.Max).verticalScroll(rememberScrollState()).padding(MenuShadowInset)) {
        DropdownMenuGroup(shapes = MenuDefaults.groupShape(0, if (splitContent != null) 2 else 1),
            modifier = Modifier.fillMaxWidth()) {
            DropdownMenuItem(shape = MenuDefaults.leadingItemShape,
                text = { Text(stringResource(R.string.rename_session_action)) },
                leadingIcon = { Icon(painterResource(R.drawable.ic_term_toolbar_edit), null,
                    modifier = Modifier.size(MenuDefaults.LeadingIconSize)) }, onClick = onRename)
            DropdownMenuItem(shape = MenuDefaults.middleItemShape,
                text = { Text(stringResource(R.string.workspace_move)) },
                leadingIcon = { Icon(painterResource(R.drawable.ic_term_layers), null,
                    modifier = Modifier.size(MenuDefaults.LeadingIconSize)) }, onClick = onMove)
            DropdownMenuItem(shape = MenuDefaults.trailingItemShape,
                text = { Text(stringResource(R.string.session_info_title)) },
                leadingIcon = { Icon(painterResource(R.drawable.ic_term_app_info), null,
                    modifier = Modifier.size(MenuDefaults.LeadingIconSize)) }, onClick = onInfo)
        }
        if (splitContent != null) {
            Spacer(Modifier.height(MenuDefaults.GroupSpacing))
            splitContent()
        }
        }
    }
}

@Composable
internal fun WorkspaceMoveDialog(state: WorkspaceRegistry.State, sessionId: String, sessionTitle: String,
    onMove: (String?) -> Unit, onCreate: (String) -> Unit, onDismiss: () -> Unit) {
    val current = state.memberships[sessionId]
    var destination by rememberSaveable(sessionId) { mutableStateOf(current) }
    var creating by rememberSaveable(sessionId) { mutableStateOf(false) }
    val scroll = rememberScrollState()
    val validDestination = destination == null || state.workspaces.any { it.id == destination }
    if (creating) {
        WorkspaceNameDialog(R.string.workspace_create_temporary,
            onSave = { creating = false; onCreate(it) }, onDismiss = { creating = false })
        return
    }
    AlertDialog(onDismissRequest = onDismiss,
        icon = { Icon(painterResource(R.drawable.ic_term_layers), null) },
        title = { Text(stringResource(R.string.workspace_move)) }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Text(stringResource(R.string.workspace_move_description, sessionTitle))
            Column(Modifier.weight(1f, fill = false).verticalScroll(scroll).selectableGroup()) {
                SettingsGroup {
                    WorkspaceMoveChoice(stringResource(R.string.workspace_unassigned), destination == null,
                        onSelect = { destination = null },
                        icon = { Icon(painterResource(R.drawable.ic_term_team_dashboard), null) })
                    state.workspaces.forEach { workspace ->
                        WorkspaceMoveChoice(workspace.name, destination == workspace.id,
                            temporary = workspace.temporary, onSelect = { destination = workspace.id },
                            icon = { WorkspaceIcon(workspace.icon) })
                    }
                }
            }
            SettingsGroup {
                ListItem(onClick = { creating = true }, shapes = terminalListItemShapes(),
                    colors = terminalSettingsListItemColors(), verticalAlignment = Alignment.CenterVertically,
                    leadingContent = { Icon(painterResource(R.drawable.ic_term_add), null) }) {
                    Text(stringResource(R.string.workspace_create_temporary))
                }
            }
        }
    }, confirmButton = {
        Button(onClick = { onMove(destination) }, enabled = validDestination && destination != current,
            shapes = ButtonDefaults.shapes()) { Text(stringResource(R.string.workspace_move_action)) }
    }, dismissButton = {
        TextButton(onClick = onDismiss, shapes = ButtonDefaults.shapes()) { Text(stringResource(R.string.cancel)) }
    })
}

@Composable
private fun WorkspaceMoveChoice(name: String, selected: Boolean, onSelect: () -> Unit,
    icon: @Composable () -> Unit, temporary: Boolean = false) {
    ListItem(onClick = onSelect, shapes = terminalListItemShapes(), colors = terminalSettingsListItemColors(),
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth().semantics { role = Role.RadioButton; this.selected = selected },
        leadingContent = icon, trailingContent = { RadioButton(selected, onClick = null) },
        supportingContent = if (temporary) ({ Text(stringResource(R.string.workspace_temporary)) }) else null) {
        Text(name)
    }
}

@Composable
internal fun WorkspaceNameDialog(title: Int, initial: String = "", onSave: (String) -> Unit, onDismiss: () -> Unit) {
    // The shared entry dialog focuses the field, submits on Done and keeps the draft across recreation.
    val empty = stringResource(R.string.toolbar_workspace_name_empty)
    val tooLong = pluralStringResource(R.plurals.toolbar_workspace_name_too_long, WorkspaceNameMaxLength,
        WorkspaceNameMaxLength)
    val control = stringResource(R.string.toolbar_workspace_name_control)
    SettingsTextEntryDialog(stringResource(title), initial, onConfirm = { onSave(it.trim()) }, onDismiss = onDismiss,
        validate = { value ->
            when (workspaceNameProblem(value)) {
                WorkspaceNameProblem.Empty -> empty
                WorkspaceNameProblem.TooLong -> tooLong
                WorkspaceNameProblem.ControlCharacter -> control
                null -> null
            }
        }, label = stringResource(R.string.workspace_name),
        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences))
}

@Composable
internal fun WorkspacesScreen(state: WorkspaceRegistry.State?, error: String?, connected: Boolean,
    onBack: () -> Unit, onCreate: () -> Unit, onEdit: (Workspace) -> Unit, saving: Boolean = false,
    onReorder: (List<String>) -> Unit = {}, onRetry: () -> Unit = {}, onErrorShown: () -> Unit = {}) {
    var editing by rememberSaveable { mutableStateOf(false) }
    val scroll = rememberScrollState()
    var viewport by remember { mutableStateOf<Rect?>(null) }
    val enabled = connected && !saving
    // With the list loaded, an operation failure is a page snackbar; without it, the failure
    // replaces the content and offers Retry instead of an endless progress indicator.
    SettingsPageScaffold(stringResource(R.string.workspaces_title), onBack, floatingActionButton = {
        if (state?.workspaces?.isNotEmpty() == true) dev.terminal.app.SettingsEditFab(editing, { editing = it }, enabled = enabled)
    }, snackbarMessage = error.takeIf { state != null }, onSnackbarMessageShown = onErrorShown) { padding ->
        Column(Modifier.fillMaxSize().padding(padding.scrollViewport()).onGloballyPositioned { viewport = it.boundsInRoot() }
            .verticalScroll(scroll).padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 8.dp + LocalSettingsToolbarInset.current),
            verticalArrangement = Arrangement.spacedBy(20.dp)) {
            SettingsDescription(stringResource(if (editing) R.string.workspaces_edit_summary else R.string.workspaces_summary))
            if (state == null) {
                if (error != null) WorkspacesLoadError(error, onRetry)
                else LinearWavyProgressIndicator(Modifier.fillMaxWidth())
            } else {
                ProfileSection(R.string.workspaces_title) {
                    SettingsNavigationRow(stringResource(R.string.workspace_create), enabled = enabled,
                        leadingIcon = R.drawable.ic_term_add, onClick = onCreate)
                }
                if (state.workspaces.isNotEmpty()) Column(Modifier.fillMaxWidth()) {
                    SettingsSectionTitle(R.string.workspace_list)
                    SettingsReorderList(state.workspaces, editing, scroll, { viewport }, onReorder, onEdit,
                        itemId = { it.id }, itemName = { it.name }, enabled = enabled,
                        leadingIcon = { WorkspaceIcon(it.icon) },
                        supportingContent = { workspace ->
                            Text(if (workspace.temporary) stringResource(R.string.workspace_promote)
                                else pluralStringResource(R.plurals.workspace_launch_count, workspace.launches.size, workspace.launches.size))
                        })
                }
                if (state.workspaces.isEmpty()) SettingsDescription(stringResource(R.string.workspaces_empty))
            }
        }
    }
}

/** The list could not be loaded: a persistent state with its reason and a way to try again. */
@Composable
private fun WorkspacesLoadError(error: String, onRetry: () -> Unit) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        SettingsOperationError(error)
        OutlinedButton(onClick = onRetry, shapes = ButtonDefaults.shapes(), modifier = Modifier.align(Alignment.End)) {
            Text(stringResource(R.string.retry))
        }
    }
}

@Composable
internal fun WorkspaceEditScreen(requestedId: String?, state: WorkspaceRegistry.State?, profiles: List<SessionProfile>,
    error: String?, saving: Boolean, onSave: (Workspace) -> Unit, onDelete: (String) -> Unit,
    onRun: (Workspace, WorkspaceLaunch) -> Unit, onBack: () -> Unit, onErrorShown: () -> Unit = {},
    onRetry: () -> Unit = {}, applying: Boolean = false, reverts: Int = 0, onApply: (Workspace) -> Unit = {},
    onLaunchSaved: () -> Unit = {}, onLaunchOpened: () -> Unit = {}, awaitingRead: Boolean = false) {
    // Fetch by ID rather than putting the whole registry in Activity extras. A new workspace is a
    // draft that a later read never replaces. An existing one saves each change, so once no save is
    // running the runtime's copy is what the page shows (after a child edited it, or a save failed).
    var encoded by rememberSaveable { mutableStateOf<String?>(null) }
    var generation by rememberSaveable { mutableIntStateOf(0) }
    val currentApplying by rememberUpdatedState(applying)
    val defaultName = stringResource(R.string.workspace_default_name)
    LaunchedEffect(state, reverts) {
        val current = state ?: return@LaunchedEffect
        if (encoded == null) encoded = if (requestedId == null) {
            JSONObject().put("id", UUID.randomUUID().toString())
                .put("name", EnvironmentRegistry.defaultName(defaultName, current.workspaces.map { it.name })).put("temporary", false)
                .put("icon", WorkspaceIcon.DEFAULT).put("launches", JSONArray()).put("_new", true).toString()
        } else current.workspaces.firstOrNull { it.id == requestedId }?.json()?.toString()
        else if (requestedId != null && !currentApplying) current.workspaces.firstOrNull { it.id == requestedId }?.let {
            encoded = it.json().toString()
            generation++
        }
    }
    val source = encoded
    if (source != null) WorkspaceEditor(source, generation, profiles, error, saving, applying, onSave, onApply, onDelete, onRun, onBack, onErrorShown,
        onLaunchSaved, onLaunchOpened, awaitingRead)
    else SettingsPageScaffold(stringResource(R.string.workspace_settings), onBack) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp)) {
            if (state == null) {
                // A failed first read is page state with Retry, never an endless progress bar.
                if (error != null) WorkspacesLoadError(error, onRetry)
                else LinearWavyProgressIndicator(Modifier.fillMaxWidth())
            } else {
                SettingsOperationError(error)
                SettingsDescription(stringResource(R.string.workspace_missing))
            }
        }
    }
}

@Composable
private fun WorkspaceEditor(encoded: String, generation: Int, profiles: List<SessionProfile>, error: String?, saving: Boolean,
    applying: Boolean, onSave: (Workspace) -> Unit, onApply: (Workspace) -> Unit, onDelete: (String) -> Unit,
    onRun: (Workspace, WorkspaceLaunch) -> Unit, onBack: () -> Unit, onErrorShown: () -> Unit, onLaunchSaved: () -> Unit,
    onLaunchOpened: () -> Unit, awaitingRead: Boolean) {
    val original = remember(encoded) { JSONObject(encoded) }
    val newItem = original.optBoolean("_new")
    // An existing workspace saves every change at once; only a new one keeps a draft for Save.
    val immediate = !newItem
    // After a launch configuration saved the workspace, edits wait until this page has read it.
    val editable = !saving && !awaitingRead
    var name by rememberSaveable(encoded, generation) { mutableStateOf(original.getString("name")) }
    var icon by rememberSaveable(encoded, generation) { mutableStateOf(original.getString("icon")) }
    var launches by rememberSaveable(encoded, generation) { mutableStateOf(original.getJSONArray("launches").toString()) }
    var pendingLaunchId by rememberSaveable { mutableStateOf<String?>(null) }
    // A launch configuration opened while a save runs waits for it, so the child reads that save.
    var queuedLaunchDraft by rememberSaveable { mutableStateOf<String?>(null) }
    var deleting by rememberSaveable { mutableStateOf(false) }
    var editingLaunches by rememberSaveable { mutableStateOf(false) }
    val scroll = rememberScrollState()
    var viewport by remember { mutableStateOf<Rect?>(null) }
    val context = LocalContext.current
    val rows = remember(launches) { JSONArray(launches).let { json -> List(json.length()) { WorkspaceLaunch.parse(json.getJSONObject(it)) } } }
    val dirty = name != original.getString("name") || icon != original.getString("icon") || launches != original.getJSONArray("launches").toString()
    fun change(newName: String = name, newIcon: String = icon, newLaunches: List<WorkspaceLaunch> = rows) {
        name = newName
        icon = newIcon
        launches = JSONArray(newLaunches.map { it.json() }).toString()
        if (immediate) onApply(Workspace(original.getString("id"), newName.trim(), false, newLaunches, newIcon))
    }
    val launchEditor = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val expectedId = pendingLaunchId
        pendingLaunchId = null
        // A saved workspace's configuration saved itself: read it, since a child that closes
        // quickly may never have stopped this page (which would read it on restart).
        if (immediate) { onLaunchSaved(); return@rememberLauncherForActivityResult }
        if (result.resultCode == Activity.RESULT_OK && expectedId != null) {
            val next = result.data?.getStringExtra(WorkspaceLaunchEditActivity.EXTRA_DRAFT)?.let {
                runCatching { WorkspaceLaunch.parse(JSONObject(it)) }.getOrNull()
            }?.takeIf { it.id == expectedId }
            val updated = when {
                next != null -> if (rows.any { it.id == next.id }) rows.map { if (it.id == next.id) next else it } else rows + next
                result.data?.getStringExtra(WorkspaceLaunchEditActivity.EXTRA_DELETED_ID) == expectedId -> rows.filterNot { it.id == expectedId }
                else -> rows
            }
            if (updated != rows) change(newLaunches = updated)
        }
    }
    LaunchedEffect(applying, queuedLaunchDraft) {
        val draft = queuedLaunchDraft ?: return@LaunchedEffect
        if (applying) return@LaunchedEffect
        queuedLaunchDraft = null
        pendingLaunchId = JSONObject(draft).getString("id")
        if (immediate) onLaunchOpened()
        // A saved workspace's configurations save themselves; a new workspace's return a draft.
        launchEditor.launch(WorkspaceLaunchEditActivity.intent(context, draft, original.getString("id").takeIf { immediate }))
    }
    val editLaunch: (String) -> Unit = { draft -> queuedLaunchDraft = draft }
    val editing = editingLaunches && rows.isNotEmpty()
    val summary = when {
        editing -> if (immediate) R.string.workspace_launches_edit_summary_immediate else R.string.workspace_launches_edit_summary
        immediate -> R.string.workspace_edit_summary_immediate
        else -> R.string.workspace_edit_summary
    }
    SettingsEditorPage(stringResource(if (newItem) R.string.workspace_create else R.string.workspace_settings),
        stringResource(summary), error, saving, newItem, dirty,
        canSave = validWorkspaceName(name), onBack = onBack,
        onSave = { onSave(Workspace(original.getString("id"), name.trim(), false, rows, icon)) },
        onDelete = if (newItem) null else { { deleting = true } }, onErrorShown = onErrorShown, immediate = immediate,
        reorder = SettingsEditorReorder(editing = editing,
            onEditingChange = { editingLaunches = it }, scroll = scroll, onViewport = { viewport = it })) {
        ProfileSection(R.string.workspace_information) {
            SettingsTextRow(R.string.workspace_name, name, enabled = editable, valid = ::validWorkspaceName,
                confirmLabel = R.string.confirm) { if (it != name) change(newName = it) }
            WorkspaceIconSetting(icon, enabled = editable) { if (it != icon) change(newIcon = it) }
        }
        if (original.getBoolean("temporary")) SettingsDescription(stringResource(R.string.workspace_promote))
        ProfileSection(R.string.workspace_launches) {
            WorkspaceStartupLaunchesSetting(rows, profiles, enabled = editable) { updated ->
                if (updated != rows) change(newLaunches = updated)
            }
            SettingsNavigationRow(stringResource(R.string.workspace_add_launch), enabled = editable && profiles.isNotEmpty() && rows.size < 64,
                leadingIcon = R.drawable.ic_term_add, onClick = {
                    editLaunch(JSONObject().put("id", UUID.randomUUID().toString()).put("name", "")
                        .put("profileId", profiles.first().id).put("directory", "").put("_new", true).toString())
                })
        }
        if (rows.isNotEmpty()) Column(Modifier.fillMaxWidth()) {
            // The list's own Edit/Done, like other settings lists; the page toolbar keeps Save and Delete.
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                SettingsSectionTitle(R.string.workspace_launch_list, Modifier.weight(1f))
                dev.terminal.app.SettingsListEditButton(editing, { editingLaunches = it }, enabled = editable)
            }
            val launchProfiles = rows.associate { launch -> launch.id to profiles.firstOrNull { it.id == launch.profileId } }
            val names = rows.associate { launch -> launch.id to workspaceLaunchName(launch, launchProfiles[launch.id]) }
            val missingProfile = stringResource(R.string.workspace_profile_missing)
            dev.terminal.app.SettingsReorderList(rows, editing, scroll, { viewport },
                onReorder = { ids ->
                    val byId = rows.associateBy { it.id }
                    change(newLaunches = ids.mapNotNull { byId[it] })
                },
                onEdit = { launch -> editLaunch(launch.json().toString()) },
                itemId = { it.id }, itemName = { names.getValue(it.id) }, enabled = editable,
                leadingIcon = { launch -> launchProfiles[launch.id]?.let { ProfileIcon(it.icon, it.runtime.wireName) } },
                hasSupportingContent = { launch -> launch.name.isNotBlank() || launchProfiles[launch.id] == null },
                supportingContent = { launch -> Text(launchProfiles[launch.id]?.name ?: missingProfile) },
                trailingContent = { launch ->
                    val profile = launchProfiles[launch.id]
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconButton(onClick = { onRun(Workspace.parse(original), launch) },
                            // A saved workspace runs once its last change is saved.
                            enabled = !editing && !saving && !newItem && !dirty && profile != null) {
                            Icon(painterResource(R.drawable.ic_term_play_arrow),
                                stringResource(R.string.workspace_run, names.getValue(launch.id)))
                        }
                        SettingsChevron()
                    }
                })
        }
    }
    // The confirmation stays open while deleting; a failure closes it and shows the page snackbar.
    var deleteSubmitted by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(saving, error) { if (!saving && deleteSubmitted) { deleteSubmitted = false; deleting = false } }
    if (deleting) DestructiveConfirmDialog(stringResource(R.string.integ_workspace_delete_title),
        stringResource(R.string.workspace_delete_summary), stringResource(R.string.delete),
        onConfirm = { deleteSubmitted = true; onDelete(original.getString("id")) }, onDismiss = { deleting = false },
        inProgress = saving)
}

/**
 * One launch configuration. In a new workspace it is a draft returned through [onSave]. In a saved
 * workspace ([immediate]) each change goes to [onApply] at once and [saved] (the runtime's copy)
 * replaces the shown values whenever no save is running; a new configuration still uses Save.
 */
@Composable
internal fun WorkspaceLaunchEditor(encoded: String, profiles: List<SessionProfile>, onSave: (WorkspaceLaunch) -> Unit,
    onDelete: (String) -> Unit, onBack: () -> Unit, immediate: Boolean = false, saved: WorkspaceLaunch? = null,
    applying: Boolean = false, reverts: Int = 0, enabled: Boolean = true, saving: Boolean = false, error: String? = null,
    onErrorShown: () -> Unit = {}, onApply: (WorkspaceLaunch) -> Unit = {}) {
    var source by rememberSaveable { mutableStateOf(encoded) }
    var generation by rememberSaveable { mutableIntStateOf(0) }
    val original = remember(source) { JSONObject(source) }
    val newItem = original.optBoolean("_new")
    val applyEach = immediate && !newItem
    val currentApplying by rememberUpdatedState(applying)
    LaunchedEffect(saved, reverts) {
        if (applyEach && saved != null && !currentApplying) {
            source = saved.json().toString()
            generation++
        }
    }
    var name by rememberSaveable(source, generation) { mutableStateOf(original.getString("name")) }
    var profileId by rememberSaveable(source, generation) { mutableStateOf(original.getString("profileId")) }
    var directory by rememberSaveable(source, generation) { mutableStateOf(original.getString("directory")) }
    var deleting by rememberSaveable { mutableStateOf(false) }
    val dirty = name != original.getString("name") || profileId != original.getString("profileId") || directory != original.getString("directory")
    fun launch(newName: String = name, newProfileId: String = profileId, newDirectory: String = directory) =
        WorkspaceLaunch(original.getString("id"), newName.trim(), newProfileId, newDirectory,
            startWithWorkspace = original.optBoolean("startWithWorkspace"))
    fun change(newName: String = name, newProfileId: String = profileId, newDirectory: String = directory) {
        // Until the saved workspace is read there is nothing to apply the change to.
        if (applyEach && !enabled) return
        name = newName
        profileId = newProfileId
        directory = newDirectory
        if (applyEach) onApply(launch(newName, newProfileId, newDirectory))
    }
    val editable = enabled && !saving
    SettingsEditorPage(stringResource(if (newItem) R.string.workspace_add_launch else R.string.workspace_launch_settings),
        stringResource(R.string.workspace_directory_summary), error, saving, newItem, dirty,
        canSave = editable && validWorkspaceLaunchName(name) && profiles.any { it.id == profileId } && validWorkspaceDirectory(directory),
        onBack = onBack, onSave = { onSave(launch()) },
        onDelete = if (newItem) null else { { deleting = true } }, onErrorShown = onErrorShown, immediate = applyEach) {
        ProfileSection(R.string.workspace_information) {
            SettingsTextRow(R.string.workspace_launch_name, name, hint = R.string.workspace_launch_name_summary, enabled = editable,
                valid = ::validWorkspaceLaunchName) { if (it != name) change(newName = it) }
            SettingsChoiceRow(stringResource(R.string.profiles), null, profiles.map { SettingsChoice(it.name, it.id) }, profileId,
                selectedLabel = stringResource(R.string.workspace_profile_missing),
                onChange = { if (it != profileId) change(newProfileId = it) })
            SettingsTextRow(R.string.workspace_directory, directory, hint = R.string.workspace_directory_summary, enabled = editable,
                valid = ::validWorkspaceDirectory) { if (it != directory) change(newDirectory = it) }
        }
    }
    if (deleting) DestructiveConfirmDialog(stringResource(R.string.workspace_launch_delete),
        stringResource(R.string.integ_workspace_launch_delete_message), stringResource(R.string.delete),
        onConfirm = { deleting = false; onDelete(original.getString("id")) }, onDismiss = { deleting = false })
}

internal const val WorkspaceNameMaxLength = 128

internal enum class WorkspaceNameProblem { Empty, TooLong, ControlCharacter }

internal fun workspaceNameProblem(value: String): WorkspaceNameProblem? = when {
    value.isBlank() -> WorkspaceNameProblem.Empty
    value.length > WorkspaceNameMaxLength -> WorkspaceNameProblem.TooLong
    value.any(Char::isISOControl) -> WorkspaceNameProblem.ControlCharacter
    else -> null
}

private fun validWorkspaceName(value: String) = workspaceNameProblem(value) == null
private fun validWorkspaceLaunchName(value: String) = value.length <= 128 && value.none(Char::isISOControl)
private fun validWorkspaceDirectory(value: String) = (value.isEmpty() || value.startsWith('/')) && value.length <= 4096 && value.none(Char::isISOControl)

@Composable
internal fun workspaceLaunchName(launch: WorkspaceLaunch, profile: SessionProfile?): String =
    launch.name.ifBlank { profile?.name ?: stringResource(R.string.workspace_launch_default_name) }
