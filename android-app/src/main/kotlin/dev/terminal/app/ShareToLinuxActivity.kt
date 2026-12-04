package dev.terminal.app

import android.app.Activity
import android.content.ContentResolver
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.core.content.IntentCompat
import dev.terminal.runtime.lifecycle.VmRuntimeService
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Android share-sheet entry point; it imports content but never owns the VM or a shell.
 *
 * The temporary read grant for the shared URI belongs to this activity, so the activity stays
 * (invisibly) alive until the background copy finishes, then finishes itself.
 */
class ShareToLinuxActivity : Activity() {
    @Volatile private var cancelled = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val uri = runCatching { sharedUri(intent) }.getOrElse {
            showFailure(it)
            finish()
            return
        }
        // Only one copy per share; the manifest keeps configuration changes from recreating us.
        if (savedInstanceState != null) {
            finish()
            return
        }
        val name = displayName(uri)
        Toast.makeText(this, R.string.share_import_started, Toast.LENGTH_SHORT).show()
        Thread({
            val result = runCatching { importSharedContent(uri, name) }
            runOnUiThread {
                result.onSuccess { imported ->
                    runCatching { startForegroundService(Intent(this, VmRuntimeService::class.java)) }
                        .onSuccess { Toast.makeText(this, getString(R.string.share_import_done, imported.name), Toast.LENGTH_SHORT).show() }
                        .onFailure { showFailure(it) }
                }.onFailure { if (!cancelled) showFailure(it) }
                finish()
            }
        }, "share-to-linux").start()
    }

    override fun onDestroy() {
        if (!isChangingConfigurations) cancelled = true
        super.onDestroy()
    }

    private fun sharedUri(intent: Intent): Uri {
        require(intent.action == Intent.ACTION_SEND) { getString(R.string.share_import_unsupported) }
        val uri = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
            ?: error(getString(R.string.share_import_missing))
        require(uri.scheme == ContentResolver.SCHEME_CONTENT) { getString(R.string.share_import_unsupported) }
        return uri
    }

    private fun displayName(uri: Uri): String = runCatching {
        contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
    }.getOrNull()
        ?.replace(Regex("[^A-Za-z0-9._-]"), "_")
        ?.take(120)
        ?.ifBlank { null }
        ?: "shared-${System.currentTimeMillis()}"

    private fun importSharedContent(uri: Uri, name: String): File {
        val inbox = File(filesDir, "shared-vms/default/inbox").apply { mkdirs() }
        val requestedTarget = File(inbox, name).canonicalFile
        val target = if (requestedTarget.exists()) {
            File(inbox, "${requestedTarget.nameWithoutExtension}-${System.currentTimeMillis()}" +
                requestedTarget.extension.takeIf { it.isNotEmpty() }?.let { ".$it" }.orEmpty()).canonicalFile
        } else {
            requestedTarget
        }
        require(target.toPath().startsWith(inbox.canonicalFile.toPath())) { "Invalid shared filename" }
        val staging = File.createTempFile(".share-", ".part", inbox).canonicalFile
        try {
            contentResolver.openInputStream(uri)?.use { input ->
                staging.outputStream().use { output ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    var total = 0L
                    while (true) {
                        check(!cancelled) { "Cancelled" }
                        val count = input.read(buffer)
                        if (count < 0) break
                        total += count
                        require(total <= MAX_SHARED_BYTES) { getString(R.string.share_import_too_large) }
                        output.write(buffer, 0, count)
                    }
                }
            } ?: error("Cannot open shared content")
            runCatching {
                Files.move(staging.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            }.getOrElse {
                Files.move(staging.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            if (staging.exists()) staging.delete()
        }
        return target
    }

    private fun showFailure(error: Throwable) {
        Toast.makeText(this, getString(R.string.share_import_failed, error.message ?: error.javaClass.simpleName),
            Toast.LENGTH_LONG).show()
    }

    private companion object { const val MAX_SHARED_BYTES = 1_073_741_824L }
}
