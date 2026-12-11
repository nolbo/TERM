package dev.terminal.runtime.avf.system

import android.system.virtualmachine.VirtualMachine
import android.system.virtualmachine.VirtualMachineCallback
import dev.terminal.runtime.avf.AvfPlatformEvent

internal fun avfCallback(boot: AvfGuestBoot, isCurrent: () -> Boolean, instanceId: String,
    markMachineStopped: (VirtualMachine, String) -> Unit, emit: (AvfPlatformEvent) -> Boolean): VirtualMachineCallback {
        return object : VirtualMachineCallback {
            override fun onPayloadStarted(vm: VirtualMachine) {
                if (isCurrent()) dev.terminal.runtime.lifecycle.ConnectionDiagnostics.record("vm.payload.started", instanceId)
            }

            override fun onPayloadReady(vm: VirtualMachine) {
                if (isCurrent()) dev.terminal.runtime.lifecycle.ConnectionDiagnostics.record("vm.payload.ready", instanceId)
            }

            override fun onPayloadFinished(vm: VirtualMachine, exitCode: Int) {
                if (!isCurrent()) return
                dev.terminal.runtime.lifecycle.ConnectionDiagnostics.record("vm.payload.finished", instanceId, exitCode.toString())
                markMachineStopped(vm, instanceId)
                if (exitCode == 0) {
                    boot.fail(IllegalStateException("Guest exited during boot"))
                    emit(AvfPlatformEvent.Stopped)
                } else {
                    val failure = IllegalStateException("Guest exited (code $exitCode)")
                    boot.fail(failure)
                    emit(AvfPlatformEvent.Failed(failure.message.orEmpty()))
                }
            }

            override fun onError(vm: VirtualMachine, errorCode: Int, message: String) {
                if (!isCurrent()) return
                dev.terminal.runtime.lifecycle.ConnectionDiagnostics.record("vm.error", instanceId, errorCode.toString())
                markMachineStopped(vm, instanceId)
                val failure = IllegalStateException("AVF error $errorCode: $message")
                boot.fail(failure)
                emit(AvfPlatformEvent.Failed(failure.message.orEmpty()))
            }

            override fun onStopped(vm: VirtualMachine, reason: Int) {
                if (!isCurrent()) return
                dev.terminal.runtime.lifecycle.ConnectionDiagnostics.record("vm.stopped", instanceId, reason.toString(),
                    details = mapOf("reason" to avfStopReasonName(reason)))
                markMachineStopped(vm, instanceId)
                boot.fail(AvfPlatformStopException(reason))
                emit(AvfPlatformEvent.Stopped)
            }
        }
    }

/**
 * `VirtualMachineCallback.STOP_REASON_*` from packages/modules/Virtualization. The platform maps a
 * crosvm exit it does not recognize (for example a host setup error) to UNKNOWN.
 */
internal fun avfStopReasonName(reason: Int): String = when (reason) {
    -1 -> "VIRTUALIZATION_SERVICE_DIED"
    0 -> "INFRASTRUCTURE_ERROR"
    1 -> "KILLED"
    2 -> "UNKNOWN"
    3 -> "SHUTDOWN"
    4 -> "START_FAILED"
    5 -> "REBOOT"
    6 -> "CRASH"
    7 -> "PVM_FIRMWARE_PUBLIC_KEY_MISMATCH"
    8 -> "PVM_FIRMWARE_INSTANCE_IMAGE_CHANGED"
    9 -> "BOOTLOADER_PUBLIC_KEY_MISMATCH"
    10 -> "BOOTLOADER_INSTANCE_IMAGE_CHANGED"
    16 -> "HANGUP"
    else -> "CODE_$reason"
}

/** The platform stopped the VM; [reason] is a `VirtualMachineCallback.STOP_REASON_*` value. */
internal class AvfPlatformStopException(val reason: Int) :
    IllegalStateException("AVF stopped (reason $reason ${avfStopReasonName(reason)})"), dev.terminal.runtime.RuntimeUserMessage {
    override val messageRes: Int get() = dev.terminal.runtime.R.string.l10n_rt_avf_platform_stopped
    override val formatArgs: List<Any> get() = listOf("$reason ${avfStopReasonName(reason)}")
}

/**
 * A networked VM the platform stopped right after `run()`. On the One UI 9.5 beta (Android 17,
 * CP4A.261205.008) virtmgr passes `--net tap-fd=N` to a crosvm that rejects `--net`, so every VM
 * with networking exits during argument parsing. The app cannot repair the platform's crosvm.
 */
internal fun isEarlyAvfNetworkStartFailure(reason: Int, runElapsedMs: Long, network: Boolean): Boolean =
    network && reason in setOf(2, 4) && runElapsedMs in 0..EARLY_NETWORK_FAILURE_WINDOW_MS

internal const val EARLY_NETWORK_FAILURE_WINDOW_MS = 3_000L

internal class AvfNetworkStartException(cause: AvfPlatformStopException) :
    IllegalStateException("AVF VM with networking stopped at start (reason ${cause.reason} ${avfStopReasonName(cause.reason)})", cause),
    dev.terminal.runtime.RuntimeUserMessage {
    override val messageRes: Int get() = dev.terminal.runtime.R.string.l10n_rt_avf_network_start_failed
    override val formatArgs: List<Any> = listOf("${cause.reason} ${avfStopReasonName(cause.reason)}")
}
