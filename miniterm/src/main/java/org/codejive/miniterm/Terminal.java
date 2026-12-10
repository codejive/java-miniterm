/*
 * Copyright TamboUI and miniterm Contributors
 * SPDX-License-Identifier: MIT
 */
package org.codejive.miniterm;

import java.io.IOException;
import java.nio.charset.Charset;
import java.util.function.Consumer;

/**
 * Platform-independent terminal operations interface.
 *
 * <p>This interface abstracts the low-level terminal operations that differ between Unix
 * (Linux/macOS) and Windows platforms.
 */
public interface Terminal extends Appendable, AutoCloseable {

    /**
     * Enables raw input on the terminal.
     *
     * <p>Keys are delivered as they arrive, without echo or line buffering. Ctrl+C (3), Ctrl+Z
     * (26), Ctrl+S (19), Ctrl+Q (17), Ctrl+V (22), Ctrl+\ (28), and Ctrl+O (15) arrive as input
     * bytes. Enter arrives as carriage return ({@code \r}, 13). Ctrl+C no longer stops the process.
     * The application must handle byte 3 itself.
     *
     * <p>Output processing stays as configured, so writing {@code \n} still returns to column 0
     * with normal terminal settings. These device settings also apply to {@code System.in} and
     * {@code System.out} when connected to the same terminal. {@link #disableRawMode()} and {@link
     * #close()} restore the previous settings.
     *
     * <p>On Windows, Ctrl+Break always raises a console control event. Terminal host key bindings,
     * such as Ctrl+V paste or Ctrl+C copy in Windows Terminal, act before the key reaches the
     * console.
     *
     * @throws IOException if raw mode cannot be enabled
     */
    void enableRawMode() throws IOException;

    /**
     * Disables raw mode and restores original terminal attributes.
     *
     * @throws IOException if raw mode cannot be disabled
     */
    void disableRawMode() throws IOException;

    /**
     * Gets the current terminal size.
     *
     * @return the terminal size
     * @throws IOException if the size cannot be determined
     */
    Size size() throws IOException;

    /**
     * Helper function for when the only thing you need is the size of the terminal.
     *
     * @return the terminal size, or null if it cannot be determined
     */
    static Size querySize() {
        try (Terminal term = Terminal.create()) {
            return term.size();
        } catch (IOException e) {
            return null;
        }
    }

    /**
     * Reads a single byte of input from the terminal with timeout.
     *
     * <p>Input is returned as raw bytes, the same on every platform, so a character outside ASCII
     * takes several reads. The bytes are encoded in {@link #charset()}: on Windows always UTF-8, on
     * Unix the terminal's locale encoding (almost always UTF-8). Escape sequences, including
     * responses to terminal queries, are plain ASCII. To read whole characters and escape sequences
     * instead, use the {@code AnsiReader} of the {@code ansiparser} module (or its {@code
     * CodepointReader} for characters only):
     *
     * <pre>{@code
     * AnsiReader reader = AnsiReader.forUtf8(() -> terminal.read(100));
     * }</pre>
     *
     * @param timeoutMs timeout in milliseconds (-1 for infinite, 0 for non-blocking)
     * @return the byte read (0–255), -1 for EOF, or -2 for timeout
     * @throws IOException if reading fails
     */
    int read(int timeoutMs) throws IOException;

    /**
     * Peeks at the next byte of input without consuming it.
     *
     * @param timeoutMs timeout in milliseconds (-1 for infinite, 0 for non-blocking)
     * @return the byte peeked (0–255), -1 for EOF, or -2 for timeout
     * @throws IOException if reading fails
     */
    int peek(int timeoutMs) throws IOException;

    /**
     * Writes data to the terminal.
     *
     * <p>The bytes must be encoded in {@link #charset()}. A multi-byte character may be split
     * across calls.
     *
     * @param data the data to write
     * @throws IOException if writing fails
     */
    void write(byte[] data) throws IOException;

    /**
     * Writes a portion of a byte array to the terminal.
     *
     * <p>This method allows writing from a reusable buffer without creating intermediate byte array
     * copies.
     *
     * @param buffer the byte array containing data
     * @param offset the start offset in the buffer
     * @param length the number of bytes to write
     * @throws IOException if writing fails
     */
    void write(byte[] buffer, int offset, int length) throws IOException;

    /**
     * Writes a string to the terminal.
     *
     * @param s the string to write
     * @throws IOException if writing fails
     */
    void write(String s) throws IOException;

    @Override
    default Appendable append(char c) throws IOException {
        write(new byte[] {(byte) c});
        return this;
    }

    @Override
    default Appendable append(CharSequence csq) throws IOException {
        write(csq.toString());
        return this;
    }

    @Override
    default Appendable append(CharSequence csq, int start, int end) throws IOException {
        write(csq.subSequence(start, end).toString());
        return this;
    }

    /**
     * Returns the charset used for terminal I/O.
     *
     * <p>This is the encoding of the bytes returned by {@link #read(int)} and expected by {@link
     * #write(byte[])}. On Windows it is always UTF-8. On Unix it is taken from the locale.
     *
     * @return the terminal charset
     */
    Charset charset();

    /**
     * Checks if raw mode is currently enabled.
     *
     * @return true if raw mode is enabled
     */
    boolean rawModeEnabled();

    /**
     * Registers a handler to be called when the terminal is resized.
     *
     * @param handler the handler to call on resize, or null to remove
     */
    void onResize(Consumer<Size> handler);

    /**
     * Closes the terminal and releases resources.
     *
     * @throws IOException if closing fails
     */
    @Override
    void close() throws IOException;

    public static class Size {

        public final int height;
        public final int width;

        public Size(int width, int height) {
            this.width = width;
            this.height = height;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (o == null || getClass() != o.getClass()) return false;
            Size size = (Size) o;
            if (height != size.height) return false;
            return width == size.width;
        }

        @Override
        public int hashCode() {
            return 31 * height + width;
        }

        @Override
        public String toString() {
            return width + "x" + height;
        }
    }

    /**
     * Factory method to create a Terminal for the current platform.
     *
     * <p>Strategy:
     *
     * <ol>
     *   <li>Detect OS (windows/unix)
     *   <li>Use legacy implementations (Java 8+): LegacyWindowsTerminal or LegacyUnixTerminal
     *   <li>Can be overridden via system properties:
     *       <ul>
     *         <li>{@code miniterm.terminal.type}: "windows" or "unix"
     *         <li>{@code miniterm.terminal.class}: specific fully-qualified class name, created by
     *             reflection. In a GraalVM native image, the application must register that class's
     *             no-argument constructor for reflection.
     *       </ul>
     * </ol>
     *
     * <p>For FFM-based (Java 22+) implementations, use the {@code miniterm-ffm} artifact instead.
     */
    public static Terminal create() throws IOException {
        String override = System.getProperty("miniterm.terminal.class");
        try {
            if (override != null) {
                return (Terminal) Class.forName(override).getDeclaredConstructor().newInstance();
            }
            String os = System.getProperty("os.name", "").toLowerCase();
            String ostype = os.contains("windows") ? "windows" : "unix";
            String term = System.getProperty("miniterm.terminal.type", ostype);
            return "windows".equals(term)
                    ? new org.codejive.miniterm.windows.LegacyWindowsTerminal()
                    : new org.codejive.miniterm.unix.LegacyUnixTerminal();
        } catch (ReflectiveOperationException | LinkageError e) {
            throw new IOException(
                    "Failed to create terminal for platform: " + System.getProperty("os.name"), e);
        }
    }
}
