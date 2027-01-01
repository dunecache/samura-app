package com.termux.app.backend;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.io.Writer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Composition root for the Samura backend: startup sweep, bootstrap
 * second stage, provisioning of the bionic {@code opencode} binary into
 * app storage, and exactly one service-owned {@code opencode acp}
 * process (restarted by a watcher when it dies). This is the surface a
 * future UI drives; it knows nothing about Views or terminals.
 */
public final class SamuraBackend {

    /** Config id of the agent's model option; mirrors ConfigChips.ID_MODEL
     *  without taking a dependency on the home package. */
    static final String MODEL_CONFIG_ID = "model";

    /** One-shot notice surfaced when the stored active project disappears. */
    static final String PROJECT_UNAVAILABLE_NOTICE =
            "Previous project unavailable — using Home";

    /** Floor between provisioning attempts: a failed download must never
     *  tight-loop a metered connection (design §3). */
    public static final long DEFAULT_PROVISION_RETRY_MS = 60_000L;

    /** Consecutive checksum failures before provisioning halts (spec §4). */
    private static final int MAX_CONSECUTIVE_CHECKSUM_FAILURES = 3;

    /** Consecutive provisioner RuntimeException failures before halting. */
    private static final int MAX_CONSECUTIVE_PROVISION_RUNTIME_FAILURES = 3;

    /** Consecutive spawn/initialize failures before provisioning halts (§4). */
    private static final int MAX_CONSECUTIVE_INIT_FAILURES = 5;

    /**
     * Hard guard on {@code session/list} pagination: the follow-up
     * {@code {cursor}} shape is schema-inferred (spike #18 §4, page 2
     * unexercised live), so a refresh never chases more than this many
     * pages. Sessions past the guard simply stay registry-only.
     */
    public static final int MAX_AGENT_SESSION_LIST_PAGES = 3;

    /**
     * Bounded delays for the post-prompt title refresh (#24): titles
     * arrive via {@code session/list} — {@code session_info_update}
     * title notices are applied live when an agent sends them (#19),
     * but the pinned agent reports titles only here, so these polls
     * remain the backstop. The agent generates the semantic title
     * asynchronously after a prompt completes — observed taking
     * seconds, not milliseconds. Two attempts per prompt (a fast one
     * for quick generation, a slower one for laggy generation) bound
     * the extra list traffic to a fixed small set no matter how many
     * prompts complete, and every attempt stops once a semantic title
     * is known (by notice or by poll). Tests override
     * {@link #titleRefreshDelaysMs} with short delays.
     */
    static final long[] DEFAULT_TITLE_REFRESH_DELAYS_MS = {2000L, 10000L};

    /**
     * Bounded delays for the during-prompt title refresh (#40): the
     * same session/list attempts, but scheduled shortly after prompt
     * START instead of after completion, so a semantic title the
     * agent assigns mid-generation reaches the header/heading while
     * the prompt is still in flight — the finish-time attempts above
     * stay as the backstop. Two attempts per prompt, measured from
     * prompt start, keep the extra list traffic bounded (never
     * per-chunk); a semantic title landing stops later attempts (see
     * {@code hasSemanticTitleLocked}). Tests override
     * {@link #titleRefreshInFlightDelaysMs} with short delays.
     */
    static final long[] DEFAULT_TITLE_REFRESH_IN_FLIGHT_DELAYS_MS =
            {3000L, 12000L};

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
    private final ProvisioningState provisioningState;
    private final AcpHandleFactory acpFactory;
    private final SessionRegistry registry;
    private static final BackendListener NOOP_LISTENER = new BackendListener() {
        @Override public void onStatus(String status) { }
        @Override public void onUpdate(JSONObject params) { }
        @Override public void onPermissionRequest(String requestId, String sessionId,
                                                  JSONArray options, JSONObject raw) { }
        @Override public void onElicitationRequest(String requestId, String sessionId,
                                                   JSONObject schema, JSONObject raw) { }
        @Override public void onPromptFinished(String sessionId, String stopReasonOrError) { }
        @Override public void onConfigChanged(String sessionId,
                                              List<ConfigOptionInfo> options) { }
        @Override public void onConfigFailed(String sessionId, String configId,
                                             String message) { }
        @Override public void onAgentSessionsRefreshed(List<AgentSessionInfo> sessions) { }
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
    private volatile String pendingProjectNotice;
    private volatile long nextRetryAtMs;
    private volatile boolean provisioningHalted;
    /** Per-session agent-confirmed config options; guarded by {@code lock}. */
    private final Map<String, List<ConfigOptionInfo>> configOptionsBySession =
            new HashMap<>();
    /**
     * Sessions with a prompt currently in flight, mapped to the handle
     * the prompt runs on (steering probe #54); guarded by {@code lock}.
     * Registration is what lets {@link #sendPromptOrSteer} choose
     * between a direct prompt, a mid-turn steer, and the queue.
     */
    private final Map<String, AcpHandle> promptHandleBySession = new HashMap<>();
    /**
     * Depth-1 queued follow-up per session (#54/#67): a message the
     * agent would not inject mid-turn ({@code promptRequired}) waits
     * here and is delivered as the next prompt when the in-flight one
     * finishes. Guarded by {@code lock}; the handle pins the queue to
     * the connection generation that accepted it, so a respawn can
     * never deliver a stale generation's message.
     */
    private static final class QueuedPrompt {
        final AcpHandle handle;
        final String text;
        /** Staged attachments riding this prompt (#22); empty for text-only. */
        final List<Attachment> attachments;

        QueuedPrompt(AcpHandle handle, String text,
                     List<Attachment> attachments) {
            this.handle = handle;
            this.text = text;
            this.attachments = attachments == null
                    ? Collections.<Attachment>emptyList()
                    : new ArrayList<>(attachments);
        }
    }

    private final Map<String, QueuedPrompt> queuedPromptBySession = new HashMap<>();
    /**
     * Transient per-session status text from agent notices (#20: a
     * scheduled retry, a running/failed compaction), keyed by session;
     * guarded by {@code lock}. Entries live only while the condition
     * holds: the agent's own clear marker, prompt finish/cancel, and
     * delete/close all remove them, so a status can never stick or leak
     * across sessions. Drivers see changes through
     * {@link BackendListener#onSessionStatus}.
     */
    private final Map<String, String> transientStatusBySession = new HashMap<>();

    /** How {@link #sendPromptOrSteer} disposed of a message (#54). */
    public enum PromptDispatch {
        /** No prompt was in flight; sent as a normal prompt. */
        SENT,
        /** Injected into the running turn via {@code _session/steering}. */
        STEERED,
        /** The agent would not inject (or steering failed); held and
         *  delivered as the next prompt when the current one finishes. */
        QUEUED,
        /** Could not be dispatched at all (no live ACP handle). */
        FAILED
    }
    /** Last successful {@code session/list} snapshot (agent order,
     *  immutable); replaced wholesale on every refresh, defensively
     *  copied out by {@link #getAgentSessions()}. */
    private volatile List<AgentSessionInfo> agentSessions =
            Collections.emptyList();
    /**
     * Monotonic generation for {@code session/list} refreshes; guarded
     * by {@code lock}. Bumped on every refresh start, on a successful
     * {@code session/delete}, and on a successful {@code session/new}:
     * only the latest generation may continue paging or apply, so a
     * refresh that started before a delete/creation can never
     * resurrect (or prune) state from before it.
     */
    private long agentSessionsGeneration;
    /**
     * Post-prompt title-refresh delays (#24); package-visible so tests
     * inject short delays instead of sleeping through the production
     * ones. Read under {@code lock} at schedule time.
     */
    long[] titleRefreshDelaysMs = DEFAULT_TITLE_REFRESH_DELAYS_MS.clone();
    /**
     * During-prompt (#40) title-refresh delays, measured from prompt
     * start; package-visible for tests like
     * {@link #titleRefreshDelaysMs}. Read under {@code lock} at
     * schedule time.
     */
    long[] titleRefreshInFlightDelaysMs =
            DEFAULT_TITLE_REFRESH_IN_FLIGHT_DELAYS_MS.clone();
    /** Lazily created daemon scheduler for title refreshes; guarded by
     *  {@code lock}, shut down in {@link #stop()}. */
    private ScheduledExecutorService titleRefreshScheduler;
    // Both guarded by {@code lock}.
    private int consecutiveChecksumFailures;
    private int consecutiveProvisionRuntimeFailures;
    private int consecutiveInitFailures;
    private long restartDelayMs;
    /** Monotonic token for spawn attempts; bumped by a provider
     *  reconnect so an in-flight spawn started before the credential
     *  write is discarded instead of loading stale providers. */
    private long spawnGeneration;
    private Thread watcher;

    public SamuraBackend(BinaryPort provisioner, AcpHandleFactory acpFactory,
                         SessionRegistry registry,
                         Runnable startupSweep, Runnable respawnSweep, Runnable secondStageRunner,
                         File homeDir, BackendListener listener, long pollIntervalMs,
                         ProvisioningState provisioningState) {
        this(provisioner, acpFactory, registry, startupSweep, respawnSweep, secondStageRunner,
            homeDir, listener, pollIntervalMs, DEFAULT_PROVISION_RETRY_MS, provisioningState);
    }

    public SamuraBackend(BinaryPort provisioner, AcpHandleFactory acpFactory,
                         SessionRegistry registry,
                         Runnable startupSweep, Runnable respawnSweep, Runnable secondStageRunner,
                         File homeDir, BackendListener listener, long pollIntervalMs,
                         long provisionRetryMs, ProvisioningState provisioningState) {
        if (provisioner == null) {
            throw new IllegalArgumentException("provisioner == null");
        }
        this.provisioner = provisioner;
        this.provisioningState = provisioningState == null
                ? new ProvisioningState() : provisioningState;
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
                                       SessionRegistry registry,
                                       ProvisioningState provisioningState) {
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
            secondStage, homeDir, listener, 1000, DEFAULT_PROVISION_RETRY_MS,
            provisioningState);
    }

    public void start() {
        synchronized (lock) {
            if (running) return;
            running = true;
        }
        try {
            // Fresh installs have no $HOME yet (nothing on the setup path
            // creates it), and both the second-stage script and the acp
            // child spawn with cwd=homeDir — ProcessBuilder.start() throws
            // error=2 when cwd is missing, so create HOME and its tmp
            // (the children's TMPDIR) before anything spawns.
            homeDir.mkdirs();
            new File(homeDir, "tmp").mkdirs();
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
            promptHandleBySession.clear();
            queuedPromptBySession.clear();
            transientStatusBySession.clear();
            if (titleRefreshScheduler != null) {
                titleRefreshScheduler.shutdownNow();
                titleRefreshScheduler = null;
            }
        }
        if (watcher != null) watcher.interrupt();
        AcpHandle h = handle;
        handle = null;
        if (h != null) h.destroy();
        listener.onStatus("backend stopped");
    }

    /**
     * Manual provisioning retry (setup-sequence "Try again"): clears the
     * failure counters and any halt, and clears backoff. Deliberately does
     * NOT call {@code spawnAndInitialize()} directly: the watcher is the
     * sole respawn initiator (single-flight by construction — it invokes
     * {@code spawnAndInitialize()} sequentially on its own thread and only
     * when no handle is alive), so a retry requested on any thread, however
     * often or whenever an attempt is already in flight, coalesces into
     * the watcher's next poll instead of racing a second spawn (the
     * provisioner's synchronized {@code ensureInstalled()} serializes
     * provisioning only, not spawn/handle assignment). The watcher respawns
     * on its next poll when running with no live handle. Safe to call while
     * stopped or while a handle is alive/initializing (counters/halt still
     * clear; no spawn is initiated from here).
     */
    public void retryProvisioning() {
        synchronized (lock) {
            consecutiveChecksumFailures = 0;
            consecutiveProvisionRuntimeFailures = 0;
            consecutiveInitFailures = 0;
            provisioningHalted = false;
            nextRetryAtMs = 0;
            restartDelayMs = pollIntervalMs;
        }
    }

    public List<SessionRegistry.SessionInfo> getSessions() {
        return registry.list();
    }

    public String getActiveSessionId() {
        return registry.getActiveId();
    }

    /**
     * Snapshot of permission requests still awaiting an answer
     * ([{requestId, sessionId, options, toolCall?}]) for a (re)appearing
     * driver to re-present; empty when no ACP handle is live.
     */
    public List<JSONObject> pendingPermissionSnapshots() {
        AcpHandle h = handle;
        if (h == null || !h.isAlive()) return Collections.emptyList();
        return h.client().pendingPermissionSnapshots();
    }

    /** Snapshot of form elicitations still awaiting an answer. */
    public List<JSONObject> pendingElicitationSnapshots() {
        AcpHandle h = handle;
        if (h == null || !h.isAlive()) return Collections.emptyList();
        return h.client().pendingElicitationSnapshots();
    }

    /** Answers a pending form elicitation (accept with content, or cancel). */
    public void answerElicitation(String requestId, boolean accept, JSONObject content) {
        AcpHandle h = handle;
        if (h != null) h.client().answerElicitation(requestId, accept, content);
    }

    public void newSession(String cwd) {
        AcpHandle h = handle;
        if (h == null || !h.isAlive()) {
            listener.onStatus("acp not running");
            return;
        }
        createNewSession(h, cwd);
    }

    private File projectsRoot() {
        return new File(homeDir, "projects");
    }

    private Projects.Resolution resolveActiveProjectLocked() {
        String stored = registry.getActiveProjectPath();
        Projects.Resolution res = Projects.resolve(stored, homeDir, projectsRoot());
        if (res.fellBack) {
            registry.setActiveProjectPath(null);
            registry.save();
            pendingProjectNotice = PROJECT_UNAVAILABLE_NOTICE;
        }
        return res;
    }

    public String activeProjectCwd() {
        synchronized (lock) {
            return resolveActiveProjectLocked().path;
        }
    }

    public String takeActiveProjectNotice() {
        synchronized (lock) {
            String n = pendingProjectNotice;
            pendingProjectNotice = null;
            return n;
        }
    }

    public String getActiveProjectPath() {
        synchronized (lock) {
            resolveActiveProjectLocked();
            return registry.getActiveProjectPath();
        }
    }

    public boolean setActiveProject(String path) {
        synchronized (lock) {
            if (path == null || path.isEmpty() || Projects.isHome(path, homeDir)) {
                registry.setActiveProjectPath(null);
                registry.save();
                return true;
            }
            if (!Projects.isSelectable(path, homeDir, projectsRoot())) return false;
            registry.setActiveProjectPath(path);
            registry.save();
            return true;
        }
    }

    /** Most-recent-first history of confirmed manual model switches
     *  (#45); empty when none. */
    public List<String> getRecentModelIds() {
        return registry.getRecentModelIds();
    }

    /** Pinned models (#44) in pin order; empty when none. */
    public List<String> getPinnedModelIds() {
        return registry.getPinnedModelIds();
    }

    /**
     * Renames a project directory (#34): the stored active path moves with
     * it and registry session cwds under the directory are rewritten so
     * the sessions stay grouped under the new name. Returns false for an
     * invalid/duplicate name or a failed renameTo (never overwrites).
     */
    public boolean renameProject(String path, String newName) {
        if (!isAllowedProject(path)) return false;
        synchronized (lock) {
            java.io.File target = Projects.renameTarget(path, newName);
            if (target == null) return false;
            java.io.File old = new java.io.File(path);
            if (!old.renameTo(target)) return false;
            String newPath = target.getAbsolutePath();
            if (path.equals(registry.getActiveProjectPath())) {
                registry.setActiveProjectPath(newPath);
            }
            for (SessionRegistry.SessionInfo info : registry.list()) {
                String rewritten = Projects.rewriteCwd(info.cwd, path, newPath);
                if (!rewritten.equals(info.cwd)) {
                    registry.put(new SessionRegistry.SessionInfo(
                            info.sessionId, rewritten, info.title));
                }
            }
            registry.save();
            return true;
        }
    }

    /**
     * Deletes a project directory (#34): blocked while any session's cwd
     * lives inside it, and Home itself can never be deleted. On success a
     * stored active path pointing at the directory clears (Home
     * fallback).
     */
    public boolean deleteProject(String path) {
        if (path == null || path.isEmpty()) return false;
        if (Projects.isHome(path, homeDir)) return false;
        synchronized (lock) {
            List<SessionRegistry.SessionInfo> blocked = new ArrayList<>();
            for (SessionRegistry.SessionInfo info : registry.list()) {
                if (info != null && info.cwd != null
                        && Projects.isInside(info.cwd, path)) {
                    blocked.add(info);
                }
            }
            if (!blocked.isEmpty()) return false;
            if (path.equals(registry.getActiveProjectPath())) {
                registry.setActiveProjectPath(null);
            }
            deleteTree(new java.io.File(path));
            registry.save();
            return true;
        }
    }

    private boolean isAllowedProject(String path) {
        return path != null && !path.isEmpty()
                && Projects.isInside(path, Projects.rootFor(homeDir).getPath())
                && !Projects.isHome(path, homeDir);
    }

    private static void deleteTree(java.io.File file) {
        if (file == null) return;
        java.io.File[] kids = file.listFiles();
        if (kids != null) {
            for (java.io.File kid : kids) deleteTree(kid);
        }
        file.delete();
    }

    /**
     * Creates a project directory under the projects root and makes it
     * the active project (#32). Returns false for an invalid name, a
     * name that already exists (nothing is overwritten), or a failed
     * mkdirs.
     */
    public boolean createProject(String name) {
        if (!Projects.isValidName(name)) return false;
        synchronized (lock) {
            String trimmed = name.trim();
            File target = new File(Projects.rootFor(homeDir), trimmed);
            if (Projects.isSelectable(target.getAbsolutePath(), homeDir,
                    Projects.rootFor(homeDir))) {
                return false; // already exists (usable or listed)
            }
            if (target.exists()) return false; // exists but unselectable
            if (!target.mkdirs()) return false;
            registry.setActiveProjectPath(target.getAbsolutePath());
            registry.save();
            return true;
        }
    }

    /** Pins/unpins a model (#44). Pinning never switches a session. */
    public void setModelPinned(String modelId, boolean pinned) {
        registry.setModelPinned(modelId, pinned);
        registry.save();
    }

    /**
     * Connects a provider with an API key: writes one active credential
     * row into OpenCode's database, announces the connect, then
     * invalidates the live ACP generation and restarts it so the new
     * provider's models are reported by the next session/load or
     * session/new. Returns false when the key/id is empty or the
     * credential database does not exist yet (never creates it).
     */
    public boolean connectProvider(String integrationId, String label,
                                   String key) {
        String id = integrationId == null ? "" : integrationId.trim();
        String name = label == null || label.trim().isEmpty()
            ? id : label.trim();
        String secret = key == null ? "" : key.trim();
        if (id.isEmpty() || secret.isEmpty()) {
            listener.onStatus("Provider connect failed: enter an API key");
            return false;
        }
        if (!ProviderCredentials.save(homeDir, id, name, secret)) {
            listener.onStatus("Provider connect failed: could not save credentials");
            return false;
        }
        listener.onStatus("Provider connected: " + name);
        AcpHandle old;
        synchronized (lock) {
            if (!running) return true;
            spawnGeneration++;
            old = handle;
            handle = null;
            nextRetryAtMs = 0;
            restartDelayMs = pollIntervalMs;
        }
        if (old != null) old.destroy();
        return true;
    }

    public List<Projects.Entry> listProjects() {
        synchronized (lock) {
            resolveActiveProjectLocked();
            return Projects.list(homeDir, projectsRoot());
        }
    }

    /** Stored agent-confirmed config options for a session; empty when the
     *  session is unknown or its options were never captured. */
    public List<ConfigOptionInfo> getConfigOptions(String sessionId) {
        if (sessionId == null) return Collections.emptyList();
        synchronized (lock) {
            List<ConfigOptionInfo> stored = configOptionsBySession.get(sessionId);
            return stored == null ? Collections.<ConfigOptionInfo>emptyList()
                    : new ArrayList<>(stored);
        }
    }

    /** Additional directory grants stored for a session (#26); empty
     *  when the session is unknown or has none. */
    public List<String> getAdditionalDirectories(String sessionId) {
        if (sessionId == null || registry == null) {
            return java.util.Collections.emptyList();
        }
        synchronized (lock) {
            return registry.getAdditionalDirectories(sessionId);
        }
    }

    /**
     * Replaces a session's additional directory grants (#26) and applies
     * them agent-side. Validation mirrors the agent's rules plus local
     * existence checks ({@link AdditionalDirectories}) and rejects the
     * whole set readably when any entry is invalid — grants are never
     * partially widened. On success the normalized set is persisted per
     * session and, when a handle is live, activated immediately via
     * {@code session/resume} (which re-activates roots without replaying
     * history; its config result is deliberately not stored, so chips
     * and the active session never move). With no live handle the grants
     * persist and ride the next load/resume. Returns {@code null} on
     * success or a readable error.
     */
    public String setAdditionalDirectories(final String sessionId,
                                           List<String> requested) {
        if (sessionId == null || sessionId.isEmpty() || registry == null) {
            return "Unknown session";
        }
        final String sid = sessionId;
        final AcpHandle h = handle;
        final String cwd;
        final List<String> previous;
        synchronized (lock) {
            SessionRegistry.SessionInfo info = registry.get(sid);
            if (info == null) return "Unknown session: " + sid;
            cwd = info.cwd != null && !info.cwd.isEmpty()
                    ? info.cwd : homeDir.getPath();
            previous = registry.getAdditionalDirectories(sid);
        }
        AdditionalDirectories.Result result =
                AdditionalDirectories.validate(requested, cwd);
        if (!result.isOk()) return result.error;
        final List<String> grants = result.directories;
        synchronized (lock) {
            if (registry.get(sid) == null) return "Unknown session: " + sid;
            registry.setAdditionalDirectories(sid, grants);
            registry.save();
        }
        if (h == null || !h.isAlive()) return null;
        h.client().resumeSession(sid, cwd, null, grants,
                new Consumer<JSONObject>() {
                    @Override public void accept(JSONObject r) {
                        // Activation only: resume's configOptions are
                        // unchanged by a root change and must not fire
                        // onConfigChanged (no chip/active movement).
                    }
                }, new Consumer<JSONObject>() {
                    @Override public void accept(JSONObject error) {
                        String message = error == null ? "unknown error"
                                : error.optString("message", error.toString());
                        boolean restored = false;
                        synchronized (lock) {
                            if (handle == h && registry.get(sid) != null) {
                                registry.setAdditionalDirectories(sid, previous);
                                registry.save();
                                restored = true;
                            }
                        }
                        listener.onStatus("additional directories failed ["
                                + sid + "]: " + message
                                + (restored ? " (previous grants restored)" : ""));
                    }
                });
        return null;
    }

    /**
     * Asks the agent to switch one config option (model/effort/mode) for a
     * session. Only an agent-confirmed success (a refreshed configOptions
     * result) replaces the stored state and fires
     * {@link BackendListener#onConfigChanged}; any failure leaves the stored
     * state unchanged and surfaces through the normal status path.
     */
    public void setConfigOption(final String sessionId, final String configId,
                                final String value) {
        final AcpHandle h = handle;
        if (h == null || !h.isAlive()) {
            failConfigSet(sessionId, configId, "acp not running");
            return;
        }
        if (sessionId == null || sessionId.isEmpty()
                || configId == null || configId.isEmpty()
                || value == null || value.isEmpty()) {
            failConfigSet(sessionId, configId, "invalid arguments");
            return;
        }
        h.client().setConfigOption(sessionId, configId, value,
                new Consumer<JSONObject>() {
                    @Override public void accept(JSONObject r) {
                        List<ConfigOptionInfo> stored;
                        boolean stale;
                        synchronized (lock) {
                            stale = handle != h;
                            stored = stale ? null : storeConfigOptionsLocked(sessionId,
                                    ConfigOptionInfo.parseResult(r));
                        }
                        if (stale) {
                            failConfigSet(sessionId, configId,
                                    "connection changed before agent confirmed");
                        } else if (stored != null) {
                            if (MODEL_CONFIG_ID.equals(configId)) {
                                // #45: last-used Recent tracks the same
                                // confirmed manual switches as the
                                // remembered model; the internal
                                // apply-on-create path never passes here.
                                registry.setRememberedModelId(value);
                                registry.recordRecentModel(value);
                                registry.save();
                            }
                            listener.onConfigChanged(sessionId, stored);
                        } else {
                            failConfigSet(sessionId, configId,
                                    "empty configOptions in response");
                        }
                    }
                }, new Consumer<JSONObject>() {
                    @Override public void accept(JSONObject error) {
                        boolean stale;
                        synchronized (lock) {
                            stale = handle != h;
                        }
                        String message = error == null ? "unknown error"
                                : error.optString("message", error.toString());
                        if (stale) {
                            failConfigSet(sessionId, configId,
                                    "connection changed before agent confirmed");
                        } else {
                            failConfigSet(sessionId, configId, message);
                        }
                    }
                });
    }

    /**
     * Single failure exit for {@link #setConfigOption}: readable status in
     * the exact {@code session/set_config_option failed [<sessionId>]: ...}
     * shape drivers match on, plus the correlated
     * {@link BackendListener#onConfigFailed} callback. Stored state is
     * never touched here, so a failed switch cannot silently diverge from
     * (or wedge) the driver's pending latch.
     */
    private void failConfigSet(String sessionId, String configId, String message) {
        String sid = sessionId == null ? "" : sessionId;
        String cid = configId == null ? "" : configId;
        String msg = message == null || message.isEmpty() ? "unknown error" : message;
        listener.onStatus("session/set_config_option failed [" + sid + "]: " + msg);
        listener.onConfigFailed(sid, cid, msg);
    }

    /** Caller holds {@code lock}. Returns the stored snapshot to notify with,
     *  or {@code null} (state untouched) when there is nothing to store. */
    private List<ConfigOptionInfo> storeConfigOptionsLocked(
            String sessionId, List<ConfigOptionInfo> parsed) {
        if (sessionId == null || sessionId.isEmpty()
                || parsed == null || parsed.isEmpty()) {
            return null;
        }
        List<ConfigOptionInfo> stored =
                Collections.unmodifiableList(new ArrayList<>(parsed));
        configOptionsBySession.put(sessionId, stored);
        return stored;
    }

    /**
     * Wraps the driver listener so {@code session/update} notices the
     * backend itself acts on (titles #19, retry/compaction status #20,
     * external config changes #21 — see {@link SessionNotice}) are applied
     * to backend-owned state (registry, config store, transient status)
     * before the raw params are forwarded. Every other callback delegates
     * unchanged. The wrapped listener is what the ACP client sees, for
     * both the production and fake factories.
     */
    private BackendListener interceptingListener(final BackendListener downstream) {
        final BackendListener target = downstream == null ? NOOP_LISTENER : downstream;
        return new BackendListener() {
            @Override public void onStatus(String status) {
                target.onStatus(status);
            }

            @Override public void onUpdate(JSONObject params) {
                handleSessionNotice(params);
                target.onUpdate(params);
            }

            @Override public void onPermissionRequest(String requestId, String sessionId,
                                                        JSONArray options, JSONObject raw) {
                target.onPermissionRequest(requestId, sessionId, options, raw);
            }

            @Override public void onElicitationRequest(String requestId, String sessionId,
                                                         JSONObject schema, JSONObject raw) {
                target.onElicitationRequest(requestId, sessionId, schema, raw);
            }

            @Override public void onPromptFinished(String sessionId,
                                                   String stopReasonOrError) {
                target.onPromptFinished(sessionId, stopReasonOrError);
            }

            @Override public void onPromptFinished(String sessionId,
                                                   String stopReasonOrError,
                                                   PromptOutcome outcome) {
                target.onPromptFinished(sessionId, stopReasonOrError, outcome);
            }

            @Override public void onBackendHandleLost() {
                target.onBackendHandleLost();
            }

            @Override public void onConfigChanged(String sessionId,
                                                  List<ConfigOptionInfo> options) {
                target.onConfigChanged(sessionId, options);
            }

            @Override public void onConfigFailed(String sessionId, String configId,
                                                 String message) {
                target.onConfigFailed(sessionId, configId, message);
            }

            @Override public void onSessionStatus(String sessionId, String status) {
                target.onSessionStatus(sessionId, status);
            }

            @Override public void onAgentSessionsRefreshed(
                    List<AgentSessionInfo> sessions) {
                target.onAgentSessionsRefreshed(sessions);
            }
        };
    }

    /**
     * Applies one {@code session/update} notice to backend-owned state
     * (#19/#20/#21). Runs on the transport reader thread: never throws.
     * Title notices update the registry (and the cached snapshot) so the
     * header/sheet follow live; the bounded {@code session/list} title
     * polls remain as the backstop for agents that only report titles
     * there (the pinned 2.3.2 agent does), and stop firing once a
     * semantic title is known. Config notices replace the stored
     * confirmed options and re-fire {@code onConfigChanged} exactly like
     * a Samura-initiated confirmation — drivers keep their own
     * pending-switch latch rules on top. Retry/compaction markers move
     * the per-session transient status.
     */
    private void handleSessionNotice(JSONObject params) {
        try {
            SessionNotice notice = SessionNotice.parse(params);
            String sid = notice.sessionId;
            if (sid == null || sid.isEmpty()) return;
            if (notice.title != null) {
                applyNoticeTitle(sid, notice.title);
            }
            if (notice.configOptions != null && !notice.configOptions.isEmpty()) {
                List<ConfigOptionInfo> stored;
                synchronized (lock) {
                    stored = storeConfigOptionsLocked(sid, notice.configOptions);
                }
                if (stored != null) listener.onConfigChanged(sid, stored);
            }
            if (notice.retryState == SessionNotice.RetryState.SET) {
                setTransientStatus(sid, notice.retryStatusText());
            } else if (notice.retryState == SessionNotice.RetryState.CLEARED) {
                setTransientStatus(sid, null);
            }
            if (notice.compactionState == SessionNotice.CompactionState.SET) {
                setTransientStatus(sid, notice.compactionStatusText());
            } else if (notice.compactionState
                    == SessionNotice.CompactionState.CLEARED) {
                setTransientStatus(sid, null);
            }
        } catch (Exception ignored) {
            // Notices run on the transport reader thread: a malformed
            // update must never kill the connection.
        }
    }

    /**
     * Applies a noticed title (#19): placeholders never overwrite a real
     * title, a later real title replaces an earlier placeholder (and a
     * newer placeholder refreshes an older one), and an unchanged title
     * is a no-op. The registry is the driver's title source, so it is
     * updated (and persisted) first; the cached snapshot entry follows,
     * and a refresh notification re-reads both in the UI. Unknown
     * sessions join the registry (agent-only sessions do the same on
     * list merge).
     */
    private void applyNoticeTitle(String sid, String title) {
        List<AgentSessionInfo> snapshotToFire = null;
        synchronized (lock) {
            if (registry == null) return;
            SessionRegistry.SessionInfo info = registry.get(sid);
            String current = info == null ? null : info.title;
            if (title.equals(current)) return;
            if (isPlaceholderTitle(title) && current != null
                    && !current.isEmpty() && !isPlaceholderTitle(current)) {
                return;
            }
            registry.upsert(sid, null, title);
            registry.save();
            List<AgentSessionInfo> updated = new ArrayList<>(agentSessions);
            boolean found = false;
            for (int i = 0; i < updated.size(); i++) {
                AgentSessionInfo entry = updated.get(i);
                if (sid.equals(entry.sessionId)) {
                    updated.set(i, new AgentSessionInfo(entry.sessionId,
                            entry.cwd, title, entry.updatedAt,
                            entry.additionalDirectories));
                    found = true;
                    break;
                }
            }
            if (!found) {
                // The session is not in the cached snapshot yet (its
                // first session/list is still in flight): append the
                // noticed entry so the fired refresh carries the title
                // instead of silently dropping the update.
                SessionRegistry.SessionInfo stored = registry.get(sid);
                updated.add(new AgentSessionInfo(sid,
                        stored == null || stored.cwd == null ? "" : stored.cwd,
                        title, "", stored == null ? null
                                : stored.additionalDirectories));
            }
            agentSessions = Collections.unmodifiableList(updated);
            snapshotToFire = new ArrayList<>(agentSessions);
        }
        if (snapshotToFire != null) {
            listener.onAgentSessionsRefreshed(snapshotToFire);
        }
    }

    /**
     * Sets (or, with {@code null}, clears) one session's transient status
     * (#20), firing {@code onSessionStatus} only when the text actually
     * changed.
     */
    private void setTransientStatus(String sessionId, String text) {
        boolean changed;
        synchronized (lock) {
            String previous = transientStatusBySession.get(sessionId);
            if (text == null) {
                changed = transientStatusBySession.remove(sessionId) != null;
            } else {
                changed = !text.equals(previous);
                if (changed) transientStatusBySession.put(sessionId, text);
            }
        }
        if (changed) listener.onSessionStatus(sessionId, text);
    }

    /** Clears a session's transient status if present (#20). */
    private void clearTransientStatus(String sessionId) {
        if (sessionId != null) setTransientStatus(sessionId, null);
    }

    /** Current transient status text for a session ("" when none). */
    public String getSessionStatus(String sessionId) {
        if (sessionId == null) return "";
        synchronized (lock) {
            String text = transientStatusBySession.get(sessionId);
            return text == null ? "" : text;
        }
    }

    public void loadSession(final String sessionId) {
        final AcpHandle h = handle;
        if (h == null || !h.isAlive()) {
            listener.onStatus("acp not running");
            return;
        }
        SessionRegistry.SessionInfo info = registry.get(sessionId);
        String cwd = info != null && info.cwd != null ? info.cwd : homeDir.getPath();
        // Stored grants ride every load (#26): the agent replaces the
        // session's root set with this request's, so omitting them
        // would silently drop previously granted directories.
        h.client().loadSession(sessionId, cwd, null,
                getAdditionalDirectories(sessionId), new Consumer<JSONObject>() {
            @Override public void accept(JSONObject r) {
                List<ConfigOptionInfo> stored;
                synchronized (lock) {
                    if (handle != h) return;
                    registry.setActive(sessionId);
                    registry.setSuppressAutoCreate(false);
                    registry.save();
                    stored = storeConfigOptionsLocked(sessionId,
                            ConfigOptionInfo.parseResult(r));
                }
                if (stored != null) listener.onConfigChanged(sessionId, stored);
            }
        }, errorConsumer("session/load failed: "));
    }

    /** Cached {@code session/list} snapshot (agent order, newest
     *  first); empty before the first successful refresh. Defensive
     *  copy — mutating the result never touches backend state. */
    public List<AgentSessionInfo> getAgentSessions() {
        return new ArrayList<>(agentSessions);
    }

    /**
     * Asynchronously refreshes the agent session list via the live
     * handle: on success the snapshot is replaced, every entry is
     * merged into the registry (title/cwd upsert, persisted), and
     * {@link BackendListener#onAgentSessionsRefreshed} fires. Follows
     * {@code nextCursor} pages up to {@link #MAX_AGENT_SESSION_LIST_PAGES};
     * a failed follow-up page keeps the pages already fetched and
     * still notifies, while a failed first page leaves the previous
     * snapshot untouched. Only an exhaustively complete refresh (list
     * exhausted, no error, under the page guard) prunes registry
     * entries the agent no longer reports. Each refresh runs under a
     * fresh generation; superseded generations never continue or
     * apply. With no live handle this is a no-op apart from a
     * readable status.
     */
    public void refreshAgentSessions() {
        refreshAgentSessions(handle);
    }

    private void refreshAgentSessions(AcpHandle h) {
        if (h == null || !h.isAlive()) {
            listener.onStatus("session/list failed: acp not running");
            return;
        }
        final long generation;
        synchronized (lock) {
            generation = ++agentSessionsGeneration;
        }
        fetchAgentSessionsPage(h, null, new ArrayList<AgentSessionInfo>(), 1,
                generation);
    }

    /** True only for the live handle's latest refresh generation. */
    private boolean isCurrentAgentRefresh(AcpHandle h, long generation) {
        synchronized (lock) {
            return handle == h && generation == agentSessionsGeneration;
        }
    }

    private void fetchAgentSessionsPage(final AcpHandle h, final String cursor,
                                        final List<AgentSessionInfo> accumulated,
                                        final int page, final long generation) {
        h.client().listSessions(cursor, new Consumer<AcpClient.ListSessionsResult>() {
            @Override public void accept(AcpClient.ListSessionsResult result) {
                if (!isCurrentAgentRefresh(h, generation)) return;
                if (result != null && result.sessions != null) {
                    accumulated.addAll(result.sessions);
                }
                String next = result == null ? null : result.nextCursor;
                if (next != null && !next.isEmpty()
                        && page < MAX_AGENT_SESSION_LIST_PAGES) {
                    fetchAgentSessionsPage(h, next, accumulated, page + 1,
                            generation);
                } else {
                    boolean truncated = next != null && !next.isEmpty();
                    if (truncated) {
                        listener.onStatus("session/list truncated at "
                                + MAX_AGENT_SESSION_LIST_PAGES + " page(s); "
                                + accumulated.size() + " session(s) shown");
                    }
                    // Complete only when the agent exhausted its list
                    // (final nextCursor absent) within the page guard;
                    // a truncated snapshot must never prune registry
                    // entries it simply did not reach.
                    applyAgentSessionsRefresh(h, accumulated, generation,
                            !truncated);
                }
            }
        }, new Consumer<JSONObject>() {
            @Override public void accept(JSONObject error) {
                if (!isCurrentAgentRefresh(h, generation)) return;
                String message = error == null ? "unknown error"
                        : error.optString("message", error.toString());
                if (page <= 1) {
                    listener.onStatus("session/list failed: " + message);
                } else {
                    // Follow-up page failed (cursor shape is only
                    // schema-inferred): keep what we have instead of
                    // failing the whole refresh. Incomplete, so the
                    // apply must not prune. Branched on the page, not
                    // on accumulated emptiness: an empty-but-successful
                    // first page followed by a cursor is still a
                    // pagination failure, not a first-page failure.
                    listener.onStatus("session/list pagination failed; keeping "
                            + accumulated.size() + " session(s): " + message);
                    applyAgentSessionsRefresh(h, accumulated, generation, false);
                }
            }
        });
    }

    /** Replaces the cached snapshot (deduped by sessionId, first —
     *  newest — occurrence wins), merges every entry into the
     *  registry, persists, and notifies. No-op unless {@code generation}
     *  is still the latest (a delete/creation/newer refresh in between
     *  supersedes this apply). When {@code complete} — the agent's
     *  list was exhausted with no error and no truncation — registry
     *  entries absent from the snapshot are pruned (externally deleted
     *  sessions must not ghost forever), except the active session,
     *  which the generation guard plus this belt-and-braces skip keep
     *  safe against in-flight creations. Incomplete applies never
     *  prune. */
    private void applyAgentSessionsRefresh(AcpHandle h,
                                           List<AgentSessionInfo> sessions,
                                           long generation, boolean complete) {
        List<AgentSessionInfo> snapshot;
        synchronized (lock) {
            if (handle != h || generation != agentSessionsGeneration) return;
            Map<String, AgentSessionInfo> deduped = new LinkedHashMap<>();
            for (AgentSessionInfo info : sessions) {
                if (info != null && info.sessionId != null
                        && !info.sessionId.isEmpty()
                        && !deduped.containsKey(info.sessionId)) {
                    deduped.put(info.sessionId, info);
                }
            }
            snapshot = Collections.unmodifiableList(
                    new ArrayList<>(deduped.values()));
            agentSessions = snapshot;
            if (registry != null) {
                for (AgentSessionInfo info : snapshot) {
                    registry.upsert(info.sessionId, info.cwd, info.title);
                    // #26: session/list echoes the agent-stored grants.
                    // Adopt a reported set, but never clear local grants
                    // from an absent field: a just-made local grant whose
                    // resume-activation is still in flight would race a
                    // refresh landing first, and every local change is
                    // activated via load/resume anyway, which rewrites
                    // the agent-side metadata either way.
                    if (!info.additionalDirectories.isEmpty()
                            || registry.getAdditionalDirectories(
                                    info.sessionId).isEmpty()) {
                        registry.setAdditionalDirectories(info.sessionId,
                                info.additionalDirectories);
                    }
                }
                if (complete) {
                    String activeId = registry.getActiveId();
                    for (SessionRegistry.SessionInfo info : registry.list()) {
                        if (!deduped.containsKey(info.sessionId)
                                && !info.sessionId.equals(activeId)) {
                            registry.remove(info.sessionId);
                            configOptionsBySession.remove(info.sessionId);
                            transientStatusBySession.remove(info.sessionId);
                        }
                    }
                }
                registry.save();
            }
        }
        listener.onAgentSessionsRefreshed(new ArrayList<>(snapshot));
    }

    /**
     * Deletes a session on the agent ({@code session/delete}). Only an
     * agent-confirmed success mutates local state: the registry entry
     * (and the active id, when it named this session), the cached
     * snapshot entry, and the stored config options are evicted. When
     * the deleted session was active, no replacement is created: the
     * persisted auto-create suppression is set instead (a true
     * no-session state — {@link #loadOrNew} stays session-less across
     * respawns until an explicit new/load clears it) and status
     * {@code No session} surfaces; otherwise the list is refreshed.
     * Any failure leaves registry, cache, and config state unchanged
     * and surfaces as {@code session/delete failed [<sessionId>]: ...}.
     */
    public void deleteSession(final String sessionId) {
        final AcpHandle h = handle;
        final String sid = sessionId == null ? "" : sessionId;
        if (h == null || !h.isAlive()) {
            listener.onStatus("session/delete failed [" + sid + "]: acp not running");
            return;
        }
        if (sid.isEmpty()) {
            listener.onStatus("session/delete failed []: invalid session id");
            return;
        }
        h.client().deleteSession(sid, new Consumer<JSONObject>() {
            @Override public void accept(JSONObject r) {
                boolean wasActive;
                List<AgentSessionInfo> snapshot;
                boolean stale;
                boolean queuedDiscardedOnDelete = false;
                synchronized (lock) {
                    stale = handle != h;
                    wasActive = false;
                    snapshot = null;
                    if (!stale) {
                        wasActive = registry != null
                                && sid.equals(registry.getActiveId());
                        if (registry != null) {
                            registry.remove(sid);
                            if (wasActive) registry.setSuppressAutoCreate(true);
                            registry.save();
                        }
                        configOptionsBySession.remove(sid);
                        // A queued follow-up (#54) must never deliver
                        // into a deleted session.
                        queuedDiscardedOnDelete =
                                queuedPromptBySession.remove(sid) != null;
                        transientStatusBySession.remove(sid);
                        List<AgentSessionInfo> remaining = new ArrayList<>();
                        for (AgentSessionInfo info : agentSessions) {
                            if (!sid.equals(info.sessionId)) remaining.add(info);
                        }
                        snapshot = Collections.unmodifiableList(remaining);
                        agentSessions = snapshot;
                        // Any refresh started before this delete is
                        // superseded: its pages/apply must not
                        // resurrect the deleted id. The follow-up
                        // refresh below starts a fresh generation.
                        agentSessionsGeneration++;
                    }
                }
                if (stale) {
                    listener.onStatus("session/delete failed [" + sid
                            + "]: connection changed before agent confirmed");
                    return;
                }
                if (queuedDiscardedOnDelete) {
                    fireQueuedChanged(sid, false);
                }
                if (wasActive) {
                    // No replacement: suppression (set + persisted
                    // above) keeps loadOrNew session-less; the snapshot
                    // notification below drives the driver's reset.
                    listener.onStatus("No session");
                } else {
                    refreshAgentSessions(h);
                }
                listener.onAgentSessionsRefreshed(new ArrayList<>(snapshot));
            }
        }, new Consumer<JSONObject>() {
            @Override public void accept(JSONObject error) {
                boolean stale;
                synchronized (lock) {
                    stale = handle != h;
                }
                String message = stale
                        ? "connection changed before agent confirmed"
                        : (error == null ? "unknown error"
                                : error.optString("message", error.toString()));
                listener.onStatus("session/delete failed [" + sid + "]: " + message);
            }
        });
    }

    /**
     * Forks a session on the agent ({@code session/fork}, probe #55):
     * the fork copies the source's history up to the fork point and
     * continues independently. Only an agent-confirmed success mutates
     * local state — the fork joins the registry under the source's cwd
     * (the agent requires the source session's own cwd and rejects any
     * other with a directory-mismatch error) with the source's title
     * until the follow-up {@code session/list} refresh lands the
     * fork's own entry, and its confirmed config options are stored.
     * The active session does not change (which session the driver
     * opens is a UI decision, ticket #62). Any failure leaves the
     * registry untouched and surfaces as
     * {@code session/fork failed [<sessionId>]: ...}.
     */
    public void forkSession(final String sessionId) {
        final AcpHandle h = handle;
        final String sid = sessionId == null ? "" : sessionId;
        if (h == null || !h.isAlive()) {
            listener.onStatus("session/fork failed [" + sid + "]: acp not running");
            return;
        }
        if (sid.isEmpty()) {
            listener.onStatus("session/fork failed []: invalid session id");
            return;
        }
        SessionRegistry.SessionInfo info = registry.get(sid);
        final String cwd = info != null && info.cwd != null && !info.cwd.isEmpty()
                ? info.cwd : homeDir.getPath();
        final String sourceTitle = info == null ? null : info.title;
        // Forks inherit the source's grants (#26): pass them explicitly,
        // or the agent's replace-with-request activation drops them.
        final List<String> sourceDirs = getAdditionalDirectories(sid);
        h.client().forkSession(sid, cwd, null, sourceDirs,
                new Consumer<AcpClient.NewSessionResult>() {
            @Override public void accept(AcpClient.NewSessionResult result) {
                List<ConfigOptionInfo> stored;
                boolean stale;
                synchronized (lock) {
                    stale = handle != h;
                    stored = null;
                    if (!stale) {
                        registry.put(new SessionRegistry.SessionInfo(
                                result.sessionId, cwd, sourceTitle, sourceDirs));
                        registry.save();
                        // Supersede refreshes started before this fork
                        // (their snapshots predate it), mirroring
                        // createNewSession; the refresh below starts a
                        // fresh generation.
                        agentSessionsGeneration++;
                        stored = storeConfigOptionsLocked(result.sessionId,
                                result.configOptions);
                    }
                }
                if (stale) {
                    listener.onStatus("session/fork failed [" + sid
                            + "]: connection changed before agent confirmed");
                    return;
                }
                if (stored != null) {
                    listener.onConfigChanged(result.sessionId, stored);
                }
                refreshAgentSessions(h);
            }
        }, new Consumer<JSONObject>() {
            @Override public void accept(JSONObject error) {
                boolean stale;
                synchronized (lock) {
                    stale = handle != h;
                }
                String message = stale
                        ? "connection changed before agent confirmed"
                        : (error == null ? "unknown error"
                                : error.optString("message", error.toString()));
                listener.onStatus("session/fork failed [" + sid + "]: " + message);
            }
        });
    }

    /**
     * Resumes a session on the agent ({@code session/resume}, probe
     * #55): re-attaches it and returns its config options WITHOUT
     * replaying history — the driver already holds the timeline, so
     * unlike {@link #loadSession} nothing is re-streamed. On confirmed
     * success the session becomes active (and auto-create suppression
     * clears), exactly like load.
     */
    public void resumeSession(final String sessionId) {
        final AcpHandle h = handle;
        if (h == null || !h.isAlive()) {
            listener.onStatus("session/resume failed: acp not running");
            return;
        }
        SessionRegistry.SessionInfo info = registry.get(sessionId);
        String cwd = info != null && info.cwd != null ? info.cwd : homeDir.getPath();
        // Stored grants ride resume too (#26), same replace semantics
        // as load.
        h.client().resumeSession(sessionId, cwd, null,
                getAdditionalDirectories(sessionId), new Consumer<JSONObject>() {
            @Override public void accept(JSONObject r) {
                List<ConfigOptionInfo> stored;
                synchronized (lock) {
                    if (handle != h) return;
                    registry.setActive(sessionId);
                    registry.setSuppressAutoCreate(false);
                    registry.save();
                    stored = storeConfigOptionsLocked(sessionId,
                            ConfigOptionInfo.parseResult(r));
                }
                if (stored != null) listener.onConfigChanged(sessionId, stored);
            }
        }, errorConsumer("session/resume failed: "));
    }

    /**
     * Closes a session on the agent ({@code session/close}, probe #55):
     * detaches it and cancels any in-flight work / queued follow-up,
     * but — unlike delete — the session survives in the agent's list
     * (a never-prompted session is the exception: the agent discards
     * it instead of keeping an empty shell, and the next list refresh
     * prunes it locally). The registry entry and cached list snapshot
     * are kept either way; reopening goes through load/resume. When
     * the closed session was active, auto-create suppression is set
     * (persisted) so a respawn does not immediately re-attach it, and
     * {@code No session} surfaces like the delete-active path.
     * Failures surface as {@code session/close failed [<id>]: ...} and
     * change nothing.
     */
    public void closeSession(final String sessionId) {
        final AcpHandle h = handle;
        final String sid = sessionId == null ? "" : sessionId;
        if (h == null || !h.isAlive()) {
            listener.onStatus("session/close failed [" + sid + "]: acp not running");
            return;
        }
        if (sid.isEmpty()) {
            listener.onStatus("session/close failed []: invalid session id");
            return;
        }
        h.client().closeSession(sid, new Consumer<JSONObject>() {
            @Override public void accept(JSONObject r) {
                boolean wasActive;
                boolean stale;
                boolean queuedDiscardedOnClose = false;
                synchronized (lock) {
                    stale = handle != h;
                    wasActive = false;
                    if (!stale) {
                        queuedDiscardedOnClose =
                                queuedPromptBySession.remove(sid) != null;
                        transientStatusBySession.remove(sid);
                        wasActive = registry != null
                                && sid.equals(registry.getActiveId());
                        if (wasActive && registry != null) {
                            registry.setSuppressAutoCreate(true);
                            registry.save();
                        }
                        configOptionsBySession.remove(sid);
                    }
                }
                if (h.client() != null) {
                    h.client().discardPendingPermissions(sid);
                    h.client().discardPendingElicitations(sid);
                }
                if (stale) {
                    listener.onStatus("session/close failed [" + sid
                            + "]: connection changed before agent confirmed");
                    return;
                }
                if (queuedDiscardedOnClose) {
                    fireQueuedChanged(sid, false);
                }
                if (wasActive) {
                    listener.onStatus("No session");
                }
            }
        }, new Consumer<JSONObject>() {
            @Override public void accept(JSONObject error) {
                boolean stale;
                synchronized (lock) {
                    stale = handle != h;
                }
                String message = stale
                        ? "connection changed before agent confirmed"
                        : (error == null ? "unknown error"
                                : error.optString("message", error.toString()));
                listener.onStatus("session/close failed [" + sid + "]: " + message);
            }
        });
    }

    public void sendPrompt(final String sessionId, String text) {
        sendPrompt(sessionId, text, Collections.<Attachment>emptyList());
    }

    /**
     * Attachment-aware prompt (#22): {@code text} may be empty when
     * attachments are present (attachment-only prompt); the client
     * omits the empty text block and sends one {@code resource_link}
     * per staged file. Text-only callers keep the legacy wire shape.
     */
    public void sendPrompt(final String sessionId, String text,
                           List<Attachment> attachments) {
        AcpHandle h = handle;
        if (h == null || !h.isAlive()) {
            listener.onStatus("acp not running");
            listener.onPromptFinished(sessionId, "acp not running",
                    BackendListener.PromptOutcome.FAILED);
            return;
        }
        startPrompt(h, sessionId, text, attachments);
    }

    /**
     * Sends a follow-up message with steering semantics (probe #54):
     * <ul>
     *   <li>idle session — a normal prompt ({@link PromptDispatch#SENT});</li>
     *   <li>prompt in flight — first offered to the running turn via
     *       the agent's {@code _session/steering} extension
     *       ({@link PromptDispatch#STEERED} on an agent-confirmed
     *       injection);</li>
     *   <li>the agent answers {@code promptRequired} (its turn ended
     *       between our check and the steer), the steer request fails,
     *       or the outcome is anything unrecognized — the message is
     *       queued depth-1 per session
     *       ({@link PromptDispatch#QUEUED}, latest wins) and delivered
     *       exactly once as the next prompt when the in-flight prompt
     *       finishes (see {@link #onPromptDone}). A plain second
     *       {@code session/prompt} is never attempted: the agent
     *       rejects it while a prompt is active.</li>
     * </ul>
     * Permission/question cards are unaffected: they ride the running
     * turn and are never blocked behind the queue. Stop
     * ({@link #cancelPrompt}) discards the queued message. The
     * callback fires exactly once per call, synchronously for the
     * SENT/FAILED paths and when the steer settles otherwise.
     */
    public void sendPromptOrSteer(final String sessionId, final String text,
                                  final Consumer<PromptDispatch> onDispatch) {
        sendPromptOrSteer(sessionId, text,
                Collections.<Attachment>emptyList(), onDispatch);
    }

    /**
     * Attachment-aware steering (#22): identical dispatch rules, except
     * a message carrying attachments is never offered to the steering
     * extension (its prompt is text blocks; files must ride a real
     * prompt) — while a turn is in flight it queues directly and is
     * delivered as the next prompt with its links intact.
     */
    public void sendPromptOrSteer(final String sessionId, final String text,
                                  final List<Attachment> attachments,
                                  final Consumer<PromptDispatch> onDispatch) {
        final AcpHandle h = handle;
        if (h == null || !h.isAlive()) {
            listener.onStatus("acp not running");
            listener.onPromptFinished(sessionId, "acp not running",
                    BackendListener.PromptOutcome.FAILED);
            if (onDispatch != null) onDispatch.accept(PromptDispatch.FAILED);
            return;
        }
        boolean inFlight;
        synchronized (lock) {
            AcpHandle inFlightHandle = promptHandleBySession.get(sessionId);
            if (inFlightHandle != null && inFlightHandle != h) {
                // Registration from a dead connection generation: no
                // prompt is running on this handle, and its queued
                // follow-up (if any) can never be delivered by a prompt
                // on the new generation. Drop both, treat as idle.
                promptHandleBySession.remove(sessionId);
                queuedPromptBySession.remove(sessionId);
                inFlightHandle = null;
            }
            inFlight = inFlightHandle != null;
        }
        if (!inFlight) {
            startPrompt(h, sessionId, text, attachments);
            if (onDispatch != null) onDispatch.accept(PromptDispatch.SENT);
            return;
        }
        if (attachments != null && !attachments.isEmpty()) {
            // Files can't ride the steering extension's text prompt;
            // queue the whole message for the next real prompt (#22).
            queuePrompt(h, sessionId, text, attachments);
            if (onDispatch != null) onDispatch.accept(PromptDispatch.QUEUED);
            return;
        }
        h.client().steer(sessionId, text, new Consumer<AcpClient.SteerResult>() {
            @Override public void accept(AcpClient.SteerResult result) {
                if (result != null && result.isInjected()) {
                    if (onDispatch != null) onDispatch.accept(PromptDispatch.STEERED);
                } else {
                    queuePrompt(h, sessionId, text, attachments);
                    if (onDispatch != null) onDispatch.accept(PromptDispatch.QUEUED);
                }
            }
        }, new Consumer<JSONObject>() {
            @Override public void accept(JSONObject error) {
                // Unknown steer state (timeout/transport): queueing
                // guarantees exactly-once delivery as the next prompt
                // instead of dropping the message on an ambiguous error.
                queuePrompt(h, sessionId, text, attachments);
                if (onDispatch != null) onDispatch.accept(PromptDispatch.QUEUED);
            }
        });
    }

    /** True when a follow-up for {@code sessionId} is queued behind its
     *  in-flight prompt (depth-1; see {@link #sendPromptOrSteer}). */
    public boolean hasQueuedPrompt(String sessionId) {
        synchronized (lock) {
            return queuedPromptBySession.containsKey(sessionId);
        }
    }

    /**
     * Discards the queued follow-up for {@code sessionId} without
     * touching the in-flight prompt (#67 chip remove): the running
     * turn continues, the queued message is simply never delivered.
     * Returns true when a queued message was actually discarded.
     */
    public boolean discardQueuedPrompt(String sessionId) {
        boolean removed;
        synchronized (lock) {
            removed = queuedPromptBySession.remove(sessionId) != null;
        }
        if (removed) {
            fireQueuedChanged(sessionId, false);
        }
        return removed;
    }

    /** Queued-state transition notice (#67); fired outside {@code lock}
     *  so drivers may re-enter the backend from the callback. */
    private void fireQueuedChanged(String sessionId, boolean queued) {
        listener.onQueuedPromptChanged(sessionId, queued);
    }

    private void queuePrompt(AcpHandle h, String sessionId, String text,
                             List<Attachment> attachments) {
        boolean queued = false;
        synchronized (lock) {
            // Pin to the handle the in-flight prompt is registered on;
            // a steer that raced a respawn queues nothing deliverable.
            if (promptHandleBySession.get(sessionId) == h) {
                queuedPromptBySession.put(sessionId,
                        new QueuedPrompt(h, text, attachments));
                queued = true;
            }
        }
        if (queued) {
            fireQueuedChanged(sessionId, true);
        }
    }

    /** Registers and sends one text-only prompt on {@code promptHandle}. */
    private void startPrompt(final AcpHandle promptHandle, final String sessionId,
                             String text) {
        startPrompt(promptHandle, sessionId, text,
                Collections.<Attachment>emptyList());
    }

    /** Registers and sends one prompt (with attachments, #22). */
    private void startPrompt(final AcpHandle promptHandle, final String sessionId,
                             String text, final List<Attachment> attachments) {
        synchronized (lock) {
            promptHandleBySession.put(sessionId, promptHandle);
        }
        // #40: schedule the bounded during-prompt title refreshes
        // before sending, so the delays are measured from prompt
        // start and a semantic title assigned mid-generation lands
        // while this prompt is still in flight. One scheduling per
        // prompt call -- never per streamed chunk.
        scheduleTitleRefreshDuringPrompt(promptHandle, sessionId);
        promptHandle.client().prompt(sessionId, text, attachments,
                new Consumer<JSONObject>() {
            @Override public void accept(JSONObject r) {
                String stopReason = r == null ? "end_turn"
                        : r.optString("stopReason", "end_turn");
                onPromptDone(promptHandle, sessionId, stopReason,
                        classifyStopReason(stopReason));
            }
        }, new Consumer<JSONObject>() {
            @Override public void accept(JSONObject error) {
                String message = error == null ? "prompt error"
                    : error.optString("message", error.toString());
                listener.onStatus("prompt error: " + message);
                onPromptDone(promptHandle, sessionId, message,
                        BackendListener.PromptOutcome.FAILED);
            }
        });
    }

    /**
     * Maps an ACP prompt result stop reason into the typed outcome:
     * {@code end_turn} (or absent) is success, {@code cancel} is a
     * backend-visible cancel, and every other non-normal stop reason
     * (max tokens/requests, timeout, unknown) is a failure.
     */
    static BackendListener.PromptOutcome classifyStopReason(String stopReason) {
        if (stopReason == null) return BackendListener.PromptOutcome.SUCCESS;
        String trimmed = stopReason.trim();
        if (trimmed.isEmpty() || trimmed.equalsIgnoreCase("end_turn")) {
            return BackendListener.PromptOutcome.SUCCESS;
        }
        if (trimmed.equalsIgnoreCase("cancel")) {
            return BackendListener.PromptOutcome.CANCELLED;
        }
        return BackendListener.PromptOutcome.FAILED;
    }

    /**
     * Prompt-completion exit (#24): notify first (the driver clears its
     * in-flight state), then schedule the bounded post-prompt title
     * refreshes on the handle the prompt ran on — retained as the
     * backstop for titles that only land at/after completion (#40).
     * The dead-handle path in {@link #sendPrompt} deliberately does
     * not come through here: there is no live handle to refresh
     * against. One exception (#54): when a follow-up is queued behind
     * this prompt it is delivered first and the notification is
     * deferred to that prompt's own completion (inline below).
     */
    private void onPromptDone(AcpHandle h, String sessionId, String reason,
                              BackendListener.PromptOutcome outcome) {
        if (h != null && h.client() != null) {
            h.client().discardPendingPermissions(sessionId);
            h.client().discardPendingElicitations(sessionId);
        }
        // Transient retry/compaction status never outlives its prompt
        // (#20): a retry pending at finish and a failed compaction from
        // this turn both clear here (the agent's own clear markers cover
        // the retry-fires case mid-turn).
        clearTransientStatus(sessionId);
        // Queued follow-up delivery (#54): a message queued behind
        // this prompt (see sendPromptOrSteer) is consumed exactly
        // once here. Delivery requires the same live handle the queue
        // was pinned to and a non-cancelled outcome (Stop discards
        // the queue in cancelPrompt, and a cancelled finish consumes
        // nothing); a stale-generation entry is dropped, never
        // delivered on a newer connection. When delivering, the
        // turn continues from the driver's perspective: no
        // onPromptFinished fires for the superseded prompt (its
        // status/wakelock bookkeeping in the service layer likewise
        // stays in-flight), and the queued prompt's own finish fires
        // the single completion callback.
        QueuedPrompt queuedToDeliver = null;
        boolean hadQueued = false;
        synchronized (lock) {
            if (promptHandleBySession.get(sessionId) == h) {
                promptHandleBySession.remove(sessionId);
            }
            QueuedPrompt queued = queuedPromptBySession.get(sessionId);
            if (queued != null) {
                queuedPromptBySession.remove(sessionId);
                hadQueued = true;
                if (outcome != BackendListener.PromptOutcome.CANCELLED
                        && queued.handle == h && h != null
                        && handle == h && h.isAlive()) {
                    queuedToDeliver = queued;
                }
            }
        }
        if (hadQueued) {
            // The queue emptied here either way (#67): delivered as
            // the next prompt below, or discarded (cancelled finish
            // or a stale-generation entry that never delivers).
            fireQueuedChanged(sessionId, false);
        }
        if (queuedToDeliver != null) {
            // Delivery keys on the queued message object, not its text:
            // an attachment-only queued prompt legitimately has "" text
            // (#22) and must still deliver with its links.
            startPrompt(h, sessionId, queuedToDeliver.text,
                    queuedToDeliver.attachments);
            return;
        }
        listener.onPromptFinished(sessionId, reason, outcome);
        scheduleTitleRefreshAfterPrompt(h, sessionId);
    }

    /** #40 during-prompt attempts: scheduled at prompt start (from
     *  {@link #sendPrompt}), measured from prompt start, so a title
     *  assigned mid-generation lands while the prompt is in flight. */
    private void scheduleTitleRefreshDuringPrompt(final AcpHandle h,
                                                  final String sessionId) {
        scheduleTitleRefresh(h, sessionId, true);
    }

    /** #24 finish-time backstop attempts, measured from completion. */
    private void scheduleTitleRefreshAfterPrompt(final AcpHandle h,
                                                 final String sessionId) {
        scheduleTitleRefresh(h, sessionId, false);
    }

    /**
     * Schedules one {@code session/list} refresh per configured delay,
     * so an agent-generated semantic title lands in the registry (and
     * fires {@code onAgentSessionsRefreshed} through the normal apply
     * path) shortly after prompting — no sheet reopen needed. Each
     * attempt re-checks, under {@code lock}, that the backend is still
     * running and {@code h} is still the current alive handle before
     * refreshing, so a stale attempt after stop/respawn dies silently
     * instead of emitting a spurious "acp not running" status; the
     * refresh's own generation guard supersedes attempts overtaken by
     * a delete/creation/newer refresh.
     *
     * <p>Semantic-title guard (#40): scheduling is skipped entirely
     * when the session already carries a semantic title, and each
     * attempt re-checks at fire time, so attempts stop once a refresh
     * lands the title (already-titled sessions incur no extra list
     * traffic or visible churn). Attempts stay bounded: the
     * configured delays per prompt phase, scheduled once per prompt
     * call, never per streamed chunk.
     */
    private void scheduleTitleRefresh(final AcpHandle h,
                                      final String sessionId,
                                      final boolean duringPrompt) {
        if (h == null) return;
        final long[] delays;
        final ScheduledExecutorService scheduler;
        synchronized (lock) {
            if (!running) return;
            if (hasSemanticTitleLocked(sessionId)) return;
            delays = duringPrompt ? titleRefreshInFlightDelaysMs
                    : titleRefreshDelaysMs;
            scheduler = titleRefreshSchedulerLocked();
        }
        if (delays == null) return;
        for (long delayMs : delays) {
            try {
                scheduler.schedule(new Runnable() {
                    @Override public void run() {
                        synchronized (lock) {
                            if (!running || handle != h || !h.isAlive()) return;
                            if (hasSemanticTitleLocked(sessionId)) return;
                        }
                        refreshAgentSessions(h);
                    }
                }, Math.max(0L, delayMs), TimeUnit.MILLISECONDS);
            } catch (RejectedExecutionException ignored) {
                // Scheduler shut down concurrently (stop): the backend
                // is going away, so dropping the attempt is correct.
            }
        }
    }

    /**
     * Caller holds {@code lock}. True when the session's latest known
     * title (registry first, then the cached agent snapshot the
     * registry is merged from) is semantic: present and not the
     * server placeholder shape. Unknown sessions, missing titles, and
     * placeholders are not semantic, so their refresh attempts proceed.
     */
    private boolean hasSemanticTitleLocked(String sessionId) {
        if (sessionId == null || sessionId.isEmpty()) return false;
        String title = null;
        if (registry != null) {
            SessionRegistry.SessionInfo info = registry.get(sessionId);
            if (info != null) title = info.title;
        }
        if (title == null) {
            for (AgentSessionInfo info : agentSessions) {
                if (sessionId.equals(info.sessionId)) {
                    title = info.title;
                    break;
                }
            }
        }
        return title != null && !title.isEmpty() && !isPlaceholderTitle(title);
    }

    /**
     * The server placeholder shape {@code New session - <ISO-8601
     * timestamp>}, mirroring {@code SessionTitle.isPlaceholder} in the
     * home (UI) package: the backend layer deliberately does not
     * depend on that UI helper, and the shape is a fixed server-side
     * protocol constant. Keep the two in step if the placeholder
     * shape ever changes.
     */
    private static boolean isPlaceholderTitle(String title) {
        if (title == null || !title.startsWith("New session - ")) return false;
        String remainder = title.substring("New session - ".length());
        return remainder.matches("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}.*");
    }

    /** Caller holds {@code lock}. Lazily creates the daemon scheduler
     *  (recreated after a stop/start cycle shut the previous one down). */
    private ScheduledExecutorService titleRefreshSchedulerLocked() {
        if (titleRefreshScheduler == null || titleRefreshScheduler.isShutdown()) {
            titleRefreshScheduler = Executors.newSingleThreadScheduledExecutor(
                    new ThreadFactory() {
                        @Override public Thread newThread(Runnable r) {
                            Thread t = new Thread(r, "samura-title-refresh");
                            t.setDaemon(true);
                            return t;
                        }
                    });
        }
        return titleRefreshScheduler;
    }

    public void cancelPrompt(String sessionId) {
        // Stop discards the queued follow-up (#54/#67): a cancelled
        // turn must never deliver the message queued behind it.
        boolean hadQueued;
        synchronized (lock) {
            hadQueued = queuedPromptBySession.remove(sessionId) != null;
        }
        if (hadQueued) {
            fireQueuedChanged(sessionId, false);
        }
        // Stop also clears transient retry/compaction status (#20) no
        // matter how the cancel settles agent-side.
        clearTransientStatus(sessionId);
        AcpHandle h = handle;
        if (h != null && h.client() != null) {
            h.client().discardPendingPermissions(sessionId);
            h.client().discardPendingElicitations(sessionId);
            h.client().cancelSession(sessionId);
        }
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
        final long generation;
        synchronized (lock) {
            generation = ++spawnGeneration;
        }
        // A fresh attempt is a download attempt unless the previous one
        // already verified a binary (PREPARING: spawn/initialize retries
        // stay in PREPARING, spec §4 — progress must not regress the phase
        // within such an attempt). A READY backend whose acp died starts a
        // genuinely fresh attempt: beginDownload() must supersede READY,
        // because provision-failure publishing (setPaused) does not change
        // the phase and would otherwise leave a stale READY+paused state.
        ProvisioningState.Phase phase = provisioningState.snapshot().phase;
        if (phase != ProvisioningState.Phase.PREPARING) {
            provisioningState.beginDownload();
        }
        final BinaryProvisioner.Result provisioned;
        try {
            provisioned = provisioner.ensureInstalled();
        } catch (RuntimeException e) {
            listener.onStatus("opencode provisioning failed: " + e.getMessage());
            handleProvisionRuntimeFailure();
            return;
        }
        if (provisioned == null || !provisioned.isReady()) {
            listener.onStatus("opencode binary unavailable"
                + (provisioned != null ? ": " + provisioned.message : ""));
            handleProvisionFailure(provisioned);
            return;
        }
        // Any READY* outcome resets the consecutive checksum and
        // provisioner-RuntimeException counters.
        synchronized (lock) {
            consecutiveChecksumFailures = 0;
            consecutiveProvisionRuntimeFailures = 0;
        }
        // Verified but not yet spawned/initialized.
        provisioningState.preparing("Preparing OpenCode…");
        final AcpHandle h;
        try {
            h = acpFactory.spawn(interceptingListener(listener),
                    provisioned.binary);
        } catch (Exception e) {
            listener.onStatus("acp spawn failed: " + e.getMessage());
            handleInitFailure();
            return;
        }
        synchronized (lock) {
            if (!running || generation != spawnGeneration) {
                h.destroy();
                return;
            }
            handle = h;
        }
        h.client().initialize(new Consumer<JSONObject>() {
            @Override public void accept(JSONObject r) {
                boolean stale;
                synchronized (lock) {
                    stale = generation != spawnGeneration || handle != h;
                    if (!stale) {
                        restartDelayMs = pollIntervalMs;
                        nextRetryAtMs = 0;
                        consecutiveChecksumFailures = 0;
                        consecutiveProvisionRuntimeFailures = 0;
                        consecutiveInitFailures = 0;
                        // A fresh connection generation carries no
                        // transient status from the dead one (#20).
                        transientStatusBySession.clear();
                    }
                }
                if (stale) {
                    if (h.isAlive()) h.destroy();
                    return;
                }
                synchronized (lock) {
                    resolveActiveProjectLocked();
                }
                loadOrNew(h);
                refreshAgentSessions(h);
                pruneOldVersions(provisioned.binary);
                listener.onStatus("acp ready");
                provisioningState.ready();
            }
        }, new Consumer<JSONObject>() {
            @Override public void accept(JSONObject error) {
                boolean stale;
                synchronized (lock) {
                    stale = generation != spawnGeneration || handle != h;
                    if (!stale) handle = null;
                }
                if (stale) {
                    if (h.isAlive()) h.destroy();
                    return;
                }
                listener.onStatus("acp initialize failed: "
                    + error.optString("message", error.toString()));
                h.destroy();
                handleInitFailure();
            }
        });
    }

    /**
     * Publishes a paused download state without losing already-reported
     * cumulative bytes. {@code setPaused} alone never changes the phase, so
     * when this attempt entered from PREPARING (the entry guard in
     * {@code spawnAndInitialize} skipped {@code beginDownload()}) and the
     * provisioner then failed before any progress, the phase must first be
     * moved to OPENCODE_DOWNLOAD — otherwise the snapshot wedges at
     * PREPARING+paused. When the phase is already OPENCODE_DOWNLOAD (the
     * normal entry/progress case) {@code beginDownload()} is skipped so the
     * paused snapshot keeps its bytesDownloaded/totalBytes.
     */
    private void publishPausedDownload(String detail) {
        if (provisioningState.snapshot().phase
                != ProvisioningState.Phase.OPENCODE_DOWNLOAD) {
            provisioningState.beginDownload();
        }
        provisioningState.setPaused(true, detail);
    }

    /**
     * Counts a provisioner RuntimeException like a checksum failure: the
     * first failures publish a paused download and retry on the 60 s
     * floor, but the streak is bounded — at the bound auto-retries halt
     * (same shape as the checksum bound) instead of retrying forever.
     */
    private void handleProvisionRuntimeFailure() {
        boolean halted;
        synchronized (lock) {
            consecutiveProvisionRuntimeFailures++;
            halted = consecutiveProvisionRuntimeFailures
                    >= MAX_CONSECUTIVE_PROVISION_RUNTIME_FAILURES;
            if (halted) provisioningHalted = true;
        }
        if (halted) {
            provisioningState.failed("OpenCode download keeps failing", true);
        } else {
            publishPausedDownload("Waiting for connection…");
            scheduleProvisionRetry();
        }
    }

    /**
     * Publishes a FAILED provisioner outcome into the provisioning state
     * (spec §4) and schedules the next attempt, halting auto-retries when
     * a bound is reached. The halt flag is set before FAILED is published
     * so observers reacting to FAILED (e.g. retryProvisioning) and the
     * watcher both see a consistent state.
     */
    private void handleProvisionFailure(BinaryProvisioner.Result provisioned) {
        BinaryProvisioner.Result.FailureKind kind = provisioned != null
                && provisioned.failureKind != null
                ? provisioned.failureKind
                : BinaryProvisioner.Result.FailureKind.NONE;
        switch (kind) {
            case CHECKSUM: {
                boolean halted;
                synchronized (lock) {
                    consecutiveChecksumFailures++;
                    halted = consecutiveChecksumFailures
                            >= MAX_CONSECUTIVE_CHECKSUM_FAILURES;
                    if (halted) provisioningHalted = true;
                }
                if (halted) {
                    provisioningState.failed(
                            "Download keeps failing verification", true);
                } else {
                    publishPausedDownload(
                            "Download verification failed — retrying");
                    scheduleProvisionRetry();
                }
                break;
            }
            case TERMINAL: {
                synchronized (lock) {
                    provisioningHalted = true;
                }
                provisioningState.failed(provisioned.message, true);
                break;
            }
            case EXTRACT: {
                publishPausedDownload(provisioned.message != null
                        ? provisioned.message : "Waiting for connection…");
                scheduleProvisionRetry();
                break;
            }
            case DOWNLOAD:
            case NONE:
            default: {
                // NONE here means an unspecified FAILED outcome (or a null
                // result): treat it as a transient download pause.
                publishPausedDownload("Waiting for connection…");
                scheduleProvisionRetry();
                break;
            }
        }
    }

    /**
     * Counts a spawn/initialize failure; at the bound, halts auto-retries
     * and publishes FAILED. Below the bound the existing backoff applies.
     */
    private void handleInitFailure() {
        boolean halted;
        synchronized (lock) {
            consecutiveInitFailures++;
            halted = consecutiveInitFailures >= MAX_CONSECUTIVE_INIT_FAILURES;
            if (halted) provisioningHalted = true;
        }
        if (halted) {
            provisioningState.failed("OpenCode keeps failing to start", true);
        } else {
            scheduleRetry();
        }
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
        // User deleted the active session and chose no session:
        // stay session-less across (re)spawns. READY is published by
        // the initialize-ok consumer regardless (this call is
        // fire-and-forget from it), and explicit new/load paths are
        // the only way back to a session.
        if (registry.isSuppressAutoCreate()) return;
        String active = registry.getActiveId();
        SessionRegistry.SessionInfo info = active == null ? null : registry.get(active);
        if (info != null) {
            final String activeId = active;
            // Grants ride the respawn load too (#26), or the agent's
            // replace-with-request activation would drop them.
            h.client().loadSession(active, info.cwd, null,
                    getAdditionalDirectories(active), new Consumer<JSONObject>() {
                @Override public void accept(JSONObject r) {
                    List<ConfigOptionInfo> stored;
                    synchronized (lock) {
                        if (handle != h) return;
                        stored = storeConfigOptionsLocked(activeId,
                                ConfigOptionInfo.parseResult(r));
                    }
                    if (stored != null) listener.onConfigChanged(activeId, stored);
                }
            }, new Consumer<JSONObject>() {
                @Override public void accept(JSONObject e) {
                    createNewSession(h, activeProjectCwd());
                }
            });
        } else {
            createNewSession(h, activeProjectCwd());
        }
    }

    private void createNewSession(final AcpHandle h, final String cwd) {
        h.client().newSessionFull(cwd, new Consumer<AcpClient.NewSessionResult>() {
            @Override public void accept(AcpClient.NewSessionResult result) {
                List<ConfigOptionInfo> stored;
                synchronized (lock) {
                    if (handle != h) return;
                    String sessionId = result.sessionId;
                    registry.put(new SessionRegistry.SessionInfo(sessionId, cwd, null));
                    registry.setActive(sessionId);
                    // Clearing here (confirmed creation only, the
                    // single site every explicit newSession funnel
                    // passes through) means a failed session/new
                    // leaves suppression intact, and the suppressed
                    // loadOrNew path — which returns before ever
                    // calling this — can never clear it by itself.
                    registry.setSuppressAutoCreate(false);
                    registry.save();
                    // Supersede refreshes started before this creation
                    // (their snapshots predate the new session; the
                    // refresh below starts a fresh generation).
                    agentSessionsGeneration++;
                    stored = storeConfigOptionsLocked(sessionId, result.configOptions);
                }
                if (stored != null) listener.onConfigChanged(result.sessionId, stored);
                // #36: start on the last manually selected model, applied
                // internally after the server defaults are stored/shown;
                // the chip settles only on agent confirmation.
                applyRememberedModel(h, result.sessionId, stored);
                // Titles only ever arrive via session/list (#20), so a
                // fresh session's entry is picked up by this refresh.
                refreshAgentSessions(h);
            }
        }, errorConsumer("session/new failed: "));
    }

    /**
     * Fire-and-forget #36 apply for a just-created session: when a model
     * is remembered, offer it, and the new session's options neither show
     * it current nor offer it, surface a readable status and leave the
     * session on the server default (the remembered value is kept).
     */
    private void applyRememberedModel(final AcpHandle h, final String sessionId,
                                      List<ConfigOptionInfo> stored) {
        final String remembered = registry.getRememberedModelId();
        if (remembered == null || remembered.isEmpty()) return;
        ConfigOptionInfo model = ConfigOptionInfo.findById(stored, MODEL_CONFIG_ID);
        boolean offered = false;
        if (model != null) {
            for (ConfigOptionInfo.ConfigOptionValue option : model.options) {
                if (remembered.equals(option.value)) {
                    offered = true;
                    break;
                }
            }
        }
        if (!offered) {
            listener.onStatus("remembered model unavailable: " + remembered);
            return;
        }
        if (remembered.equals(model.currentValue)) return;
        h.client().setConfigOption(sessionId, MODEL_CONFIG_ID, remembered,
                new Consumer<JSONObject>() {
                    @Override public void accept(JSONObject r) {
                        List<ConfigOptionInfo> confirmed;
                        synchronized (lock) {
                            if (handle != h) return;
                            confirmed = storeConfigOptionsLocked(sessionId,
                                    ConfigOptionInfo.parseResult(r));
                        }
                        if (confirmed != null) {
                            listener.onConfigChanged(sessionId, confirmed);
                        } else {
                            listener.onStatus("remembered model unavailable: "
                                    + remembered);
                        }
                    }
                }, new Consumer<JSONObject>() {
                    @Override public void accept(JSONObject error) {
                        synchronized (lock) {
                            if (handle != h) return;
                        }
                        String message = error == null ? "unknown error"
                                : error.optString("message", error.toString());
                        listener.onStatus(
                                "session/set_config_option failed [" + sessionId
                                        + "]: " + message);
                    }
                });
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
                        if (provisioningHalted) continue;
                        if (System.currentTimeMillis() < nextRetryAtMs) continue;
                        boolean liveHandleDied = h != null;
                        synchronized (lock) {
                            if (handle == h) handle = null;
                        }
                        if (liveHandleDied) {
                            listener.onBackendHandleLost();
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
