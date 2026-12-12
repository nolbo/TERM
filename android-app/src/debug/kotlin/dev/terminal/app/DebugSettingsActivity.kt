@file:OptIn(androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)

package dev.terminal.app

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import dev.terminal.runtime.avf.system.AvfBootExperiments
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.terminal.app.ui.SettingsGroup
import dev.terminal.app.ui.SettingsChevron
import dev.terminal.app.ui.SettingsPageScaffold
import dev.terminal.app.ui.TerminalActivity
import dev.terminal.app.ui.terminalListItemShapes
import dev.terminal.app.ui.terminalSettingsListItemColors

/** Compiled and registered only in debug APKs. Opening this screen starts no runtime. */
class DebugSettingsActivity : TerminalActivity() {
    private var bugreportExtracting by mutableStateOf(false)
    private var bugreportResult by mutableStateOf<String?>(null)
    private val pickBugreport = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) extractBugreport(uri)
    }

    /** Streams the chosen bug report here; only the matched virtualization lines are shown. */
    private fun extractBugreport(uri: Uri) {
        bugreportExtracting = true
        lifecycleScope.launch {
            bugreportResult = withContext(Dispatchers.IO) {
                runCatching {
                    val name = contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)
                        ?.use { if (it.moveToFirst()) it.getString(0) else null } ?: "report"
                    val result = BugreportAvfExtractor.extract({
                        checkNotNull(contentResolver.openInputStream(uri)) { "Cannot open file" }
                    }, name)
                    val listing = result.archiveEntries.joinToString("\n")
                    when {
                        result.scannedFiles.isEmpty() -> getString(R.string.debug_bugreport_not_found) + "\n\n" + listing
                        result.text.isEmpty() -> getString(R.string.debug_bugreport_no_matches,
                            result.scannedFiles.size, result.scannedLines) + "\n\n" + listing
                        else -> getString(R.string.debug_bugreport_header, result.scannedFiles.size,
                            result.scannedLines, result.matchedLines) + "\n\n" + result.text
                    }
                }.getOrElse { getString(R.string.debug_bugreport_failed, it.message ?: it.javaClass.simpleName) }
            }
            bugreportExtracting = false
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val metrics = resources.displayMetrics
        val info = listOf(
            R.string.app_version to BuildConfig.VERSION_NAME,
            R.string.app_package_name to packageName,
            R.string.app_build_type to BuildConfig.BUILD_TYPE,
            R.string.app_build_number to BuildConfig.VERSION_CODE.toString(),
            R.string.update_channel_label to BuildConfig.UPDATE_CHANNEL,
            R.string.app_build_revision to BuildConfig.UPDATE_REVISION,
            R.string.debug_device to "${Build.MANUFACTURER} ${Build.MODEL}",
            R.string.debug_android_version to "${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})",
            R.string.debug_abis to Build.SUPPORTED_ABIS.joinToString(),
            R.string.debug_display to "${metrics.widthPixels} × ${metrics.heightPixels} px · ${metrics.densityDpi} dpi",
            R.string.debug_font_scale to resources.configuration.fontScale.toString(),
        )
        compose {
            if (bugreportExtracting) AlertDialog(onDismissRequest = {}, confirmButton = {},
                title = { Text(stringResource(R.string.debug_bugreport_extract)) },
                text = { Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    CircularProgressIndicator(Modifier.size(24.dp)); Text(stringResource(R.string.debug_bugreport_extracting))
                } })
            bugreportResult?.let { text ->
                AlertDialog(onDismissRequest = { bugreportResult = null },
                    title = { Text(stringResource(R.string.debug_bugreport_extract)) },
                    text = { SelectionContainer { Text(text, Modifier.verticalScroll(rememberScrollState()),
                        fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace, style = MaterialTheme.typography.bodySmall) } },
                    confirmButton = { TextButton(onClick = {
                        getSystemService(ClipboardManager::class.java).setPrimaryClip(
                            ClipData.newPlainText(getString(R.string.debug_bugreport_extract), text))
                        if (Build.VERSION.SDK_INT < 33) Toast.makeText(this, R.string.debug_info_copied, Toast.LENGTH_SHORT).show()
                    }) { Text(stringResource(R.string.debug_bugreport_copy)) } },
                    dismissButton = { TextButton(onClick = { bugreportResult = null }) { Text(stringResource(R.string.close)) } })
            }
            val listState = rememberLazyListState(
                initialFirstVisibleItemIndex = intent.getIntExtra(SettingsDetailActivity.EXTRA_SECTION_INDEX, 0).coerceIn(0, 4))
            SettingsPageScaffold(stringResource(R.string.settings_debug_title), { finish() }) { padding ->
                LazyColumn(Modifier.fillMaxSize().padding(padding), state = listState,
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(20.dp)) {
                    item {
                        Text(stringResource(R.string.settings_debug_summary), Modifier.padding(horizontal = 4.dp),
                            style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    item {
                        Section(R.string.debug_ui_section) {
                            NavigationRow(R.string.debug_open_setup, R.string.debug_open_setup_summary) {
                                startActivity(Intent(this@DebugSettingsActivity, SetupActivity::class.java)
                                    .putExtra(SetupActivity.EXTRA_SHOW_SETUP, true))
                            }
                            ActionRow(R.string.debug_recreate_activity, R.string.debug_recreate_activity_summary,
                                R.drawable.ic_term_refresh) { recreate() }
                        }
                    }
                    item {
                        Section(R.string.settings_diagnostics_title) {
                            ActionRow(R.string.debug_copy_info, R.string.debug_copy_info_summary,
                                R.drawable.ic_term_content_copy) {
                                val report = info.joinToString("\n") { (label, value) -> "${getString(label)}: $value" }
                                getSystemService(ClipboardManager::class.java)
                                    .setPrimaryClip(ClipData.newPlainText("TERM debug", report))
                                Toast.makeText(this@DebugSettingsActivity, R.string.debug_info_copied, Toast.LENGTH_SHORT).show()
                            }
                            NavigationRow(R.string.debug_app_settings, R.string.debug_app_settings_summary) {
                                runCatching {
                                    startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                        Uri.fromParts("package", packageName, null)))
                                }.onFailure {
                                    Toast.makeText(this@DebugSettingsActivity, R.string.debug_app_settings_unavailable, Toast.LENGTH_LONG).show()
                                }
                            }
                            NavigationRow(R.string.memory_diagnostics_title, R.string.memory_diagnostics_description) {
                                startActivity(Intent(this@DebugSettingsActivity, MemoryDiagnosticsActivity::class.java))
                            }
                            NavigationRow(R.string.crash_reports_title, R.string.crash_reports_summary) {
                                startActivity(Intent(this@DebugSettingsActivity, CrashReportsActivity::class.java))
                            }
                        }
                    }
                    item {
                        Section(R.string.debug_build_device) {
                            info.forEach { (label, value) ->
                                ListItem(supportingContent = { SelectionContainer { Text(value) } },
                                    shapes = terminalListItemShapes(), colors = terminalSettingsListItemColors(),
                                    modifier = Modifier.fillMaxWidth()) { Text(stringResource(label)) }
                            }
                        }
                    }
                    item {
                        // Each update state on the redesigned screen, without touching the real update flow.
                        Section(R.string.debug_update_preview) {
                            listOf(
                                AppUpdatesActivity.PREVIEW_IDLE to R.string.update_idle_title,
                                AppUpdatesActivity.PREVIEW_CHECKING to R.string.update_checking_title,
                                AppUpdatesActivity.PREVIEW_NO_RELEASE to R.string.update_no_release_title,
                                AppUpdatesActivity.PREVIEW_CURRENT to R.string.update_current_title,
                                AppUpdatesActivity.PREVIEW_AVAILABLE to R.string.update_available_title,
                                AppUpdatesActivity.PREVIEW_DOWNLOADING to R.string.update_downloading_title,
                                AppUpdatesActivity.PREVIEW_READY to R.string.update_ready_title,
                                AppUpdatesActivity.PREVIEW_FAILED to R.string.update_failed_title,
                            ).forEach { (state, title) ->
                                NavigationRow(title, R.string.debug_update_preview_summary) {
                                    startActivity(Intent(this@DebugSettingsActivity, AppUpdatesActivity::class.java)
                                        .putExtra(AppUpdatesActivity.EXTRA_PREVIEW_STATE, state))
                                }
                            }
                        }
                    }
                    item {
                        Section(R.string.debug_avf_experiments) {
                            var experiments by remember { mutableStateOf(AvfBootExperiments.read(filesDir)) }
                            fun save(next: AvfBootExperiments.Settings) {
                                runCatching { AvfBootExperiments.write(filesDir, next) }
                                    .onSuccess { experiments = next }
                                    .onFailure { Toast.makeText(this@DebugSettingsActivity, it.message, Toast.LENGTH_LONG).show() }
                            }
                            SwitchRow(R.string.debug_avf_debug_full, R.string.debug_avf_debug_full_summary, experiments.debugLevelFull) {
                                save(experiments.copy(debugLevelFull = it))
                            }
                            SwitchRow(R.string.debug_avf_balloon, R.string.debug_avf_balloon_summary, experiments.autoMemoryBalloon) {
                                save(experiments.copy(autoMemoryBalloon = it))
                            }
                            ActionRow(R.string.debug_bugreport_extract, R.string.debug_bugreport_extract_summary,
                                R.drawable.ic_term_chevron_right) {
                                if (!bugreportExtracting) pickBugreport.launch(arrayOf("application/zip",
                                    "application/x-zip-compressed", "application/octet-stream"))
                            }
                        }
                    }
                }
            }
        }
    }

    @Composable
    private fun Section(title: Int, content: @Composable ColumnScope.() -> Unit) {
        Column {
            Text(stringResource(title), Modifier.padding(start = 16.dp, bottom = 8.dp),
                style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
            SettingsGroup(content = content)
        }
    }

    @Composable
    private fun SwitchRow(title: Int, summary: Int, checked: Boolean, onChange: (Boolean) -> Unit) {
        ListItem(onClick = { onChange(!checked) }, supportingContent = { Text(stringResource(summary)) },
            trailingContent = { Switch(checked = checked, onCheckedChange = null) }, verticalAlignment = Alignment.CenterVertically,
            shapes = terminalListItemShapes(), colors = terminalSettingsListItemColors(),
            modifier = Modifier.fillMaxWidth()) { Text(stringResource(title)) }
    }

    @Composable
    private fun NavigationRow(title: Int, summary: Int, onClick: () -> Unit) =
        ActionRow(title, summary, R.drawable.ic_term_chevron_right, onClick)

    @Composable
    private fun ActionRow(title: Int, summary: Int, icon: Int, onClick: () -> Unit) {
        ListItem(onClick = onClick, supportingContent = { Text(stringResource(summary)) },
            // Navigation rows use the settings-wide small chevron; action icons keep the row icon size.
            trailingContent = { if (icon == R.drawable.ic_term_chevron_right) SettingsChevron() else Icon(painterResource(icon), null) },
            verticalAlignment = Alignment.CenterVertically,
            shapes = terminalListItemShapes(), colors = terminalSettingsListItemColors(),
            modifier = Modifier.fillMaxWidth()) { Text(stringResource(title)) }
    }
}
