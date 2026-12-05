package dev.terminal.app

import android.os.Bundle
import androidx.compose.runtime.*
import androidx.lifecycle.lifecycleScope
import dev.terminal.app.ui.TerminalActivity
import dev.terminal.app.ui.WorkspacesScreen
import dev.terminal.app.ui.runtimeResultMessage
import dev.terminal.app.ui.userFacingMessage
import dev.terminal.runtime.ipc.IRuntimeService
import dev.terminal.runtime.workspace.*
import kotlinx.coroutines.*

/** Settings bind to runtime-owned metadata. Stopping an Activity only detaches this client. */
abstract class WorkspaceSettingsActivity : TerminalActivity() {
    protected var state by mutableStateOf<WorkspaceRegistry.State?>(null)
        private set
    protected var error by mutableStateOf<String?>(null)
    protected var saving by mutableStateOf(false)
        private set
    protected var connected by mutableStateOf(false)
        private set
    private val binding = RuntimeServiceBinding(this,
        onConnected = { connected = true; refresh() },
        onDisconnected = { connected = false; error = getString(R.string.runtime_disconnected) },
        onBindFailed = { error = getString(R.string.runtime_disconnected) })
    private val runtime: IRuntimeService? get() = binding.runtime
    override fun onStop() { connected = false; super.onStop() }
    protected fun refresh() {
        // Without a service, Retry binds again; onConnected reads once it connects.
        val service = runtime ?: run { if (!binding.retry()) error = getString(R.string.runtime_disconnected); return }
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { WorkspaceRegistry.State.parse(service.workspacesJson) } }
            if (runtime === service) result
                .onSuccess { state = it; error = null }
                // A loaded list stays; the failure is shown on the page.
                .onFailure { error = userFacingMessage(it, R.string.env_workspace_load_failed) }
        }
    }
    /** [fallback] names the operation for failures without a service message. */
    protected fun mutate(done: () -> Unit, fallback: Int = R.string.env_workspace_save_failed, action: (IRuntimeService) -> String) {
        val service = runtime ?: run { error = getString(R.string.runtime_disconnected); return }
        if (saving) return
        saving = true
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { action(service) } }
            val message = runtimeResultMessage(result, fallback)
            saving = false
            if (message == null) done() else error = message
        }
    }
}

class WorkspacesActivity : WorkspaceSettingsActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        compose { WorkspacesScreen(state, error, connected, { finish() },
            onCreate = { startActivity(WorkspaceEditActivity.intent(this)) },
            onEdit = { startActivity(WorkspaceEditActivity.intent(this, it.id)) }, saving = saving,
            onReorder = { ids -> mutate({ refresh() }) { it.reorderWorkspaces(org.json.JSONArray(ids).toString()) } },
            onRetry = { error = null; refresh() }, onErrorShown = { error = null }) }
    }
}
