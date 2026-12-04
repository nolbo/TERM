package dev.terminal.emulator;

import java.util.ArrayDeque;

/**
 * Ordered hand-off from backend worker threads to the session's main thread.
 *
 * <p>Output bytes travel through one bounded {@link ByteQueue}; a writer blocks while it is full,
 * which is the back-pressure applied to the backend transport. Output runs of the same kind and
 * the backend's non-output events (checkpoint, resize, exit) are recorded in one ordered list, so
 * a drain applies them exactly in arrival order. Only one drain is scheduled at a time: bursts of
 * small backend writes are coalesced into one main-thread pass and one screen update.</p>
 */
final class BackendEventQueue {

    static final int KIND_LIVE = 0, KIND_REPLAY = 1, KIND_MIRROR = 2;

    interface Sink {
        /** Feed {@code count} bytes at the start of {@code data}. The array is reused afterwards. */
        void output(int kind, byte[] data, int count);

        /** Apply a non-output backend event. */
        void event(Object event);
    }

    private static final class Run {
        final int kind;
        int length;

        Run(int kind, int length) { this.kind = kind; this.length = length; }
    }

    private final ByteQueue mBytes;
    private final int mCapacity;
    private final byte[] mReceiveBuffer;
    private final Runnable mScheduleDrain;
    /** Serializes writers so that queued bytes and their recorded runs share one order. */
    private final Object mProducerLock = new Object();
    /** Guarded by itself. Holds {@link Run}s and opaque events. */
    private final ArrayDeque<Object> mEvents = new ArrayDeque<>();
    private boolean mDrainScheduled;

    BackendEventQueue(int capacity, int receiveBufferSize, Runnable scheduleDrain) {
        mBytes = new ByteQueue(capacity);
        mCapacity = capacity;
        mReceiveBuffer = new byte[receiveBufferSize];
        mScheduleDrain = scheduleDrain;
    }

    /**
     * Queue output from a worker thread. Blocks while the byte queue is full.
     *
     * @return false if the queue was closed before all bytes were queued.
     */
    boolean output(byte[] data, int offset, int count, int kind) {
        synchronized (mProducerLock) {
            while (count > 0) {
                int chunk = Math.min(count, mCapacity);
                if (!mBytes.write(data, offset, chunk)) return false;
                // Record only bytes that are already readable, then wake the consumer before a
                // possibly blocking next write so a full queue can always drain.
                boolean schedule;
                synchronized (mEvents) {
                    Object tail = mEvents.peekLast();
                    if (tail instanceof Run && ((Run) tail).kind == kind) ((Run) tail).length += chunk;
                    else mEvents.addLast(new Run(kind, chunk));
                    schedule = markScheduledLocked();
                }
                if (schedule) mScheduleDrain.run();
                offset += chunk;
                count -= chunk;
            }
        }
        return true;
    }

    /** Queue a non-output event after all previously queued output. */
    void event(Object event) {
        boolean schedule;
        synchronized (mEvents) {
            mEvents.addLast(event);
            schedule = markScheduledLocked();
        }
        if (schedule) mScheduleDrain.run();
    }

    private boolean markScheduledLocked() {
        if (mDrainScheduled) return false;
        mDrainScheduled = true;
        return true;
    }

    /**
     * Apply queued output and events in order on the consumer thread. Stops after roughly
     * {@code byteBudget} output bytes and schedules another drain for the remainder.
     *
     * @return whether anything was applied.
     */
    boolean drain(Sink sink, int byteBudget) {
        boolean applied = false;
        int consumed = 0;
        while (true) {
            Object event;
            int kind = 0, length = 0;
            synchronized (mEvents) {
                if (consumed >= byteBudget || mEvents.isEmpty()) {
                    boolean reschedule = !mEvents.isEmpty();
                    mDrainScheduled = reschedule;
                    if (!reschedule) return applied;
                    event = null;
                } else {
                    event = mEvents.peekFirst();
                    if (event instanceof Run) {
                        Run run = (Run) event;
                        kind = run.kind;
                        length = Math.min(run.length, mReceiveBuffer.length);
                        run.length -= length;
                        if (run.length == 0) mEvents.pollFirst();
                    } else {
                        mEvents.pollFirst();
                    }
                }
            }
            if (event == null) {
                mScheduleDrain.run();
                return applied;
            }
            applied = true;
            if (event instanceof Run) {
                // The recorded bytes were written before their run was recorded.
                int count = mBytes.read(mReceiveBuffer, length, false);
                if (count > 0) sink.output(kind, mReceiveBuffer, count);
                consumed += length;
            } else {
                sink.event(event);
            }
        }
    }

    /** Release blocked writers; queued output that was not drained yet is discarded. */
    void close() {
        mBytes.close();
    }
}
