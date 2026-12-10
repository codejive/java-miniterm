package org.codejive.miniterm.ansiparser;

import java.io.IOException;

/**
 * A functional interface for reading a single integer value, allowing checked {@link IOException}
 * to be thrown.
 *
 * <p>The values follow one rule:
 *
 * <ul>
 *   <li>Values {@code >= 0} are data (bytes or code points).
 *   <li>{@link #EOF} ({@code -1}) and {@link #TIMEOUT} ({@code -2}) are the only negative values
 *       with a defined meaning.
 *   <li>Any other negative value is a signal from the source, such as {@code Terminal.RESIZED}
 *       ({@code -3}) in {@code miniterm}. Readers that wrap another reader pass it up unchanged.
 *       Code that doesn't understand it skips it and keeps reading.
 * </ul>
 *
 * <p>This is equivalent to {@link java.util.function.IntSupplier} but permits I/O exceptions,
 * making it suitable for use with sources like terminal readers:
 *
 * <pre>{@code
 * AnsiReader.forUtf8(() -> terminal.read(1000))
 * }</pre>
 *
 * <p>Any {@link java.util.function.IntSupplier} is compatible via method reference:
 *
 * <pre>{@code
 * IntSupplier supplier = ...;
 * new AnsiReader(supplier::getAsInt)
 * }</pre>
 */
@FunctionalInterface
public interface IntReader {

    /** End of input: no more values will follow. */
    int EOF = -1;

    /** No value arrived within the time the source allows for one read. */
    int TIMEOUT = -2;

    /**
     * Reads and returns a single integer value.
     *
     * @return the value: data ({@code >= 0}), {@link #EOF}, {@link #TIMEOUT}, or another negative
     *     value as a signal from the source
     * @throws IOException if an I/O error occurs
     */
    int read() throws IOException;
}
