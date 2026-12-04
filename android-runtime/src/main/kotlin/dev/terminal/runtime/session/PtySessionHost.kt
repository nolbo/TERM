package dev.terminal.runtime.session

import android.util.Log
import dev.terminal.emulator.KittyGraphicsTransport
import dev.terminal.emulator.PtyProcess
import dev.terminal.emulator.TerminalReplayBuffer
import dev.terminal.protocol.SessionConnectionState
import dev.terminal.protocol.SessionDescriptor
import dev.terminal.protocol.SessionEvent
import dev.terminal.protocol.SessionStatus
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The PTY session table shared by the Native and Rootless controllers: output pump and replay
 * transcript, Kitty graphics transport, attach replay, ordered resize, input and exit watching.
 * Each runtime supplies only how a process is launched and how it is torn down.
 *
 * Exit events: a session whose process exits on its own reports Exited with its status. A session
 * removed by [remove] (explicit termination) reports nothing further, like the AVF guest, whose
 * explicit termination removes the session's metadata immediately.
 */
internal class PtySessionHost(private val tag: String) {
    class Entry internal constructor(@Volatile var descriptor: SessionDescriptor, val process: PtyProcess,
        private val onReaped: () -> Unit) {
        /** Resolved off the create path, before the exit watcher reaps (so the PID cannot be reused). */
        @Volatile var memoryIdentity: ProcessMemoryIdentity? = null
            internal set
        /** Released once the root process has been reaped. */
        val exited = CountDownLatch(1)
        internal val outputMutex = Mutex()
        internal val inputMutex = Mutex()
        /** Graphics-protocol replies: written by their own writer, never awaited by the PTY reader. */
        internal val replies = Channel<ByteArray>(REPLY_CAPACITY)
        private val released = AtomicBoolean(false)
        private val transcript = TerminalReplayBuffer(MAX_TRANSCRIPT_BYTES)
        internal fun append(bytes: ByteArray) = transcript.append(bytes, bytes.size)
        internal fun snapshot(): ByteArray = transcript.snapshot()
        /** Runs the runtime's per-session release exactly once (reap or controller close). */
        fun release() { if (released.compareAndSet(false, true)) runCatching(onReaped).onFailure { Log.w("PtySessionHost", "Session release failed", it) } }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val entries = ConcurrentHashMap<String, Entry>()
    private val output = MutableSharedFlow<SessionEvent>(extraBufferCapacity = 128)
    private val connection = MutableStateFlow(SessionConnectionState.CONNECTED)
    val events: SharedFlow<SessionEvent> = output.asSharedFlow()
    val connectionState: StateFlow<SessionConnectionState> = connection.asStateFlow()

    fun memoryRoots(): Map<String, ProcessMemoryIdentity?> = entries.mapValues { (_, entry) ->
        entry.memoryIdentity.takeIf { entry.descriptor.state == SessionStatus.RUNNING }
    }

    /** Publishes a started PTY and begins pumping it. [onReaped] runs once its process is reaped. */
    fun start(descriptor: SessionDescriptor, process: PtyProcess, transport: KittyGraphicsTransport,
        onReaped: () -> Unit): Entry {
        val id = descriptor.id
        val entry = Entry(descriptor, process, onReaped)
        entries[id] = entry
        val writer = scope.launch {
            for (reply in entry.replies) runCatching {
                entry.inputMutex.withLock { process.outputStream.write(reply); process.outputStream.flush() }
            }.onFailure { if (entries[id] === entry) Log.w(tag, "Terminal reply failed for $id", it) }
        }
        val reader = scope.launch {
            pumpPtyOutput(process.inputStream,
                onOutput = { bytes -> if (entries[id] === entry) entry.outputMutex.withLock { publish(id, entry, transport.accept(bytes)) } },
                onReadFailure = { error -> if (entries.containsKey(id)) Log.w(tag, "PTY output failed for $id", error) })
            if (entries[id] === entry) entry.outputMutex.withLock { publish(id, entry, transport.finish()) }
        }
        scope.launch {
            // Never on the caller's create path; a hidden pre-exec /proc entry may need retries.
            entry.memoryIdentity = awaitProcessMemoryIdentity(process.processId)
            val code = process.waitFor()
            entry.exited.countDown()
            reader.join()
            // Never wait for the reply writer: a write to an exited PTY may not fail promptly.
            entry.replies.close()
            writer.cancel()
            entry.release()
            if (entries[id] !== entry) return@launch
            entry.descriptor = entry.descriptor.copy(state = SessionStatus.EXITED, exitCode = code)
            output.emit(SessionEvent.Exited(id, code))
        }
        return entry
    }

    private suspend fun publish(id: String, entry: Entry, resolved: KittyGraphicsTransport.Output) {
        resolved.replies.forEach { reply ->
            // A shell that never reads its input must not stall this reader (and its output).
            if (entry.replies.trySend(reply).isFailure) Log.w(tag, "Dropped a terminal reply for $id; reply queue is full")
        }
        resolved.bytes.forEach { frame ->
            entry.append(frame)
            output.emit(SessionEvent.Output(id, frame))
        }
    }

    fun entry(sessionId: String): Entry = entries[sessionId] ?: error("Session not found")
    fun entries(): Collection<Entry> = entries.values

    /** Explicit termination: the session disappears now; its watcher still releases and reaps it. */
    fun remove(sessionId: String, entry: Entry): Boolean = entries.remove(sessionId, entry)

    fun list(): List<SessionDescriptor> = entries.values.map { it.descriptor }

    suspend fun attach(sessionId: String): SessionDescriptor {
        val entry = entry(sessionId)
        return entry.outputMutex.withLock {
            val snapshot = entry.snapshot()
            output.emit(SessionEvent.Output(sessionId, byteArrayOf(), replay = true))
            // Keep Binder payloads small and serialize replay before subsequent live bytes.
            for (offset in snapshot.indices step REPLAY_FRAME_BYTES) {
                output.emit(SessionEvent.Output(sessionId,
                    snapshot.copyOfRange(offset, minOf(offset + REPLAY_FRAME_BYTES, snapshot.size)), replay = true))
            }
            output.emit(SessionEvent.Output(sessionId, byteArrayOf(), replay = true))
            entry.descriptor
        }
    }

    fun detach(sessionId: String): Result<Unit> =
        if (entries.containsKey(sessionId)) Result.success(Unit) else Result.failure(NoSuchElementException("Session not found"))

    fun resize(sessionId: String, rows: UShort, cols: UShort): SessionDescriptor {
        val entry = entry(sessionId)
        entry.process.resize(rows.toInt(), cols.toInt(), 0, 0)
        return entry.descriptor.copy(rows = rows, cols = cols).also { entry.descriptor = it }
    }

    suspend fun resizeOrdered(sessionId: String, rows: UShort, cols: UShort, barrier: Any): SessionDescriptor {
        val entry = entry(sessionId)
        return entry.outputMutex.withLock {
            entry.process.resize(rows.toInt(), cols.toInt(), 0, 0)
            val resized = entry.descriptor.copy(rows = rows, cols = cols)
            entry.descriptor = resized
            output.emit(SessionEvent.Resized(sessionId, rows, cols, barrier))
            resized
        }
    }

    suspend fun write(sessionId: String, bytes: ByteArray): Int {
        val entry = entry(sessionId)
        return entry.inputMutex.withLock {
            entry.process.outputStream.write(bytes)
            entry.process.outputStream.flush()
            bytes.size
        }
    }

    /** Takes every remaining session out of the table; the caller tears them down, then [shutdown]. */
    fun detachAll(): List<Entry> {
        val all = entries.values.toList()
        entries.clear()
        connection.value = SessionConnectionState.DISCONNECTED
        return all
    }

    fun shutdown() = scope.cancel()

    internal companion object {
        const val MAX_TRANSCRIPT_BYTES = 8 * 1024 * 1024
        const val REPLAY_FRAME_BYTES = 32 * 1024
        const val REPLY_CAPACITY = 64
    }
}
