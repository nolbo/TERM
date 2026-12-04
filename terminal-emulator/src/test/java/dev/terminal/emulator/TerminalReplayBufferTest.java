package dev.terminal.emulator;

import junit.framework.TestCase;
import java.nio.charset.StandardCharsets;
import java.util.BitSet;

public class TerminalReplayBufferTest extends TestCase {
    private void append(TerminalReplayBuffer buffer, String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        for (byte b : bytes) buffer.append(new byte[]{b}, 1);
    }
    private String snapshot(TerminalReplayBuffer buffer) { return new String(buffer.snapshot(), StandardCharsets.UTF_8); }

    public void testCompleteGraphicsSurviveReplayAndGrowth() {
        TerminalReplayBuffer buffer = new TerminalReplayBuffer(16384);
        String data = "\033Pq" + new String(new char[9000]).replace('\0', '?') + "\033\\";
        append(buffer, data);
        assertEquals(data, snapshot(buffer));
    }

    public void testTruncationNeverExposesSixelTail() {
        TerminalReplayBuffer buffer = new TerminalReplayBuffer(32);
        append(buffer, "\033Pq" + new String(new char[80]).replace('\0', '?'));
        assertEquals("\033_", snapshot(buffer));
        append(buffer, "\033\\SAFE");
        assertEquals("SAFE", snapshot(buffer));
    }

    public void testChunkedKittyRetainedAsOneTransaction() {
        TerminalReplayBuffer buffer = new TerminalReplayBuffer(64);
        append(buffer, "\033_Ga=T,i=1,f=24,s=1,v=1,m=1;" + new String(new char[40]).replace('\0', 'A') + "\033\\");
        append(buffer, "\033_Gm=0;AAAA\033\\SAFE");
        assertEquals("SAFE", snapshot(buffer));
    }

    public void testUtf8AndCsiBoundaries() {
        TerminalReplayBuffer buffer = new TerminalReplayBuffer(16);
        append(buffer, "가나다라마바");
        assertEquals("나다라마바", snapshot(buffer));
        append(buffer, "\033[12345678901234567890;31mOK");
        assertEquals("OK", snapshot(buffer));
    }

    public void testTrimmedOscPreservesBellTermination() {
        TerminalReplayBuffer buffer = new TerminalReplayBuffer(16);
        append(buffer, "\033]0;abcdefghijklmnopqrstuvwxyz");
        assertEquals("\033]999;", snapshot(buffer));
        append(buffer, "\007OK");
        assertEquals("OK", snapshot(buffer));
    }

    public void testIncompleteEscapeAndLiveTailCanBeParsed() {
        TerminalReplayBuffer buffer = new TerminalReplayBuffer(16);
        append(buffer, "\033Pq????????????????????????\033");
        assertEquals("\033_\033", snapshot(buffer));
        append(buffer, "\\OK");
        assertEquals("OK", snapshot(buffer));
    }
    /** The previous byte-at-a-time implementation, used as an exact oracle. */
    private static final class ReferenceReplayBuffer {
        private final int limit;
        private byte[] bytes;
        private BitSet boundaries = new BitSet();
        private int head, size, state, utf8Remaining;
        private int stringKind;
        private boolean kittyChunks, headerDone;
        private final StringBuilder header = new StringBuilder();
        private static final int GROUND = 0, ESCAPE = 1, CSI = 2, STRING = 3, STRING_ESCAPE = 4;

        ReferenceReplayBuffer(int limit) {
            if (limit < 16) throw new IllegalArgumentException("replay limit");
            this.limit = limit;
            bytes = new byte[Math.min(8192, limit)];
        }

        public synchronized void append(byte[] data, int count) {
            if (count < 0 || count > data.length) throw new IllegalArgumentException("count");
            for (int i = 0; i < count; i++) {
                if (size == bytes.length && bytes.length < limit) grow();
                int index = (head + size) % bytes.length;
                bytes[index] = data[i];
                boundaries.set(index, state == GROUND && utf8Remaining == 0 && !kittyChunks);
                if (size == bytes.length) head = (head + 1) % bytes.length;
                else size++;
                consume(data[i] & 255);
            }
        }

        public synchronized byte[] snapshot() {
            int start = 0;
            while (start < size && !boundaries.get((head + start) % bytes.length)) start++;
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
            for (int i = 0; i < result.length; i++) result[i] = bytes[(head + start + i) % bytes.length];
            return result;
        }

        private void grow() {
            byte[] expanded = new byte[Math.min(limit, bytes.length * 2)];
            BitSet flags = new BitSet();
            for (int i = 0; i < size; i++) {
                int old = (head + i) % bytes.length;
                expanded[i] = bytes[old];
                flags.set(i, boundaries.get(old));
            }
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

    public void testBulkAppendMatchesByteAtATimeReference() {
        java.util.Random random = new java.util.Random(42);
        String[] fragments = {"plain ", "가나", "\033[31m", "\033[1;2", "\033]0;title\007", "\033]8;;x\033\\",
            "\033Pq#0;2;0;0;0~~\033\\", "\033_Ga=T,m=1;AAAA\033\\", "\033_Gm=0;AA\033\\", "\030", "\033",
            "\r\n", "\u00e9", "\ud83d\ude00"};
        for (int limit : new int[]{16, 17, 100, 4096, 20000}) {
            for (int trial = 0; trial < 20; trial++) {
                TerminalReplayBuffer bulk = new TerminalReplayBuffer(limit);
                ReferenceReplayBuffer reference = new ReferenceReplayBuffer(limit);
                java.io.ByteArrayOutputStream stream = new java.io.ByteArrayOutputStream();
                int pieces = 1 + random.nextInt(400);
                for (int i = 0; i < pieces; i++) {
                    String fragment = fragments[random.nextInt(fragments.length)];
                    if (random.nextInt(10) == 0) fragment = new String(new char[random.nextInt(3 * limit)]).replace('\0', 'x');
                    byte[] bytes = fragment.getBytes(StandardCharsets.UTF_8);
                    stream.write(bytes, 0, bytes.length);
                }
                byte[] all = stream.toByteArray();
                for (int offset = 0; offset < all.length; ) {
                    int count = Math.min(all.length - offset, random.nextInt(2 * limit + 2));
                    byte[] chunk = java.util.Arrays.copyOfRange(all, offset, offset + count + random.nextInt(3));
                    bulk.append(chunk, count);
                    reference.append(chunk, count);
                    offset += count;
                    if (random.nextInt(4) == 0)
                        assertTrue("limit " + limit, java.util.Arrays.equals(reference.snapshot(), bulk.snapshot()));
                }
                assertTrue("limit " + limit, java.util.Arrays.equals(reference.snapshot(), bulk.snapshot()));
            }
        }
    }
}
