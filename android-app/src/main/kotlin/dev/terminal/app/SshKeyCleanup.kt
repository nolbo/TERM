package dev.terminal.app

import android.content.Context
import dev.terminal.runtime.session.SshKeyStore
import java.io.File

/**
 * Removes imported SSH keys that no saved profile, workspace launch or pending launch still
 * references. References are found in the persisted stores on disk, so the runtime service
 * process's workspace records count too; anything that mentions a key ID keeps it.
 */
internal object SshKeyCleanup {
    private val keyId = Regex("[0-9a-f]{64}")
    /** An import in an editor that has not been saved yet stays available this long. */
    private const val DRAFT_GRACE_MS = 60 * 60 * 1000L

    fun run(context: Context): List<String> = runCatching {
        val app = context.applicationContext
        val stores = listOf(File(app.filesDir, "storage-registry.json")) +
            File(app.applicationInfo.dataDir, "shared_prefs").listFiles { file -> file.name.endsWith(".xml") }.orEmpty()
        val referenced = stores.filter(File::isFile).flatMap { file ->
            keyId.findAll(file.readText()).map { it.value }.toList()
        }.toSet()
        SshKeyStore.inFilesDir(app.filesDir).retainOnly(referenced, System.currentTimeMillis() - DRAFT_GRACE_MS)
    }.getOrDefault(emptyList())
}
