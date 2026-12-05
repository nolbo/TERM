@file:OptIn(androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)

package dev.terminal.app

import android.os.Bundle
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.terminal.app.ui.SettingsOperationError
import dev.terminal.app.ui.SettingsPageScaffold
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.lifecycle.lifecycleScope
import dev.terminal.runtime.ipc.IRuntimeService
import dev.terminal.app.ui.SharedFolderEditor
import dev.terminal.app.ui.SharedFoldersSnapshot
import dev.terminal.app.ui.TerminalActivity
import dev.terminal.app.ui.runtimeResultMessage
import dev.terminal.app.ui.userFacingMessage
import dev.terminal.runtime.storage.SharedFolder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** A creation draft is UI-owned; only Save writes through the existing runtime service. */
class SharedFolderCreateActivity : TerminalActivity() {
    private var snapshot by mutableStateOf<SharedFoldersSnapshot?>(null)
    /** Transient save failures, shown once on the page snackbar. */
    private var error by mutableStateOf<String?>(null)
    /** Why the shared folder list could not be read: page state with Retry, kept until a read succeeds. */
    private var loadError by mutableStateOf<String?>(null)
    private var saving by mutableStateOf(false)
    private var connected by mutableStateOf(false)
    private val binding = RuntimeServiceBinding(this,
        onConnected = {
            connected = true
            refresh()
        },
        onDisconnected = {
            connected = false
            if (snapshot == null) loadError = getString(R.string.runtime_disconnected)
            else error = getString(R.string.runtime_disconnected)
        },
        onBindFailed = { loadError = getString(R.string.runtime_disconnected) })
    private val runtime: IRuntimeService? get() = binding.runtime

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        compose {
            val encoded = rememberSaveable {
                JSONObject().put("id", UUID.randomUUID().toString()).put("name", "")
                    .put("environments", JSONArray()).put("_new", true).toString()
            }
            val problem = loadError
            if (snapshot == null && problem != null) {
                // Save needs the list; say why it is unavailable instead of leaving Save disabled.
                SettingsPageScaffold(stringResource(R.string.shared_folder_create), { finish() }) { padding ->
                    Column(Modifier.fillMaxSize().padding(padding).padding(horizontal = 16.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(20.dp)) {
                        SettingsOperationError(problem)
                        OutlinedButton(onClick = { loadError = null; refresh() }, shapes = ButtonDefaults.shapes(),
                            modifier = Modifier.align(Alignment.End)) { Text(stringResource(R.string.retry)) }
                    }
                }
            } else SharedFolderEditor(encoded, snapshot, error, saving,
                onSave = ::save, onBack = { finish() }, canSubmit = connected && snapshot != null,
                onErrorShown = { error = null })
        }
    }

    private fun refresh() {
        // Without a service, Retry binds again; onConnected reads once it connects.
        val service = runtime ?: run { if (!binding.retry()) loadError = getString(R.string.runtime_disconnected); return }
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { SharedFoldersSnapshot.parse(service.sharedFoldersJson) }
            }
            if (runtime === service) result
                .onSuccess { snapshot = it; loadError = null }
                .onFailure { loadError = userFacingMessage(it, R.string.env_shared_load_failed) }
        }
    }

    override fun onStop() {
        connected = false
        super.onStop()
    }

    private fun save(folder: SharedFolder) {
        val service = runtime ?: run { error = getString(R.string.runtime_disconnected); return }
        if (saving || snapshot == null) return
        saving = true
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { service.saveSharedFolder(folder.json().toString()) } }
            val message = runtimeResultMessage(result, R.string.env_shared_save_failed)
            saving = false
            if (message == null) {
                setResult(RESULT_OK)
                finish()
            } else error = message
        }
    }
}
