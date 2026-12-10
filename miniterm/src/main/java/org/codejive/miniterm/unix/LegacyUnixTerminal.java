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
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.codejive.miniterm.Terminal;

/** Unix terminal implementation using {@code /dev/tty} and {@code stty}. */
public final class LegacyUnixTerminal implements Terminal {

    private static final Path TTY = Paths.get("/dev/tty");

    private final InputStream input;
    private final OutputStream output;
    private final Charset charset;
    private final LinkedBlockingQueue<Integer> inputQueue = new LinkedBlockingQueue<Integer>();
    private final Thread pumpThread;

    private String savedSettings;
    private boolean rawModeEnabled;
    private volatile boolean closing;
    private volatile Consumer<Size> resizeHandler;
    private int peekedByte = -2;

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

        registerSigwinch();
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
    public Size size() throws IOException {
        String result = stty("size").trim();
        // Output is "rows cols"
        String[] parts = result.split("\\s+");
        if (parts.length >= 2) {
            try {
                int rows = Integer.parseInt(parts[0]);
                int cols = Integer.parseInt(parts[1]);
                return new Size(cols, rows);
            } catch (NumberFormatException ignore) {
            }
        }
        return new Size(80, 24);
    }

    @Override
    public int read(int timeoutMs) throws IOException {
        if (closing) return -1;
        if (peekedByte != -2) {
            int b = peekedByte;
            peekedByte = -2;
            return b;
        }
        try {
            Integer b;
            if (timeoutMs < 0) {
                b = inputQueue.take();
            } else if (timeoutMs == 0) {
                b = inputQueue.poll();
            } else {
                b = inputQueue.poll(timeoutMs, TimeUnit.MILLISECONDS);
            }
            return b == null ? -2 : b;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return -2;
        }
    }

    @Override
    public int peek(int timeoutMs) throws IOException {
        if (closing) return -1;
        if (peekedByte != -2) return peekedByte;
        int b = read(timeoutMs);
        if (b >= 0) peekedByte = b;
        return b;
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
    public void onResize(Consumer<Size> handler) {
        this.resizeHandler = handler;
    }

    @Override
    public synchronized void close() throws IOException {
        if (closing) return;
        closing = true;
        resizeHandler = null;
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

    private void registerSigwinch() {
        final LegacyUnixTerminal self = this;
        try {
            Class<?> signalClass = Class.forName("sun.misc.Signal");
            Class<?> handlerClass = Class.forName("sun.misc.SignalHandler");
            Object signal = signalClass.getConstructor(String.class).newInstance("WINCH");
            Object handler =
                    java.lang.reflect.Proxy.newProxyInstance(
                            handlerClass.getClassLoader(),
                            new Class<?>[] {handlerClass},
                            new java.lang.reflect.InvocationHandler() {
                                public Object invoke(
                                        Object proxy,
                                        java.lang.reflect.Method method,
                                        Object[] args) {
                                    if ("handle".equals(method.getName())) {
                                        Consumer<Size> h = self.resizeHandler;
                                        if (h != null) {
                                            try {
                                                h.accept(self.size());
                                            } catch (IOException ignore) {
                                            }
                                        }
                                    }
                                    return null;
                                }
                            });
            signalClass
                    .getMethod("handle", signalClass, handlerClass)
                    .invoke(null, signal, handler);
        } catch (Exception ignore) {
            // SIGWINCH not available in this JVM — resize notifications will not fire
        }
    }
}
