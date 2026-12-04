package dev.terminal.app

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import androidx.activity.ComponentActivity
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import dev.terminal.runtime.ipc.IRuntimeService
import dev.terminal.runtime.lifecycle.VmRuntimeService

/**
 * Binds [VmRuntimeService] while [activity] is started and releases it on stop.
 *
 * Leaving a screen only detaches this client; it never stops a runtime, VM or session. The
 * connection is always released, including after a failed `bindService`, as Android requires.
 * Callbacks run on the main thread.
 */
internal class RuntimeServiceBinding(
    private val activity: ComponentActivity,
    private val onConnected: (IRuntimeService) -> Unit = {},
    private val onDisconnected: () -> Unit = {},
    private val onBindFailed: () -> Unit = {},
    private val flags: Int = Context.BIND_AUTO_CREATE,
) : DefaultLifecycleObserver {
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
        }

        override fun onServiceDisconnected(name: ComponentName) {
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
        if (requested) runCatching { activity.unbindService(connection) }
        requested = false
        runtime = null
    }
}
