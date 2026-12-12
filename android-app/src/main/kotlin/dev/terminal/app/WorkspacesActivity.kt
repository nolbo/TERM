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
    private val saves = ImmediateSaves<Workspace>(lifecycleScope,
        save = { workspace ->
            val service = runtime
            if (service == null) getString(R.string.runtime_disconnected)
            else runtimeResultMessage(withContext(Dispatchers.IO) {
                runCatching { service.saveWorkspace(workspace.json().toString()) }
            }, R.string.env_workspace_save_failed)
        },
        onFailed = { error = it }, onFinished = { refresh() })
    /** An immediate save ([apply]) is running; controls stay usable and later edits queue behind it. */
    protected val applying get() = saves.applying
    /** Counts failed immediate saves; a screen then shows the last saved [state] again. */
    protected val reverts get() = saves.reverts
    /**
     * True from [expectExternalChange] until a read started after it succeeds. Until then [state]
     * may predate another screen's save, so an edit built on it could overwrite that save.
     */
    protected var awaitingRead by mutableStateOf(false)
        private set
    private var staleBefore = 0
    private var reads = 0
    private val binding = RuntimeServiceBinding(this,
        onConnected = { connected = true; refresh() },
        onDisconnected = { connected = false; error = getString(R.string.runtime_disconnected) },
        onBindFailed = { error = getString(R.string.runtime_disconnected) })
    private val runtime: IRuntimeService? get() = binding.runtime
    override fun onStop() { connected = false; super.onStop() }
    protected fun refresh() {
        // Without a service, Retry binds again; onConnected reads once it connects.
        val service = runtime ?: run { if (!binding.retry()) error = getString(R.string.runtime_disconnected); return }
        // Only the latest read may replace the state: an older one can predate a later save.
        val read = ++reads
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { WorkspaceRegistry.State.parse(service.workspacesJson) } }
            if (runtime === service && read == reads) result
                .onSuccess { state = it; error = null; if (read > staleBefore) awaitingRead = false }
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
    /** Saves [workspace] right away; see [ImmediateSaves]. */
    protected fun apply(workspace: Workspace) = saves.apply(workspace)
    /** Runs [action] once queued edits are saved, so Back or Delete never overtakes them. */
    protected fun afterApplying(action: () -> Unit) = saves.afterApplying(action)
    /** Another screen is about to save this metadata: edits wait for a read made after it. */
    protected fun expectExternalChange() {
        staleBefore = reads
        awaitingRead = true
    }
    /** Leaves after queued edits are saved, so the previous screen reads them. */
    protected fun leave() = afterApplying { finish() }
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
