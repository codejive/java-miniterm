/*
 * Copyright TamboUI and miniterm Contributors
 * SPDX-License-Identifier: MIT
 */
package org.codejive.miniterm.windows;

import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemoryLayout;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.VarHandle;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import org.codejive.miniterm.Terminal;

/**
 * Windows terminal operations using Panama FFI.
 *
 * <p>This class provides terminal operations via direct bindings to Windows Kernel32 console
 * functions.
 */
public final class FfmWindowsTerminal implements Terminal {
    private static final Size UNKNOWN = new Size(0, 0);

    private final Arena arena;
    private final MemorySegment inputHandle;
    private final MemorySegment outputHandle;
    private final MemorySegment screenBufferInfo;
    private final MemorySegment inputRecord;
    private final MemorySegment intBuffer;

    private int savedInputMode;
    private int savedOutputMode;
    private boolean rawModeEnabled;

    // Resize tracking: fillInput() counts resize events, next() reports them.
    private int resizeCount;
    private int seenResizes;
    private boolean resizeReady; // a peek() returned RESIZED; the next read() returns it too
    private Size lastSize;
    private Size reportedSize;
    // ENABLE_WINDOW_INPUT is set on the first read, so querySize() leaves the console mode alone.
    private boolean windowInput;
    // The console lacked ENABLE_WINDOW_INPUT before this terminal set it; clear it on close.
    private boolean clearWindowInput;

    // UTF-8 bytes of key input not yet returned by read()
    private byte[] pendingInput = new byte[16];
    private int pendingInputStart;
    private int pendingInputEnd;
    private char pendingHighSurrogate;

    // Incomplete UTF-8 sequence at the end of the last write(byte[]) call
    private final byte[] pendingOutput = new byte[3];
    private int pendingOutputLength;

    /**
     * Creates a new Windows terminal instance.
     *
     * @throws IOException if the terminal cannot be initialized
     */
    public FfmWindowsTerminal() throws IOException {
        this.arena = Arena.ofShared();

        try {
            inputHandle = Kernel32.openConsole("CONIN$", arena);
            outputHandle = Kernel32.openConsole("CONOUT$", arena);
            screenBufferInfo = arena.allocate(Kernel32.CONSOLE_SCREEN_BUFFER_INFO_LAYOUT);
            inputRecord = arena.allocate(Kernel32.INPUT_RECORD_LAYOUT);
            intBuffer = arena.allocate(ValueLayout.JAVA_INT);
        } catch (IOException | RuntimeException | Error e) {
            arena.close();
            throw e;
        }
    }

    @Override
    public synchronized void enableRawMode() throws IOException {
        if (rawModeEnabled) {
            return;
        }

        // Save original console modes
        if (Kernel32.getConsoleMode(inputHandle, intBuffer) == 0) {
            throw new IOException("Failed to get input console mode");
        }
        savedInputMode = intBuffer.get(ValueLayout.JAVA_INT, 0);

        if (Kernel32.getConsoleMode(outputHandle, intBuffer) == 0) {
            throw new IOException("Failed to get output console mode");
        }
        savedOutputMode = intBuffer.get(ValueLayout.JAVA_INT, 0);

        // Set input mode: disable line input, echo, and processed input; enable VT input
        var newInputMode =
                savedInputMode
                                & ~(Kernel32.ENABLE_LINE_INPUT
                                        | Kernel32.ENABLE_ECHO_INPUT
                                        | Kernel32.ENABLE_PROCESSED_INPUT)
                        | Kernel32.ENABLE_VIRTUAL_TERMINAL_INPUT
                        | Kernel32.ENABLE_WINDOW_INPUT;

        if (Kernel32.setConsoleMode(inputHandle, newInputMode) == 0) {
            throw new IOException(
                    "Failed to set input console mode (error=" + Kernel32.getLastError() + ")");
        }
        rawModeEnabled = true;

        // Set output mode: enable VT processing
        var newOutputMode =
                savedOutputMode
                        | Kernel32.ENABLE_VIRTUAL_TERMINAL_PROCESSING
                        | Kernel32.ENABLE_PROCESSED_OUTPUT;

        if (Kernel32.setConsoleMode(outputHandle, newOutputMode) == 0) {
            IOException failure =
                    new IOException(
                            "Failed to set output console mode (error="
                                    + Kernel32.getLastError()
                                    + ")");
            if (Kernel32.setConsoleMode(inputHandle, savedInputMode) == 0) {
                failure.addSuppressed(new IOException("Failed to restore input console mode"));
            } else {
                rawModeEnabled = false;
            }
            throw failure;
        }
    }

    @Override
    public synchronized void disableRawMode() throws IOException {
        if (!rawModeEnabled) {
            return;
        }

        // Keep resize events on if the first read already asked for them
        int inputMode =
                windowInput ? savedInputMode | Kernel32.ENABLE_WINDOW_INPUT : savedInputMode;
        boolean inputRestored = Kernel32.setConsoleMode(inputHandle, inputMode) != 0;
        boolean outputRestored = Kernel32.setConsoleMode(outputHandle, savedOutputMode) != 0;
        if (!inputRestored || !outputRestored) {
            throw new IOException("Failed to restore Windows console modes");
        }

        rawModeEnabled = false;
    }

    @Override
    public synchronized Size size() {
        var s = currentSize();
        if (reportedSize == null) reportedSize = s;
        return s;
    }

    /** Returns the size of the visible window, or the last known size if it cannot be read. */
    private Size currentSize() { // callers hold the lock
        if (arena.scope().isAlive()
                && Kernel32.getConsoleScreenBufferInfo(outputHandle, screenBufferInfo) != 0) {
            var left = (short) Kernel32.CSBI_WINDOW_LEFT.get(screenBufferInfo, 0L);
            var right = (short) Kernel32.CSBI_WINDOW_RIGHT.get(screenBufferInfo, 0L);
            var top = (short) Kernel32.CSBI_WINDOW_TOP.get(screenBufferInfo, 0L);
            var bottom = (short) Kernel32.CSBI_WINDOW_BOTTOM.get(screenBufferInfo, 0L);
            var cols = right - left + 1;
            var rows = bottom - top + 1;
            if (cols > 0 && rows > 0) {
                lastSize = new Size(cols, rows);
            }
        }
        return lastSize != null ? lastSize : UNKNOWN;
    }

    /** Returns true once for each resize to a size not reported before. */
    private boolean resized() {
        if (resizeCount == seenResizes) return false;
        seenResizes = resizeCount;
        synchronized (this) {
            var s = currentSize();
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

    private int next(int timeoutMs, boolean consume) throws IOException {
        if (!arena.scope().isAlive()) return -1;
        if (resizeReady) {
            resizeReady = !consume;
            return RESIZED;
        }
        if (pendingInputStart == pendingInputEnd) {
            if (fillInput(timeoutMs)) {
                resizeReady = !consume;
                return RESIZED;
            }
            if (pendingInputStart == pendingInputEnd) return -2;
        }
        int b = pendingInput[pendingInputStart] & 0xFF;
        if (consume) pendingInputStart++;
        return b;
    }

    /** Asks the console for resize events, the first time input is read. */
    private synchronized void enableWindowInput() {
        if (windowInput) return;
        windowInput = true;
        if (Kernel32.getConsoleMode(inputHandle, intBuffer) == 0) return;
        int mode = intBuffer.get(ValueLayout.JAVA_INT, 0);
        int original = rawModeEnabled ? savedInputMode : mode;
        if ((mode & Kernel32.ENABLE_WINDOW_INPUT) == 0) {
            Kernel32.setConsoleMode(inputHandle, mode | Kernel32.ENABLE_WINDOW_INPUT);
        }
        clearWindowInput = (original & Kernel32.ENABLE_WINDOW_INPUT) == 0;
    }

    /**
     * Reads console events until a key event yields input bytes or the timeout expires. Key
     * characters arrive as UTF-16 units and are queued as UTF-8 bytes.
     *
     * @return true if no input is waiting and the terminal was resized
     */
    private boolean fillInput(int timeoutMs) throws IOException {
        if (!windowInput) enableWindowInput();
        pendingInputStart = 0;
        pendingInputEnd = 0;
        long deadline = System.nanoTime() + timeoutMs * 1_000_000L;
        while (pendingInputEnd == 0) {
            if (Kernel32.getNumberOfConsoleInputEvents(inputHandle, intBuffer) == 0) {
                throw new RuntimeException("Failed to get number of console input events");
            }
            if (intBuffer.get(ValueLayout.JAVA_INT, 0) == 0) {
                if (resized()) return true;
                int waitMs = timeoutMs;
                if (timeoutMs > 0) {
                    waitMs = (int) Math.max(0, (deadline - System.nanoTime()) / 1_000_000L);
                }
                if (waitMs == 0) {
                    return false; // Non-blocking or timed out, no data
                }
                // A negative timeout is INFINITE (0xFFFFFFFF) for WaitForSingleObject
                var waitResult = Kernel32.waitForSingleObject(inputHandle, waitMs);
                if (waitResult == Kernel32.WAIT_TIMEOUT) {
                    return false;
                }
                if (waitResult == Kernel32.WAIT_FAILED) {
                    throw new RuntimeException(
                            "WaitForSingleObject failed (error=" + Kernel32.getLastError() + ")");
                }
                // WAIT_OBJECT_0: input is available, proceed to read
            }

            if (Kernel32.readConsoleInput(inputHandle, inputRecord, 1, intBuffer) == 0) {
                throw new RuntimeException("Failed to read console input");
            }
            if (intBuffer.get(ValueLayout.JAVA_INT, 0) == 0) {
                continue;
            }

            var eventType = (short) Kernel32.IR_EVENT_TYPE.get(inputRecord, 0L);
            if (eventType == Kernel32.KEY_EVENT) {
                var keyDown = (int) Kernel32.IR_KEY_DOWN.get(inputRecord, 0L);
                var ch = (char) (short) Kernel32.IR_CHAR.get(inputRecord, 0L);
                if (keyDown != 0 && ch != 0) {
                    var repeat =
                            Math.max(
                                    1,
                                    (short) Kernel32.IR_REPEAT_COUNT.get(inputRecord, 0L) & 0xFFFF);
                    if (pendingInput.length < repeat * 6) {
                        pendingInput = new byte[repeat * 6];
                    }
                    for (var k = 0; k < repeat; k++) {
                        queueChar(ch);
                    }
                }
            } else if (eventType == Kernel32.WINDOW_BUFFER_SIZE_EVENT) {
                resizeCount++;
            }
        }
        return false;
    }

    /** Queues a UTF-16 unit as UTF-8 bytes, pairing surrogates across key events. */
    private void queueChar(char c) {
        var high = pendingHighSurrogate;
        pendingHighSurrogate = 0;
        if (Character.isHighSurrogate(c)) {
            if (high != 0) queueCodePoint(0xFFFD);
            pendingHighSurrogate = c;
        } else if (Character.isLowSurrogate(c)) {
            queueCodePoint(high != 0 ? Character.toCodePoint(high, c) : 0xFFFD);
        } else {
            if (high != 0) queueCodePoint(0xFFFD);
            queueCodePoint(c);
        }
    }

    private void queueCodePoint(int cp) {
        var b = pendingInput;
        if (cp < 0x80) {
            b[pendingInputEnd++] = (byte) cp;
        } else if (cp < 0x800) {
            b[pendingInputEnd++] = (byte) (0xC0 | (cp >> 6));
            b[pendingInputEnd++] = (byte) (0x80 | (cp & 0x3F));
        } else if (cp < 0x10000) {
            b[pendingInputEnd++] = (byte) (0xE0 | (cp >> 12));
            b[pendingInputEnd++] = (byte) (0x80 | ((cp >> 6) & 0x3F));
            b[pendingInputEnd++] = (byte) (0x80 | (cp & 0x3F));
        } else {
            b[pendingInputEnd++] = (byte) (0xF0 | (cp >> 18));
            b[pendingInputEnd++] = (byte) (0x80 | ((cp >> 12) & 0x3F));
            b[pendingInputEnd++] = (byte) (0x80 | ((cp >> 6) & 0x3F));
            b[pendingInputEnd++] = (byte) (0x80 | (cp & 0x3F));
        }
    }

    @Override
    public void write(byte[] data) throws IOException {
        write(data, 0, data.length);
    }

    @Override
    public synchronized void write(byte[] buffer, int offset, int length) throws IOException {
        // The console API takes UTF-16, so decode the bytes as UTF-8. An incomplete sequence at
        // the end is kept for the next call, so callers may split their output anywhere.
        var bytes = buffer;
        var start = offset;
        var end = offset + length;
        if (pendingOutputLength > 0) {
            bytes = new byte[pendingOutputLength + length];
            System.arraycopy(pendingOutput, 0, bytes, 0, pendingOutputLength);
            System.arraycopy(buffer, offset, bytes, pendingOutputLength, length);
            start = 0;
            end = bytes.length;
        }
        var tail = incompleteUtf8Tail(bytes, start, end);
        pendingOutputLength = tail;
        System.arraycopy(bytes, end - tail, pendingOutput, 0, tail);
        if (end - tail > start) {
            write(new String(bytes, start, end - tail - start, StandardCharsets.UTF_8));
        }
    }

    /** Returns how many bytes at the end of {@code b[start..end)} form an incomplete sequence. */
    private static int incompleteUtf8Tail(byte[] b, int start, int end) {
        for (var i = 1; i <= 3 && end - i >= start; i++) {
            var c = b[end - i] & 0xFF;
            if ((c & 0xC0) == 0x80) continue; // continuation byte, look further back
            var needed = c >= 0xF0 ? 4 : c >= 0xE0 ? 3 : c >= 0xC0 ? 2 : 1;
            return needed > i ? i : 0;
        }
        return 0;
    }

    @Override
    public void write(String s) throws IOException {
        if (s.isEmpty()) {
            return;
        }

        try (var writeArena = Arena.ofConfined()) {
            var chars = s.toCharArray();
            var buffer = writeArena.allocate(ValueLayout.JAVA_CHAR, chars.length);
            for (var i = 0; i < chars.length; i++) {
                buffer.setAtIndex(ValueLayout.JAVA_CHAR, i, chars[i]);
            }

            var written = writeArena.allocate(ValueLayout.JAVA_INT);
            if (Kernel32.writeConsole(
                            outputHandle, buffer, chars.length, written, MemorySegment.NULL)
                    == 0) {
                throw new IOException("Write failed (error=" + Kernel32.getLastError() + ")");
            }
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
        if (!arena.scope().isAlive()) {
            return;
        }
        try {
            disableRawMode();
        } finally {
            if (clearWindowInput && Kernel32.getConsoleMode(inputHandle, intBuffer) != 0) {
                int mode = intBuffer.get(ValueLayout.JAVA_INT, 0);
                Kernel32.setConsoleMode(inputHandle, mode & ~Kernel32.ENABLE_WINDOW_INPUT);
            }
            arena.close();
            rawModeEnabled = false;
        }
    }
}

final class Kernel32 { // --- Static FFI wrappers ---

    static MemorySegment openConsole(String device, Arena owner) throws IOException {
        try (Arena arguments = Arena.ofConfined()) {
            var name = arguments.allocateFrom(device, StandardCharsets.UTF_16LE);
            var callState = arguments.allocate(CALL_STATE_LAYOUT);
            MemorySegment handle;
            try {
                handle =
                        (MemorySegment)
                                CREATE_FILE.invokeExact(
                                        callState,
                                        name,
                                        GENERIC_READ | GENERIC_WRITE,
                                        FILE_SHARE_READ | FILE_SHARE_WRITE,
                                        MemorySegment.NULL,
                                        OPEN_EXISTING,
                                        0,
                                        MemorySegment.NULL);
            } catch (Throwable t) {
                throw new RuntimeException("CreateFileW failed", t);
            }
            if (handle.address() == INVALID_HANDLE_VALUE) {
                int error = callState.get(ValueLayout.JAVA_INT, LAST_ERROR_OFFSET);
                throw new IOException(
                        "Failed to open Windows console device "
                                + device
                                + " (error="
                                + error
                                + ")");
            }
            return handle.reinterpret(0, owner, Kernel32::closeHandle);
        }
    }

    private static void closeHandle(MemorySegment handle) {
        try {
            int ignored = (int) CLOSE_HANDLE.invokeExact(handle);
        } catch (Throwable t) {
            throw new RuntimeException("CloseHandle failed", t);
        }
    }

    public static int getConsoleMode(MemorySegment handle, MemorySegment modePtr) {
        try {
            return (int) GET_CONSOLE_MODE.invokeExact(handle, modePtr);
        } catch (Throwable t) {
            throw new RuntimeException("GetConsoleMode failed", t);
        }
    }

    public static int setConsoleMode(MemorySegment handle, int mode) {
        try {
            return (int) SET_CONSOLE_MODE.invokeExact(handle, mode);
        } catch (Throwable t) {
            throw new RuntimeException("SetConsoleMode failed", t);
        }
    }

    public static int getConsoleScreenBufferInfo(MemorySegment handle, MemorySegment infoPtr) {
        try {
            return (int) GET_CONSOLE_SCREEN_BUFFER_INFO.invokeExact(handle, infoPtr);
        } catch (Throwable t) {
            throw new RuntimeException("GetConsoleScreenBufferInfo failed", t);
        }
    }

    public static int writeConsole(
            MemorySegment handle,
            MemorySegment buffer,
            int numChars,
            MemorySegment numWritten,
            MemorySegment reserved) {
        try {
            return (int) WRITE_CONSOLE.invokeExact(handle, buffer, numChars, numWritten, reserved);
        } catch (Throwable t) {
            throw new RuntimeException("WriteConsoleW failed", t);
        }
    }

    public static int readConsoleInput(
            MemorySegment handle, MemorySegment buffer, int length, MemorySegment numRead) {
        try {
            return (int) READ_CONSOLE_INPUT.invokeExact(handle, buffer, length, numRead);
        } catch (Throwable t) {
            throw new RuntimeException("ReadConsoleInputW failed", t);
        }
    }

    public static int getNumberOfConsoleInputEvents(MemorySegment handle, MemorySegment numEvents) {
        try {
            return (int) GET_NUMBER_OF_CONSOLE_INPUT_EVENTS.invokeExact(handle, numEvents);
        } catch (Throwable t) {
            throw new RuntimeException("GetNumberOfConsoleInputEvents failed", t);
        }
    }

    public static int getLastError() {
        try {
            return (int) GET_LAST_ERROR.invokeExact();
        } catch (Throwable t) {
            throw new RuntimeException("GetLastError failed", t);
        }
    }

    public static int waitForSingleObject(MemorySegment handle, int timeoutMs) {
        try {
            return (int) WAIT_FOR_SINGLE_OBJECT.invokeExact(handle, timeoutMs);
        } catch (Throwable t) {
            throw new RuntimeException("WaitForSingleObject failed", t);
        }
    }

    // --- Constants ---

    private static final int GENERIC_READ = 0x80000000;
    private static final int GENERIC_WRITE = 0x40000000;
    private static final int FILE_SHARE_READ = 0x00000001;
    private static final int FILE_SHARE_WRITE = 0x00000002;
    private static final int OPEN_EXISTING = 3;
    public static final int ENABLE_PROCESSED_INPUT = 0x0001;
    public static final int ENABLE_LINE_INPUT = 0x0002;
    public static final int ENABLE_ECHO_INPUT = 0x0004;
    public static final int ENABLE_WINDOW_INPUT = 0x0008;
    public static final int ENABLE_VIRTUAL_TERMINAL_INPUT = 0x0200;
    public static final int ENABLE_PROCESSED_OUTPUT = 0x0001;
    public static final int ENABLE_VIRTUAL_TERMINAL_PROCESSING = 0x0004;
    public static final short KEY_EVENT = 0x0001;
    public static final short WINDOW_BUFFER_SIZE_EVENT = 0x0004;
    public static final long INVALID_HANDLE_VALUE = -1L;
    public static final int WAIT_TIMEOUT = 0x00000102;
    public static final int WAIT_FAILED = 0xFFFFFFFF;

    // --- FFI setup ---

    private static final Linker LINKER = Linker.nativeLinker();
    private static final SymbolLookup KERNEL32;

    private static final MemoryLayout CALL_STATE_LAYOUT = Linker.Option.captureStateLayout();
    private static final long LAST_ERROR_OFFSET =
            CALL_STATE_LAYOUT.byteOffset(MemoryLayout.PathElement.groupElement("GetLastError"));

    private static final MethodHandle CREATE_FILE;
    private static final MethodHandle CLOSE_HANDLE;
    private static final MethodHandle GET_CONSOLE_MODE;
    private static final MethodHandle SET_CONSOLE_MODE;
    private static final MethodHandle GET_CONSOLE_SCREEN_BUFFER_INFO;
    private static final MethodHandle WRITE_CONSOLE;
    private static final MethodHandle READ_CONSOLE_INPUT;
    private static final MethodHandle GET_NUMBER_OF_CONSOLE_INPUT_EVENTS;
    private static final MethodHandle GET_LAST_ERROR;
    private static final MethodHandle WAIT_FOR_SINGLE_OBJECT;

    static {
        KERNEL32 = SymbolLookup.libraryLookup("kernel32", Arena.global());

        try {
            CREATE_FILE =
                    LINKER.downcallHandle(
                            KERNEL32.find("CreateFileW").orElseThrow(),
                            FunctionDescriptor.of(
                                    ValueLayout.ADDRESS,
                                    ValueLayout.ADDRESS,
                                    ValueLayout.JAVA_INT,
                                    ValueLayout.JAVA_INT,
                                    ValueLayout.ADDRESS,
                                    ValueLayout.JAVA_INT,
                                    ValueLayout.JAVA_INT,
                                    ValueLayout.ADDRESS),
                            Linker.Option.captureCallState("GetLastError"));

            CLOSE_HANDLE =
                    LINKER.downcallHandle(
                            KERNEL32.find("CloseHandle").orElseThrow(),
                            FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS));

            GET_CONSOLE_MODE =
                    LINKER.downcallHandle(
                            KERNEL32.find("GetConsoleMode").orElseThrow(),
                            FunctionDescriptor.of(
                                    ValueLayout.JAVA_INT,
                                    ValueLayout.ADDRESS,
                                    ValueLayout.ADDRESS));

            SET_CONSOLE_MODE =
                    LINKER.downcallHandle(
                            KERNEL32.find("SetConsoleMode").orElseThrow(),
                            FunctionDescriptor.of(
                                    ValueLayout.JAVA_INT,
                                    ValueLayout.ADDRESS,
                                    ValueLayout.JAVA_INT));

            GET_CONSOLE_SCREEN_BUFFER_INFO =
                    LINKER.downcallHandle(
                            KERNEL32.find("GetConsoleScreenBufferInfo").orElseThrow(),
                            FunctionDescriptor.of(
                                    ValueLayout.JAVA_INT,
                                    ValueLayout.ADDRESS,
                                    ValueLayout.ADDRESS));

            WRITE_CONSOLE =
                    LINKER.downcallHandle(
                            KERNEL32.find("WriteConsoleW").orElseThrow(),
                            FunctionDescriptor.of(
                                    ValueLayout.JAVA_INT,
                                    ValueLayout.ADDRESS,
                                    ValueLayout.ADDRESS,
                                    ValueLayout.JAVA_INT,
                                    ValueLayout.ADDRESS,
                                    ValueLayout.ADDRESS));

            READ_CONSOLE_INPUT =
                    LINKER.downcallHandle(
                            KERNEL32.find("ReadConsoleInputW").orElseThrow(),
                            FunctionDescriptor.of(
                                    ValueLayout.JAVA_INT,
                                    ValueLayout.ADDRESS,
                                    ValueLayout.ADDRESS,
                                    ValueLayout.JAVA_INT,
                                    ValueLayout.ADDRESS));

            GET_NUMBER_OF_CONSOLE_INPUT_EVENTS =
                    LINKER.downcallHandle(
                            KERNEL32.find("GetNumberOfConsoleInputEvents").orElseThrow(),
                            FunctionDescriptor.of(
                                    ValueLayout.JAVA_INT,
                                    ValueLayout.ADDRESS,
                                    ValueLayout.ADDRESS));

            GET_LAST_ERROR =
                    LINKER.downcallHandle(
                            KERNEL32.find("GetLastError").orElseThrow(),
                            FunctionDescriptor.of(ValueLayout.JAVA_INT));

            WAIT_FOR_SINGLE_OBJECT =
                    LINKER.downcallHandle(
                            KERNEL32.find("WaitForSingleObject").orElseThrow(),
                            FunctionDescriptor.of(
                                    ValueLayout.JAVA_INT,
                                    ValueLayout.ADDRESS,
                                    ValueLayout.JAVA_INT));
        } catch (Exception e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    // --- Structure layouts ---

    public static final MemoryLayout COORD_LAYOUT =
            MemoryLayout.structLayout(
                    ValueLayout.JAVA_SHORT.withName("X"), ValueLayout.JAVA_SHORT.withName("Y"));

    public static final MemoryLayout SMALL_RECT_LAYOUT =
            MemoryLayout.structLayout(
                    ValueLayout.JAVA_SHORT.withName("Left"),
                    ValueLayout.JAVA_SHORT.withName("Top"),
                    ValueLayout.JAVA_SHORT.withName("Right"),
                    ValueLayout.JAVA_SHORT.withName("Bottom"));

    public static final MemoryLayout CONSOLE_SCREEN_BUFFER_INFO_LAYOUT =
            MemoryLayout.structLayout(
                    COORD_LAYOUT.withName("dwSize"),
                    COORD_LAYOUT.withName("dwCursorPosition"),
                    ValueLayout.JAVA_SHORT.withName("wAttributes"),
                    SMALL_RECT_LAYOUT.withName("srWindow"),
                    COORD_LAYOUT.withName("dwMaximumWindowSize"));

    public static final MemoryLayout KEY_EVENT_RECORD_LAYOUT =
            MemoryLayout.structLayout(
                    ValueLayout.JAVA_INT.withName("bKeyDown"),
                    ValueLayout.JAVA_SHORT.withName("wRepeatCount"),
                    ValueLayout.JAVA_SHORT.withName("wVirtualKeyCode"),
                    ValueLayout.JAVA_SHORT.withName("wVirtualScanCode"),
                    ValueLayout.JAVA_SHORT.withName("uChar"),
                    ValueLayout.JAVA_INT.withName("dwControlKeyState"));

    public static final MemoryLayout INPUT_RECORD_LAYOUT =
            MemoryLayout.structLayout(
                    ValueLayout.JAVA_SHORT.withName("EventType"),
                    MemoryLayout.paddingLayout(2),
                    KEY_EVENT_RECORD_LAYOUT.withName("Event"));

    public static final VarHandle CSBI_WINDOW_LEFT =
            CONSOLE_SCREEN_BUFFER_INFO_LAYOUT.varHandle(
                    MemoryLayout.PathElement.groupElement("srWindow"),
                    MemoryLayout.PathElement.groupElement("Left"));

    public static final VarHandle CSBI_WINDOW_TOP =
            CONSOLE_SCREEN_BUFFER_INFO_LAYOUT.varHandle(
                    MemoryLayout.PathElement.groupElement("srWindow"),
                    MemoryLayout.PathElement.groupElement("Top"));

    public static final VarHandle CSBI_WINDOW_RIGHT =
            CONSOLE_SCREEN_BUFFER_INFO_LAYOUT.varHandle(
                    MemoryLayout.PathElement.groupElement("srWindow"),
                    MemoryLayout.PathElement.groupElement("Right"));

    public static final VarHandle CSBI_WINDOW_BOTTOM =
            CONSOLE_SCREEN_BUFFER_INFO_LAYOUT.varHandle(
                    MemoryLayout.PathElement.groupElement("srWindow"),
                    MemoryLayout.PathElement.groupElement("Bottom"));

    public static final VarHandle IR_EVENT_TYPE =
            INPUT_RECORD_LAYOUT.varHandle(MemoryLayout.PathElement.groupElement("EventType"));

    public static final VarHandle IR_KEY_DOWN =
            INPUT_RECORD_LAYOUT.varHandle(
                    MemoryLayout.PathElement.groupElement("Event"),
                    MemoryLayout.PathElement.groupElement("bKeyDown"));

    public static final VarHandle IR_REPEAT_COUNT =
            INPUT_RECORD_LAYOUT.varHandle(
                    MemoryLayout.PathElement.groupElement("Event"),
                    MemoryLayout.PathElement.groupElement("wRepeatCount"));

    public static final VarHandle IR_CHAR =
            INPUT_RECORD_LAYOUT.varHandle(
                    MemoryLayout.PathElement.groupElement("Event"),
                    MemoryLayout.PathElement.groupElement("uChar"));
}
