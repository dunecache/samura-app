package com.termux.app.backend;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * A plain (non-PTY) child process with piped stdio and line listeners.
 * This is the backend's only execution primitive.
 */
public final class ManagedProcess {

    public interface LineListener {
        void onLine(String line);
    }

    private final Process process;
    private final Object writeLock = new Object();

    private ManagedProcess(Process process, LineListener outListener, LineListener errListener) {
        this.process = process;
        startReader(process.getInputStream(), outListener, "samura-out");
        startReader(process.getErrorStream(), errListener, "samura-err");
    }

    public static ManagedProcess start(List<String> argv, Map<String, String> env, File cwd,
                                       LineListener outListener, LineListener errListener)
        throws IOException {
        ProcessBuilder pb = new ProcessBuilder(argv);
        if (cwd != null) pb.directory(cwd);
        if (env != null) {
            pb.environment().clear();
            pb.environment().putAll(env);
        }
        return new ManagedProcess(pb.start(), outListener, errListener);
    }

    /**
     * Starts a process whose stdout is left attached for the caller to read
     * (e.g. ACP transport). Only stderr gets a line listener thread.
     */
    public static ManagedProcess startAttached(List<String> argv, Map<String, String> env, File cwd,
                                               LineListener errListener) throws IOException {
        ProcessBuilder pb = new ProcessBuilder(argv);
        if (cwd != null) pb.directory(cwd);
        if (env != null) {
            pb.environment().clear();
            pb.environment().putAll(env);
        }
        return new ManagedProcess(pb.start(), null, errListener);
    }

    public OutputStream stdin() {
        return process.getOutputStream();
    }

    public java.io.InputStream stdout() {
        return process.getInputStream();
    }

    public void writeLine(String line) throws IOException {
        synchronized (writeLock) {
            if (!process.isAlive()) throw new IOException("process exited");
            OutputStream out = process.getOutputStream();
            out.write((line + "\n").getBytes(StandardCharsets.UTF_8));
            out.flush();
        }
    }

    public boolean isAlive() {
        return process.isAlive();
    }

    public int waitFor(long timeoutMs) throws InterruptedException {
        return process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            ? process.exitValue() : -1;
    }

    public void destroyGracefully(long timeoutMs) {
        if (!process.isAlive()) return;
        process.destroy();
        try {
            if (!process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
                process.destroyForcibly();
                process.waitFor(2000, TimeUnit.MILLISECONDS);
            }
        } catch (InterruptedException e) {
            process.destroyForcibly();
            Thread.currentThread().interrupt();
        }
    }

    private void startReader(final java.io.InputStream in, final LineListener listener, String name) {
        if (listener == null) return;
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                try (BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = r.readLine()) != null) {
                        try {
                            listener.onLine(line);
                        } catch (RuntimeException ignored) {
                            // A throwing listener must never kill the reader.
                        }
                    }
                } catch (IOException ignored) {
                }
            }
        }, name);
        t.setDaemon(true);
        t.start();
    }
}
