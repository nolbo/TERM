package dev.terminal.app

import android.content.Context
import android.content.Intent
import dev.terminal.runtime.session.EnvironmentRegistry
import dev.terminal.runtime.session.SessionRuntime
import dev.terminal.runtime.session.StorageRegistry

/** Opens the environment detail screen for a profile's `(runtime, storageId)` storage. */
internal fun environmentDetailIntent(context: Context, runtime: String, storageId: String): Intent {
    val id = EnvironmentRegistry(context.filesDir).transaction(SessionProfiles(context).builtIns()) {
        forStorage(StorageRegistry.Key(requireNotNull(SessionRuntime.fromWireName(runtime)), storageId)).id
    }
    return EnvironmentDetailActivity.intent(context, id.value)
}
