package org.codejive.miniterm.windows;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.codejive.miniterm.Terminal;

/** Windows terminal implementation using JNI via {@code miniterm-console.dll}. */
public final class LegacyWindowsTerminal implements Terminal {

    // Console mode flags for input handle
    private static final int ENABLE_PROCESSED_INPUT = 0x0001;
    private static final int ENABLE_LINE_INPUT = 0x0002;
    private static final int ENABLE_ECHO_INPUT = 0x0004;
    private static final int ENABLE_WINDOW_INPUT = 0x0008;
    private static final int ENABLE_VIRTUAL_TERMINAL_INPUT = 0x0200;

    // Console mode flags for output handle
    private static final int ENABLE_PROCESSED_OUTPUT = 0x0001;
    private static final int ENABLE_VIRTUAL_TERMINAL_PROCESSING = 0x0004;

    // Key modifier state bits
    private static final int RIGHT_ALT_PRESSED = 0x0001;
    private static final int LEFT_ALT_PRESSED = 0x0002;
    private static final int LEFT_CTRL_PRESSED = 0x0008;
    private static final int RIGHT_CTRL_PRESSED = 0x0004;
    private static final int SHIFT_PRESSED = 0x0010;
    private static final int ALT_MASK = RIGHT_ALT_PRESSED | LEFT_ALT_PRESSED;
    private static final int CTRL_MASK = RIGHT_CTRL_PRESSED | LEFT_CTRL_PRESSED;

    private static final Size UNKNOWN = new Size(0, 0);

    private final long inputHandle;
    private final long outputHandle;
    private final LinkedBlockingQueue<Integer> inputQueue = new LinkedBlockingQueue<Integer>();
    private final Object inputLock = new Object();

    private int savedInputMode = -1;
    private int savedOutputMode = -1;
    private boolean rawModeEnabled;
    private boolean readingInput;
    private volatile boolean closing;
    private int peeked = -2;

    // Resize tracking: the pump counts resize events, the reader reports them.
    private volatile int resizeCount;
    private int seenResizes;
    private Size lastSize;
    private Size reportedSize;
    // The console lacked ENABLE_WINDOW_INPUT before this terminal set it; clear it on close.
    private boolean clearWindowInput;
    private char pendingHighSurrogate;
    private final byte[] pendingOutput = new byte[3];
    private int pendingOutputLength;

    /**
     * Creates a new Windows terminal instance.
     *
     * @throws IllegalStateException if the process cannot open its console
     */
    public LegacyWindowsTerminal() {
        inputHandle = WinConsoleNative.openConsole(true);
        if (inputHandle == WinConsoleNative.INVALID_HANDLE) {
            throw new IllegalStateException("Failed to open Windows console input (CONIN$)");
        }
        long output = WinConsoleNative.INVALID_HANDLE;
        try {
            output = WinConsoleNative.openConsole(false);
            if (output == WinConsoleNative.INVALID_HANDLE) {
                throw new IllegalStateException("Failed to open Windows console output (CONOUT$)");
            }
            outputHandle = output;
            // Report resizes in and out of raw mode. The pump reads from the start, so set it now.
            int mode = WinConsoleNative.getConsoleMode(inputHandle);
            if (mode != -1 && (mode & ENABLE_WINDOW_INPUT) == 0) {
                clearWindowInput =
                        WinConsoleNative.setConsoleMode(inputHandle, mode | ENABLE_WINDOW_INPUT);
            }
            Thread pumpThread = new Thread(this::pump, "LegacyWindowsTerminalPump");
            pumpThread.setDaemon(true);
            pumpThread.start();
        } catch (RuntimeException | Error e) {
            if (output != WinConsoleNative.INVALID_HANDLE) {
                WinConsoleNative.closeHandle(output);
            }
            WinConsoleNative.closeHandle(inputHandle);
            throw e;
        }
    }

    @Override
    public synchronized void enableRawMode() throws IOException {
        ensureOpen();
        if (rawModeEnabled) return;

        savedInputMode = WinConsoleNative.getConsoleMode(inputHandle);
        savedOutputMode = WinConsoleNative.getConsoleMode(outputHandle);
        if (savedInputMode == -1 || savedOutputMode == -1) {
            throw new IOException("Failed to get Windows console modes");
        }

        int newInputMode =
                (savedInputMode & ~(ENABLE_LINE_INPUT | ENABLE_ECHO_INPUT | ENABLE_PROCESSED_INPUT))
                        | ENABLE_WINDOW_INPUT
                        | ENABLE_VIRTUAL_TERMINAL_INPUT;
        if (!WinConsoleNative.setConsoleMode(inputHandle, newInputMode)) {
            throw new IOException("Failed to set raw input mode");
        }
        rawModeEnabled = true;

        int newOutputMode =
                savedOutputMode | ENABLE_PROCESSED_OUTPUT | ENABLE_VIRTUAL_TERMINAL_PROCESSING;
        if (!WinConsoleNative.setConsoleMode(outputHandle, newOutputMode)) {
            IOException failure = new IOException("Failed to enable Windows console VT output");
            if (!WinConsoleNative.setConsoleMode(inputHandle, savedInputMode)) {
                failure.addSuppressed(
                        new IOException("Failed to restore Windows console input mode"));
            } else {
                rawModeEnabled = false;
            }
            throw failure;
        }
    }

    @Override
    public synchronized void disableRawMode() throws IOException {
        if (!rawModeEnabled) return;
        boolean inputRestored = WinConsoleNative.setConsoleMode(inputHandle, savedInputMode);
        boolean outputRestored = WinConsoleNative.setConsoleMode(outputHandle, savedOutputMode);
        if (!inputRestored || !outputRestored) {
            throw new IOException("Failed to restore Windows console modes");
        }
        rawModeEnabled = false;
    }

    @Override
    public synchronized Size size() {
        Size s = currentSize();
        if (reportedSize == null) reportedSize = s;
        return s;
    }

    /** Returns the size of the visible window, or the last known size if it cannot be read. */
    private Size currentSize() {
        if (!closing) {
            int[] size = WinConsoleNative.getConsoleSize(outputHandle);
            if (size != null && size[0] > 0 && size[1] > 0) {
                lastSize = new Size(size[0], size[1]);
            }
        }
        return lastSize != null ? lastSize : UNKNOWN;
    }

    /** Returns true once for each resize to a size not reported before. */
    private boolean resized() {
        int count = resizeCount;
        if (count == seenResizes) return false;
        seenResizes = count;
        synchronized (this) {
            Size s = currentSize();
            if (s.equals(reportedSize)) return false;
            reportedSize = s;
            return true;
        }
    }

    @Override
    public int read(int timeoutMs) throws IOException {
        return next(timeoutMs, true);
    }

    @Override
    public int peek(int timeoutMs) throws IOException {
        return next(timeoutMs, false);
    }

    private int next(int timeoutMs, boolean consume) {
        if (closing) return -1;
        int b = peeked;
        if (b == -2) {
            b = take(timeoutMs);
            if (!consume) peeked = b;
        } else if (consume) {
            peeked = -2;
        }
        return b;
    }

    /** Takes the next byte; reports a resize only when no input is waiting. */
    private int take(int timeoutMs) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        try {
            while (true) {
                Integer b = inputQueue.poll();
                if (b == null) {
                    if (resized()) return RESIZED;
                    if (timeoutMs < 0) {
                        b = inputQueue.take();
                    } else {
                        long left = deadline - System.nanoTime();
                        if (left > 0) b = inputQueue.poll(left, TimeUnit.NANOSECONDS);
                        if (b == null) return -2;
                    }
                }
                if (b != RESIZED) return b; // RESIZED in the queue only wakes the reader
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return -2;
        }
    }

    @Override
    public void write(byte[] data) throws IOException {
        write(data, 0, data.length);
    }

    @Override
    public synchronized void write(byte[] buffer, int offset, int length) throws IOException {
        ensureOpen();
        if (offset < 0 || length < 0 || offset > buffer.length - length) {
            throw new IndexOutOfBoundsException();
        }
        // The console API takes UTF-16, so decode the bytes as UTF-8. An incomplete sequence at
        // the end is kept for the next call, so callers may split their output anywhere.
        byte[] bytes = buffer;
        int start = offset;
        int end = offset + length;
        if (pendingOutputLength > 0) {
            bytes = new byte[pendingOutputLength + length];
            System.arraycopy(pendingOutput, 0, bytes, 0, pendingOutputLength);
            System.arraycopy(buffer, offset, bytes, pendingOutputLength, length);
            start = 0;
            end = bytes.length;
        }
        int tail = incompleteUtf8Tail(bytes, start, end);
        pendingOutputLength = tail;
        System.arraycopy(bytes, end - tail, pendingOutput, 0, tail);
        if (end - tail > start) {
            write(new String(bytes, start, end - tail - start, StandardCharsets.UTF_8));
        }
    }

    /** Returns how many bytes at the end of {@code b[start..end)} form an incomplete sequence. */
    private static int incompleteUtf8Tail(byte[] b, int start, int end) {
        for (int i = 1; i <= 3 && end - i >= start; i++) {
            int c = b[end - i] & 0xFF;
            if ((c & 0xC0) == 0x80) continue; // continuation byte, look further back
            int needed = c >= 0xF0 ? 4 : c >= 0xE0 ? 3 : c >= 0xC0 ? 2 : 1;
            return needed > i ? i : 0;
        }
        return 0;
    }

    @Override
    public synchronized void write(String s) throws IOException {
        ensureOpen();
        char[] chars = s.toCharArray();
        if (chars.length != 0
                && !WinConsoleNative.writeConsole(outputHandle, chars, chars.length)) {
            throw new IOException("Failed to write to Windows console");
        }
    }

    @Override
    public Charset charset() {
        return StandardCharsets.UTF_8;
    }

    @Override
    public boolean rawModeEnabled() {
        return rawModeEnabled;
    }

    @Override
    public synchronized void close() throws IOException {
        if (closing) return;
        boolean interrupted = false;
        synchronized (inputLock) {
            closing = true;
            // A read can enter Win32 just after cancellation, so retry until it has returned.
            while (readingInput) {
                WinConsoleNative.cancelConsoleRead(inputHandle);
                try {
                    inputLock.wait(10);
                } catch (InterruptedException e) {
                    interrupted = true;
                }
            }
        }
        inputQueue.offer(-1);
        try {
            disableRawMode();
        } finally {
            rawModeEnabled = false;
            if (clearWindowInput) {
                int mode = WinConsoleNative.getConsoleMode(inputHandle);
                if (mode != -1) {
                    WinConsoleNative.setConsoleMode(inputHandle, mode & ~ENABLE_WINDOW_INPUT);
                }
            }
            WinConsoleNative.closeHandle(outputHandle);
            WinConsoleNative.closeHandle(inputHandle);
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    private void ensureOpen() throws IOException {
        if (closing) throw new IOException("Windows terminal is closed");
    }

    private void pump() {
        while (!closing) {
            synchronized (inputLock) {
                if (closing) return;
                readingInput = true;
            }
            int[] event;
            try {
                event = WinConsoleNative.readConsoleInputEvent(inputHandle);
            } finally {
                synchronized (inputLock) {
                    readingInput = false;
                    inputLock.notifyAll();
                }
            }
            if (closing) return;
            if (event == null) continue;

            if (event[0] == WinConsoleNative.WINDOW_BUFFER_SIZE_EVENT) {
                resizeCount++;
                enqueue(RESIZED);
                continue;
            }
            if (event[0] != WinConsoleNative.KEY_EVENT) continue;

            boolean keyDown = event[1] != 0;
            if (!keyDown) continue;

            int repeatCount = event[2];
            short vKeyCode = (short) event[3];
            char unicodeChar = (char) event[4];
            int ctrlState = event[5];

            boolean isAlt = (ctrlState & ALT_MASK) != 0 && (ctrlState & CTRL_MASK) == 0;

            if (unicodeChar > 0) {
                boolean shiftPressed = (ctrlState & SHIFT_PRESSED) != 0;
                for (int k = 0; k < Math.max(1, repeatCount); k++) {
                    if (unicodeChar == '\t' && shiftPressed) {
                        enqueue('\033');
                        enqueue('[');
                        enqueue('Z');
                    } else {
                        if (isAlt && !Character.isLowSurrogate(unicodeChar)) enqueue('\033');
                        enqueueChar(unicodeChar);
                    }
                }
            } else {
                String seq = getEscapeSequence(vKeyCode);
                if (seq != null) {
                    for (int k = 0; k < repeatCount; k++) {
                        if (isAlt) enqueue('\033');
                        for (int i = 0; i < seq.length(); i++) {
                            enqueue(seq.charAt(i));
                        }
                    }
                }
            }
        }
    }

    /** Queues a UTF-16 unit as UTF-8 bytes, pairing surrogates across key events. */
    private void enqueueChar(char c) {
        char high = pendingHighSurrogate;
        pendingHighSurrogate = 0;
        if (Character.isHighSurrogate(c)) {
            if (high != 0) enqueueCodePoint(0xFFFD);
            pendingHighSurrogate = c;
        } else if (Character.isLowSurrogate(c)) {
            enqueueCodePoint(high != 0 ? Character.toCodePoint(high, c) : 0xFFFD);
        } else {
            if (high != 0) enqueueCodePoint(0xFFFD);
            enqueueCodePoint(c);
        }
    }

    private void enqueueCodePoint(int cp) {
        if (cp < 0x80) {
            enqueue(cp);
        } else if (cp < 0x800) {
            enqueue(0xC0 | (cp >> 6));
            enqueue(0x80 | (cp & 0x3F));
        } else if (cp < 0x10000) {
            enqueue(0xE0 | (cp >> 12));
            enqueue(0x80 | ((cp >> 6) & 0x3F));
            enqueue(0x80 | (cp & 0x3F));
        } else {
            enqueue(0xF0 | (cp >> 18));
            enqueue(0x80 | ((cp >> 12) & 0x3F));
            enqueue(0x80 | ((cp >> 6) & 0x3F));
            enqueue(0x80 | (cp & 0x3F));
        }
    }

    private void enqueue(int b) {
        try {
            inputQueue.put(b);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static String getEscapeSequence(short keyCode) {
        switch (keyCode) {
            case 0x08:
                return "\177"; // VK_BACK
            case 0x21:
                return "\033[5~"; // VK_PRIOR (Page Up)
            case 0x22:
                return "\033[6~"; // VK_NEXT  (Page Down)
            case 0x23:
                return "\033[F"; // VK_END
            case 0x24:
                return "\033[H"; // VK_HOME
            case 0x25:
                return "\033[D"; // VK_LEFT
            case 0x26:
                return "\033[A"; // VK_UP
            case 0x27:
                return "\033[C"; // VK_RIGHT
            case 0x28:
                return "\033[B"; // VK_DOWN
            case 0x2D:
                return "\033[2~"; // VK_INSERT
            case 0x2E:
                return "\033[3~"; // VK_DELETE
            case 0x70:
                return "\033OP"; // VK_F1
            case 0x71:
                return "\033OQ"; // VK_F2
            case 0x72:
                return "\033OR"; // VK_F3
            case 0x73:
                return "\033OS"; // VK_F4
            case 0x74:
                return "\033[15~"; // VK_F5
            case 0x75:
                return "\033[17~"; // VK_F6
            case 0x76:
                return "\033[18~"; // VK_F7
            case 0x77:
                return "\033[19~"; // VK_F8
            case 0x78:
                return "\033[20~"; // VK_F9
            case 0x79:
                return "\033[21~"; // VK_F10
            case 0x7A:
                return "\033[23~"; // VK_F11
            case 0x7B:
                return "\033[24~"; // VK_F12
            default:
                return null;
        }
    }
}

/**
 * JNI bridge to Windows console API (Kernel32). Loads {@code miniterm-console.dll} from the system
 * library path or extracts it from the JAR at runtime.
 */
final class WinConsoleNative {

    static final long INVALID_HANDLE = -1L;

    static native long openConsole(boolean input);

    static native void closeHandle(long handle);

    static native void cancelConsoleRead(long handle);

    static native int getConsoleMode(long handle);

    static native boolean setConsoleMode(long handle, int mode);

    /** Returns {@code int[]{width, height}} or {@code null} on error. */
    static native int[] getConsoleSize(long handle);

    /** Event type: key event. */
    static final int KEY_EVENT = 1;

    /** Event type: window buffer size changed. */
    static final int WINDOW_BUFFER_SIZE_EVENT = 4;

    /**
     * Reads one console input event (blocking).
     *
     * <p>Returns {@code int[6]} for key events: {@code {1, keyDown, repeatCount, vKeyCode,
     * unicodeChar, controlKeyState}}, or {@code int[3]} for resize: {@code {4, width, height}}.
     * Returns {@code null} for other events or on error.
     */
    static native int[] readConsoleInputEvent(long handle);

    static native boolean writeConsole(long handle, char[] buffer, int length);

    static {
        loadLibrary();
    }

    private static void loadLibrary() {
        try {
            System.loadLibrary("miniterm-console");
            return;
        } catch (UnsatisfiedLinkError ignore) {
            // Not on system path, try extracting from JAR
        }

        String arch = System.getProperty("os.arch");
        if ("amd64".equals(arch) || "x86_64".equals(arch)) {
            arch = "x86_64";
        }
        String resourcePath = "/native/windows-" + arch + "/miniterm-console.dll";
        try (InputStream in = WinConsoleNative.class.getResourceAsStream(resourcePath)) {
            if (in == null) {
                throw new UnsatisfiedLinkError("Native library not found in JAR: " + resourcePath);
            }
            File tempFile = File.createTempFile("miniterm-console", ".dll");
            tempFile.deleteOnExit();
            try (FileOutputStream out = new FileOutputStream(tempFile)) {
                byte[] buf = new byte[4096];
                int n;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                }
            }
            System.load(tempFile.getAbsolutePath());
        } catch (IOException e) {
            throw new UnsatisfiedLinkError("Failed to extract native library: " + e.getMessage());
        }
    }

    private WinConsoleNative() {}
}
