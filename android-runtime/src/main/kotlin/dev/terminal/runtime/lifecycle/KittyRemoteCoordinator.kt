package dev.terminal.runtime.lifecycle

import dev.terminal.runtime.session.KittyRemoteControl
import dev.terminal.runtime.session.SessionRuntime
import dev.terminal.runtime.session.UnifiedSessionRegistry
import java.util.concurrent.ConcurrentHashMap

/**
 * Kitty window identities, explicit window titles and remote-control grants for VmRuntimeService.
 * Owns only this state (concurrent maps, no service monitor); session operations go through the
 * service-supplied registry and snapshot pipeline. Remote-created children never receive a grant.
 */
internal class KittyRemoteCoordinator(
    private val registry: () -> UnifiedSessionRegistry?,
    private val snapshots: SessionSnapshotPipeline,
    private val nextWindowId: () -> Int,
    private val remoteEnabled: () -> Boolean,
    private val focused: () -> String?,
    private val requestFocus: (String) -> Unit,
    /** The child environment for a remote launch: TERM, login-shell and window-identity variables. */
    private val childEnvironment: (windowId: Int, requested: Map<String, String>, args: List<String>) -> Map<String, String>,
) {
    private val identities = ConcurrentHashMap<String, Int>()
    private val grants = ConcurrentHashMap.newKeySet<String>()
    private val titles = ConcurrentHashMap<String, String>()

    private val remote = KittyRemoteControl(object : KittyRemoteControl.Host {
        override fun allowed(source: String) = source in grants && remoteEnabled()
        override fun focused() = this@KittyRemoteCoordinator.focused()
        override suspend fun windows(): List<KittyRemoteControl.Window> {
            val registry = registry() ?: return emptyList()
            return registry.list().getOrThrow().mapNotNull { session ->
                val runtime = registry.runtimeOf(session.id) ?: return@mapNotNull null
                val id = identities.getOrPut(session.id) { nextWindowId() }
                KittyRemoteControl.Window(id, runtime, session.copy(title = titles[session.id] ?: session.title))
            }
        }
        override suspend fun launch(source: KittyRemoteControl.Window, args: List<String>, cwd: String,
            env: Map<String, String>, title: String): KittyRemoteControl.Window {
            val registry = registry() ?: error("Runtime unavailable")
            val id = nextWindowId()
            val result = snapshots.mutateAndRefresh(registry) {
                registry.create(source.runtime, if (source.runtime == SessionRuntime.NATIVE) "/system/bin/sh" else "/bin/sh",
                    cwd, childEnvironment(id, env, args), source.session.rows, source.session.cols,
                    storageId = requireNotNull(registry.storageOf(source.session.id))).onSuccess { identities[it.id] = id }
            }.operation.getOrThrow()
            snapshots.setInitialTitle(result.id, title).getOrThrow()
            titles[result.id] = title
            return KittyRemoteControl.Window(id, source.runtime, result)
        }
        override suspend fun focus(window: KittyRemoteControl.Window) = requestFocus(window.session.id)
        override suspend fun title(window: KittyRemoteControl.Window, title: String) {
            snapshots.rename(window.session.id, title).getOrThrow()
            titles[window.session.id] = title
        }
        override suspend fun close(window: KittyRemoteControl.Window) {
            val client = registry() ?: error("Runtime unavailable")
            snapshots.mutateAndRefresh(client) { client.terminate(window.session.id, SIGKILL) }.operation.getOrThrow()
            forget(window.session.id)
        }
        override suspend fun resize(window: KittyRemoteControl.Window, rows: Int, cols: Int) {
            val client = registry() ?: error("Runtime unavailable")
            snapshots.mutateAndRefresh(client) { client.resize(window.session.id, rows.toUShort(), cols.toUShort()) }.operation.getOrThrow()
        }
        override suspend fun write(window: KittyRemoteControl.Window, bytes: ByteArray) {
            (registry() ?: error("Runtime unavailable")).write(window.session.id, bytes).getOrThrow()
        }
        override fun keys(window: KittyRemoteControl.Window, keys: List<String>) =
            dev.terminal.runtime.session.KittyRemoteKeys.encode(keys, registry()?.keyboardFlags(window.session.id) ?: 0)
    })

    suspend fun execute(source: String, command: String): ByteArray? = remote.execute(source, command)

    fun nextId(): Int = nextWindowId()

    /** A user-created session: remember its window id and, when remote control was on at launch, grant it. */
    fun created(sessionId: String, windowId: Int, grant: Boolean) {
        identities[sessionId] = windowId
        if (grant && remoteEnabled()) grants.add(sessionId)
    }

    fun title(sessionId: String): String? = titles[sessionId]
    fun renamed(sessionId: String, title: String) { titles[sessionId] = title }
    fun titleCleared(sessionId: String) { titles.remove(sessionId) }
    fun exited(sessionId: String) { grants.remove(sessionId) }
    fun forget(sessionId: String) { grants.remove(sessionId); identities.remove(sessionId); titles.remove(sessionId) }
    /** Disabling remote control revokes every existing grant; re-enabling never restores them. */
    fun remoteDisabled() = grants.clear()
    fun clear() { grants.clear(); identities.clear(); titles.clear() }

    private companion object { const val SIGKILL = 9 }
}
