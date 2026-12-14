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
 * second stage, provisioning of the bionic {@code opencode} binary into
 * app storage, and exactly one service-owned {@code opencode acp}
 * process (restarted by a watcher when it dies). This is the surface a
 * future UI drives; it knows nothing about Views or terminals.
 */
public final class SamuraBackend {

    /** Floor between provisioning attempts: a failed download must never
     *  tight-loop a metered connection (design §3). */
    public static final long DEFAULT_PROVISION_RETRY_MS = 60_000L;

    /** Seam over {@link BinaryProvisioner} (fake in tests). */
    public interface BinaryPort {
        BinaryProvisioner.Result ensureInstalled();
        void pruneOtherVersions(File keepVersionDir);
        File runtimeRoot();
    }

    public interface AcpHandle {
        AcpClient client();
        boolean isAlive();
        void destroy();
    }

    public interface AcpHandleFactory {
        AcpHandle spawn(BackendListener listener, File binary) throws Exception;
    }

    private final BinaryPort provisioner;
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
    private final long provisionRetryMs;
    private final Object lock = new Object();

    private volatile boolean running;
    private volatile AcpHandle handle;
    private volatile long nextRetryAtMs;
    private long restartDelayMs;
    private Thread watcher;

    public SamuraBackend(BinaryPort provisioner, AcpHandleFactory acpFactory,
                         SessionRegistry registry,
                         Runnable startupSweep, Runnable respawnSweep, Runnable secondStageRunner,
                         File homeDir, BackendListener listener, long pollIntervalMs) {
        this(provisioner, acpFactory, registry, startupSweep, respawnSweep, secondStageRunner,
            homeDir, listener, pollIntervalMs, DEFAULT_PROVISION_RETRY_MS);
    }

    public SamuraBackend(BinaryPort provisioner, AcpHandleFactory acpFactory,
                         SessionRegistry registry,
                         Runnable startupSweep, Runnable respawnSweep, Runnable secondStageRunner,
                         File homeDir, BackendListener listener, long pollIntervalMs,
                         long provisionRetryMs) {
        if (provisioner == null) {
            throw new IllegalArgumentException("provisioner == null");
        }
        this.provisioner = provisioner;
        this.acpFactory = acpFactory;
        this.registry = registry;
        this.startupSweep = startupSweep;
        this.respawnSweep = respawnSweep;
        this.secondStageRunner = secondStageRunner;
        this.homeDir = homeDir;
        this.listener = listener == null ? NOOP_LISTENER : listener;
        this.pollIntervalMs = pollIntervalMs;
        this.provisionRetryMs = provisionRetryMs;
        this.restartDelayMs = pollIntervalMs;
    }

    /**
     * Production wiring (Android paths/processes). The provisioner is
     * built by the service from BuildConfig pins; the sweeps here match
     * only its provisioned runtime paths.
     */
    public static SamuraBackend create(final EnvBuilder envBuilder, final File prefix,
                                       final File homeDir, final BinaryPort provisioner,
                                       BackendListener listener,
                                       SessionRegistry registry) {
        Runnable sweep = new Runnable() {
            @Override public void run() {
                StartupSweep.sweepProvisioned(new File("/proc"),
                    provisioner.runtimeRoot().getPath(),
                    android.os.Process.myPid());
            }
        };
        Runnable secondStage = new Runnable() {
            @Override public void run() {
                runSecondStageIfPresent(envBuilder, prefix, homeDir);
            }
        };
        AcpHandleFactory factory = new AcpHandleFactory() {
            @Override public AcpHandle spawn(BackendListener l, File binary) throws Exception {
                return new RealAcpHandle(envBuilder, binary, homeDir, l);
            }
        };
        Runnable respawnSweep = new Runnable() {
            @Override public void run() {
                StartupSweep.sweepProvisioned(new File("/proc"),
                    provisioner.runtimeRoot().getPath(),
                    android.os.Process.myPid());
            }
        };
        return new SamuraBackend(provisioner, factory, registry, sweep, respawnSweep,
            secondStage, homeDir, listener, 1000, DEFAULT_PROVISION_RETRY_MS);
    }

    public void start() {
        synchronized (lock) {
            if (running) return;
            running = true;
        }
        try {
            startupSweep.run();
            secondStageRunner.run();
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
        final BinaryProvisioner.Result provisioned;
        try {
            provisioned = provisioner.ensureInstalled();
        } catch (RuntimeException e) {
            listener.onStatus("opencode provisioning failed: " + e.getMessage());
            scheduleProvisionRetry();
            return;
        }
        if (provisioned == null || !provisioned.isReady()) {
            listener.onStatus("opencode binary unavailable"
                + (provisioned != null ? ": " + provisioned.message : ""));
            scheduleProvisionRetry();
            return;
        }
        final AcpHandle h;
        try {
            h = acpFactory.spawn(listener, provisioned.binary);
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
                pruneOldVersions(provisioned.binary);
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

    /** Provisioning failures retry on the 60 s floor, not the acp backoff. */
    private void scheduleProvisionRetry() {
        synchronized (lock) {
            nextRetryAtMs = System.currentTimeMillis() + provisionRetryMs;
            restartDelayMs = Math.max(restartDelayMs, provisionRetryMs);
        }
    }

    /** Best-effort: keep only the just-initialized version on disk. */
    private void pruneOldVersions(File binary) {
        if (binary == null) return;
        File binDir = binary.getParentFile();
        File versionDir = binDir == null ? null : binDir.getParentFile();
        if (versionDir == null) return;
        try {
            provisioner.pruneOtherVersions(versionDir);
        } catch (RuntimeException ignored) {
            // Pruning must never fail an otherwise-ready backend.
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

        RealAcpHandle(EnvBuilder envBuilder, File binary, final File homeDir,
                      BackendListener listener) throws IOException {
            // Bionic binary: plain exec via the system linker; the crhandler
            // shim resolves through the binary's $ORIGIN/../lib/opencode
            // RUNPATH, so the child env stays plain bionic (no preload,
            // no proxy vars, no musl library path).
            process = ManagedProcess.startAttached(
                Arrays.asList(binary.getPath(), "acp"),
                envBuilder.bionicEnv(envBuilder.baseEnv()), homeDir,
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
