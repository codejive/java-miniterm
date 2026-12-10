/*
 * Copyright TamboUI and miniterm Contributors
 * SPDX-License-Identifier: MIT
 */
package org.codejive.miniterm;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.abort;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.OS;

class TerminalIT {

    /** macOS {@code c_lflag} bit: retype pending input at the next read. */
    private static final long MACOS_PENDIN = 0x20000000L;

    @Test
    void terminalCanBeCreatedAndClosed() throws IOException {
        Terminal terminal = Terminal.create();
        try {
            assertThat(terminal).isNotNull();
            assertThat(terminal.charset()).isNotNull();
            assertThat(terminal.rawModeEnabled()).isFalse();
        } finally {
            terminal.close();
        }
    }

    @Test
    void unixRawModePreservesOutputProcessingAndRestoresSettings() throws Exception {
        assumeFalse(OS.WINDOWS.isCurrentOs(), "Unix terminal settings only");
        File tty = new File("/dev/tty");
        try (FileInputStream ignored = new FileInputStream(tty)) {
            // Opening the device confirms that this process has a controlling terminal.
        } catch (IOException e) {
            abort("Cannot open /dev/tty: " + e.getMessage());
        }

        String saved = stty(tty, "-g");
        try (Terminal terminal = Terminal.create()) {
            terminal.enableRawMode();

            assertThat(stty(tty, "-a").split("[\\s;]+"))
                    .contains("-isig", "-iexten", "-ixon", "-icrnl", "-icanon", "-echo", "opost")
                    .doesNotContain("-opost");

            terminal.disableRawMode();
            assertThat(withoutPendin(stty(tty, "-g"))).isEqualTo(withoutPendin(saved));
        }
    }

    /**
     * Clears PENDIN from a macOS {@code stty -g} string. The kernel sets this status flag itself
     * when canonical mode is turned back on, so restored settings can differ only by this bit.
     * Linux's {@code stty -g} format has no {@code lflag=} field and is returned unchanged.
     */
    private static String withoutPendin(String settings) {
        Matcher m = Pattern.compile("(:lflag=)([0-9a-f]+)").matcher(settings);
        if (!m.find()) {
            return settings;
        }
        long lflag = Long.parseLong(m.group(2), 16) & ~MACOS_PENDIN;
        return settings.substring(0, m.start(2))
                + Long.toHexString(lflag)
                + settings.substring(m.end(2));
    }

    private static String stty(File tty, String option) throws IOException, InterruptedException {
        Process process =
                new ProcessBuilder("stty", option)
                        .redirectInput(tty)
                        .redirectErrorStream(true)
                        .start();
        try (BufferedReader reader =
                new BufferedReader(
                        new InputStreamReader(
                                process.getInputStream(), StandardCharsets.US_ASCII))) {
            String output = reader.lines().collect(Collectors.joining("\n"));
            assertThat(process.waitFor()).as("stty %s: %s", option, output).isZero();
            return output;
        } finally {
            process.destroy();
        }
    }
}
