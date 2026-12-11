package dev.terminal.runtime.image

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import dev.terminal.runtime.R
import dev.terminal.runtime.RuntimeLocalizedTextException
import dev.terminal.runtime.RuntimeUserStateException
import dev.terminal.runtime.RuntimeUserText
import dev.terminal.runtime.checkUser
import dev.terminal.runtime.ipc.IAvfImageInitializationCallback
import dev.terminal.runtime.ipc.IRuntimeService
import dev.terminal.runtime.lifecycle.VmRuntimeService
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout

/** The installer observes service-owned VM work; its cancellation targets this attempt only. */
internal suspend fun initializeAvfImage(context: Context, storageId: String,
    updateId: String? = null, generation: Long = 0, operation: String = "install",
    onProgress: (AvfImageInstallPhase) -> Unit) {
    RuntimeUserText.install(context)
    val requestId = updateId ?: UUID.randomUUID().toString()
    val connected = CompletableDeferred<IRuntimeService>()
    val finished = CompletableDeferred<String>()
    val remoteDetail = java.util.concurrent.atomic.AtomicReference<String?>()
    var remote: IRuntimeService? = null
    val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            connected.complete(IRuntimeService.Stub.asInterface(binder))
        }
        override fun onServiceDisconnected(name: ComponentName) {
            val error = IOException("AVF initialization service disconnected",
                RuntimeUserStateException(R.string.l10n_rt_package_init_disconnected))
            connected.completeExceptionally(error)
            finished.completeExceptionally(error)
        }
        override fun onNullBinding(name: ComponentName) = onServiceDisconnected(name)
        override fun onBindingDied(name: ComponentName) = onServiceDisconnected(name)
    }
    checkUser(context.bindService(Intent(context, VmRuntimeService::class.java), connection, Context.BIND_AUTO_CREATE),
        R.string.l10n_rt_package_init_unavailable)
    try {
        withTimeout(if (updateId == null) 450_000 else 2_100_000) {
            remote = connected.await()
            val callback = object : IAvfImageInitializationCallback.Stub() {
                override fun onProgress(phase: String) {
                    val parsed = runCatching { AvfImageInstallPhase.valueOf(phase) }.getOrNull()
                    if (parsed != null)
                        runCatching { onProgress(parsed) }.onFailure { finished.completeExceptionally(it) }
                }
                override fun onFailureDetail(detail: String) { remoteDetail.set(detail) }
                override fun onComplete(error: String) { finished.complete(error) }
            }
            if (updateId == null) remote!!.initializeAvfImage(storageId, requestId, callback)
            else remote!!.updateAvfImage(storageId, requestId, generation, operation, callback)
            val error = finished.await()
            if (error.isNotEmpty()) throw RuntimeLocalizedTextException(error).apply {
                remoteDetail.get()?.let { addSuppressed(RemoteRuntimeFailure(it)) }
            }
        }
    } catch (timeout: kotlinx.coroutines.TimeoutCancellationException) {
        // A timeout is a failure of this attempt, not a cancellation; report it as one.
        throw IllegalStateException("AVF image initialization timed out", timeout)
    } finally {
        runCatching { remote?.cancelAvfImageInitialization(requestId) }
        context.unbindService(connection)
    }
}

/** The runtime service's stack trace, carried as text because exceptions do not cross Binder. */
internal class RemoteRuntimeFailure(detail: String) : Exception("Runtime service failure:\n$detail") {
    override fun fillInStackTrace(): Throwable = this
}
