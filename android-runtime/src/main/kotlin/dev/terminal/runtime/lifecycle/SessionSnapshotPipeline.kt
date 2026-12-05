package dev.terminal.runtime.lifecycle

import dev.terminal.protocol.SessionController
import dev.terminal.protocol.SessionDescriptor
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Serializes publication, never guest I/O. Generation tickets reject obsolete RPC results. */
internal class SessionSnapshotPipeline(
    private val publish: (SessionSnapshot) -> Unit,
    private val launchTitle: (String) -> String?,
    private val projection: (SessionController) -> List<SessionDescriptor>? = { null },
) {
    constructor(publish: (SessionSnapshot) -> Unit) : this(publish, { null })

    private val mutex = Mutex()
    private val renamedTitles = mutableMapOf<String, String>()
    /** Sessions whose explicit name was cleared; their configured launch title is not reapplied. */
    private val automaticTitleIds = mutableSetOf<String>()
    private val initialTitles = mutableMapOf<String, String>()
    private var revision = 0L
    private var current: SessionSnapshot? = null
    private var generation = 0L
    private var activeMutations = 0
    private var lifetime = 0L

    suspend fun refresh(client: SessionController): Result<SessionSnapshot> {
        val ticket = mutex.withLock { ++generation to lifetime }
        val result = try { client.list() } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (error: Exception) { Result.failure(error) }
        return mutex.withLock {
            if (ticket.second != lifetime) Result.success(existing())
            else if (ticket.first != generation || activeMutations != 0)
                Result.success(projection(client)?.let(::accept) ?: existing())
            else result.map(::accept)
        }
    }

    /** Publishes service-owned launch state without querying or starting a runtime. */
    suspend fun republish(): SessionSnapshot = mutex.withLock {
        commit(current?.sessions.orEmpty(), force = true)
    }

    suspend fun <T> mutateAndRefresh(
        client: SessionController,
        mutation: suspend () -> Result<T>,
    ): SessionMutationResult<T> {
        val owner = mutex.withLock { generation++; activeMutations++; lifetime }
        val operation = try { mutation() } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (error: Exception) { Result.failure(error) }
        finally {
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                mutex.withLock { generation++; activeMutations-- }
            }
        }
        // The service registry has already committed successful mutations locally.
        // Publishing that projection must not query every other Environment.
        val snapshot = if (operation.isSuccess) {
            mutex.withLock {
                if (owner != lifetime) Result.success(existing())
                else projection(client)?.let { Result.success(accept(it)) }
            } ?: refresh(client)
        } else null
        return SessionMutationResult(operation, snapshot)
    }

    suspend fun rename(sessionId: String, title: String): Result<SessionSnapshot> = mutex.withLock {
        runCatching {
            val snapshot = current ?: throw NoSuchElementException("Session not found")
            val session = snapshot.sessions.firstOrNull { it.id == sessionId }
                ?: throw NoSuchElementException("Session not found")
            if (title.isBlank()) {
                // An empty title clears the explicit name and restores the automatic title.
                automaticTitleIds += sessionId
                if (renamedTitles.remove(sessionId) == null) return@runCatching snapshot
                return@runCatching commit(
                    snapshot.sessions.map { if (it.id == sessionId) it.copy(title = initialTitles[sessionId] ?: it.title) else it },
                    force = true,
                )
            }
            val normalized = normalizedSessionTitle(title)
            if (session.title == normalized && sessionId in snapshot.explicitTitleIds) return@runCatching snapshot
            renamedTitles[sessionId] = normalized
            commit(
                snapshot.sessions.map { if (it.id == sessionId) it.copy(title = normalized) else it },
                force = true,
            )
        }
    }

    /** A launch/profile label is a fallback, never an explicit tab rename. */
    suspend fun setInitialTitle(sessionId: String, title: String): Result<SessionSnapshot> = mutex.withLock {
        runCatching {
            val snapshot = current ?: throw NoSuchElementException("Session not found")
            require(snapshot.sessions.any { it.id == sessionId }) { "Session not found" }
            val normalized = normalizedSessionTitle(title)
            initialTitles[sessionId] = normalized
            commit(snapshot.sessions.map {
                if (it.id == sessionId) it.copy(title = renamedTitles[sessionId] ?: normalized) else it
            })
        }
    }

    suspend fun clear(close: () -> Unit): SessionSnapshot = mutex.withLock {
        generation++
        lifetime++
        close()
        renamedTitles.clear()
        initialTitles.clear()
        automaticTitleIds.clear()
        commit(emptyList(), force = true)
    }

    private fun existing() = current ?: SessionSnapshot(revision, emptyList())

    private fun accept(sessions: List<SessionDescriptor>): SessionSnapshot {
        val sessionIds = sessions.mapTo(mutableSetOf()) { it.id }
        renamedTitles.keys.retainAll(sessionIds)
        initialTitles.keys.retainAll(sessionIds)
        automaticTitleIds.retainAll(sessionIds)
        sessions.forEach {
            initialTitles.putIfAbsent(it.id, it.title)
            // Assign a configured custom title before the session's first publication.
            if (it.id !in automaticTitleIds) launchTitle(it.id)?.let { title -> renamedTitles.putIfAbsent(it.id, title) }
        }
        return commit(sessions.map { session ->
            (renamedTitles[session.id] ?: initialTitles[session.id])?.let { session.copy(title = it) } ?: session
        })
    }

    private fun commit(sessions: List<SessionDescriptor>, force: Boolean = false): SessionSnapshot {
        val previous = current
        val explicitTitleIds = renamedTitles.keys.intersect(sessions.mapTo(mutableSetOf()) { it.id })
        if (!force && previous?.sessions == sessions && previous.initialTitles == initialTitles &&
            previous.explicitTitleIds == explicitTitleIds) return previous
        return SessionSnapshot(++revision, sessions, explicitTitleIds, initialTitles.toMap()).also {
            current = it
            publish(it)
        }
    }
}

internal fun normalizedSessionTitle(value: String): String {
    val title = value.trim()
    dev.terminal.runtime.requireUser(title.isNotEmpty(), dev.terminal.runtime.R.string.l10n_rt_session_title_empty)
    dev.terminal.runtime.requireUser(title.codePointCount(0, title.length) <= MAX_SESSION_TITLE_CODE_POINTS &&
        title.encodeToByteArray().size <= MAX_SESSION_TITLE_UTF8_BYTES, dev.terminal.runtime.R.string.l10n_rt_session_title_too_long)
    dev.terminal.runtime.requireUser(title.none(Char::isISOControl), dev.terminal.runtime.R.string.l10n_rt_session_title_control)
    return title
}

private const val MAX_SESSION_TITLE_CODE_POINTS = 64
private const val MAX_SESSION_TITLE_UTF8_BYTES = 256

internal data class SessionSnapshot(
    val revision: Long,
    val sessions: List<SessionDescriptor>,
    val explicitTitleIds: Set<String> = emptySet(),
    val initialTitles: Map<String, String> = emptyMap(),
)

internal data class SessionMutationResult<T>(
    val operation: Result<T>,
    val snapshot: Result<SessionSnapshot>?,
)
