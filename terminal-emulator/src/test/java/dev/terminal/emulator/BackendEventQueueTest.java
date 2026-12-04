package dev.terminal.emulator;

import junit.framework.TestCase;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

public class BackendEventQueueTest extends TestCase {

    private static final class RecordingSink implements BackendEventQueue.Sink {
        final List<String> log = new ArrayList<>();
        final ByteArrayOutputStream live = new ByteArrayOutputStream();
        int outputCalls;

        @Override public void output(int kind, byte[] data, int count) {
            outputCalls++;
            if (kind == BackendEventQueue.KIND_LIVE) live.write(data, 0, count);
            String text = new String(data, 0, count, StandardCharsets.US_ASCII);
            if (!log.isEmpty() && log.get(log.size() - 1).startsWith(kind + ":"))
                log.set(log.size() - 1, log.get(log.size() - 1) + text);
            else log.add(kind + ":" + text);
        }

        @Override public void event(Object event) { log.add("event:" + event); }
    }

    private static byte[] ascii(String value) { return value.getBytes(StandardCharsets.US_ASCII); }

    public void testBurstsCoalesceIntoOneScheduledDrainInOrder() {
        AtomicInteger scheduled = new AtomicInteger();
        BackendEventQueue queue = new BackendEventQueue(64, 16, scheduled::incrementAndGet);
        queue.output(ascii("ab"), 0, 2, BackendEventQueue.KIND_LIVE);
        queue.output(ascii("xcdx"), 1, 2, BackendEventQueue.KIND_LIVE);
        queue.output(ascii("r"), 0, 1, BackendEventQueue.KIND_REPLAY);
        queue.event("checkpoint");
        queue.output(ascii("e"), 0, 1, BackendEventQueue.KIND_LIVE);
        queue.output(ascii("m"), 0, 1, BackendEventQueue.KIND_MIRROR);
        assertEquals(1, scheduled.get());

        RecordingSink sink = new RecordingSink();
        assertTrue(queue.drain(sink, Integer.MAX_VALUE));
        assertEquals(List.of("0:abcd", "1:r", "event:checkpoint", "0:e", "2:m"), sink.log);
        // Adjacent same-kind writes were applied in one call.
        assertEquals(4, sink.outputCalls);
        assertFalse(queue.drain(sink, Integer.MAX_VALUE));

        queue.output(ascii("z"), 0, 1, BackendEventQueue.KIND_LIVE);
        assertEquals(2, scheduled.get());
    }

    public void testBudgetYieldsAndReschedulesRemainder() {
        AtomicInteger scheduled = new AtomicInteger();
        BackendEventQueue queue = new BackendEventQueue(64, 8, scheduled::incrementAndGet);
        queue.output(ascii("0123456789abcdefghij"), 0, 20, BackendEventQueue.KIND_LIVE);
        queue.event("exit");
        RecordingSink sink = new RecordingSink();
        assertTrue(queue.drain(sink, 8));
        assertEquals("01234567", sink.live.toString());
        assertEquals(2, scheduled.get());
        assertTrue(queue.drain(sink, Integer.MAX_VALUE));
        assertEquals(List.of("0:0123456789abcdefghij", "event:exit"), sink.log);
        assertEquals(2, scheduled.get());
    }

    public void testFullQueueBlocksProducerUntilDrainedWithoutLosingBytes() throws Exception {
        Semaphore drains = new Semaphore(0);
        BackendEventQueue queue = new BackendEventQueue(16, 4, drains::release);
        byte[] data = new byte[10_000];
        for (int i = 0; i < data.length; i++) data[i] = (byte) ('a' + i % 26);
        Thread producer = new Thread(() -> {
            for (int offset = 0; offset < data.length; offset += 1000)
                queue.output(data, offset, 1000, BackendEventQueue.KIND_LIVE);
            queue.event("done");
        });
        producer.start();
        RecordingSink sink = new RecordingSink();
        while (sink.log.isEmpty() || !sink.log.get(sink.log.size() - 1).equals("event:done")) {
            assertTrue("drain scheduled", drains.tryAcquire(10, TimeUnit.SECONDS));
            queue.drain(sink, 64);
        }
        producer.join(10_000);
        assertFalse(producer.isAlive());
        assertEquals(new String(data, StandardCharsets.US_ASCII), sink.live.toString());
    }

    public void testCloseReleasesBlockedProducer() throws Exception {
        BackendEventQueue queue = new BackendEventQueue(4, 4, () -> {});
        boolean[] result = {true};
        Thread producer = new Thread(() -> result[0] = queue.output(new byte[64], 0, 64, BackendEventQueue.KIND_LIVE));
        producer.start();
        Thread.sleep(50);
        queue.close();
        producer.join(10_000);
        assertFalse(producer.isAlive());
        assertFalse(result[0]);
    }
}
