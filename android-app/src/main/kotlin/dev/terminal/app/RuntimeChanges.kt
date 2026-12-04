package dev.terminal.app

import android.util.Log
import dev.terminal.runtime.ipc.IRuntimeChangeListener
import java.util.concurrent.Executors

/**
 * One background thread for runtime listener registration and other connection-time Binder calls.
 * Registration can wait for the runtime's session registry, so it never runs on the main thread.
 * Being serial, an unregistration queued after a registration always runs after it, so a screen
 * that stops while its registration is pending never leaves a stale observer in `:vmhost`.
 */
internal object RuntimeCalls {
    private val executor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "runtime-calls").apply { isDaemon = true }
    }

    fun execute(task: () -> Unit) = executor.execute {
        runCatching(task).onFailure { Log.w("RuntimeCalls", "Runtime call failed", it) }
    }
}

/**
 * Keeps at most one [IRuntimeChangeListener] registration per runtime connection and turns its
 * invalidations into main-thread [onChanged] calls. The runtime notifies the registered topics once
 * after registration, so a client reads its snapshot only after it can no longer miss a change.
 * All methods and [onChanged] run on the main thread; Binder work runs through [background].
 */
internal class RuntimeChangeSubscription<S : Any, L : Any>(
    private val topics: Int,
    private val newListener: (deliver: (Int) -> Unit) -> L,
    private val register: (S, Int, L) -> Unit,
    private val unregister: (S, L) -> Unit,
    private val background: (() -> Unit) -> Unit,
    private val main: (() -> Unit) -> Unit,
    private val onChanged: (Int) -> Unit,
) {
    private var generation = 0L
    private var current: Pair<S, L>? = null

    init { require(topics != 0 && topics and IRuntimeChangeListener.RESYNC_REQUIRED == 0) }

    fun connect(service: S) {
        disconnect()
        val epoch = generation
        val listener = newListener { changed ->
            main {
                if (epoch != generation) return@main
                // The runtime dropped this registration after a delivery overflow: register again;
                // the new registration's first notification refreshes every topic.
                if (changed and IRuntimeChangeListener.RESYNC_REQUIRED != 0) connect(service)
                else (changed and topics).takeIf { it != 0 }?.let(onChanged)
            }
        }
        current = service to listener
        background {
            // Without a registration the screen still reads its snapshot once.
            if (runCatching { register(service, topics, listener) }.isFailure)
                main { if (epoch == generation) onChanged(topics) }
        }
    }

    fun disconnect() {
        generation++
        val (service, listener) = current ?: return
        current = null
        background { runCatching { unregister(service, listener) } }
    }
}
