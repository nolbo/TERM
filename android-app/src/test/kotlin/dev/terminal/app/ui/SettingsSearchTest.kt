package dev.terminal.app.ui

import dev.terminal.app.R
import org.junit.Assert.*
import org.junit.Test

class SettingsSearchTest {
    @Test fun debugCategoriesAndActionsAreHiddenInReleaseAndSearchOnlyOpensTheDebugScreen() {
        for (hasAvf in listOf(false, true)) {
            val release = visibleSettingsSearchEntries(hasAvf, isDebug = false)
            assertFalse(release.any { it.target.screen == "debug" })
            val debug = visibleSettingsSearchEntries(hasAvf, isDebug = true)
            assertEquals(release + debugSettingsSearchEntries, debug)
            val entries = debug.filter { it.target.screen == "debug" }
            assertEquals(11, entries.size)
            assertEquals(listOf(R.string.settings_debug_title), entries.filter { it.path.isEmpty() }.map { it.title })
            assertTrue(entries.filter { it.path.isNotEmpty() }.all { it.path == listOf(R.string.settings_debug_title) })
            assertEquals(SettingsSearchTarget("debug", 1), entries.single { it.title == R.string.debug_open_setup }.target)
            assertEquals(SettingsSearchTarget("debug", 1), entries.single { it.title == R.string.debug_recreate_activity }.target)
            assertEquals(SettingsSearchTarget("debug", 2), entries.single { it.title == R.string.debug_copy_info }.target)
            assertEquals(SettingsSearchTarget("debug", 3), entries.single { it.title == R.string.debug_build_device }.target)
            assertEquals(SettingsSearchTarget("debug", 4), entries.single { it.title == R.string.debug_bugreport_extract }.target)
            val keys = debug.map { it.target.screen to it.title }
            assertEquals(keys.size, keys.toSet().size)
        }
    }

    @Test fun hapticSearchIncludesOnlyTheMasterAndScrollSwitches() {
        val haptics = settingsSearchEntries.filter { R.string.section_haptics in it.path }
        assertEquals(listOf(R.string.haptic_feedback, R.string.haptic_scroll), haptics.map { it.title })
        assertTrue(haptics.all { it.target == SettingsSearchTarget("terminal", 6) })
    }

    @Test fun avfCategoriesAndNestedSearchResultsRequirePrivileges() {
        val unprivileged = visibleSettingsSearchEntries(false)
        assertFalse(unprivileged.any { it.target.screen == "avf" })
        assertEquals(listOf("environments", "profiles", "workspaces", "shared-folders", "language", "theme", "terminal", "rootless", "labs", "diagnostics", "updates", "about"),
            unprivileged.filter { it.path.isEmpty() }.map { it.target.screen })
        assertEquals(settingsSearchEntries, visibleSettingsSearchEntries(true))
        assertTrue(visibleSettingsSearchEntries(true).any { it.target.screen == "avf" && it.path.isNotEmpty() })
        assertTrue(unprivileged.any { it.title == R.string.wake_policy })
        assertTrue(unprivileged.any { it.title == R.string.battery_optimization })
        assertTrue(unprivileged.any { it.title == R.string.avf_image_section && it.target.screen == "environments" })
    }

    @Test fun matchesTitlesDescriptionsAndAncestorPaths() {
        val entry = settingsSearchEntries.first { it.title == R.string.font_size }
        val korean = LocalizedSettingsEntry(entry, "글꼴 크기", "터미널 글자 크기를 조정합니다", "터미널 설정 › 터미널 모양 › 텍스트")
        assertTrue(korean.matches("  모양   글꼴  "))
        assertTrue(korean.matches("조정"))
        assertFalse(korean.matches("글꼴 USB"))
        val english = LocalizedSettingsEntry(entry, "Font size", "Adjust terminal text size", "Terminal › Appearance")
        assertTrue(english.matches(" APPEARANCE\tfont "))
        assertFalse(english.matches("missing"))
    }

    @Test fun nestedResultsOpenTheirOwningScreensAndSections() {
        fun target(title: Int) = settingsSearchEntries.single { it.title == title }.target
        assertEquals(SettingsSearchTarget("appearance", 2), target(R.string.font_size))
        assertEquals(SettingsSearchTarget("terminal", 1), target(R.string.follow_tui_background))
        assertEquals(SettingsSearchTarget("terminal", 2), target(R.string.login_shell))
        assertEquals(SettingsSearchTarget("terminal", 3), target(R.string.terminal_open_links))
        assertEquals(SettingsSearchTarget("terminal", 4), target(R.string.kitty_remote_control))
        assertEquals(SettingsSearchTarget("terminal", 5), target(R.string.scrollback))
        assertEquals(SettingsSearchTarget("environments"),
            settingsSearchEntries.single { it.title == R.string.environment_storage_access && it.target.screen == "environments" }.target)
        assertEquals(SettingsSearchTarget("terminal", 7), target(R.string.wake_policy))
        assertEquals(SettingsSearchTarget("terminal", 7), target(R.string.battery_optimization))
        assertEquals(SettingsSearchTarget("terminal", 9), target(R.string.android_permissions))
        assertEquals(SettingsSearchTarget("hotkeys"), target(R.string.hotkey_columns))
        assertEquals(SettingsSearchTarget("toolbar-sessions"), target(R.string.session_skip_close_confirmation))
        assertEquals(SettingsSearchTarget("toolbar-sessions"), target(R.string.session_area_pinned))
        assertEquals(SettingsSearchTarget("palette", 2), target(R.string.palette_cursor))
        assertEquals(SettingsSearchTarget("palette", 3), target(R.string.palette_standard_colors))
        assertEquals(SettingsSearchTarget("palette", 4), target(R.string.palette_bright_colors))
        assertEquals(SettingsSearchTarget("usb", 4), target(R.string.usb_section_storage))
        assertEquals(SettingsSearchTarget("profiles"), target(R.string.profile_directory))
        assertEquals(SettingsSearchTarget("profiles"), target(R.string.profile_list))
        assertEquals(SettingsSearchTarget("environments"), target(R.string.storage_title))
        assertEquals(SettingsSearchTarget("avf", 2), target(R.string.local_services_title))
        assertEquals(SettingsSearchTarget("backups"), target(R.string.backup_title))
        assertEquals(SettingsSearchTarget("backups"), target(R.string.backup_import))
        assertEquals(SettingsSearchTarget("environments"), target(R.string.backup_create))
        assertFalse(visibleSettingsSearchEntries(false).any { it.title == R.string.local_services_title })
        assertEquals(SettingsSearchTarget("rootless-dns"), target(R.string.userspace_dns))
        assertEquals(SettingsSearchTarget("diagnostics-userspace"), target(R.string.userspace_proot))
        assertFalse(settingsSearchEntries.any { it.target.screen in setOf("rootless-info", "toolbar-memory") })
        assertEquals(SettingsSearchTarget("crash-reports"), target(R.string.crash_reports_title))
        assertEquals(SettingsSearchTarget("diagnostics-memory"), target(R.string.memory_diagnostics_title))
        assertEquals(SettingsSearchTarget("diagnostics-avf"), target(R.string.avf_diagnostics_title))
        assertTrue(visibleSettingsSearchEntries(false).any { it.target.screen == "diagnostics-avf" })
    }

    @Test fun homeIncludesEnvironmentsAndResultKeysAreUnique() {
        assertEquals(listOf("environments", "profiles", "workspaces", "shared-folders", "language", "theme", "terminal", "rootless", "avf", "labs", "diagnostics", "updates", "about"),
            settingsSearchEntries.filter { it.path.isEmpty() }.map { it.target.screen })
        val keys = settingsSearchEntries.map { it.target.screen to it.title }
        assertEquals(keys.size, keys.toSet().size)
        assertTrue(settingsSearchEntries.filter { it.path.isNotEmpty() }.all { it.target.sectionIndex >= 0 })
        assertFalse(settingsSearchEntries.any { it.target.screen == "native" })
    }

    @Test fun diagnosticsAndPortsHaveOnlyTheirAssignedSettingsDestinations() {
        assertEquals("diagnostics", settingsSearchEntries.single { it.title == R.string.settings_diagnostics_title }.target.screen)
        assertEquals("crash-reports", settingsSearchEntries.single { it.title == R.string.crash_reports_title }.target.screen)
        val services = settingsSearchEntries.single { it.title == R.string.local_services_title }
        assertEquals(SettingsSearchTarget("avf", 2), services.target)
        assertEquals(listOf(R.string.settings_avf_title, R.string.section_execution), services.path)
        assertFalse(settingsSearchEntries.any { it.target.screen == "local-services" })
        assertFalse(visibleSettingsSearchEntries(false).any { it.title == R.string.local_services_title })
    }

    @Test fun labsIsACategoryAndItsUe2SwitchOnlyOpensTheUserspaceLinuxSection() {
        val labs = settingsSearchEntries.filter { it.target.screen == "labs" }
        assertEquals(listOf(R.string.settings_labs_title, R.string.labs_ue2_engine), labs.map { it.title })
        assertTrue(labs.all { it.icon == R.drawable.ic_term_science })
        assertEquals(SettingsSearchTarget("labs"), labs.first().target)
        val engine = labs.last()
        assertEquals(SettingsSearchTarget("labs", 1), engine.target)
        assertEquals(listOf(R.string.settings_labs_title, R.string.settings_userspace_title), engine.path)
        assertEquals(R.string.labs_ue2_engine_support, engine.summary)
        assertEquals(labs, visibleSettingsSearchEntries(false).filter { it.target.screen == "labs" })
    }

    @Test fun labsHasNoHomeOrSearchEntryWhenItHasNoRowsOnTheDevice() {
        for (hasAvf in listOf(false, true)) for (debug in listOf(false, true)) {
            val shown = visibleSettingsSearchEntries(hasAvf, debug, labsVisible = true)
            val hidden = visibleSettingsSearchEntries(hasAvf, debug, labsVisible = false)
            assertTrue(shown.any { it.target.screen == "labs" })
            assertFalse(hidden.any { it.target.screen == "labs" })
            assertEquals(shown.filter { it.target.screen != "labs" }, hidden)
        }
    }

    @Test fun backupsAreNestedUnderEnvironmentsAndImportOpensASeparateFileFlow() {
        val backups = settingsSearchEntries.filter { it.title in listOf(R.string.backup_title, R.string.backup_import, R.string.backup_create) }
        assertTrue(backups.all { it.path.first() == R.string.storage_title })
        val imported = backups.single { it.title == R.string.backup_import }
        assertEquals(listOf(R.string.storage_title, R.string.backup_title), imported.path)
        assertEquals(SettingsSearchTarget("backups"), imported.target)
        assertEquals(R.string.backup_import_summary, imported.summary)
    }

    @Test fun batteryOptimizationResultUsesANeutralSummary() {
        val battery = settingsSearchEntries.single { it.title == R.string.battery_optimization }
        assertEquals(R.string.settings_battery_optimization_summary, battery.summary)
    }

    @Test fun commandHistoryHasNoSettingsScreenAndOpensTheToolbarPage() {
        assertFalse(settingsSearchEntries.any { it.target.screen == "toolbar-history" })
        assertEquals(SettingsSearchTarget("toolbar"), settingsSearchEntries.single { it.title == R.string.toolbar_history }.target)
    }

    @Test fun profileFieldsExplainThatTheyOpenTheProfileList() {
        val fields = listOf(R.string.profile_ssh_host, R.string.profile_ssh_port, R.string.profile_ssh_user,
            R.string.profile_ssh_key, R.string.profile_ssh_options, R.string.profile_ssh_local_command,
            R.string.profile_ssh_remote_command, R.string.profile_palette, R.string.profile_directory)
        for (title in fields) {
            val entry = settingsSearchEntries.single { it.title == title }
            assertEquals(SettingsSearchTarget("profiles"), entry.target)
            assertEquals(R.string.settings_search_profile_summary, entry.summary)
        }
        val access = settingsSearchEntries.single { it.title == R.string.environment_storage_access && it.target.screen == "profiles" }
        assertEquals(R.string.settings_search_profile_summary, access.summary)
        assertTrue(settingsSearchEntries.single { it.title == R.string.profile_ssh_host }.path.contains(R.string.profile_ssh))
    }

    @Test fun dnsHotkeyAndFontEntriesOpenTheirSections() {
        fun target(title: Int) = settingsSearchEntries.single { it.title == title }.target
        assertEquals(SettingsSearchTarget("rootless-dns", 1), target(R.string.userspace_dns_mode))
        assertEquals(SettingsSearchTarget("rootless-dns", 1), target(R.string.userspace_dns_servers))
        assertEquals(SettingsSearchTarget("hotkeys"), target(R.string.hotkey_restore_saved))
        assertEquals(SettingsSearchTarget("appearance", 3), target(R.string.custom_font_list))
    }
}
