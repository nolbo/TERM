package dev.terminal.app

import android.content.Context
import android.content.Intent
import android.os.Bundle
import dev.terminal.app.ui.WorkspaceLaunchEditor

/**
 * Edits one launch configuration. For a new workspace it returns the edit to its parent draft.
 * For a saved workspace ([EXTRA_WORKSPACE_ID]) it saves that workspace itself: each change at
 * once, a new configuration with Save, and Delete after confirmation. It never writes Profile metadata.
 */
class WorkspaceLaunchEditActivity : WorkspaceSettingsActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val draft = intent.getStringExtra(EXTRA_DRAFT) ?: run { finish(); return }
        val workspaceId = intent.getStringExtra(EXTRA_WORKSPACE_ID)
        val profiles = SessionProfiles(this).all()
        if (workspaceId == null) {
            compose { WorkspaceLaunchEditor(draft, profiles,
                onSave = { launch ->
                    setResult(RESULT_OK, Intent().putExtra(EXTRA_DRAFT, launch.json().toString()))
                    finish()
                },
                onDelete = { id ->
                    setResult(RESULT_OK, Intent().putExtra(EXTRA_DELETED_ID, id))
                    finish()
                }, onBack = { finish() }) }
            return
        }
        val launchId = org.json.JSONObject(draft).getString("id")
        compose {
            val workspace = state?.workspaces?.firstOrNull { it.id == workspaceId }
            WorkspaceLaunchEditor(draft, profiles, immediate = true,
                saved = workspace?.launches?.firstOrNull { it.id == launchId },
                applying = applying, reverts = reverts, enabled = workspace != null, saving = saving,
                error = error, onErrorShown = { error = null },
                onApply = { launch ->
                    workspace?.let { apply(it.copy(temporary = false, launches = it.launches.map { old -> if (old.id == launch.id) launch else old })) }
                },
                onSave = { launch ->
                    workspace?.let { saved -> mutate({ finish() }) {
                        it.saveWorkspace(saved.copy(temporary = false, launches = saved.launches + launch).json().toString())
                    } }
                },
                onDelete = { id ->
                    afterApplying { workspace?.let { saved -> mutate({ finish() }) {
                        it.saveWorkspace(saved.copy(launches = saved.launches.filterNot { launch -> launch.id == id }).json().toString())
                    } } }
                },
                onBack = { leave() })
        }
    }

    companion object {
        const val EXTRA_DRAFT = "workspaceLaunchDraft"
        const val EXTRA_DELETED_ID = "workspaceLaunchDeletedId"
        private const val EXTRA_WORKSPACE_ID = "workspaceId"
        fun intent(context: Context, draft: String, workspaceId: String? = null) =
            Intent(context, WorkspaceLaunchEditActivity::class.java)
                .putExtra(EXTRA_DRAFT, draft).putExtra(EXTRA_WORKSPACE_ID, workspaceId)
    }
}
