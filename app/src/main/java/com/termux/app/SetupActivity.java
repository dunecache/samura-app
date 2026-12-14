package com.termux.app;

import android.content.ComponentName;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.res.ColorStateList;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.provider.Settings;
import android.view.View;
import android.widget.Button;
import android.widget.ProgressBar;
import android.widget.TextView;

import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;

import com.termux.R;
import com.termux.app.backend.ProvisioningState;
import com.termux.shared.file.FileUtils;
import com.termux.shared.logger.Logger;
import com.termux.shared.termux.TermuxConstants;
import com.termux.shared.termux.file.TermuxFileUtils;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Launcher entry for the first-run setup sequence (bootstrap extraction,
 * OpenCode download, preparing). Renders the backend-owned
 * {@link ProvisioningState} and forwards to {@link TermuxActivity} only when
 * the state reaches READY.
 *
 * <p>Ordering (spec section 2): when the bootstrap prefix is missing the
 * installer runs before the service is started/bound, so extraction never
 * races backend provisioning. Bootstrap progress received while unbound is
 * buffered locally (latest value only) and flushed on bind. When the prefix
 * is already present the service is started/bound immediately, mirroring
 * {@link TermuxActivity}, and the installer is skipped (its prefix-present
 * early-return path would complete synchronously anyway).
 */
public final class SetupActivity extends AppCompatActivity implements ServiceConnection {

    private static final String LOG_TAG = "SetupActivity";

    private static final int STEP_UPCOMING = 0;
    private static final int STEP_ACTIVE = 1;
    private static final int STEP_DONE = 2;

    private final Handler mMainHandler = new Handler(Looper.getMainLooper());
    private final AtomicBoolean mBootstrapProgressQueued = new AtomicBoolean(false);

    private TermuxService mTermuxService;
    private ProvisioningState mProvisioningState;
    private boolean mSubscribed;
    private boolean mResumed;
    private boolean mServiceBindRequested;
    private boolean mForwarded;

    private boolean mInstallerRunning;
    private volatile int mBufferedBootstrapEntries = -1;
    private volatile boolean mHasBufferedBootstrapProgress;
    private volatile boolean mBootstrapCompleteBuffered;
    private volatile boolean mBootstrapFailed;
    private volatile String mBufferedBootstrapFailedDetail;

    private ProvisioningState.Snapshot mLastSnapshot;

    private TextView mTitleText;
    private TextView mDetailText;
    private final TextView[] mStepMarks = new TextView[3];
    private final TextView[] mStepLabels = new TextView[3];
    private ProgressBar mProgressBar;
    private TextView mBytesText;
    private View mActionsRow;
    private Button mRetryButton;
    private Button mExitButton;

    private int mInkColor;
    private int mMuteColor;
    private int mLeafColor;
    private int mClayColor;
    private int mBadColor;

    /** Backend state listener: publishers run on arbitrary threads, so
     *  rendering is always marshalled to the main thread. */
    private final ProvisioningState.Listener mProvisioningListener = new ProvisioningState.Listener() {
        @Override
        public void onProvisioningState(final ProvisioningState.Snapshot snapshot) {
            mMainHandler.post(new Runnable() {
                @Override
                public void run() {
                    render(snapshot);
                }
            });
        }
    };

    /** Installer callbacks fire on the extraction thread (progress/failure/
     *  success) or the calling thread (prefix-present complete); all work is
     *  marshalled to the main thread and progress posts are coalesced to the
     *  latest buffered value. */
    private final TermuxInstaller.BootstrapProgressListener mBootstrapListener =
            new TermuxInstaller.BootstrapProgressListener() {
                @Override
                public void onBootstrapProgress(int entriesExtracted) {
                    mBufferedBootstrapEntries = entriesExtracted;
                    mHasBufferedBootstrapProgress = true;
                    if (mBootstrapProgressQueued.compareAndSet(false, true)) {
                        mMainHandler.post(new Runnable() {
                            @Override
                            public void run() {
                                mBootstrapProgressQueued.set(false);
                                handleBootstrapProgressOnMain();
                            }
                        });
                    }
                }

                @Override
                public void onBootstrapFailed(final String detail) {
                    mBufferedBootstrapFailedDetail = detail;
                    mBootstrapFailed = true;
                    mMainHandler.post(new Runnable() {
                        @Override
                        public void run() {
                            handleBootstrapFailedOnMain(detail);
                        }
                    });
                }

                @Override
                public void onBootstrapComplete() {
                    mBootstrapCompleteBuffered = true;
                    mMainHandler.post(new Runnable() {
                        @Override
                        public void run() {
                            handleBootstrapCompleteOnMain();
                        }
                    });
                }
            };

    @Override
    public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Logger.logDebug(LOG_TAG, "onCreate");

        setContentView(R.layout.activity_setup);

        mInkColor = ContextCompat.getColor(this, R.color.samura_ink);
        mMuteColor = ContextCompat.getColor(this, R.color.samura_mute);
        mLeafColor = ContextCompat.getColor(this, R.color.samura_leaf);
        mClayColor = ContextCompat.getColor(this, R.color.samura_clay);
        mBadColor = ContextCompat.getColor(this, R.color.samura_bad);

        mTitleText = findViewById(R.id.setup_title);
        mDetailText = findViewById(R.id.setup_detail);
        mStepMarks[0] = findViewById(R.id.setup_step_bootstrap_mark);
        mStepMarks[1] = findViewById(R.id.setup_step_opencode_mark);
        mStepMarks[2] = findViewById(R.id.setup_step_ready_mark);
        mStepLabels[0] = findViewById(R.id.setup_step_bootstrap_label);
        mStepLabels[1] = findViewById(R.id.setup_step_opencode_label);
        mStepLabels[2] = findViewById(R.id.setup_step_ready_label);
        mProgressBar = findViewById(R.id.setup_progress);
        mBytesText = findViewById(R.id.setup_bytes);
        mActionsRow = findViewById(R.id.setup_actions);
        mRetryButton = findViewById(R.id.setup_retry_button);
        mExitButton = findViewById(R.id.setup_exit_button);

        mRetryButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                onRetryClicked();
            }
        });
        mExitButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                finishAffinity();
            }
        });

        if (isPrefixPresent()) {
            // Warm path: bootstrap already installed, so start/bind the
            // service immediately (mirrors TermuxActivity) and let the
            // backend state drive rendering, replacing this bridge frame.
            render(new ProvisioningState.Snapshot(ProvisioningState.Phase.PREPARING,
                    -1, -1, false, null, false));
            ensureServiceBound();
        } else {
            render(localBootstrapSnapshot());
            startInstaller();
        }
    }

    @Override
    public void onResume() {
        super.onResume();
        mResumed = true;
        // Snapshot-on-subscribe replays the latest state, including a READY
        // or FAILED reached while paused.
        subscribeToProvisioningState();
    }

    @Override
    public void onPause() {
        super.onPause();
        mResumed = false;
        unsubscribeFromProvisioningState();
    }

    @Override
    public void onDestroy() {
        Logger.logDebug(LOG_TAG, "onDestroy");
        unsubscribeFromProvisioningState();
        mMainHandler.removeCallbacksAndMessages(null);
        if (mServiceBindRequested) {
            try {
                unbindService(this);
            } catch (Exception e) {
                // ignore: never bound or already disconnected.
            }
            mServiceBindRequested = false;
        }
        mTermuxService = null;
        super.onDestroy();
    }

    @Override
    public void onServiceConnected(ComponentName name, IBinder service) {
        Logger.logDebug(LOG_TAG, "onServiceConnected");
        mTermuxService = ((TermuxService.LocalBinder) service).service;
        flushBufferedBootstrap();
        subscribeToProvisioningState();
    }

    @Override
    public void onServiceDisconnected(ComponentName name) {
        Logger.logDebug(LOG_TAG, "onServiceDisconnected");
        unsubscribeFromProvisioningState();
        mTermuxService = null;
        mServiceBindRequested = false;
        if (!isFinishing()) finish();
    }

    /** Mirrors the installer's own prefix-present condition. */
    private boolean isPrefixPresent() {
        try {
            return FileUtils.directoryFileExists(TermuxConstants.TERMUX_PREFIX_DIR_PATH, true)
                    && !TermuxFileUtils.isTermuxPrefixDirectoryEmpty();
        } catch (RuntimeException e) {
            return false;
        }
    }

    private void startInstaller() {
        if (mInstallerRunning || mForwarded) return;
        mInstallerRunning = true;
        mBootstrapFailed = false;
        mBootstrapCompleteBuffered = false;
        mBufferedBootstrapFailedDetail = null;
        mHasBufferedBootstrapProgress = false;
        mBufferedBootstrapEntries = -1;

        if (mTermuxService != null) {
            ProvisioningState.Snapshot current = mTermuxService.getProvisioningState().snapshot();
            if (current.phase == ProvisioningState.Phase.BOOTSTRAP
                    || current.phase == ProvisioningState.Phase.FAILED) {
                mTermuxService.publishBootstrapProgress(0);
            }
        }
        render(localBootstrapSnapshot());

        // The listener completion edge drives service start; whenDone is a
        // completion-only callback that always follows the listener edge on
        // both installer paths, so it needs no work here.
        TermuxInstaller.setupBootstrapIfNeeded(this, mBootstrapListener, new Runnable() {
            @Override
            public void run() {
            }
        });
    }

    private void handleBootstrapProgressOnMain() {
        if (isFinishing() || isDestroyed()) return;
        if (mTermuxService != null) {
            ProvisioningState.Snapshot current = mTermuxService.getProvisioningState().snapshot();
            if (current.phase == ProvisioningState.Phase.BOOTSTRAP) {
                mTermuxService.publishBootstrapProgress(mBufferedBootstrapEntries);
                if (!mSubscribed) render(localBootstrapSnapshot());
            } else if (!mSubscribed) {
                render(current);
            }
        } else {
            render(localBootstrapSnapshot());
        }
    }

    private void handleBootstrapFailedOnMain(String detail) {
        if (isFinishing() || isDestroyed()) return;
        mInstallerRunning = false;
        if (mTermuxService != null) {
            ProvisioningState.Snapshot current = mTermuxService.getProvisioningState().snapshot();
            if (current.phase == ProvisioningState.Phase.BOOTSTRAP) {
                mTermuxService.publishBootstrapFailed(detail);
                if (!mSubscribed) render(localFailedSnapshot(detail));
            } else if (!mSubscribed) {
                render(current);
            }
        } else {
            render(localFailedSnapshot(detail));
        }
    }

    private void handleBootstrapCompleteOnMain() {
        if (isFinishing() || isDestroyed()) return;
        mInstallerRunning = false;
        mBootstrapFailed = false;
        mBufferedBootstrapFailedDetail = null;
        if (mTermuxService != null) {
            ProvisioningState.Snapshot current = mTermuxService.getProvisioningState().snapshot();
            if (current.phase == ProvisioningState.Phase.BOOTSTRAP) {
                mTermuxService.publishBootstrapComplete();
                current = mTermuxService.getProvisioningState().snapshot();
            }
            if (!mSubscribed) render(current);
        } else {
            ensureServiceBound();
            render(new ProvisioningState.Snapshot(ProvisioningState.Phase.PREPARING,
                    -1, -1, false, null, false));
        }
    }

    /**
     * Flushes buffered bootstrap events on bind, but only while the service
     * state is still BOOTSTRAP: once backend provisioning has advanced the
     * phase (or reached READY) the buffered installer events are stale and
     * must not overwrite it. A completion or failure edge supersedes buffered
     * progress, so only the latest edge is published.
     */
    private void flushBufferedBootstrap() {
        TermuxService service = mTermuxService;
        if (service == null) return;
        if (service.getProvisioningState().snapshot().phase != ProvisioningState.Phase.BOOTSTRAP) {
            return;
        }
        if (mBootstrapFailed && mBufferedBootstrapFailedDetail != null) {
            service.publishBootstrapFailed(mBufferedBootstrapFailedDetail);
        } else if (mBootstrapCompleteBuffered) {
            service.publishBootstrapComplete();
        } else if (mHasBufferedBootstrapProgress) {
            service.publishBootstrapProgress(mBufferedBootstrapEntries);
        }
    }

    private void ensureServiceBound() {
        if (mServiceBindRequested || mForwarded) return;
        try {
            Intent serviceIntent = new Intent(this, TermuxService.class);
            startService(serviceIntent);
            if (!bindService(serviceIntent, this, 0))
                throw new RuntimeException("bindService() failed");
            mServiceBindRequested = true;
        } catch (Exception e) {
            Logger.logStackTraceWithMessage(LOG_TAG, "SetupActivity failed to start TermuxService", e);
            render(new ProvisioningState.Snapshot(ProvisioningState.Phase.FAILED,
                    -1, -1, false, e.getMessage(), true));
        }
    }

    private void subscribeToProvisioningState() {
        if (mTermuxService == null || mSubscribed || !mResumed || mForwarded) return;
        mProvisioningState = mTermuxService.getProvisioningState();
        ProvisioningState.Snapshot snapshot = mProvisioningState.subscribe(mProvisioningListener);
        mSubscribed = true;
        render(snapshot);
    }

    private void unsubscribeFromProvisioningState() {
        if (mProvisioningState != null && mSubscribed) {
            mProvisioningState.unsubscribe(mProvisioningListener);
            mSubscribed = false;
        }
    }

    private ProvisioningState.Snapshot localBootstrapSnapshot() {
        String detail = mHasBufferedBootstrapProgress
                ? String.valueOf(mBufferedBootstrapEntries) : null;
        return new ProvisioningState.Snapshot(ProvisioningState.Phase.BOOTSTRAP,
                -1, -1, false, detail, false);
    }

    private ProvisioningState.Snapshot localFailedSnapshot(String detail) {
        return new ProvisioningState.Snapshot(ProvisioningState.Phase.FAILED,
                -1, -1, false, detail, true);
    }

    private void onRetryClicked() {
        ProvisioningState.Snapshot snapshot = mLastSnapshot;
        if (snapshot == null || snapshot.phase != ProvisioningState.Phase.FAILED) return;
        if (snapshot.retryable && isBootstrapFailure(snapshot)) {
            // Bootstrap-phase failure: re-run extraction (the installer
            // clears staging/prefix itself at start).
            startInstaller();
            return;
        }
        final TermuxService service = mTermuxService;
        if (service == null) {
            ensureServiceBound();
            return;
        }
        // retryProvisioning must be called off the main thread only.
        new Thread(new Runnable() {
            @Override
            public void run() {
                service.retryProvisioning();
            }
        }, "samura-provisioning-retry").start();
    }

    /**
     * Bootstrap failures carry the installer's raw (markdown/stacktrace)
     * detail, unlike the backend's short human FAILED lines; the activity's
     * installer-failure flag covers the common case and the detail shape
     * covers recreation into an already-published bootstrap FAILED state.
     */
    private boolean isBootstrapFailure(ProvisioningState.Snapshot snapshot) {
        if (mBootstrapFailed) return true;
        String detail = snapshot.detail;
        return detail != null && (detail.contains("\n") || detail.length() > 160);
    }

    /** Single host-opening intent site for the setup flow. */
    private void openHost() {
        if (mForwarded || isFinishing()) return;
        mForwarded = true;
        Intent intent = new Intent(this, TermuxActivity.class);
        startActivity(intent);
        finish();
    }

    private void render(ProvisioningState.Snapshot snapshot) {
        if (snapshot == null || isFinishing() || isDestroyed()) return;
        mLastSnapshot = snapshot;
        if (snapshot.phase == ProvisioningState.Phase.READY) {
            openHost();
            return;
        }

        switch (snapshot.phase) {
            case PREPARING:
                mTitleText.setText(R.string.setup_title_preparing);
                break;
            case FAILED:
                mTitleText.setText(R.string.setup_title_failed);
                break;
            default:
                mTitleText.setText(R.string.setup_title_setting_up);
                break;
        }

        int failedStep = snapshot.phase == ProvisioningState.Phase.FAILED
                ? (isBootstrapFailure(snapshot) ? 0 : 1) : -1;
        for (int i = 0; i < 3; i++) {
            int state;
            switch (snapshot.phase) {
                case BOOTSTRAP:
                    state = i == 0 ? STEP_ACTIVE : STEP_UPCOMING;
                    break;
                case OPENCODE_DOWNLOAD:
                case PREPARING:
                    state = i == 0 ? STEP_DONE : (i == 1 ? STEP_ACTIVE : STEP_UPCOMING);
                    break;
                case FAILED:
                    state = i < failedStep ? STEP_DONE : (i == failedStep ? STEP_ACTIVE : STEP_UPCOMING);
                    break;
                default:
                    state = STEP_UPCOMING;
                    break;
            }
            applyStep(i, state, snapshot);
        }

        String detail = resolveDetail(snapshot);
        if (detail == null || detail.isEmpty()) {
            mDetailText.setVisibility(View.GONE);
        } else {
            mDetailText.setVisibility(View.VISIBLE);
            mDetailText.setText(detail);
            if (snapshot.phase == ProvisioningState.Phase.FAILED) {
                mDetailText.setTextColor(mBadColor);
            } else if (snapshot.paused) {
                mDetailText.setTextColor(mClayColor);
            } else {
                mDetailText.setTextColor(mMuteColor);
            }
        }

        renderProgress(snapshot);
        renderBytes(snapshot);

        boolean failed = snapshot.phase == ProvisioningState.Phase.FAILED;
        mActionsRow.setVisibility(failed ? View.VISIBLE : View.GONE);
        mRetryButton.setVisibility(failed && snapshot.retryable ? View.VISIBLE : View.GONE);
        mExitButton.setVisibility(failed ? View.VISIBLE : View.GONE);
    }

    private void applyStep(int index, int state, ProvisioningState.Snapshot snapshot) {
        TextView mark = mStepMarks[index];
        TextView label = mStepLabels[index];
        switch (state) {
            case STEP_DONE:
                mark.setText(R.string.setup_mark_done);
                mark.setTextColor(mLeafColor);
                break;
            case STEP_ACTIVE:
                mark.setText(R.string.setup_mark_active);
                if (snapshot.phase == ProvisioningState.Phase.FAILED) {
                    mark.setTextColor(mBadColor);
                } else if (snapshot.paused) {
                    mark.setTextColor(mClayColor);
                } else {
                    mark.setTextColor(mLeafColor);
                }
                break;
            default:
                mark.setText(R.string.setup_mark_upcoming);
                mark.setTextColor(mMuteColor);
                break;
        }
        label.setTextColor(state == STEP_UPCOMING ? mMuteColor : mInkColor);
    }

    private String resolveDetail(ProvisioningState.Snapshot snapshot) {
        switch (snapshot.phase) {
            case BOOTSTRAP:
                // snapshot.detail is the extracted-entry count (decimal
                // string) by ProvisioningState contract; showing the count
                // here would churn the live region, so the static line is
                // used and only the indeterminate bar signals progress.
                return getString(R.string.setup_detail_bootstrap);
            case OPENCODE_DOWNLOAD:
                if (snapshot.paused) {
                    String pausedDetail = snapshot.detail;
                    if (pausedDetail != null && pausedDetail.contains("verification")) {
                        return getString(R.string.setup_detail_download_verification_failed);
                    }
                    if (pausedDetail != null && !pausedDetail.isEmpty()) return pausedDetail;
                    return getString(R.string.setup_detail_waiting);
                }
                if (snapshot.detail != null && !snapshot.detail.isEmpty()) return snapshot.detail;
                return getString(R.string.setup_detail_resumes);
            case PREPARING:
                if (snapshot.detail != null && !snapshot.detail.isEmpty()) return snapshot.detail;
                return getString(R.string.setup_detail_preparing);
            case FAILED:
                if (isBootstrapFailure(snapshot)) {
                    return getString(R.string.setup_detail_bootstrap_failed);
                }
                if (snapshot.detail != null && !snapshot.detail.isEmpty()) return snapshot.detail;
                return getString(R.string.setup_detail_failed);
            default:
                return snapshot.detail;
        }
    }

    private void renderProgress(ProvisioningState.Snapshot snapshot) {
        int tint = snapshot.phase == ProvisioningState.Phase.FAILED ? mBadColor
                : (snapshot.paused ? mClayColor : mLeafColor);
        ColorStateList tintList = ColorStateList.valueOf(tint);
        mProgressBar.setProgressTintList(tintList);
        mProgressBar.setIndeterminateTintList(tintList);

        boolean determinate = snapshot.phase == ProvisioningState.Phase.OPENCODE_DOWNLOAD
                && snapshot.totalBytes > 0;
        if (!determinate && isReducedMotion()) {
            // Reduced motion: an indeterminate bar would animate forever;
            // hide it and let the step/detail text carry the phase.
            mProgressBar.setIndeterminate(false);
            mProgressBar.setVisibility(View.GONE);
            return;
        }
        mProgressBar.setVisibility(View.VISIBLE);
        mProgressBar.setIndeterminate(!determinate);
        if (determinate) {
            long total = snapshot.totalBytes;
            long downloaded = Math.max(0, snapshot.bytesDownloaded);
            while (total > Integer.MAX_VALUE) {
                total /= 1024;
                downloaded /= 1024;
            }
            mProgressBar.setMax((int) total);
            mProgressBar.setProgress((int) downloaded);
        }
    }

    private void renderBytes(ProvisioningState.Snapshot snapshot) {
        if (snapshot.phase == ProvisioningState.Phase.OPENCODE_DOWNLOAD
                && snapshot.totalBytes > 0 && snapshot.bytesDownloaded >= 0) {
            mBytesText.setVisibility(View.VISIBLE);
            mBytesText.setText(getString(R.string.setup_bytes_format,
                    snapshot.bytesDownloaded / (1024 * 1024),
                    snapshot.totalBytes / (1024 * 1024)));
        } else {
            mBytesText.setVisibility(View.GONE);
        }
    }

    private boolean isReducedMotion() {
        try {
            String value = Settings.Global.getString(getContentResolver(),
                    Settings.Global.ANIMATOR_DURATION_SCALE);
            return value != null && Float.parseFloat(value) == 0f;
        } catch (NumberFormatException e) {
            return false;
        }
    }

}
