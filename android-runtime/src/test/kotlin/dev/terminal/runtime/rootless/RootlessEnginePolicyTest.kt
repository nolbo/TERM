package dev.terminal.runtime.rootless

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RootlessEnginePolicyTest {
    @Test fun ue2IsTheDefaultOnlyOn4KiBPagesWithTheEngineInTheBuild() {
        assertEquals(RootlessEngine.UE2, RootlessEnginePolicy.defaultEngine(4096, ue2Included = true))
        assertNull(RootlessEnginePolicy.defaultEngine(16384, ue2Included = true))
        assertNull(RootlessEnginePolicy.defaultEngine(65536, ue2Included = true))
        assertNull(RootlessEnginePolicy.defaultEngine(4096, ue2Included = false))
        assertNull(RootlessEnginePolicy.defaultEngine(16384, ue2Included = false))
    }

    @Test fun anUnreadablePageSizeMeansPRoot() {
        // JVM unit tests have no real android.system.Os: 0 is "unknown", never ue2.
        assertNull(RootlessEnginePolicy.defaultEngine(0, ue2Included = true))
        assertNull(RootlessEnginePolicy.defaultEngine(-1, ue2Included = true))
    }
}
