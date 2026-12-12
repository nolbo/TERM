@file:OptIn(androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)

package dev.terminal.app

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import androidx.annotation.StringRes
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import dev.terminal.app.ui.DestructiveConfirmDialog
import dev.terminal.app.ui.settingsItemColor
import dev.terminal.app.ui.SettingsChevron
import dev.terminal.app.ui.LocalTerminalMonospaceFontFamily
import dev.terminal.app.ui.SettingsPageScaffold
import dev.terminal.app.ui.LocalSettingsToolbarInset
import dev.terminal.app.ui.scrollViewport
import dev.terminal.app.ui.SettingsSectionTitle
import dev.terminal.app.ui.SettingsTextEntryDialog
import dev.terminal.app.ui.SettingsValueListItem
import dev.terminal.app.ui.TerminalActivity
import dev.terminal.app.ui.TerminalHapticPreferences
import dev.terminal.app.ui.SettingsGroup
import dev.terminal.app.ui.requireRuntime
import dev.terminal.app.ui.settingsItemSurface
import dev.terminal.app.ui.terminalSettingsListItemColors
import dev.terminal.app.ui.terminalListItemShapes
import dev.terminal.runtime.ipc.IRuntimeService
import dev.terminal.runtime.power.WakePolicyStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class SettingsDetailActivity : TerminalActivity() {
    private val terminalPreferences by lazy { getSharedPreferences(TERMINAL_PREFERENCES, MODE_PRIVATE) }
    private val runtimePreferences by lazy { getSharedPreferences(RUNTIME_PREFERENCES, MODE_PRIVATE) }
    private val category get() = intent.getStringExtra(EXTRA_CATEGORY) ?: APPEARANCE
    private val taskNotificationPermission = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.RequestPermission()) { granted ->
        if (!granted) pageMessage = getString(R.string.session_task_permission_required)
    }
    private val runtimeBinding = RuntimeServiceBinding(this, onConnected = { syncRuntimeSettings() })
    private val runtime: IRuntimeService? get() = runtimeBinding.runtime
    private var wakePolicy by mutableStateOf(DEFAULT_WAKE_POLICY)
    private var customFonts by mutableStateOf(emptyList<CustomTerminalFont>())
    private var pendingCustomFontStyle = CustomTerminalFontStyle.REGULAR
    private var batteryOptimizationsIgnored by mutableStateOf(false)
    private var paletteSelection by mutableStateOf("DROID_DARK")
    private var lightPaletteSelection by mutableStateOf(TerminalAppearance.DEFAULT_LIGHT_PALETTE)
    /** One-shot page snackbar message (operation results and failures). */
    private var pageMessage by mutableStateOf<String?>(null)
    /** Font imports outlive recreation so a rotation neither loses the copy nor its progress. */
    private val fontImports by lazy { ViewModelProvider(this)[CustomFontImportModel::class.java] }

    private val customFontPicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri ?: return@registerForActivityResult
        // The app keeps its own copy; no lasting grant to the source document is needed.
        fontImports.import(this, terminalPreferences, uri, pendingCustomFontStyle)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // The picker result can reach a recreated Activity; keep the style it was opened for.
        savedInstanceState?.getString(STATE_PENDING_FONT_STYLE)
            ?.let { name -> CustomTerminalFontStyle.entries.firstOrNull { it.name == name } }
            ?.let { pendingCustomFontStyle = it }
        diagnosticsDestination(category)?.let { destination ->
            startActivity(Intent(this, destination))
            finish()
            return
        }
        if (UserspaceLinuxSettingsActivity.owns(category)) {
            startActivity(Intent(this, UserspaceLinuxSettingsActivity::class.java)
                .putExtra(EXTRA_CATEGORY, category).putExtra(EXTRA_SECTION_INDEX, intent.getIntExtra(EXTRA_SECTION_INDEX, 0)))
            finish()
            return
        }
        // Old task entries can still point to a removed tool's settings screen; command history
        // has no settings of its own and is described on the toolbar screen.
        if (category in listOf("toolbar-clipboard", "toolbar-commands", "toolbar-memory", "toolbar-history")) {
            intent.putExtra(EXTRA_CATEGORY, TOOLBAR)
        }
        if (category == "native") {
            intent.putExtra(EXTRA_CATEGORY, TERMINAL).putExtra(EXTRA_SECTION_INDEX, 0)
        }
        if (category == AVF && !SessionProfiles(this).hasAvfPrivileges()) {
            finish()
            return
        }
        // Labs has no rows where ue2 is already the default engine (4 KiB-page devices).
        if (category == LABS && !LabsSettings.visible(dev.terminal.runtime.rootless.RootlessEnginePolicy.deviceDefaultEngine)) {
            finish()
            return
        }
        wakePolicy = runtimePreferences.getString(KEY_WAKE_POLICY, DEFAULT_WAKE_POLICY) ?: DEFAULT_WAKE_POLICY
        customFonts = CustomTerminalFontStore(this).migrated(terminalPreferences)
        compose {
            when (category) {
                TOOLBAR -> ToolbarSettings(terminalPreferences, { finish() }) { screen ->
                    startActivity(Intent(this, SettingsDetailActivity::class.java).putExtra(EXTRA_CATEGORY, screen))
                }
                "toolbar-sessions" ->
                    dev.terminal.app.ui.ToolbarToolSettings(category, terminalPreferences, onBack = { finish() })
                HOTKEYS -> HotkeySettings(terminalPreferences) { finish() }
                else -> DetailScreen()
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_PENDING_FONT_STYLE, pendingCustomFontStyle.name)
    }

    override fun onResume() {
        super.onResume()
        batteryOptimizationsIgnored = getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)
        paletteSelection = terminalPreferences.getString(KEY_PALETTE, "DROID_DARK") ?: "DROID_DARK"
        lightPaletteSelection = terminalPreferences.getString(TerminalAppearance.KEY_LIGHT_PALETTE, null)
            ?: TerminalAppearance.DEFAULT_LIGHT_PALETTE
    }

    private fun openBatteryOptimizationSettings() {
        val request = if (batteryOptimizationsIgnored) Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
        else Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.fromParts("package", packageName, null))
        runCatching { startActivity(request) }.recoverCatching {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }.onFailure {
            pageMessage = getString(R.string.battery_optimization_settings_unavailable)
        }
    }

    override fun onStart() {
        super.onStart()
        if (isFinishing) return
        if (category == AVF && !SessionProfiles(this).hasAvfPrivileges()) {
            finish()
            return
        }
    }

    private fun saveRuntimeInt(key: String, value: Int) {
        runtimePreferences.edit().putInt(key, value).apply()
        syncRuntimeSettings()
    }

    private fun saveRuntimeBoolean(key: String, value: Boolean) {
        runtimePreferences.edit().putBoolean(key, value).apply()
        syncRuntimeSettings()
    }

    /** Saved settings are pushed again whenever the runtime service (re)connects. */
    private fun syncRuntimeSettings() {
        val service = runtime ?: return
        runCatching {
            service.setAvfSettings(
                runtimePreferences.getInt(KEY_AVF_MEMORY, 0),
                runtimePreferences.getInt(KEY_AVF_CPU, 1),
                runtimePreferences.getBoolean(KEY_AVF_PROTECTED, false),
                runtimePreferences.getBoolean(KEY_AVF_NETWORK, true),
            )
            service.setNativeSessionSettings(
                runtimePreferences.getString(KEY_NATIVE_TERM, DEFAULT_TERMINAL_TYPE) ?: DEFAULT_TERMINAL_TYPE,
                runtimePreferences.getBoolean(KEY_NATIVE_LOGIN, true),
            )
            service.setSessionTaskNotifications(runtimePreferences.getBoolean(dev.terminal.runtime.notifications.SessionNotificationSettings.KEY_ENABLED, false))
            service.setKittyRemoteControl(runtimePreferences.getBoolean(KEY_KITTY_REMOTE, false))
            service.setKittyGraphicsCompatibility(runtimePreferences.getBoolean(KEY_KITTY_GRAPHICS, false))
            service.setWakePolicy(savedWakePolicy(this@SettingsDetailActivity))
        }
    }

    /** The choice is saved first; when the service cannot take it now, it is applied on reconnect. */
    private fun applyWakePolicy(policy: String) {
        wakePolicy = policy
        runtimePreferences.edit().putString(KEY_WAKE_POLICY, policy).apply()
        runCatching { requireRuntime(runtime).setWakePolicy(policy) }.onFailure {
            android.util.Log.w("TERM", "Wake policy not applied yet", it)
            pageMessage = getString(R.string.settings_wake_policy_pending)
        }
    }

    @Composable
    private fun DetailScreen() {
        val title = stringResource(
            when (category) {
                LANGUAGE -> R.string.settings_language_title
                APPEARANCE -> R.string.settings_appearance_title
                AVF -> R.string.settings_avf_title
                AVF_IMAGE -> R.string.avf_image_section
                LABS -> R.string.settings_labs_title
                else -> R.string.settings_terminal_title
            },
        )
        val description = stringResource(
            when (category) {
                LANGUAGE -> R.string.settings_language_description
                APPEARANCE -> R.string.settings_appearance_description
                AVF -> R.string.settings_avf_description
                AVF_IMAGE -> R.string.avf_image_settings_description
                LABS -> R.string.settings_labs_description
                else -> R.string.settings_terminal_description
            },
        )
        val listState = rememberLazyListState(initialFirstVisibleItemIndex =
            intent.getIntExtra(EXTRA_SECTION_INDEX, 0).coerceAtLeast(0))
        var fontStyle by rememberSaveable { mutableStateOf(CustomTerminalFontStyle.REGULAR) }
        var editingFonts by rememberSaveable { mutableStateOf(false) }
        // "STYLE\nid" of the font awaiting delete confirmation.
        var fontToDelete by rememberSaveable { mutableStateOf<String?>(null) }
        var viewport by remember { mutableStateOf<androidx.compose.ui.geometry.Rect?>(null) }
        val fontListVisible by remember {
            derivedStateOf { listState.layoutInfo.visibleItemsInfo.any { it.key == CUSTOM_FONTS_ITEM } }
        }
        val importedFonts = fontImports.completed
        LaunchedEffect(importedFonts) {
            if (importedFonts > 0) customFonts = customTerminalFonts(terminalPreferences)
        }
        val importFailure = fontImports.failure
        LaunchedEffect(importFailure) {
            importFailure?.let {
                pageMessage = getString(it)
                fontImports.failure = null
            }
        }
        // The font list sits among other sections: offer its Edit FAB while that section is on screen.
        val fontEditAvailable = category == APPEARANCE &&
            (editingFonts || fontListVisible && customFonts.any { it.style == fontStyle })
        SettingsPageScaffold(title, { finish() }, floatingActionButton = {
            if (fontEditAvailable) SettingsEditFab(editingFonts, { editingFonts = it })
        }, snackbarMessage = pageMessage, onSnackbarMessageShown = { pageMessage = null }) { padding ->
            LazyColumn(
                Modifier.fillMaxSize().padding(padding.scrollViewport()).onGloballyPositioned { viewport = it.boundsInRoot() },
                state = listState,
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 16.dp + LocalSettingsToolbarInset.current),
                verticalArrangement = Arrangement.spacedBy(20.dp),
            ) {
                item {
                    Text(
                        description,
                        modifier = Modifier.padding(horizontal = 4.dp),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                when (category) {
                    LANGUAGE -> languageItems()
                    APPEARANCE -> appearanceItems(fontStyle, { fontStyle = it }, editingFonts, listState, { viewport },
                        importing = fontImports.importing,
                        onRemove = { font -> fontToDelete = fontDeleteKey(font) })
                    AVF -> avfItems()
                    AVF_IMAGE -> avfImageItems()
                    LABS -> labsItems()
                    else -> terminalItems()
                }
            }
        }
        val pendingDelete = fontToDelete?.let { key -> customFonts.firstOrNull { fontDeleteKey(it) == key } }
        if (fontToDelete != null && pendingDelete == null) LaunchedEffect(fontToDelete) { fontToDelete = null }
        pendingDelete?.let { font ->
            DestructiveConfirmDialog(
                title = stringResource(R.string.settings_font_delete_title),
                message = stringResource(R.string.settings_font_delete_message, font.name),
                confirmLabel = stringResource(R.string.delete),
                onConfirm = {
                    removeCustomFont(font)
                    fontToDelete = null
                },
                onDismiss = { fontToDelete = null },
                icon = R.drawable.ic_term_delete,
            )
        }
    }

    private fun fontDeleteKey(font: CustomTerminalFont) = "${font.style.name}\n${font.uri}"

    private fun androidx.compose.foundation.lazy.LazyListScope.languageItems() {
        item {
            SettingsSection(R.string.settings_language_title) {
                ChoiceSetting(
                    R.string.settings_language,
                    R.string.settings_language_support,
                    AppLanguage.entries.map { Choice(it.label, it.name) },
                    AppLanguage.selected().name,
                ) { value ->
                    AppLanguage.valueOf(value).apply(this@SettingsDetailActivity)
                }
            }
        }
    }

    /** Search indices: Userspace Linux is section 1 (the description is item 0). */
    private fun androidx.compose.foundation.lazy.LazyListScope.labsItems() {
        if (!LabsSettings.ue2SwitchVisible(dev.terminal.runtime.rootless.RootlessEnginePolicy.deviceDefaultEngine)) return
        item {
            SettingsSection(R.string.settings_userspace_title) {
                BooleanSetting(R.string.labs_ue2_engine, R.string.labs_ue2_engine_support,
                    LabsSettings.ue2Enabled(terminalPreferences)) {
                    LabsSettings.setUe2Enabled(terminalPreferences, it)
                }
            }
        }
    }

    private fun androidx.compose.foundation.lazy.LazyListScope.appearanceItems(
        selectedStyle: CustomTerminalFontStyle,
        onStyle: (CustomTerminalFontStyle) -> Unit,
        editingFonts: Boolean,
        listState: androidx.compose.foundation.lazy.LazyListState,
        viewport: () -> androidx.compose.ui.geometry.Rect?,
        importing: Boolean,
        onRemove: (CustomTerminalFont) -> Unit,
    ) {
        item {
            SettingsSection(R.string.section_terminal_layout) {
                IntegerSetting(
                    TerminalAppearance.KEY_PADDING,
                    R.string.terminal_padding,
                    R.string.terminal_padding_support,
                    R.string.unit_dp,
                    TerminalAppearance.paddingDp(terminalPreferences),
                    TerminalAppearance.PADDING_RANGE,
                ) {
                    terminalPreferences.edit().putInt(TerminalAppearance.KEY_PADDING, it).apply()
                }
            }
        }
        item {
            SettingsSection(R.string.section_text) {
                IntegerSetting(
                    KEY_FONT_SIZE,
                    R.string.font_size,
                    R.string.font_size_support,
                    R.string.unit_sp,
                    terminalPreferences.getInt(KEY_FONT_SIZE, TerminalAppearance.DEFAULT_FONT_SIZE_SP),
                    SessionFontSizes.MIN_FONT_SIZE_SP..SessionFontSizes.MAX_FONT_SIZE_SP,
                    preview = { size ->
                        // Live sample of the entered size; nothing while the draft is invalid.
                        Text("$ echo TERM", Modifier.padding(top = 8.dp, start = 4.dp),
                            fontFamily = LocalTerminalMonospaceFontFamily.current, fontSize = size.sp, maxLines = 1)
                    },
                ) {
                    terminalPreferences.edit().putInt(KEY_FONT_SIZE, it).apply()
                }
            }
        }
        item(key = CUSTOM_FONTS_ITEM) {
            val visibleFonts = customFonts.filter { it.style == selectedStyle }
            val styleLabel = stringResource(if (selectedStyle == CustomTerminalFontStyle.ITALIC) R.string.custom_font_style_italic else R.string.custom_font_style_regular)
            Column(verticalArrangement = Arrangement.spacedBy(20.dp)) {
                SettingsSection(R.string.section_custom_fonts) {
                    SecondaryTabRow(
                        selectedTabIndex = CustomTerminalFontStyle.entries.indexOf(selectedStyle),
                        modifier = Modifier.fillMaxWidth().settingsItemSurface(),
                        containerColor = settingsItemColor,
                        divider = {},
                    ) {
                        CustomTerminalFontStyle.entries.forEach { style ->
                            Tab(
                                selected = selectedStyle == style,
                                onClick = { onStyle(style) },
                                text = {
                                    Text(stringResource(if (style == CustomTerminalFontStyle.ITALIC) R.string.custom_font_style_italic else R.string.custom_font_style_regular))
                                },
                            )
                        }
                    }
                    ActionSetting(
                        if (selectedStyle == CustomTerminalFontStyle.ITALIC) R.string.add_italic_font else R.string.add_custom_font,
                        if (importing) R.string.settings_font_importing
                        else if (selectedStyle == CustomTerminalFontStyle.ITALIC) R.string.add_italic_font_support else R.string.add_custom_font_support,
                        enabled = !importing && !editingFonts,
                        busy = importing,
                    ) { openCustomFontPicker(selectedStyle) }
                    if (visibleFonts.isEmpty()) InfoSetting(R.string.no_custom_fonts, R.string.no_custom_fonts_support)
                }
                if (visibleFonts.isNotEmpty()) Column(Modifier.fillMaxWidth()) {
                    SettingsSectionTitle(R.string.custom_font_list)
                    EditModeVisibility(editingFonts) {
                        Text(stringResource(R.string.custom_fonts_edit_summary), Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp),
                            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    SettingsReorderList(visibleFonts, editingFonts, listState, viewport,
                        onReorder = { ids -> reorderCustomFonts(selectedStyle, ids) }, onEdit = null,
                        itemId = { it.uri }, itemName = { it.name }, leadingIcon = null,
                        supportingContent = { font ->
                            Text(stringResource(R.string.custom_font_priority, styleLabel, visibleFonts.indexOf(font) + 1))
                        },
                        trailingContent = { font ->
                            IconButton(onClick = { onRemove(font) }, shapes = IconButtonDefaults.shapes(), enabled = !editingFonts) {
                                Icon(painterResource(R.drawable.ic_term_delete), stringResource(R.string.remove_custom_font, font.name))
                            }
                        })
                }
            }
        }
        item {
            SettingsSection(R.string.section_palette) {
                ChoiceSetting(
                    R.string.color_palette,
                    R.string.color_palette_support,
                    listOf(
                        Choice(R.string.palette_neutral_dark, "DROID_DARK"),
                        Choice(R.string.palette_solarized_dark, "SOLARIZED_DARK"),
                        Choice(R.string.palette_amoled, "AMOLED"),
                        Choice(R.string.palette_custom, TerminalAppearance.CUSTOM_PALETTE),
                    ),
                    paletteSelection,
                ) { paletteSelection = it; terminalPreferences.edit().putString(KEY_PALETTE, it).apply() }
                ActionSetting(R.string.customize_palette, R.string.customize_palette_support) {
                    startActivity(Intent(this@SettingsDetailActivity, PaletteEditorActivity::class.java))
                }
                BooleanSetting(R.string.use_light_palette, R.string.use_light_palette_support,
                    terminalPreferences.getBoolean(TerminalAppearance.KEY_USE_LIGHT_PALETTE, false)) {
                    terminalPreferences.edit().putBoolean(TerminalAppearance.KEY_USE_LIGHT_PALETTE, it).apply()
                }
                ChoiceSetting(
                    R.string.light_palette,
                    R.string.light_palette_support,
                    listOf(
                        Choice(R.string.palette_term_light, TerminalAppearance.DEFAULT_LIGHT_PALETTE),
                        Choice(R.string.palette_solarized_light, "SOLARIZED_LIGHT"),
                        Choice(R.string.palette_custom, TerminalAppearance.CUSTOM_PALETTE),
                    ),
                    lightPaletteSelection,
                ) { lightPaletteSelection = it; terminalPreferences.edit().putString(TerminalAppearance.KEY_LIGHT_PALETTE, it).apply() }
                ActionSetting(R.string.customize_light_palette, R.string.customize_palette_support) {
                    startActivity(Intent(this@SettingsDetailActivity, PaletteEditorActivity::class.java)
                        .putExtra(PaletteEditorActivity.EXTRA_LIGHT, true))
                }
            }
        }
    }

    private fun androidx.compose.foundation.lazy.LazyListScope.avfItems() {
        item {
            SettingsSection(R.string.section_resources) {
                IntegerSetting(KEY_AVF_MEMORY, R.string.memory, R.string.avf_memory_support, R.string.unit_mib,
                    runtimePreferences.getInt(KEY_AVF_MEMORY, 0), AVF_MANUAL_MEMORY_RANGE, zeroIsAutomatic = true) {
                    saveRuntimeInt(KEY_AVF_MEMORY, it)
                }
                ChoiceSetting(R.string.virtual_cpu, R.string.virtual_cpu_support,
                    listOf(Choice(R.string.avf_cpu_single, "1"), Choice(R.string.avf_cpu_host, "2")),
                    dev.terminal.runtime.avf.AvfResourcePolicy.cpuTopology(runtimePreferences.getInt(KEY_AVF_CPU, 1)).toString()) {
                    saveRuntimeInt(KEY_AVF_CPU, it.toInt())
                }
                BooleanSetting(R.string.protected_vm, R.string.protected_vm_support, runtimePreferences.getBoolean(KEY_AVF_PROTECTED, false)) {
                    saveRuntimeBoolean(KEY_AVF_PROTECTED, it)
                }
                BooleanSetting(R.string.guest_network, R.string.guest_network_support, runtimePreferences.getBoolean(KEY_AVF_NETWORK, true)) {
                    saveRuntimeBoolean(KEY_AVF_NETWORK, it)
                }
            }
        }
        item {
            SettingsSection(R.string.section_execution) {
                ActionSetting(R.string.local_services_title, R.string.local_services_summary) {
                    startActivity(LocalServicesActivity.intent(this@SettingsDetailActivity))
                }
            }
        }
    }

    private fun androidx.compose.foundation.lazy.LazyListScope.avfImageItems() {
        item {
            SettingsSection(R.string.storage_title) {
                ActionSetting(R.string.storage_title, R.string.avf_image_profile_support) {
                    startActivity(Intent(this@SettingsDetailActivity, EnvironmentActivity::class.java))
                }
            }
        }
    }

    /**
     * Section order (search indices, description = item 0): 1 display and toolbar, 2 shell,
     * 3 links and notifications, 4 kitty, 5 history, 6 haptics, 7 background, 8 devices,
     * 9 Android permissions. Keep [dev.terminal.app.ui.settingsSearchEntries] in sync.
     */
    private fun androidx.compose.foundation.lazy.LazyListScope.terminalItems() {
        item {
            SettingsSection(R.string.settings_section_display_toolbar) {
                // The top session area is not part of the bottom toolbar; its settings sit beside it.
                ActionSetting(R.string.session_area, R.string.session_area_summary) {
                    startActivity(Intent(this@SettingsDetailActivity, SettingsDetailActivity::class.java)
                        .putExtra(EXTRA_CATEGORY, "toolbar-sessions"))
                }
                ActionSetting(R.string.toolbar_settings, R.string.toolbar_settings_summary) {
                    startActivity(Intent(this@SettingsDetailActivity, SettingsDetailActivity::class.java)
                        .putExtra(EXTRA_CATEGORY, TOOLBAR))
                }
                ActionSetting(R.string.settings_appearance_title, R.string.settings_appearance_summary) {
                    startActivity(Intent(this@SettingsDetailActivity, SettingsDetailActivity::class.java)
                        .putExtra(EXTRA_CATEGORY, APPEARANCE))
                }
                BooleanSetting(
                    R.string.follow_tui_background,
                    R.string.follow_tui_background_support,
                    terminalPreferences.getBoolean(TerminalAppearance.KEY_FOLLOW_TUI_BACKGROUND, false),
                ) { terminalPreferences.edit().putBoolean(TerminalAppearance.KEY_FOLLOW_TUI_BACKGROUND, it).apply() }
            }
        }
        item {
            SettingsSection(R.string.section_shell) {
                ChoiceSetting(
                    R.string.terminal_type,
                    R.string.terminal_type_support,
                    listOf(Choice(R.string.term_xterm_256, "xterm-256color"), Choice(R.string.term_xterm, "xterm"), Choice(R.string.term_screen_256, "screen-256color")),
                    runtimePreferences.getString(KEY_NATIVE_TERM, "xterm-256color") ?: "xterm-256color",
                ) {
                    runtimePreferences.edit().putString(KEY_NATIVE_TERM, it).apply()
                    syncRuntimeSettings()
                }
                BooleanSetting(R.string.login_shell, R.string.login_shell_support, runtimePreferences.getBoolean(KEY_NATIVE_LOGIN, true)) {
                    saveRuntimeBoolean(KEY_NATIVE_LOGIN, it)
                }
            }
        }
        item {
            SettingsSection(R.string.settings_section_links_notifications) {
                BooleanSetting(R.string.terminal_open_links, R.string.terminal_open_links_support,
                    terminalPreferences.getBoolean(KEY_OPEN_LINKS, false)) {
                    terminalPreferences.edit().putBoolean(KEY_OPEN_LINKS, it).apply()
                }
                BooleanSetting(R.string.session_task_notifications, R.string.session_task_notifications_support,
                    runtimePreferences.getBoolean(dev.terminal.runtime.notifications.SessionNotificationSettings.KEY_ENABLED, false)) { enabled ->
                    saveRuntimeBoolean(dev.terminal.runtime.notifications.SessionNotificationSettings.KEY_ENABLED, enabled)
                    if (enabled && android.os.Build.VERSION.SDK_INT >= 33 &&
                        checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                        taskNotificationPermission.launch(android.Manifest.permission.POST_NOTIFICATIONS)
                    }
                }
                ActionSetting(R.string.session_task_system_settings, R.string.session_task_permission_required) {
                    startActivity(Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                        .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, packageName))
                }
            }
        }
        item {
            SettingsSection(R.string.settings_section_kitty) {
                BooleanSetting(R.string.kitty_remote_control, R.string.kitty_remote_control_support,
                    runtimePreferences.getBoolean(KEY_KITTY_REMOTE, false)) {
                    saveRuntimeBoolean(KEY_KITTY_REMOTE, it)
                }
                BooleanSetting(R.string.kitty_graphics_compatibility, R.string.kitty_graphics_compatibility_support,
                    runtimePreferences.getBoolean(KEY_KITTY_GRAPHICS, false)) {
                    saveRuntimeBoolean(KEY_KITTY_GRAPHICS, it)
                }
            }
        }
        item {
            SettingsSection(R.string.section_history) {
                BooleanSetting(
                    R.string.smooth_scrolling,
                    R.string.smooth_scrolling_support,
                    terminalPreferences.getBoolean(KEY_SMOOTH_SCROLLING, false),
                ) {
                    terminalPreferences.edit().putBoolean(KEY_SMOOTH_SCROLLING, it).apply()
                }
                IntegerSetting(KEY_SCROLLBACK, R.string.scrollback, R.string.scrollback_support, R.string.unit_rows, terminalPreferences.getInt(KEY_SCROLLBACK, 10_000), 1_000..100_000) {
                    terminalPreferences.edit().putInt(KEY_SCROLLBACK, it).apply()
                }
            }
        }
        item {
            SettingsSection(R.string.section_haptics) {
                BooleanSetting(
                    R.string.haptic_feedback,
                    R.string.haptic_feedback_support,
                    terminalPreferences.getBoolean(TerminalHapticPreferences.KEY_ENABLED, true),
                ) {
                    terminalPreferences.edit().putBoolean(TerminalHapticPreferences.KEY_ENABLED, it).apply()
                }
                BooleanSetting(
                    R.string.haptic_scroll,
                    R.string.haptic_scroll_support,
                    terminalPreferences.getBoolean(TerminalHapticPreferences.KEY_SCROLL, false),
                ) {
                    terminalPreferences.edit().putBoolean(TerminalHapticPreferences.KEY_SCROLL, it).apply()
                }
            }
        }
        item {
            SettingsSection(R.string.section_background_execution) {
                ChoiceSetting(
                    R.string.wake_policy,
                    R.string.wake_policy_support,
                    listOf(Choice(R.string.wake_always, "ALWAYS_AWAKE"), Choice(R.string.wake_keep_work, "KEEP_ACTIVE_WORK_RUNNING"), Choice(R.string.wake_battery_optimized, "BATTERY_OPTIMIZED")),
                    wakePolicy,
                ) { applyWakePolicy(it) }
                ActionSetting(
                    R.string.battery_optimization,
                    if (batteryOptimizationsIgnored) R.string.battery_optimization_allowed else R.string.battery_optimization_required,
                    action = ::openBatteryOptimizationSettings,
                )
            }
        }
        item {
            SettingsSection(R.string.settings_section_devices) {
                ActionSetting(R.string.usb_title, R.string.usb_summary) {
                    startActivity(Intent(this@SettingsDetailActivity, UsbDevicesActivity::class.java))
                }
            }
        }
        item {
            SettingsSection(R.string.android_permissions) {
                BooleanSetting(R.string.native_clipboard_write, R.string.native_clipboard_write_support,
                    nativeClipboardEnabled(this@SettingsDetailActivity)) {
                    setNativeClipboardEnabled(this@SettingsDetailActivity, it)
                }
                ActionSetting(R.string.android_permissions, R.string.android_permissions_support) {
                    startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
                }
            }
        }
    }

    private fun updateCustomFonts(fonts: List<CustomTerminalFont>) {
        customFonts = fonts
        saveCustomTerminalFonts(terminalPreferences, fonts)
    }

    private fun openCustomFontPicker(style: CustomTerminalFontStyle) {
        pendingCustomFontStyle = style
        customFontPicker.launch(arrayOf("font/*", "application/font-sfnt", "application/x-font-ttf", "application/x-font-opentype"))
    }

    private fun reorderCustomFonts(style: CustomTerminalFontStyle, ids: List<String>) {
        updateCustomFonts(reorderCustomTerminalFonts(customFonts, style, ids))
    }

    private fun removeCustomFont(font: CustomTerminalFont) {
        val remaining = removeCustomTerminalFont(customFonts, font)
        updateCustomFonts(remaining)
        TerminalAppearance.invalidateCustomFonts()
        // The app-owned copy goes only when no style still lists it.
        if (remaining.none { it.uri == font.uri }) CustomTerminalFontStore(this).remove(font.uri)
    }

    @Composable
    private fun SettingsSection(@StringRes title: Int, content: @Composable ColumnScope.() -> Unit) {
        Column(Modifier.fillMaxWidth()) {
            SettingsSectionTitle(title)
            SettingsGroup(content = content)
        }
    }

    /**
     * Number row with the foundation entry dialog (focused field, number keyboard, rule shown
     * under the field). [zeroIsAutomatic] also accepts 0, shown as "automatic", besides [range].
     */
    @Composable
    private fun IntegerSetting(stateKey: String, @StringRes title: Int, @StringRes supporting: Int, @StringRes suffix: Int, initial: Int, range: IntRange, zeroIsAutomatic: Boolean = false,
        preview: (@Composable (value: Int) -> Unit)? = null, onSave: (Int) -> Unit) {
        var committed by rememberSaveable(stateKey, "committed") { mutableIntStateOf(initial) }
        var dialogVisible by rememberSaveable(stateKey, "dialog") { mutableStateOf(false) }
        val unit = stringResource(suffix)
        val titleText = stringResource(title)
        val rule = if (zeroIsAutomatic) stringResource(R.string.settings_value_auto_or_range, range.first, range.last)
            else stringResource(R.string.range_support, range.first, range.last)
        SettingsValueListItem(
            title = titleText,
            supporting = stringResource(supporting),
            value = if (zeroIsAutomatic && committed == 0) stringResource(R.string.avf_memory_auto) else "$committed $unit",
            onClick = { dialogVisible = true },
        )
        if (dialogVisible) {
            SettingsTextEntryDialog(
                title = titleText,
                initial = committed.toString(),
                onConfirm = { text ->
                    integerSettingValue(text, range, zeroIsAutomatic)?.let {
                        committed = it
                        onSave(it)
                        dialogVisible = false
                    }
                },
                onDismiss = { dialogVisible = false },
                validate = { if (integerSettingValue(it, range, zeroIsAutomatic) == null) rule else null },
                hint = rule,
                suffix = unit,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                preview = preview?.let { show ->
                    @Composable { draft: String -> integerSettingValue(draft, range, zeroIsAutomatic)?.let { show(it) } }
                },
            )
        }
    }

    @Composable
    private fun BooleanSetting(@StringRes title: Int, @StringRes supporting: Int, initial: Boolean, enabled: Boolean = true, onChange: (Boolean) -> Unit) {
        var checked by rememberSaveable { mutableStateOf(initial) }
        val toggle = { checked = !checked; onChange(checked) }
        ListItem(
            onClick = toggle,
            enabled = enabled,
            supportingContent = { Text(stringResource(supporting)) },
            trailingContent = { Switch(checked = checked, onCheckedChange = null, enabled = enabled) },
            verticalAlignment = Alignment.CenterVertically,
            shapes = terminalListItemShapes(),
            colors = preferenceListItemColors(),
            // The row is the single toggle: expose its switch role and on/off state to TalkBack.
            modifier = Modifier.fillMaxWidth().semantics {
                role = Role.Switch
                toggleableState = ToggleableState(checked)
            },
        ) { Text(stringResource(title)) }
    }

    @Composable
    private fun ChoiceSetting(@StringRes title: Int, @StringRes supporting: Int, choices: List<Choice>, initial: String, onChange: (String) -> Unit) {
        var selected by rememberSaveable(initial) { mutableStateOf(initial) }
        dev.terminal.app.ui.SettingsChoiceRow(
            title = stringResource(title), supporting = stringResource(supporting),
            choices = choices.map { dev.terminal.app.ui.SettingsChoice(stringResource(it.label), it.value) },
            selected = selected,
        ) { selected = it; onChange(it) }
    }

    @Composable
    private fun ActionSetting(@StringRes title: Int, @StringRes supporting: Int?, supportingText: String? = null,
        enabled: Boolean = true, busy: Boolean = false, action: () -> Unit) {
        ListItem(
            onClick = action,
            enabled = enabled,
            supportingContent = { Text(supportingText ?: supporting?.let { stringResource(it) }.orEmpty()) },
            trailingContent = {
                if (busy) CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
                else SettingsChevron()
            },
            verticalAlignment = Alignment.CenterVertically,
            shapes = terminalListItemShapes(),
            colors = preferenceListItemColors(),
            modifier = Modifier.fillMaxWidth(),
        ) { Text(stringResource(title)) }
    }

    @Composable
    private fun InfoSetting(@StringRes title: Int, @StringRes supporting: Int) {
        Column(
            Modifier.fillMaxWidth().settingsItemSurface().padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(stringResource(title), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(stringResource(supporting), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }

    @Composable
    private fun preferenceListItemColors() = terminalSettingsListItemColors()

    private data class Choice(@param:StringRes val label: Int, val value: String)

    companion object {
        const val EXTRA_CATEGORY = "category"
        const val EXTRA_SECTION_INDEX = "section-index"
        private const val CUSTOM_FONTS_ITEM = "custom-fonts"
        const val HOTKEYS = "hotkeys"
        const val TOOLBAR = "toolbar"
        const val LANGUAGE = "language"
        const val APPEARANCE = "appearance"
        const val AVF = "avf"
        const val AVF_IMAGE = "avf-image"
        const val TERMINAL = "terminal"
        const val ROOTLESS = "rootless"
        const val LABS = "labs"
        const val TERMINAL_PREFERENCES = "terminal-ui"
        const val RUNTIME_PREFERENCES = "runtime-settings"
        const val KEY_FONT_SIZE = "font-size-sp"
        const val KEY_OPEN_LINKS = "open-web-links"
        const val KEY_PALETTE = "palette"
        const val KEY_SCROLLBACK = "scrollback-rows"
        const val KEY_SMOOTH_SCROLLING = "smooth-scrolling"
        const val KEY_AVF_MEMORY = "avf-memory-mib"
        const val KEY_AVF_CPU = "avf-cpu-count"
        const val KEY_AVF_PROTECTED = "avf-protected"
        const val KEY_AVF_NETWORK = "avf-network"
        const val KEY_WAKE_POLICY = "wake-policy"
        const val KEY_NATIVE_TERM = "native-term"
        const val KEY_KITTY_REMOTE = "kitty-remote-control"
        const val KEY_KITTY_GRAPHICS = "kitty-graphics-compatibility"
        const val KEY_NATIVE_LOGIN = "native-login-shell"
        private const val DEFAULT_TERMINAL_TYPE = "xterm-256color"
        private const val STATE_PENDING_FONT_STYLE = "pending-font-style"
        private val DEFAULT_WAKE_POLICY = WakePolicyStore.DEFAULT_POLICY.name

        /** The saved wake policy; every app connection to the runtime pushes it again. */
        internal fun savedWakePolicy(context: Context): String =
            context.getSharedPreferences(RUNTIME_PREFERENCES, Context.MODE_PRIVATE)
                .getString(KEY_WAKE_POLICY, DEFAULT_WAKE_POLICY) ?: DEFAULT_WAKE_POLICY
    }
}

/** Manual AVF memory in MiB; 0 means automatic sizing. */
internal val AVF_MANUAL_MEMORY_RANGE = 512..32768

/**
 * Parses a number dialog draft: a whole number in [range], or 0 when [zeroIsAutomatic].
 * Null means invalid (empty, not a number, or outside the allowed values).
 */
internal fun integerSettingValue(draft: String, range: IntRange, zeroIsAutomatic: Boolean): Int? {
    val value = draft.trim().toIntOrNull() ?: return null
    return value.takeIf { it in range || zeroIsAutomatic && it == 0 }
}

/**
 * Copies picked fonts off the main thread. Held by a ViewModel so the import, its progress and
 * its result survive rotation; the list is saved to preferences before the screen is told.
 */
internal class CustomFontImportModel : ViewModel() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    var importing by mutableStateOf(false)
        private set
    /** Incremented after a successful import has been saved. */
    var completed by mutableIntStateOf(0)
        private set
    /** Localized message resource of the latest failure; the screen clears it once shown. */
    var failure by mutableStateOf<Int?>(null)

    fun import(context: Context, preferences: SharedPreferences, uri: Uri, style: CustomTerminalFontStyle) {
        if (importing) return
        val app = context.applicationContext
        importing = true
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val id = CustomTerminalFontStore(app).import(uri)
                    val name = runCatching {
                        app.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)
                            ?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
                    }.getOrNull() ?: uri.lastPathSegment ?: id
                    val font = CustomTerminalFont(id, name, style)
                    saveCustomTerminalFonts(preferences, addCustomTerminalFont(customTerminalFonts(preferences), font))
                    font
                }
            }
            importing = false
            result.onSuccess {
                TerminalAppearance.invalidateCustomFonts()
                completed += 1
            }.onFailure {
                android.util.Log.w("TERM", "Custom font import failed", it)
                failure = CustomTerminalFontStore.importFailureMessage(it)
            }
        }
    }

    override fun onCleared() {
        scope.cancel()
    }
}
