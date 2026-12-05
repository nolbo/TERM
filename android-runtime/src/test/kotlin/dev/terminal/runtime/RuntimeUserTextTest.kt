package dev.terminal.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class RuntimeUserTextTest {
    @Test fun userFailuresKeepTheirStandardExceptionTypes() {
        val argument = runCatching { requireUser(false, R.string.l10n_rt_shared_name_invalid) }.exceptionOrNull()
        assertTrue(argument is IllegalArgumentException)
        assertEquals(R.string.l10n_rt_shared_name_invalid, (argument as RuntimeUserMessage).messageRes)
        val state = runCatching { checkUser(false, R.string.l10n_rt_workspace_limit) }.exceptionOrNull()
        assertTrue(state is IllegalStateException)
        assertEquals(R.string.l10n_rt_workspace_limit, (state as RuntimeUserMessage).messageRes)
        requireUser(true, R.string.l10n_rt_shared_name_invalid)
        checkUser(true, R.string.l10n_rt_workspace_limit)
    }

    @Test fun formatArgumentsAreKeptForResolution() {
        val failure = RuntimeUserStateException(R.string.l10n_rt_free_space_required, "512 MB")
        assertEquals(listOf<Any>("512 MB"), failure.formatArgs)
    }

    @Test fun wrappedUserFailuresAreFoundWithinTheCauseLimit() {
        val user = RuntimeUserStateException(R.string.l10n_rt_session_changed)
        val wrapped = IllegalStateException("phase failed", IOException("io", user))
        assertSame(user, wrapped.runtimeUserMessage())
        val shallow = RuntimeUserArgumentException(R.string.l10n_rt_name_invalid)
        assertSame(shallow, shallow.runtimeUserMessage())
    }

    @Test fun internalFailuresAndDeepChainsAreNotPresented() {
        assertNull(IllegalArgumentException("Failed requirement.").runtimeUserMessage())
        var deep: Throwable = RuntimeUserStateException(R.string.l10n_rt_session_changed)
        repeat(8) { deep = RuntimeException("layer $it", deep) }
        assertNull(deep.runtimeUserMessage())
    }

    @Test fun cyclicCausesTerminate() {
        val first = RuntimeException("first")
        val second = RuntimeException("second", first)
        first.initCause(second)
        assertNull(first.runtimeUserMessage())
    }

    @Test fun messageWithoutInstalledResourcesIsAPlaceholderNotAClassName() {
        val message = RuntimeUserStateException(R.string.l10n_rt_workspace_limit).message
        assertTrue(message.startsWith("runtime-message:"))
    }
}
