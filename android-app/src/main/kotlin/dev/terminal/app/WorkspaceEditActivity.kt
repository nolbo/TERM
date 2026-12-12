package dev.terminal.app

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.compose.runtime.*
import dev.terminal.app.ui.WorkspaceEditScreen
import dev.terminal.app.ui.userFacingMessage
import dev.terminal.runtime.session.SessionProfile

class WorkspaceEditActivity : WorkspaceSettingsActivity() {
    private var profiles by mutableStateOf(emptyList<SessionProfile>())

    override fun onResume() {
        super.onResume()
        profiles = SessionProfiles(this).all()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val requestedId = intent.getStringExtra(EXTRA_ID)
        // Only a running create or delete holds the page; a lost runtime connection never traps the user
        // (Back still leaves, and a save reports the disconnection on the page). A saved workspace
        // saves each change at once; Back and Delete wait for those saves so neither overtakes them.
        compose { WorkspaceEditScreen(requestedId, state, profiles, error, saving,
            onBack = { leave() }, onErrorShown = { error = null }, onRetry = { error = null; refresh() },
            onSave = { workspace -> mutate({ finish() }) { it.saveWorkspace(workspace.json().toString()) } },
            onDelete = { id -> afterApplying { mutate({ finish() }, R.string.env_workspace_delete_failed) { it.deleteWorkspace(id) } } },
            applying = applying, reverts = reverts, onApply = ::apply, onLaunchSaved = { refresh() },
            onLaunchOpened = ::expectExternalChange, awaitingRead = awaitingRead,
            onRun = { workspace, launch ->
                runCatching {
                    val store = SessionProfiles(this)
                    val profile = store.all().first { it.id == launch.profileId }
                    val spec = launch.resolve(profile, store::resolve)
                    startActivity(Intent(this, MainActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                        .putExtra("workspace-launch", spec.toJson().toString()).putExtra("workspace-id", workspace.id))
                }.onFailure { error = userFacingMessage(it, R.string.env_workspace_launch_failed) }
            }) }
    }

    companion object {
        private const val EXTRA_ID = "workspaceId"
        fun intent(context: Context, workspaceId: String? = null) = Intent(context, WorkspaceEditActivity::class.java)
            .putExtra(EXTRA_ID, workspaceId)
    }
}
