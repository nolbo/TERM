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

    @Test fun onlyAnEarlyHostSideStopIsRetried() {
        for (reason in listOf(0, 2, 4, 6)) assertTrue(isRetryableEarlyAvfStop(reason, 108))
        // Guest shutdown/reboot, a kill or a lost service are not transient crosvm start failures.
        for (reason in listOf(-1, 1, 3, 5, 7, 16)) assertFalse(isRetryableEarlyAvfStop(reason, 108))
        assertFalse(isRetryableEarlyAvfStop(2, EARLY_AVF_STOP_WINDOW_MS + 1))
        assertFalse(isRetryableEarlyAvfStop(2, -1))
    }
}
