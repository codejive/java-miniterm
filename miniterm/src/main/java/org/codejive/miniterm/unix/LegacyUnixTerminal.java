package org.codejive.miniterm.unix;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.lang.ProcessBuilder.Redirect;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.codejive.miniterm.Terminal;

/** Unix terminal implementation using {@code /dev/tty} and {@code stty}. */
public final class LegacyUnixTerminal implements Terminal {

    private static final Path TTY = Paths.get("/dev/tty");
    private static final Size UNKNOWN = new Size(0, 0);

    // SIGWINCH is handled once per JVM. The handler counts resizes and wakes every open terminal.
    private static final List<LegacyUnixTerminal> OPEN = new ArrayList<LegacyUnixTerminal>();
    private static volatile int winchCount;
    private static boolean winchRegistered;
    private static volatile boolean winchInstalled;

    private final InputStream input;
    private final OutputStream output;
    private final Charset charset;
    private final LinkedBlockingQueue<Integer> inputQueue = new LinkedBlockingQueue<Integer>();
    private final Thread pumpThread;

    private String savedSettings;
    private boolean rawModeEnabled;
    private volatile boolean closing;
    private int peeked = -2;

    // Size cache, valid while winchCount equals sizeAt. Guarded by sizeLock.
    private final Object sizeLock = new Object();
    private Size lastSize;
    private int sizeAt;
    private Size reportedSize;
    private int seenWinch = winchCount;

    /**
     * Opens the process's controlling terminal.
     *
     * @throws IOException if the controlling terminal cannot be opened
     */
    public LegacyUnixTerminal() throws IOException {
        if (File.separatorChar == '\\') {
            throw new IOException("Use the Windows terminal backend on Windows");
        }
        charset = detectCharset();
        pumpThread = new Thread(this::pump, "LegacyUnixTerminalPump");
        pumpThread.setDaemon(true);

        try {
            input = Files.newInputStream(TTY);
            try {
                output = Files.newOutputStream(TTY, StandardOpenOption.WRITE);
            } catch (IOException | RuntimeException | Error e) {
                try {
                    input.close();
                } catch (IOException closeFailure) {
                    e.addSuppressed(closeFailure);
                }
                throw e;
            }
        } catch (IOException e) {
            throw new IOException("Failed to open controlling terminal " + TTY, e);
        }

        try {
            pumpThread.start();
        } catch (RuntimeException | Error e) {
            try {
                close();
            } catch (IOException closeFailure) {
                e.addSuppressed(closeFailure);
            }
            throw e;
        }

        registerSigwinch(this);
    }

    @Override
    public synchronized void enableRawMode() throws IOException {
        if (closing) throw new IOException("Unix terminal is closed");
        if (rawModeEnabled) return;
        savedSettings = stty("-g").trim();
        // VMIN=1 keeps the input pump blocked until a byte arrives, avoiding a false EOF.
        stty(
                "-brkint", "-icrnl", "-inpck", "-istrip", "-ixon", "cs8", "-echo", "-icanon",
                "-iexten", "-isig", "min", "1", "time", "0");
        rawModeEnabled = true;
    }

    @Override
    public synchronized void disableRawMode() throws IOException {
        if (!rawModeEnabled || savedSettings == null) return;
        stty(savedSettings);
        rawModeEnabled = false;
    }

    @Override
    public Size size() {
        synchronized (sizeLock) {
            Size s = currentSize();
            if (reportedSize == null) reportedSize = s;
            return s;
        }
    }

    /** Returns the cached size, running {@code stty size} if the cache is not valid. */
    private Size currentSize() {
        int gen = winchCount; // read before running stty, so a resize meanwhile invalidates
        if (!closing && (lastSize == null || sizeAt != gen || !winchInstalled)) {
            try {
                // Output is "rows cols"
                String[] parts = stty("size").trim().split("\\s+");
                int rows = Integer.parseInt(parts[0]);
                int cols = Integer.parseInt(parts[1]);
                if (rows > 0 && cols > 0) {
                    lastSize = new Size(cols, rows);
                    sizeAt = gen;
                }
            } catch (IOException | RuntimeException ignore) {
                // Keep the last known size
            }
        }
        return lastSize != null ? lastSize : UNKNOWN;
    }

    /** Returns true once for each resize to a size not reported before. */
    private boolean resized() {
        int count = winchCount;
        if (count == seenWinch) return false;
        seenWinch = count;
        synchronized (sizeLock) {
            Size s = currentSize();
            if (s.equals(reportedSize)) return false;
            reportedSize = s;
            return true;
        }
    }

    @Override
    public int read(int timeoutMs) throws IOException {
        return next(timeoutMs, true);
    }

    @Override
    public int peek(int timeoutMs) throws IOException {
        return next(timeoutMs, false);
    }

    private int next(int timeoutMs, boolean consume) {
        if (closing) return -1;
        int b = peeked;
        if (b == -2) {
            b = take(timeoutMs);
            if (!consume) peeked = b;
        } else if (consume) {
            peeked = -2;
        }
        return b;
    }

    /** Takes the next byte; reports a resize only when no input is waiting. */
    private int take(int timeoutMs) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        try {
            while (true) {
                Integer b = inputQueue.poll();
                if (b == null) {
                    if (resized()) return RESIZED;
                    if (timeoutMs < 0) {
                        b = inputQueue.take();
                    } else {
                        long left = deadline - System.nanoTime();
                        if (left > 0) b = inputQueue.poll(left, TimeUnit.NANOSECONDS);
                        if (b == null) return -2;
                    }
                }
                if (b != RESIZED) return b; // RESIZED in the queue only wakes the reader
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return -2;
        }
    }

    @Override
    public void write(byte[] data) throws IOException {
        write(data, 0, data.length);
    }

    @Override
    public void write(byte[] buffer, int offset, int length) throws IOException {
        output.write(buffer, offset, length);
        output.flush();
    }

    @Override
    public void write(String s) throws IOException {
        write(s.getBytes(charset));
    }

    @Override
    public Charset charset() {
        return charset;
    }

    @Override
    public boolean rawModeEnabled() {
        return rawModeEnabled;
    }

    @Override
    public synchronized void close() throws IOException {
        if (closing) return;
        closing = true;
        synchronized (OPEN) {
            OPEN.remove(this);
        }
        inputQueue.offer(-1);
        pumpThread.interrupt();
        try (InputStream ttyInput = input;
                OutputStream ttyOutput = output) {
            disableRawMode();
        }
    }

    private void pump() {
        try {
            while (!closing) {
                int b;
                try {
                    b = input.read();
                } catch (InterruptedIOException e) {
                    break;
                } catch (IOException e) {
                    if (!closing) {
                        try {
                            inputQueue.put(-1);
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                        }
                    }
                    break;
                }
                if (b == -1) {
                    try {
                        inputQueue.put(-1);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    }
                    break;
                }
                try {
                    inputQueue.put(b);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        } catch (Exception e) {
            // Pump exits silently
        }
    }

    // --- stty helpers ---

    /** Run stty against the controlling terminal and return its output. */
    private String stty(String... args) throws IOException {
        String[] command = new String[args.length + 1];
        command[0] = "stty";
        System.arraycopy(args, 0, command, 1, args.length);
        Process process =
                new ProcessBuilder(command)
                        .redirectInput(Redirect.from(TTY.toFile()))
                        .redirectErrorStream(true)
                        .start();
        try (InputStream stream = process.getInputStream()) {
            ByteArrayOutputStream captured = new ByteArrayOutputStream();
            byte[] buffer = new byte[256];
            int length;
            while ((length = stream.read(buffer)) != -1) {
                captured.write(buffer, 0, length);
            }
            String result = captured.toString();
            if (process.waitFor() != 0) {
                throw new IOException("stty failed on " + TTY + ": " + result.trim());
            }
            return result;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw (IOException) new InterruptedIOException("stty interrupted").initCause(e);
        } finally {
            process.destroy();
        }
    }

    // --- Charset detection ---

    private static Charset detectCharset() {
        String[] vars = {"LC_ALL", "LC_CTYPE", "LANG"};
        for (String var : vars) {
            String value = System.getenv(var);
            if (value != null && !value.isEmpty()) {
                Charset cs = parseCharsetFromLocale(value);
                if (cs != null) return cs;
            }
        }
        return StandardCharsets.UTF_8;
    }

    private static Charset parseCharsetFromLocale(String locale) {
        String upper = locale.toUpperCase();
        if (upper.contains("UTF-8") || upper.contains("UTF8")) {
            return StandardCharsets.UTF_8;
        }
        int dot = locale.indexOf('.');
        if (dot >= 0 && dot < locale.length() - 1) {
            String part = locale.substring(dot + 1);
            int at = part.indexOf('@');
            if (at >= 0) part = part.substring(0, at);
            try {
                return Charset.forName(part);
            } catch (Exception ignore) {
            }
        }
        if ("C".equals(locale) || "POSIX".equals(locale)) {
            return StandardCharsets.UTF_8;
        }
        return null;
    }

    // --- SIGWINCH (resize) support via reflection ---
    // Reflection because sun.misc is not in the --release 8 API. For GraalVM native image, the
    // classes, methods and proxy used here are registered in
    // META-INF/native-image/org.codejive.miniterm/miniterm/reachability-metadata.json.

    private static void registerSigwinch(LegacyUnixTerminal terminal) {
        synchronized (OPEN) {
            OPEN.add(terminal);
            if (winchRegistered) return;
            winchRegistered = true;
        }
        try {
            Class<?> signalClass = Class.forName("sun.misc.Signal");
            Class<?> handlerClass = Class.forName("sun.misc.SignalHandler");
            Object signal = signalClass.getConstructor(String.class).newInstance("WINCH");
            Object handler =
                    java.lang.reflect.Proxy.newProxyInstance(
                            handlerClass.getClassLoader(),
                            new Class<?>[] {handlerClass},
                            (proxy, method, args) -> {
                                if ("handle".equals(method.getName())) {
                                    winchCount++;
                                    synchronized (OPEN) {
                                        for (LegacyUnixTerminal t : OPEN) {
                                            t.inputQueue.offer(RESIZED);
                                        }
                                    }
                                }
                                return null;
                            });
            signalClass
                    .getMethod("handle", signalClass, handlerClass)
                    .invoke(null, signal, handler);
            winchInstalled = true;
        } catch (Exception ignore) {
            // SIGWINCH not available in this JVM: no resize notifications, and no size cache
        }
    }
}
