package dev.terminal.runtime.diagnostics

import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.PowerManager
import android.os.StatFs
import android.util.Log

/** Implemented by the Application: runtime code archives reports in the app's report history. */
interface FailureReportSink {
    /** The stored report ID, or null when it could not be stored. Must not throw. */
    fun recordFailureReport(kind: String, summary: String, text: String): String?
}

/**
 * A detailed, app-private report for a failed AVF image or Userspace Linux installation. Unlike
 * the metadata-only AVF diagnostic log it keeps exception messages, stack traces and command
 * output tails, because those identify the cause. URL query strings are redacted.
 */
object InstallFailureReports {
    const val KIND = "install"
    private const val TAG = "TermInstallReport"
    private const val MAX_ERROR_CHARS = 40_000
    private const val MAX_EVENTS = 40

    /** Never throws: a report failure must not replace the installation failure. */
    fun record(context: Context, title: String, fields: List<Pair<String, Any?>>, error: Throwable?,
        diagnosticOwner: String? = null): String? = runCatching {
        val app = context.applicationContext
        val sink = app as? FailureReportSink ?: return null
        val text = installFailureReportText(System.currentTimeMillis(), title, listOf(
            "Failure" to fields,
            "App" to appFields(app),
            "Device" to deviceFields(),
            "State" to stateFields(app),
        ), error?.let(::errorText), diagnosticOwner?.let { owner ->
            dev.terminal.runtime.lifecycle.ConnectionDiagnostics.recentEntries(MAX_EVENTS) { "owner=$owner " in it }
        })
        val summary = listOfNotNull(title, error?.let(::rootCauseSummary)).joinToString(": ")
        sink.recordFailureReport(KIND, summary, text).also { id ->
            Log.w(TAG, "$title (report ${id ?: "not stored"})", error)
        }
    }.onFailure { Log.w(TAG, "Installation failure report was not recorded", it) }.getOrNull()

    private fun appFields(context: Context): List<Pair<String, Any?>> {
        val info = runCatching { context.packageManager.getPackageInfo(context.packageName, 0) }.getOrNull()
        return listOf(
            "Package" to context.packageName,
            "Version" to info?.let { "${it.versionName} (${it.longVersionCode})" },
            "Process" to Application.getProcessName(),
        )
    }

    private fun deviceFields(): List<Pair<String, Any?>> = listOf(
        "Model" to "${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE})",
        "Android" to "${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})",
        "Security patch" to Build.VERSION.SECURITY_PATCH,
        "Build" to Build.DISPLAY,
        "ABIs" to Build.SUPPORTED_ABIS.joinToString(","),
        "Page size" to runCatching { android.system.Os.sysconf(android.system.OsConstants._SC_PAGESIZE) }.getOrNull(),
    )

    private fun stateFields(context: Context): List<Pair<String, Any?>> = buildList {
        runCatching { StatFs(context.filesDir.path) }.getOrNull()?.let {
            add("App storage free" to "${it.availableBytes} of ${it.totalBytes} bytes")
        }
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        add("Network" to runCatching {
            val capabilities = connectivity.getNetworkCapabilities(connectivity.activeNetwork) ?: return@runCatching "none"
            buildList {
                if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) add("wifi")
                if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) add("cellular")
                if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) add("ethernet")
                if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) add("vpn")
                add(if (capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) "validated" else "not-validated")
                add(if (capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)) "unmetered" else "metered")
            }.joinToString(",")
        }.getOrNull())
        add("Data saver" to runCatching { when (connectivity.restrictBackgroundStatus) {
            ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED -> "enabled"
            ConnectivityManager.RESTRICT_BACKGROUND_STATUS_WHITELISTED -> "enabled, app exempt"
            else -> "disabled"
        } }.getOrNull())
        val power = context.getSystemService(PowerManager::class.java)
        add("Power" to runCatching {
            "battery-optimization-exempt=${power.isIgnoringBatteryOptimizations(context.packageName)} " +
                "power-save=${power.isPowerSaveMode} device-idle=${power.isDeviceIdleMode} interactive=${power.isInteractive}"
        }.getOrNull())
        add("Standby bucket" to runCatching {
            context.getSystemService(android.app.usage.UsageStatsManager::class.java).appStandbyBucket
        }.getOrNull())
    }

    private fun errorText(error: Throwable): String {
        val text = redactUrlQueries(error.stackTraceToString())
        return if (text.length <= MAX_ERROR_CHARS) text else text.take(MAX_ERROR_CHARS) + "\n[Error truncated]"
    }

    private fun rootCauseSummary(error: Throwable): String {
        var cause = error
        var depth = 0
        while (depth++ < 16) cause = cause.cause?.takeIf { it !== cause } ?: break
        return redactUrlQueries("${cause.javaClass.simpleName}: ${cause.message.orEmpty()}")
            .lineSequence().first().take(160)
    }
}

/** Signed CDN redirects carry credentials in their query string. */
internal fun redactUrlQueries(text: String): String =
    Regex("""(https?://[^\s?#"'<>]+)\?[^\s"'<>]*""").replace(text) { "${it.groupValues[1]}?[redacted]" }

/** Locale-neutral like crash reports: labels stay English so a report reads the same when shared. */
internal fun installFailureReportText(capturedAt: Long, title: String,
    sections: List<Pair<String, List<Pair<String, Any?>>>>, error: String?, events: List<String>?): String = buildString {
    appendLine(title)
    appendLine("Time: ${java.util.Date(capturedAt)}")
    for ((section, fields) in sections) {
        val present = fields.filter { (_, value) -> value != null && value.toString().isNotBlank() }
        if (present.isEmpty()) continue
        appendLine()
        appendLine("[$section]")
        for ((name, value) in present) appendLine("$name: ${redactUrlQueries(value.toString())}")
    }
    appendLine()
    appendLine("[Error]")
    appendLine(error?.trimEnd() ?: "No exception was captured.")
    if (events != null) {
        appendLine()
        appendLine("[Recent AVF diagnostic events]")
        if (events.isEmpty()) appendLine("None recorded (the AVF diagnostic log may be disabled).")
        else events.forEach(::appendLine)
    }
}
