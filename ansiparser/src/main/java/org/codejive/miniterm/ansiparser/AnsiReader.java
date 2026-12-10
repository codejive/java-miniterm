package org.codejive.miniterm.ansiparser;

import java.io.IOException;

/**
 * Stateful ANSI token reader backed by an {@link IntReader}.
 *
 * <p>Create an instance with {@link #forUtf8(IntReader)} for a UTF-8 byte source such as a
 * terminal, or with the constructor for a source that needs no decoding. Then call {@link #read()}
 * or {@link #read(Appendable)} repeatedly to get tokens.
 */
public final class AnsiReader {

    private final IntReader source;

    /**
     * Creates a new {@code AnsiReader} that reads from {@code source} without decoding.
     *
     * <p>Each value is used as one character, so pass code points, or raw bytes if tokens with
     * non-ASCII text are not needed (for example to read legacy X10 mouse reports). For a terminal
     * or other UTF-8 byte source use {@link #forUtf8(IntReader)} instead.
     *
     * @param source raw character reader; negative values follow the rule in {@link IntReader}
     */
    public AnsiReader(IntReader source) {
        this.source = source;
    }

    /**
     * Creates a new {@code AnsiReader} that decodes UTF-8 bytes from {@code source}, so tokens hold
     * whole characters. This is the usual way to read a terminal:
     *
     * <pre>{@code
     * AnsiReader reader = AnsiReader.forUtf8(() -> terminal.read(1000));
     * }</pre>
     *
     * <p>Decoding works as described for {@link CodepointReader}. Keep one reader per input stream,
     * so a character cut off by a timeout is completed by the next read.
     *
     * @param source byte reader returning 0–255; negative values follow the rule in {@link
     *     IntReader}
     * @return a reader that decodes {@code source} as UTF-8
     */
    public static AnsiReader forUtf8(IntReader source) {
        return new AnsiReader(new CodepointReader(source));
    }

    /**
     * Reads the next token from the supplier and returns it as a {@code String}.
     *
     * @return the token, {@code null} for EOF before any character was read, or an empty string for
     *     a timeout or another signal from the source (use {@link #read(Appendable)} to tell them
     *     apart)
     * @throws IOException if {@code source} throws an {@code IOException}
     */
    public String read() throws IOException {
        return AnsiParser.parse(source);
    }

    /**
     * Reads the next token from the supplier and appends it to {@code appendable}.
     *
     * <p>Delegates to {@link AnsiParser#parse(Appendable, IntReader, int)} after consuming the
     * first character. If the very first value returned by the supplier is negative, this method
     * returns that value immediately without touching {@code appendable}.
     *
     * @param appendable target to which the token is appended
     * @return {@code 0} on success, or the negative value returned by the supplier ({@link
     *     IntReader#EOF}, {@link IntReader#TIMEOUT} or another signal)
     * @throws IOException if {@code appendable} throws an {@code IOException}
     */
    public int read(Appendable appendable) throws IOException {
        return AnsiParser.parse(appendable, source, AnsiParser.MAX_SEQUENCE_LENGTH);
    }
}
