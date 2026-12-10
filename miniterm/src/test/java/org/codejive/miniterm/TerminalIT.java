/*
 * Copyright TamboUI and miniterm Contributors
 * SPDX-License-Identifier: MIT
 */
package org.codejive.miniterm;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.abort;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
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

    @Test
    void sizeNeverThrowsAndIsStable() throws IOException {
        try (Terminal terminal = Terminal.create()) {
            Terminal.Size size = terminal.size();
            assertThat(size.width).isNotNegative();
            assertThat(size.height).isNotNegative();
            assertThat(terminal.size()).isEqualTo(size);
        }
    }

    @Test
    void unixResizeIsReportedOnceAndUpdatesSize() throws Exception {
        assumeFalse(OS.WINDOWS.isCurrentOs(), "Unix terminal settings only");
        File tty = new File("/dev/tty");
        try (FileInputStream ignored = new FileInputStream(tty)) {
            // Opening the device confirms that this process has a controlling terminal.
        } catch (IOException e) {
            abort("Cannot open /dev/tty: " + e.getMessage());
        }

        String[] saved = stty(tty, "size").trim().split("\\s+");
        int rows = Integer.parseInt(saved[0]);
        int cols = Integer.parseInt(saved[1]);
        assumeTrue(rows > 0 && cols > 0, "The terminal reports no size");
        try (Terminal terminal = Terminal.create()) {
            assertThat(terminal.size()).isEqualTo(new Terminal.Size(cols, rows));

            // The kernel sends SIGWINCH to the terminal's foreground process group.
            stty(tty, "rows", String.valueOf(rows + 1), "cols", String.valueOf(cols + 1));
            int result = terminal.read(2000);
            if (result == -2) {
                abort("The test JVM received no SIGWINCH (not in the foreground process group?)");
            }
            assertThat(result).isEqualTo(Terminal.RESIZED);
            assertThat(terminal.size()).isEqualTo(new Terminal.Size(cols + 1, rows + 1));
            assertThat(terminal.read(200)).as("resize is reported once").isEqualTo(-2);
        } finally {
            stty(tty, "rows", String.valueOf(rows), "cols", String.valueOf(cols));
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

    private static String stty(File tty, String... options)
            throws IOException, InterruptedException {
        List<String> command = new ArrayList<>();
        command.add("stty");
        command.addAll(Arrays.asList(options));
        String option = String.join(" ", options);
        Process process =
                new ProcessBuilder(command).redirectInput(tty).redirectErrorStream(true).start();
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
