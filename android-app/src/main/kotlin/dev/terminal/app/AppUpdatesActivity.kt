@file:OptIn(androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)

package dev.terminal.app

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.ui.Alignment
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntSize
import dev.terminal.app.ui.TermGlowLight
import dev.terminal.app.ui.TermLoadingIndicator
import dev.terminal.app.ui.UpdateGlow
import dev.terminal.app.ui.termUpdateGlow
import dev.terminal.app.update.AppUpdateManifest
import dev.terminal.app.ui.SettingsPageScaffold
import dev.terminal.app.ui.settingsItemColor
import dev.terminal.app.ui.ReleaseNotesMarkdown
import dev.terminal.app.ui.TerminalActivity
import dev.terminal.app.ui.TerminalStatusBlue
import dev.terminal.app.update.AppUpdateState

/** Dedicated subclass follows FileProvider's device compatibility contract. */
class AppUpdateFileProvider : FileProvider()

class AppUpdatesActivity : TerminalActivity() {
    private val updates get() = (application as TerminalApplication).appUpdates
    // Install problems are transient feedback on the page snackbar; not restored after recreation.
    private var message by mutableStateOf<String?>(null)
    private var installConfirmation by mutableStateOf(false)
    /** Set while the user is in the system "install unknown apps" screen; checked when they return. */
    private var awaitingInstallPermission = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        installConfirmation = savedInstanceState?.getBoolean(STATE_CONFIRMATION) == true
        awaitingInstallPermission = savedInstanceState?.getBoolean(STATE_AWAITING_PERMISSION) == true
        // Debug builds can open the screen in a fixed state from Debug settings; actions do nothing there.
        val preview = if (BuildConfig.DEBUG) intent.getStringExtra(EXTRA_PREVIEW_STATE) else null
        compose {
            val state = if (preview != null) previewState(preview) else updates.state
            val supported = preview != null || updates.releaseUpdatesSupported
            val check: () -> Unit = if (preview != null) ({}) else updates::check
            val download: () -> Unit = if (preview != null) ({}) else updates::download
            val cancel: () -> Unit = if (preview != null) ({}) else updates::cancelDownload
            SettingsPageScaffold(stringResource(R.string.app_updates), { finish() },
                snackbarMessage = message, onSnackbarMessageShown = { message = null }) { padding ->
                val manifest = when (state) {
                    is AppUpdateState.Available -> state.manifest
                    is AppUpdateState.Downloading -> state.manifest
                    is AppUpdateState.Ready -> state.manifest
                    else -> null
                }
                Box(Modifier.fillMaxSize().termUpdateGlow(updateGlow(state), moving = state is AppUpdateState.Downloading)) {
                    BoxWithConstraints(Modifier.fillMaxSize().padding(padding)) {
                        // The logo, version, outcome and action sit in the middle of the page; release
                        // notes, when there are any, follow below and the page scrolls.
                        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).heightIn(min = maxHeight)
                            .padding(horizontal = 24.dp, vertical = 16.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = if (manifest == null) Arrangement.Center else Arrangement.Top) {
                            if (manifest != null) Spacer(Modifier.height(32.dp))
                            UpdateHero(state, supported, manifest, check, download, cancel) { installConfirmation = true }
                            if (manifest != null) {
                                Spacer(Modifier.height(40.dp))
                                Text(stringResource(R.string.update_release_notes), style = MaterialTheme.typography.labelLarge,
                                    color = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.fillMaxWidth().padding(start = 4.dp, bottom = 8.dp))
                                Card(shape = MaterialTheme.shapes.extraLarge,
                                    colors = CardDefaults.cardColors(containerColor = settingsItemColor)) {
                                    Column(Modifier.fillMaxWidth().padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                        val notes = manifest.releaseNotes
                                        if (notes != null) ReleaseNotesMarkdown(notes)
                                        else Text(stringResource(R.string.update_release_notes_unavailable),
                                            style = MaterialTheme.typography.bodyMedium)
                                    }
                                }
                                Spacer(Modifier.height(24.dp))
                            }
                        }
                    }
                }
            }
            if (installConfirmation && state is AppUpdateState.Ready) AlertDialog(
                onDismissRequest = { installConfirmation = false },
                title = { Text(stringResource(R.string.update_install_title)) },
                text = { Text(stringResource(R.string.update_install_warning)) },
                confirmButton = { TextButton(onClick = { installConfirmation = false; if (preview == null) install(state) }, shapes = ButtonDefaults.shapes()) { Text(stringResource(R.string.install)) } },
                dismissButton = { TextButton(onClick = { installConfirmation = false }, shapes = ButtonDefaults.shapes()) { Text(stringResource(R.string.cancel)) } },
            )
        }
    }

    /** The centred block: app logo, version, the outcome once known, and the one action that fits. */
    @Composable
    private fun UpdateHero(state: AppUpdateState, supported: Boolean, manifest: AppUpdateManifest?, check: () -> Unit,
        download: () -> Unit, cancel: () -> Unit, install: () -> Unit) {
        val effects = MaterialTheme.motionScheme.fastEffectsSpec<Float>()
        val spatial = MaterialTheme.motionScheme.defaultSpatialSpec<IntSize>()
        Column(Modifier.widthIn(max = 420.dp).fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(painterResource(R.drawable.ic_notification_terminal), stringResource(R.string.app_name),
                tint = MaterialTheme.colorScheme.onSurface, modifier = Modifier.size(72.dp))
            Spacer(Modifier.height(16.dp))
            Text(if (manifest != null) stringResource(R.string.update_available, manifest.versionName)
                else stringResource(R.string.update_installed_version, BuildConfig.VERSION_NAME),
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center)
            // Before the first check only the logo, version and button show; then the outcome appears.
            AnimatedContent(updateStateKey(state), Modifier.fillMaxWidth(), transitionSpec = {
                fadeIn(effects) togetherWith fadeOut(effects) using SizeTransform(clip = false) { _, _ -> spatial }
            }, contentAlignment = Alignment.TopCenter, label = "updateOutcome") { _ ->
                if (state != AppUpdateState.Idle || !supported) Column(Modifier.fillMaxWidth().padding(top = 24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(stringResource(when (state) {
                        AppUpdateState.Idle -> R.string.update_debug_title
                        AppUpdateState.Checking -> R.string.update_checking_title
                        AppUpdateState.NoRelease -> R.string.update_no_release_title
                        AppUpdateState.Current -> R.string.update_current_title
                        is AppUpdateState.Available -> R.string.update_available_title
                        is AppUpdateState.Downloading -> R.string.update_downloading_title
                        is AppUpdateState.Ready -> R.string.update_ready_title
                        is AppUpdateState.Failed -> R.string.update_failed_title
                    }), style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center,
                        color = if (state is AppUpdateState.Failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
                    Text(when (state) {
                        AppUpdateState.Idle -> stringResource(R.string.update_debug_manual)
                        AppUpdateState.Checking -> stringResource(R.string.update_checking)
                        AppUpdateState.NoRelease -> stringResource(R.string.update_no_release)
                        AppUpdateState.Current -> stringResource(R.string.update_current)
                        is AppUpdateState.Available -> stringResource(R.string.update_available_description)
                        is AppUpdateState.Downloading -> stringResource(R.string.update_downloading)
                        is AppUpdateState.Ready -> stringResource(R.string.update_ready_description)
                        is AppUpdateState.Failed -> stringResource(state.message)
                    }, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center)
                }
            }
            Spacer(Modifier.height(28.dp))
            val wide = Modifier.widthIn(min = 220.dp)
            when (state) {
                AppUpdateState.Checking -> TermLoadingIndicator(Modifier.size(48.dp))
                is AppUpdateState.Downloading -> Column(Modifier.widthIn(max = 320.dp).fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    val locale = LocalConfiguration.current.locales[0]
                    val progress = (state.completed.toFloat() / state.manifest.size).coerceIn(0f, 1f)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text(String.format(locale, "%.0f%%", progress * 100),
                            style = MaterialTheme.typography.bodyMedium, color = TerminalStatusBlue)
                        Text(String.format(locale, "%.1f / %.1f MiB", state.completed / 1048576.0, state.manifest.size / 1048576.0),
                            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    LinearWavyProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth(), color = TerminalStatusBlue)
                    OutlinedButton(onClick = cancel, modifier = wide, shapes = ButtonDefaults.shapes()) {
                        Text(stringResource(R.string.misc_update_cancel_download))
                    }
                }
                is AppUpdateState.Available -> Button(onClick = download, modifier = wide, shapes = ButtonDefaults.shapes()) {
                    Text(stringResource(R.string.update_download))
                }
                is AppUpdateState.Ready -> Button(onClick = install, modifier = wide, shapes = ButtonDefaults.shapes()) {
                    Text(stringResource(R.string.install))
                }
                else -> Button(onClick = check, modifier = wide, enabled = supported, shapes = ButtonDefaults.shapes()) {
                    Text(stringResource(R.string.update_check))
                }
            }
            if (state is AppUpdateState.Available || state is AppUpdateState.Ready) {
                TextButton(onClick = check, enabled = supported, shapes = ButtonDefaults.shapes()) { Text(stringResource(R.string.update_check)) }
            }
            val hint = when (state) {
                is AppUpdateState.Available -> R.string.update_download_before_install
                is AppUpdateState.Downloading -> R.string.update_download_lifetime
                is AppUpdateState.Ready -> R.string.update_save_work
                else -> null
            }
            if (hint != null) Text(stringResource(hint), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center,
                modifier = Modifier.padding(top = 12.dp))
        }
    }

    private fun updateStateKey(state: AppUpdateState): String = state::class.simpleName.orEmpty()

    private fun updateGlow(state: AppUpdateState): TermGlowLight = when (state) {
        AppUpdateState.Idle, AppUpdateState.Checking -> UpdateGlow.Idle
        AppUpdateState.NoRelease -> UpdateGlow.NoRelease
        AppUpdateState.Current -> UpdateGlow.Current
        is AppUpdateState.Available, is AppUpdateState.Downloading -> UpdateGlow.Available
        is AppUpdateState.Ready -> UpdateGlow.Ready
        is AppUpdateState.Failed -> UpdateGlow.Failed
    }

    /** A fixed state for the Debug settings preview; the download preview advances on its own. */
    @Composable
    private fun previewState(name: String): AppUpdateState {
        val manifest = remember {
            AppUpdateManifest(commit = "0".repeat(40), versionCode = BuildConfig.VERSION_CODE + 1,
                versionName = "9.9.9+preview", size = 48L * 1048576, sha256 = "0".repeat(64), minSdk = 31,
                releaseNotes = "## Preview\n\n- Release notes appear in this card.\n- 업데이트 화면 미리보기입니다.")
        }
        var completed by remember { mutableLongStateOf(0L) }
        if (name == PREVIEW_DOWNLOADING) LaunchedEffect(Unit) {
            while (true) { kotlinx.coroutines.delay(120); completed = (completed + manifest.size / 120) % manifest.size }
        }
        return when (name) {
            PREVIEW_CHECKING -> AppUpdateState.Checking
            PREVIEW_NO_RELEASE -> AppUpdateState.NoRelease
            PREVIEW_CURRENT -> AppUpdateState.Current
            PREVIEW_AVAILABLE -> AppUpdateState.Available(manifest)
            PREVIEW_DOWNLOADING -> AppUpdateState.Downloading(manifest, completed)
            PREVIEW_READY -> AppUpdateState.Ready(manifest, java.io.File(cacheDir, "preview.apk"))
            PREVIEW_FAILED -> AppUpdateState.Failed(R.string.update_network_error)
            else -> AppUpdateState.Idle
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_CONFIRMATION, installConfirmation)
        outState.putBoolean(STATE_AWAITING_PERMISSION, awaitingInstallPermission)
    }

    override fun onResume() {
        super.onResume()
        if (!awaitingInstallPermission) return
        awaitingInstallPermission = false
        // Back from the system screen: continue the install, or say on this page what is still missing.
        if (!packageManager.canRequestPackageInstalls()) message = getString(R.string.update_allow_install)
        else if (updates.state is AppUpdateState.Ready) installConfirmation = true
    }

    private fun install(ready: AppUpdateState.Ready) {
        try {
            if (!ready.apk.isFile) { message = getString(R.string.update_cache_missing); updates.check(); return }
            if (!packageManager.canRequestPackageInstalls()) {
                startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
                awaitingInstallPermission = true
                // The page is covered at once, so its snackbar would go unseen; this one message is a
                // toast shown over the system screen.
                Toast.makeText(applicationContext, getString(R.string.update_allow_install), Toast.LENGTH_LONG).show()
                return
            }
            val uri = FileProvider.getUriForFile(this, "$packageName.app-updates", ready.apk)
            startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        } catch (_: ActivityNotFoundException) { message = getString(R.string.update_installer_missing) }
        catch (_: SecurityException) { message = getString(R.string.update_installer_missing) }
    }

    companion object {
        /** Debug builds only: open the screen in a fixed state (one of the PREVIEW_* names). */
        const val EXTRA_PREVIEW_STATE = "dev.terminal.app.extra.UPDATE_PREVIEW_STATE"
        const val PREVIEW_IDLE = "idle"
        const val PREVIEW_CHECKING = "checking"
        const val PREVIEW_NO_RELEASE = "no-release"
        const val PREVIEW_CURRENT = "current"
        const val PREVIEW_AVAILABLE = "available"
        const val PREVIEW_DOWNLOADING = "downloading"
        const val PREVIEW_READY = "ready"
        const val PREVIEW_FAILED = "failed"
        private const val STATE_CONFIRMATION = "install-confirmation"
        private const val STATE_AWAITING_PERMISSION = "awaiting-install-permission"
    }
}
