package dev.terminal.runtime.avf.system

import android.system.virtualmachine.VirtualMachine
import dev.terminal.runtime.avf.AvfPlatformEvent
import org.junit.Assert.*
import org.junit.Test

class AvfCallbackTest {
    @Test fun anErrorNeverSuppressesTheSubsequentAuthoritativeStop() {
        var current = true
        val events = mutableListOf<AvfPlatformEvent>()
        val callback = avfCallback(AvfGuestBoot(), { current }, "test", { _, _ -> }, events::add)
        val vm = VirtualMachine()
        callback.onError(vm, 1, "test")
        callback.onStopped(vm, 1)
        assertTrue(events[0] is AvfPlatformEvent.Failed)
        assertEquals(AvfPlatformEvent.Stopped, events[1])
        current = false
        callback.onStopped(vm, 1)
        assertEquals(2, events.size)
    }

    @Test fun aPlatformStopNamesItsReasonAndFailsTheBootWithIt() {
        val boot = AvfGuestBoot()
        val callback = avfCallback(boot, { true }, "test", { _, _ -> }, { true })
        callback.onStopped(VirtualMachine(), 2)
        val failure = runCatching { kotlinx.coroutines.runBlocking {
            boot.awaitSessiond(1_000, 10) { error("unreachable") as java.io.Closeable }
        } }.exceptionOrNull()
        assertTrue(failure is AvfPlatformStopException)
        assertEquals(2, (failure as AvfPlatformStopException).reason)
        assertEquals("AVF stopped (reason 2 UNKNOWN)", failure.message)
        assertEquals("CODE_42", avfStopReasonName(42))
    }

    @Test fun onlyAnEarlyStopOfANetworkedBootIsReportedAsANetworkFailure() {
        assertTrue(isEarlyAvfNetworkStartFailure(2, 151, network = true))
        assertTrue(isEarlyAvfNetworkStartFailure(4, 40, network = true))
        assertFalse(isEarlyAvfNetworkStartFailure(2, 151, network = false))
        // Guest shutdown, a kill or a crash later in boot keep their own failure.
        for (reason in listOf(1, 3, 5, 6)) assertFalse(isEarlyAvfNetworkStartFailure(reason, 151, network = true))
        assertFalse(isEarlyAvfNetworkStartFailure(2, EARLY_NETWORK_FAILURE_WINDOW_MS + 1, network = true))
        val wrapped = AvfNetworkStartException(AvfPlatformStopException(2))
        assertEquals(listOf("2 UNKNOWN"), wrapped.formatArgs)
        assertTrue(wrapped.cause is AvfPlatformStopException)
    }
}
