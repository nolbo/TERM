package dev.terminal.emulator;

import android.annotation.SuppressLint;
import android.os.Handler;
import android.os.Message;

import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.UUID;

/**
 * A terminal session: one {@link TerminalEmulator} coupled to a {@link TerminalSessionBackend}
 * which owns the process and its transport.
 * <p>
 * Terminal emulation starts when the size is made known by a call to
 * {@link #updateSize(int, int, int, int)}. All terminal emulation and callback methods are
 * performed on the main thread.
 * <p>
 * NOTE: The terminal session may outlive the EmulatorView, so be careful with callbacks!
 */
public final class TerminalSession extends TerminalOutput {

    private static final int MSG_DRAIN_BACKEND = 1;
    /** Unread backend output; writers block while it is full. */
    private static final int BACKEND_QUEUE_BYTES = 64 * 1024;
    private static final int RECEIVE_BUFFER_BYTES = 16 * 1024;
    /** Output applied per main-thread pass before yielding to input and drawing. */
    private static final int DRAIN_BUDGET_BYTES = 64 * 1024;

    public final String mHandle = UUID.randomUUID().toString();

    TerminalEmulator mEmulator;

    /** Buffer to write translate code points into utf8 before writing to the backend. */
    private final byte[] mUtf8InputBuffer = new byte[5];

    /** Callback which gets notified when a session finishes or changes title. */
    TerminalSessionClient mClient;

    /** Set by the application for user identification of session, not by terminal. */
    public String mSessionName;

    final Handler mMainThreadHandler = new MainThreadHandler();

    private final Integer mTranscriptRows;

    /** The process and transport backend. */
    private final TerminalSessionBackend mBackend;

    private boolean mBackendStarted;

    /** Ordered backend output and events awaiting the main thread. */
    private final BackendEventQueue mBackendEvents = new BackendEventQueue(BACKEND_QUEUE_BYTES,
        RECEIVE_BUFFER_BYTES, () -> mMainThreadHandler.sendEmptyMessage(MSG_DRAIN_BACKEND));

    private static final class RemoteResize {
        final int columns, rows, cellWidth, cellHeight;
        RemoteResize(int columns, int rows, int cellWidth, int cellHeight) {
            this.columns = columns; this.rows = rows; this.cellWidth = cellWidth; this.cellHeight = cellHeight;
        }
    }

    private static final class ProcessExit {
        final int exitCode;
        ProcessExit(int exitCode) { this.exitCode = exitCode; }
    }

    /**
     * The shell path, working directory, arguments and environment are owned by the backend and
     * ignored here; the parameters are retained for source compatibility.
     */
    public TerminalSession(String shellPath, String cwd, String[] args, String[] env, Integer transcriptRows,
                           TerminalSessionClient client, TerminalSessionBackend backend) {
        this.mTranscriptRows = transcriptRows;
        this.mClient = client;
        this.mBackend = Objects.requireNonNull(backend, "backend");
    }

    /**
     * @param client The {@link TerminalSessionClient} interface implementation to allow
     *               for communication between {@link TerminalSession} and its client.
     */
    public void updateTerminalSessionClient(TerminalSessionClient client) {
        mClient = client;

        if (mEmulator != null)
            mEmulator.updateTerminalSessionClient(client);
    }

    /** Inform the backend of the new size and reflow or initialize the emulator. */
    public void updateSize(int columns, int rows, int cellWidthPixels, int cellHeightPixels) {
        if (mEmulator == null) {
            initializeEmulator(columns, rows, cellWidthPixels, cellHeightPixels);
        } else {
            mBackend.resize(columns, rows, cellWidthPixels, cellHeightPixels);
            if (!mBackend.ownsTerminalState())
                mEmulator.resize(columns, rows, cellWidthPixels, cellHeightPixels);
        }
    }

    /** The terminal title as set through escape sequences or null if none set. */
    public String getTitle() {
        return (mEmulator == null) ? null : mEmulator.getTitle();
    }

    /**
     * Set the terminal emulator's window size and start terminal emulation.
     *
     * @param columns The number of columns in the terminal window.
     * @param rows    The number of rows in the terminal window.
     */
    public void initializeEmulator(int columns, int rows, int cellWidthPixels, int cellHeightPixels) {
        mEmulator = new TerminalEmulator(this, columns, rows, cellWidthPixels, cellHeightPixels, mTranscriptRows, mClient);
        mBackendStarted = true;
        mBackend.start(columns, rows, cellWidthPixels, cellHeightPixels, new TerminalSessionBackend.Callback() {
            @Override public void onCheckpoint(TerminalEmulator state) {
                mBackendEvents.event(state);
            }
            @Override public void onResize(int columns, int rows, int cellWidth, int cellHeight) {
                mBackendEvents.event(new RemoteResize(columns, rows, cellWidth, cellHeight));
            }
            @Override public void onMirrorOutput(byte[] data, int offset, int count) {
                mBackendEvents.output(data, offset, count, BackendEventQueue.KIND_MIRROR);
            }
            @Override public void onReplayOutput(byte[] data, int offset, int count) {
                mBackendEvents.output(data, offset, count, BackendEventQueue.KIND_REPLAY);
            }
            @Override public void onOutput(byte[] data, int offset, int count) {
                mBackendEvents.output(data, offset, count, BackendEventQueue.KIND_LIVE);
            }
            @Override public void onExit(int exitCode) {
                mBackendEvents.event(new ProcessExit(exitCode));
            }
        });
    }

    /** Write data to the shell process. */
    @Override
    public void write(byte[] data, int offset, int count) {
        if (mBackend.isRunning()) mBackend.write(data, offset, count);
    }

    /** Write the Unicode code point to the terminal encoded in UTF-8. */
    public void writeCodePoint(boolean prependEscape, int codePoint) {
        if (codePoint > 1114111 || (codePoint >= 0xD800 && codePoint <= 0xDFFF)) {
            // 1114111 (= 2**16 + 1024**2 - 1) is the highest code point, [0xD800,0xDFFF] is the surrogate range.
            throw new IllegalArgumentException("Invalid code point: " + codePoint);
        }

        int bufferPosition = 0;
        if (prependEscape) mUtf8InputBuffer[bufferPosition++] = 27;

        if (codePoint <= /* 7 bits */0b1111111) {
            mUtf8InputBuffer[bufferPosition++] = (byte) codePoint;
        } else if (codePoint <= /* 11 bits */0b11111111111) {
            /* 110xxxxx leading byte with leading 5 bits */
            mUtf8InputBuffer[bufferPosition++] = (byte) (0b11000000 | (codePoint >> 6));
            /* 10xxxxxx continuation byte with following 6 bits */
            mUtf8InputBuffer[bufferPosition++] = (byte) (0b10000000 | (codePoint & 0b111111));
        } else if (codePoint <= /* 16 bits */0b1111111111111111) {
            /* 1110xxxx leading byte with leading 4 bits */
            mUtf8InputBuffer[bufferPosition++] = (byte) (0b11100000 | (codePoint >> 12));
            /* 10xxxxxx continuation byte with following 6 bits */
            mUtf8InputBuffer[bufferPosition++] = (byte) (0b10000000 | ((codePoint >> 6) & 0b111111));
            /* 10xxxxxx continuation byte with following 6 bits */
            mUtf8InputBuffer[bufferPosition++] = (byte) (0b10000000 | (codePoint & 0b111111));
        } else { /* We have checked codePoint <= 1114111 above, so we have max 21 bits = 0b111111111111111111111 */
            /* 11110xxx leading byte with leading 3 bits */
            mUtf8InputBuffer[bufferPosition++] = (byte) (0b11110000 | (codePoint >> 18));
            /* 10xxxxxx continuation byte with following 6 bits */
            mUtf8InputBuffer[bufferPosition++] = (byte) (0b10000000 | ((codePoint >> 12) & 0b111111));
            /* 10xxxxxx continuation byte with following 6 bits */
            mUtf8InputBuffer[bufferPosition++] = (byte) (0b10000000 | ((codePoint >> 6) & 0b111111));
            /* 10xxxxxx continuation byte with following 6 bits */
            mUtf8InputBuffer[bufferPosition++] = (byte) (0b10000000 | (codePoint & 0b111111));
        }
        write(mUtf8InputBuffer, 0, bufferPosition);
    }

    public TerminalEmulator getEmulator() {
        return mEmulator;
    }

    /** Notify the {@link #mClient} that the screen has changed. */
    protected void notifyScreenUpdate() {
        mClient.onTextChanged(this);
    }

    /** Reset state for terminal emulator state. */
    public void reset() {
        mEmulator.reset();
        notifyScreenUpdate();
    }

    /** Finish this terminal session by terminating the backend's shell. */
    public void finishIfRunning() {
        if (mBackend.isRunning()) mBackend.finish();
    }

    /** Cleanup resources when the process exits. */
    void cleanupResources() {
        // Stop blocked backend writers.
        mBackendEvents.close();
        // An authoritative stream still owns the retained screen and its resize
        // events after the child exits. Its UI store owns explicit detachment.
        if (!mBackend.ownsTerminalState()) mBackend.close();
    }

    @Override
    public void titleChanged(String oldTitle, String newTitle) {
        mClient.onTitleChanged(this);
    }

    public synchronized boolean isRunning() {
        return !mBackendStarted || mBackend.isRunning();
    }

    @Override
    public void onCopyTextToClipboard(String text) {
        mClient.onCopyTextToClipboard(this, text);
    }

    @Override
    public void onPasteTextFromClipboard() {
        mClient.onPasteTextFromClipboard(this);
    }

    @Override
    public void onBell() {
        mClient.onBell(this);
    }

    @Override
    public void onColorsChanged() {
        mClient.onColorsChanged(this);
    }

    public int getPid() {
        return mBackend.getPid();
    }

    /** Returns the shell's working directory or null if it was unavailable. */
    public String getCwd() {
        return mBackend.getCwd();
    }

    private final BackendEventQueue.Sink mBackendSink = new BackendEventQueue.Sink() {
        @Override
        public void output(int kind, byte[] data, int count) {
            if (kind == BackendEventQueue.KIND_REPLAY) mEmulator.appendReplay(data, count);
            else if (kind == BackendEventQueue.KIND_MIRROR) mEmulator.appendMirror(data, count);
            else mEmulator.append(data, count);
        }

        @Override
        public void event(Object event) {
            if (event instanceof TerminalEmulator) {
                mEmulator.restoreState((TerminalEmulator) event);
            } else if (event instanceof RemoteResize) {
                RemoteResize size = (RemoteResize) event;
                mEmulator.resize(size.columns, size.rows, size.cellWidth, size.cellHeight);
            } else if (event instanceof ProcessExit) {
                processExited(((ProcessExit) event).exitCode);
            }
        }
    };

    private void processExited(int exitCode) {
        cleanupResources();

        String exitDescription = "\r\n[Process completed";
        if (exitCode > 0) {
            // Non-zero process exit.
            exitDescription += " (code " + exitCode + ")";
        } else if (exitCode < 0) {
            // Negated signal.
            exitDescription += " (signal " + (-exitCode) + ")";
        }
        exitDescription += " - press Enter]";

        byte[] bytesToWrite = exitDescription.getBytes(StandardCharsets.UTF_8);
        mEmulator.append(bytesToWrite, bytesToWrite.length);
        notifyScreenUpdate();

        mClient.onSessionFinished(TerminalSession.this);
    }

    @SuppressLint("HandlerLeak")
    class MainThreadHandler extends Handler {
        @Override
        public void handleMessage(Message msg) {
            if (msg.what != MSG_DRAIN_BACKEND) return;
            // One screen update per coalesced pass rather than one per backend write.
            if (mBackendEvents.drain(mBackendSink, DRAIN_BUDGET_BYTES)) notifyScreenUpdate();
        }
    }

}
