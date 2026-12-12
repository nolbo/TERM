package dev.terminal.app

import android.app.Application
import java.io.PrintWriter
import java.io.StringWriter

class TerminalApplication : Application(), androidx.work.Configuration.Provider,
    dev.terminal.runtime.lifecycle.RuntimeBackendProvider, dev.terminal.runtime.diagnostics.FailureReportSink {
    override fun createAvfBackend(context: android.content.Context): dev.terminal.runtime.api.RuntimeBackend =
        dev.terminal.runtime.avf.system.AospAvfRuntime.createBackend(context)

    /** Installation failures from any app process join the same report history as crashes. */
    override fun recordFailureReport(kind: String, summary: String, text: String): String? =
        runCatching { CrashReportStore.from(this).record(text, summary, kind = kind).id }.getOrNull()

    override val workManagerConfiguration: androidx.work.Configuration
        get() = androidx.work.Configuration.Builder().setDefaultProcessName(packageName).build()
    internal val appUpdates by lazy { dev.terminal.app.update.AppUpdateController(this) }
    internal val terminalSessions by lazy { TerminalSessionStore(this) }

    override fun onCreate() {
        super.onCreate()
        // Runtime code in the app process (default environment names, image workers) uses localized text.
        dev.terminal.runtime.RuntimeUserText.install(this)
        // The UI process owns the app theme; runtime processes show no windows.
        if (Application.getProcessName() == packageName) AppTheme.restore(this)
        dev.terminal.runtime.lifecycle.ConnectionDiagnostics.initialize(filesDir)
        dev.terminal.runtime.lifecycle.ConnectionDiagnostics.record("process.create", code =
            "sdk:${android.os.Build.VERSION.SDK_INT}.build:${BuildConfig.VERSION_CODE}")
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching {
                val capturedAt = System.currentTimeMillis()
                val text = CrashReportStore.header(capturedAt, Application.getProcessName(), thread.name) +
                    StringWriter().also { error.printStackTrace(PrintWriter(it)) }
                val archived = runCatching { CrashReportStore.from(this).record(text, error.toString(), capturedAt) }.getOrNull()
                val editor = getSharedPreferences(CrashReportStore.PREFERENCES, MODE_PRIVATE).edit()
                    .putString(CrashReportStore.KEY_REPORT, archived?.text ?: text)
                if (archived != null) editor.putString(CrashReportStore.KEY_REPORT_ID, archived.id)
                else editor.remove(CrashReportStore.KEY_REPORT_ID)
                // The dying process must commit before delegating to Android's crash handler.
                editor.commit()
            }
            previous?.uncaughtException(thread, error)
        }
    }
}
