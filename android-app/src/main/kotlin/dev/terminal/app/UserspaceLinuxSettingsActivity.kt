package dev.terminal.app

import android.content.Intent
import android.os.Bundle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.lifecycleScope
import dev.terminal.app.ui.UserspaceLinuxSettingsScreen
import dev.terminal.app.ui.requireRuntime
import dev.terminal.app.ui.userFacingMessage
import dev.terminal.runtime.rootless.RootlessDnsPolicy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** Edits global DNS policy; it owns no Environment, installation or PRoot session. */
class UserspaceLinuxSettingsActivity : RuntimeInformationActivity() {
    private val screen get() = intent.getStringExtra(SettingsDetailActivity.EXTRA_CATEGORY) ?: SettingsDetailActivity.ROOTLESS
    private var policy by mutableStateOf<RootlessDnsPolicy?>(null)
    private var unavailable by mutableStateOf(false)
    private var saving by mutableStateOf(false)
    // Transient save failure for the page snackbar; not restored after recreation.
    private var saveError by mutableStateOf<String?>(null)
    private var loadJob: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (screen == "rootless-info") {
            startActivity(Intent(this, UserspaceLinuxDiagnosticsActivity::class.java)); finish(); return
        }
        compose { UserspaceLinuxSettingsScreen(screen, policy, unavailable, saving, saveError,
            intent.getIntExtra(SettingsDetailActivity.EXTRA_SECTION_INDEX, 0), { finish() }, { destination ->
                startActivity(Intent(this, UserspaceLinuxSettingsActivity::class.java)
                    .putExtra(SettingsDetailActivity.EXTRA_CATEGORY, destination))
            }, ::save, onErrorShown = { saveError = null }) }
    }

    override fun runtimeInformationChanged() {
        loadJob?.cancel()
        val service = runtime
        if (service == null) {
            unavailable = true
            return
        }
        unavailable = false
        loadJob = lifecycleScope.launch {
            runCatching { withContext(Dispatchers.IO) {
                JSONObject(service.userspaceLinuxSettingsJson)
            } }.onSuccess {
                policy = RootlessDnsPolicy.parse(it.getString("dnsMode"), it.getString("dnsServers"))
            }.onFailure {
                if (it is CancellationException) throw it
                policy = null
                unavailable = true
            }
        }
    }

    private fun save(value: RootlessDnsPolicy) {
        if (saving) return
        saving = true
        saveError = null
        val service = runtime
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) { runCatching {
                requireRuntime(service).setUserspaceLinuxDns(value.mode, value.servers.joinToString("\n"))
            } }
            saving = false
            result.exceptionOrNull()?.let { if (it is CancellationException) throw it }
            // The service returns "" on success; its failure text is not user-facing, so the
            // operation message is shown instead (a missing runtime says so).
            val detail = result.getOrNull()
            when {
                detail != null && detail.isEmpty() -> { policy = value; finish() }
                detail != null -> {
                    android.util.Log.w("TERM", "DNS policy save rejected: $detail")
                    saveError = getString(R.string.userspace_dns_save_failed)
                }
                else -> saveError = userFacingMessage(requireNotNull(result.exceptionOrNull()), R.string.userspace_dns_save_failed)
            }
        }
    }

    override fun onStop() {
        loadJob?.cancel()
        super.onStop()
    }

    companion object {
        const val DNS = "rootless-dns"
        fun owns(screen: String) = screen in setOf(SettingsDetailActivity.ROOTLESS, DNS)
    }
}
