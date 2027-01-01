package com.termux.app;

import android.annotation.SuppressLint;
import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.res.Resources;
import android.net.Uri;
import android.net.wifi.WifiManager;
import android.provider.OpenableColumns;
import android.os.Binder;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.StatFs;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.R;
import com.termux.app.event.SystemEventReceiver;
import com.termux.app.terminal.TermuxTerminalSessionActivityClient;
import com.termux.app.terminal.TermuxTerminalSessionServiceClient;
import com.termux.shared.termux.plugins.TermuxPluginUtils;
import com.termux.shared.data.IntentUtils;
import com.termux.shared.net.uri.UriUtils;
import com.termux.shared.errors.Errno;
import com.termux.shared.shell.ShellUtils;
import com.termux.shared.shell.command.runner.app.AppShell;
import com.termux.shared.termux.settings.properties.TermuxAppSharedProperties;
import com.termux.shared.termux.shell.command.environment.TermuxShellEnvironment;
import com.termux.shared.termux.shell.TermuxShellUtils;
import com.termux.shared.termux.TermuxConstants;
import com.termux.shared.termux.TermuxConstants.TERMUX_APP.TERMUX_ACTIVITY;
import com.termux.shared.termux.TermuxConstants.TERMUX_APP.TERMUX_SERVICE;
import com.termux.shared.termux.settings.preferences.TermuxAppSharedPreferences;
import com.termux.shared.termux.shell.TermuxShellManager;
import com.termux.shared.termux.shell.command.runner.terminal.TermuxSession;
import com.termux.shared.termux.terminal.TermuxTerminalSessionClientBase;
import com.termux.shared.logger.Logger;
import com.termux.shared.notification.NotificationUtils;
import com.termux.shared.android.PermissionUtils;
import com.termux.shared.data.DataUtils;
import com.termux.shared.shell.command.ExecutionCommand;
import com.termux.shared.shell.command.ExecutionCommand.Runner;
import com.termux.shared.shell.command.ExecutionCommand.ShellCreateMode;
import com.termux.terminal.TerminalEmulator;
import com.termux.terminal.TerminalSession;
import com.termux.terminal.TerminalSessionClient;
import com.termux.app.backend.AgentAttention;
import com.termux.app.backend.Attachment;
import com.termux.app.backend.AttachmentStore;
import com.termux.app.backend.AgentSessionInfo;
import com.termux.app.backend.AgentStatus;
import com.termux.app.backend.BackendListener;
import com.termux.app.backend.BinaryProvisioner;
import com.termux.app.backend.ConfigOptionInfo;
import com.termux.app.backend.ModelCatalog;
import com.termux.app.backend.EnvBuilder;
import com.termux.app.backend.Projects;
import com.termux.app.backend.ProvisioningState;
import com.termux.app.backend.SamuraBackend;
import com.termux.app.backend.SessionRegistry;
import com.termux.app.backend.TurnWakeLockPolicy;
import com.termux.app.home.SessionTitle;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

/**
 * A service holding a list of {@link TermuxSession} in {@link TermuxShellManager#mTermuxSessions} and background {@link AppShell}
 * in {@link TermuxShellManager#mTermuxTasks}, showing a foreground notification while running so that it is not terminated.
 * The user interacts with the session through {@link TermuxActivity}, but this service may outlive
 * the activity when the user or the system disposes of the activity. In that case the user may
 * restart {@link TermuxActivity} later to yet again access the sessions.
 * <p/>
 * In order to keep both terminal sessions and spawned processes (who may outlive the terminal sessions) alive as long
 * as wanted by the user this service is a foreground service, {@link Service#startForeground(int, Notification)}.
 * <p/>
 * Optionally may hold a wake and a wifi lock, in which case that is shown in the notification - see
 * {@link #buildNotification()}.
 */
public final class TermuxService extends Service implements AppShell.AppShellClient, TermuxSession.TermuxSessionClient {

    /** This service is only bound from inside the same process and never uses IPC. */
    class LocalBinder extends Binder {
        public final TermuxService service = TermuxService.this;
    }

    private final IBinder mBinder = new LocalBinder();

    private final Handler mHandler = new Handler();


    /** The full implementation of the {@link TerminalSessionClient} interface to be used by {@link TerminalSession}
     * that holds activity references for activity related functions.
     * Note that the service may often outlive the activity, so need to clear this reference.
     */
    private TermuxTerminalSessionActivityClient mTermuxTerminalSessionActivityClient;

    /** The basic implementation of the {@link TerminalSessionClient} interface to be used by {@link TerminalSession}
     * that does not hold activity references and only a service reference.
     */
    private final TermuxTerminalSessionServiceClient mTermuxTerminalSessionServiceClient = new TermuxTerminalSessionServiceClient(this);

    /**
     * Termux app shared properties manager, loaded from termux.properties
     */
    private TermuxAppSharedProperties mProperties;

    /**
     * Termux app shell manager
     */
    private TermuxShellManager mShellManager;

    /** Samura backend: owns the provisioned binary + single `opencode acp` process. */
    private SamuraBackend mSamuraBackend;

    /**
     * Backend-owned provisioning state for the setup sequence. Built once
     * here (service lifetime) so it exists before the backend finishes
     * starting on its thread; the same instance is handed to the backend
     * and fed by the provisioner's progress sink.
     */
    private final ProvisioningState mProvisioningState = new ProvisioningState();

    /** Sticky status + pop policy state (#46/#49). */
    private final AgentStatus mAgentStatus = new AgentStatus();
    private final TurnWakeLockPolicy mTurnWakeLockPolicy = new TurnWakeLockPolicy();
    private final Set<String> mUserCancelledSessions =
            Collections.synchronizedSet(new HashSet<String>());
    private final Set<String> mHandleLostFailedSessions =
            Collections.synchronizedSet(new HashSet<String>());
    private AgentNotifier mAgentNotifier;
    private final Object mAgentNotifyLock = new Object();
    private PowerManager.WakeLock mTurnWakeLock;
    private static final long TURN_WAKE_LOCK_TIMEOUT_MS = 3_600_000L;
    private volatile boolean mServiceDestroyed;
    private volatile boolean mAgentUiResumed;
    private volatile String mAgentUiSessionId;

    private final ProvisioningState.Listener mProvisioningListener =
            new ProvisioningState.Listener() {
                @Override public void onProvisioningState(ProvisioningState.Snapshot snapshot) {
                    synchronized (mAgentNotifyLock) {
                        mAgentStatus.provisioning(snapshot.phase);
                        updateNotification();
                    }
                }
            };

    /** UI-layer listener registered by whichever activity drives the backend. */
    private volatile BackendListener mBackendDriverListener;

    private final BackendListener mBackendListener = new BackendListener() {
        @Override public void onStatus(String status) {
            Logger.logInfo(LOG_TAG, "[samura] " + status);
            BackendListener driver = mBackendDriverListener;
            if (driver != null) driver.onStatus(status);
        }

        @Override public void onUpdate(JSONObject params) {
            BackendListener driver = mBackendDriverListener;
            if (driver != null) driver.onUpdate(params);
        }

        @Override public void onPermissionRequest(String requestId, String sessionId,
                                                  JSONArray options, JSONObject raw) {
            BackendListener driver = mBackendDriverListener;
            if (driver != null) driver.onPermissionRequest(requestId, sessionId, options, raw);
            synchronized (mAgentNotifyLock) {
                String toolTitle = AgentAttention.toolTitleFromRaw(raw);
                mAgentStatus.permissionRequested(sessionId, requestId, toolTitle);
                mTurnWakeLockPolicy.onPermissionRequested(sessionId, requestId);
                applyTurnWakeLockLocked();
                postAttentionLocked(sessionId, requestId,
                        AgentAttention.Event.PERMISSION, toolTitle, null);
                updateNotification();
            }
        }

        @Override public void onElicitationRequest(String requestId, String sessionId,
                                                   JSONObject schema, JSONObject raw) {
            BackendListener driver = mBackendDriverListener;
            if (driver != null) driver.onElicitationRequest(requestId, sessionId, schema, raw);
            synchronized (mAgentNotifyLock) {
                JSONObject params = raw == null ? null : raw.optJSONObject("params");
                String title = params == null ? "" : params.optString("message", "");
                mAgentStatus.elicitationRequested(sessionId, requestId, title);
                mTurnWakeLockPolicy.onElicitationRequested(sessionId, requestId);
                applyTurnWakeLockLocked();
                postAttentionLocked(sessionId, requestId,
                        AgentAttention.Event.QUESTION, title, null);
                updateNotification();
            }
        }

        @Override public void onPromptFinished(String sessionId, String stopReasonOrError) {
            BackendListener driver = mBackendDriverListener;
            if (driver != null) driver.onPromptFinished(sessionId, stopReasonOrError);
        }

        @Override public void onPromptFinished(String sessionId, String stopReasonOrError,
                                               PromptOutcome outcome) {
            BackendListener driver = mBackendDriverListener;
            if (driver != null) {
                driver.onPromptFinished(sessionId, stopReasonOrError, outcome);
            }
            synchronized (mAgentNotifyLock) {
                if (mHandleLostFailedSessions.remove(sessionId)) return;
                boolean userCancelled = mUserCancelledSessions.remove(sessionId);
                AgentAttention.Event event = AgentAttention.classifyPromptOutcome(
                        userCancelled, outcome);
                mTurnWakeLockPolicy.onPromptFinished(sessionId);
                applyTurnWakeLockLocked();
                String title = sessionTitle(sessionId);
                AgentNotifier notifier = mAgentNotifier;
                if (event == AgentAttention.Event.CANCELLED) {
                    mAgentStatus.promptCancelled(sessionId);
                    if (notifier != null) notifier.cancelSession(sessionId);
                } else if (event == AgentAttention.Event.FAILED) {
                    mAgentStatus.promptFinished(sessionId, true, title,
                            stopReasonOrError);
                    if (mAgentUiResumed && notifier != null) {
                        notifier.cancelSession(sessionId);
                    }
                    postAttentionLocked(sessionId, null,
                            AgentAttention.Event.FAILED, null, stopReasonOrError);
                } else {
                    mAgentStatus.promptFinished(sessionId, false, title, null);
                    if (mAgentUiResumed && notifier != null) {
                        notifier.cancelSession(sessionId);
                    }
                    postAttentionLocked(sessionId, null,
                            AgentAttention.Event.FINISHED, null, null);
                }
                updateNotification();
            }
        }

        @Override public void onBackendHandleLost() {
            handleBackendHandleLost();
        }

        @Override public void onConfigChanged(String sessionId,
                                              List<ConfigOptionInfo> options) {
            BackendListener driver = mBackendDriverListener;
            if (driver != null) driver.onConfigChanged(sessionId, options);
        }

        @Override public void onConfigFailed(String sessionId, String configId,
                                             String message) {
            BackendListener driver = mBackendDriverListener;
            if (driver != null) driver.onConfigFailed(sessionId, configId, message);
        }

        @Override public void onSessionStatus(String sessionId, String status) {
            BackendListener driver = mBackendDriverListener;
            if (driver != null) driver.onSessionStatus(sessionId, status);
        }

        @Override public void onQueuedPromptChanged(String sessionId, boolean queued) {
            BackendListener driver = mBackendDriverListener;
            if (driver != null) driver.onQueuedPromptChanged(sessionId, queued);
        }

        @Override public void onAgentSessionsRefreshed(List<AgentSessionInfo> sessions) {
            BackendListener driver = mBackendDriverListener;
            if (driver != null) driver.onAgentSessionsRefreshed(sessions);
            if (sessions == null) return;
            synchronized (mAgentNotifyLock) {
                boolean statusChanged = false;
                for (AgentSessionInfo info : sessions) {
                    if (info == null || info.sessionId == null) continue;
                    if (info.title == null || info.title.trim().isEmpty()) continue;
                    String title = SessionTitle.displayTitle(info.title);
                    if (mAgentStatus.updateTerminalTitle(info.sessionId, title)) {
                        statusChanged = true;
                    }
                    AgentNotifier notifier = mAgentNotifier;
                    if (notifier != null) {
                        notifier.updateDoneTitle(info.sessionId, title);
                    }
                }
                if (statusChanged) updateNotification();
            }
        }
    };

    public SamuraBackend getSamuraBackend() {
        return mSamuraBackend;
    }

    public ProvisioningState getProvisioningState() {
        return mProvisioningState;
    }

    public void retryProvisioning() {
        if (mSamuraBackend != null) mSamuraBackend.retryProvisioning();
    }

    /**
     * Forwards installer bootstrap progress into the service-owned state.
     * Guarded under the state monitor (see {@link #isBootstrapPublishablePhase()})
     * so a stale installer event can never regress a phase the backend has
     * already advanced (in particular READY, which only follows a
     * successful initialize).
     */
    public void publishBootstrapProgress(int entriesExtracted) {
        synchronized (mProvisioningState) {
            if (isBootstrapPublishablePhase()) {
                mProvisioningState.bootstrapProgress(entriesExtracted);
            }
        }
    }

    /** Forwards an installer bootstrap failure into the service-owned state. */
    public void publishBootstrapFailed(String detail) {
        synchronized (mProvisioningState) {
            if (isBootstrapPublishablePhase()) {
                mProvisioningState.bootstrapFailed(detail, true);
            }
        }
    }

    /**
     * Forwards the installer completion edge into the service-owned state.
     * Completion is deliberately not READY (READY only follows a successful
     * backend initialize): from BOOTSTRAP it is mapped to PREPARING, the
     * transition edge out of bootstrap, and is a no-op once the backend has
     * advanced beyond BOOTSTRAP/FAILED. The backend supersedes PREPARING
     * immediately when applicable — its download progress publishes OPENCODE_DOWNLOAD
     * directly and a stamp-valid binary re-publishes PREPARING before spawn.
     * Routing never depends on this.
     */
    public void publishBootstrapComplete() {
        synchronized (mProvisioningState) {
            if (isBootstrapPublishablePhase()) {
                mProvisioningState.preparing(null);
            }
        }
    }

    /**
     * Bootstrap publishes may move BOOTSTRAP or a bootstrap-origin FAILED
     * back into a bootstrap state (bootstrap retry), but must never regress
     * OPENCODE_DOWNLOAD, PREPARING, READY, or a backend-origin FAILED
     * (a halted backend FAILED must not be moved to PREPARING, where no
     * respawn would ever happen and "Try again" would disappear).
     * Callers hold the state monitor.
     */
    private boolean isBootstrapPublishablePhase() {
        ProvisioningState.Snapshot snapshot = mProvisioningState.snapshot();
        return snapshot.phase == ProvisioningState.Phase.BOOTSTRAP
                || (snapshot.phase == ProvisioningState.Phase.FAILED
                        && snapshot.failedPhase == ProvisioningState.Phase.BOOTSTRAP);
    }

    public void setSamuraBackendListener(BackendListener listener) {
        mBackendDriverListener = listener;
    }

    public List<SessionRegistry.SessionInfo> getSamuraSessions() {
        return mSamuraBackend == null
            ? Collections.<SessionRegistry.SessionInfo>emptyList() : mSamuraBackend.getSessions();
    }

    /** Cached agent {@code session/list} snapshot; empty when no
     *  backend exists yet or no refresh has succeeded. */
    public List<AgentSessionInfo> getSamuraAgentSessions() {
        return mSamuraBackend == null
            ? Collections.<AgentSessionInfo>emptyList()
            : mSamuraBackend.getAgentSessions();
    }

    public String getActiveSamuraSessionId() {
        return mSamuraBackend == null ? null : mSamuraBackend.getActiveSessionId();
    }

    /** Additional directory grants stored for a session (#26); empty
     *  when no backend exists yet or the session has none. */
    public List<String> getSamuraAdditionalDirectories(String sessionId) {
        return mSamuraBackend == null
            ? Collections.<String>emptyList()
            : mSamuraBackend.getAdditionalDirectories(sessionId);
    }

    /**
     * Replaces a session's additional directory grants (#26). Returns
     * {@code null} on success or a readable error (validation or
     * backend unavailable) for the caller to toast; nothing is
     * persisted on error.
     */
    public String samuraSetAdditionalDirectories(String sessionId,
                                                 List<String> directories) {
        SamuraBackend backend = mSamuraBackend;
        if (backend == null) return "backend unavailable";
        return backend.setAdditionalDirectories(sessionId, directories);
    }

    /** Pending permission snapshots for (re)presentation by the driver. */
    public List<JSONObject> getSamuraPendingPermissionSnapshots() {
        return mSamuraBackend == null
            ? Collections.<JSONObject>emptyList()
            : mSamuraBackend.pendingPermissionSnapshots();
    }

    /** Pending form-elicitation snapshots for (re)presentation by the driver. */
    public List<JSONObject> getSamuraPendingElicitationSnapshots() {
        return mSamuraBackend == null
            ? Collections.<JSONObject>emptyList()
            : mSamuraBackend.pendingElicitationSnapshots();
    }

    public void samuraNewSession(String cwd) {
        if (mSamuraBackend != null) mSamuraBackend.newSession(cwd);
    }

    public void samuraLoadSession(String sessionId) {
        if (mSamuraBackend != null) mSamuraBackend.loadSession(sessionId);
    }

    public void samuraRefreshSessions() {
        if (mSamuraBackend != null) {
            mSamuraBackend.refreshAgentSessions();
        } else {
            mBackendListener.onStatus("session/list failed: backend unavailable");
        }
    }

    public void samuraDeleteSession(String sessionId) {
        if (mSamuraBackend != null) {
            mSamuraBackend.deleteSession(sessionId);
            // Staged attachment copies die with the session lifecycle
            // (#22): sent-prompt files persist until this sweep (or the
            // next backend start), never across a deletion.
            sweepAttachmentsAsync();
            return;
        }
        // No backend: surface the same readable failure shape the
        // backend emits instead of silently dropping the delete.
        String sid = sessionId == null ? "" : sessionId;
        mBackendListener.onStatus(
                "session/delete failed [" + sid + "]: backend unavailable");
    }

    public void samuraForkSession(String sessionId) {
        if (mSamuraBackend != null) {
            mSamuraBackend.forkSession(sessionId);
            return;
        }
        String sid = sessionId == null ? "" : sessionId;
        mBackendListener.onStatus(
                "session/fork failed [" + sid + "]: backend unavailable");
    }

    public void samuraResumeSession(String sessionId) {
        if (mSamuraBackend != null) {
            mSamuraBackend.resumeSession(sessionId);
            return;
        }
        mBackendListener.onStatus("session/resume failed: backend unavailable");
    }

    public void samuraCloseSession(String sessionId) {
        if (mSamuraBackend != null) {
            mSamuraBackend.closeSession(sessionId);
            return;
        }
        String sid = sessionId == null ? "" : sessionId;
        mBackendListener.onStatus(
                "session/close failed [" + sid + "]: backend unavailable");
    }

    /**
     * Steering-aware send (#54): same started-bookkeeping as
     * {@link #samuraSendPrompt} (idempotent while a prompt is already
     * in flight), then the backend either prompts, steers the running
     * turn, or queues the message for the next prompt. The dispatch
     * outcome is reported to {@code onDispatch} exactly once.
     */
    public void samuraSendPromptOrSteer(String sessionId, String text,
                                        Consumer<SamuraBackend.PromptDispatch>
                                        onDispatch) {
        samuraSendPromptOrSteer(sessionId, text,
                Collections.<Attachment>emptyList(), onDispatch);
    }

    /**
     * Attachment-aware steering send (#22): with attachments the
     * backend queues behind an in-flight turn instead of steering
     * (files must ride a real prompt); dispatch semantics unchanged.
     */
    public void samuraSendPromptOrSteer(String sessionId, String text,
                                        List<Attachment> attachments,
                                        Consumer<SamuraBackend.PromptDispatch>
                                        onDispatch) {
        final SamuraBackend backend = mSamuraBackend;
        if (backend == null) {
            if (onDispatch != null) {
                onDispatch.accept(SamuraBackend.PromptDispatch.FAILED);
            }
            return;
        }
        markSamuraPromptStarted(sessionId);
        backend.sendPromptOrSteer(sessionId, text, attachments, onDispatch);
    }

    /**
     * True when a follow-up for {@code sessionId} is queued behind its
     * in-flight prompt (#67 chip state at bind time; the live updates
     * arrive via {@code onQueuedPromptChanged}).
     */
    public boolean samuraHasQueuedPrompt(String sessionId) {
        final SamuraBackend backend = mSamuraBackend;
        return backend != null && sessionId != null
                && backend.hasQueuedPrompt(sessionId);
    }

    /**
     * Discards the queued follow-up for {@code sessionId} without
     * touching the in-flight prompt (#67 chip remove). Returns true
     * when a queued message was actually discarded.
     */
    public boolean samuraDiscardQueuedPrompt(String sessionId) {
        final SamuraBackend backend = mSamuraBackend;
        return backend != null && sessionId != null
                && backend.discardQueuedPrompt(sessionId);
    }

    public void samuraSendPrompt(String sessionId, String text) {
        samuraSendPrompt(sessionId, text, Collections.<Attachment>emptyList());
    }

    /**
     * Attachment-aware send (#22): {@code text} may be empty when
     * attachments are present; staged files go out as
     * {@code resource_link} blocks, never inlined into the text.
     */
    public void samuraSendPrompt(String sessionId, String text,
                                 List<Attachment> attachments) {
        final SamuraBackend backend = mSamuraBackend;
        if (backend == null) return;
        markSamuraPromptStarted(sessionId);
        backend.sendPrompt(sessionId, text, attachments);
    }

    /** Shared prompt-started bookkeeping for every send path (idempotent
     *  while a prompt is already in flight for the session). */
    private void markSamuraPromptStarted(String sessionId) {
        synchronized (mAgentNotifyLock) {
            mUserCancelledSessions.remove(sessionId);
            mHandleLostFailedSessions.remove(sessionId);
            mAgentStatus.promptStarted(sessionId);
            mTurnWakeLockPolicy.onPromptStarted(sessionId);
            AgentNotifier notifier = mAgentNotifier;
            if (notifier != null) notifier.cancelSession(sessionId);
            applyTurnWakeLockLocked();
            updateNotification();
        }
    }

    // --- composer attachment staging (#22) ---

    /** Single-threaded staging executor: picks are copied/classified
     *  off the main thread, strictly in call order. */
    private final ExecutorService mAttachmentExecutor =
            Executors.newSingleThreadExecutor();

    private AttachmentStore mAttachmentStore;

    private AttachmentStore attachmentStore() {
        AttachmentStore store = mAttachmentStore;
        if (store == null) {
            store = new AttachmentStore(
                    new File(getFilesDir(), "opencode/attachments"));
            mAttachmentStore = store;
        }
        return store;
    }

    private ModelCatalog mModelCatalog;

    /** The models.dev cache the ACP child reads (same HOME tree). */
    private ModelCatalog modelCatalog() {
        ModelCatalog catalog = mModelCatalog;
        if (catalog == null) {
            catalog = new ModelCatalog(new File(
                    TermuxConstants.TERMUX_HOME_DIR_PATH,
                    ".cache/opencode/models.json"));
            mModelCatalog = catalog;
        }
        return catalog;
    }

    /**
     * Async capability lookup keyed by model value (#22): parses (or
     * serves from cache) off the main thread on the staging executor
     * and reports on that thread — callers post to their handler.
     * Every miss resolves text-only inside {@link ModelCatalog}.
     */
    public void samuraLookupModelCapabilities(final String modelValue,
            final Consumer<ModelCatalog.Capabilities> onResolved) {
        mAttachmentExecutor.execute(new Runnable() {
            @Override public void run() {
                ModelCatalog.Capabilities caps =
                        modelCatalog().capabilitiesFor(modelValue);
                if (onResolved != null) onResolved.accept(caps);
            }
        });
    }

    /**
     * Stages one picked file (#22): resolves its display name, streams
     * it into app-private staging under the per-file and remaining-total
     * caps, and classifies the copied bytes. Exactly one callback fires,
     * on the staging executor thread (callers post to their handler).
     * Failures carry a readable message and leave nothing staged.
     */
    public void samuraStageAttachment(final Uri uri,
                                      final long remainingBudgetBytes,
                                      final ModelCatalog.Capabilities capabilities,
                                      final Consumer<Attachment> onStaged,
                                      final Consumer<String> onError) {
        mAttachmentExecutor.execute(new Runnable() {
            @Override public void run() {
                String displayName = queryDisplayName(uri);
                try (InputStream in = getContentResolver().openInputStream(uri)) {
                    if (in == null) {
                        throw new AttachmentStore.Failure(
                                "Could not open " + displayName);
                    }
                    Attachment staged = attachmentStore().stage(
                            in, displayName, remainingBudgetBytes, capabilities);
                    if (onStaged != null) onStaged.accept(staged);
                } catch (AttachmentStore.Failure f) {
                    if (onError != null) onError.accept(f.getMessage());
                } catch (Exception e) {
                    if (onError != null) {
                        onError.accept("Could not attach " + displayName
                                + ": " + e.getMessage());
                    }
                }
            }
        });
    }

    /** Deletes one pending attachment's staged copy (chip removal). */
    public void samuraDiscardAttachment(final String token) {
        if (token == null || token.isEmpty()) return;
        mAttachmentExecutor.execute(new Runnable() {
            @Override public void run() {
                attachmentStore().discard(token);
            }
        });
    }

    /** Deletes every staged token directory, off the calling thread
     *  (backend start and session deletion lifecycle, #22). */
    private void sweepAttachmentsAsync() {
        mAttachmentExecutor.execute(new Runnable() {
            @Override public void run() {
                attachmentStore().sweepAll();
            }
        });
    }

    private String queryDisplayName(Uri uri) {
        if (uri == null) return "file";
        try {
            android.database.Cursor cursor = getContentResolver().query(
                    uri, new String[]{OpenableColumns.DISPLAY_NAME},
                    null, null, null);
            if (cursor != null) {
                try {
                    if (cursor.moveToFirst()) {
                        String name = cursor.getString(0);
                        if (name != null && !name.isEmpty()) return name;
                    }
                } finally {
                    cursor.close();
                }
            }
        } catch (Exception ignored) {
        }
        String segment = uri.getLastPathSegment();
        return segment != null && !segment.isEmpty() ? segment : "file";
    }

    public void samuraCancelPrompt(String sessionId) {
        final SamuraBackend backend = mSamuraBackend;
        synchronized (mAgentNotifyLock) {
            if (mAgentStatus.isInFlight(sessionId)) {
                mUserCancelledSessions.add(sessionId);
                mTurnWakeLockPolicy.onPromptFinished(sessionId);
                applyTurnWakeLockLocked();
                mAgentStatus.promptCancelled(sessionId);
                AgentNotifier notifier = mAgentNotifier;
                if (notifier != null) notifier.cancelSession(sessionId);
                updateNotification();
            }
        }
        if (backend != null) backend.cancelPrompt(sessionId);
    }

    public void samuraAnswerPermission(String requestId, String optionId) {
        final SamuraBackend backend = mSamuraBackend;
        final String sessionId;
        synchronized (mAgentNotifyLock) {
            sessionId = permissionSessionId(requestId);
        }
        if (backend != null) backend.answerPermission(requestId, optionId);
        synchronized (mAgentNotifyLock) {
            mAgentStatus.permissionAnswered(sessionId, requestId);
            mTurnWakeLockPolicy.onPermissionAnswered(sessionId, requestId);
            applyTurnWakeLockLocked();
            reconcilePendingLocked(!mAgentUiResumed, sessionId);
        }
    }

    public void samuraAnswerElicitation(String requestId, boolean accept, JSONObject content) {
        final SamuraBackend backend = mSamuraBackend;
        final String sessionId;
        synchronized (mAgentNotifyLock) {
            sessionId = elicitationSessionId(requestId);
        }
        if (backend != null) backend.answerElicitation(requestId, accept, content);
        synchronized (mAgentNotifyLock) {
            mAgentStatus.elicitationAnswered(sessionId, requestId);
            mTurnWakeLockPolicy.onElicitationAnswered(sessionId, requestId);
            applyTurnWakeLockLocked();
            reconcilePendingLocked(!mAgentUiResumed, sessionId);
        }
    }

    /** Reconciles status/wakelock/pops from authoritative snapshots.
     *  When {@code postPendingNotices} is true, pending Needs-you notices
     *  are (re)posted, optionally limited to {@code onlySessionId}. */
    private void reconcilePendingLocked(boolean postPendingNotices,
                                        String onlySessionId) {
        List<AgentStatus.PendingPermission> parsed =
                AgentStatus.parseSnapshots(getSamuraPendingPermissionSnapshots());
        List<AgentStatus.PendingElicitation> elicitations =
                AgentStatus.parseElicitationSnapshots(getSamuraPendingElicitationSnapshots());
        mAgentStatus.reconcilePermissions(parsed);
        mAgentStatus.reconcileElicitations(elicitations);
        syncWakeCountsLocked(parsed, elicitations);
        Set<String> pendingSessions = new HashSet<>();
        for (AgentStatus.PendingPermission entry : parsed) {
            pendingSessions.add(entry.sessionId);
        }
        for (AgentStatus.PendingElicitation entry : elicitations) {
            pendingSessions.add(entry.sessionId);
        }
        AgentNotifier notifier = mAgentNotifier;
        if (notifier != null) {
            notifier.cancelStaleNeedsYou(pendingSessions);
            if (onlySessionId != null
                    && !pendingSessions.contains(onlySessionId)) {
                notifier.cancelSession(onlySessionId);
            }
            if (postPendingNotices) {
                for (AgentAttention.PendingNotice notice
                        : AgentAttention.pendingNotices(parsed, elicitations, true)) {
                    if (onlySessionId != null
                            && !onlySessionId.equals(notice.sessionId)) {
                        continue;
                    }
                    notifier.post(notice.sessionId, notice.requestId,
                            notice.decision.kind, notice.decision.heading,
                            notice.decision.body);
                }
            }
        }
        applyTurnWakeLockLocked();
        updateNotification();
    }

    private void syncWakeCountsLocked(List<AgentStatus.PendingPermission> parsed,
                                      List<AgentStatus.PendingElicitation> elicitations) {
        Map<String, Integer> permissionCounts = new HashMap<>();
        for (AgentStatus.PendingPermission entry : parsed) {
            if (entry == null || entry.sessionId == null
                    || entry.sessionId.trim().isEmpty()) continue;
            Integer count = permissionCounts.get(entry.sessionId);
            permissionCounts.put(entry.sessionId, count == null ? 1 : count + 1);
        }
        Map<String, Integer> elicitationCounts = new HashMap<>();
        for (AgentStatus.PendingElicitation entry : elicitations) {
            if (entry == null || entry.sessionId == null
                    || entry.sessionId.trim().isEmpty()) continue;
            Integer count = elicitationCounts.get(entry.sessionId);
            elicitationCounts.put(entry.sessionId, count == null ? 1 : count + 1);
        }
        mTurnWakeLockPolicy.syncPendingPermissions(permissionCounts);
        mTurnWakeLockPolicy.syncPendingElicitations(elicitationCounts);
    }

    /** Activity reports whether a HomeActivity is resumed (foreground). */
    public void setAgentUiResumed(boolean resumed) {
        synchronized (mAgentNotifyLock) {
            mAgentUiResumed = resumed;
            if (resumed) {
                String shown = mAgentUiSessionId;
                AgentNotifier notifier = mAgentNotifier;
                if (notifier != null && shown != null) {
                    notifier.cancelSession(shown);
                }
                updateNotification();
            } else {
                reconcilePendingLocked(true, null);
            }
        }
    }

    /** Activity reports the session currently shown; clears its pop. */
    public void setAgentUiSession(String sessionId) {
        synchronized (mAgentNotifyLock) {
            mAgentUiSessionId = sessionId;
            AgentNotifier notifier = mAgentNotifier;
            if (notifier != null && sessionId != null) {
                notifier.cancelSession(sessionId);
            }
        }
    }

    /** User opened the app from outside / tapped a notification. */
    public void acknowledgeAgentStatus() {
        synchronized (mAgentNotifyLock) {
            mAgentStatus.acknowledged();
            updateNotification();
        }
    }

    private String sessionTitle(String sessionId) {
        if (sessionId == null) return null;
        if (mSamuraBackend != null) {
            for (SessionRegistry.SessionInfo info : mSamuraBackend.getSessions()) {
                if (info != null && sessionId.equals(info.sessionId)
                        && info.title != null && !info.title.trim().isEmpty()) {
                    return SessionTitle.displayTitle(info.title);
                }
            }
            for (AgentSessionInfo info : mSamuraBackend.getAgentSessions()) {
                if (info != null && sessionId.equals(info.sessionId)
                        && info.title != null && !info.title.trim().isEmpty()) {
                    return SessionTitle.displayTitle(info.title);
                }
            }
        }
        return null;
    }

    private String permissionSessionId(String requestId) {
        String fromStatus = mAgentStatus.sessionForPermission(requestId);
        if (fromStatus != null && !fromStatus.isEmpty()) return fromStatus;
        List<AgentStatus.PendingPermission> parsed =
                AgentStatus.parseSnapshots(getSamuraPendingPermissionSnapshots());
        for (AgentStatus.PendingPermission entry : parsed) {
            if (requestId != null && requestId.equals(entry.requestId)) {
                return entry.sessionId;
            }
        }
        return null;
    }

    private String elicitationSessionId(String requestId) {
        String fromStatus = mAgentStatus.sessionForElicitation(requestId);
        if (fromStatus != null && !fromStatus.isEmpty()) return fromStatus;
        List<AgentStatus.PendingElicitation> parsed =
                AgentStatus.parseElicitationSnapshots(getSamuraPendingElicitationSnapshots());
        for (AgentStatus.PendingElicitation entry : parsed) {
            if (requestId != null && requestId.equals(entry.requestId)) {
                return entry.sessionId;
            }
        }
        return null;
    }

    private void postAttentionLocked(String sessionId, String requestId,
                                     AgentAttention.Event event, String toolTitle,
                                     String errorMessage) {
        AgentNotifier notifier = mAgentNotifier;
        if (notifier == null) return;
        AgentAttention.Decision decision = AgentAttention.decide(event, toolTitle,
                sessionTitle(sessionId), errorMessage, mAgentUiResumed);
        if (decision.kind == AgentAttention.Kind.NONE) return;
        notifier.post(sessionId, requestId, decision.kind,
                decision.heading, decision.body);
    }

    private void handleBackendHandleLost() {
        synchronized (mAgentNotifyLock) {
            List<String> running = mAgentStatus.runningSessionIds();
            for (String sessionId : running) {
                mUserCancelledSessions.remove(sessionId);
                mHandleLostFailedSessions.add(sessionId);
                mTurnWakeLockPolicy.onPromptFinished(sessionId);
                String title = sessionTitle(sessionId);
                String message = "Backend connection lost";
                mAgentStatus.promptFinished(sessionId, true, title, message);
                AgentNotifier notifier = mAgentNotifier;
                if (mAgentUiResumed && notifier != null) {
                    notifier.cancelSession(sessionId);
                }
                postAttentionLocked(sessionId, null, AgentAttention.Event.FAILED,
                        null, message);
            }
            mAgentStatus.clearPendingPermissions();
            mAgentStatus.clearPendingElicitations();
            mTurnWakeLockPolicy.syncPendingPermissions(
                    Collections.<String, Integer>emptyMap());
            mTurnWakeLockPolicy.syncPendingElicitations(
                    Collections.<String, Integer>emptyMap());
            AgentNotifier notifier = mAgentNotifier;
            if (notifier != null) {
                Set<String> handled = new HashSet<>(running);
                notifier.cancelStaleNeedsYou(handled);
            }
            applyTurnWakeLockLocked();
            updateNotification();
        }
    }

    private void applyTurnWakeLockLocked() {
        if (mTurnWakeLockPolicy.shouldHold()) {
            if (mTurnWakeLock == null) {
                PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
                if (pm == null) return;
                PowerManager.WakeLock lock =
                        pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "samura:turn");
                lock.setReferenceCounted(false);
                lock.acquire(TURN_WAKE_LOCK_TIMEOUT_MS);
                mTurnWakeLock = lock;
                Logger.logInfo(LOG_TAG, "Acquired turn wakelock");
            }
        } else if (mTurnWakeLock != null) {
            try {
                if (mTurnWakeLock.isHeld()) mTurnWakeLock.release();
            } catch (RuntimeException ignored) {
            }
            mTurnWakeLock = null;
            Logger.logInfo(LOG_TAG, "Released turn wakelock");
        }
    }

    /** Agent-confirmed config options for a session; empty when unknown. */
    public List<ConfigOptionInfo> getSamuraConfigOptions(String sessionId) {
        return mSamuraBackend == null
            ? Collections.<ConfigOptionInfo>emptyList()
            : mSamuraBackend.getConfigOptions(sessionId);
    }

    public List<Projects.Entry> getSamuraProjects() {
        return mSamuraBackend == null
            ? Collections.<Projects.Entry>emptyList()
            : mSamuraBackend.listProjects();
    }

    /** Most-recent-first history of confirmed manual model switches;
     *  empty when unknown (#45). */
    public List<String> getSamuraRecentModelIds() {
        return mSamuraBackend == null
            ? Collections.<String>emptyList()
            : mSamuraBackend.getRecentModelIds();
    }

    /** Pinned models in pin order; empty when unknown (#44). */
    public List<String> getSamuraPinnedModelIds() {
        return mSamuraBackend == null
            ? Collections.<String>emptyList()
            : mSamuraBackend.getPinnedModelIds();
    }

    /** Pins/unpins a model (#44); never switches a session. */
    public void samuraSetModelPinned(String modelId, boolean pinned) {
        if (mSamuraBackend != null) mSamuraBackend.setModelPinned(modelId, pinned);
    }

    /** Creates a project directory and makes it the active project
     *  (#32); false for invalid/duplicate names or a failed mkdirs. */
    public boolean samuraCreateProject(String name) {
        return mSamuraBackend != null && mSamuraBackend.createProject(name);
    }

    /** Renames a project directory (#34); false for invalid/duplicate
     *  names or a failed rename. */
    public boolean samuraRenameProject(String path, String newName) {
        return mSamuraBackend != null && mSamuraBackend.renameProject(path, newName);
    }

    /** Deletes a project directory (#34); false when blocked by a
     *  session inside it or for Home. */
    public boolean samuraDeleteProject(String path) {
        return mSamuraBackend != null && mSamuraBackend.deleteProject(path);
    }

    public String getSamuraActiveProjectPath() {
        return mSamuraBackend == null ? null : mSamuraBackend.getActiveProjectPath();
    }

    public String getSamuraActiveProjectCwd() {
        return mSamuraBackend == null
            ? TermuxConstants.TERMUX_HOME_DIR_PATH
            : mSamuraBackend.activeProjectCwd();
    }

    public boolean samuraSetActiveProject(String path) {
        return mSamuraBackend != null && mSamuraBackend.setActiveProject(path);
    }

    public String takeSamuraProjectNotice() {
        return mSamuraBackend == null ? null : mSamuraBackend.takeActiveProjectNotice();
    }

    public void samuraSetConfigOption(String sessionId, String configId, String value) {
        if (mSamuraBackend != null) {
            mSamuraBackend.setConfigOption(sessionId, configId, value);
            return;
        }
        // No backend: still surface the failure (same status shape and
        // correlated callback the backend emits) instead of silently
        // dropping the switch and wedging the driver's in-flight latch.
        String sid = sessionId == null ? "" : sessionId;
        String cid = configId == null ? "" : configId;
        mBackendListener.onStatus(
                "session/set_config_option failed [" + sid + "]: backend unavailable");
        BackendListener driver = mBackendDriverListener;
        if (driver != null) driver.onConfigFailed(sid, cid, "backend unavailable");
    }

    /** Connects a provider API key; the credential write and ACP
     *  restart run off the binder thread and progress/status arrive
     *  through the backend listener. */
    public void samuraConnectProvider(final String integrationId,
                                      final String label, final String key) {
        final SamuraBackend backend = mSamuraBackend;
        if (backend == null) {
            mBackendListener.onStatus(
                    "Provider connect failed: backend unavailable");
            return;
        }
        new Thread(new Runnable() {
            @Override public void run() {
                backend.connectProvider(integrationId, label, key);
            }
        }, "samura-provider-connect").start();
    }

    private void startSamuraBackend() {
        if (mSamuraBackend != null) return;
        File prefix = TermuxConstants.TERMUX_PREFIX_DIR;
        File home = TermuxConstants.TERMUX_HOME_DIR;
        String existingPath = System.getenv("PATH");
        String path = TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH + ":"
            + (existingPath != null && !existingPath.isEmpty() ? existingPath : "/system/bin");
        EnvBuilder envBuilder = new EnvBuilder(
            TermuxConstants.TERMUX_PREFIX_DIR_PATH,
            TermuxConstants.TERMUX_HOME_DIR_PATH,
            TermuxConstants.TERMUX_HOME_DIR_PATH + "/tmp",
            TimeZone.getDefault().getID(),
            System.getenv("LANG"), System.getenv("TERM"),
            com.termux.BuildConfig.VERSION_NAME, System.getenv("ANDROID_ROOT"), path);
        SessionRegistry registry = new SessionRegistry(new SessionRegistry.StringStore() {
            @Override public String get(String key) {
                return getSharedPreferences("samura-sessions", MODE_PRIVATE).getString(key, null);
            }

            @Override public void put(String key, String value) {
                android.content.SharedPreferences.Editor e =
                    getSharedPreferences("samura-sessions", MODE_PRIVATE).edit();
                if (value == null) e.remove(key); else e.putString(key, value);
                e.apply();
            }
        });
        registry.load();
        // Backend (re)start sweeps staged attachment copies from any
        // previous lifecycle (#22); the timeline keeps display metadata.
        sweepAttachmentsAsync();
        final File runtimeRoot = new File(getFilesDir(), "opencode");
        BinaryProvisioner provisioner = new BinaryProvisioner(
            runtimeRoot,
            com.termux.BuildConfig.SAMURA_OPENCODE_VERSION,
            com.termux.BuildConfig.SAMURA_OPENCODE_URL,
            com.termux.BuildConfig.SAMURA_OPENCODE_SHA256,
            mBackendListener,
            Build.VERSION.SDK_INT,
            new java.util.function.LongSupplier() {
                @Override public long getAsLong() {
                    // Probe the files dir (always exists), not the runtime
                    // root, which may not have been created yet.
                    return new StatFs(getFilesDir().getPath()).getAvailableBytes();
                }
            });
        provisioner.setProgressSink((d, t) -> mProvisioningState.downloadProgress(d, t));
        mSamuraBackend = SamuraBackend.create(envBuilder, prefix, home, provisioner,
            mBackendListener, registry, mProvisioningState);
        mSamuraBackend.start();
    }

    /** The wake lock and wifi lock are always acquired and released together. */
    private PowerManager.WakeLock mWakeLock;
    private WifiManager.WifiLock mWifiLock;

    /** If the user has executed the {@link TERMUX_SERVICE#ACTION_STOP_SERVICE} intent. */
    boolean mWantsToStop = false;

    private static final String LOG_TAG = "TermuxService";

    @Override
    public void onCreate() {
        Logger.logVerbose(LOG_TAG, "onCreate");

        // Get Termux app SharedProperties without loading from disk since TermuxApplication handles
        // load and TermuxActivity handles reloads
        mProperties = TermuxAppSharedProperties.getProperties();

        mShellManager = TermuxShellManager.getShellManager();

        mAgentNotifier = new AgentNotifier(this);
        mAgentNotifier.reconcileOnStart();

        runStartForeground();
        mProvisioningState.subscribe(mProvisioningListener);

        SystemEventReceiver.registerPackageUpdateEvents(this);

        // Backend start can block (second stage, binary download): never run it
        // on the service main thread from onCreate.
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    startSamuraBackend();
                } catch (Exception e) {
                    Logger.logStackTraceWithMessage(LOG_TAG, "Failed to start Samura backend", e);
                }
            }
        }, "samura-backend-start").start();
    }

    @SuppressLint("Wakelock")
    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        Logger.logDebug(LOG_TAG, "onStartCommand");

        // Run again in case service is already started and onCreate() is not called
        runStartForeground();

        String action = null;
        if (intent != null) {
            Logger.logVerboseExtended(LOG_TAG, "Intent Received:\n" + IntentUtils.getIntentString(intent));
            action = intent.getAction();
        }

        if (action != null) {
            switch (action) {
                case TERMUX_SERVICE.ACTION_STOP_SERVICE:
                    Logger.logDebug(LOG_TAG, "ACTION_STOP_SERVICE intent received");
                    actionStopService();
                    break;
                case TERMUX_SERVICE.ACTION_WAKE_LOCK:
                    Logger.logDebug(LOG_TAG, "ACTION_WAKE_LOCK intent received");
                    actionAcquireWakeLock();
                    break;
                case TERMUX_SERVICE.ACTION_WAKE_UNLOCK:
                    Logger.logDebug(LOG_TAG, "ACTION_WAKE_UNLOCK intent received");
                    actionReleaseWakeLock(true);
                    break;
                case TERMUX_SERVICE.ACTION_SERVICE_EXECUTE:
                    Logger.logDebug(LOG_TAG, "ACTION_SERVICE_EXECUTE intent received");
                    actionServiceExecute(intent);
                    break;
                default:
                    Logger.logError(LOG_TAG, "Invalid action: \"" + action + "\"");
                    break;
            }
        }

        // If this service really do get killed, there is no point restarting it automatically - let the user do on next
        // start of {@link Term):
        return Service.START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        Logger.logVerbose(LOG_TAG, "onDestroy");
        mServiceDestroyed = true;

        if (mSamuraBackend != null) {
            final SamuraBackend backend = mSamuraBackend;
            mSamuraBackend = null;
            new Thread(new Runnable() {
                @Override public void run() {
                    try {
                        backend.stop();
                    } catch (Exception e) {
                        Logger.logStackTraceWithMessage(LOG_TAG, "Failed to stop Samura backend", e);
                    }
                }
            }, "samura-backend-stop").start();
        }

        TermuxShellUtils.clearTermuxTMPDIR(true);

        actionReleaseWakeLock(false);
        if (!mWantsToStop)
            killAllTermuxExecutionCommands();

        TermuxShellManager.onAppExit(this);

        SystemEventReceiver.unregisterPackageUpdateEvents(this);

        mProvisioningState.unsubscribe(mProvisioningListener);
        synchronized (mAgentNotifyLock) {
            mTurnWakeLockPolicy.onServiceDestroy();
            applyTurnWakeLockLocked();
            mUserCancelledSessions.clear();
            mHandleLostFailedSessions.clear();
            if (mAgentNotifier != null) {
                mAgentNotifier.cancelAll();
                mAgentNotifier = null;
            }
        }

        runStopForeground();
    }

    @Override
    public IBinder onBind(Intent intent) {
        Logger.logVerbose(LOG_TAG, "onBind");
        return mBinder;
    }

    @Override
    public boolean onUnbind(Intent intent) {
        Logger.logVerbose(LOG_TAG, "onUnbind");

        // Since we cannot rely on {@link TermuxActivity.onDestroy()} to always complete,
        // we unset clients here as well if it failed, so that we do not leave service and session
        // clients with references to the activity.
        if (mTermuxTerminalSessionActivityClient != null)
            unsetTermuxTerminalSessionClient();
        return false;
    }

    /** Make service run in foreground mode. */
    private void runStartForeground() {
        setupNotificationChannel();
        startForeground(AgentNotifier.STATUS_NOTIFICATION_ID, buildNotification());
    }

    /** Make service leave foreground mode. */
    private void runStopForeground() {
        stopForeground(true);
    }

    /** Request to stop service. */
    private void requestStopService() {
        Logger.logDebug(LOG_TAG, "Requesting to stop service");
        runStopForeground();
        stopSelf();
    }

    /** Process action to stop service. */
    private void actionStopService() {
        mWantsToStop = true;
        killAllTermuxExecutionCommands();
        requestStopService();
    }

    /** Kill all TermuxSessions and TermuxTasks by sending SIGKILL to their processes.
     *
     * For TermuxSessions, all sessions will be killed, whether user manually exited Termux or if
     * onDestroy() was directly called because of unintended shutdown. The processing of results
     * will only be done if user manually exited termux or if the session was started by a plugin
     * which **expects** the result back via a pending intent.
     *
     * For TermuxTasks, only tasks that were started by a plugin which **expects** the result
     * back via a pending intent will be killed, whether user manually exited Termux or if
     * onDestroy() was directly called because of unintended shutdown. The processing of results
     * will always be done for the tasks that are killed. The remaining processes will keep on
     * running until the termux app process is killed by android, like by OOM, so we let them run
     * as long as they can.
     *
     * Some plugin execution commands may not have been processed and added to mTermuxSessions and
     * mTermuxTasks lists before the service is killed, so we maintain a separate
     * mPendingPluginExecutionCommands list for those, so that we can notify the pending intent
     * creators that execution was cancelled.
     *
     * Note that if user didn't manually exit Termux and if onDestroy() was directly called because
     * of unintended shutdown, like android deciding to kill the service, then there will be no
     * guarantee that onDestroy() will be allowed to finish and termux app process may be killed before
     * it has finished. This means that in those cases some results may not be sent back to their
     * creators for plugin commands but we still try to process whatever results can be processed
     * despite the unreliable behaviour of onDestroy().
     *
     * Note that if don't kill the processes started by plugins which **expect** the result back
     * and notify their creators that they have been killed, then they may get stuck waiting for
     * the results forever like in case of commands started by Termux:Tasker or RUN_COMMAND intent,
     * since once TermuxService has been killed, no result will be sent back. They may still get
     * stuck if termux app process gets killed, so for this case reasonable timeout values should
     * be used, like in Tasker for the Termux:Tasker actions.
     *
     * We make copies of each list since items are removed inside the loop.
     */
    private synchronized void killAllTermuxExecutionCommands() {
        boolean processResult;

        Logger.logDebug(LOG_TAG, "Killing TermuxSessions=" + mShellManager.mTermuxSessions.size() +
            ", TermuxTasks=" + mShellManager.mTermuxTasks.size() +
            ", PendingPluginExecutionCommands=" + mShellManager.mPendingPluginExecutionCommands.size());

        List<TermuxSession> termuxSessions = new ArrayList<>(mShellManager.mTermuxSessions);
        List<AppShell> termuxTasks = new ArrayList<>(mShellManager.mTermuxTasks);
        List<ExecutionCommand> pendingPluginExecutionCommands = new ArrayList<>(mShellManager.mPendingPluginExecutionCommands);

        for (int i = 0; i < termuxSessions.size(); i++) {
            ExecutionCommand executionCommand = termuxSessions.get(i).getExecutionCommand();
            processResult = mWantsToStop || executionCommand.isPluginExecutionCommandWithPendingResult();
            termuxSessions.get(i).killIfExecuting(this, processResult);
            if (!processResult)
                mShellManager.mTermuxSessions.remove(termuxSessions.get(i));
        }


        for (int i = 0; i < termuxTasks.size(); i++) {
            ExecutionCommand executionCommand = termuxTasks.get(i).getExecutionCommand();
            if (executionCommand.isPluginExecutionCommandWithPendingResult())
                termuxTasks.get(i).killIfExecuting(this, true);
            else
                mShellManager.mTermuxTasks.remove(termuxTasks.get(i));
        }

        for (int i = 0; i < pendingPluginExecutionCommands.size(); i++) {
            ExecutionCommand executionCommand = pendingPluginExecutionCommands.get(i);
            if (!executionCommand.shouldNotProcessResults() && executionCommand.isPluginExecutionCommandWithPendingResult()) {
                if (executionCommand.setStateFailed(Errno.ERRNO_CANCELLED.getCode(), this.getString(com.termux.shared.R.string.error_execution_cancelled))) {
                    TermuxPluginUtils.processPluginExecutionCommandResult(this, LOG_TAG, executionCommand);
                }
            }
        }
    }



    /** Process action to acquire Power and Wi-Fi WakeLocks. */
    @SuppressLint({"WakelockTimeout", "BatteryLife"})
    private void actionAcquireWakeLock() {
        if (mWakeLock != null) {
            Logger.logDebug(LOG_TAG, "Ignoring acquiring WakeLocks since they are already held");
            return;
        }

        Logger.logDebug(LOG_TAG, "Acquiring WakeLocks");

        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        mWakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, TermuxConstants.TERMUX_APP_NAME.toLowerCase() + ":service-wakelock");
        mWakeLock.acquire();

        // http://tools.android.com/tech-docs/lint-in-studio-2-3#TOC-WifiManager-Leak
        WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        mWifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, TermuxConstants.TERMUX_APP_NAME.toLowerCase());
        mWifiLock.acquire();

        if (!PermissionUtils.checkIfBatteryOptimizationsDisabled(this)) {
            PermissionUtils.requestDisableBatteryOptimizations(this);
        }

        updateNotification();

        Logger.logDebug(LOG_TAG, "WakeLocks acquired successfully");

    }

    /** Process action to release Power and Wi-Fi WakeLocks. */
    private void actionReleaseWakeLock(boolean updateNotification) {
        if (mWakeLock == null && mWifiLock == null) {
            Logger.logDebug(LOG_TAG, "Ignoring releasing WakeLocks since none are already held");
            return;
        }

        Logger.logDebug(LOG_TAG, "Releasing WakeLocks");

        if (mWakeLock != null) {
            mWakeLock.release();
            mWakeLock = null;
        }

        if (mWifiLock != null) {
            mWifiLock.release();
            mWifiLock = null;
        }

        if (updateNotification)
            updateNotification();

        Logger.logDebug(LOG_TAG, "WakeLocks released successfully");
    }

    /** Process {@link TERMUX_SERVICE#ACTION_SERVICE_EXECUTE} intent to execute a shell command in
     * a foreground TermuxSession or in a background TermuxTask. */
    private void actionServiceExecute(Intent intent) {
        if (intent == null) {
            Logger.logError(LOG_TAG, "Ignoring null intent to actionServiceExecute");
            return;
        }

        ExecutionCommand executionCommand = new ExecutionCommand(TermuxShellManager.getNextShellId());

        executionCommand.executableUri = intent.getData();
        executionCommand.isPluginExecutionCommand = true;

        // If EXTRA_RUNNER is passed, use that, otherwise check EXTRA_BACKGROUND and default to Runner.TERMINAL_SESSION
        executionCommand.runner = IntentUtils.getStringExtraIfSet(intent, TERMUX_SERVICE.EXTRA_RUNNER,
            (intent.getBooleanExtra(TERMUX_SERVICE.EXTRA_BACKGROUND, false) ? Runner.APP_SHELL.getName() : Runner.TERMINAL_SESSION.getName()));
        if (Runner.runnerOf(executionCommand.runner) == null) {
            String errmsg = this.getString(R.string.error_termux_service_invalid_execution_command_runner, executionCommand.runner);
            executionCommand.setStateFailed(Errno.ERRNO_FAILED.getCode(), errmsg);
            TermuxPluginUtils.processPluginExecutionCommandError(this, LOG_TAG, executionCommand, false);
            return;
        }

        if (executionCommand.executableUri != null) {
            Logger.logVerbose(LOG_TAG, "uri: \"" + executionCommand.executableUri + "\", path: \"" + executionCommand.executableUri.getPath() + "\", fragment: \"" + executionCommand.executableUri.getFragment() + "\"");

            // Get full path including fragment (anything after last "#")
            executionCommand.executable = UriUtils.getUriFilePathWithFragment(executionCommand.executableUri);
            executionCommand.arguments = IntentUtils.getStringArrayExtraIfSet(intent, TERMUX_SERVICE.EXTRA_ARGUMENTS, null);
            if (Runner.APP_SHELL.equalsRunner(executionCommand.runner))
                executionCommand.stdin = IntentUtils.getStringExtraIfSet(intent, TERMUX_SERVICE.EXTRA_STDIN, null);
            executionCommand.backgroundCustomLogLevel = IntentUtils.getIntegerExtraIfSet(intent, TERMUX_SERVICE.EXTRA_BACKGROUND_CUSTOM_LOG_LEVEL, null);
        }

        executionCommand.workingDirectory = IntentUtils.getStringExtraIfSet(intent, TERMUX_SERVICE.EXTRA_WORKDIR, null);
        executionCommand.isFailsafe = intent.getBooleanExtra(TERMUX_ACTIVITY.EXTRA_FAILSAFE_SESSION, false);
        executionCommand.sessionAction = intent.getStringExtra(TERMUX_SERVICE.EXTRA_SESSION_ACTION);
        executionCommand.shellName = IntentUtils.getStringExtraIfSet(intent, TERMUX_SERVICE.EXTRA_SHELL_NAME, null);
        executionCommand.shellCreateMode = IntentUtils.getStringExtraIfSet(intent, TERMUX_SERVICE.EXTRA_SHELL_CREATE_MODE, null);
        executionCommand.commandLabel = IntentUtils.getStringExtraIfSet(intent, TERMUX_SERVICE.EXTRA_COMMAND_LABEL, "Execution Intent Command");
        executionCommand.commandDescription = IntentUtils.getStringExtraIfSet(intent, TERMUX_SERVICE.EXTRA_COMMAND_DESCRIPTION, null);
        executionCommand.commandHelp = IntentUtils.getStringExtraIfSet(intent, TERMUX_SERVICE.EXTRA_COMMAND_HELP, null);
        executionCommand.pluginAPIHelp = IntentUtils.getStringExtraIfSet(intent, TERMUX_SERVICE.EXTRA_PLUGIN_API_HELP, null);
        executionCommand.resultConfig.resultPendingIntent = intent.getParcelableExtra(TERMUX_SERVICE.EXTRA_PENDING_INTENT);
        executionCommand.resultConfig.resultDirectoryPath = IntentUtils.getStringExtraIfSet(intent, TERMUX_SERVICE.EXTRA_RESULT_DIRECTORY, null);
        if (executionCommand.resultConfig.resultDirectoryPath != null) {
            executionCommand.resultConfig.resultSingleFile = intent.getBooleanExtra(TERMUX_SERVICE.EXTRA_RESULT_SINGLE_FILE, false);
            executionCommand.resultConfig.resultFileBasename = IntentUtils.getStringExtraIfSet(intent, TERMUX_SERVICE.EXTRA_RESULT_FILE_BASENAME, null);
            executionCommand.resultConfig.resultFileOutputFormat = IntentUtils.getStringExtraIfSet(intent, TERMUX_SERVICE.EXTRA_RESULT_FILE_OUTPUT_FORMAT, null);
            executionCommand.resultConfig.resultFileErrorFormat = IntentUtils.getStringExtraIfSet(intent, TERMUX_SERVICE.EXTRA_RESULT_FILE_ERROR_FORMAT, null);
            executionCommand.resultConfig.resultFilesSuffix = IntentUtils.getStringExtraIfSet(intent, TERMUX_SERVICE.EXTRA_RESULT_FILES_SUFFIX, null);
        }

        if (executionCommand.shellCreateMode == null)
            executionCommand.shellCreateMode = ShellCreateMode.ALWAYS.getMode();

        // Add the execution command to pending plugin execution commands list
        mShellManager.mPendingPluginExecutionCommands.add(executionCommand);

        if (Runner.APP_SHELL.equalsRunner(executionCommand.runner))
            executeTermuxTaskCommand(executionCommand);
        else if (Runner.TERMINAL_SESSION.equalsRunner(executionCommand.runner))
            executeTermuxSessionCommand(executionCommand);
        else {
            String errmsg = getString(R.string.error_termux_service_unsupported_execution_command_runner, executionCommand.runner);
            executionCommand.setStateFailed(Errno.ERRNO_FAILED.getCode(), errmsg);
            TermuxPluginUtils.processPluginExecutionCommandError(this, LOG_TAG, executionCommand, false);
        }
    }





    /** Execute a shell command in background TermuxTask. */
    private void executeTermuxTaskCommand(ExecutionCommand executionCommand) {
        if (executionCommand == null) return;

        Logger.logDebug(LOG_TAG, "Executing background \"" + executionCommand.getCommandIdAndLabelLogString() + "\" TermuxTask command");

        // Transform executable path to shell/session name, e.g. "/bin/do-something.sh" => "do-something.sh".
        if (executionCommand.shellName == null && executionCommand.executable != null)
            executionCommand.shellName = ShellUtils.getExecutableBasename(executionCommand.executable);

        AppShell newTermuxTask = null;
        ShellCreateMode shellCreateMode = processShellCreateMode(executionCommand);
        if (shellCreateMode == null) return;
        if (ShellCreateMode.NO_SHELL_WITH_NAME.equals(shellCreateMode)) {
            newTermuxTask = getTermuxTaskForShellName(executionCommand.shellName);
            if (newTermuxTask != null)
                Logger.logVerbose(LOG_TAG, "Existing TermuxTask with \"" + executionCommand.shellName + "\" shell name found for shell create mode \"" + shellCreateMode.getMode() + "\"");
            else
                Logger.logVerbose(LOG_TAG, "No existing TermuxTask with \"" + executionCommand.shellName + "\" shell name found for shell create mode \"" + shellCreateMode.getMode() + "\"");
        }

        if (newTermuxTask == null)
            newTermuxTask = createTermuxTask(executionCommand);
    }

    /** Create a TermuxTask. */
    @Nullable
    public AppShell createTermuxTask(String executablePath, String[] arguments, String stdin, String workingDirectory) {
        return createTermuxTask(new ExecutionCommand(TermuxShellManager.getNextShellId(), executablePath,
            arguments, stdin, workingDirectory, Runner.APP_SHELL.getName(), false));
    }

    /** Create a TermuxTask. */
    @Nullable
    public synchronized AppShell createTermuxTask(ExecutionCommand executionCommand) {
        if (executionCommand == null) return null;

        Logger.logDebug(LOG_TAG, "Creating \"" + executionCommand.getCommandIdAndLabelLogString() + "\" TermuxTask");

        if (!Runner.APP_SHELL.equalsRunner(executionCommand.runner)) {
            Logger.logDebug(LOG_TAG, "Ignoring wrong runner \"" + executionCommand.runner + "\" command passed to createTermuxTask()");
            return null;
        }

        executionCommand.setShellCommandShellEnvironment = true;

        if (Logger.getLogLevel() >= Logger.LOG_LEVEL_VERBOSE)
            Logger.logVerboseExtended(LOG_TAG, executionCommand.toString());

        AppShell newTermuxTask = AppShell.execute(this, executionCommand, this,
            new TermuxShellEnvironment(), null,false);
        if (newTermuxTask == null) {
            Logger.logError(LOG_TAG, "Failed to execute new TermuxTask command for:\n" + executionCommand.getCommandIdAndLabelLogString());
            // If the execution command was started for a plugin, then process the error
            if (executionCommand.isPluginExecutionCommand)
                TermuxPluginUtils.processPluginExecutionCommandError(this, LOG_TAG, executionCommand, false);
            else {
                Logger.logError(LOG_TAG, "Set log level to debug or higher to see error in logs");
                Logger.logErrorPrivateExtended(LOG_TAG, executionCommand.toString());
            }
            return null;
        }

        mShellManager.mTermuxTasks.add(newTermuxTask);

        // Remove the execution command from the pending plugin execution commands list since it has
        // now been processed
        if (executionCommand.isPluginExecutionCommand)
            mShellManager.mPendingPluginExecutionCommands.remove(executionCommand);

        updateNotification();

        return newTermuxTask;
    }

    /** Callback received when a TermuxTask finishes. */
    @Override
    public void onAppShellExited(final AppShell termuxTask) {
        mHandler.post(() -> {
            if (termuxTask != null) {
                ExecutionCommand executionCommand = termuxTask.getExecutionCommand();

                Logger.logVerbose(LOG_TAG, "The onTermuxTaskExited() callback called for \"" + executionCommand.getCommandIdAndLabelLogString() + "\" TermuxTask command");

                // If the execution command was started for a plugin, then process the results
                if (executionCommand != null && executionCommand.isPluginExecutionCommand)
                    TermuxPluginUtils.processPluginExecutionCommandResult(this, LOG_TAG, executionCommand);

                mShellManager.mTermuxTasks.remove(termuxTask);
            }

            updateNotification();
        });
    }





    /** Execute a shell command in a foreground {@link TermuxSession}. */
    private void executeTermuxSessionCommand(ExecutionCommand executionCommand) {
        if (executionCommand == null) return;

        Logger.logDebug(LOG_TAG, "Executing foreground \"" + executionCommand.getCommandIdAndLabelLogString() + "\" TermuxSession command");

        // Transform executable path to shell/session name, e.g. "/bin/do-something.sh" => "do-something.sh".
        if (executionCommand.shellName == null && executionCommand.executable != null)
            executionCommand.shellName = ShellUtils.getExecutableBasename(executionCommand.executable);

        TermuxSession newTermuxSession = null;
        ShellCreateMode shellCreateMode = processShellCreateMode(executionCommand);
        if (shellCreateMode == null) return;
        if (ShellCreateMode.NO_SHELL_WITH_NAME.equals(shellCreateMode)) {
            newTermuxSession = getTermuxSessionForShellName(executionCommand.shellName);
            if (newTermuxSession != null)
                Logger.logVerbose(LOG_TAG, "Existing TermuxSession with \"" + executionCommand.shellName + "\" shell name found for shell create mode \"" + shellCreateMode.getMode() + "\"");
            else
                Logger.logVerbose(LOG_TAG, "No existing TermuxSession with \"" + executionCommand.shellName + "\" shell name found for shell create mode \"" + shellCreateMode.getMode() + "\"");
        }

        if (newTermuxSession == null)
            newTermuxSession = createTermuxSession(executionCommand);
        if (newTermuxSession == null) return;

        handleSessionAction(DataUtils.getIntFromString(executionCommand.sessionAction,
            TERMUX_SERVICE.VALUE_EXTRA_SESSION_ACTION_SWITCH_TO_NEW_SESSION_AND_OPEN_ACTIVITY),
            newTermuxSession.getTerminalSession());
    }

    /**
     * Create a {@link TermuxSession}.
     * Currently called by {@link TermuxTerminalSessionActivityClient#addNewSession(boolean, String)} to add a new {@link TermuxSession}.
     */
    @Nullable
    public TermuxSession createTermuxSession(String executablePath, String[] arguments, String stdin,
                                             String workingDirectory, boolean isFailSafe, String sessionName) {
        ExecutionCommand executionCommand = new ExecutionCommand(TermuxShellManager.getNextShellId(),
            executablePath, arguments, stdin, workingDirectory, Runner.TERMINAL_SESSION.getName(), isFailSafe);
        executionCommand.shellName = sessionName;
        return createTermuxSession(executionCommand);
    }

    /** Create a {@link TermuxSession}. */
    @Nullable
    public synchronized TermuxSession createTermuxSession(ExecutionCommand executionCommand) {
        if (executionCommand == null) return null;

        Logger.logDebug(LOG_TAG, "Creating \"" + executionCommand.getCommandIdAndLabelLogString() + "\" TermuxSession");

        if (!Runner.TERMINAL_SESSION.equalsRunner(executionCommand.runner)) {
            Logger.logDebug(LOG_TAG, "Ignoring wrong runner \"" + executionCommand.runner + "\" command passed to createTermuxSession()");
            return null;
        }

        executionCommand.setShellCommandShellEnvironment = true;
        executionCommand.terminalTranscriptRows = mProperties.getTerminalTranscriptRows();

        if (Logger.getLogLevel() >= Logger.LOG_LEVEL_VERBOSE)
            Logger.logVerboseExtended(LOG_TAG, executionCommand.toString());

        // If the execution command was started for a plugin, only then will the stdout be set
        // Otherwise if command was manually started by the user like by adding a new terminal session,
        // then no need to set stdout
        TermuxSession newTermuxSession = TermuxSession.execute(this, executionCommand, getTermuxTerminalSessionClient(),
            this, new TermuxShellEnvironment(), null, executionCommand.isPluginExecutionCommand);
        if (newTermuxSession == null) {
            Logger.logError(LOG_TAG, "Failed to execute new TermuxSession command for:\n" + executionCommand.getCommandIdAndLabelLogString());
            // If the execution command was started for a plugin, then process the error
            if (executionCommand.isPluginExecutionCommand)
                TermuxPluginUtils.processPluginExecutionCommandError(this, LOG_TAG, executionCommand, false);
            else {
                Logger.logError(LOG_TAG, "Set log level to debug or higher to see error in logs");
                Logger.logErrorPrivateExtended(LOG_TAG, executionCommand.toString());
            }
            return null;
        }

        mShellManager.mTermuxSessions.add(newTermuxSession);

        // Remove the execution command from the pending plugin execution commands list since it has
        // now been processed
        if (executionCommand.isPluginExecutionCommand)
            mShellManager.mPendingPluginExecutionCommands.remove(executionCommand);

        // Notify {@link TermuxSessionsListViewController} that sessions list has been updated if
        // activity in is foreground
        if (mTermuxTerminalSessionActivityClient != null)
            mTermuxTerminalSessionActivityClient.termuxSessionListNotifyUpdated();

        updateNotification();

        // No need to recreate the activity since it likely just started and theme should already have applied
        TermuxActivity.updateTermuxActivityStyling(this, false);

        return newTermuxSession;
    }

    /** Remove a TermuxSession. */
    public synchronized int removeTermuxSession(TerminalSession sessionToRemove) {
        int index = getIndexOfSession(sessionToRemove);

        if (index >= 0)
            mShellManager.mTermuxSessions.get(index).finish();

        return index;
    }

    /** Callback received when a {@link TermuxSession} finishes. */
    @Override
    public void onTermuxSessionExited(final TermuxSession termuxSession) {
        if (termuxSession != null) {
            ExecutionCommand executionCommand = termuxSession.getExecutionCommand();

            Logger.logVerbose(LOG_TAG, "The onTermuxSessionExited() callback called for \"" + executionCommand.getCommandIdAndLabelLogString() + "\" TermuxSession command");

            // If the execution command was started for a plugin, then process the results
            if (executionCommand != null && executionCommand.isPluginExecutionCommand)
                TermuxPluginUtils.processPluginExecutionCommandResult(this, LOG_TAG, executionCommand);

            mShellManager.mTermuxSessions.remove(termuxSession);

            // Notify {@link TermuxSessionsListViewController} that sessions list has been updated if
            // activity in is foreground
            if (mTermuxTerminalSessionActivityClient != null)
                mTermuxTerminalSessionActivityClient.termuxSessionListNotifyUpdated();
        }

        updateNotification();
    }





    private ShellCreateMode processShellCreateMode(@NonNull ExecutionCommand executionCommand) {
        if (ShellCreateMode.ALWAYS.equalsMode(executionCommand.shellCreateMode))
            return ShellCreateMode.ALWAYS; // Default
        else if (ShellCreateMode.NO_SHELL_WITH_NAME.equalsMode(executionCommand.shellCreateMode))
            if (DataUtils.isNullOrEmpty(executionCommand.shellName)) {
                TermuxPluginUtils.setAndProcessPluginExecutionCommandError(this, LOG_TAG, executionCommand, false,
                    getString(R.string.error_termux_service_execution_command_shell_name_unset, executionCommand.shellCreateMode));
                return null;
            } else {
               return ShellCreateMode.NO_SHELL_WITH_NAME;
            }
        else {
            TermuxPluginUtils.setAndProcessPluginExecutionCommandError(this, LOG_TAG, executionCommand, false,
                getString(R.string.error_termux_service_unsupported_execution_command_shell_create_mode, executionCommand.shellCreateMode));
            return null;
        }
    }

    /** Process session action for new session. */
    private void handleSessionAction(int sessionAction, TerminalSession newTerminalSession) {
        Logger.logDebug(LOG_TAG, "Processing sessionAction \"" + sessionAction + "\" for session \"" + newTerminalSession.mSessionName + "\"");

        switch (sessionAction) {
            case TERMUX_SERVICE.VALUE_EXTRA_SESSION_ACTION_SWITCH_TO_NEW_SESSION_AND_OPEN_ACTIVITY:
                setCurrentStoredTerminalSession(newTerminalSession);
                if (mTermuxTerminalSessionActivityClient != null)
                    mTermuxTerminalSessionActivityClient.setCurrentSession(newTerminalSession);
                startTermuxActivity();
                break;
            case TERMUX_SERVICE.VALUE_EXTRA_SESSION_ACTION_KEEP_CURRENT_SESSION_AND_OPEN_ACTIVITY:
                if (getTermuxSessionsSize() == 1)
                    setCurrentStoredTerminalSession(newTerminalSession);
                startTermuxActivity();
                break;
            case TERMUX_SERVICE.VALUE_EXTRA_SESSION_ACTION_SWITCH_TO_NEW_SESSION_AND_DONT_OPEN_ACTIVITY:
                setCurrentStoredTerminalSession(newTerminalSession);
                if (mTermuxTerminalSessionActivityClient != null)
                    mTermuxTerminalSessionActivityClient.setCurrentSession(newTerminalSession);
                break;
            case TERMUX_SERVICE.VALUE_EXTRA_SESSION_ACTION_KEEP_CURRENT_SESSION_AND_DONT_OPEN_ACTIVITY:
                if (getTermuxSessionsSize() == 1)
                    setCurrentStoredTerminalSession(newTerminalSession);
                break;
            default:
                Logger.logError(LOG_TAG, "Invalid sessionAction: \"" + sessionAction + "\". Force using default sessionAction.");
                handleSessionAction(TERMUX_SERVICE.VALUE_EXTRA_SESSION_ACTION_SWITCH_TO_NEW_SESSION_AND_OPEN_ACTIVITY, newTerminalSession);
                break;
        }
    }

    /** Launch the {@link }TermuxActivity} to bring it to foreground. */
    private void startTermuxActivity() {
        // For android >= 10, apps require Display over other apps permission to start foreground activities
        // from background (services). If it is not granted, then TermuxSessions that are started will
        // show in Termux notification but will not run until user manually clicks the notification.
        if (PermissionUtils.validateDisplayOverOtherAppsPermissionForPostAndroid10(this, true)) {
            TermuxActivity.startTermuxActivity(this);
        } else {
            TermuxAppSharedPreferences preferences = TermuxAppSharedPreferences.build(this);
            if (preferences == null) return;
            if (preferences.arePluginErrorNotificationsEnabled(false))
                Logger.showToast(this, this.getString(R.string.error_display_over_other_apps_permission_not_granted_to_start_terminal), true);
        }
    }





    /** If {@link TermuxActivity} has not bound to the {@link TermuxService} yet or is destroyed, then
     * interface functions requiring the activity should not be available to the terminal sessions,
     * so we just return the {@link #mTermuxTerminalSessionServiceClient}. Once {@link TermuxActivity} bind
     * callback is received, it should call {@link #setTermuxTerminalSessionClient} to set the
     * {@link TermuxService#mTermuxTerminalSessionActivityClient} so that further terminal sessions are directly
     * passed the {@link TermuxTerminalSessionActivityClient} object which fully implements the
     * {@link TerminalSessionClient} interface.
     *
     * @return Returns the {@link TermuxTerminalSessionActivityClient} if {@link TermuxActivity} has bound with
     * {@link TermuxService}, otherwise {@link TermuxTerminalSessionServiceClient}.
     */
    public synchronized TermuxTerminalSessionClientBase getTermuxTerminalSessionClient() {
        if (mTermuxTerminalSessionActivityClient != null)
            return mTermuxTerminalSessionActivityClient;
        else
            return mTermuxTerminalSessionServiceClient;
    }

    /** This should be called when {@link TermuxActivity#onServiceConnected} is called to set the
     * {@link TermuxService#mTermuxTerminalSessionActivityClient} variable and update the {@link TerminalSession}
     * and {@link TerminalEmulator} clients in case they were passed {@link TermuxTerminalSessionServiceClient}
     * earlier.
     *
     * @param termuxTerminalSessionActivityClient The {@link TermuxTerminalSessionActivityClient} object that fully
     * implements the {@link TerminalSessionClient} interface.
     */
    public synchronized void setTermuxTerminalSessionClient(TermuxTerminalSessionActivityClient termuxTerminalSessionActivityClient) {
        mTermuxTerminalSessionActivityClient = termuxTerminalSessionActivityClient;

        for (int i = 0; i < mShellManager.mTermuxSessions.size(); i++)
            mShellManager.mTermuxSessions.get(i).getTerminalSession().updateTerminalSessionClient(mTermuxTerminalSessionActivityClient);
    }

    /** This should be called when {@link TermuxActivity} has been destroyed and in {@link #onUnbind(Intent)}
     * so that the {@link TermuxService} and {@link TerminalSession} and {@link TerminalEmulator}
     * clients do not hold an activity references.
     */
    public synchronized void unsetTermuxTerminalSessionClient() {
        for (int i = 0; i < mShellManager.mTermuxSessions.size(); i++)
            mShellManager.mTermuxSessions.get(i).getTerminalSession().updateTerminalSessionClient(mTermuxTerminalSessionServiceClient);

        mTermuxTerminalSessionActivityClient = null;
    }





    private Notification buildNotification() {
        synchronized (mAgentNotifyLock) {
            AgentNotifier notifier = mAgentNotifier;
            if (notifier == null) return null;
            return notifier.buildStatusNotification(mAgentStatus.snapshot());
        }
    }

    private void setupNotificationChannel() {
        AgentNotifier.createChannels(this);
    }

    /** Update the shown foreground service notification after making any changes that affect it. */
    private void updateNotification() {
        if (mServiceDestroyed) return;
        synchronized (mAgentNotifyLock) {
            if (mServiceDestroyed) return;
            AgentNotifier notifier = mAgentNotifier;
            if (notifier == null) return;
            notifier.updateStatus(mAgentStatus.snapshot());
        }
    }





    private void setCurrentStoredTerminalSession(TerminalSession terminalSession) {
        if (terminalSession == null) return;
        // Make the newly created session the current one to be displayed
        TermuxAppSharedPreferences preferences = TermuxAppSharedPreferences.build(this);
        if (preferences == null) return;
        preferences.setCurrentSession(terminalSession.mHandle);
    }

    public synchronized boolean isTermuxSessionsEmpty() {
        return mShellManager.mTermuxSessions.isEmpty();
    }

    public synchronized int getTermuxSessionsSize() {
        return mShellManager.mTermuxSessions.size();
    }

    public synchronized List<TermuxSession> getTermuxSessions() {
        return mShellManager.mTermuxSessions;
    }

    @Nullable
    public synchronized TermuxSession getTermuxSession(int index) {
        if (index >= 0 && index < mShellManager.mTermuxSessions.size())
            return mShellManager.mTermuxSessions.get(index);
        else
            return null;
    }

    @Nullable
    public synchronized TermuxSession getTermuxSessionForTerminalSession(TerminalSession terminalSession) {
        if (terminalSession == null) return null;

        for (int i = 0; i < mShellManager.mTermuxSessions.size(); i++) {
            if (mShellManager.mTermuxSessions.get(i).getTerminalSession().equals(terminalSession))
                return mShellManager.mTermuxSessions.get(i);
        }

        return null;
    }

    public synchronized TermuxSession getLastTermuxSession() {
        return mShellManager.mTermuxSessions.isEmpty() ? null : mShellManager.mTermuxSessions.get(mShellManager.mTermuxSessions.size() - 1);
    }

    public synchronized int getIndexOfSession(TerminalSession terminalSession) {
        if (terminalSession == null) return -1;

        for (int i = 0; i < mShellManager.mTermuxSessions.size(); i++) {
            if (mShellManager.mTermuxSessions.get(i).getTerminalSession().equals(terminalSession))
                return i;
        }
        return -1;
    }

    public synchronized TerminalSession getTerminalSessionForHandle(String sessionHandle) {
        TerminalSession terminalSession;
        for (int i = 0, len = mShellManager.mTermuxSessions.size(); i < len; i++) {
            terminalSession = mShellManager.mTermuxSessions.get(i).getTerminalSession();
            if (terminalSession.mHandle.equals(sessionHandle))
                return terminalSession;
        }
        return null;
    }

    public synchronized AppShell getTermuxTaskForShellName(String name) {
        if (DataUtils.isNullOrEmpty(name)) return null;
        AppShell appShell;
        for (int i = 0, len = mShellManager.mTermuxTasks.size(); i < len; i++) {
            appShell = mShellManager.mTermuxTasks.get(i);
            String shellName = appShell.getExecutionCommand().shellName;
            if (shellName != null && shellName.equals(name))
                return appShell;
        }
        return null;
    }

    public synchronized TermuxSession getTermuxSessionForShellName(String name) {
        if (DataUtils.isNullOrEmpty(name)) return null;
        TermuxSession termuxSession;
        for (int i = 0, len = mShellManager.mTermuxSessions.size(); i < len; i++) {
            termuxSession = mShellManager.mTermuxSessions.get(i);
            String shellName = termuxSession.getExecutionCommand().shellName;
            if (shellName != null && shellName.equals(name))
                return termuxSession;
        }
        return null;
    }



    public boolean wantsToStop() {
        return mWantsToStop;
    }

}
