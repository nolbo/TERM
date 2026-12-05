package dev.terminal.app

import android.content.Intent
import android.os.Bundle
import androidx.compose.runtime.*
import androidx.lifecycle.lifecycleScope
import dev.terminal.runtime.ipc.IRuntimeService
import dev.terminal.app.ui.*
import kotlinx.coroutines.*

class SharedFoldersActivity : TerminalActivity() {
    private var snapshot by mutableStateOf<SharedFoldersSnapshot?>(null)
    private var error by mutableStateOf<String?>(null)
    private var observing: Job? = null
    private val binding = RuntimeServiceBinding(this,
        onConnected = {
            observing?.cancel()
            observing = lifecycleScope.launch { refresh() }
        },
        onDisconnected = { error = getString(R.string.runtime_disconnected) })
    private val runtime: IRuntimeService? get() = binding.runtime
    private val order by lazy { SettingsListOrder(this, SettingsListOrder.SHARED_FOLDERS) }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        compose { SharedFoldersScreen(snapshot, error, { finish() },
            onCreate = { startActivity(Intent(this, SharedFolderCreateActivity::class.java)) },
            onEdit = { folder -> startActivity(SharedFolderEditActivity.intent(this, folder.id)) },
            onReorder = { ids ->
                snapshot?.let { current ->
                    order.reorder(current.folders.map { it.id }, ids)
                    snapshot = current.copy(folders = order.apply(current.folders) { it.id })
                }
            }) }
    }
    override fun onStop() { observing?.cancel(); observing = null; super.onStop() }
    private suspend fun refresh() {
        val service = runtime ?: return
        val result = withContext(Dispatchers.IO) { runCatching { SharedFoldersSnapshot.parse(service.sharedFoldersJson) } }
        if (runtime === service) { snapshot = result.getOrNull()?.let { it.copy(folders = order.apply(it.folders) { folder -> folder.id }) }; if (result.isFailure) error = result.exceptionOrNull()?.message }
    }
}
