package dev.terminal.app

import dev.terminal.runtime.session.SessionLaunchSpec
import org.json.JSONArray
import org.json.JSONObject

/** A resolved workspace startup launch waiting for the previous launch to settle. */
internal data class WorkspaceStartupLaunch(val workspaceId: String, val spec: SessionLaunchSpec)

internal fun encodeWorkspaceStartupLaunches(launches: List<WorkspaceStartupLaunch>): String = JSONArray().apply {
    launches.forEach { launch -> put(JSONObject().put("workspaceId", launch.workspaceId).put("spec", launch.spec.toJson())) }
}.toString()

internal fun decodeWorkspaceStartupLaunches(encoded: String?): List<WorkspaceStartupLaunch> =
    encoded?.let { JSONArray(it) }?.let { array ->
        List(array.length()) { index ->
            val launch = array.getJSONObject(index)
            WorkspaceStartupLaunch(launch.getString("workspaceId"),
                SessionLaunchSpec.fromJson(launch.getJSONObject("spec").toString()))
        }
    }.orEmpty()
