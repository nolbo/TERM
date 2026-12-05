package dev.terminal.app.ui

import dev.terminal.runtime.rootless.RootlessDnsPolicy
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DnsDraftTest {
    private val custom = RootlessDnsPolicy.parse(RootlessDnsPolicy.CUSTOM, "1.1.1.1\n9.9.9.9")

    @Test fun unchangedDraftIsNotDirty() {
        assertFalse(dnsDraftDirty(RootlessDnsPolicy.DEFAULT, RootlessDnsPolicy.ANDROID, emptyList()))
        assertFalse(dnsDraftDirty(custom, RootlessDnsPolicy.CUSTOM, listOf("1.1.1.1", "9.9.9.9")))
    }

    @Test fun androidModeIgnoresServersLeftInTheDraft() {
        assertFalse(dnsDraftDirty(RootlessDnsPolicy.DEFAULT, RootlessDnsPolicy.ANDROID, listOf("1.1.1.1")))
    }

    @Test fun modeAndServerChangesAreDirty() {
        assertTrue(dnsDraftDirty(custom, RootlessDnsPolicy.ANDROID, listOf("1.1.1.1", "9.9.9.9")))
        assertTrue(dnsDraftDirty(RootlessDnsPolicy.DEFAULT, RootlessDnsPolicy.CUSTOM, emptyList()))
        assertTrue(dnsDraftDirty(custom, RootlessDnsPolicy.CUSTOM, listOf("9.9.9.9", "1.1.1.1")))
        assertTrue(dnsDraftDirty(custom, RootlessDnsPolicy.CUSTOM, listOf("1.1.1.1")))
    }
}
