package org.codejive.miniterm.ansiparser;

import java.io.IOException;

/**
 * An {@link IntReader} that decodes UTF-8 bytes from another {@code IntReader} into Unicode code
 * points.
 *
 * <p>Wrap a byte source with it to get whole characters instead of bytes:
 *
 * <pre>{@code
 * AnsiReader reader = new AnsiReader(new CodepointReader(() -> terminal.read(1000)));
 * }</pre>
 *
 * <p>Each {@link #read()} returns one code point (0 to 0x10FFFF), or the negative value returned by
 * the source (see {@link IntReader}). Malformed input is returned as U+FFFD (the replacement
 * character). A timeout or other signal in the middle of a multi-byte sequence is returned as is,
 * and the bytes read so far are kept, so the next call continues the same character. EOF in the
 * middle of a sequence returns U+FFFD first.
 *
 * <p>Escape sequences sent by terminals in response to queries are plain ASCII and pass through
 * unchanged. Legacy X10 mouse reports are not UTF-8: coordinates above 95 arrive as single bytes of
 * 0x80 or more and become U+FFFD here. Read those as raw bytes, or use the SGR mouse encoding.
 */
public final class CodepointReader implements IntReader {

    /** The Unicode replacement character, returned for malformed input. */
    public static final int REPLACEMENT = 0xFFFD;

    private final IntReader source;
    private int pushedBack = -1;
    private int codePoint;
    private int needed;
    private int min;

    /**
     * Creates a decoder that reads bytes from {@code source}.
     *
     * @param source byte reader returning 0–255; negative values follow the rule in {@link
     *     IntReader}
     */
    public CodepointReader(IntReader source) {
        this.source = source;
    }

    /**
     * Reads the next code point.
     *
     * @return the code point, {@link #REPLACEMENT} for malformed input, or the negative value
     *     returned by the source
     * @throws IOException if the source throws an {@code IOException}
     */
    @Override
    public int read() throws IOException {
        while (true) {
            int b;
            if (pushedBack >= 0) {
                b = pushedBack;
                pushedBack = -1;
            } else {
                b = source.read();
            }
            if (b < 0) {
                if (b == EOF && needed > 0) {
                    needed = 0;
                    return REPLACEMENT;
                }
                return b;
            }
            if (needed == 0) {
                if (b < 0x80) return b;
                if (b >= 0xC2 && b <= 0xDF) {
                    codePoint = b & 0x1F;
                    needed = 1;
                    min = 0x80;
                } else if (b >= 0xE0 && b <= 0xEF) {
                    codePoint = b & 0x0F;
                    needed = 2;
                    min = 0x800;
                } else if (b >= 0xF0 && b <= 0xF4) {
                    codePoint = b & 0x07;
                    needed = 3;
                    min = 0x10000;
                } else {
                    return REPLACEMENT;
                }
            } else if ((b & 0xC0) != 0x80) {
                // Not a continuation byte: the sequence is truncated; decode this byte next time
                needed = 0;
                pushedBack = b;
                return REPLACEMENT;
            } else {
                codePoint = (codePoint << 6) | (b & 0x3F);
                if (--needed == 0) {
                    if (codePoint < min
                            || codePoint > 0x10FFFF
                            || (codePoint >= 0xD800 && codePoint <= 0xDFFF)) {
                        return REPLACEMENT;
                    }
                    return codePoint;
                }
            }
        }
    }
}
