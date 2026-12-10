package org.codejive.miniterm.ansiparser;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class CodepointReaderTest {

    private static final int R = CodepointReader.REPLACEMENT;

    @Test
    void asciiPassesThrough() throws IOException {
        assertThat(readAll(supply('A', 0x1B, '['))).containsExactly('A', 0x1B, '[');
    }

    @Test
    void decodesMultiByteSequences() throws IOException {
        assertThat(readAll(supply(bytes("é€😀")))).containsExactly(0xE9, 0x20AC, 0x1F600);
    }

    @Test
    void passesThroughEofAndTimeout() throws IOException {
        CodepointReader reader = new CodepointReader(supply(-2, 'A'));
        assertThat(reader.read()).isEqualTo(-2);
        assertThat(reader.read()).isEqualTo('A');
        assertThat(reader.read()).isEqualTo(-1);
    }

    @Test
    void timeoutInsideSequenceResumes() throws IOException {
        CodepointReader reader = new CodepointReader(supply(0xE2, 0x82, -2, 0xAC));
        assertThat(reader.read()).isEqualTo(-2);
        assertThat(reader.read()).isEqualTo(0x20AC);
    }

    @Test
    void eofInsideSequenceGivesReplacementThenEof() throws IOException {
        CodepointReader reader = new CodepointReader(supply(0xC3));
        assertThat(reader.read()).isEqualTo(R);
        assertThat(reader.read()).isEqualTo(-1);
    }

    @Test
    void strayContinuationByteIsReplaced() throws IOException {
        assertThat(readAll(supply(0x80, 'A'))).containsExactly(R, 'A');
    }

    @Test
    void truncatedSequenceKeepsFollowingByte() throws IOException {
        // ESC must not be swallowed by the incomplete sequence before it
        assertThat(readAll(supply(0xC3, 0x1B, '['))).containsExactly(R, 0x1B, '[');
    }

    @Test
    void invalidLeadBytesAreReplaced() throws IOException {
        assertThat(readAll(supply(0xC0, 0xF5, 0xFF))).containsExactly(R, R, R);
    }

    @Test
    void overlongAndSurrogateEncodingsAreReplaced() throws IOException {
        // overlong '/' (E0 80 AF) and encoded surrogate U+D800 (ED A0 80)
        assertThat(readAll(supply(0xE0, 0x80, 0xAF, 0xED, 0xA0, 0x80))).containsExactly(R, R);
    }

    @Test
    void worksWithAnsiReader() throws IOException {
        AnsiReader reader =
                new AnsiReader(new CodepointReader(supply(bytes("😀\u001b]0;é\u0007"))));
        assertThat(reader.read()).isEqualTo("😀");
        assertThat(reader.read()).isEqualTo("\u001b]0;é\u0007");
    }

    private static int[] readAll(IntReader source) throws IOException {
        CodepointReader reader = new CodepointReader(source);
        int[] out = new int[64];
        int n = 0;
        int c;
        while ((c = reader.read()) != -1) {
            out[n++] = c;
        }
        return java.util.Arrays.copyOf(out, n);
    }

    private static int[] bytes(String s) {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        int[] out = new int[b.length];
        for (int i = 0; i < b.length; i++) out[i] = b[i] & 0xFF;
        return out;
    }

    private static IntReader supply(int... values) {
        AtomicInteger idx = new AtomicInteger();
        return () -> {
            int i = idx.getAndIncrement();
            return i < values.length ? values[i] : -1;
        };
    }
}
