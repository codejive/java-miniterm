package org.codejive.miniterm.ansiparser;

import static org.codejive.miniterm.ansiparser.Ansi.ESC;

import java.io.IOException;

/**
 * Compact finite-state-machine ANSI escape sequence parser.
 *
 * <p>Call {@link #parse(IntReader)} with any {@link IntReader} that returns bytes or Unicode code
 * points (e.g. {@code () -> terminal.read(100)}, or a {@link CodepointReader} wrapping it). Values
 * &lt; 0 end the token (see {@link IntReader} for their meaning). Each value is appended to the
 * token as one character; code points above U+FFFF are appended as a surrogate pair. Raw bytes
 * above 0x7F are appended as the character with that value, so pass bytes only if tokens with
 * non-ASCII text are not needed, or decode them with a {@link CodepointReader} first.
 *
 * <p>ANSI sequences recognised:
 *
 * <ul>
 *   <li><b>CSI</b> ({@code ESC [}) – parameter/intermediate bytes followed by a final byte
 *   <li><b>Legacy X10 mouse events</b> ({@code ESC [ M}) – followed by exactly 3 data bytes
 *   <li><b>OSC/DCS/PM/APC/SOS</b> ({@code ESC ] P X ^ _}) – string commands terminated by {@code
 *       BEL} (0x07) or {@code ST} ({@code ESC \})
 *   <li><b>Charset designators</b> ({@code ESC ( ) * + - . /}) – one additional character
 *   <li><b>Simple two-character sequences</b> – any other byte immediately after {@code ESC}
 * </ul>
 *
 * <p>DoS protection: sequences longer than {@link #MAX_SEQUENCE_LENGTH} characters are returned
 * truncated at that limit.
 */
public final class AnsiParser {

    /** Maximum number of characters accumulated before truncating a runaway sequence. */
    public static final int MAX_SEQUENCE_LENGTH = 2048;

    // FSM states
    private static final int S_INIT = 0;
    private static final int S_AFTER_ESC = 1;
    private static final int S_CSI = 2;
    private static final int S_STRING_CMD = 3;
    private static final int S_ESC_IN_STR = 4;
    private static final int S_CHARSET = 5;
    private static final int S_X10_MOUSE_EVENT = 6;

    /** Number of characters following the {@code M} in a legacy X10 mouse event (b, x, y). */
    private static final int X10_MOUSE_DATA_LENGTH = 3;

    private AnsiParser() {}

    /**
     * Reads the next token from {@code source}.
     *
     * <p>If the first value supplied is not {@code ESC} (0x1B), it is returned immediately as a
     * single-character {@code String}. Otherwise, the FSM consumes values until the end of the
     * escape sequence is determined and returns the full sequence.
     *
     * @param source raw character reader; negative values follow the rule in {@link IntReader}
     * @return the token as a {@code String}, {@code null} for EOF before any character was read, or
     *     an empty string for a timeout or another signal from the source
     * @throws IOException if {@code source} throws an {@code IOException}
     */
    public static String parse(IntReader source) throws IOException {
        StringBuilder sb = new StringBuilder();
        int result = parse(sb, source, MAX_SEQUENCE_LENGTH);
        if (result == -1) {
            return sb.length() > 0 ? sb.toString() : null;
        } else {
            return sb.toString();
        }
    }

    /**
     * Reads the next token from {@code source}.
     *
     * <p>If the first value supplied is not {@code ESC} (0x1B), it is returned immediately as a
     * single-character {@code String}. Otherwise, the FSM consumes values until the end of the
     * escape sequence is determined and returns the full sequence.
     *
     * @param appendable where the token is accumulated
     * @param source raw character reader; negative values follow the rule in {@link IntReader}
     * @param maxLength maximum number of characters to accumulate before truncating
     * @return {@code 0} on success, or the negative value returned by the supplier ({@link
     *     IntReader#EOF}, {@link IntReader#TIMEOUT} or another signal)
     * @throws IOException if {@code appendable} or {@code source} throws an {@code IOException}
     */
    public static int parse(Appendable appendable, IntReader source, int maxLength)
            throws IOException {
        int state = S_INIT;
        int len = 0;
        int remaining = 0;
        while (len < maxLength) {
            int ch = source.read();
            if (ch < 0) {
                return ch;
            }
            if (ch > 0xFFFF) {
                // Supplementary code point (e.g. from CodepointReader): append as a surrogate pair
                appendable.append(Character.highSurrogate(ch));
                appendable.append(Character.lowSurrogate(ch));
            } else {
                appendable.append((char) ch);
            }
            len++;

            switch (state) {
                case S_INIT:
                    if (ch != ESC) return 0;
                    state = S_AFTER_ESC;
                    break;

                case S_AFTER_ESC:
                    if (ch == '[') {
                        state = S_CSI;
                        break;
                    }
                    if ("]PX^_".indexOf(ch) >= 0) {
                        state = S_STRING_CMD;
                        break;
                    }
                    if ("()*+-./".indexOf(ch) >= 0) {
                        state = S_CHARSET;
                        break;
                    }
                    return 0; // simple two-char ESC sequence

                case S_CSI:
                    if (len == 3 && ch == 'M') {
                        // legacy X10 mouse event: ESC [ M <b> <x> <y>
                        state = S_X10_MOUSE_EVENT;
                        remaining = X10_MOUSE_DATA_LENGTH;
                        break;
                    }
                    // final byte: 0x40–0x7E → sequence complete
                    if (ch >= 0x40 && ch <= 0x7E) return 0;
                    // valid parameter/intermediate bytes: 0x20–0x3F → keep reading
                    // anything else (control codes, DEL, high bytes) → abort
                    if (ch < 0x20 || ch > 0x3F) return 0;
                    break;

                case S_STRING_CMD:
                    if (ch == 0x07) return 0; // BEL terminates OSC
                    if (ch == ESC) state = S_ESC_IN_STR;
                    break;

                case S_ESC_IN_STR:
                    // ST = ESC \ → sequence complete; anything else → back to string body
                    if (ch == '\\') return 0;
                    state = S_STRING_CMD;
                    break;

                case S_CHARSET:
                    return 0; // one designator char consumed

                case S_X10_MOUSE_EVENT:
                    remaining--;
                    if (remaining <= 0) return 0; // <b> <x> <y> all consumed
                    break;
            }
        }

        // DoS guard: return whatever was accumulated up to the limit
        return 0;
    }
}
