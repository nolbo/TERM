package dev.terminal.app

import dev.terminal.runtime.ipc.IRuntimeChangeListener
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RuntimeChangeSubscriptionTest {
    private class Listener(val deliver: (Int) -> Unit)

    private class Harness(val topics: Int = IRuntimeChangeListener.TOPIC_ENVIRONMENTS or IRuntimeChangeListener.TOPIC_BACKUP_JOBS) {
        val background = mutableListOf<() -> Unit>()
        val main = mutableListOf<() -> Unit>()
        val calls = mutableListOf<String>()
        val listeners = mutableListOf<Listener>()
        val changes = mutableListOf<Int>()
        var failRegistration = false
        val subscription = RuntimeChangeSubscription<String, Listener>(topics,
            newListener = { deliver -> Listener(deliver).also { listeners += it } },
            register = { service, topics, listener ->
                calls += "register:$service:$topics:${listeners.indexOf(listener)}"
                if (failRegistration) error("timeout")
            },
            unregister = { service, listener -> calls += "unregister:$service:${listeners.indexOf(listener)}" },
            background = { background += it }, main = { main += it }, onChanged = { changes += it })
        fun drainBackground() { while (background.isNotEmpty()) background.removeAt(0)() }
        fun drainMain() { while (main.isNotEmpty()) main.removeAt(0)() }
    }

    @Test fun registrationRunsInTheBackgroundAndNotificationsReachTheMainThreadFiltered() {
        val h = Harness()
        h.subscription.connect("runtime")
        assertTrue("connect must not call Binder on the caller's thread", h.calls.isEmpty())
        h.drainBackground()
        assertEquals(listOf("register:runtime:${h.topics}:0"), h.calls)
        h.listeners[0].deliver(h.topics)
        h.listeners[0].deliver(IRuntimeChangeListener.TOPIC_ENVIRONMENT_SOFTWARE)
        assertTrue(h.changes.isEmpty())
        h.drainMain()
        assertEquals("unsubscribed topics are dropped", listOf(h.topics), h.changes)
    }

    @Test fun stoppingBeforeRegistrationQueuesUnregistrationAfterItAndIgnoresLateCallbacks() {
        val h = Harness()
        h.subscription.connect("runtime")
        h.subscription.disconnect()
        h.drainBackground()
        assertEquals(listOf("register:runtime:${h.topics}:0", "unregister:runtime:0"), h.calls)
        h.listeners[0].deliver(h.topics)
        h.drainMain()
        assertTrue(h.changes.isEmpty())
    }

    @Test fun overflowReRegistersAndAFailedRegistrationStillRefreshesOnce() {
        val h = Harness()
        h.subscription.connect("runtime")
        h.drainBackground()
        h.listeners[0].deliver(h.topics or IRuntimeChangeListener.RESYNC_REQUIRED)
        h.drainMain()
        h.drainBackground()
        assertEquals(listOf("register:runtime:${h.topics}:0", "unregister:runtime:0", "register:runtime:${h.topics}:1"), h.calls)
        assertTrue("the new registration's first notification refreshes", h.changes.isEmpty())
        h.listeners[0].deliver(h.topics)
        h.listeners[1].deliver(IRuntimeChangeListener.TOPIC_BACKUP_JOBS)
        h.drainMain()
        assertEquals(listOf(IRuntimeChangeListener.TOPIC_BACKUP_JOBS), h.changes)

        val failing = Harness().apply { failRegistration = true }
        failing.subscription.connect("runtime")
        failing.drainBackground()
        failing.drainMain()
        assertEquals(listOf(failing.topics), failing.changes)
    }
}
