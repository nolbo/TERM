package dev.terminal.emulator;

import java.util.BitSet;

/**
 * Bounded output replay. Retention starts at a control-sequence/UTF-8 boundary,
 * and never in the middle of a kitty chunked transfer. This is a transcript,
 * not an unbounded image archive or a promise of restoration after PTY death.
 */
public final class TerminalReplayBuffer {
    private final int limit;
    private byte[] bytes;
    private BitSet boundaries = new BitSet();
    private int head, size, state, utf8Remaining;
    private int stringKind;
    private boolean kittyChunks, headerDone;
    private final StringBuilder header = new StringBuilder();
    private static final int GROUND = 0, ESCAPE = 1, CSI = 2, STRING = 3, STRING_ESCAPE = 4;

    public TerminalReplayBuffer(int limit) {
        if (limit < 16) throw new IllegalArgumentException("replay limit");
        this.limit = limit;
        bytes = new byte[Math.min(8192, limit)];
    }

    public synchronized void append(byte[] data, int count) {
        if (count < 0 || count > data.length) throw new IllegalArgumentException("count");
        if (count == 0) return;
        if (bytes.length < limit && size + count > bytes.length)
            grow((int) Math.min(limit, Math.max(2L * bytes.length, (long) size + count)));
        final int capacity = bytes.length;
        // Bytes which this call would overwrite itself still advance the parser state.
        int skip = Math.max(0, count - capacity);
        for (int i = 0; i < skip; i++) consume(data[i] & 255);
        final int n = count - skip;
        final int tail = (head + size) % capacity;
        int first = Math.min(n, capacity - tail);
        System.arraycopy(data, skip, bytes, tail, first);
        if (n > first) System.arraycopy(data, skip + first, bytes, 0, n - first);
        // A byte may start retention if the parser is at a boundary before consuming it.
        // Record the flags as ranges, changing only where the parser state does.
        int runStart = 0;
        boolean runBoundary = atBoundary();
        for (int i = 0; i < n; i++) {
            boolean boundary = atBoundary();
            if (boundary != runBoundary) {
                setBoundaries(tail, runStart, i, runBoundary);
                runStart = i;
                runBoundary = boundary;
            }
            consume(data[skip + i] & 255);
        }
        setBoundaries(tail, runStart, n, runBoundary);
        int evicted = size + n - capacity;
        if (evicted > 0) {
            head = (head + evicted) % capacity;
            size = capacity;
        } else {
            size += n;
        }
    }

    private boolean atBoundary() {
        return state == GROUND && utf8Remaining == 0 && !kittyChunks;
    }

    /** Set flags for the ring positions of logical offsets [from, to) after {@code tail}. */
    private void setBoundaries(int tail, int from, int to, boolean value) {
        int length = to - from;
        if (length <= 0) return;
        int start = (tail + from) % bytes.length;
        int first = Math.min(length, bytes.length - start);
        boundaries.set(start, start + first, value);
        if (length > first) boundaries.set(0, length - first, value);
    }

    public synchronized byte[] snapshot() {
        int start = firstBoundary();
        if (start == size) {
            // The entire retained range is an incomplete oversized string. Seed a
            // harmless APC consumer so its live tail is also drained through ST.
            if (state == STRING || state == STRING_ESCAPE) {
                // OSC also accepts BEL. Preserve that terminator and force an
                // unknown command so the retained tail cannot become a new OSC action.
                if (stringKind == ']') return state == STRING_ESCAPE
                    ? new byte[]{27, ']', '9', '9', '9', ';', 27} : new byte[]{27, ']', '9', '9', '9', ';'};
                return state == STRING_ESCAPE ? new byte[]{27, '_', 27} : new byte[]{27, '_'};
            }
            if (state == ESCAPE) return new byte[]{27};
            if (state == CSI) return new byte[]{27, '['};
            return new byte[0];
        }
        byte[] result = new byte[size - start];
        int from = (head + start) % bytes.length;
        int first = Math.min(result.length, bytes.length - from);
        System.arraycopy(bytes, from, result, 0, first);
        if (result.length > first) System.arraycopy(bytes, 0, result, first, result.length - first);
        return result;
    }

    /** The logical offset of the first retained boundary, or {@link #size} if there is none. */
    private int firstBoundary() {
        int firstSegment = Math.min(size, bytes.length - head);
        int index = boundaries.nextSetBit(head);
        if (index >= 0 && index < head + firstSegment) return index - head;
        if (size > firstSegment) {
            index = boundaries.nextSetBit(0);
            if (index >= 0 && index < size - firstSegment) return firstSegment + index;
        }
        return size;
    }

    private void grow(int capacity) {
        byte[] expanded = new byte[capacity];
        BitSet flags = new BitSet();
        int firstSegment = Math.min(size, bytes.length - head);
        System.arraycopy(bytes, head, expanded, 0, firstSegment);
        System.arraycopy(bytes, 0, expanded, firstSegment, size - firstSegment);
        for (int i = boundaries.nextSetBit(head); i >= 0 && i < head + firstSegment; i = boundaries.nextSetBit(i + 1))
            flags.set(i - head);
        for (int i = boundaries.nextSetBit(0); i >= 0 && i < size - firstSegment; i = boundaries.nextSetBit(i + 1))
            flags.set(firstSegment + i);
        bytes = expanded; boundaries = flags; head = 0;
    }

    private void consume(int b) {
        if (utf8Remaining > 0 && (b & 0xc0) == 0x80 && state == GROUND) { utf8Remaining--; return; }
        utf8Remaining = 0;
        if (b == 24 || b == 26) { state = GROUND; kittyChunks = false; return; }
        if (state == STRING || state == STRING_ESCAPE) {
            if ((state == STRING_ESCAPE && b == '\\') || (stringKind == ']' && b == 7)) {
                if (stringKind == '_' && header.length() > 0 && header.charAt(0) == 'G')
                    kittyChunks = ("," + header.substring(1) + ",").contains(",m=1,");
                state = GROUND;
            } else {
                state = b == 27 ? STRING_ESCAPE : STRING;
                if (!headerDone) {
                    if (b == ';' || header.length() >= 1024) headerDone = true;
                    else header.append((char) b);
                }
            }
        } else if (b == 27) state = ESCAPE;
        else if (state == ESCAPE) {
            if (b == '[') state = CSI;
            else if (b == 'P' || b == '_' || b == ']' || b == '^') {
                stringKind = b; state = STRING; header.setLength(0); headerDone = false;
            } else if (b >= 0x30 && b <= 0x7e) state = GROUND;
        } else if (state == CSI) {
            if (b >= 0x40 && b <= 0x7e) state = GROUND;
        } else if ((b & 0xe0) == 0xc0) utf8Remaining = 1;
        else if ((b & 0xf0) == 0xe0) utf8Remaining = 2;
        else if ((b & 0xf8) == 0xf0) utf8Remaining = 3;
    }
}
