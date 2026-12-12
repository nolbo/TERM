package dev.terminal.app.ui

import dev.terminal.app.R

/** A search result opens a screen, never executes a setting's action. */
internal data class SettingsSearchTarget(val screen: String, val sectionIndex: Int = 0)

/** [labsVisible]: false hides the Labs category and its rows (LabsSettings.visible: no Labs row on this device). */
internal fun visibleSettingsSearchEntries(hasAvfPrivileges: Boolean, isDebug: Boolean = false,
    labsVisible: Boolean = true): List<SettingsSearchEntry> =
    (settingsSearchEntries + if (isDebug) debugSettingsSearchEntries else emptyList())
        .filter { hasAvfPrivileges || it.target.screen != "avf" &&
        it.title !in setOf(R.string.avf_check_updates, R.string.avf_rollback_image) }
        .filter { labsVisible || it.target.screen != "labs" }

internal data class SettingsSearchEntry(
    val title: Int,
    val summary: Int?,
    val path: List<Int>,
    val target: SettingsSearchTarget,
    val icon: Int,
)

/** Every debug result opens the debug screen; searching never executes its action. */
internal val debugSettingsSearchEntries: List<SettingsSearchEntry> = buildList {
    fun entry(title: Int, summary: Int?, section: Int) {
        add(SettingsSearchEntry(title, summary, listOf(R.string.settings_debug_title),
            SettingsSearchTarget("debug", section), R.drawable.ic_term_code))
    }
    add(SettingsSearchEntry(R.string.settings_debug_title, R.string.settings_debug_summary, emptyList(),
        SettingsSearchTarget("debug"), R.drawable.ic_term_code))
    entry(R.string.debug_open_setup, R.string.debug_open_setup_summary, 1)
    entry(R.string.debug_recreate_activity, R.string.debug_recreate_activity_summary, 1)
    entry(R.string.debug_copy_info, R.string.debug_copy_info_summary, 2)
    entry(R.string.debug_app_settings, R.string.debug_app_settings_summary, 2)
    entry(R.string.memory_diagnostics_title, R.string.memory_diagnostics_description, 2)
    entry(R.string.crash_reports_title, R.string.crash_reports_summary, 2)
    entry(R.string.debug_build_device, null, 3)
    entry(R.string.debug_avf_debug_full, R.string.debug_avf_debug_full_summary, 4)
    entry(R.string.debug_avf_balloon, R.string.debug_avf_balloon_summary, 4)
    entry(R.string.debug_bugreport_extract, R.string.debug_bugreport_extract_summary, 4)
}

internal data class LocalizedSettingsEntry(
    val entry: SettingsSearchEntry,
    val title: String,
    val summary: String,
    val path: String,
) {
    fun matches(query: String): Boolean = query.trim().split(Regex("\\s+"))
        .all { word -> listOf(title, summary, path).any { it.contains(word, ignoreCase = true) } }
}

/**
 * Resource IDs keep the entire index in the currently selected app language.
 * Section indices follow SettingsDetailActivity's LazyColumn (description is item 0).
 * Keep these destinations in sync when moving sections or introducing settings.
 */
internal val settingsSearchEntries: List<SettingsSearchEntry> = buildList {
    fun entry(screen: String, title: Int, summary: Int? = null, path: List<Int> = emptyList(),
              section: Int = 0, icon: Int = R.drawable.ic_term_settings) {
        add(SettingsSearchEntry(title, summary, path, SettingsSearchTarget(screen, section), icon))
    }
    entry("environments", R.string.storage_title, R.string.settings_environments_summary, icon = R.drawable.ic_term_deployed_code)
    entry("environments", R.string.environment_storage_access, R.string.environment_storage_rootless_support,
        listOf(R.string.storage_title, R.string.environment_permissions), icon = R.drawable.ic_term_deployed_code)
    entry("profiles", R.string.profiles, R.string.settings_profiles_summary, icon = R.drawable.ic_term_layers)
    entry("workspaces", R.string.workspaces_title, R.string.settings_workspaces_summary, icon = R.drawable.ic_term_team_dashboard)
    entry("shared-folders", R.string.shared_folders_title, R.string.settings_shared_folders_summary, icon = R.drawable.ic_term_folder_data)
    entry("workspaces", R.string.workspace_launches, R.string.workspace_directory_summary, listOf(R.string.workspaces_title), icon = R.drawable.ic_term_team_dashboard)
    entry("workspaces", R.string.workspace_startup_launches, R.string.workspace_startup_launches_summary, listOf(R.string.workspaces_title, R.string.workspace_launches), icon = R.drawable.ic_term_team_dashboard)
    entry("backups", R.string.backup_title, R.string.backup_summary, listOf(R.string.storage_title), icon = R.drawable.ic_term_save)
    entry("backups", R.string.backup_import, R.string.backup_import_summary, listOf(R.string.storage_title, R.string.backup_title), icon = R.drawable.ic_term_download)
    entry("environments", R.string.backup_create, R.string.backup_data_summary, listOf(R.string.storage_title), icon = R.drawable.ic_term_save)
    entry("language", R.string.settings_language_title, R.string.settings_language_summary, icon = R.drawable.ic_term_language)
    // The theme row opens its choices (system, light, dark) in place, from the home and from search.
    entry("theme", R.string.settings_theme_title, R.string.settings_theme_summary, icon = R.drawable.ic_term_dark_mode)
    entry("terminal", R.string.settings_terminal_title, R.string.settings_terminal_summary, icon = R.drawable.ic_term_terminal)
    entry("rootless", R.string.settings_userspace_title, R.string.settings_rootless_summary, icon = R.drawable.ic_runtime_rootless_group)
    entry("avf", R.string.settings_avf_title, R.string.settings_avf_summary, icon = R.drawable.ic_term_memory)
    entry("labs", R.string.settings_labs_title, R.string.settings_labs_summary, icon = R.drawable.ic_term_science)
    entry("diagnostics", R.string.settings_diagnostics_title, R.string.settings_diagnostics_summary, icon = R.drawable.ic_term_monitoring)
    entry("updates", R.string.app_updates, R.string.update_settings_summary, icon = R.drawable.ic_term_download)
    entry("about", R.string.app_info, R.string.app_info_summary, icon = R.drawable.ic_term_app_info)
    listOf(R.string.app_version, R.string.app_package_name, R.string.app_build_type, R.string.app_build_number,
        R.string.update_channel_label, R.string.app_build_revision, R.string.open_source_licenses).forEach {
        entry("about", it, path = listOf(R.string.app_info), icon = R.drawable.ic_term_app_info)
    }

    val terminal = listOf(R.string.settings_terminal_title)
    val appearance = terminal + R.string.settings_appearance_title
    val hotkeys = terminal + R.string.settings_section_display_toolbar + R.string.toolbar_settings + R.string.settings_hotkeys_title
    val palette = appearance + R.string.customize_palette
    // Terminal settings sections (SettingsDetailActivity.terminalItems): 1 display and toolbar,
    // 2 shell, 3 links and notifications, 4 kitty, 5 history, 6 haptics, 7 background,
    // 8 external devices, 9 Android permissions.
    val display = terminal + R.string.settings_section_display_toolbar
    entry("appearance", R.string.settings_appearance_title, R.string.settings_appearance_summary, display)
    entry("toolbar-sessions", R.string.session_area, R.string.session_area_summary, display)
    entry("toolbar-sessions", R.string.session_area_pinned,
        R.string.session_area_pinned_summary, display + R.string.session_area)
    entry("toolbar-sessions", R.string.session_skip_close_confirmation,
        R.string.session_skip_close_confirmation_summary, display + R.string.session_area)
    // Command history has no settings screen; its description is on the toolbar settings page.
    entry("toolbar", R.string.toolbar_history, R.string.toolbar_history_description, display + R.string.toolbar_settings)
    entry("toolbar", R.string.toolbar_settings, R.string.toolbar_settings_summary, display)
    entry("hotkeys", R.string.settings_hotkeys_title, R.string.settings_hotkeys_summary, display + R.string.toolbar_settings)
    entry("usb", R.string.usb_title, R.string.usb_summary, terminal + R.string.settings_section_devices)
    entry("palette", R.string.customize_palette, R.string.customize_palette_support, appearance)
    entry("language", R.string.settings_language, R.string.settings_language_support, listOf(R.string.settings_language_title), section = 1)
    entry("terminal", R.string.follow_tui_background, R.string.follow_tui_background_support, display, section = 1)
    entry("terminal", R.string.terminal_type, R.string.terminal_type_support, terminal + R.string.section_shell, section = 2)
    entry("terminal", R.string.login_shell, R.string.login_shell_support, terminal + R.string.section_shell, section = 2)
    val links = terminal + R.string.settings_section_links_notifications
    entry("terminal", R.string.terminal_open_links, R.string.terminal_open_links_support, links, section = 3)
    entry("terminal", R.string.session_task_notifications, R.string.session_task_notifications_support, links, section = 3)
    entry("terminal", R.string.session_task_system_settings, null, links, section = 3)
    val kitty = terminal + R.string.settings_section_kitty
    entry("terminal", R.string.kitty_remote_control, R.string.kitty_remote_control_support, kitty, section = 4)
    entry("terminal", R.string.kitty_graphics_compatibility, R.string.kitty_graphics_compatibility_support, kitty, section = 4)
    entry("terminal", R.string.smooth_scrolling, R.string.smooth_scrolling_support, terminal + R.string.section_history, section = 5)
    entry("terminal", R.string.scrollback, R.string.scrollback_support, terminal + R.string.section_history, section = 5)
    entry("terminal", R.string.haptic_feedback, R.string.haptic_feedback_support, terminal + R.string.section_haptics, section = 6)
    entry("terminal", R.string.haptic_scroll, R.string.haptic_scroll_support, terminal + R.string.section_haptics, section = 6)
    entry("terminal", R.string.wake_policy, R.string.wake_policy_support, terminal + R.string.section_background_execution, section = 7)
    // Neutral: the row itself shows whether the exemption is already allowed.
    entry("terminal", R.string.battery_optimization, R.string.settings_battery_optimization_summary, terminal + R.string.section_background_execution, section = 7)
    entry("terminal", R.string.android_permissions, R.string.android_permissions_support, terminal, section = 9)
    entry("terminal", R.string.native_clipboard_write, R.string.native_clipboard_write_support, terminal + R.string.android_permissions, section = 9)
    entry("appearance", R.string.terminal_padding, R.string.terminal_padding_support, appearance + R.string.section_terminal_layout, section = 1)
    entry("appearance", R.string.font_size, R.string.font_size_support, appearance + R.string.section_text, section = 2)
    entry("appearance", R.string.add_custom_font, R.string.add_custom_font_support, appearance + R.string.section_custom_fonts, section = 3)
    entry("appearance", R.string.add_italic_font, R.string.add_italic_font_support, appearance + R.string.section_custom_fonts, section = 3)
    entry("appearance", R.string.custom_font_list, R.string.no_custom_fonts_support, appearance + R.string.section_custom_fonts, section = 3)
    entry("appearance", R.string.color_palette, R.string.color_palette_support, appearance + R.string.section_palette, section = 4)
    entry("appearance", R.string.use_light_palette, R.string.use_light_palette_support, appearance + R.string.section_palette, section = 4)
    entry("appearance", R.string.light_palette, R.string.light_palette_support, appearance + R.string.section_palette, section = 4)
    entry("appearance", R.string.customize_light_palette, R.string.customize_palette_support, appearance + R.string.section_palette, section = 4)
    entry("avf", R.string.memory, R.string.avf_memory_support, listOf(R.string.settings_avf_title) + R.string.section_resources, section = 1)
    entry("avf", R.string.virtual_cpu, R.string.virtual_cpu_support, listOf(R.string.settings_avf_title) + R.string.section_resources, section = 1)
    entry("avf", R.string.protected_vm, R.string.protected_vm_support, listOf(R.string.settings_avf_title) + R.string.section_resources, section = 1)
    entry("avf", R.string.guest_network, R.string.guest_network_support, listOf(R.string.settings_avf_title) + R.string.section_resources, section = 1)
    entry("environments", R.string.avf_image_section, R.string.avf_image_profile_support, listOf(R.string.storage_title))
    entry("environments", R.string.avf_check_updates, R.string.avf_update_check_help, listOf(R.string.storage_title))
    entry("environments", R.string.avf_rollback_image, R.string.avf_rollback_image_help, listOf(R.string.storage_title))
    entry("avf", R.string.local_services_title, R.string.local_services_summary, listOf(R.string.settings_avf_title) + R.string.section_execution, section = 2,
        icon = R.drawable.ic_term_lan)
    val diagnostics = listOf(R.string.settings_diagnostics_title)
    entry("diagnostics-native", R.string.runtime_native_title, R.string.native_diagnostics_description, diagnostics)
    entry("diagnostics-userspace", R.string.userspace_diagnostics_title, R.string.userspace_diagnostics_description, diagnostics)
    entry("diagnostics-avf", R.string.avf_diagnostics_title, R.string.avf_diagnostics_description, diagnostics)
    entry("avf-logs", R.string.avf_logs_title, R.string.avf_logs_summary, diagnostics)
    entry("avf-logs", R.string.avf_logs_recording, R.string.avf_logs_recording_support, diagnostics + R.string.avf_logs_title)
    entry("avf-logs", R.string.avf_logs_clear, R.string.avf_logs_clear_confirmation, diagnostics + R.string.avf_logs_title)
    entry("diagnostics-memory", R.string.memory_diagnostics_title, R.string.memory_diagnostics_description, diagnostics)
    entry("crash-reports", R.string.crash_reports_title, R.string.crash_reports_summary, diagnostics)
    for (title in listOf(R.string.userspace_proot, R.string.userspace_architecture, R.string.userspace_acceleration,
        R.string.userspace_proot_version, R.string.userspace_loader, R.string.userspace_acceleration_profile,
        R.string.userspace_faststat, R.string.userspace_abi, R.string.userspace_storage_links, R.string.userspace_engine_v2))
        entry("diagnostics-userspace", title, path = diagnostics + R.string.userspace_diagnostics_title)
    val userspace = listOf(R.string.settings_userspace_title)
    entry("labs", R.string.labs_ue2_engine, R.string.labs_ue2_engine_support,
        listOf(R.string.settings_labs_title, R.string.settings_userspace_title), section = 1, icon = R.drawable.ic_term_science)
    entry("rootless-dns", R.string.userspace_dns, R.string.userspace_dns_support, userspace + R.string.userspace_network)
    // The DNS editor (mode and server list) is item 1 of the DNS screen.
    val dns = userspace + R.string.userspace_network + R.string.userspace_dns
    entry("rootless-dns", R.string.userspace_dns_mode, null, dns, section = 1)
    entry("rootless-dns", R.string.userspace_dns_servers, null, dns, section = 1)
    entry("toolbar", R.string.toolbar_enabled, R.string.toolbar_enabled_summary, display + R.string.toolbar_settings)
    entry("hotkeys", R.string.hotkey_columns, null, hotkeys)
    entry("hotkeys", R.string.hotkey_font_size, null, hotkeys)
    entry("hotkeys", R.string.hotkey_add, null, hotkeys)
    entry("hotkeys", R.string.hotkey_name, R.string.hotkey_name_support, hotkeys)
    entry("hotkeys", R.string.hotkey_shortcut, R.string.hotkey_shortcut_support, hotkeys)
    entry("hotkeys", R.string.hotkey_span, null, hotkeys)
    entry("hotkeys", R.string.hotkey_restore_saved, null, hotkeys)
    // Palette editor items: 2 main colors (also the colour picker), 3 standard ANSI, 4 bright ANSI.
    val mainColors = palette + R.string.palette_main_colors
    entry("palette", R.string.palette_foreground, null, mainColors, section = 2)
    entry("palette", R.string.palette_background, null, mainColors, section = 2)
    entry("palette", R.string.palette_cursor, null, mainColors, section = 2)
    entry("palette", R.string.palette_standard_colors, null, palette, section = 3)
    entry("palette", R.string.palette_bright_colors, null, palette, section = 4)
    entry("palette", R.string.palette_hue, null, palette, section = 2)
    entry("palette", R.string.palette_saturation, null, palette, section = 2)
    entry("palette", R.string.palette_brightness, null, palette, section = 2)
    entry("palette", R.string.palette_hex_label, R.string.palette_hex_support, palette, section = 2)
    // USB sections are named, not positioned (pending requests move first): see UsbSectionKeys.forSearchSection.
    val usb = terminal + R.string.settings_section_devices + R.string.usb_title
    entry("usb", R.string.usb_section_devices, null, usb, section = 1)
    entry("usb", R.string.usb_section_requests, null, usb, section = 2)
    entry("usb", R.string.usb_section_grants, null, usb, section = 3)
    entry("usb", R.string.usb_section_storage, null, usb, section = 4)
    entry("usb", R.string.usb_section_help, null, usb, section = 5)
    entry("profiles", R.string.profile_list, R.string.profiles_edit_summary, path = listOf(R.string.profiles))
    // Profile fields live in each profile's editor: the result opens the list and says so.
    val profileField = R.string.settings_search_profile_summary
    val profileSettings = listOf(R.string.profiles, R.string.profile_settings)
    for (title in listOf(R.string.profile_name, R.string.profile_icon, R.string.profile_palette, R.string.use_light_palette,
        R.string.light_palette, R.string.profile_runtime,
        R.string.profile_distribution, R.string.profile_storage, R.string.profile_shell, R.string.profile_arguments,
        R.string.profile_directory, R.string.profile_startup, R.string.profile_environment))
        entry("profiles", title, profileField, profileSettings)
    entry("profiles", R.string.environment_storage_access, profileField, profileSettings + R.string.environment_permissions)
    val ssh = profileSettings + R.string.profile_ssh
    for (title in listOf(R.string.profile_ssh_enabled, R.string.profile_ssh_host, R.string.profile_ssh_port,
        R.string.profile_ssh_user, R.string.profile_ssh_key, R.string.profile_ssh_options,
        R.string.profile_ssh_local_command, R.string.profile_ssh_remote_command))
        entry("profiles", title, profileField, ssh)
    entry("updates", R.string.update_check, path = listOf(R.string.app_updates))

}
