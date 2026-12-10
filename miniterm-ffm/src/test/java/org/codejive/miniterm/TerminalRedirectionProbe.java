/*
 * Copyright TamboUI and miniterm Contributors
 * SPDX-License-Identifier: MIT
 */
package org.codejive.miniterm;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

/** Child JVM for the PTY regression test in src/test/python. */
public final class TerminalRedirectionProbe {
    public static void main(String[] args) throws Exception {
        if (args.length > 0 && args[0].equals("detached")) {
            try (Terminal terminal = Terminal.create()) {
                throw new AssertionError("Created a terminal without a controlling TTY");
            } catch (IOException expected) {
                var size = Terminal.querySize();
                check(
                        size.width == 0 && size.height == 0,
                        "Unexpected terminal size without a TTY: " + size);
            }
            return;
        }

        var stdin = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        check("redirected input".equals(stdin.readLine()), "Application stdin was not redirected");
        Terminal terminal = Terminal.create();
        try (terminal) {
            var size = terminal.size();
            check(size.width == 97 && size.height == 31, "Wrong PTY size: " + size);
            terminal.enableRawMode();
            check(terminal.read(0) == -2, "Empty non-blocking read did not return -2");
            long start = System.nanoTime();
            check(terminal.read(150) == -2, "Empty timed read did not return -2");
            check(
                    System.nanoTime() - start >= TimeUnit.MILLISECONDS.toNanos(100),
                    "Timed read returned immediately");

            terminal.write("TTY string\n");
            byte[] bytes = "[TTY bytes]".getBytes(StandardCharsets.UTF_8);
            terminal.write(bytes, 1, bytes.length - 2);
            terminal.write("\nREADY\n");
            check(terminal.peek(4000) == 'q', "Timed peek did not receive the PTY byte");
            check(terminal.peek(0) == 'q', "Peek consumed the PTY byte");
            check(terminal.read(0) == 'q', "Read did not return the peeked byte");
            terminal.write("WAITING\n");
            check(terminal.read(-1) == 'x', "Blocking read did not receive the PTY byte");
        }
        terminal.close();

        System.out.println("redirected output");
        // Hold the session open while the parent checks the restored terminal settings.
        Files.createFile(Path.of("closed"));
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!Files.exists(Path.of("checked")) && System.nanoTime() - deadline < 0) {
            Thread.sleep(10);
        }
        check(Files.exists(Path.of("checked")), "PTY driver did not acknowledge close");
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
