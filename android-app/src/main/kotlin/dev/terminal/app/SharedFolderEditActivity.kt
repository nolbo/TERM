@file:OptIn(androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)

package dev.terminal.app

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.compose.foundation.layout.*
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import dev.terminal.app.ui.*
import dev.terminal.runtime.ipc.IRuntimeService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Edits a saved shared folder: each change is saved at once, and the page shows the runtime's copy
 * once no save is running. It owns only its service binding, never files, sessions or jobs.
 */
class SharedFolderEditActivity : TerminalActivity() {
    private var snapshot by mutableStateOf<SharedFoldersSnapshot?>(null)
    private var error by mutableStateOf<String?>(null)
    private var saving by mutableStateOf(false)
    private var connected by mutableStateOf(false)
    private var reads = 0
    private val binding = RuntimeServiceBinding(this,
        onConnected = {
            connected = true
            refresh()
        },
        onDisconnected = {
            connected = false
            error = getString(R.string.runtime_disconnected)
        },
        onBindFailed = { error = getString(R.string.runtime_disconnected) })
    private val runtime: IRuntimeService? get() = binding.runtime
    private val saves = ImmediateSaves<dev.terminal.runtime.storage.SharedFolder>(lifecycleScope,
        save = { folder -> run(R.string.env_shared_save_failed) { it.saveSharedFolder(folder.json().toString()) } },
        onFailed = { error = it }, onFinished = { refresh() })

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val folderId = intent.getStringExtra(EXTRA_ID) ?: run { finish(); return }
        compose {
            val persisted = snapshot?.folders?.firstOrNull { it.id == folderId }
            var encoded by rememberSaveable(folderId) { mutableStateOf<String?>(null) }
            var generation by rememberSaveable(folderId) { mutableIntStateOf(0) }
            val applying = saves.applying
            LaunchedEffect(persisted, saves.reverts) {
                if (persisted == null) return@LaunchedEffect
                if (encoded == null) encoded = persisted.json().toString()
                // Edits are saved as made: once none is running, show what the runtime holds.
                else if (!applying) { encoded = persisted.json().toString(); generation++ }
            }
            val original = encoded
            val missing = snapshot != null && persisted == null
            if (original == null) {
                // Nothing to edit yet: progress, the missing folder, or the load failure with Retry.
                SettingsPageScaffold(stringResource(R.string.shared_folder_settings), { finish() }) { padding ->
                    Column(Modifier.fillMaxSize().padding(padding).padding(horizontal = 16.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(20.dp)) {
                        val problem = error
                        when {
                            missing -> SettingsOperationError(stringResource(R.string.shared_folder_missing))
                            problem != null -> {
                                SettingsOperationError(problem)
                                OutlinedButton(onClick = { error = null; refresh() }, shapes = ButtonDefaults.shapes(),
                                    modifier = Modifier.align(Alignment.End)) { Text(stringResource(R.string.retry)) }
                            }
                            else -> LinearWavyProgressIndicator(Modifier.fillMaxWidth())
                        }
                    }
                }
            } else {
                SharedFolderEditor(original, snapshot, error, saving,
                    onSave = {}, immediate = true, generation = generation,
                    onApply = { folder -> if (persisted != null) saves.apply(folder) },
                    // The one-time copy into app-private storage keeps the page open.
                    onConvert = { folder -> mutate(R.string.env_shared_save_failed, done = { refresh() }) {
                        it.saveSharedFolder(folder.json().toString())
                    } },
                    onDelete = { id -> saves.afterApplying {
                        mutate(R.string.env_shared_delete_failed, done = { setResult(RESULT_OK); finish() }) { it.deleteSharedFolder(id) }
                    } },
                    onBack = { saves.afterApplying { finish() } }, canSubmit = connected && persisted != null,
                    missing = missing, onErrorShown = { error = null })
            }
        }
    }

    override fun onStop() {
        connected = false
        super.onStop()
    }

    private fun refresh() {
        // Without a service, Retry binds again; onConnected reads once it connects.
        val service = runtime ?: run { if (!binding.retry()) error = getString(R.string.runtime_disconnected); return }
        // Only the latest read may replace the snapshot: an older one can predate a later save.
        val read = ++reads
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { SharedFoldersSnapshot.parse(service.sharedFoldersJson) }
            }
            // A loaded snapshot stays when a later read fails.
            if (runtime === service && read == reads) result
                .onSuccess { snapshot = it }
                .onFailure { error = userFacingMessage(it, R.string.env_shared_load_failed) }
        }
    }

    /** Runs [action] on the service; returns the page message for a failure, or null. */
    private suspend fun run(fallback: Int, action: (IRuntimeService) -> String): String? {
        val service = runtime ?: return getString(R.string.runtime_disconnected)
        if (snapshot?.folders?.none { it.id == intent.getStringExtra(EXTRA_ID) } != false) return getString(R.string.shared_folder_missing)
        return runtimeResultMessage(withContext(Dispatchers.IO) { runCatching { action(service) } }, fallback)
    }

    /** A blocking operation (conversion or delete): the page waits for it. [fallback] names it. */
    private fun mutate(fallback: Int, done: () -> Unit, action: (IRuntimeService) -> String) {
        if (saving) return
        saving = true
        lifecycleScope.launch {
            val message = run(fallback, action)
            saving = false
            if (message == null) done() else error = message
        }
    }

    companion object {
        private const val EXTRA_ID = "sharedFolderId"
        fun intent(context: Context, folderId: String) = Intent(context, SharedFolderEditActivity::class.java)
            .putExtra(EXTRA_ID, folderId)
    }
}
