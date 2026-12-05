package dev.terminal.app

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import dev.terminal.runtime.ipc.IRuntimeChangeListener
import dev.terminal.runtime.ipc.IRuntimeService
import dev.terminal.runtime.lifecycle.VmRuntimeService

/**
 * Binds [VmRuntimeService] while [activity] is started and releases it on stop.
 *
 * Leaving a screen only detaches this client; it never stops a runtime, VM or session. The
 * connection is always released, including after a failed `bindService`, as Android requires.
 * Callbacks run on the main thread.
 *
 * With [changeTopics], the binding also keeps an [IRuntimeChangeListener] registered while
 * connected (registration and unregistration run off the main thread) and calls
 * [onRuntimeChanged] with the changed topics: once after each registration, then whenever the
 * runtime reports a change. Screens read their snapshot there instead of polling.
 */
internal class RuntimeServiceBinding(
    private val activity: ComponentActivity,
    private val onConnected: (IRuntimeService) -> Unit = {},
    private val onDisconnected: () -> Unit = {},
    private val onBindFailed: () -> Unit = {},
    private val flags: Int = Context.BIND_AUTO_CREATE,
    changeTopics: Int = 0,
    onRuntimeChanged: (Int) -> Unit = {},
) : DefaultLifecycleObserver {
    private val main = Handler(Looper.getMainLooper())
    private val changes = if (changeTopics == 0) null else RuntimeChangeSubscription<IRuntimeService, IRuntimeChangeListener>(
        changeTopics,
        newListener = { deliver -> object : IRuntimeChangeListener.Stub() {
            override fun onStateChanged(topics: Int) = deliver(topics)
        } },
        register = { service, topics, listener -> service.registerChangeListener(topics, listener) },
        unregister = { service, listener -> service.unregisterChangeListener(listener) },
        background = RuntimeCalls::execute, main = { main.post(it) }, onChanged = onRuntimeChanged)
    var runtime: IRuntimeService? = null
        private set
    private var requested = false
    private var started = false

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            if (!started) {
                release()
                return
            }
            val service = IRuntimeService.Stub.asInterface(binder)
            runtime = service
            onConnected(service)
            changes?.connect(service)
        }

        override fun onServiceDisconnected(name: ComponentName) {
            changes?.disconnect()
            runtime = null
            onDisconnected()
        }
    }

    init {
        activity.lifecycle.addObserver(this)
    }

    override fun onStart(owner: LifecycleOwner) {
        if (activity.isFinishing) return
        started = true
        bind()
    }

    /**
     * Binds again after a failed bind (a page's Retry). True while a binding is requested, so
     * the caller waits for onConnected; false when the Activity is stopped or binding failed
     * again (onBindFailed has run).
     */
    fun retry(): Boolean {
        if (!started) return false
        if (!requested) bind()
        return requested
    }

    private fun bind() {
        requested = true
        val bound = runCatching {
            activity.bindService(Intent(activity, VmRuntimeService::class.java), connection, flags)
        }.getOrDefault(false)
        if (!bound) {
            release()
            onBindFailed()
        }
    }

    override fun onStop(owner: LifecycleOwner) {
        started = false
        release()
    }

    private fun release() {
        changes?.disconnect()
        if (requested) runCatching { activity.unbindService(connection) }
        requested = false
        runtime = null
    }
}
