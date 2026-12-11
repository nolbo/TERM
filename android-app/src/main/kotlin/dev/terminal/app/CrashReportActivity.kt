package dev.terminal.app

import android.content.Context
import android.content.Intent
import android.os.Bundle
import dev.terminal.app.ui.CrashScreen
import dev.terminal.app.ui.TerminalActivity
import dev.terminal.app.ui.copyToClipboard
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class CrashReportActivity : TerminalActivity() {
    private var report by mutableStateOf<CrashReport?>(null)
    private var loading by mutableStateOf(true)
    private var loadFailed by mutableStateOf(false)
    private var deleting by mutableStateOf(false)
    private var deleteError by mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        lifecycleScope.launch {
            try {
                report = withContext(Dispatchers.IO) {
                    val store = CrashReportStore.from(this@CrashReportActivity)
                    val requestedId = intent.getStringExtra(EXTRA_REPORT_ID)
                    val saved = if (requestedId == null) store.importPending(this@CrashReportActivity) else store.open(requestedId)
                    saved?.also { store.acknowledge(this@CrashReportActivity, it.id) }
                }
            } catch (failure: Exception) {
                if (failure is CancellationException) throw failure
                // A read failure is not the same as "no report": say so instead of showing the empty state.
                android.util.Log.w("TERM", "Crash report load failed", failure)
                loadFailed = true
            }
            loading = false
        }
        compose { CrashScreen(::closeReport, when {
            loading -> getString(R.string.crash_reports_loading)
            loadFailed -> getString(R.string.misc_crash_report_load_failed)
            else -> report?.text ?: getString(R.string.crash_report_empty)
        }, onCopy = { snackbar ->
            report?.let { copyToClipboard(this, getString(if (it.kind == KIND_INSTALL) R.string.install_report_title
                else R.string.crash_report_title), it.text, snackbar) }
        }, onDelete = ::deleteReport, canCopy = report != null, deleting = deleting, deleteError = deleteError,
            onDeleteErrorShown = { deleteError = null }, installFailure = report?.kind == KIND_INSTALL) }
    }

    private fun deleteReport() {
        val selected = report ?: return
        if (deleting) return
        deleting = true
        deleteError = null
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) { CrashReportStore.from(this@CrashReportActivity).delete(selected.id) }
                closeReport()
            } catch (failure: Exception) {
                if (failure is CancellationException) throw failure
                deleteError = getString(R.string.crash_report_delete_failed)
            } finally {
                deleting = false
            }
        }
    }

    private fun closeReport() {
        finish()
    }

    companion object {
        private const val EXTRA_REPORT_ID = "crash_report_id"
        internal fun intent(context: Context, reportId: String) =
            Intent(context, CrashReportActivity::class.java).putExtra(EXTRA_REPORT_ID, reportId)
    }
}
