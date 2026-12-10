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
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.OS;

class TerminalIT {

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
            assertThat(stty(tty, "-g")).isEqualTo(saved);
        }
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
