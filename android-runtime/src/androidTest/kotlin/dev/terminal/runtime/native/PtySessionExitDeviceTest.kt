package dev.terminal.runtime.native

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.terminal.protocol.SessionEvent
import dev.terminal.protocol.SessionStatus
import dev.terminal.runtime.session.SessionCommand
import java.io.File
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** The shared PTY host's exit contract, on a real Android PTY. */
@RunWith(AndroidJUnit4::class)
class PtySessionExitDeviceTest {
    private val root get() = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "pty-exit-test").apply { mkdirs() }

    @Test fun aProcessThatExitsReportsItsStatusOnce() = runBlocking {
        val controller = NativeSessionController(root)
        try {
            val exited = async(start = CoroutineStart.UNDISPATCHED) { controller.events.filterIsInstance<SessionEvent.Exited>().first() }
            val session = controller.create("/system/bin/sh", "", mapOf(SessionCommand.KEY to
                SessionCommand.encode(listOf("/system/bin/sh", "-c", "exit 3"))), 24u, 80u).getOrThrow()
            val event = withTimeout(10_000) { exited.await() }
            assertEquals(session.id, event.sessionId)
            assertEquals(3, event.exitCode)
            assertEquals(SessionStatus.EXITED, controller.list().getOrThrow().single { it.id == session.id }.state)
        } finally { controller.close() }
    }

    @Test fun explicitTerminationRemovesTheSessionWithoutALaterExitEvent() = runBlocking {
        val controller = NativeSessionController(root)
        try {
            val session = controller.create("/system/bin/sh", "", emptyMap(), 24u, 80u).getOrThrow()
            // Memory identity is resolved off the create path, before the exit watcher reaps.
            withTimeout(5_000) { while (controller.memoryRoots()[session.id] == null) delay(10) }
            val exited = async(start = CoroutineStart.UNDISPATCHED) {
                withTimeoutOrNull(2_000) { controller.events.filterIsInstance<SessionEvent.Exited>().first { it.sessionId == session.id } }
            }
            controller.terminate(session.id, 9).getOrThrow()
            assertTrue(controller.list().getOrThrow().none { it.id == session.id })
            assertNull(exited.await())
        } finally { controller.close() }
    }
}
