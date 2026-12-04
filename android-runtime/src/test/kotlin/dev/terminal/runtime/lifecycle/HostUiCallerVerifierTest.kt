package dev.terminal.runtime.lifecycle

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class HostUiCallerVerifierTest {
    private class Processes {
        val ui = mutableSetOf<Int>()
        val starts = mutableMapOf<Int, Long>()
        var lookups = 0
        fun verifier(uid: Int = 10_100) = HostUiCallerVerifier(uid, { pid, _ -> lookups++; pid in ui }, { starts[it] })
    }

    @Test fun otherUidsAndUnlistedProcessesAreRejected() {
        val processes = Processes().apply { ui += 100; starts[100] = 5 }
        val verifier = processes.verifier()
        assertThrows(SecurityException::class.java) { verifier.enforce(10_200, 100) }
        // Same UID, but not the package's UI process: guest code runs under the app UID.
        assertThrows(SecurityException::class.java) { verifier.enforce(10_100, 200) }
        assertThrows(SecurityException::class.java) { verifier.enforce(10_100, 0) }
        verifier.enforce(10_100, 100)
    }

    @Test fun aReadableStartTimeAvoidsRepeatedLookupsAndDetectsPidReuse() {
        val processes = Processes().apply { ui += 100; starts[100] = 5 }
        val verifier = processes.verifier()
        verifier.enforce(10_100, 100); verifier.enforce(10_100, 100); verifier.enforce(10_100, 100)
        assertEquals(1, processes.lookups)
        // The UI died and an unrelated same-UID process received its PID.
        processes.ui -= 100; processes.starts[100] = 9
        assertThrows(SecurityException::class.java) { verifier.enforce(10_100, 100) }
        assertEquals(2, processes.lookups)
    }

    @Test fun anUnreadableStartTimeIsVerifiedEveryTimeWithoutALivePin() {
        val processes = Processes().apply { ui += 100 }
        val verifier = processes.verifier()
        verifier.enforce(10_100, 100); verifier.enforce(10_100, 100)
        assertEquals(2, processes.lookups)
    }

    @Test fun aLiveRegistrationPinsTheProcessUntilItsBinderDies() {
        val processes = Processes().apply { ui += 100 }
        val verifier = processes.verifier()
        verifier.enforce(10_100, 100)
        var alive = true
        var died: (() -> Unit)? = null
        verifier.pin(100, { alive }) { died = it }
        verifier.enforce(10_100, 100); verifier.enforce(10_100, 100)
        assertEquals(1, processes.lookups)
        alive = false; died?.invoke()
        processes.ui -= 100
        assertThrows(SecurityException::class.java) { verifier.enforce(10_100, 100) }
        assertEquals(2, processes.lookups)
    }

    @Test fun aDeadPinIsNotTrustedEvenBeforeItsDeathCallbackRuns() {
        val processes = Processes().apply { ui += 100 }
        val verifier = processes.verifier()
        verifier.enforce(10_100, 100)
        var alive = true
        verifier.pin(100, { alive }) { }
        alive = false
        processes.ui -= 100
        assertThrows(SecurityException::class.java) { verifier.enforce(10_100, 100) }
    }
}
