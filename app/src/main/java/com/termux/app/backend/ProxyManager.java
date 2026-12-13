package com.termux.app.backend;

import java.io.File;
import java.io.FileOutputStream;
import java.io.FileWriter;
import java.io.IOException;
import java.io.Writer;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/**
 * Owns the proxy.py child process: spawn (only when its port is closed),
 * health-check by loopback connect, restart from a monitor thread, and
 * bounded proxy.log rotation. Samura's proxy listens on 18080 so it can
 * coexist with stock Termux's own proxy on 8080.
 */
public final class ProxyManager implements SamuraBackend.ProxyPort {

    public interface ProcessFactory {
        ManagedProcess start(List<String> argv, Map<String, String> env, File cwd) throws IOException;
    }

    public static final int PORT = EnvBuilder.SAMURA_PROXY_PORT;
    private static final long DEFAULT_MONITOR_INTERVAL_MS = 60_000L;
    private static final long LOG_ROTATE_BYTES = 1_048_576L;

    private final EnvBuilder envBuilder;
    private final File prefix;
    private final File homeDir;
    private final ProcessFactory factory;
    private final int port;
    private final Object lock = new Object();
    private ManagedProcess child;
    private Thread monitor;
    private volatile boolean monitorRunning;
    private static Writer staticLogWriter;

    public ProxyManager(final EnvBuilder envBuilder, File prefix, final File homeDir) {
        this(envBuilder, prefix, homeDir, new ProcessFactory() {
            @Override
            public ManagedProcess start(List<String> argv, Map<String, String> env, File cwd) throws IOException {
                return ManagedProcess.start(argv, env, cwd,
                    new ManagedProcess.LineListener() {
                        @Override public void onLine(String line) { appendLogLine(homeDir, line); }
                    },
                    new ManagedProcess.LineListener() {
                        @Override public void onLine(String line) { appendLogLine(homeDir, line); }
                    });
            }
        }, PORT);
    }

    public ProxyManager(EnvBuilder envBuilder, File prefix, File homeDir,
                        ProcessFactory factory, int port) {
        this.envBuilder = envBuilder;
        this.prefix = prefix;
        this.homeDir = homeDir;
        this.factory = factory;
        this.port = port;
    }

    public boolean isPortOpen() {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress("127.0.0.1", port), 1000);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    public boolean ensureRunning() {
        synchronized (lock) {
            if (isPortOpen()) return true;
            if (child == null || !child.isAlive()) {
                Map<String, String> env = envBuilder.proxyEnv(envBuilder.baseEnv());
                env.put("PROXY_PORT", String.valueOf(port));
                List<String> argv = Arrays.asList("python3",
                    new File(prefix, "libexec/opencode/proxy.py").getPath());
                try {
                    homeDir.mkdirs();
                    child = factory.start(argv, env, homeDir);
                } catch (IOException e) {
                    return false;
                }
            }
            long deadline = System.currentTimeMillis() + 5000;
            while (System.currentTimeMillis() < deadline) {
                if (isPortOpen()) return true;
                if (!child.isAlive()) {
                    child = null;
                    return false;
                }
                try {
                    Thread.sleep(100);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return isPortOpen();
                }
            }
            return isPortOpen();
        }
    }

    public synchronized void startMonitor() {
        startMonitor(DEFAULT_MONITOR_INTERVAL_MS);
    }

    public synchronized void startMonitor(final long intervalMs) {
        if (monitorRunning) return;
        monitorRunning = true;
        monitor = new Thread(new Runnable() {
            @Override
            public void run() {
                while (monitorRunning) {
                    if (!isPortOpen()) ensureRunning();
                    rotateLog();
                    try {
                        Thread.sleep(intervalMs);
                    } catch (InterruptedException e) {
                        break;
                    }
                }
            }
        }, "samura-proxy-monitor");
        monitor.setDaemon(true);
        monitor.start();
    }

    public void stop() {
        monitorRunning = false;
        if (monitor != null) monitor.interrupt();
        synchronized (lock) {
            if (child != null) {
                child.destroyGracefully(2000);
                child = null;
            }
        }
        synchronized (ProxyManager.class) {
            if (staticLogWriter != null) {
                try { staticLogWriter.close(); } catch (IOException ignored) { }
                staticLogWriter = null;
            }
        }
    }

    private File logFile() {
        return new File(new File(homeDir, "tmp"), "proxy.log");
    }

    private static synchronized void appendLogLine(File homeDir, String line) {
        try {
            if (staticLogWriter == null) {
                File log = new File(new File(homeDir, "tmp"), "proxy.log");
                log.getParentFile().mkdirs();
                staticLogWriter = new FileWriter(log, true);
            }
            staticLogWriter.write(line + "\n");
            staticLogWriter.flush();
        } catch (IOException ignored) {
        }
    }

    private void rotateLog() {
        File log = logFile();
        try {
            if (log.isFile() && log.length() > LOG_ROTATE_BYTES) {
                new FileOutputStream(log, false).close();
            }
        } catch (IOException ignored) {
        }
    }
}
