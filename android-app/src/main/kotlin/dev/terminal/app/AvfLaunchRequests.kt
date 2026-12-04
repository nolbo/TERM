package dev.terminal.app

import android.os.Bundle
import dev.terminal.app.ui.SessionUi
import dev.terminal.app.ui.avfLaunchTab
import dev.terminal.runtime.session.SessionLaunchSpec
import org.json.JSONArray
import org.json.JSONObject

/**
 * UI-side AVF launch requests, from the placeholder tab until the runtime acknowledges the
 * request with its own session row. Survives Activity recreation through [save]/[restore].
 */
internal class AvfLaunchRequests {
    /** Request id to the workspace the launch was started in. */
    val workspaces = mutableMapOf<String, String?>()
    /** Placeholder tabs not yet reported by the runtime. */
    var unconfirmed = emptyList<SessionUi>()
    /** Requests already sent to the runtime. */
    val submitted = mutableSetOf<String>()
    /** Requests whose environment installation the user already approved. */
    val installationApproved = mutableSetOf<String>()
    /** Replacement session ids whose initial focus request belongs to the placeholder tab. */
    val focusHandoffs = mutableSetOf<String>()
    /** Requests whose failure dialog was already shown. */
    val presentedFailures = mutableSetOf<String>()

    /** Drops placeholders the runtime now reports in [rows]. */
    fun acknowledge(rows: List<SessionUi>) {
        val acknowledged = rows.mapNotNull { it.launchRequestId }.toSet()
        unconfirmed = unconfirmed.filter { it.launchRequestId !in acknowledged }
        submitted.retainAll(unconfirmed.mapNotNull { it.launchRequestId }.toSet())
    }

    fun save(outState: Bundle) {
        outState.putString(KEY_UNCONFIRMED, JSONArray().apply {
            unconfirmed.forEach { launch ->
                put(JSONObject().put("requestId", launch.launchRequestId).put("spec", launch.launchSpec?.toJson())
                    .put("error", launch.launchError ?: JSONObject.NULL)
                    .put("workspace", workspaces[launch.launchRequestId] ?: JSONObject.NULL))
            }
        }.toString())
        outState.putStringArrayList(KEY_SUBMITTED, ArrayList(submitted))
        outState.putStringArrayList(KEY_INSTALLATION_APPROVED, ArrayList(installationApproved))
        outState.putStringArrayList(KEY_PRESENTED_FAILURES, ArrayList(presentedFailures))
    }

    fun restore(savedInstanceState: Bundle?) {
        unconfirmed = runCatching {
            val requests = JSONArray(savedInstanceState?.getString(KEY_UNCONFIRMED) ?: "[]")
            (0 until requests.length()).map { index ->
                val request = requests.getJSONObject(index)
                val spec = SessionLaunchSpec.fromJson(request.getJSONObject("spec").toString())
                workspaces[request.getString("requestId")] = request.optString("workspace").takeIf { !request.isNull("workspace") && it.isNotEmpty() }
                val error = request.takeIf { !it.isNull("error") }?.getString("error")
                avfLaunchTab(request.getString("requestId"), spec)
                    .let { if (error == null) it else it.copy(state = "LAUNCH_FAILED", launchError = error) }
            }
        }.getOrDefault(emptyList())
        submitted += savedInstanceState?.getStringArrayList(KEY_SUBMITTED).orEmpty()
        installationApproved += savedInstanceState?.getStringArrayList(KEY_INSTALLATION_APPROVED).orEmpty()
        presentedFailures += savedInstanceState?.getStringArrayList(KEY_PRESENTED_FAILURES).orEmpty()
    }

    private companion object {
        const val KEY_UNCONFIRMED = "unconfirmed-avf-launches"
        const val KEY_SUBMITTED = "submitted-avf-launches"
        const val KEY_INSTALLATION_APPROVED = "installation-approved-avf-launches"
        const val KEY_PRESENTED_FAILURES = "presented-avf-launch-failures"
    }
}
