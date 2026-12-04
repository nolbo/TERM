package dev.terminal.runtime.lifecycle

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RuntimeStateChangesTest {
    private class Harness(interval: Long = 250) {
        var clock = 1_000L
        val scheduled = mutableListOf<Pair<Long, () -> Unit>>()
        val published = mutableListOf<Int>()
        val changes = RuntimeStateChanges({ delay, flush -> scheduled += delay to flush }, { clock }, interval) { published += it }
        fun runNext(): Long { val (delay, flush) = scheduled.removeAt(0); clock += delay; flush(); return delay }
    }

    @Test fun firstChangePublishesWithoutDelayAndFloodsShareOneTrailingPublication() {
        val h = Harness()
        h.changes.signal(1)
        assertEquals(1, h.scheduled.size)
        assertEquals(0L, h.runNext())
        assertEquals(listOf(1), h.published)
        // A progress flood inside the interval schedules exactly one trailing flush.
        repeat(100) { h.clock += 1; h.changes.signal(if (it % 2 == 0) 2 else 4) }
        assertEquals(1, h.scheduled.size)
        val delay = h.runNext()
        assertTrue("trailing flush waits for the rest of the interval: $delay", delay in 1..250)
        assertEquals(249L, delay)
        assertEquals(listOf(1, 2 or 4), h.published)
    }

    @Test fun pendingTopicsAreMergedAndQuietPeriodsPublishImmediately() {
        val h = Harness()
        h.changes.signal(1)
        h.changes.signal(2)
        h.changes.signal(1)
        assertEquals(1, h.scheduled.size)
        h.runNext()
        assertEquals(listOf(3), h.published)
        h.clock += 10_000
        h.changes.signal(4)
        assertEquals(0L, h.runNext())
        assertEquals(listOf(3, 4), h.published)
    }

    @Test fun neverPublishesMoreOftenThanTheInterval() {
        val h = Harness(interval = 250)
        val times = mutableListOf<Long>()
        val changes = RuntimeStateChanges({ delay, flush -> h.scheduled += delay to flush }, { h.clock }, 250) { times += h.clock }
        repeat(50) {
            changes.signal(2)
            while (h.scheduled.isNotEmpty()) h.runNext()
            h.clock += 30
            changes.signal(2)
            h.clock += 30
        }
        while (h.scheduled.isNotEmpty()) h.runNext()
        times.zipWithNext().forEach { (a, b) -> assertTrue("published ${b - a} ms apart", b - a >= 250) }
    }

    @Test fun emptySignalsAreIgnored() {
        val h = Harness()
        h.changes.signal(0)
        assertTrue(h.scheduled.isEmpty())
        assertTrue(h.published.isEmpty())
    }
}
