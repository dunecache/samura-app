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
import java.util.function.IntSupplier;
import java.util.function.Predicate;

/**
 * Owns the proxy.py child process on port 18080: spawn only when the port
 * is closed, never adopt a foreign listener (a stale samura proxy is
 * swept by exact cmdline first; anything else still listening is alien
 * and reported as failure), destroy-and-respawn a wedged child that is
 * alive but not listening, and restart from a monitor thread.
 */
public final class ProxyManager implements SamuraBackend.ProxyPort {

    public interface ProcessFactory {
        ManagedProcess start(List<String> argv, Map<String, String> env, File cwd) throws IOException;
    }

    public static final int PORT = EnvBuilder.SAMURA_PROXY_PORT;
    private static final long DEFAULT_MONITOR_INTERVAL_MS = 60_000L;
    private static final long LOG_ROTATE_BYTES = 1_048_576L;
    private static final long SPAWN_WAIT_MS = 5000L;

    private final EnvBuilder envBuilder;
    private final File prefix;
    private final File homeDir;
    private final ProcessFactory factory;
    private final int port;
    private final IntSupplier pidSupplier;
    private final Object lock = new Object();
    private ManagedProcess child;
    private Thread monitor;
    private volatile boolean monitorRunning;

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
        }, PORT, new IntSupplier() {
            @Override public int getAsInt() { return android.os.Process.myPid(); }
        });
    }

    public ProxyManager(EnvBuilder envBuilder, File prefix, File homeDir,
                        ProcessFactory factory, int port, IntSupplier pidSupplier) {
        this.envBuilder = envBuilder;
        this.prefix = prefix;
        this.homeDir = homeDir;
        this.factory = factory;
        this.port = port;
        this.pidSupplier = pidSupplier;
    }

    @Override
    public boolean isPortOpen() {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress("127.0.0.1", port), 1000);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    @Override
    public boolean ensureRunning() {
        synchronized (lock) {
            if (isPortOpen()) {
                if (child != null && child.isAlive()) return true;
                // Listener we do not own: kill stale samura proxies by exact
                // cmdline, then re-check. Still open afterwards = alien.
                sweepStaleProxy();
                if (isPortOpen()) return false;
            }
            for (int attempt = 0; attempt < 2; attempt++) {
                if (child != null && child.isAlive()) {
                    if (waitForPort(SPAWN_WAIT_MS)) return true;
                    child.destroyGracefully(1000); // wedged: alive but not listening
                    child = null;
                    continue;
                }
                child = null;
                if (!spawnOnce()) return false;
                if (waitForPort(SPAWN_WAIT_MS)) return true;
                if (child != null && child.isAlive()) {
                    child.destroyGracefully(1000); // wedged first spawn: respawn
                    child = null;
                }
                // died during wait: loop respawns
            }
            return isPortOpen() && child != null && child.isAlive();
        }
    }

    private boolean spawnOnce() {
        Map<String, String> env = envBuilder.proxyEnv(envBuilder.baseEnv());
        env.put("PROXY_PORT", String.valueOf(port));
        List<String> argv = Arrays.asList("python3",
            new File(prefix, "libexec/opencode/proxy.py").getPath());
        try {
            homeDir.mkdirs();
            child = factory.start(argv, env, homeDir);
            return true;
        } catch (IOException e) {
            child = null;
            return false;
        }
    }

    private boolean waitForPort(long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (isPortOpen()) return true;
            if (child != null && !child.isAlive()) return false;
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return isPortOpen();
            }
        }
        return isPortOpen();
    }

    private void sweepStaleProxy() {
        final String libexec = new File(prefix, "libexec/opencode").getPath();
        StartupSweep.sweepMatching(new File("/proc"), pidSupplier.getAsInt(),
            new Predicate<String>() {
                @Override public boolean test(String cmdline) {
                    return StartupSweep.isSamuraCmdline(cmdline, libexec)
                        && cmdline.contains("/proxy.py");
                }
            });
    }

    @Override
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

    @Override
    public void stop() {
        monitorRunning = false;
        if (monitor != null) monitor.interrupt();
        synchronized (lock) {
            if (child != null) {
                child.destroyGracefully(2000);
                child = null;
            }
        }
    }

    private File logFile() {
        return new File(new File(homeDir, "tmp"), "proxy.log");
    }

    private static synchronized void appendLogLine(File homeDir, String line) {
        try {
            File dir = new File(homeDir, "tmp");
            dir.mkdirs();
            File log = new File(dir, "proxy.log");
            if (log.isFile() && log.length() > LOG_ROTATE_BYTES) {
                new FileOutputStream(log, false).close();
            }
            Writer w = new FileWriter(log, true);
            w.write(line + "\n");
            w.close();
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
