@file:OptIn(androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)
package dev.terminal.app

import android.content.ContentResolver
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.text.format.Formatter
import android.util.Log
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.IntentCompat
import androidx.lifecycle.lifecycleScope
import dev.terminal.app.ui.TerminalActivity
import dev.terminal.app.ui.UserFacingException
import dev.terminal.app.ui.userFacingMessage
import dev.terminal.runtime.lifecycle.VmRuntimeService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Android share-sheet entry point ("Linux로 보내기"); it imports content but never owns the VM or
 * a shell.
 *
 * The temporary read grant for the shared URI belongs to this activity, so it stays open as a
 * small progress dialog until the copy finishes. Cancel or Back stops the copy and deletes the
 * partial file. As an AppCompat [TerminalActivity] it follows the app's own language.
 */
class ShareToLinuxActivity : TerminalActivity() {
    private var copied by mutableStateOf(0L)
    private var total by mutableStateOf<Long?>(null)
    private var name by mutableStateOf("")
    private var copy: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // The manifest keeps configuration changes from recreating this activity. A restore after
        // process death has lost both the copy and the read grant, so the user must share again.
        if (savedInstanceState != null) {
            Toast.makeText(applicationContext, getString(R.string.env_share_interrupted), Toast.LENGTH_LONG).show()
            finish()
            return
        }
        val uri = runCatching { sharedUri(intent) }.getOrElse {
            showFailure(it)
            finish()
            return
        }
        compose { ShareProgressDialog() }
        copy = lifecycleScope.launch {
            try {
                val (displayName, size) = withContext(Dispatchers.IO) { describe(uri) }
                name = displayName
                total = size
                val imported = withContext(Dispatchers.IO) { importSharedContent(uri, displayName) }
                // Delivery into a running VM is best effort; the file is already in the inbox.
                runCatching { startForegroundService(Intent(this@ShareToLinuxActivity, VmRuntimeService::class.java)) }
                    .onFailure { Log.w("TERM", "Could not start the runtime after a share", it) }
                // The activity closes right away, so the result is a toast.
                Toast.makeText(applicationContext, getString(R.string.env_share_done, imported.name), Toast.LENGTH_SHORT).show()
            } catch (cancelled: CancellationException) {
                // Cancel, Back or leaving the activity: not a failure.
                throw cancelled
            } catch (failure: Exception) {
                showFailure(failure)
            } finally {
                if (!isFinishing) finish()
            }
        }
    }

    @androidx.compose.runtime.Composable
    private fun ShareProgressDialog() {
        val cancel = { copy?.cancel(); finish() }
        // Back (delivered to the dialog window) cancels like the button; an outside tap does nothing.
        AlertDialog(onDismissRequest = cancel,
            properties = DialogProperties(dismissOnClickOutside = false),
            title = { Text(stringResource(R.string.env_share_title)) },
            text = {
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(name.ifEmpty { stringResource(R.string.env_share_preparing) }, style = MaterialTheme.typography.bodyLarge)
                    val size = total
                    if (size != null && size > 0) {
                        LinearWavyProgressIndicator(progress = { (copied.toFloat() / size).coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
                        Text(stringResource(R.string.env_share_progress, Formatter.formatShortFileSize(this@ShareToLinuxActivity, copied),
                            Formatter.formatShortFileSize(this@ShareToLinuxActivity, size)),
                            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    } else {
                        LinearWavyProgressIndicator(modifier = Modifier.fillMaxWidth())
                        if (copied > 0) Text(Formatter.formatShortFileSize(this@ShareToLinuxActivity, copied),
                            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = cancel, shapes = ButtonDefaults.shapes()) { Text(stringResource(R.string.cancel)) }
            })
    }

    override fun onDestroy() {
        if (!isChangingConfigurations) copy?.cancel()
        super.onDestroy()
    }

    private fun sharedUri(intent: Intent): Uri {
        if (intent.action != Intent.ACTION_SEND) throw UserFacingException(getString(R.string.share_import_unsupported))
        val uri = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
            ?: throw UserFacingException(getString(R.string.share_import_missing))
        if (uri.scheme != ContentResolver.SCHEME_CONTENT) throw UserFacingException(getString(R.string.share_import_unsupported))
        return uri
    }

    /** A safe inbox file name and the size the provider reports, if any. */
    private fun describe(uri: Uri): Pair<String, Long?> {
        val (displayName, size) = runCatching {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                if (!cursor.moveToFirst()) null to null
                else (if (cursor.isNull(0)) null else cursor.getString(0)) to (if (cursor.isNull(1)) null else cursor.getLong(1))
            }
        }.getOrNull() ?: (null to null)
        return safeSharedFileName(displayName, System.currentTimeMillis()) to size?.takeIf { it > 0 }
    }

    private suspend fun importSharedContent(uri: Uri, name: String): File {
        val inbox = File(filesDir, "shared-vms/default/inbox").apply { mkdirs() }
        val requestedTarget = File(inbox, name).canonicalFile
        val target = if (requestedTarget.exists()) {
            File(inbox, "${requestedTarget.nameWithoutExtension}-${System.currentTimeMillis()}" +
                requestedTarget.extension.takeIf { it.isNotEmpty() }?.let { ".$it" }.orEmpty()).canonicalFile
        } else {
            requestedTarget
        }
        // The name is already sanitized; this guards the inbox boundary itself.
        if (!target.toPath().startsWith(inbox.canonicalFile.toPath())) throw UserFacingException(getString(R.string.env_share_failed))
        val staging = File.createTempFile(".share-", ".part", inbox).canonicalFile
        try {
            val input = try {
                contentResolver.openInputStream(uri)
            } catch (failure: Exception) {
                throw UserFacingException(getString(R.string.env_share_open_failed), failure)
            } ?: throw UserFacingException(getString(R.string.env_share_open_failed))
            input.use {
                staging.outputStream().use { output ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    var count = 0L
                    var reported = 0L
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val read = try { input.read(buffer) } catch (failure: IOException) {
                            throw UserFacingException(getString(R.string.env_share_open_failed), failure)
                        }
                        if (read < 0) break
                        count += read
                        if (count > MAX_SHARED_BYTES) throw UserFacingException(getString(R.string.share_import_too_large))
                        try { output.write(buffer, 0, read) } catch (failure: IOException) {
                            throw UserFacingException(getString(R.string.env_share_copy_failed), failure)
                        }
                        // Snapshot state may be written off the main thread; report every 256 KiB.
                        if (count - reported >= PROGRESS_STEP) { reported = count; copied = count }
                    }
                    copied = count
                }
            }
            try {
                runCatching {
                    Files.move(staging.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                }.getOrElse {
                    Files.move(staging.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
                }
            } catch (failure: IOException) {
                throw UserFacingException(getString(R.string.env_share_copy_failed), failure)
            }
        } finally {
            if (staging.exists()) staging.delete()
        }
        return target
    }

    /** Every failure is localized; developer detail goes to the log only. */
    private fun showFailure(failure: Throwable) {
        Toast.makeText(applicationContext, userFacingMessage(failure, R.string.env_share_failed), Toast.LENGTH_LONG).show()
    }

    private companion object {
        const val MAX_SHARED_BYTES = 1_073_741_824L
        const val PROGRESS_STEP = 256L * 1024
    }
}

/** Inbox file names keep only portable characters; a provider without a name gets a dated one. */
internal fun safeSharedFileName(displayName: String?, now: Long): String =
    displayName?.replace(Regex("[^A-Za-z0-9._-]"), "_")?.take(120)?.takeIf { it.isNotBlank() && it.any { c -> c != '.' && c != '_' } }
        ?: "shared-$now"
