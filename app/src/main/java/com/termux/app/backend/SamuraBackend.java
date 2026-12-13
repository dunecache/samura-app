package com.termux.app.backend;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.io.Writer;
import java.util.Arrays;
import java.util.List;
import java.util.function.Consumer;

/**
 * Composition root for the Samura backend: startup sweep, bootstrap
 * second stage, proxy, and exactly one service-owned `opencode acp`
 * process (restarted by a watcher when it dies). This is the surface a
 * future UI drives; it knows nothing about Views or terminals.
 */
public final class SamuraBackend {

    public interface ProxyPort {
        boolean ensureRunning();
        void startMonitor();
        void stop();
        boolean isPortOpen();
    }

    public interface AcpHandle {
        AcpClient client();
        boolean isAlive();
        void destroy();
    }

    public interface AcpHandleFactory {
        AcpHandle spawn(BackendListener listener) throws Exception;
    }

    private final ProxyPort proxy;
    private final AcpHandleFactory acpFactory;
    private final SessionRegistry registry;
    private static final BackendListener NOOP_LISTENER = new BackendListener() {
        @Override public void onStatus(String status) { }
        @Override public void onUpdate(JSONObject params) { }
        @Override public void onPermissionRequest(String requestId, String sessionId,
                                                  JSONArray options, JSONObject raw) { }
    };

    private final Runnable startupSweep;
    private final Runnable respawnSweep;
    private final Runnable secondStageRunner;
    private final File homeDir;
    private final BackendListener listener;
    private final long pollIntervalMs;
    private final Object lock = new Object();

    private volatile boolean running;
    private volatile AcpHandle handle;
    private volatile long nextRetryAtMs;
    private long restartDelayMs;
    private Thread watcher;

    public SamuraBackend(ProxyPort proxy, AcpHandleFactory acpFactory, SessionRegistry registry,
                         Runnable startupSweep, Runnable respawnSweep, Runnable secondStageRunner,
                         File homeDir, BackendListener listener, long pollIntervalMs) {
        this.proxy = proxy;
        this.acpFactory = acpFactory;
        this.registry = registry;
        this.startupSweep = startupSweep;
        this.respawnSweep = respawnSweep;
        this.secondStageRunner = secondStageRunner;
        this.homeDir = homeDir;
        this.listener = listener == null ? NOOP_LISTENER : listener;
        this.pollIntervalMs = pollIntervalMs;
        this.restartDelayMs = pollIntervalMs;
    }

    /** Production wiring (Android paths/processes). */
    public static SamuraBackend create(final EnvBuilder envBuilder, final File prefix,
                                       final File homeDir, BackendListener listener,
                                       SessionRegistry registry) {
        ProxyManager proxy = new ProxyManager(envBuilder, prefix, homeDir);
        Runnable sweep = new Runnable() {
            @Override public void run() {
                StartupSweep.sweep(new File("/proc"),
                    new File(prefix, "libexec/opencode").getPath(),
                    android.os.Process.myPid());
            }
        };
        Runnable secondStage = new Runnable() {
            @Override public void run() {
                runSecondStageIfPresent(envBuilder, prefix, homeDir);
            }
        };
        AcpHandleFactory factory = new AcpHandleFactory() {
            @Override public AcpHandle spawn(BackendListener l) throws Exception {
                return new RealAcpHandle(envBuilder, prefix, homeDir, l);
            }
        };
        Runnable respawnSweep = new Runnable() {
            @Override public void run() {
                final String libexec = new File(prefix, "libexec/opencode").getPath();
                StartupSweep.sweepMatching(new File("/proc"), android.os.Process.myPid(),
                    new java.util.function.Predicate<String>() {
                        @Override public boolean test(String cmdline) {
                            return cmdline.contains("opencode-v2-musl.bin")
                                && StartupSweep.isSamuraCmdline(cmdline, libexec);
                        }
                    });
            }
        };
        return new SamuraBackend(proxy, factory, registry, sweep, respawnSweep, secondStage,
            homeDir, listener, 1000);
    }

    public void start() {
        synchronized (lock) {
            if (running) return;
            running = true;
        }
        try {
            startupSweep.run();
            secondStageRunner.run();
            if (!proxy.ensureRunning()) {
                listener.onStatus("proxy not running: port 18080 unavailable");
            }
            proxy.startMonitor();
            spawnAndInitialize();
            startWatcher();
        } catch (RuntimeException e) {
            synchronized (lock) {
                running = false;
            }
            throw e;
        }
    }

    public void stop() {
        synchronized (lock) {
            running = false;
        }
        if (watcher != null) watcher.interrupt();
        AcpHandle h = handle;
        handle = null;
        if (h != null) h.destroy();
        proxy.stop();
        listener.onStatus("backend stopped");
    }

    public List<SessionRegistry.SessionInfo> getSessions() {
        return registry.list();
    }

    public String getActiveSessionId() {
        return registry.getActiveId();
    }

    public void newSession(String cwd) {
        AcpHandle h = handle;
        if (h == null || !h.isAlive()) {
            listener.onStatus("acp not running");
            return;
        }
        createNewSession(h, cwd);
    }

    public void loadSession(final String sessionId) {
        final AcpHandle h = handle;
        if (h == null || !h.isAlive()) {
            listener.onStatus("acp not running");
            return;
        }
        SessionRegistry.SessionInfo info = registry.get(sessionId);
        String cwd = info != null && info.cwd != null ? info.cwd : homeDir.getPath();
        h.client().loadSession(sessionId, cwd, new Consumer<JSONObject>() {
            @Override public void accept(JSONObject r) {
                synchronized (lock) {
                    registry.setActive(sessionId);
                    registry.save();
                }
            }
        }, errorConsumer("session/load failed: "));
    }

    public void sendPrompt(String sessionId, String text) {
        AcpHandle h = handle;
        if (h == null || !h.isAlive()) {
            listener.onStatus("acp not running");
            return;
        }
        h.client().prompt(sessionId, text, new Consumer<JSONObject>() {
            @Override public void accept(JSONObject r) { }
        }, errorConsumer("prompt error: "));
    }

    public void cancelPrompt(String sessionId) {
        AcpHandle h = handle;
        if (h != null) h.client().cancelSession(sessionId);
    }

    public void answerPermission(String requestId, String optionId) {
        AcpHandle h = handle;
        if (h != null) h.client().answerPermission(requestId, optionId);
    }

    private Consumer<JSONObject> errorConsumer(final String prefix) {
        return new Consumer<JSONObject>() {
            @Override public void accept(JSONObject error) {
                listener.onStatus(prefix + error.optString("message", error.toString()));
            }
        };
    }

    private void spawnAndInitialize() {
        final AcpHandle h;
        try {
            h = acpFactory.spawn(listener);
        } catch (Exception e) {
            listener.onStatus("acp spawn failed: " + e.getMessage());
            scheduleRetry();
            return;
        }
        synchronized (lock) {
            if (!running) {
                h.destroy();
                return;
            }
            handle = h;
        }
        h.client().initialize(new Consumer<JSONObject>() {
            @Override public void accept(JSONObject r) {
                synchronized (lock) {
                    restartDelayMs = pollIntervalMs;
                    nextRetryAtMs = 0;
                }
                loadOrNew(h);
                listener.onStatus("acp ready");
            }
        }, new Consumer<JSONObject>() {
            @Override public void accept(JSONObject error) {
                listener.onStatus("acp initialize failed: "
                    + error.optString("message", error.toString()));
                synchronized (lock) {
                    if (handle == h) handle = null;
                }
                h.destroy();
                scheduleRetry();
            }
        });
    }

    private void scheduleRetry() {
        synchronized (lock) {
            nextRetryAtMs = System.currentTimeMillis() + restartDelayMs;
            restartDelayMs = Math.min(restartDelayMs * 2, 30000L);
        }
    }

    private void loadOrNew(final AcpHandle h) {
        String active = registry.getActiveId();
        SessionRegistry.SessionInfo info = active == null ? null : registry.get(active);
        if (info != null) {
            h.client().loadSession(active, info.cwd, new Consumer<JSONObject>() {
                @Override public void accept(JSONObject r) { }
            }, new Consumer<JSONObject>() {
                @Override public void accept(JSONObject e) {
                    createNewSession(h, homeDir.getPath());
                }
            });
        } else {
            createNewSession(h, homeDir.getPath());
        }
    }

    private void createNewSession(final AcpHandle h, final String cwd) {
        h.client().newSession(cwd, new Consumer<String>() {
            @Override public void accept(String sessionId) {
                synchronized (lock) {
                    if (handle != h) return;
                    registry.put(new SessionRegistry.SessionInfo(sessionId, cwd, null));
                    registry.setActive(sessionId);
                    registry.save();
                }
            }
        }, errorConsumer("session/new failed: "));
    }

    private void startWatcher() {
        watcher = new Thread(new Runnable() {
            @Override
            public void run() {
                while (running) {
                    try {
                        Thread.sleep(pollIntervalMs);
                    } catch (InterruptedException e) {
                        break;
                    }
                    AcpHandle h = handle;
                    if (running && (h == null || !h.isAlive())) {
                        if (System.currentTimeMillis() < nextRetryAtMs) continue;
                        synchronized (lock) {
                            if (handle == h) handle = null;
                        }
                        respawnSweep.run();
                        spawnAndInitialize();
                    }
                }
            }
        }, "samura-acp-watcher");
        watcher.setDaemon(true);
        watcher.start();
    }

    private static void runSecondStageIfPresent(EnvBuilder envBuilder, File prefix, File homeDir) {
        File script = new File(prefix, "etc/profile.d/01-termux-bootstrap-second-stage-fallback.sh");
        if (!script.isFile()) return;
        try {
            ManagedProcess p = ManagedProcess.start(
                Arrays.asList(new File(prefix, "bin/sh").getPath(), script.getPath()),
                envBuilder.bionicEnv(envBuilder.baseEnv()), homeDir,
                new ManagedProcess.LineListener() {
                    @Override public void onLine(String line) { appendLine(homeDir, "second-stage.log", line); }
                },
                new ManagedProcess.LineListener() {
                    @Override public void onLine(String line) { appendLine(homeDir, "second-stage.log", line); }
                });
            p.waitFor(120_000);
            if (p.isAlive()) p.destroyGracefully(2000);
        } catch (Exception ignored) {
        }
    }

    static synchronized void appendLine(File homeDir, String fileName, String line) {
        try {
            File dir = new File(homeDir, "tmp");
            dir.mkdirs();
            File log = new File(dir, fileName);
            if (log.isFile() && log.length() > 1_048_576L) {
                new java.io.FileOutputStream(log, false).close();
            }
            Writer w = new FileWriter(log, true);
            w.write(line + "\n");
            w.close();
        } catch (IOException ignored) {
        }
    }

    static final class RealAcpHandle implements AcpHandle {
        private final ManagedProcess process;
        private final AcpTransport transport;
        private final AcpClient client;

        RealAcpHandle(EnvBuilder envBuilder, File prefix, final File homeDir,
                      BackendListener listener) throws IOException {
            File bin = new File(prefix, "libexec/opencode/opencode-v2-musl.bin");
            process = ManagedProcess.startAttached(
                Arrays.asList(bin.getPath(), "acp"),
                envBuilder.openCodeEnv(envBuilder.baseEnv()), homeDir,
                new ManagedProcess.LineListener() {
                    @Override public void onLine(String line) {
                        appendLine(homeDir, "acp.log", line);
                    }
                });
            transport = new AcpTransport(process.stdout(), process.stdin());
            client = new AcpClient(transport, listener);
            transport.start();
        }

        @Override public AcpClient client() { return client; }
        @Override public boolean isAlive() { return process.isAlive(); }
        @Override public void destroy() {
            transport.close();
            process.destroyGracefully(2000);
        }
    }
}
