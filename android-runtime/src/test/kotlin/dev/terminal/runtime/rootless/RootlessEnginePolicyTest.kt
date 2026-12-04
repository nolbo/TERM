package dev.terminal.runtime.rootless

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RootlessEnginePolicyTest {
    @Test fun ue2IsTheDefaultOnlyOn4KiBPages() {
        assertEquals(RootlessEngine.UE2, RootlessEnginePolicy.defaultEngine(4096))
        assertNull(RootlessEnginePolicy.defaultEngine(16384))
        assertNull(RootlessEnginePolicy.defaultEngine(65536))
    }

    @Test fun anUnreadablePageSizeMeansPRoot() {
        // JVM unit tests have no real android.system.Os: 0 is "unknown", never ue2.
        assertNull(RootlessEnginePolicy.defaultEngine(0))
        assertNull(RootlessEnginePolicy.defaultEngine(-1))
    }
}
