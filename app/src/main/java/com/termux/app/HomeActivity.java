package com.termux.app;

import android.content.ComponentName;
import android.content.Intent;
import android.content.ServiceConnection;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;

import com.google.android.material.bottomsheet.BottomSheetDialog;
import com.termux.R;
import com.termux.app.backend.BackendListener;
import com.termux.app.backend.SessionRegistry;
import com.termux.app.home.RingView;
import com.termux.app.home.TimelineReducer;
import com.termux.shared.logger.Logger;
import com.termux.shared.termux.TermuxConstants;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Samura home screen: the conversation surface recreated from
 * {@code mockup.html} (Quiet Terminal) over the ACP backend. Plain
 * framework Views, no Compose. The {@code TermuxService} is bound
 * mirroring {@link TermuxActivity}; backend callbacks are marshalled to
 * the main thread. Launch always creates a fresh session (design §2.1);
 * previous sessions are reached from the sessions sheet.
 */
public final class HomeActivity extends AppCompatActivity implements ServiceConnection {

    private static final String LOG_TAG = "HomeActivity";
    private static final int POLL_INTERVAL_MS = 300;
    private static final int POLL_MAX_ATTEMPTS = 50; // ~15 s
    private static final Typeface MEDIUM =
        Typeface.create("sans-serif-medium", Typeface.NORMAL);

    private static final class PendingPermission {
        final String requestId;
        View cardView;
        boolean answered;
        PendingPermission(String requestId) { this.requestId = requestId; }
    }

    private final Handler mMainHandler = new Handler(Looper.getMainLooper());
    private final TimelineReducer mReducer = new TimelineReducer();
    private final Set<String> mExpandedThoughts = new HashSet<>();
    private final List<PendingPermission> mPendingPermissions = new ArrayList<>();

    private TermuxService mService;
    private boolean mServiceBindRequested;
    private boolean mResumed;
    private boolean mListenerRegistered;
    private boolean mColdStart;
    private boolean mSessionInitDone;

    private String mActiveSessionId;
    private boolean mInFlight;
    private boolean mPolling;
    private String mPollPreviousId;
    private int mPollAttempts;
    private String mLastStatus = "";
    private boolean mModePlan;

    private TextView mSessionsButton;
    private TextView mTitleText;
    private TextView mStatusText;
    private RingView mRing;
    private TextView mRingText;
    private ScrollView mScrollView;
    private View mEmptyState;
    private LinearLayout mTimelineContainer;
    private LinearLayout mPermissionContainer;
    private HorizontalScrollView mSlashScroll;
    private LinearLayout mSlashRow;
    private EditText mInput;
    private TextView mSendButton;
    private TextView mModeChip;

    private int mBgColor;
    private int mRaisedColor;
    private int mLineColor;
    private int mInkColor;
    private int mMuteColor;
    private int mLeafColor;
    private int mClayColor;
    private int mBadColor;

    private final Runnable mPollRunnable = new Runnable() {
        @Override public void run() {
            if (mService == null || isFinishing() || isDestroyed()) {
                mPolling = false;
                return;
            }
            String current = mService.getActiveSamuraSessionId();
            if (current != null
                    && (mPollPreviousId == null || !current.equals(mPollPreviousId))) {
                mActiveSessionId = current;
                mPolling = false;
                updateHeaderTitle();
                updateComposerState();
                updateStatusSubline();
                return;
            }
            mPollAttempts++;
            if (mPollAttempts >= POLL_MAX_ATTEMPTS) {
                mPolling = false;
                updateComposerState();
                updateStatusSubline();
                return;
            }
            mMainHandler.postDelayed(this, POLL_INTERVAL_MS);
        }
    };

    private final BackendListener mBackendListener = new BackendListener() {
        @Override public void onStatus(final String status) {
            mMainHandler.post(new Runnable() {
                @Override public void run() {
                    mLastStatus = status == null ? "" : status;
                    updateStatusSubline();
                }
            });
        }

        @Override public void onUpdate(final JSONObject params) {
            mMainHandler.post(new Runnable() {
                @Override public void run() {
                    mReducer.apply(params);
                    renderTimeline();
                    updateRing();
                    updateSlashRow();
                }
            });
        }

        @Override public void onPermissionRequest(final String requestId, String sessionId,
                                                  final JSONArray options, final JSONObject raw) {
            mMainHandler.post(new Runnable() {
                @Override public void run() {
                    addPermissionCard(requestId, options, raw);
                }
            });
        }

        @Override public void onPromptFinished(final String sessionId, String stopReasonOrError) {
            mMainHandler.post(new Runnable() {
                @Override public void run() {
                    if (mActiveSessionId == null || mActiveSessionId.equals(sessionId)) {
                        mInFlight = false;
                        updateComposerState();
                        updateStatusSubline();
                    }
                }
            });
        }
    };

    @Override
    public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Logger.logDebug(LOG_TAG, "onCreate");
        mColdStart = savedInstanceState == null;

        setContentView(R.layout.activity_home);

        mBgColor = ContextCompat.getColor(this, R.color.samura_bg);
        mRaisedColor = ContextCompat.getColor(this, R.color.samura_raised);
        mLineColor = ContextCompat.getColor(this, R.color.samura_line);
        mInkColor = ContextCompat.getColor(this, R.color.samura_ink);
        mMuteColor = ContextCompat.getColor(this, R.color.samura_mute);
        mLeafColor = ContextCompat.getColor(this, R.color.samura_leaf);
        mClayColor = ContextCompat.getColor(this, R.color.samura_clay);
        mBadColor = ContextCompat.getColor(this, R.color.samura_bad);

        mSessionsButton = findViewById(R.id.home_sessions_button);
        mTitleText = findViewById(R.id.home_title);
        mStatusText = findViewById(R.id.home_status);
        mRing = findViewById(R.id.home_ring);
        mRingText = findViewById(R.id.home_ring_text);
        mScrollView = findViewById(R.id.home_scroll);
        mEmptyState = findViewById(R.id.home_empty_state);
        mTimelineContainer = findViewById(R.id.home_timeline);
        mPermissionContainer = findViewById(R.id.home_permission_container);
        mSlashScroll = findViewById(R.id.home_slash_scroll);
        mSlashRow = findViewById(R.id.home_slash_row);
        mInput = findViewById(R.id.home_input);
        mSendButton = findViewById(R.id.home_send_button);
        mModeChip = findViewById(R.id.home_mode_chip);

        mSessionsButton.setText("\u2261");
        mSessionsButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showSessionsSheet(); }
        });
        findViewById(R.id.home_ring_button).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showContextSheet(); }
        });
        mSendButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { onSendClicked(); }
        });
        mModeChip.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { toggleMode(); }
        });
        mInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) { }
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) { }
            @Override public void afterTextChanged(Editable s) { updateSlashRow(); }
        });
        mInput.setOnEditorActionListener(new TextView.OnEditorActionListener() {
            @Override public boolean onEditorAction(TextView v, int actionId, android.view.KeyEvent event) {
                if (actionId == EditorInfo.IME_ACTION_SEND) {
                    onSendClicked();
                    return true;
                }
                return false;
            }
        });

        renderTimeline();
        updateRing();
        updateHeaderTitle();
        updateComposerState();
        updateStatusSubline();
        ensureServiceBound();
    }

    @Override
    public void onResume() {
        super.onResume();
        mResumed = true;
        tryRegisterListener();
    }

    @Override
    public void onPause() {
        super.onPause();
        mResumed = false;
        clearListener();
    }

    @Override
    public void onDestroy() {
        Logger.logDebug(LOG_TAG, "onDestroy");
        mMainHandler.removeCallbacksAndMessages(null);
        clearListener();
        if (mServiceBindRequested) {
            try {
                unbindService(this);
            } catch (Exception e) {
                // ignore: never bound or already disconnected.
            }
            mServiceBindRequested = false;
        }
        mService = null;
        super.onDestroy();
    }

    @Override
    public void onServiceConnected(ComponentName name, IBinder service) {
        Logger.logDebug(LOG_TAG, "onServiceConnected");
        mService = ((TermuxService.LocalBinder) service).service;
        tryRegisterListener();
        handleSessionOnConnect();
    }

    @Override
    public void onServiceDisconnected(ComponentName name) {
        Logger.logDebug(LOG_TAG, "onServiceDisconnected");
        mService = null;
        mListenerRegistered = false;
        updateComposerState();
    }

    private void ensureServiceBound() {
        if (mServiceBindRequested) return;
        try {
            Intent serviceIntent = new Intent(this, TermuxService.class);
            startService(serviceIntent);
            if (!bindService(serviceIntent, this, 0))
                throw new RuntimeException("bindService() failed");
            mServiceBindRequested = true;
        } catch (Exception e) {
            Logger.logStackTraceWithMessage(LOG_TAG, "HomeActivity failed to start TermuxService", e);
        }
    }

    private void tryRegisterListener() {
        if (mService == null || !mResumed || mListenerRegistered) return;
        mService.setSamuraBackendListener(mBackendListener);
        mListenerRegistered = true;
    }

    private void clearListener() {
        if (mService != null && mListenerRegistered) {
            mService.setSamuraBackendListener(null);
        }
        mListenerRegistered = false;
    }

    /**
     * Cold create: always start a fresh session (design §2.1), capturing
     * the previous active id first so the poll can tell the new session
     * apart. Recreation adopts the current active session instead of
     * creating another one.
     */
    private void handleSessionOnConnect() {
        if (mSessionInitDone || mService == null) return;
        mSessionInitDone = true;
        if (!mColdStart) {
            String current = mService.getActiveSamuraSessionId();
            if (current != null) {
                mActiveSessionId = current;
                updateHeaderTitle();
                updateComposerState();
                updateStatusSubline();
            }
            return;
        }
        String previous = mService.getActiveSamuraSessionId();
        mService.samuraNewSession(TermuxConstants.TERMUX_HOME_DIR_PATH);
        startPollForNewSession(previous);
    }

    private void startPollForNewSession(String previousId) {
        mPollPreviousId = previousId;
        mPollAttempts = 0;
        mPolling = true;
        mMainHandler.removeCallbacks(mPollRunnable);
        mMainHandler.postDelayed(mPollRunnable, POLL_INTERVAL_MS);
        updateStatusSubline();
    }

    private void onSendClicked() {
        if (mService == null) return;
        if (mInFlight) {
            // Stop only requests cancellation; onPromptFinished clears
            // the in-flight state when the prompt actually ends.
            if (mActiveSessionId != null) {
                mService.samuraCancelPrompt(mActiveSessionId);
            }
            return;
        }
        if (mActiveSessionId == null) return;
        String text = mInput.getText().toString().trim();
        if (text.isEmpty()) return;
        mReducer.appendLocalUser(text);
        renderTimeline();
        mInFlight = true;
        updateComposerState();
        updateStatusSubline();
        mInput.setText("");
        mService.samuraSendPrompt(mActiveSessionId, text);
    }

    private void toggleMode() {
        mModePlan = !mModePlan;
        mModeChip.setText(mModePlan
            ? getString(R.string.home_mode_plan) : getString(R.string.home_mode_build));
        mModeChip.setContentDescription(mModePlan ? "Mode: Plan" : "Mode: Build");
    }

    private void updateComposerState() {
        boolean hasSession = mActiveSessionId != null && mService != null;
        mInput.setEnabled(hasSession && !mInFlight);
        mSendButton.setEnabled(hasSession);
        mSendButton.setAlpha(hasSession ? 1f : 0.4f);
        mSendButton.setText(mInFlight ? "\u25a0" : "\u2191");
        mSendButton.setContentDescription(mInFlight ? "Stop" : "Send");
    }

    private void updateStatusSubline() {
        String text;
        if (mInFlight) {
            text = "Working";
        } else if (!mLastStatus.isEmpty()) {
            text = mLastStatus;
        } else if (mPolling || mActiveSessionId == null) {
            text = "Starting session";
        } else {
            text = "Idle";
        }
        mStatusText.setText(text);
    }

    private void updateHeaderTitle() {
        String title = null;
        if (mService != null && mActiveSessionId != null) {
            List<SessionRegistry.SessionInfo> sessions = mService.getSamuraSessions();
            if (sessions != null) {
                for (SessionRegistry.SessionInfo info : sessions) {
                    if (mActiveSessionId.equals(info.sessionId)
                            && info.title != null && !info.title.isEmpty()) {
                        title = info.title;
                        break;
                    }
                }
            }
        }
        if (title == null) {
            title = mActiveSessionId != null ? shortSessionId(mActiveSessionId) : "Session";
        }
        mTitleText.setText(title);
    }

    private static String shortSessionId(String sessionId) {
        return sessionId.length() > 14 ? sessionId.substring(0, 14) : sessionId;
    }

    private void updateRing() {
        long used = mReducer.getUsageUsed();
        long size = mReducer.getUsageSize();
        mRing.setUsage(used, size);
        if (size > 0) {
            long percent = Math.round(100.0 * used / size);
            if (percent < 0) percent = 0;
            if (percent > 100) percent = 100;
            mRingText.setText(percent + "%");
        } else {
            mRingText.setText("\u2014");
        }
    }

    private void updateSlashRow() {
        String text = mInput.getText() == null ? "" : mInput.getText().toString();
        List<String> commands = mReducer.getAvailableCommands();
        mSlashRow.removeAllViews();
        if (!text.startsWith("/") || commands.isEmpty()) {
            mSlashScroll.setVisibility(View.GONE);
            return;
        }
        for (String name : commands) {
            mSlashRow.addView(makeSlashButton(name));
        }
        mSlashScroll.setVisibility(View.VISIBLE);
    }

    private TextView makeSlashButton(final String name) {
        TextView button = makeText("/" + name, 12f, mInkColor);
        button.setTypeface(Typeface.MONOSPACE);
        button.setBackground(ContextCompat.getDrawable(this, R.drawable.home_detail_background));
        button.setPadding(dp(12), dp(8), dp(12), dp(8));
        button.setMinHeight(dp(36));
        button.setGravity(Gravity.CENTER);
        button.setClickable(true);
        button.setFocusable(true);
        LinearLayout.LayoutParams params =
            new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        params.setMargins(0, 0, dp(6), 0);
        button.setLayoutParams(params);
        button.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                String value = "/" + name;
                mInput.setText(value);
                mInput.setSelection(value.length());
            }
        });
        return button;
    }

    private void renderTimeline() {
        boolean wasAtBottom = !mScrollView.canScrollVertically(1);
        List<TimelineReducer.Item> items = mReducer.getItems();
        mTimelineContainer.removeAllViews();
        boolean empty = items.isEmpty();
        mEmptyState.setVisibility(empty ? View.VISIBLE : View.GONE);
        mTimelineContainer.setVisibility(empty ? View.GONE : View.VISIBLE);
        for (int i = 0; i < items.size(); i++) {
            mTimelineContainer.addView(buildItemView(items.get(i), i == items.size() - 1));
        }
        if (wasAtBottom && !empty) {
            mScrollView.post(new Runnable() {
                @Override public void run() {
                    mScrollView.fullScroll(View.FOCUS_DOWN);
                }
            });
        }
    }

    private View buildItemView(TimelineReducer.Item item, boolean isLast) {
        switch (item.kind) {
            case USER:
                return buildUserView(item);
            case AGENT:
                return buildAgentView(item);
            case THOUGHT:
                return buildThoughtView(item);
            case TOOL:
            default:
                return buildToolView(item, isLast);
        }
    }

    private View buildUserView(TimelineReducer.Item item) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.END);
        row.setLayoutParams(new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        row.setPadding(0, dp(6), 0, dp(10));

        TextView bubble = makeText(nullToEmpty(item.body), 14f, mInkColor);
        bubble.setBackground(ContextCompat.getDrawable(this, R.drawable.home_sent_background));
        bubble.setPadding(dp(14), dp(10), dp(14), dp(10));
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.gravity = Gravity.END;
        params.setMargins(dp(40), 0, 0, 0);
        bubble.setLayoutParams(params);
        row.addView(bubble);
        return row;
    }

    private View buildAgentView(TimelineReducer.Item item) {
        TextView text = makeText(nullToEmpty(item.body), 15f, mInkColor);
        text.setLayoutParams(new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        text.setPadding(0, dp(2), 0, dp(14));
        return text;
    }

    private View buildThoughtView(final TimelineReducer.Item item) {
        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        column.setLayoutParams(new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        column.setPadding(0, dp(4), 0, dp(10));

        final String key = thoughtKey(item);
        final boolean expanded = mExpandedThoughts.contains(key);
        final TextView title = makeText(expanded ? "Thought \u25be" : "Thought \u25b8", 13.5f, mMuteColor);
        title.setTypeface(MEDIUM);
        title.setMinHeight(dp(36));
        title.setGravity(Gravity.CENTER_VERTICAL);
        title.setClickable(true);
        title.setFocusable(true);
        title.setLayoutParams(new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        column.addView(title);

        final TextView body = makeText(nullToEmpty(item.body), 13.5f, mMuteColor);
        body.setLayoutParams(new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        body.setVisibility(expanded ? View.VISIBLE : View.GONE);
        column.addView(body);

        title.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                boolean nowExpanded = !mExpandedThoughts.contains(key);
                if (nowExpanded) {
                    mExpandedThoughts.add(key);
                } else {
                    mExpandedThoughts.remove(key);
                }
                body.setVisibility(nowExpanded ? View.VISIBLE : View.GONE);
                title.setText(nowExpanded ? "Thought \u25be" : "Thought \u25b8");
            }
        });
        return column;
    }

    private String thoughtKey(TimelineReducer.Item item) {
        if (item.id != null && !item.id.isEmpty()) return item.id;
        return "thought-" + System.identityHashCode(item);
    }

    private View buildToolView(TimelineReducer.Item item, boolean isLast) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setLayoutParams(new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        FrameLayout rail = new FrameLayout(this);
        rail.setLayoutParams(new LinearLayout.LayoutParams(dp(24),
            ViewGroup.LayoutParams.MATCH_PARENT));
        View line = new View(this);
        line.setBackgroundColor(mLineColor);
        line.setVisibility(isLast ? View.GONE : View.VISIBLE);
        FrameLayout.LayoutParams lineParams = new FrameLayout.LayoutParams(dp(2),
            ViewGroup.LayoutParams.MATCH_PARENT);
        lineParams.gravity = Gravity.CENTER_HORIZONTAL;
        line.setLayoutParams(lineParams);
        rail.addView(line);

        View dot = new View(this);
        dot.setBackground(circleDrawable(statusColor(item.status)));
        FrameLayout.LayoutParams dotParams = new FrameLayout.LayoutParams(dp(10), dp(10));
        dotParams.gravity = Gravity.CENTER_HORIZONTAL | Gravity.TOP;
        dotParams.setMargins(0, dp(6), 0, 0);
        dot.setLayoutParams(dotParams);
        rail.addView(dot);
        row.addView(rail);

        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams contentParams = new LinearLayout.LayoutParams(0,
            ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        content.setLayoutParams(contentParams);
        content.setPadding(0, 0, 0, dp(22));

        String title = !nullToEmpty(item.title).isEmpty() ? item.title
            : (!nullToEmpty(item.toolName).isEmpty() ? item.toolName : "Tool");
        TextView titleView = makeText(title, 15f, mInkColor);
        titleView.setTypeface(MEDIUM);
        titleView.setLayoutParams(new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        content.addView(titleView);

        if (!nullToEmpty(item.body).isEmpty()) {
            TextView bodyView = makeText(item.body, 13.5f, mMuteColor);
            LinearLayout.LayoutParams bodyParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            bodyParams.setMargins(0, dp(2), 0, 0);
            bodyView.setLayoutParams(bodyParams);
            content.addView(bodyView);
        }

        if (!nullToEmpty(item.detail).isEmpty()) {
            TextView detailView = makeText(item.detail, 12f, mInkColor);
            detailView.setTypeface(Typeface.MONOSPACE);
            detailView.setBackground(
                ContextCompat.getDrawable(this, R.drawable.home_detail_background));
            detailView.setPadding(dp(12), dp(12), dp(12), dp(12));
            LinearLayout.LayoutParams detailParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            detailParams.setMargins(0, dp(8), 0, 0);
            detailView.setLayoutParams(detailParams);
            content.addView(detailView);
        }

        row.addView(content);
        return row;
    }

    private int statusColor(TimelineReducer.Status status) {
        if (status == null) return mMuteColor;
        switch (status) {
            case DONE:
            case RUNNING:
                return mLeafColor;
            case PENDING:
                return mClayColor;
            case FAILED:
                return mBadColor;
            default:
                return mMuteColor;
        }
    }

    private Drawable circleDrawable(int color) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setShape(GradientDrawable.OVAL);
        drawable.setColor(color);
        return drawable;
    }

    private Drawable pillDrawable() {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setShape(GradientDrawable.RECTANGLE);
        drawable.setCornerRadius(dp(20));
        drawable.setColor(mBgColor);
        drawable.setStroke(dp(1), mLineColor);
        return drawable;
    }

    private void addPermissionCard(String requestId, JSONArray options, JSONObject raw) {
        if (requestId == null) return;
        for (PendingPermission pending : mPendingPermissions) {
            if (requestId.equals(pending.requestId)) return;
        }
        JSONObject params = raw == null ? null : raw.optJSONObject("params");
        JSONObject toolCall = params == null ? null : params.optJSONObject("toolCall");
        String toolTitle = toolCall == null ? "" : toolCall.optString("title", "");
        if (toolTitle.isEmpty() && toolCall != null) {
            toolTitle = toolCall.optString("name", "");
        }
        if (toolTitle.isEmpty()) toolTitle = "tool";

        final PendingPermission pending = new PendingPermission(requestId);
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(ContextCompat.getDrawable(this, R.drawable.home_card_background));
        card.setPadding(dp(14), dp(14), dp(14), dp(14));
        LinearLayout.LayoutParams cardParams = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cardParams.setMargins(0, 0, 0, dp(10));
        card.setLayoutParams(cardParams);

        TextView titleView = makeText("Allow " + toolTitle + "?", 15f, mInkColor);
        titleView.setTypeface(MEDIUM);
        card.addView(titleView);

        String detail = permissionDetail(toolCall);
        if (!detail.isEmpty()) {
            TextView detailView = makeText(detail, 12f, mMuteColor);
            detailView.setTypeface(Typeface.MONOSPACE);
            LinearLayout.LayoutParams detailParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            detailParams.setMargins(0, dp(8), 0, 0);
            detailView.setLayoutParams(detailParams);
            card.addView(detailView);
        }

        LinearLayout buttonsRow = new LinearLayout(this);
        buttonsRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams buttonsParams = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        buttonsParams.setMargins(0, dp(12), 0, 0);
        buttonsRow.setLayoutParams(buttonsParams);

        boolean hasOption = false;
        if (options != null) {
            for (int i = 0; i < options.length(); i++) {
                JSONObject option = options.optJSONObject(i);
                if (option == null) continue;
                final String optionId = option.optString("optionId", "");
                if (optionId.isEmpty()) continue;
                String name = option.optString("name", optionId);
                hasOption = true;
                TextView button = makeText(name, 14f, mInkColor);
                button.setTypeface(MEDIUM);
                button.setGravity(Gravity.CENTER);
                button.setMinHeight(dp(44));
                button.setBackground(pillDrawable());
                button.setClickable(true);
                button.setFocusable(true);
                LinearLayout.LayoutParams buttonParams = new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                buttonParams.setMargins(dp(4), 0, dp(4), 0);
                button.setLayoutParams(buttonParams);
                button.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        if (pending.answered) return;
                        pending.answered = true;
                        removePermissionCard(pending);
                        if (mService != null) {
                            mService.samuraAnswerPermission(pending.requestId, optionId);
                        }
                    }
                });
                buttonsRow.addView(button);
            }
        }
        if (!hasOption) {
            buttonsRow.addView(makeText("No options provided", 13.5f, mMuteColor));
        }
        card.addView(buttonsRow);

        pending.cardView = card;
        mPendingPermissions.add(pending);
        mPermissionContainer.addView(card);
        mPermissionContainer.setVisibility(View.VISIBLE);
    }

    private void removePermissionCard(PendingPermission pending) {
        mPendingPermissions.remove(pending);
        if (pending.cardView != null && pending.cardView.getParent() == mPermissionContainer) {
            mPermissionContainer.removeView(pending.cardView);
        }
        mPermissionContainer.setVisibility(
            mPendingPermissions.isEmpty() ? View.GONE : View.VISIBLE);
    }

    private void clearPermissionCards() {
        mPendingPermissions.clear();
        mPermissionContainer.removeAllViews();
        mPermissionContainer.setVisibility(View.GONE);
    }

    private static String permissionDetail(JSONObject toolCall) {
        if (toolCall == null) return "";
        Set<String> lines = new LinkedHashSet<>();
        JSONObject rawInput = toolCall.optJSONObject("rawInput");
        if (rawInput != null) {
            String command = rawInput.optString("command", "");
            if (!command.isEmpty()) lines.add(command);
            String cwd = rawInput.optString("cwd", "");
            if (!cwd.isEmpty()) lines.add("cwd: " + cwd);
        }
        JSONArray locations = toolCall.optJSONArray("locations");
        if (locations != null) {
            for (int i = 0; i < locations.length(); i++) {
                JSONObject loc = locations.optJSONObject(i);
                if (loc == null) continue;
                String path = loc.optString("path", "");
                if (!path.isEmpty()) lines.add(path);
            }
        }
        StringBuilder sb = new StringBuilder();
        for (String line : lines) {
            if (sb.length() > 0) sb.append('\n');
            sb.append(line);
        }
        return sb.toString();
    }

    private void showSessionsSheet() {
        if (mService == null) return;
        final BottomSheetDialog dialog = new BottomSheetDialog(this);
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setBackgroundColor(mBgColor);
        content.setPadding(dp(18), dp(22), dp(18), dp(18));

        TextView heading = makeText(getString(R.string.home_sessions_title), 17f, mInkColor);
        heading.setTypeface(Typeface.DEFAULT_BOLD);
        LinearLayout.LayoutParams headingParams = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        headingParams.setMargins(0, 0, 0, dp(10));
        heading.setLayoutParams(headingParams);
        content.addView(heading);

        List<SessionRegistry.SessionInfo> sessions = mService.getSamuraSessions();
        if (sessions == null) sessions = new ArrayList<>();
        if (sessions.isEmpty()) {
            content.addView(makeText("No sessions yet", 14f, mMuteColor));
        }
        for (final SessionRegistry.SessionInfo info : sessions) {
            boolean active = info.sessionId != null && info.sessionId.equals(mActiveSessionId);
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setMinHeight(dp(58));
            row.setPadding(dp(12), dp(8), dp(12), dp(8));
            row.setClickable(true);
            row.setFocusable(true);
            if (active) {
                row.setBackground(
                    ContextCompat.getDrawable(this, R.drawable.home_detail_background));
            }
            LinearLayout.LayoutParams rowParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            rowParams.setMargins(0, 0, 0, dp(4));
            row.setLayoutParams(rowParams);

            View dot = new View(this);
            dot.setBackground(circleDrawable(active ? mLeafColor : mLineColor));
            LinearLayout.LayoutParams dotParams =
                new LinearLayout.LayoutParams(dp(8), dp(8));
            dotParams.setMargins(0, 0, dp(12), 0);
            dot.setLayoutParams(dotParams);
            row.addView(dot);

            LinearLayout texts = new LinearLayout(this);
            texts.setOrientation(LinearLayout.VERTICAL);
            texts.setLayoutParams(new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            String name = info.title != null && !info.title.isEmpty()
                ? info.title : shortSessionId(info.sessionId == null ? "" : info.sessionId);
            texts.addView(makeText(name, 15f, mInkColor));
            String sub = info.cwd != null && !info.cwd.isEmpty() ? info.cwd : "Session";
            texts.addView(makeText(sub, 12f, mMuteColor));
            row.addView(texts);

            row.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    dialog.dismiss();
                    if (info.sessionId != null) switchToSession(info.sessionId);
                }
            });
            content.addView(row);
        }

        TextView newButton = makeText(getString(R.string.home_new_session), 15f, mBgColor);
        newButton.setTypeface(MEDIUM);
        newButton.setGravity(Gravity.CENTER);
        newButton.setMinHeight(dp(44));
        newButton.setPadding(dp(16), dp(10), dp(16), dp(10));
        newButton.setBackground(ContextCompat.getDrawable(this, R.drawable.home_send_background));
        newButton.setClickable(true);
        newButton.setFocusable(true);
        LinearLayout.LayoutParams newParams = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        newParams.setMargins(0, dp(14), 0, 0);
        newButton.setLayoutParams(newParams);
        newButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                dialog.dismiss();
                startNewSessionFromSheet();
            }
        });
        content.addView(newButton);

        dialog.setContentView(content);
        dialog.show();
    }

    private void switchToSession(String sessionId) {
        resetTimelineState();
        mActiveSessionId = sessionId;
        updateHeaderTitle();
        updateComposerState();
        updateStatusSubline();
        if (mService != null) mService.samuraLoadSession(sessionId);
    }

    private void startNewSessionFromSheet() {
        if (mService == null) return;
        String previous = mService.getActiveSamuraSessionId();
        resetTimelineState();
        mActiveSessionId = null;
        updateHeaderTitle();
        updateComposerState();
        updateStatusSubline();
        mService.samuraNewSession(TermuxConstants.TERMUX_HOME_DIR_PATH);
        startPollForNewSession(previous);
    }

    private void resetTimelineState() {
        mReducer.reset();
        clearPermissionCards();
        mExpandedThoughts.clear();
        mInFlight = false;
        renderTimeline();
        updateRing();
        updateSlashRow();
    }

    private void showContextSheet() {
        BottomSheetDialog dialog = new BottomSheetDialog(this);
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setBackgroundColor(mBgColor);
        content.setPadding(dp(18), dp(22), dp(18), dp(18));

        TextView heading = makeText(getString(R.string.home_context_title), 17f, mInkColor);
        heading.setTypeface(Typeface.DEFAULT_BOLD);
        LinearLayout.LayoutParams headingParams = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        headingParams.setMargins(0, 0, 0, dp(14));
        heading.setLayoutParams(headingParams);
        content.addView(heading);

        long used = mReducer.getUsageUsed();
        long size = mReducer.getUsageSize();
        ProgressBar bar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(1000);
        int progress = 0;
        if (size > 0) {
            progress = (int) Math.round(1000.0 * used / size);
            if (progress < 0) progress = 0;
            if (progress > 1000) progress = 1000;
        }
        bar.setProgress(progress);
        Drawable progressDrawable =
            ContextCompat.getDrawable(this, R.drawable.home_context_progress);
        if (progressDrawable != null) bar.setProgressDrawable(progressDrawable);
        bar.setLayoutParams(new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(8)));
        content.addView(bar);

        String detail = size > 0
            ? used + " tokens used of " + size
            : used + " tokens used";
        TextView detailView = makeText(detail, 14f, mMuteColor);
        LinearLayout.LayoutParams detailParams = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        detailParams.setMargins(0, dp(10), 0, 0);
        detailView.setLayoutParams(detailParams);
        content.addView(detailView);

        dialog.setContentView(content);
        dialog.show();
    }

    private TextView makeText(String text, float textSizeSp, int color) {
        TextView view = new TextView(this);
        if (text != null) view.setText(text);
        view.setTextSize(textSizeSp);
        view.setTextColor(color);
        return view;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private static String nullToEmpty(String s) {
        return s == null ? "" : s;
    }
}
