package com.termux.app;

import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ComponentName;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.ServiceConnection;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.text.Editable;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextPaint;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.text.method.LinkMovementMethod;
import android.text.style.BackgroundColorSpan;
import android.text.style.ClickableSpan;
import android.text.style.ForegroundColorSpan;
import android.text.style.LeadingMarginSpan;
import android.text.style.RelativeSizeSpan;
import android.text.style.StrikethroughSpan;
import android.text.style.StyleSpan;
import android.text.style.TypefaceSpan;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.activity.OnBackPressedCallback;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.google.android.material.bottomsheet.BottomSheetBehavior;
import com.google.android.material.bottomsheet.BottomSheetDialog;
import com.termux.R;
import com.termux.app.backend.AgentSessionInfo;
import com.termux.app.backend.Attachment;
import com.termux.app.backend.AttachmentKind;
import com.termux.app.backend.AttachmentStore;
import com.termux.app.backend.BackendListener;
import com.termux.app.backend.ConfigOptionInfo;
import com.termux.app.backend.ModelCatalog;
import com.termux.app.backend.Projects;
import com.termux.app.backend.ProvisioningState;
import com.termux.app.backend.SamuraBackend;
import com.termux.app.backend.SessionRegistry;
import com.termux.app.home.ActiveSessionGuard;
import com.termux.app.home.BodyTap;
import com.termux.app.home.BottomStick;
import com.termux.app.home.CloseConfirm;
import com.termux.app.home.ConfigChips;
import com.termux.app.home.ElicitationForm;
import com.termux.app.home.MarkdownListMarker;
import com.termux.app.home.MarkdownParser;
import com.termux.app.home.ModelPicker;
import com.termux.app.home.ProjectActions;
import com.termux.app.home.ProjectRowSwipe;
import com.termux.app.home.PendingPermissions;
import com.termux.app.home.PromptError;
import com.termux.app.home.ProviderCatalog;
import com.termux.app.home.RingView;
import com.termux.app.home.SessionGroups;
import com.termux.app.home.SessionTitle;
import com.termux.app.home.SessionsSheetSizing;
import com.termux.app.home.StepDotView;
import com.termux.app.home.TaskCard;
import com.termux.app.home.DiffLines;
import com.termux.app.home.SlashCommands;
import com.termux.app.home.TimelineReducer;
import com.termux.app.home.UiIcons;
import com.termux.app.home.TokenCounts;
import com.termux.app.home.ToolCollapse;
import com.termux.app.home.WriteCollapse;
import com.termux.shared.logger.Logger;
import com.termux.shared.termux.TermuxConstants;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.function.Consumer;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Samura home screen: the conversation surface recreated from
 * {@code mockup.html} (Quiet Terminal) over the ACP backend. Plain
 * framework Views, no Compose. The {@code TermuxService} is bound
 * mirroring {@link TermuxActivity}; backend callbacks are marshalled to
 * the main thread. Launch always creates a fresh session (design §2.1);
 * previous sessions are reached from the sessions sheet.
 *
 * <p>Streaming polish (#21): timeline rows are recycled in place per
 * item id (no full rebuild per chunk, so the StepDotView halo never
 * restarts per token); the live item shows a cursor, thoughts show
 * their duration, and running steps tick elapsed seconds.
 *
 * <p>Markdown (#28): agent message rows render through
 * {@link MarkdownParser} segments (pooled child views per segment,
 * layout preserved per chunk); user echoes, thoughts, tool rows and
 * shell folds keep their existing plain rendering.
 *
 * <p>Config chips (#19): mode/model/effort reflect the backend's
 * agent-confirmed options for the active session. Taps go through
 * {@code session/set_config_option}; labels update only on the confirmed
 * callback and stay put (with the backend status) on error.
 *
 * <p>Process-death limitation: if the process dies mid-stream, the
 * in-flight chunk tail is lost (nothing durable holds it). The session
 * itself survives in the backend: relaunching and loading the session
 * from the sheet replays its completed history, and the user continues
 * manually (Continue, or a fresh prompt). No partial output is silently
 * presented as complete — a stopped/finished row keeps the {@code
 * is stopped} marking until a new prompt runs.
 */
public final class HomeActivity extends AppCompatActivity implements ServiceConnection {

    private static final String LOG_TAG = "HomeActivity";
    private static final int POLL_INTERVAL_MS = 300;
    private static final int POLL_MAX_ATTEMPTS = 50; // ~15 s fast window
    private static final int POLL_SLOW_INTERVAL_MS = 2000;
    // Bounded chip-refresh window (#43): at the 300 ms poll cadence this
    // covers ~12 s of backend load/new latency. Bounded because effort
    // is model-dependent and may never be confirmed (spike #18).
    private static final int CHIP_REFRESH_MAX_ATTEMPTS = 40;
    private static final long AWAY_DEBOUNCE_MS = 750L;
    private static final Typeface MEDIUM =
        Typeface.create("sans-serif-medium", Typeface.NORMAL);

    private static final class PendingPermission {
        final String requestId;
        View cardView;
        boolean answered;
        PendingPermission(String requestId) { this.requestId = requestId; }
    }

    private static final class PendingElicitation {
        final String requestId;
        View cardView;
        boolean answered;
        PendingElicitation(String requestId) { this.requestId = requestId; }
    }

    private static final class ElicitationOptionRow {
        final String value;
        final LinearLayout row;
        final TextView title;
        final TextView description;

        ElicitationOptionRow(String value, LinearLayout row, TextView title,
                             TextView description) {
            this.value = value;
            this.row = row;
            this.title = title;
            this.description = description;
        }
    }

    // Markdown child view types for agent rows (#28): pooled per
    // segment index inside the agent column, reused across renders
    // of the same item when the segment kind at that index is
    // unchanged, replaced (never left stale) when it differs.
    // Rendered-diff row cap (#34): expanded edit cards show at most
    // this many classified lines (plus a "+N more" footer), so a huge
    // write never janks the timeline; classification itself is capped
    // in DiffLines.
    private static final int DIFF_MAX_RENDERED_LINES = 120;

    // Composer attachment picker (#22): request code + the MIME types
    // offered per model capability (text always; image/PDF only when
    // the resolved model advertises them). Byte classification at
    // staging remains the authority when providers ignore the filter.
    private static final int REQ_ATTACH_FILES = 4101;
    private static final String[] ATTACH_TEXT_MIME_TYPES = {
            "text/plain", "text/markdown", "text/x-markdown",
            "text/x-java-source", "text/javascript", "text/x-python",
            "text/x-csrc", "text/x-c++src", "text/x-kotlin",
            "text/x-shellscript", "text/yaml", "application/yaml",
            "text/x-yaml", "application/json", "application/xml",
            "text/xml", "text/csv", "text/html", "text/css",
            "image/svg+xml"
    };
    private static final String[] ATTACH_IMAGE_MIME_TYPES = {
            "image/png", "image/jpeg", "image/gif", "image/webp"
    };

    private static final int MD_TEXT = 0;
    private static final int MD_CODE = 1;
    private static final int MD_TABLE = 2;
    private static final int MD_QUOTE = 3;
    private static final int MD_RULE = 4;

    private static final class MarkdownChild {
        int type;
        View root;
        TextView textView;
    }

    /** Recycled row views for one timeline slot (single item or a
     *  shell-activity fold), bound in place on every render. */
    private static final class ItemViewHolder {
        View root;
        TimelineReducer.Item item;
        // USER: root text itself or its bubble. AGENT rows render
        // markdown into markdownView instead (textView stays null).
        TextView textView;
        // USER bubble attachments (#22): chip column inside the sent
        // bubble above the text; rebuilt only when the item or its
        // attachment count changes (userAttachmentsItem/Count cache).
        LinearLayout userAttachmentsView;
        TimelineReducer.Item userAttachmentsItem;
        int userAttachmentsCount = -1;
        // AGENT markdown (#28): column of pooled segment children,
        // plus the last source/segments rendered into it, so an
        // unchanged rebind (including a per-chunk rebind whose text
        // did not reach this row) skips the rebuild entirely and a
        // changed text reuses unchanged prefix segment views.
        LinearLayout markdownView;
        String markdownText;
        List<MarkdownParser.Segment> markdownSegments;
        final List<MarkdownChild> markdownChildren = new ArrayList<>();
        // THOUGHT / shell fold / collapsed write summary (#29).
        TextView labelView;
        ImageView chevronView;
        TextView bodyView;
        // TOOL.
        StepDotView dotView;
        View lineView;
        TextView titleView;
        TextView elapsedView;
        TextView detailView;
        // Rendered diff (#34): coloured line rows for expanded
        // edit/write cards. diffItem/diffKey cache the last render so
        // ordinary rebinds skip the rebuild (same idea as
        // writeSummaryText).
        LinearLayout diffView;
        TimelineReducer.Item diffItem;
        int diffKey;
        LinearLayout contentView;
        View actionRowView;
        // Collapsed-write summary row (#29): its label/chevron reuse
        // the fields above; writeSummaryText caches the last plain
        // summary rendered so unchanged binds skip the span rebuild.
        View writeSummaryRow;
        String writeSummaryText;
        // Live task-card summary row (#35): one-line collapsed chrome
        // for task items while pending/running/done. Own label/
        // chevron (the write row's are occupied by #29 state);
        // taskSummaryText caches the last plain summary like
        // writeSummaryText. markdownOwner tracks which item the
        // pooled markdown children belong to (tool holders reuse
        // the agent markdown fields above for subagent output).
        View taskSummaryRow;
        TextView taskLabelView;
        ImageView taskChevronView;
        String taskSummaryText;
        // Generic tool-card summary row (collapsed by default): same
        // one-line chrome as the live task cards above, with its own
        // fields so task and tool state never collide on a recycled
        // holder.
        View toolSummaryRow;
        TextView toolLabelView;
        ImageView toolChevronView;
        String toolSummaryText;
        TimelineReducer.Item markdownOwner;
        // ERROR (#error-display): dedicated fields so the pooled-
        // holder reset in bindErrorHolder is auditable field by field.
        TextView errorLabelView;
        TextView errorGuidanceView;
        TextView errorCleanedView;
        TextView errorDetailView;
        View errorActionsRow;
        TextView errorRetryButton;
        TextView errorSwitchButton;
        TextView errorTerminalButton;
        View errorDetailsToggle;
        ImageView errorDetailsChevron;
        // Expanded-body tap record (#30): raw down/up of the
        // in-flight gesture on this holder's body views, fed to
        // BodyTap.isTap by the click handler. Written by a
        // non-consuming touch listener, reset on bind/down/click.
        float bodyTapDownX;
        float bodyTapDownY;
        float bodyTapUpX;
        float bodyTapUpY;
        long bodyTapDownMs;
        long bodyTapUpMs;
        boolean bodyTapHasDown;
        // A completed up record awaiting click-path judgment: set
        // on every ACTION_UP (which clears HasDown), consumed by
        // bodyClickIsTap, reset on down/bind.
        boolean bodyTapHasUp;
        // Set on cancel/multi-touch/max-excursion drag: the next
        // click (if framework dispatch delivers one anyway) must
        // not toggle.
        boolean bodyTapInvalidated;
    }

    private static final class EarlierFoldHolder {
        View root;
        TextView labelView;
        ImageView chevronView;
        LinearLayout expandedView;
    }

    /** One render slot: a single item, or a run of shell items folded
     *  into one summary row (keyed by the run's first item). */
    private static final class Slot {
        final String key;
        final List<TimelineReducer.Item> items;
        final boolean shell;

        Slot(String key, List<TimelineReducer.Item> items, boolean shell) {
            this.key = key;
            this.items = items;
            this.shell = shell;
        }
    }

    private final Handler mMainHandler = new Handler(Looper.getMainLooper());
    private final TimelineReducer mReducer = new TimelineReducer();
    private final Set<String> mExpandedThoughts = new HashSet<>();
    private final List<PendingPermission> mPendingPermissions = new ArrayList<>();
    private final PendingPermissions mPermissionIds = new PendingPermissions();
    private final List<PendingElicitation> mPendingElicitations = new ArrayList<>();
    private final PendingPermissions mElicitationIds = new PendingPermissions();

    private TermuxService mService;
    private boolean mServiceBindRequested;
    private boolean mResumed;
    private boolean mListenerRegistered;
    private boolean mSessionInitDone;
    private String mPendingDeepLinkSessionId;

    private final Runnable mAwayRunnable = new Runnable() {
        @Override public void run() {
            if (!mResumed && mService != null) {
                mService.setAgentUiResumed(false);
            }
        }
    };

    private final ProvisioningState.Listener mProvisioningListener =
            new ProvisioningState.Listener() {
                @Override public void onProvisioningState(
                        final ProvisioningState.Snapshot snapshot) {
                    if (snapshot == null) return;
                    if (snapshot.phase == ProvisioningState.Phase.READY) {
                        mMainHandler.post(new Runnable() {
                            @Override public void run() {
                                if (isFinishing() || isDestroyed()) return;
                                if (mPendingDeepLinkSessionId != null) {
                                    handlePendingDeepLinkIfReady();
                                } else if (!mSessionInitDone) {
                                    handleSessionOnConnect();
                                }
                            }
                        });
                    } else if (snapshot.phase == ProvisioningState.Phase.FAILED) {
                        mMainHandler.post(new Runnable() {
                            @Override public void run() {
                                if (isFinishing() || isDestroyed()) return;
                                if (mPendingDeepLinkSessionId == null) return;
                                mPendingDeepLinkSessionId = null;
                                mSessionInitDone = false;
                                mLastStatus = "Setup failed";
                                showToast("Setup failed");
                                updateStatusSubline();
                            }
                        });
                    }
                }
            };

    private String mActiveSessionId;
    private String mActiveProjectPath;
    private String mActiveProjectNotice;
    private boolean mInFlight;
    private boolean mPolling;
    private String mPollPreviousId;
    private int mPollAttempts;
    private int mChipRefreshAttempts;
    private boolean mChipRefreshPending;
    private String mLastStatus = "";
    // Transient per-session status (#20: retry scheduled / compaction);
    // "" when none. Set only for the active session (onSessionStatus is
    // session-isolated) and cleared on prompt finish, Stop, and every
    // session transition (resetTimelineState).
    private String mSessionStatus = "";
    private String mLastSentText = "";
    private boolean mEarlierExpanded;
    private boolean mStopped;
    private String mPollSuccessToast;
    private final Set<String> mHiddenActionRows = new HashSet<>();
    private final Set<String> mExpandedShells = new HashSet<>();
    // Manually expanded successful writes (#29); absent = collapsed
    // by default. Same semantics as mExpandedThoughts/mExpandedShells.
    private final Set<String> mExpandedWrites = new HashSet<>();
    // Manually expanded task cards (#35); absent = collapsed by
    // default while pending/running/done. Same latch semantics.
    private final Set<String> mExpandedTasks = new HashSet<>();
    // Manually expanded generic tool cards; absent = collapsed by
    // default while pending/running/done. Same latch semantics.
    private final Set<String> mExpandedTools = new HashSet<>();
    // Manually expanded error-card details (#error-display), keyed by
    // item.id; absent = collapsed. Same latch semantics as above.
    private final Set<String> mExpandedErrorDetails = new HashSet<>();
    private View mKeysExtra;

    // Incremental rendering (#21): one recycled holder per slot key, so
    // a streamed chunk updates only its own row in place.
    private final Map<String, ItemViewHolder> mItemViews = new LinkedHashMap<>();
    private final Map<String, ItemViewHolder> mEarlierViews = new LinkedHashMap<>();
    private EarlierFoldHolder mEarlierFold;
    private View mContinueRow;
    private TextView mContinueButton;
    private boolean mTickerRunning;

    private ImageView mSessionsButton;
    private TextView mTitleText;
    private TextView mStatusText;
    private RingView mRing;
    private TextView mRingText;
    // Live context-sheet views (#22): set while the sheet shows so
    // updateRing() can re-derive title/bar/text from the same usage
    // snapshot; cleared on dismiss.
    private BottomSheetDialog mContextDialog;
    private TextView mContextHeading;
    private ProgressBar mContextBar;
    private TextView mContextDetail;
    private ScrollView mScrollView;
    // Sticky autoscroll state (#25): explicit stickiness owned by
    // BottomStick, not sampled scroll geometry. mUserTouchingScroll
    // is true during a user touch-drag on the ScrollView (DOWN/MOVE
    // until UP/CANCEL); user-scroll positions are fed to the stick
    // state only during a drag, so programmatic scrolls (the queued
    // follow-scroll, jump-to-latest) never unstick. mTimelineEmpty
    // mirrors the last render's emptiness for the jump pill, which
    // the scroll listener refreshes between renders.
    private final BottomStick mBottomStick = new BottomStick();
    private boolean mUserTouchingScroll;
    private boolean mTimelineEmpty = true;
    private TextView mJumpToLatestPill;
    private View mEmptyState;
    private LinearLayout mTimelineContainer;
    private LinearLayout mPermissionContainer;
    private HorizontalScrollView mSlashScroll;
    private LinearLayout mSlashRow;
    private EditText mInput;
    private ImageView mSendButton;
    // Composer attachments (#22): attach button + pending-chip tray.
    private ImageView mAttachButton;
    private View mAttachTray;
    private LinearLayout mAttachRow;
    /** Staged copies awaiting send, in pick order. */
    private final List<Attachment> mPendingAttachments = new ArrayList<>();
    /** Picker URIs waiting for sequential staging (budget-exact). */
    private final List<Uri> mStagingQueue = new ArrayList<>();
    private boolean mStagingInFlight;
    // Queued follow-up (#67): dedicated Stop button plus the chip
    // naming the message waiting behind the in-flight prompt. The
    // backend owns delivery; the driver mirrors its transitions via
    // onQueuedPromptChanged (plus the dispatch outcome for the text).
    private ImageView mStopButton;
    private View mQueuedRow;
    private TextView mQueuedText;
    private boolean mQueuedMessagePresent;
    private boolean mQueueSendPending;
    private String mQueuedMessageText;
    private final List<Attachment> mQueuedMessageAttachments = new ArrayList<>();
    // Model capabilities (#22): resolved for the confirmed model value
    // of the active session. Null = unresolved (attach disabled rather
    // than guessing); the pending value guards superseded lookups.
    private ModelCatalog.Capabilities mModelCapabilities;
    private String mCapabilitiesModelValue;
    private String mCapabilitiesPendingModelValue;
    private TextView mModeChip;
    private TextView mModelChip;
    private TextView mEffortChip;
    // Agent-confirmed config options for the active session (#19), plus the
    // single in-flight set_config_option latch (null = idle): chip labels
    // change only in onConfigChanged, never optimistically, and the latch
    // clears only on the matching completion/failure for its session.
    private List<ConfigOptionInfo> mActiveConfigOptions;
    private ConfigChips.PendingSwitch mPendingConfig;
    private BottomSheetDialog mConfigPickerDialog;
    // Live sessions-sheet views (#20): set while the sheet shows so a
    // refresh/delete callback can rebuild its rows in place; cleared
    // on dismiss.
    private BottomSheetDialog mSessionsDialog;
    private LinearLayout mSessionsRows;
    private LinearLayout mProjectRows;
    // Session the user tapped Fork on (#62), recorded at tap time so a
    // fork failure status can re-enable the row (the refreshed rows
    // rebuild on success instead). Cleared on failure and on refresh.
    private String mPendingForkSessionId;
    // Project row with a swipe-revealed action layer open (#34); only
    // one at a time, cleared with the sheet.
    private View mOpenProjectSwipe;
    // Session the user tapped Delete on, recorded at tap time so the
    // active-deleted reset in onAgentSessionsRefreshed can tell a
    // genuine delete eviction apart from a snapshot that merely omits
    // a switch target (see ActiveSessionGuard). Cleared on switch,
    // on delete failure, and when consumed.
    private String mPendingDeleteSessionId;
    private final CloseConfirm mCloseConfirm = new CloseConfirm();
    private final OnBackPressedCallback mBackCallback = new OnBackPressedCallback(true) {
        @Override public void handleOnBackPressed() {
            if (!mCloseConfirm.onBack(SystemClock.uptimeMillis())) {
                showToast("Swipe back again to close");
                return;
            }
            new AlertDialog.Builder(HomeActivity.this)
                    .setTitle("Close Samura?")
                    .setMessage("Sessions keep running in the background.")
                    .setNegativeButton("Cancel", null)
                    .setPositiveButton("Close", new DialogInterface.OnClickListener() {
                        @Override public void onClick(DialogInterface dialog, int which) {
                            finish();
                        }
                    })
                    .setOnDismissListener(new DialogInterface.OnDismissListener() {
                        @Override public void onDismiss(DialogInterface dialog) {
                            mCloseConfirm.reset();
                        }
                    })
                    .show();
        }
    };
    // True after a delete-caused reset to a backend with no active
    // session: the subline stays "No session" (not "Starting
    // session") and no poll churns for a session that will never
    // arrive. Cleared on explicit new/switch and on poll adoption.
    private boolean mIntentionallyNoSession;
    private ViewGroup mScrollContent;
    private TextView mSessionHeading;
    private TextView mSessionSub;
    private LinearLayout mFooter;
    private TextView mToast;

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
            // Cancelled polls (a deliberate switch supersedes them)
            // must never run queued work again.
            if (!mPolling) return;
            String current = mService.getActiveSamuraSessionId();
            if (ActiveSessionGuard.shouldAdoptPolled(
                    mActiveSessionId, current, mPollPreviousId)) {
                mActiveSessionId = current;
                pushAgentUiSession();
                mPolling = false;
                mIntentionallyNoSession = false;
                // Anything streamed in while the active id was unknown
                // may belong to the previous session: start clean.
                resetTimelineState();
                mReducer.setSessionId(current);
                updateHeaderTitle();
                updateComposerState();
                updateStatusSubline();
                updateConfigChips();
                if (mPollSuccessToast != null) {
                    String message = mPollSuccessToast;
                    mPollSuccessToast = null;
                    showToast(message);
                }
                return;
            }
            mPollAttempts++;
            if (mPollAttempts >= POLL_MAX_ATTEMPTS) {
                if (mActiveSessionId == null) {
                    // Fast window exhausted with no session adopted: do
                    // not wedge the composer forever. The backend is the
                    // sole session creator (loadOrNew on every initialize/
                    // respawn), so keep discovering at a slow cadence
                    // until it creates/loads a session this poll can
                    // adopt (success path above clears mPolling). Pure
                    // discovery avoids racing a duplicate session/new
                    // against the backend's in-flight loadOrNew.
                    mMainHandler.postDelayed(this, POLL_SLOW_INTERVAL_MS);
                    return;
                }
                mPolling = false;
                mPollSuccessToast = null;
                updateComposerState();
                updateStatusSubline();
                return;
            }
            mMainHandler.postDelayed(this, POLL_INTERVAL_MS);
        }
    };

    /** Bounded re-read of backend-cached confirmed options while any
     *  chip is still UNKNOWN (#43). Self-arms from updateConfigChips();
     *  the attempt counter is reset only on session transitions
     *  (resetTimelineState / service connect), never on re-arm, so the
     *  bound applies. Stops when all chips confirm, on pause/destroy,
     *  or when the attempt bound is exhausted. */
    private final Runnable mChipRefreshRunnable = new Runnable() {
        @Override public void run() {
            mChipRefreshPending = false;
            if (!mResumed || isFinishing() || isDestroyed()) return;
            mChipRefreshAttempts++;
            if (mChipRefreshAttempts > CHIP_REFRESH_MAX_ATTEMPTS) return;
            updateConfigChips();
        }
    };

    private final Runnable mEndLoadRunnable = new Runnable() {
        @Override public void run() {
            if (mReducer.isLoadMode()) {
                mReducer.setLoadMode(false);
                renderTimeline();
            }
        }
    };

    /** ~1s cadence refresh of ticking durations (thought label, running
     *  step elapsed). Started/stopped by {@link #updateTickerState()};
     *  callbacks are removed on pause/destroy so nothing leaks. */
    private final Runnable mElapsedTicker = new Runnable() {
        @Override public void run() {
            mTickerRunning = false;
            if (!mResumed || isFinishing() || isDestroyed()) return;
            refreshTickingDurations();
            updateTickerState();
        }
    };

    private final Runnable mToastRunnable = new Runnable() {
        @Override public void run() {
            if (mToast != null) mToast.setVisibility(View.GONE);
        }
    };

    /** The single stored follow-scroll runnable (#25): posted
     *  (coalesced by {@link BottomStick}) after a render while stuck,
     *  so a token burst queues one scroll to wherever the bottom is
     *  when it runs instead of racing each chunk's layout. Clears
     *  the pending latch first, then re-checks stickiness in case a
     *  user scroll-away landed after posting (its unstick also
     *  dequeues this runnable, so this is the second line). */
    private final Runnable mScrollToBottomRunnable = new Runnable() {
        @Override public void run() {
            mBottomStick.onPendingScrollRun();
            if (!mBottomStick.isStuck() || mScrollView == null) return;
            mScrollView.fullScroll(View.FOCUS_DOWN);
        }
    };

    /** Feeds user-drag scroll positions into the stick state (#25)
     *  and refreshes the jump-to-latest pill. Programmatic scrolls
     *  (no touch in progress) never unstick, but still refresh the
     *  pill so it hides once the bottom is reached. */
    private final ViewTreeObserver.OnScrollChangedListener mScrollChangedListener =
        new ViewTreeObserver.OnScrollChangedListener() {
            @Override public void onScrollChanged() {
                if (mUserTouchingScroll && mScrollView != null) {
                    boolean atBottom = !mScrollView.canScrollVertically(1);
                    if (mBottomStick.onUserScroll(atBottom)) {
                        mScrollView.removeCallbacks(mScrollToBottomRunnable);
                    }
                }
                updateJumpToLatestPill();
            }
        };

    private final BackendListener mBackendListener = new BackendListener() {
        @Override public void onStatus(final String status) {
            mMainHandler.post(new Runnable() {
                @Override public void run() {
                    // A config failure carries its session id; a late one
                    // for a previous session must neither overwrite this
                    // session's status nor clear a newer pending latch
                    // (the correlated onConfigFailed clears only its own).
                    String failedSession = ConfigChips.failedSessionId(status);
                    boolean staleConfigFailure = failedSession != null
                            && mActiveSessionId != null
                            && !failedSession.equals(mActiveSessionId);
                    // Prompt errors live only in the timeline (#error-display):
                    // the header subline is state-only (Working/Idle/Stopped),
                    // so filtered statuses never land in mLastStatus and do
                    // not re-derive it. The dead-handle "acp not running"
                    // string is filtered only while a prompt is in flight;
                    // outside a prompt it keeps its header feedback. A
                    // filtered prompt error clears mLastStatus instead in
                    // onPromptFinished, so the subline falls through to Idle.
                    boolean filteredPromptError = PromptError.isPromptErrorStatus(status)
                            || ("acp not running".equals(status) && mInFlight);
                    if (!staleConfigFailure && !filteredPromptError) {
                        mLastStatus = status == null ? "" : status;
                    }
                    if (!filteredPromptError) {
                        updateStatusSubline();
                    }
                    // A failed delete leaves its row in place: rebuild
                    // the open sheet so the tapped Delete button is
                    // re-enabled for a retry (rows are the only state
                    // the failure changed). Success arrives via
                    // onAgentSessionsRefreshed instead.
                    if (status != null && status.startsWith("session/delete failed")) {
                        // The tapped delete did not happen: forget the
                        // pending-delete marker so no later snapshot
                        // can misread this session as deleted.
                        if (mPendingDeleteSessionId != null && status.startsWith(
                                "session/delete failed ["
                                        + mPendingDeleteSessionId + "]")) {
                            mPendingDeleteSessionId = null;
                        }
                        if (mSessionsDialog != null && mSessionsDialog.isShowing()) {
                            rebuildSessionsRows();
                        }
                    }
                    // A failed fork (#62) leaves no row behind: rebuild
                    // the open sheet so the tapped Fork button is
                    // re-enabled for a retry; the readable
                    // "session/fork failed [id]: ..." status above is
                    // the feedback. Success arrives via
                    // onAgentSessionsRefreshed instead.
                    if (status != null && status.startsWith("session/fork failed")) {
                        if (mPendingForkSessionId != null && status.startsWith(
                                "session/fork failed ["
                                        + mPendingForkSessionId + "]")) {
                            mPendingForkSessionId = null;
                        }
                        if (mSessionsDialog != null && mSessionsDialog.isShowing()) {
                            rebuildSessionsRows();
                        }
                    }
                }
            });
        }

        @Override public void onUpdate(final JSONObject params) {
            mMainHandler.post(new Runnable() {
                @Override public void run() {
                    // Session isolation: drop other sessions' streams
                    // (the reducer re-checks against its bound session).
                    String updateSessionId = params == null ? ""
                        : params.optString("sessionId", "");
                    if (mActiveSessionId != null && !updateSessionId.isEmpty()
                            && !updateSessionId.equals(mActiveSessionId)) return;
                    mReducer.apply(params);
                    renderTimeline();
                    updateRing();
                    updateSlashRow();
                    if (mReducer.isLoadMode()) scheduleEndLoadWatch();
                }
            });
        }

        @Override public void onPermissionRequest(final String requestId, String sessionId,
                                                  final JSONArray options, final JSONObject raw) {
            final String permissionSessionId = sessionId;
            mMainHandler.post(new Runnable() {
                @Override public void run() {
                    if (mActiveSessionId != null && permissionSessionId != null
                            && !permissionSessionId.isEmpty()
                            && !permissionSessionId.equals(mActiveSessionId)) return;
                    addPermissionCard(requestId, options, raw);
                }
            });
        }

        @Override public void onElicitationRequest(final String requestId, String sessionId,
                                                   final JSONObject schema,
                                                   final JSONObject raw) {
            final String elicitationSessionId = sessionId;
            mMainHandler.post(new Runnable() {
                @Override public void run() {
                    if (mActiveSessionId != null && elicitationSessionId != null
                            && !elicitationSessionId.isEmpty()
                            && !elicitationSessionId.equals(mActiveSessionId)) return;
                    addElicitationCard(requestId, raw);
                }
            });
        }

        @Override public void onConfigChanged(final String configSessionId,
                                              final List<ConfigOptionInfo> options) {
            mMainHandler.post(new Runnable() {
                @Override public void run() {
                    // Session isolation (same guard pattern as onUpdate,
                    // strict while the active id is still being adopted):
                    // another session's confirmed values never touch this
                    // session's chips. Adoption/switch re-reads stored
                    // state from the service, so nothing is lost.
                    if (configSessionId == null
                            || !configSessionId.equals(mActiveSessionId)) return;
                    mActiveConfigOptions = options == null ? null
                            : new ArrayList<>(options);
                    // Only the pending switch's own confirmation (same
                    // session + config now at the requested value) clears
                    // the latch and any failure text it owns; unrelated
                    // load/new captures leave both untouched.
                    if (ConfigChips.completesPending(
                            mPendingConfig, configSessionId, options)) {
                        mPendingConfig = null;
                        if (mLastStatus != null && mLastStatus.startsWith(
                                ConfigChips.CONFIG_FAILURE_PREFIX)) {
                            mLastStatus = "";
                        }
                    }
                    updateConfigChips();
                    updateStatusSubline();
                }
            });
        }

        @Override public void onConfigFailed(final String failedSessionId,
                                             final String configId, String message) {
            mMainHandler.post(new Runnable() {
                @Override public void run() {
                    // Correlated latch release: only the pending switch's
                    // own failure clears it. The readable text arrives on
                    // the preceding onStatus (same queue order).
                    if (!ConfigChips.matchesPendingFailure(
                            mPendingConfig, failedSessionId, configId)) return;
                    mPendingConfig = null;
                    updateConfigChips();
                    updateStatusSubline();
                }
            });
        }

        @Override public void onSessionStatus(final String statusSessionId,
                                              final String status) {
            mMainHandler.post(new Runnable() {
                @Override public void run() {
                    // Session isolation (#20): a background session's
                    // retry/compaction status never lands on the active
                    // session's line (the backend map keeps it per
                    // session; switching back starts clean by design).
                    if (statusSessionId == null
                            || !statusSessionId.equals(mActiveSessionId)) return;
                    mSessionStatus = status == null ? "" : status;
                    updateStatusSubline();
                }
            });
        }

        @Override public void onAgentSessionsRefreshed(final List<AgentSessionInfo> sessions) {
            mMainHandler.post(new Runnable() {
                @Override public void run() {
                    // Titles follow refreshes (and deletes): the
                    // backend merged them into the registry already,
                    // so the header re-reads the merged title.
                    updateHeaderTitle();
                    // A completed refresh settles any tapped fork
                    // (#62): success landed its row via the rebuild
                    // below; failure already cleared this in onStatus.
                    mPendingForkSessionId = null;
                    if (mSessionsDialog != null && mSessionsDialog.isShowing()) {
                        rebuildSessionsRows();
                    }
                    // Active session deleted (#20): reset only for a
                    // tap-initiated delete of the shown session that
                    // the backend has evicted (see ActiveSessionGuard
                    // — a truncated snapshot during a switch load
                    // must never qualify). Adopt the fresh session
                    // through the existing new-session poll, which
                    // resets the timeline and rebinds the reducer to
                    // the new id.
                    String active = mActiveSessionId;
                    String backendActive = mService == null ? null
                            : mService.getActiveSamuraSessionId();
                    if (ActiveSessionGuard.shouldResetAfterDelete(
                            active, mPendingDeleteSessionId, sessions,
                            backendActive)) {
                        mPendingDeleteSessionId = null;
                        resetTimelineState();
                        mActiveSessionId = null;
                        pushAgentUiSession();
                        mPollSuccessToast = null;
                        if (backendActive == null) {
                            // Intentionally session-less: the deleted
                            // active session is not replaced (backend
                            // suppression). No poll churn — composer
                            // stays disabled, empty state shows, and
                            // the subline reads "No session" until an
                            // explicit new/switch clears the flag.
                            mIntentionallyNoSession = true;
                            mPolling = false;
                            mMainHandler.removeCallbacks(mPollRunnable);
                        }
                        updateHeaderTitle();
                        updateComposerState();
                        updateStatusSubline();
                        updateConfigChips();
                        if (backendActive != null) {
                            startPollForNewSession(active);
                        }
                    }
                }
            });
        }

        @Override public void onPromptFinished(final String sessionId, String stopReasonOrError) {
            onPromptFinished(sessionId, stopReasonOrError,
                    BackendListener.PromptOutcome.SUCCESS);
        }

        @Override public void onPromptFinished(final String sessionId, String stopReasonOrError,
                                               final BackendListener.PromptOutcome outcome) {
            final String reason = stopReasonOrError;
            mMainHandler.post(new Runnable() {
                @Override public void run() {
                    if (mActiveSessionId == null || mActiveSessionId.equals(sessionId)) {
                        mInFlight = false;
                        // A finished prompt never leaves a queued chip
                        // behind (#67): delivery already cleared it via
                        // onQueuedPromptChanged; this covers the paths
                        // where the finish raced ahead of that notice.
                        mQueuedMessagePresent = false;
                        mQueuedMessageText = null;
                        mQueuedMessageAttachments.clear();
                        refreshQueuedChip();
                        // Transient retry/compaction status (#20) never
                        // outlives its prompt (the backend clears its
                        // per-session map at the same point).
                        mSessionStatus = "";
                        boolean cancelled = outcome == BackendListener.PromptOutcome.CANCELLED;
                        mStopped = cancelled;
                        mReducer.onPromptFinished(cancelled);
                        boolean errorFinish = outcome == BackendListener.PromptOutcome.FAILED
                            && sessionId != null && sessionId.equals(mActiveSessionId);
                        if (errorFinish) {
                            String raw = reason == null ? "" : reason;
                            if (raw.startsWith("prompt error: ")) {
                                raw = raw.substring("prompt error: ".length());
                            }
                            PromptError.Kind kind = PromptError.classify(raw);
                            mReducer.appendPromptError(kind, PromptError.clean(raw), raw, mLastSentText);
                            mLastStatus = "";
                        }
                        updateComposerState();
                        updateStatusSubline();
                        renderTimeline();
                    }
                }
            });
        }

        @Override public void onQueuedPromptChanged(final String sessionId,
                                                    final boolean queued) {
            mMainHandler.post(new Runnable() {
                @Override public void run() {
                    // Session isolation (#67): only the active
                    // session's chip mirrors backend queue state;
                    // switching to a session re-seeds from the service.
                    if (sessionId == null || !sessionId.equals(mActiveSessionId)) return;
                    if (queued) {
                        mQueuedMessagePresent = true;
                    } else {
                        mQueuedMessagePresent = false;
                        mQueuedMessageText = null;
                        mQueuedMessageAttachments.clear();
                    }
                    refreshQueuedChip();
                }
            });
        }
    };

    @Override
    public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Logger.logDebug(LOG_TAG, "onCreate");
        getOnBackPressedDispatcher().addCallback(this, mBackCallback);
        captureDeepLink(getIntent());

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
        mJumpToLatestPill = findViewById(R.id.home_jump_latest);
        mEmptyState = findViewById(R.id.home_empty_state);
        mTimelineContainer = findViewById(R.id.home_timeline);
        mPermissionContainer = findViewById(R.id.home_permission_container);
        mSlashScroll = findViewById(R.id.home_slash_scroll);
        mSlashRow = findViewById(R.id.home_slash_row);
        mInput = findViewById(R.id.home_input);
        mSendButton = findViewById(R.id.home_send_button);
        mAttachButton = findViewById(R.id.home_attach_button);
        mAttachTray = findViewById(R.id.home_attach_tray);
        mAttachRow = findViewById(R.id.home_attach_row);
        mStopButton = findViewById(R.id.home_stop_button);
        mQueuedRow = findViewById(R.id.home_queued_row);
        mQueuedText = findViewById(R.id.home_queued_text);
        View queuedRemove = findViewById(R.id.home_queued_remove);
        if (queuedRemove != null) {
            queuedRemove.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { discardQueuedMessage(); }
            });
        }
        if (mAttachButton != null) {
            mAttachButton.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    launchAttachPicker();
                }
            });
        }
        mModeChip = findViewById(R.id.home_mode_chip);
        mModelChip = findViewById(R.id.home_model_chip);
        mEffortChip = findViewById(R.id.home_effort_chip);
        mScrollContent = findViewById(R.id.home_scroll_content);
        mSessionHeading = findViewById(R.id.home_session_heading);
        mSessionSub = findViewById(R.id.home_session_sub);
        mFooter = findViewById(R.id.home_footer);
        mToast = findViewById(R.id.home_toast);

        UiIcons.tint(mSessionsButton, mInkColor);
        UiIcons.tint(mSendButton, mBgColor);
        mTitleText.setTypeface(MEDIUM);
        mRingText.setTypeface(MEDIUM);
        mSessionHeading.setTypeface(MEDIUM);
        if (mEmptyState instanceof ViewGroup
                && ((ViewGroup) mEmptyState).getChildCount() > 0) {
            View firstChild = ((ViewGroup) mEmptyState).getChildAt(0);
            if (firstChild instanceof TextView) {
                ((TextView) firstChild).setTypeface(MEDIUM);
            }
        }
        mSessionHeading.setLetterSpacing(-0.01f);
        mSessionHeading.setLineSpacing(0f, 1.3f);
        if (mScrollContent != null) mScrollContent.setClipChildren(false);
        mTimelineContainer.setClipChildren(false);
        // Sticky autoscroll (#25): the touch listener only tracks
        // whether a user drag is in progress (returning false keeps
        // the ScrollView's own touch handling); the scroll-changed
        // listener feeds user-drag positions into BottomStick so a
        // scroll-up unsticks (and dequeues any pending follow-scroll)
        // while programmatic scrolls never do. The jump-to-latest
        // pill reuses the Continue pill styling.
        mScrollView.setOnTouchListener(new View.OnTouchListener() {
            @Override public boolean onTouch(View v, MotionEvent event) {
                switch (event.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                    case MotionEvent.ACTION_MOVE:
                        mUserTouchingScroll = true;
                        break;
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL:
                        mUserTouchingScroll = false;
                        break;
                    default:
                        break;
                }
                return false;
            }
        });
        mScrollView.getViewTreeObserver().addOnScrollChangedListener(
                mScrollChangedListener);
        if (mJumpToLatestPill != null) {
            styleActionPill(mJumpToLatestPill);
            UiIcons.attachLeading(mJumpToLatestPill, R.drawable.ic_arrow_down, mInkColor, 6);
            mJumpToLatestPill.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { onJumpToLatestClicked(); }
            });
        }
        mSessionsButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showSessionsSheet(); }
        });
        findViewById(R.id.home_ring_button).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showContextSheet(); }
        });
        mSendButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { onSendClicked(); }
        });
        if (mStopButton != null) {
            mStopButton.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { requestStop(); }
            });
        }
        // Config chips (#19): mode toggles Build/Plan, model/effort open
        // picker sheets. All three are enabled only with a live session,
        // a captured option for that chip, and no set already in flight
        // (see updateConfigChips); labels change only on the agent's
        // confirmed callback, never optimistically.
        mModelChip.setSingleLine(true);
        mModelChip.setEllipsize(TextUtils.TruncateAt.END);
        mEffortChip.setSingleLine(true);
        mEffortChip.setEllipsize(TextUtils.TruncateAt.END);
        mModeChip.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { onModeChipClicked(); }
        });
        mModelChip.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showConfigPicker(ConfigChips.ID_MODEL); }
        });
        mEffortChip.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showConfigPicker(ConfigChips.ID_EFFORT); }
        });
        updateConfigChips();
        mInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) { }
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) { }
            @Override public void afterTextChanged(Editable s) {
                updateSlashRow();
                // Typing also re-derives composer affordances (#67):
                // the input stays usable while a prompt is in flight,
                // and Send enablement follows having a live session.
                updateComposerState();
            }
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
        mFooter.addView(buildKeysRow());
        ensureServiceBound();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        captureDeepLink(intent);
        if (mService != null) {
            if (mResumed) mService.setAgentUiResumed(true);
            mService.acknowledgeAgentStatus();
        }
        handlePendingDeepLinkIfReady();
    }

    @Override
    public void onResume() {
        super.onResume();
        mResumed = true;
        mMainHandler.removeCallbacks(mAwayRunnable);
        tryRegisterListener();
        pushUiStateToService();
        if (mService != null && !isChangingConfigurations()) {
            mService.acknowledgeAgentStatus();
        }
        updateTickerState();
        updateConfigChips();
    }

    @Override
    public void onPause() {
        super.onPause();
        boolean changing = isChangingConfigurations();
        mResumed = false;
        mMainHandler.removeCallbacks(mElapsedTicker);
        mTickerRunning = false;
        mMainHandler.removeCallbacks(mChipRefreshRunnable);
        mChipRefreshPending = false;
        clearListener();
        mMainHandler.removeCallbacks(mAwayRunnable);
        if (mService != null && !changing) {
            mMainHandler.postDelayed(mAwayRunnable, AWAY_DEBOUNCE_MS);
        }
    }

    @Override
    public void onDestroy() {
        Logger.logDebug(LOG_TAG, "onDestroy");
        mMainHandler.removeCallbacks(mAwayRunnable);
        if (mService != null && !isChangingConfigurations()) {
            mService.setAgentUiResumed(false);
        }
        if (mService != null) {
            mService.getProvisioningState().unsubscribe(mProvisioningListener);
        }
        mMainHandler.removeCallbacks(mChipRefreshRunnable);
        mChipRefreshPending = false;
        mMainHandler.removeCallbacksAndMessages(null);
        if (mScrollView != null) {
            mScrollView.removeCallbacks(mScrollToBottomRunnable);
            mScrollView.getViewTreeObserver().removeOnScrollChangedListener(
                    mScrollChangedListener);
        }
        clearListener();
        if (mServiceBindRequested) {
            try {
                unbindService(this);
            } catch (Exception e) {
                // ignore: never bound or already disconnected.
            }
            mServiceBindRequested = false;
        }
        dismissConfigPicker();
        dismissSessionsSheet();
        mContextDialog = null;
        mContextHeading = null;
        mContextBar = null;
        mContextDetail = null;
        mService = null;
        super.onDestroy();
    }

    @Override
    public void onServiceConnected(ComponentName name, IBinder service) {
        Logger.logDebug(LOG_TAG, "onServiceConnected");
        mService = ((TermuxService.LocalBinder) service).service;
        mChipRefreshAttempts = 0;
        mService.getProvisioningState().subscribe(mProvisioningListener);
        pushUiStateToService();
        if (mResumed && !isChangingConfigurations()) {
            mService.acknowledgeAgentStatus();
        }
        tryRegisterListener();
        updateConfigChips();
        handleSessionOnConnect();
    }

    @Override
    public void onServiceDisconnected(ComponentName name) {
        Logger.logDebug(LOG_TAG, "onServiceDisconnected");
        if (mService != null) {
            mService.getProvisioningState().unsubscribe(mProvisioningListener);
        }
        mService = null;
        mListenerRegistered = false;
        mActiveProjectPath = null;
        mActiveProjectNotice = null;
        updateComposerState();
        updateConfigChips();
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
        refreshActiveProjectFromService();
        // Requests that arrived while paused/backgrounded were dropped
        // for this driver; re-present them from the backend snapshot
        // (deduped by requestId in addPermissionCard).
        presentPendingPermissionSnapshots();
        presentPendingElicitationSnapshots();
    }

    private void refreshActiveProjectFromService() {
        if (mService == null) return;
        mActiveProjectPath = mService.getSamuraActiveProjectPath();
        String notice = mService.takeSamuraProjectNotice();
        if (notice != null) mActiveProjectNotice = notice;
        updateHeaderTitle();
    }

    private void pushUiStateToService() {
        if (mService == null) return;
        if (mResumed) mService.setAgentUiResumed(true);
        mService.setAgentUiSession(mActiveSessionId);
    }

    private void pushAgentUiSession() {
        if (mService != null) mService.setAgentUiSession(mActiveSessionId);
    }

    private void captureDeepLink(Intent intent) {
        if (intent == null) return;
        String sessionId = intent.getStringExtra(AgentNotifier.EXTRA_SESSION_ID);
        // Consume the extras so a configuration-change recreation cannot
        // re-target the session from the original launch intent.
        intent.removeExtra(AgentNotifier.EXTRA_SESSION_ID);
        intent.removeExtra(AgentNotifier.EXTRA_REQUEST_ID);
        if (sessionId == null || sessionId.isEmpty()) return;
        mPendingDeepLinkSessionId = sessionId;
    }

    private void handlePendingDeepLinkIfReady() {
        if (mService == null || mPendingDeepLinkSessionId == null) return;
        ProvisioningState.Snapshot snapshot =
                mService.getProvisioningState().snapshot();
        if (snapshot == null || snapshot.phase != ProvisioningState.Phase.READY) {
            return;
        }
        resolvePendingDeepLink();
    }

    private boolean isKnownSession(String sessionId) {
        if (mService == null || sessionId == null) return false;
        if (sessionId.equals(mService.getActiveSamuraSessionId())) return true;
        List<SessionRegistry.SessionInfo> persisted = mService.getSamuraSessions();
        if (persisted != null) {
            for (SessionRegistry.SessionInfo info : persisted) {
                if (info != null && sessionId.equals(info.sessionId)) return true;
            }
        }
        List<AgentSessionInfo> agent = mService.getSamuraAgentSessions();
        if (agent != null) {
            for (AgentSessionInfo info : agent) {
                if (info != null && sessionId.equals(info.sessionId)) return true;
            }
        }
        return false;
    }

    private void resolvePendingDeepLink() {
        if (mService == null) return;
        String target = mPendingDeepLinkSessionId;
        if (target == null) return;
        mPendingDeepLinkSessionId = null;
        mSessionInitDone = true;
        mMainHandler.removeCallbacks(mPollRunnable);
        mPolling = false;
        mPollSuccessToast = null;
        if (target.equals(mActiveSessionId)) {
            mService.acknowledgeAgentStatus();
            mService.setAgentUiSession(target);
            presentPendingPermissionSnapshots();
            presentPendingElicitationSnapshots();
            return;
        }
        if (!isKnownSession(target)) {
            fallbackFromUnknownDeepLink();
            return;
        }
        switchToSession(target);
    }

    private void fallbackFromUnknownDeepLink() {
        if (mService == null) return;
        String previous = mService.getActiveSamuraSessionId();
        mPendingDeleteSessionId = null;
        mIntentionallyNoSession = false;
        resetTimelineState();
        mActiveSessionId = null;
        pushAgentUiSession();
        updateHeaderTitle();
        updateComposerState();
        updateStatusSubline();
        updateConfigChips();
        mLastStatus = "Session not found";
        showToast("Session not found");
        updateStatusSubline();
        mService.samuraNewSession(mService.getSamuraActiveProjectCwd());
        refreshActiveProjectFromService();
        startPollForNewSession(previous);
    }

    private void clearListener() {
        if (mService != null && mListenerRegistered) {
            mService.setSamuraBackendListener(null);
        }
        mListenerRegistered = false;
    }

    /**
     * Always start a fresh session on connect (design §2.1), including
     * process-death recreation: a recreated activity has an empty
     * reducer, so adopting the previous session would show an empty
     * timeline with no replay. Capture the previous active id first so
     * the poll can tell the new session apart.
     */
    private void handleSessionOnConnect() {
        if (mService == null) return;
        if (mPendingDeepLinkSessionId != null) {
            mSessionInitDone = true;
            handlePendingDeepLinkIfReady();
            updateStatusSubline();
            return;
        }
        if (mSessionInitDone) {
            // Reconnect after a disconnect stopped the poll (the poll
            // runnable clears mPolling when the service vanished) while
            // still no session was adopted: resume discovery against the
            // originally captured previous id instead of staying wedged.
            if (mActiveSessionId == null && !mPolling) {
                startPollForNewSession(mPollPreviousId);
            }
            return;
        }
        mSessionInitDone = true;
        String previous = mService.getActiveSamuraSessionId();
        mService.samuraNewSession(mService.getSamuraActiveProjectCwd());
        refreshActiveProjectFromService();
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

    /**
     * Opens the system file picker for composer attachments (#22).
     * Slice 1 offers text kinds only (the capability stub resolves
     * text-only until the model catalog lands); the staged bytes are
     * classified authoritatively before anything is kept.
     */
    private void launchAttachPicker() {
        // Attach is also offered while a prompt runs (#67): the staged
        // files ride the queued follow-up when the user sends.
        if (mService == null || mActiveSessionId == null) return;
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        // Capability-narrowed picker (#22): text types always, image
        // and PDF types only when the resolved model advertises them.
        List<String> mimeTypes = new ArrayList<>();
        Collections.addAll(mimeTypes, ATTACH_TEXT_MIME_TYPES);
        if (mModelCapabilities != null && mModelCapabilities.image) {
            Collections.addAll(mimeTypes, ATTACH_IMAGE_MIME_TYPES);
        }
        if (mModelCapabilities != null && mModelCapabilities.pdf) {
            mimeTypes.add("application/pdf");
        }
        intent.putExtra(Intent.EXTRA_MIME_TYPES,
                mimeTypes.toArray(new String[0]));
        intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        try {
            startActivityForResult(intent, REQ_ATTACH_FILES);
        } catch (ActivityNotFoundException e) {
            showToast("No file picker available");
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode,
                                    Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_ATTACH_FILES
                || resultCode != RESULT_OK || data == null) {
            return;
        }
        List<Uri> uris = new ArrayList<>();
        ClipData clip = data.getClipData();
        if (clip != null) {
            for (int i = 0; i < clip.getItemCount(); i++) {
                Uri uri = clip.getItemAt(i).getUri();
                if (uri != null) uris.add(uri);
            }
        } else if (data.getData() != null) {
            uris.add(data.getData());
        }
        mStagingQueue.addAll(uris);
        stageNextAttachment();
    }

    /**
     * Stages queued picks one at a time (#22): sequential staging keeps
     * the remaining per-prompt budget exact. A stage that lands after a
     * session transition is discarded rather than leaking into the new
     * session's composer.
     */
    private void stageNextAttachment() {
        if (mStagingInFlight) return;
        final Uri uri = mStagingQueue.isEmpty()
                ? null : mStagingQueue.remove(0);
        if (uri == null || mService == null) {
            updateComposerState();
            return;
        }
        final String sessionId = mActiveSessionId;
        mStagingInFlight = true;
        updateComposerState();
        long remaining = AttachmentStore.MAX_TOTAL_BYTES
                - pendingAttachmentBytes();
        mService.samuraStageAttachment(uri, remaining, mModelCapabilities,
            new java.util.function.Consumer<Attachment>() {
                @Override public void accept(final Attachment staged) {
                    mMainHandler.post(new Runnable() {
                        @Override public void run() {
                            mStagingInFlight = false;
                            if (sessionId != null
                                    && sessionId.equals(mActiveSessionId)
                                    && mService != null) {
                                mPendingAttachments.add(staged);
                            } else if (mService != null) {
                                mService.samuraDiscardAttachment(staged.token);
                            }
                            rebuildAttachTray();
                            updateComposerState();
                            stageNextAttachment();
                        }
                    });
                }
            },
            new java.util.function.Consumer<String>() {
                @Override public void accept(final String error) {
                    mMainHandler.post(new Runnable() {
                        @Override public void run() {
                            mStagingInFlight = false;
                            showToast(error);
                            updateComposerState();
                            stageNextAttachment();
                        }
                    });
                }
            });
    }

    private long pendingAttachmentBytes() {
        long total = 0;
        for (Attachment attachment : mPendingAttachments) {
            total += attachment.sizeBytes;
        }
        return total;
    }

    /**
     * Clears pending attachments and their staged copies (#22): session
     * transitions funnel through here via {@link #resetTimelineState},
     * so a switch/new/delete never inherits the old composer's files.
     * Sent attachments are not pending anymore and are untouched.
     */
    private void clearPendingAttachments() {
        mStagingQueue.clear();
        if (!mPendingAttachments.isEmpty() && mService != null) {
            for (Attachment attachment : mPendingAttachments) {
                mService.samuraDiscardAttachment(attachment.token);
            }
        }
        mPendingAttachments.clear();
        rebuildAttachTray();
    }

    /** Rebuilds the pending-chip tray (#22) from the staged set. */
    private void rebuildAttachTray() {
        if (mAttachRow == null || mAttachTray == null) return;
        mAttachRow.removeAllViews();
        if (mPendingAttachments.isEmpty()) {
            mAttachTray.setVisibility(View.GONE);
            return;
        }
        mAttachTray.setVisibility(View.VISIBLE);
        for (final Attachment attachment : mPendingAttachments) {
            LinearLayout chip = new LinearLayout(this);
            chip.setOrientation(LinearLayout.HORIZONTAL);
            chip.setGravity(Gravity.CENTER_VERTICAL);
            chip.setMinimumHeight(dp(44));
            LinearLayout.LayoutParams chipParams =
                new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            chipParams.setMarginEnd(dp(14));
            chip.setLayoutParams(chipParams);
            // Image chips carry a downsampled thumbnail beside the
            // name (#22); replay copies have no local path and stay
            // text-only.
            if (attachment.kind == AttachmentKind.IMAGE) {
                ImageView thumbnail = makeAttachmentThumbnail(attachment, dp(120));
                if (thumbnail != null) {
                    LinearLayout.LayoutParams thumbParams =
                        new LinearLayout.LayoutParams(dp(36), dp(36));
                    thumbParams.setMarginEnd(dp(8));
                    thumbnail.setLayoutParams(thumbParams);
                    chip.addView(thumbnail);
                }
            }
            TextView label = makeText(attachment.displayName + " \u00b7 "
                    + formatAttachmentSize(attachment.sizeBytes),
                    12.5f, mInkColor);
            label.setMaxLines(1);
            label.setEllipsize(TextUtils.TruncateAt.END);
            label.setMaxWidth(dp(200));
            chip.addView(label);
            TextView remove = makeText("Remove", 12.5f, mBadColor);
            remove.setTypeface(MEDIUM);
            remove.setGravity(Gravity.CENTER);
            remove.setMinimumWidth(dp(44));
            remove.setMinimumHeight(dp(44));
            remove.setPadding(dp(8), dp(10), dp(4), dp(10));
            remove.setClickable(true);
            remove.setFocusable(true);
            remove.setContentDescription("Remove " + attachment.displayName);
            LinearLayout.LayoutParams removeParams =
                new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            removeParams.setMarginStart(dp(4));
            remove.setLayoutParams(removeParams);
            remove.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    mPendingAttachments.remove(attachment);
                    if (mService != null) {
                        mService.samuraDiscardAttachment(attachment.token);
                    }
                    rebuildAttachTray();
                    updateComposerState();
                }
            });
            chip.addView(remove);
            mAttachRow.addView(chip);
        }
    }

    /**
     * Downsampled thumbnail of a staged image (#22), or null when the
     * file is missing/undecodable (callers fall back to a text chip).
     * Bounds-first sampled decode keeps the bitmap near the requested
     * pixel bound without an image library.
     */
    private static Bitmap decodeThumbnail(String path, int maxPx) {
        if (path == null || path.isEmpty() || maxPx <= 0) return null;
        try {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(path, bounds);
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null;
            int sample = 1;
            int longest = Math.max(bounds.outWidth, bounds.outHeight);
            while (longest / (sample * 2) >= maxPx) {
                sample *= 2;
            }
            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inSampleSize = sample;
            return BitmapFactory.decodeFile(path, options);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** Thumbnail view for a staged image attachment (#22), or null when
     *  no decodable local copy exists. Caller sets layout params (and
     *  scale type when the default center-crop does not fit). */
    private ImageView makeAttachmentThumbnail(Attachment attachment, int maxPx) {
        Bitmap bitmap = decodeThumbnail(attachment.path, maxPx);
        if (bitmap == null) return null;
        ImageView view = new ImageView(this);
        view.setImageBitmap(bitmap);
        view.setScaleType(ImageView.ScaleType.CENTER_CROP);
        view.setContentDescription(attachment.displayName);
        return view;
    }

    /** Short human size for attachment chips ("42 B", "1.5 KB", "3.0 MB"). */
    private static String formatAttachmentSize(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) {
            return String.format(java.util.Locale.US, "%.1f KB",
                    bytes / 1024.0);
        }
        return String.format(java.util.Locale.US, "%.1f MB",
                bytes / (1024.0 * 1024.0));
    }

    private void onSendClicked() {
        if (mService == null) return;
        if (mInFlight) {
            // #67: the composer stays usable while a prompt runs.
            // Send queues the follow-up behind the running turn (the
            // queued chip shows it; Stop — its own button — discards
            // it). An empty composer queues nothing.
            queueSendPromptText();
            return;
        }
        if (mActiveSessionId == null) return;
        // Send-time capability gate (#22): non-text pending files must
        // fit the resolved model before anything leaves the composer.
        if (!gatePendingAttachments()) return;
        String text = mInput.getText().toString().trim();
        // Attachment-only sends are allowed (#22): text may be empty
        // when staged files are pending. Neither is never sent.
        if (text.isEmpty() && mPendingAttachments.isEmpty()) return;
        List<Attachment> attachments = new ArrayList<>(mPendingAttachments);
        mPendingAttachments.clear();
        rebuildAttachTray();
        sendPromptText(text, attachments, true);
    }

    /** Stop parity (#21, mockup {@code li.now.stopped}): cancel the
     *  in-flight prompt and flip dot/title/status to the stopped state
     *  immediately. {@code onPromptFinished} later clears the in-flight
     *  state (and confirms the stopped latch in the reducer). */
    private void requestStop() {
        if (mService != null && mActiveSessionId != null) {
            mService.samuraCancelPrompt(mActiveSessionId);
        }
        // Stop discards the queued follow-up (#67): hide the chip now;
        // the backend's discard notice confirms it asynchronously.
        mQueuedMessagePresent = false;
        mQueuedMessageText = null;
        mQueuedMessageAttachments.clear();
        refreshQueuedChip();
        mStopped = true;
        mSessionStatus = "";
        mReducer.markCancelled();
        updateStatusSubline();
        renderTimeline();
    }

    /** Continue after stop (#21): resumes generation in the same
     *  session with context intact, as an ordinary "Continue" prompt
     *  through the shared send path (local echo + in-flight lifecycle).
     *  The draft in the composer is left untouched. */
    private void onContinueClicked() {
        if (mService == null || mActiveSessionId == null || mInFlight) return;
        if (!mReducer.canContinue()) return;
        sendPromptText("Continue", false);
    }

    private void sendPromptText(String text, boolean clearInput) {
        sendPromptText(text, Collections.<Attachment>emptyList(), clearInput);
    }

    /**
     * Shared send path (#22): the local echo carries the staged
     * attachments for display, and the service sends text (when
     * non-empty) plus one {@code resource_link} per file. Staged copies
     * persist after send until the backend-start/session-delete sweep.
     */
    private void sendPromptText(String text, List<Attachment> attachments,
                                boolean clearInput) {
        final String sessionId = mActiveSessionId;
        beginLocalPrompt(text, attachments);
        if (clearInput) mInput.setText("");
        // Steering-aware send (#67): from idle this is an ordinary
        // prompt; if the backend still has a turn running (driver
        // state lagged a finish), the message steers or queues there
        // instead of erroring, and the delivery echo adopts the local
        // one below. FAILED only means no backend: roll the in-flight
        // flag back so the user can retry (the echo stays as the
        // record of the attempt).
        mService.samuraSendPromptOrSteer(sessionId, text, attachments,
                new Consumer<SamuraBackend.PromptDispatch>() {
                    @Override public void accept(SamuraBackend.PromptDispatch dispatch) {
                        if (dispatch != SamuraBackend.PromptDispatch.FAILED) return;
                        mMainHandler.post(new Runnable() {
                            @Override public void run() {
                                if (sessionId == null
                                        || !sessionId.equals(mActiveSessionId)) return;
                                mInFlight = false;
                                updateComposerState();
                                showToast("Couldn't send — agent not running");
                            }
                        });
                    }
                });
    }

    /** Local echo + in-flight lifecycle for a prompt going out as the
     *  session's running turn (ordinary send, and the queue-race
     *  adoption below, share it). */
    private void beginLocalPrompt(String text, List<Attachment> attachments) {
        mLastSentText = text;
        mMainHandler.removeCallbacks(mEndLoadRunnable);
        if (mReducer.isLoadMode()) mReducer.setLoadMode(false);
        mStopped = false;
        // A send (including Continue) starts stuck (#25): the local
        // echo and the streamed reply follow to the bottom.
        mBottomStick.resetToStuck();
        mReducer.onPromptStarted();
        mReducer.appendLocalUser(text, attachments);
        mInFlight = true;
        renderTimeline();
        updateComposerState();
        updateStatusSubline();
    }

    /** Queue a follow-up behind the in-flight prompt (#67): the
     *  composer clears immediately and the backend steers or queues
     *  depth-1. No local echo yet — when the backend delivers the
     *  message as the next prompt, the agent's own user chunk renders
     *  the bubble like any remote echo. The chip names the waiting
     *  message until delivery, discard, or a session change. */
    private void queueSendPromptText() {
        if (mStopped) {
            showToast("Prompt is stopping");
            return;
        }
        if (mQueueSendPending) return;
        if (mQueuedMessagePresent) {
            showToast("A message is already queued — remove it to queue another");
            return;
        }
        // Send-time capability gate (#22), same as the idle send.
        if (!gatePendingAttachments()) return;
        String text = mInput.getText().toString().trim();
        if (text.isEmpty() && mPendingAttachments.isEmpty()) return;
        final List<Attachment> attachments = new ArrayList<>(mPendingAttachments);
        mPendingAttachments.clear();
        rebuildAttachTray();
        mInput.setText("");
        final String sessionId = mActiveSessionId;
        mQueueSendPending = true;
        mService.samuraSendPromptOrSteer(sessionId, text, attachments,
                new Consumer<SamuraBackend.PromptDispatch>() {
                    @Override public void accept(final SamuraBackend.PromptDispatch dispatch) {
                        mMainHandler.post(new Runnable() {
                            @Override public void run() {
                                mQueueSendPending = false;
                                // Switched away meanwhile: the backend
                                // queue is session-scoped and the chip
                                // re-seeds on return; never restore the
                                // old session's draft into this one.
                                if (sessionId == null
                                        || !sessionId.equals(mActiveSessionId)) return;
                                switch (dispatch) {
                                    case QUEUED:
                                        mQueuedMessagePresent = true;
                                        mQueuedMessageText = text;
                                        mQueuedMessageAttachments.clear();
                                        mQueuedMessageAttachments.addAll(attachments);
                                        refreshQueuedChip();
                                        break;
                                    case STEERED:
                                        showToast("Message sent");
                                        break;
                                    case SENT:
                                        adoptSentFollowUp(text, attachments);
                                        break;
                                    case FAILED:
                                        mInput.setText(text);
                                        if (!attachments.isEmpty()) {
                                            mPendingAttachments.addAll(attachments);
                                            rebuildAttachTray();
                                        }
                                        showToast("Couldn't queue message");
                                        break;
                                }
                            }
                        });
                    }
                });
    }

    /** A follow-up queued while the driver believed a prompt was in
     *  flight dispatched as an ordinary prompt instead (the turn had
     *  already finished backend-side): adopt it as a normal send so
     *  its echo and lifecycle land exactly once. The backend already
     *  sent it — nothing is re-sent here. */
    private void adoptSentFollowUp(String text, List<Attachment> attachments) {
        mQueuedMessagePresent = false;
        mQueuedMessageText = null;
        mQueuedMessageAttachments.clear();
        refreshQueuedChip();
        beginLocalPrompt(text, attachments);
    }

    /** Chip Remove (#67): discard the queued follow-up without
     *  stopping the running turn. */
    private void discardQueuedMessage() {
        if (mService == null || mActiveSessionId == null) return;
        boolean removed = mService.samuraDiscardQueuedPrompt(mActiveSessionId);
        mQueuedMessagePresent = false;
        mQueuedMessageText = null;
        mQueuedMessageAttachments.clear();
        refreshQueuedChip();
        if (removed) showToast("Queued message discarded");
    }

    /** Queued chip (#67) visibility/label for the active session. The
     *  text is known only once the dispatch outcome names the message
     *  queued; before that (the backend transition raced ahead, or
     *  the chip re-seeded on switch-back) the label stays certain but
     *  generic. */
    private void refreshQueuedChip() {
        if (mQueuedRow == null || mQueuedText == null) return;
        boolean show = mQueuedMessagePresent && mActiveSessionId != null;
        mQueuedRow.setVisibility(show ? View.VISIBLE : View.GONE);
        if (!show) return;
        String label;
        if (mQueuedMessageText != null && !mQueuedMessageText.isEmpty()) {
            label = "Queued: " + mQueuedMessageText;
        } else if (!mQueuedMessageAttachments.isEmpty()) {
            int n = mQueuedMessageAttachments.size();
            label = "Queued: " + n + (n == 1 ? " attachment" : " attachments");
        } else {
            label = "Queued";
        }
        mQueuedText.setText(label);
    }

    private void updateComposerState() {
        boolean hasSession = mActiveSessionId != null && mService != null;
        // The input stays usable while a prompt is in flight (#67):
        // typing and sending then queue a follow-up behind the
        // running turn instead of locking the composer. Send keeps
        // its send icon; Stop is its own button, visible only while
        // in flight (one tap, discards any queued follow-up).
        mInput.setEnabled(hasSession);
        mSendButton.setEnabled(hasSession);
        mSendButton.setAlpha(hasSession ? 1f : 0.4f);
        mSendButton.setImageResource(R.drawable.ic_send);
        mSendButton.setContentDescription("Send");
        if (mStopButton != null) {
            mStopButton.setVisibility(mInFlight ? View.VISIBLE : View.GONE);
        }
        // Attach (#22) is offered with a live session, no staging in
        // flight, and the current model's capabilities resolved
        // (disabled rather than guessing until the lookup lands);
        // staged files ride the queued follow-up while a prompt
        // runs (#67).
        if (mAttachButton != null) {
            boolean canAttach = hasSession && !mStagingInFlight
                    && mModelCapabilities != null;
            mAttachButton.setEnabled(canAttach);
            mAttachButton.setAlpha(canAttach ? 1f : 0.4f);
        }
        updateContinueRowState();
        updateConfigChips();
    }

    /** Refreshes the cached options for the active session from backend
     *  state (populated from session/new, session/load, and confirmed sets),
     *  so a session switch renders that session's own values immediately;
     *  the load/set response then re-renders via onConfigChanged. */
    private void refreshConfigOptionsFromService() {
        if (mService == null || mActiveSessionId == null) return;
        List<ConfigOptionInfo> stored = mService.getSamuraConfigOptions(mActiveSessionId);
        if (stored != null) mActiveConfigOptions = stored;
    }

    /** Renders mode/model/effort chips from the active session's confirmed
     *  options and enables them only while a switch is possible. */
    private void updateConfigChips() {
        if (mModeChip == null || mModelChip == null || mEffortChip == null) return;
        refreshConfigOptionsFromService();
        List<ConfigOptionInfo> options = mActiveConfigOptions;
        String modeText = ConfigChips.modeLabel(options);
        String modelText = ConfigChips.modelLabel(options);
        String effortText = ConfigChips.effortLabel(options);
        setTextIfChanged(mModeChip, modeText);
        setTextIfChanged(mModelChip, modelText);
        setTextIfChanged(mEffortChip, effortText);

        boolean hasSession = mActiveSessionId != null && mService != null;
        boolean idle = hasSession && mPendingConfig == null && !mInFlight;
        ConfigOptionInfo mode = ConfigChips.findById(options, ConfigChips.ID_MODE);
        ConfigOptionInfo model = ConfigChips.findById(options, ConfigChips.ID_MODEL);
        ConfigOptionInfo effort = ConfigChips.findById(options, ConfigChips.ID_EFFORT);
        applyChipState(mModeChip, idle && ConfigChips.nextModeValue(mode) != null,
                ConfigChips.UNKNOWN.equals(modeText), "Mode: " + modeText);
        applyChipState(mModelChip, idle && model != null && !model.options.isEmpty(),
                ConfigChips.UNKNOWN.equals(modelText), "Model: " + modelText);
        applyChipState(mEffortChip, idle && effort != null && !effort.options.isEmpty(),
                ConfigChips.UNKNOWN.equals(effortText), "Effort: " + effortText);
        if (ConfigChips.hasUnknownChip(options)) {
            armChipRetry();
        } else {
            mMainHandler.removeCallbacks(mChipRefreshRunnable);
            mChipRefreshPending = false;
        }
        // Capability resolution follows the confirmed model value
        // (#22): fired from here so every confirmed change (session
        // switch, model switch, external config update) re-resolves;
        // the equality guards make per-keystroke calls no-ops.
        resolveModelCapabilitiesIfNeeded();
    }

    /** Confirmed model value for the active session, or null while the
     *  options have not landed yet. */
    private String currentModelValue() {
        ConfigOptionInfo model = ConfigChips.findById(mActiveConfigOptions,
                ConfigChips.ID_MODEL);
        if (model == null || model.currentValue == null
                || model.currentValue.isEmpty()) {
            return null;
        }
        return model.currentValue;
    }

    /**
     * Resolves input capabilities for the confirmed model value (#22)
     * off the main thread via the service. Attach stays disabled
     * until the lookup lands; a superseded lookup (model moved on or
     * the session changed under it) applies nothing. On resolve,
     * pending attachments the new model cannot read are dropped with
     * a toast naming them; text chips survive.
     */
    private void resolveModelCapabilitiesIfNeeded() {
        String modelValue = currentModelValue();
        if (modelValue == null || mService == null) return;
        if (modelValue.equals(mCapabilitiesModelValue)
                && mModelCapabilities != null) return;
        if (modelValue.equals(mCapabilitiesPendingModelValue)) return;
        mCapabilitiesPendingModelValue = modelValue;
        mModelCapabilities = null;
        updateComposerState();
        final String requested = modelValue;
        mService.samuraLookupModelCapabilities(requested,
                new Consumer<ModelCatalog.Capabilities>() {
                    @Override public void accept(
                            final ModelCatalog.Capabilities capabilities) {
                        mMainHandler.post(new Runnable() {
                            @Override public void run() {
                                if (!requested.equals(
                                        mCapabilitiesPendingModelValue)) {
                                    return; // superseded or reset
                                }
                                mCapabilitiesPendingModelValue = null;
                                if (!requested.equals(currentModelValue())) {
                                    // The confirmed model moved on while
                                    // resolving: re-resolve for it.
                                    resolveModelCapabilitiesIfNeeded();
                                    return;
                                }
                                mCapabilitiesModelValue = requested;
                                mModelCapabilities = capabilities == null
                                        ? ModelCatalog.Capabilities.TEXT_ONLY
                                        : capabilities;
                                pruneAttachmentsUnsupportedByCaps();
                                updateComposerState();
                            }
                        });
                    }
                });
    }

    /** Drops pending attachments the resolved model cannot read
     *  (#22), discarding their staged copies and naming them in a
     *  toast. No-op until capabilities resolve. */
    private void pruneAttachmentsUnsupportedByCaps() {
        if (mModelCapabilities == null || mPendingAttachments.isEmpty()) return;
        List<Attachment> dropped = new ArrayList<>();
        Iterator<Attachment> it = mPendingAttachments.iterator();
        while (it.hasNext()) {
            Attachment attachment = it.next();
            if (!mModelCapabilities.supports(attachment.kind)) {
                it.remove();
                dropped.add(attachment);
                if (mService != null) {
                    mService.samuraDiscardAttachment(attachment.token);
                }
            }
        }
        if (dropped.isEmpty()) return;
        StringBuilder names = new StringBuilder();
        for (Attachment attachment : dropped) {
            if (names.length() > 0) names.append(", ");
            names.append(attachment.displayName);
        }
        showToast("Removed " + names
                + " — this model can't read them");
        rebuildAttachTray();
    }

    /**
     * Send-time capability gate (#22): a send carrying non-text files
     * proceeds only once the model's capabilities have resolved and
     * every pending file fits them. Unresolved lookups and pruned
     * files block this attempt with a readable toast (the composer
     * state is untouched, so the user can retry); text-only sends
     * never wait on the catalog.
     */
    private boolean gatePendingAttachments() {
        boolean hasNonText = false;
        for (Attachment attachment : mPendingAttachments) {
            if (attachment.kind != AttachmentKind.TEXT) {
                hasNonText = true;
                break;
            }
        }
        if (!hasNonText) return true;
        if (mModelCapabilities == null) {
            showToast("Checking what this model can read…");
            return false;
        }
        int before = mPendingAttachments.size();
        pruneAttachmentsUnsupportedByCaps();
        if (mPendingAttachments.size() != before) return false;
        return true;
    }

    /** Posts the next bounded chip-refresh run if not already pending
     *  and the attempt bound has not been exhausted. Never resets the
     *  attempt counter (session transitions do that), so re-arming from
     *  updateConfigChips cannot defeat the bound. */
    private void armChipRetry() {
        if (mChipRefreshPending || !mResumed || isFinishing() || isDestroyed()) return;
        if (mChipRefreshAttempts >= CHIP_REFRESH_MAX_ATTEMPTS) return;
        mMainHandler.removeCallbacks(mChipRefreshRunnable);
        mChipRefreshPending = true;
        mMainHandler.postDelayed(mChipRefreshRunnable, POLL_INTERVAL_MS);
    }

    private static void applyChipState(TextView chip, boolean enabled, boolean unknown,
                                       String contentDescription) {
        chip.setEnabled(enabled);
        chip.setClickable(enabled);
        chip.setFocusable(enabled);
        chip.setAlpha(ConfigChips.chipAlpha(enabled, unknown));
        chip.setContentDescription(contentDescription);
    }

    /** Mode chip: toggle Build/Plan. The label is deliberately not flipped
     *  here; it changes only when the agent confirms (onConfigChanged),
     *  and stays on the old value while the request is in flight. */
    private void onModeChipClicked() {
        if (mService == null || mActiveSessionId == null || mPendingConfig != null || mInFlight) return;
        refreshConfigOptionsFromService();
        String target = ConfigChips.nextModeValue(
                ConfigChips.findById(mActiveConfigOptions, ConfigChips.ID_MODE));
        if (target == null) return;
        requestConfigChange(ConfigChips.ID_MODE, target);
    }

    /** Sends one confirmed-only switch for the active session; disables
     *  the chips until its correlated confirmation (value now current) or
     *  its correlated failure callback. */
    private void requestConfigChange(String configId, String value) {
        if (mService == null || mActiveSessionId == null || mPendingConfig != null || mInFlight) return;
        if (value == null || value.isEmpty()) return;
        String sessionId = mActiveSessionId;
        mPendingConfig = new ConfigChips.PendingSwitch(sessionId, configId, value);
        updateConfigChips();
        mService.samuraSetConfigOption(sessionId, configId, value);
    }

    private void dismissConfigPicker() {
        BottomSheetDialog dialog = mConfigPickerDialog;
        mConfigPickerDialog = null;
        if (dialog != null) {
            try {
                dialog.dismiss();
            } catch (Exception ignored) {
            }
        }
    }

    /** Bottom-sheet picker for model/effort, reusing the sessions-sheet
     *  styling (sheet background, heading, 58dp rows with a status dot,
     *  raised background + leaf dot for the current value). Rows are
     *  lazy-bound through a RecyclerView (material transitively provides
     *  it; no new dependency), so ~387 models inflate only visible rows.
     *  The session is captured at show time and re-checked on click: a
     *  stale picker can never switch the now-active session. Selecting
     *  the current value just dismisses. */
    /** Transparent sheet window plus the samura_bg rounded container,
     *  so the material default (white) window/container corners never
     *  show. Content roots must stay transparent — only the container
     *  drawable paints. Call after setContentView, before show. */
    private void styleSheet(final BottomSheetDialog dialog) {
        applySheetStyle(dialog);
        // Pre-show, design_bottom_sheet may not exist yet (the
        // delegate container is created on show), so the immediate
        // attempt above can silently miss; re-apply on show, with a
        // decor-post retry if it is still missing then. No call site
        // registers its own OnShowListener (verified), so this
        // overwrites nothing.
        dialog.setOnShowListener(new DialogInterface.OnShowListener() {
            @Override public void onShow(DialogInterface d) {
                if (!applySheetStyle(dialog) && dialog.getWindow() != null) {
                    dialog.getWindow().getDecorView().post(new Runnable() {
                        @Override public void run() {
                            applySheetStyle(dialog);
                        }
                    });
                }
            }
        });
    }

    /** Applies transparent window + rounded samura_bg container;
     *  returns false when the container view does not exist yet. */
    private boolean applySheetStyle(BottomSheetDialog dialog) {
        if (dialog.getWindow() != null) {
            dialog.getWindow().setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        }
        View sheet = dialog.findViewById(com.google.android.material.R.id.design_bottom_sheet);
        if (sheet == null) return false;
        sheet.setBackgroundResource(R.drawable.sheet_background);
        return true;
    }

    private void showConfigPicker(final String configId) {
        if (mService == null || mActiveSessionId == null || mPendingConfig != null || mInFlight) return;
        final String pickerSessionId = mActiveSessionId;
        refreshConfigOptionsFromService();
        final ConfigOptionInfo option = ConfigChips.findById(
                mActiveConfigOptions, configId);
        if (option == null || option.options.isEmpty()) return;

        final BottomSheetDialog dialog = new BottomSheetDialog(this);
        mConfigPickerDialog = dialog;
        dialog.setOnDismissListener(new DialogInterface.OnDismissListener() {
            @Override public void onDismiss(DialogInterface dismissed) {
                if (mConfigPickerDialog == dialog) mConfigPickerDialog = null;
            }
        });
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);

        content.setPadding(dp(18), dp(22), dp(18), dp(18));

        String headingText = option.name != null && !option.name.isEmpty()
                ? option.name
                : (ConfigChips.ID_MODEL.equals(configId) ? "Model" : "Effort");
        TextView heading = makeText(headingText, 17f, mInkColor);
        heading.setTypeface(Typeface.DEFAULT_BOLD);
        LinearLayout.LayoutParams headingParams = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        headingParams.setMargins(0, 0, 0, dp(10));
        heading.setLayoutParams(headingParams);
        content.addView(heading);

        RecyclerView list = new RecyclerView(this);
        LinearLayoutManager layoutManager = new LinearLayoutManager(this);
        list.setLayoutManager(layoutManager);
        list.setHasFixedSize(true);
        list.setLayoutParams(new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(420)));
        final boolean modelPicker = ConfigChips.ID_MODEL.equals(configId);
        if (modelPicker) {
            // #45: search field above a Recent + provider-groups list.
            // Autofocused with the keyboard up; the IME action only
            // hides the keyboard (the sheet stays).
            EditText search = new EditText(this);
            search.setSingleLine();
            search.setHint("Search models");
            search.setTextColor(mInkColor);
            search.setHintTextColor(mMuteColor);
            search.setBackground(ContextCompat.getDrawable(this,
                R.drawable.home_composer_background));
            search.setPadding(dp(12), dp(10), dp(12), dp(10));
            LinearLayout.LayoutParams searchParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            searchParams.setMargins(0, 0, 0, dp(10));
            search.setLayoutParams(searchParams);
            search.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
            search.setInputType(EditorInfo.TYPE_CLASS_TEXT);
            search.setOnEditorActionListener(new TextView.OnEditorActionListener() {
                @Override public boolean onEditorAction(TextView v, int actionId,
                        android.view.KeyEvent event) {
                    InputMethodManager imm = (InputMethodManager)
                            getSystemService(
                                android.content.Context.INPUT_METHOD_SERVICE);
                    if (imm != null && v.getWindowToken() != null) {
                        imm.hideSoftInputFromWindow(v.getWindowToken(), 0);
                    }
                    return true;
                }
            });
            content.addView(search);
            final ModelPickerAdapter adapter = new ModelPickerAdapter(
                    dialog, pickerSessionId, option);
            list.setAdapter(adapter);
            search.addTextChangedListener(new TextWatcher() {
                @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) { }
                @Override public void onTextChanged(CharSequence s, int a, int b, int c) {
                    adapter.setQuery(s == null ? "" : s.toString());
                }
                @Override public void afterTextChanged(android.text.Editable s) { }
            });
            search.requestFocus();
        } else {
            list.setAdapter(new ConfigPickerAdapter(
                    dialog, pickerSessionId, configId, option));
            int currentIndex = ConfigChips.indexOfCurrent(option);
            if (currentIndex >= 0) layoutManager.scrollToPosition(currentIndex);
        }
        content.addView(list);
        if (modelPicker) {
            // In-app provider connect entry, pinned under the model
            // list: opens the provider search sheet instead of
            // switching a model.
            TextView addProvider = makeText("Add provider", 14f, mMuteColor);
            UiIcons.attachLeading(addProvider, R.drawable.ic_plus, mMuteColor, 10);
            addProvider.setGravity(Gravity.CENTER_VERTICAL);
            addProvider.setMinimumHeight(dp(44));
            addProvider.setPadding(dp(12), dp(8), dp(12), dp(8));
            addProvider.setClickable(true);
            addProvider.setFocusable(true);
            addProvider.setContentDescription("Add provider");
            LinearLayout.LayoutParams addParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
            addParams.setMargins(0, dp(6), 0, 0);
            addProvider.setLayoutParams(addParams);
            addProvider.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    dialog.dismiss();
                    showProviderPickerSheet();
                }
            });
            content.addView(addProvider);
        }

        dialog.setContentView(content);
        if (modelPicker && dialog.getWindow() != null) {
            dialog.getWindow().setSoftInputMode(
                WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE);
        }
        styleSheet(dialog);
        dialog.show();
    }

    /** Provider search sheet: every curated integration filtered by
     *  name/id; selecting one opens the API-key sheet. */
    private void showProviderPickerSheet() {
        final BottomSheetDialog dialog = new BottomSheetDialog(this);
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(18), dp(22), dp(18), dp(18));

        TextView heading = makeText("Add provider", 17f, mInkColor);
        heading.setTypeface(Typeface.DEFAULT_BOLD);
        LinearLayout.LayoutParams headingParams = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        headingParams.setMargins(0, 0, 0, dp(10));
        heading.setLayoutParams(headingParams);
        content.addView(heading);

        EditText search = new EditText(this);
        search.setSingleLine();
        search.setHint("Search providers");
        search.setTextColor(mInkColor);
        search.setHintTextColor(mMuteColor);
        search.setBackground(ContextCompat.getDrawable(this,
            R.drawable.home_composer_background));
        search.setPadding(dp(12), dp(10), dp(12), dp(10));
        LinearLayout.LayoutParams searchParams = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        searchParams.setMargins(0, 0, 0, dp(10));
        search.setLayoutParams(searchParams);
        search.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        search.setInputType(EditorInfo.TYPE_CLASS_TEXT);
        content.addView(search);

        final ScrollView scroll = new ScrollView(this);
        scroll.setLayoutParams(new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(360)));
        final LinearLayout rows = new LinearLayout(this);
        rows.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(rows);
        content.addView(scroll);

        final Runnable fill = new Runnable() {
            @Override public void run() {
                rows.removeAllViews();
                for (ProviderCatalog.Entry entry : ProviderCatalog.search(
                        search.getText() == null ? "" : search.getText().toString())) {
                    rows.addView(makeProviderRow(entry, dialog));
                }
            }
        };
        fill.run();
        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {
                fill.run();
            }
            @Override public void afterTextChanged(Editable s) { }
        });
        search.setOnEditorActionListener(new TextView.OnEditorActionListener() {
            @Override public boolean onEditorAction(TextView v, int actionId,
                    android.view.KeyEvent event) {
                InputMethodManager imm = (InputMethodManager)
                        getSystemService(android.content.Context.INPUT_METHOD_SERVICE);
                if (imm != null && v.getWindowToken() != null) {
                    imm.hideSoftInputFromWindow(v.getWindowToken(), 0);
                }
                return true;
            }
        });

        dialog.setContentView(content);
        styleSheet(dialog);
        if (dialog.getWindow() != null) {
            dialog.getWindow().setSoftInputMode(
                WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE);
        }
        dialog.show();
        search.requestFocus();
    }

    private View makeProviderRow(final ProviderCatalog.Entry entry,
                                 final BottomSheetDialog dialog) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(dp(58));
        row.setPadding(dp(12), dp(8), dp(12), dp(8));
        row.setClickable(true);
        row.setFocusable(true);
        row.setContentDescription("Connect " + entry.name);
        LinearLayout.LayoutParams rowParams = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rowParams.bottomMargin = dp(4);
        row.setLayoutParams(rowParams);

        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        texts.setLayoutParams(new LinearLayout.LayoutParams(0,
            ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView label = makeText(entry.name, 15f, mInkColor);
        texts.addView(label);
        TextView valueView = makeText(entry.id, 12f, mMuteColor);
        texts.addView(valueView);
        row.addView(texts);

        row.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                dialog.dismiss();
                showProviderKeySheet(entry);
            }
        });
        return row;
    }

    /** API-key sheet for one provider: password-style single-line
     *  field plus Connect; blank keys are rejected locally, otherwise
     *  the service writes the credential and restarts the backend. */
    private void showProviderKeySheet(final ProviderCatalog.Entry provider) {
        if (mService == null) {
            showToast("Backend unavailable");
            return;
        }
        final BottomSheetDialog dialog = new BottomSheetDialog(this);
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(18), dp(22), dp(18), dp(18));

        TextView heading = makeText(provider.name, 17f, mInkColor);
        heading.setTypeface(Typeface.DEFAULT_BOLD);
        LinearLayout.LayoutParams headingParams = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        headingParams.setMargins(0, 0, 0, dp(10));
        heading.setLayoutParams(headingParams);
        content.addView(heading);

        final EditText keyInput = new EditText(this);
        keyInput.setSingleLine();
        keyInput.setHint("API key");
        keyInput.setTextColor(mInkColor);
        keyInput.setHintTextColor(mMuteColor);
        keyInput.setBackground(ContextCompat.getDrawable(this,
            R.drawable.home_composer_background));
        keyInput.setPadding(dp(12), dp(10), dp(12), dp(10));
        keyInput.setInputType(EditorInfo.TYPE_CLASS_TEXT
            | EditorInfo.TYPE_TEXT_VARIATION_PASSWORD);
        keyInput.setContentDescription(provider.name + " API key");
        content.addView(keyInput);

        TextView connectButton = makeText("Connect", 15f, mBgColor);
        connectButton.setTypeface(MEDIUM);
        connectButton.setGravity(Gravity.CENTER);
        connectButton.setMinimumHeight(dp(44));
        connectButton.setPadding(dp(16), dp(10), dp(16), dp(10));
        connectButton.setBackground(ContextCompat.getDrawable(this,
            R.drawable.home_send_background));
        connectButton.setClickable(true);
        connectButton.setFocusable(true);
        connectButton.setContentDescription("Connect " + provider.name);
        LinearLayout.LayoutParams buttonParams = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        buttonParams.setMargins(0, dp(14), 0, 0);
        connectButton.setLayoutParams(buttonParams);
        connectButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (mService == null) {
                    showToast("Backend unavailable");
                    return;
                }
                String key = keyInput.getText() == null
                    ? "" : keyInput.getText().toString().trim();
                if (key.isEmpty()) {
                    showToast("Enter an API key");
                    return;
                }
                mService.samuraConnectProvider(provider.id, provider.name, key);
                dialog.dismiss();
                showToast("Provider connected: " + provider.name);
            }
        });
        content.addView(connectButton);

        dialog.setContentView(content);
        styleSheet(dialog);
        if (dialog.getWindow() != null) {
            dialog.getWindow().setSoftInputMode(
                WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE);
        }
        dialog.show();
        keyInput.requestFocus();
    }

    /** Section-aware picker for the model option (#45): a search query
     *  switches between Recent + provider groups and flat results, with
     *  an honest no-match row. Row visuals and the confirmed-only switch
     *  path are identical to {@link ConfigPickerAdapter}. #44 adds a
     *  trailing pin affordance per row plus a Pinned section above
     *  Recent (pinning never selects a model). */
    private final class ModelPickerAdapter
            extends RecyclerView.Adapter<RecyclerView.ViewHolder> {

        private static final int VIEW_HEADER = 0;
        private static final int VIEW_ROW = 1;

        private final BottomSheetDialog dialog;
        private final String sessionId;
        private final List<ConfigOptionInfo.ConfigOptionValue> values;
        private final String currentValue;
        private final List<ModelPicker.Row> rows =
                new ArrayList<ModelPicker.Row>();
        private final List<String> pinnedIds = new ArrayList<>();
        private String query = "";

        ModelPickerAdapter(BottomSheetDialog dialog, String sessionId,
                           ConfigOptionInfo option) {
            this.dialog = dialog;
            this.sessionId = sessionId == null ? "" : sessionId;
            this.values = new ArrayList<>(option.options);
            this.currentValue = option.currentValue == null ? "" : option.currentValue;
            pinnedIds.addAll(currentPinnedIds());
            rebuild();
        }

        private List<String> currentPinnedIds() {
            return mService == null
                    ? Collections.<String>emptyList()
                    : mService.getSamuraPinnedModelIds();
        }

        /** Rebuilds the flat rows for a new query (main thread; the list
         *  source is a few hundred values at most). */
        void setQuery(String query) {
            this.query = query == null ? "" : query;
            rebuild();
            notifyDataSetChanged();
        }

        private void rebuild() {
            rows.clear();
            if (query.trim().isEmpty()) {
                List<String> recent = mService == null
                        ? Collections.<String>emptyList()
                        : mService.getSamuraRecentModelIds();
                rows.addAll(ModelPicker.sections(values, recent, pinnedIds));
                return;
            }
            List<ConfigOptionInfo.ConfigOptionValue> hits =
                    ModelPicker.searchResults(values, query);
            if (hits.isEmpty()) {
                ModelPicker.Row none = ModelPicker.noResultsRow(query);
                if (none != null) rows.add(none);
                return;
            }
            for (ConfigOptionInfo.ConfigOptionValue hit : hits) {
                rows.add(ModelPicker.Row.value(hit));
            }
        }

        @Override public int getItemViewType(int position) {
            ModelPicker.Row row = rows.get(position);
            return row != null && row.isHeader() ? VIEW_HEADER : VIEW_ROW;
        }

        @Override public RecyclerView.ViewHolder onCreateViewHolder(ViewGroup parent,
                int viewType) {
            if (viewType == VIEW_HEADER) {
                TextView header = makeText("", 12f, mMuteColor);
                header.setAllCaps(true);
                header.setMinimumHeight(dp(44));
                header.setGravity(Gravity.CENTER_VERTICAL);
                header.setPadding(dp(12), dp(8), dp(12), dp(4));
                return new HeaderHolder(header);
            }
            LinearLayout row = new LinearLayout(HomeActivity.this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setMinimumHeight(dp(58));
            row.setPadding(dp(12), dp(8), dp(12), dp(8));
            row.setClickable(true);
            row.setFocusable(true);
            RecyclerView.LayoutParams rowParams = new RecyclerView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
            rowParams.bottomMargin = dp(4);
            row.setLayoutParams(rowParams);

            View dot = new View(HomeActivity.this);
            LinearLayout.LayoutParams dotParams =
                new LinearLayout.LayoutParams(dp(8), dp(8));
            dotParams.setMargins(0, 0, dp(12), 0);
            dot.setLayoutParams(dotParams);
            row.addView(dot);

            LinearLayout texts = new LinearLayout(HomeActivity.this);
            texts.setOrientation(LinearLayout.VERTICAL);
            texts.setLayoutParams(new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            TextView label = makeText("", 15f, mInkColor);
            texts.addView(label);
            TextView valueView = makeText("", 12f, mMuteColor);
            valueView.setVisibility(View.GONE);
            texts.addView(valueView);
            row.addView(texts);

            // #44 pin affordance: trailing >=44dp toggle. A clickable
            // child consumes its own taps, so the row's switch listener
            // never fires from a pin toggle.
            ImageView pinButton = UiIcons.make(HomeActivity.this, R.drawable.ic_pin, mMuteColor);
            pinButton.setClickable(true);
            pinButton.setFocusable(true);
            LinearLayout.LayoutParams pinParams = new LinearLayout.LayoutParams(
                dp(44), dp(44));
            pinParams.setMargins(dp(8), 0, 0, 0);
            pinButton.setLayoutParams(pinParams);
            row.addView(pinButton);
            return new ModelRowHolder(row, dot, label, valueView, pinButton);
        }

        @Override public void onBindViewHolder(RecyclerView.ViewHolder holder,
                final int position) {
            final ModelPicker.Row row = rows.get(position);
            if (holder instanceof HeaderHolder) {
                TextView header = (TextView) holder.itemView;
                header.setText(row.header);
                return;
            }
            ModelRowHolder rowHolder = (ModelRowHolder) holder;
            final ConfigOptionInfo.ConfigOptionValue valueOption = row.value;
            final boolean selectable = !valueOption.value.isEmpty();
            final boolean current = selectable && valueOption.value.equals(currentValue);
            rowHolder.label.setText(valueOption.label);
            rowHolder.label.setTypeface(current ? MEDIUM : Typeface.DEFAULT);
            if (selectable && !valueOption.label.equals(valueOption.value)) {
                rowHolder.valueView.setText(valueOption.value);
                rowHolder.valueView.setVisibility(View.VISIBLE);
            } else {
                rowHolder.valueView.setVisibility(View.GONE);
            }
            rowHolder.dot.setBackground(circleDrawable(
                    current ? mLeafColor : mLineColor));
            rowHolder.row.setBackground(current
                    ? ContextCompat.getDrawable(
                            HomeActivity.this, R.drawable.home_raised_radius16)
                    : null);
            rowHolder.row.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    if (!selectable) return; // no-match marker row
                    dialog.dismiss();
                    if (mInFlight) return;
                    if (!sessionId.equals(mActiveSessionId)) return;
                    if (!current) requestConfigChange(
                            ConfigChips.ID_MODEL, valueOption.value);
                }
            });
            if (selectable) {
                final boolean pinned = pinnedIds.contains(valueOption.value);
                rowHolder.pinButton.setImageResource(pinned
                    ? R.drawable.ic_pin_filled : R.drawable.ic_pin);
                UiIcons.tint(rowHolder.pinButton, pinned ? mLeafColor : mMuteColor);
                rowHolder.pinButton.setContentDescription(
                        (pinned ? "Unpin " : "Pin ") + valueOption.label);
                rowHolder.pinButton.setVisibility(View.VISIBLE);
                rowHolder.pinButton.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        if (mService == null) return;
                        boolean nowPinned = !pinnedIds.contains(valueOption.value);
                        mService.samuraSetModelPinned(valueOption.value, nowPinned);
                        pinnedIds.clear();
                        pinnedIds.addAll(currentPinnedIds());
                        rebuild();
                        notifyDataSetChanged();
                    }
                });
            } else {
                // The no-match marker row carries no model to pin.
                rowHolder.pinButton.setVisibility(View.GONE);
                rowHolder.pinButton.setOnClickListener(null);
            }
        }

        @Override public int getItemCount() {
            return rows.size();
        }

        final class ModelRowHolder extends RecyclerView.ViewHolder {
            final LinearLayout row;
            final View dot;
            final TextView label;
            final TextView valueView;
            final ImageView pinButton;

            ModelRowHolder(LinearLayout row, View dot, TextView label,
                           TextView valueView, ImageView pinButton) {
                super(row);
                this.row = row;
                this.dot = dot;
                this.label = label;
                this.valueView = valueView;
                this.pinButton = pinButton;
            }
        }

        final class HeaderHolder extends RecyclerView.ViewHolder {
            HeaderHolder(TextView header) {
                super(header);
            }
        }
    }

    /** Lazy row binding for the config picker: identical row visuals and
     *  click behavior to the former eager inflation, one recycled holder
     *  per visible position. */
    private final class ConfigPickerAdapter
            extends RecyclerView.Adapter<ConfigPickerAdapter.Holder> {

        private final BottomSheetDialog dialog;
        private final String sessionId;
        private final String configId;
        private final List<ConfigOptionInfo.ConfigOptionValue> values;
        private final String currentValue;

        ConfigPickerAdapter(BottomSheetDialog dialog, String sessionId, String configId,
                            ConfigOptionInfo option) {
            this.dialog = dialog;
            this.sessionId = sessionId == null ? "" : sessionId;
            this.configId = configId == null ? "" : configId;
            this.values = new ArrayList<>(option.options);
            this.currentValue = option.currentValue == null ? "" : option.currentValue;
        }

        @Override public Holder onCreateViewHolder(ViewGroup parent, int viewType) {
            LinearLayout row = new LinearLayout(HomeActivity.this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setMinimumHeight(dp(58));
            row.setPadding(dp(12), dp(8), dp(12), dp(8));
            row.setClickable(true);
            row.setFocusable(true);
            RecyclerView.LayoutParams rowParams = new RecyclerView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
            rowParams.bottomMargin = dp(4);
            row.setLayoutParams(rowParams);

            View dot = new View(HomeActivity.this);
            LinearLayout.LayoutParams dotParams =
                new LinearLayout.LayoutParams(dp(8), dp(8));
            dotParams.setMargins(0, 0, dp(12), 0);
            dot.setLayoutParams(dotParams);
            row.addView(dot);

            LinearLayout texts = new LinearLayout(HomeActivity.this);
            texts.setOrientation(LinearLayout.VERTICAL);
            texts.setLayoutParams(new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            TextView label = makeText("", 15f, mInkColor);
            texts.addView(label);
            TextView valueView = makeText("", 12f, mMuteColor);
            valueView.setVisibility(View.GONE);
            texts.addView(valueView);
            row.addView(texts);
            return new Holder(row, dot, label, valueView);
        }

        @Override public void onBindViewHolder(Holder holder, int position) {
            final ConfigOptionInfo.ConfigOptionValue valueOption = values.get(position);
            final boolean current = valueOption.value.equals(currentValue);
            holder.label.setText(valueOption.label);
            holder.label.setTypeface(current ? MEDIUM : Typeface.DEFAULT);
            if (!valueOption.label.equals(valueOption.value)) {
                holder.valueView.setText(valueOption.value);
                holder.valueView.setVisibility(View.VISIBLE);
            } else {
                holder.valueView.setVisibility(View.GONE);
            }
            holder.dot.setBackground(circleDrawable(current ? mLeafColor : mLineColor));
            holder.row.setBackground(current
                    ? ContextCompat.getDrawable(
                            HomeActivity.this, R.drawable.home_raised_radius16)
                    : null);
            holder.row.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    dialog.dismiss();
                    // #42: a mid-prompt tap just closes the sheet (selection ignored, no switch).
                    if (mInFlight) return;
                    // Stale-picker guard: never switch a different session
                    // than the one this picker was shown for.
                    if (!sessionId.equals(mActiveSessionId)) return;
                    if (!current) requestConfigChange(configId, valueOption.value);
                }
            });
        }

        @Override public int getItemCount() {
            return values.size();
        }

        final class Holder extends RecyclerView.ViewHolder {
            final LinearLayout row;
            final View dot;
            final TextView label;
            final TextView valueView;

            Holder(LinearLayout row, View dot, TextView label, TextView valueView) {
                super(row);
                this.row = row;
                this.dot = dot;
                this.label = label;
                this.valueView = valueView;
            }
        }
    }

    private String currentStatusText() {
        // Precedence lives in ActiveSessionGuard.statusText (#26) so the
        // transition-clearing behavior is unit-testable without a view.
        return ActiveSessionGuard.statusText(mStopped, mInFlight,
                mIntentionallyNoSession, mLastStatus, mSessionStatus, mPolling,
                mActiveSessionId != null);
    }

    private void updateStatusSubline() {
        mStatusText.setText(currentStatusText());
        updateHeadingBlock();
    }

    /** Mockup h2 block: shown only when the registry knows a real
     *  session title and the timeline has content. Heading is the
     *  session title; sub is the last backend status when present. */
    private void updateHeadingBlock() {
        String title = registryTitle(mActiveSessionId);
        int total = mReducer.getItems().size() + mReducer.getEarlierItems().size();
        boolean show = title != null && total > 0;
        mSessionHeading.setVisibility(show ? View.VISIBLE : View.GONE);
        // Placeholder titles ("New session - <ISO>") show as the short
        // "New session" label here (#24) so the heading never wraps the
        // timestamp across two lines; semantic titles render verbatim.
        if (show) mSessionHeading.setText(SessionTitle.displayTitle(title));
        // Heading sub mirrors the header status line (#20): transient
        // retry/compaction status outranks the last backend status.
        String sub = mStopped ? "Stopped"
                : (!mSessionStatus.isEmpty() ? mSessionStatus : mLastStatus);
        boolean showSub = show && !sub.isEmpty();
        mSessionSub.setVisibility(showSub ? View.VISIBLE : View.GONE);
        if (showSub) mSessionSub.setText(sub);
    }

    private String registryTitle(String sessionId) {
        if (mService == null || sessionId == null) return null;
        List<SessionRegistry.SessionInfo> sessions = mService.getSamuraSessions();
        if (sessions == null) return null;
        for (SessionRegistry.SessionInfo info : sessions) {
            if (sessionId.equals(info.sessionId)
                    && info.title != null && !info.title.isEmpty()) {
                return info.title;
            }
        }
        return null;
    }

    private String nameForSession(String sessionId) {
        String title = registryTitle(sessionId);
        // Placeholder -> short "New session" for the header (#24);
        // semantic titles verbatim; no title keeps the short-id fallback.
        if (title != null) return SessionTitle.displayTitle(title);
        return sessionId == null ? "Session" : shortSessionId(sessionId);
    }

    private void updateHeaderTitle() {
        String display = nameForSession(mActiveSessionId);
        if (mActiveProjectPath != null && !mActiveProjectPath.isEmpty()) {
            String project = Projects.shortName(mActiveProjectPath,
                    TermuxConstants.TERMUX_HOME_DIR_PATH);
            if (!"Home".equals(project)) display = display + " · " + project;
        }
        mTitleText.setText(display);
        updateHeadingBlock();
    }

    private static String shortSessionId(String sessionId) {
        return sessionId.length() > 14 ? sessionId.substring(0, 14) : sessionId;
    }

    private void updateRing() {
        long used = mReducer.getUsageUsed();
        long size = mReducer.getUsageSize();
        mRing.setUsage(used, size);
        int percent = RingView.percentFor(used, size);
        // Unknown (-1: no size reported for this session yet) renders
        // the honest track-only ring with an em-dash center, never an
        // invented percentage (#22).
        mRingText.setText(percent >= 0 ? percent + "%" : "\u2014");
        updateContextSheet();
    }

    private void updateSlashRow() {
        String text = mInput.getText() == null ? "" : mInput.getText().toString();
        // Filtering lives in SlashCommands (#29): descriptions ride
        // along, typing after the slash narrows the row, and a
        // space-terminated token (complete command + arguments) hides
        // it so the line sends normally.
        List<TimelineReducer.CommandInfo> suggestions = SlashCommands.filter(
                mReducer.getAvailableCommandInfos(), text);
        mSlashRow.removeAllViews();
        if (suggestions.isEmpty()) {
            mSlashScroll.setVisibility(View.GONE);
            return;
        }
        for (TimelineReducer.CommandInfo command : suggestions) {
            mSlashRow.addView(makeSlashButton(command));
        }
        mSlashScroll.setVisibility(View.VISIBLE);
    }

    private TextView makeSlashButton(final TimelineReducer.CommandInfo command) {
        final String name = command.name;
        // "/name" in ink, then the agent description (and input hint
        // when sent) muted: built-in commands, user commands, and
        // skills read distinguishably by their descriptions (#29).
        SpannableStringBuilder label = new SpannableStringBuilder("/" + name);
        String detail = command.description;
        if (command.inputHint != null && !command.inputHint.isEmpty()) {
            detail = detail.isEmpty() ? command.inputHint
                    : detail + " " + command.inputHint;
        }
        if (detail != null && !detail.isEmpty()) {
            int start = label.length();
            label.append(" \u2014 ").append(detail);
            label.setSpan(new ForegroundColorSpan(mMuteColor), start,
                    label.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        TextView button = makeText("", 12f, mInkColor);
        button.setText(label);
        button.setTypeface(Typeface.MONOSPACE);
        button.setBackground(ContextCompat.getDrawable(this, R.drawable.home_detail_background));
        button.setPadding(dp(12), dp(8), dp(12), dp(8));
        button.setMinimumHeight(dp(44));
        button.setGravity(Gravity.CENTER_VERTICAL);
        button.setMaxLines(1);
        button.setEllipsize(TextUtils.TruncateAt.END);
        button.setMaxWidth(dp(300));
        button.setClickable(true);
        button.setFocusable(true);
        button.setContentDescription(label.toString());
        LinearLayout.LayoutParams params =
            new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        params.setMargins(0, 0, dp(6), 0);
        button.setLayoutParams(params);
        button.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                // Insert at the cursor, preserving text around the
                // token (#29) instead of replacing the whole input.
                String current = mInput.getText() == null ? ""
                        : mInput.getText().toString();
                int cursor = mInput.getSelectionStart();
                if (cursor < 0) cursor = current.length();
                SlashCommands.InsertResult result =
                        SlashCommands.insertAtCursor(current, cursor, name);
                mInput.setText(result.text);
                mInput.setSelection(result.cursor);
            }
        });
        return button;
    }

    /**
     * Incremental timeline render (#21): slots are reconciled against
     * the recycled holders — new slots create views, changed slots
     * rebind in place (same StepDotView, so its halo never restarts per
     * token), vanished slots are removed. While stuck (#25) the
     * render requests the single coalesced follow-scroll; stickiness
     * is explicit BottomStick state, never sampled geometry (a chunk
     * landing before a queued scroll runs used to flip the sample
     * and lose the follow mid-stream).
     */
    private void renderTimeline() {
        List<TimelineReducer.Item> items = mReducer.getItems();
        List<TimelineReducer.Item> earlier = mReducer.getEarlierItems();
        boolean empty = items.isEmpty() && earlier.isEmpty();
        mTimelineEmpty = empty;
        mEmptyState.setVisibility(empty ? View.VISIBLE : View.GONE);
        mTimelineContainer.setVisibility(empty ? View.GONE : View.VISIBLE);

        // The Continue row is pinned after the last slot; detach it
        // while slot indices are reconciled, re-attach at the end.
        if (mContinueRow == null) mContinueRow = buildContinueRow();
        if (mContinueRow.getParent() == mTimelineContainer) {
            mTimelineContainer.removeView(mContinueRow);
        }

        int offset = 0;
        if (!earlier.isEmpty()) {
            bindEarlierFold(earlier, !items.isEmpty());
            offset = 1;
        } else if (mEarlierFold != null) {
            detachView(mEarlierFold.root);
            mEarlierFold = null;
            mEarlierViews.clear();
        }
        reconcileSlots(mTimelineContainer, buildSlots(items), mItemViews, offset, true);
        if (mContinueRow != null) {
            mTimelineContainer.addView(mContinueRow);
        }
        updateContinueRowState();
        updateHeadingBlock();
        updateTickerState();
        if (mBottomStick.onContentChanged(empty)) {
            mScrollView.post(mScrollToBottomRunnable);
        }
        updateJumpToLatestPill();
    }

    /** Jump-to-latest pill visibility (#25): shown only while
     *  unstuck with unseen newer content below. Refreshed from each
     *  render and from the scroll-changed listener (user drags and
     *  programmatic settles alike). */
    private void updateJumpToLatestPill() {
        if (mJumpToLatestPill == null || mScrollView == null) return;
        boolean atBottom = !mScrollView.canScrollVertically(1);
        boolean show = mBottomStick.shouldShowJumpPill(mTimelineEmpty, atBottom);
        mJumpToLatestPill.setVisibility(show ? View.VISIBLE : View.GONE);
    }

    /** Jump-to-latest tap (#25): re-stick, dequeue any pending
     *  follow-scroll, hide the pill, and scroll straight down. */
    private void onJumpToLatestClicked() {
        if (mScrollView == null) return;
        if (mBottomStick.onJumpToLatest()) {
            mScrollView.removeCallbacks(mScrollToBottomRunnable);
        }
        updateJumpToLatestPill();
        mScrollView.fullScroll(View.FOCUS_DOWN);
    }

    /** Folded replay history (mockup details/summary): a mute 44dp
     *  summary row that expands to reveal the load-replay items. The
     *  fold (and its child rows) are recycled like the live timeline. */
    private void bindEarlierFold(List<TimelineReducer.Item> earlier, boolean hasLive) {
        if (mEarlierFold == null) {
            mEarlierFold = createEarlierFold();
        }
        EarlierFoldHolder fold = mEarlierFold;
        setTextIfChanged(fold.labelView, "Earlier: " + earlier.size() + " updates");
        fold.expandedView.setVisibility(mEarlierExpanded ? View.VISIBLE : View.GONE);
        UiIcons.setExpanded(fold.chevronView, mEarlierExpanded);
        reconcileSlots(fold.expandedView, buildSlots(earlier), mEarlierViews, 0, !hasLive);
        // Move only when misplaced: detach/attach would restart dots.
        if (fold.root.getParent() != mTimelineContainer
                || mTimelineContainer.indexOfChild(fold.root) != 0) {
            detachView(fold.root);
            mTimelineContainer.addView(fold.root, 0);
        }
    }

    private EarlierFoldHolder createEarlierFold() {
        final EarlierFoldHolder fold = new EarlierFoldHolder();
        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        column.setClipChildren(false);
        column.setLayoutParams(new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        fold.root = column;

        LinearLayout summary = new LinearLayout(this);
        summary.setOrientation(LinearLayout.HORIZONTAL);
        summary.setGravity(Gravity.CENTER_VERTICAL);
        summary.setMinimumHeight(dp(44));
        summary.setClickable(true);
        summary.setFocusable(true);
        summary.setLayoutParams(new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        fold.labelView = makeText("", 14f, mMuteColor);
        fold.labelView.setLayoutParams(new LinearLayout.LayoutParams(0,
            ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        summary.addView(fold.labelView);

        fold.chevronView = UiIcons.make(this, R.drawable.ic_chevron, mMuteColor);
        fold.chevronView.setMinimumWidth(dp(44));
        fold.chevronView.setMinimumHeight(dp(44));
        summary.addView(fold.chevronView);
        column.addView(summary);

        fold.expandedView = new LinearLayout(this);
        fold.expandedView.setOrientation(LinearLayout.VERTICAL);
        fold.expandedView.setClipChildren(false);
        fold.expandedView.setLayoutParams(new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        fold.expandedView.setVisibility(mEarlierExpanded ? View.VISIBLE : View.GONE);
        column.addView(fold.expandedView);

        summary.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                mEarlierExpanded = !mEarlierExpanded;
                fold.expandedView.setVisibility(
                    mEarlierExpanded ? View.VISIBLE : View.GONE);
                UiIcons.setExpanded(fold.chevronView, mEarlierExpanded);
            }
        });
        return fold;
    }

    private static void detachView(View view) {
        if (view == null) return;
        ViewGroup parent = (ViewGroup) view.getParent();
        if (parent != null) parent.removeView(view);
    }

    private static void setTextIfChanged(TextView view, String text) {
        if (view == null) return;
        String next = text == null ? "" : text;
        CharSequence current = view.getText();
        if (current == null || !next.contentEquals(current)) view.setText(next);
    }

    /** Groups items into render slots, collapsing consecutive
     *  execute-kind tool items into one "Shell activity" fold
     *  (mockup.html:127). */
    private List<Slot> buildSlots(List<TimelineReducer.Item> items) {
        List<Slot> slots = new ArrayList<>();
        int i = 0;
        while (i < items.size()) {
            TimelineReducer.Item item = items.get(i);
            if (isShellItem(item)) {
                List<TimelineReducer.Item> run = new ArrayList<>();
                while (i < items.size() && isShellItem(items.get(i))) {
                    run.add(items.get(i));
                    i++;
                }
                slots.add(new Slot("SHELL:" + itemKey(run.get(0)), run, true));
            } else {
                List<TimelineReducer.Item> single = new ArrayList<>();
                single.add(item);
                slots.add(new Slot(itemKey(item), single, false));
                i++;
            }
        }
        return slots;
    }

    private String itemKey(TimelineReducer.Item item) {
        if (item.id != null && !item.id.isEmpty()) return item.kind.name() + ":" + item.id;
        return item.kind.name() + "-" + System.identityHashCode(item);
    }

    /**
     * Reconciles {@code slots} into {@code parent} against the recycled
     * holders in {@code cache}: stale holders are pruned first, then
     * each slot is bound in place and moved only if its position
     * actually changed (so unchanged rows, and their dot halos, are
     * never detached/reattached). {@code offset} reserves leading
     * non-slot children (the Earlier fold in the live container).
     * {@code lastIsFinal} marks the last slot item as the overall last
     * timeline row (its rail line is hidden).
     */
    private void reconcileSlots(LinearLayout parent, List<Slot> slots,
                                Map<String, ItemViewHolder> cache,
                                int offset, boolean lastIsFinal) {
        Set<String> desired = new HashSet<>();
        for (Slot slot : slots) desired.add(slot.key);
        Iterator<Map.Entry<String, ItemViewHolder>> it = cache.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, ItemViewHolder> entry = it.next();
            if (!desired.contains(entry.getKey())) {
                detachView(entry.getValue().root);
                it.remove();
            }
        }
        for (int i = 0; i < slots.size(); i++) {
            Slot slot = slots.get(i);
            ItemViewHolder holder = cache.get(slot.key);
            if (holder == null) {
                holder = createHolder(slot);
                cache.put(slot.key, holder);
            }
            boolean isLast = lastIsFinal && i == slots.size() - 1;
            bindHolder(holder, slot, isLast);
            int target = offset + i;
            int childCount = parent.getChildCount();
            if (holder.root.getParent() != parent) {
                detachView(holder.root);
                parent.addView(holder.root, Math.min(target, childCount));
            } else if (parent.indexOfChild(holder.root) != target) {
                parent.removeView(holder.root);
                parent.addView(holder.root, Math.min(target, parent.getChildCount()));
            }
        }
    }

    private boolean isShellItem(TimelineReducer.Item item) {
        // Task cards (#35) never fold into the shell-activity run:
        // concurrent tasks render as independent cards.
        return item.kind == TimelineReducer.Kind.TOOL && !item.task
            && ("execute".equals(item.toolKind) || "shell".equals(item.toolName));
    }

    private String shellKey(TimelineReducer.Item item) {
        if (item.id != null && !item.id.isEmpty()) return item.id;
        return "shell-" + System.identityHashCode(item);
    }

    /** Shell-activity fold: mute summary row expanding to mono
     *  command/output lines on the raised block. */
    private ItemViewHolder createShellHolder(final Slot slot) {
        final ItemViewHolder holder = new ItemViewHolder();
        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        column.setClipChildren(false);
        column.setLayoutParams(new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        holder.root = column;

        LinearLayout summary = new LinearLayout(this);
        summary.setOrientation(LinearLayout.HORIZONTAL);
        summary.setGravity(Gravity.CENTER_VERTICAL);
        summary.setMinimumHeight(dp(44));
        summary.setClickable(true);
        summary.setFocusable(true);
        summary.setLayoutParams(new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        holder.labelView = makeText("Shell activity", 14f, mMuteColor);
        holder.labelView.setLayoutParams(new LinearLayout.LayoutParams(0,
            ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        summary.addView(holder.labelView);

        final String key = shellKey(slot.items.get(0));
        holder.chevronView = UiIcons.make(this, R.drawable.ic_chevron, mMuteColor);
        holder.chevronView.setMinimumWidth(dp(44));
        holder.chevronView.setMinimumHeight(dp(44));
        summary.addView(holder.chevronView);
        column.addView(summary);

        holder.bodyView = makeText("", 12f, mInkColor);
        holder.bodyView.setTypeface(Typeface.MONOSPACE);
        holder.bodyView.setBackground(
            ContextCompat.getDrawable(this, R.drawable.home_detail_background));
        holder.bodyView.setPadding(dp(12), dp(12), dp(12), dp(12));
        LinearLayout.LayoutParams bodyParams = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        bodyParams.setMargins(0, 0, 0, dp(8));
        holder.bodyView.setLayoutParams(bodyParams);
        column.addView(holder.bodyView);

        summary.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                boolean nowExpanded = !mExpandedShells.contains(key);
                if (nowExpanded) {
                    mExpandedShells.add(key);
                } else {
                    mExpandedShells.remove(key);
                }
                holder.bodyView.setVisibility(nowExpanded ? View.VISIBLE : View.GONE);
                UiIcons.setExpanded(holder.chevronView, nowExpanded);
            }
        });
        return holder;
    }

    private void bindShellHolder(ItemViewHolder holder, Slot slot) {
        holder.item = slot.items.get(0);
        StringBuilder lines = new StringBuilder();
        for (TimelineReducer.Item item : slot.items) {
            String title = !nullToEmpty(item.title).isEmpty() ? item.title
                : (!nullToEmpty(item.toolName).isEmpty() ? item.toolName : "shell");
            if (lines.length() > 0) lines.append('\n');
            lines.append("$ ").append(title);
            String output = nullToEmpty(item.body).trim();
            if (!output.isEmpty()) lines.append('\n').append(output);
        }
        setTextIfChanged(holder.bodyView, lines.toString());
        boolean expanded = mExpandedShells.contains(shellKey(slot.items.get(0)));
        holder.bodyView.setVisibility(expanded ? View.VISIBLE : View.GONE);
        UiIcons.setExpanded(holder.chevronView, expanded);
    }

    private ItemViewHolder createHolder(Slot slot) {
        if (slot.shell) return createShellHolder(slot);
        TimelineReducer.Item item = slot.items.get(0);
        switch (item.kind) {
            case USER:
                return createUserHolder();
            case AGENT:
                return createAgentHolder();
            case THOUGHT:
                return createThoughtHolder(item);
            case ERROR:
                return createErrorHolder();
            case TOOL:
            default:
                return createToolHolder();
        }
    }

    private void bindHolder(ItemViewHolder holder, Slot slot, boolean isLast) {
        if (slot.shell) {
            bindShellHolder(holder, slot);
            return;
        }
        TimelineReducer.Item item = slot.items.get(0);
        switch (item.kind) {
            case USER:
                holder.item = item;
                bindUserAttachments(holder, item);
                setTextIfChanged(holder.textView, nullToEmpty(item.body));
                // Attachment-only prompts have no text to show (#22).
                holder.textView.setVisibility(
                        nullToEmpty(item.body).isEmpty()
                                ? View.GONE : View.VISIBLE);
                break;
            case AGENT:
                bindAgentHolder(holder, item);
                break;
            case THOUGHT:
                bindThoughtHolder(holder, item);
                break;
            case ERROR:
                bindErrorHolder(holder, item);
                break;
            case TOOL:
            default:
                bindToolHolder(holder, item, isLast);
                break;
        }
    }

    private ItemViewHolder createUserHolder() {
        ItemViewHolder holder = new ItemViewHolder();
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.END);
        row.setLayoutParams(new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        row.setPadding(0, dp(8), 0, dp(8));
        holder.root = row;

        // Sent bubble (#22): a vertical column inside the existing
        // sent background — attachment chips on top (when the prompt
        // carried files), prompt text below.
        LinearLayout bubble = new LinearLayout(this);
        bubble.setOrientation(LinearLayout.VERTICAL);
        bubble.setBackground(
            ContextCompat.getDrawable(this, R.drawable.home_sent_background));
        bubble.setPadding(dp(14), dp(10), dp(14), dp(10));
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.gravity = Gravity.END;
        params.setMargins(dp(40), 0, 0, 0);
        bubble.setLayoutParams(params);

        holder.userAttachmentsView = new LinearLayout(this);
        holder.userAttachmentsView.setOrientation(LinearLayout.VERTICAL);
        holder.userAttachmentsView.setVisibility(View.GONE);
        bubble.addView(holder.userAttachmentsView);

        holder.textView = makeText("", 14f, mInkColor);
        bubble.addView(holder.textView);
        row.addView(bubble);
        return holder;
    }

    /**
     * Sent-bubble attachment chips (#22): one muted label row per file
     * (name + size), display-only. Rebuilt only when the bound item or
     * its attachment count changed, so ordinary rebinds (streaming
     * replies below) skip the work.
     */
    private void bindUserAttachments(ItemViewHolder holder,
                                     TimelineReducer.Item item) {
        if (holder.userAttachmentsView == null) return;
        List<Attachment> attachments = item.attachments == null
                ? Collections.<Attachment>emptyList() : item.attachments;
        if (holder.userAttachmentsItem == item
                && holder.userAttachmentsCount == attachments.size()) {
            return;
        }
        holder.userAttachmentsItem = item;
        holder.userAttachmentsCount = attachments.size();
        holder.userAttachmentsView.removeAllViews();
        if (attachments.isEmpty()) {
            holder.userAttachmentsView.setVisibility(View.GONE);
            return;
        }
        holder.userAttachmentsView.setVisibility(View.VISIBLE);
        for (Attachment attachment : attachments) {
            // Staged images render as thumbnails above the text (#22);
            // documents and path-less replay chips stay text chips.
            if (attachment.kind == AttachmentKind.IMAGE) {
                ImageView thumbnail = makeAttachmentThumbnail(attachment, dp(400));
                if (thumbnail != null) {
                    thumbnail.setScaleType(ImageView.ScaleType.FIT_CENTER);
                    thumbnail.setAdjustViewBounds(true);
                    thumbnail.setMaxWidth(dp(200));
                    thumbnail.setMaxHeight(dp(200));
                    LinearLayout.LayoutParams thumbParams =
                        new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT);
                    thumbParams.setMargins(0, 0, 0, dp(4));
                    thumbnail.setLayoutParams(thumbParams);
                    holder.userAttachmentsView.addView(thumbnail);
                    continue;
                }
            }
            TextView chip = makeText(attachment.displayName + " \u00b7 "
                    + formatAttachmentSize(attachment.sizeBytes),
                    12.5f, mInkColor);
            chip.setTypeface(MEDIUM);
            chip.setMaxLines(1);
            chip.setEllipsize(TextUtils.TruncateAt.END);
            chip.setMaxWidth(dp(260));
            LinearLayout.LayoutParams chipParams =
                new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            chipParams.setMargins(0, 0, 0, dp(4));
            chip.setLayoutParams(chipParams);
            holder.userAttachmentsView.addView(chip);
        }
    }

    private ItemViewHolder createAgentHolder() {
        // Agent rows (#28) are a vertical column of pooled markdown
        // segment children (prose TextViews interleaved with code /
        // table scroll blocks, rule views and quote rows). The
        // column carries the old single-TextView padding (2dp top,
        // 14dp bottom) so mixed messages keep the same outer rhythm.
        ItemViewHolder holder = new ItemViewHolder();
        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        column.setLayoutParams(new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        column.setPadding(0, dp(2), 0, dp(14));
        holder.root = column;
        holder.markdownView = column;
        return holder;
    }

    /**
     * Binds one agent message through {@link MarkdownParser} (#28).
     * Unchanged source text (the common case for every other row on
     * a per-chunk render) returns without touching any child view.
     * A different item landing in this holder resets all rich
     * content first, so no stale segment view/span/link can survive.
     */
    private void bindAgentHolder(ItemViewHolder holder, TimelineReducer.Item item) {
        String text = mReducer.displayBody(item);
        if (holder.item != item) {
            holder.item = item;
            if (holder.markdownView != null) {
                holder.markdownView.removeAllViews();
            }
            holder.markdownChildren.clear();
            holder.markdownSegments = null;
            holder.markdownText = null;
        }
        if (holder.markdownText != null
                && (text == holder.markdownText
                        || text.contentEquals(holder.markdownText))) {
            return;
        }
        List<MarkdownParser.Segment> segments = MarkdownParser.parse(text);
        // Agent rows are static (#28): no body-tap toggle (#30).
        renderMarkdownSegments(holder, segments, false);
        holder.markdownText = text;
        holder.markdownSegments = segments;
    }

    /**
     * Reconciles parsed segments into the agent column: the child
     * at each index is reused when its type still matches, replaced
     * (removed and re-inserted at the same index) when it does not,
     * trimmed when the message shrank, and only re-bound when its
     * segment value actually changed — during streaming appends the
     * settled prefix segments keep their existing views/spans.
     */
    private void renderMarkdownSegments(ItemViewHolder holder,
                                        List<MarkdownParser.Segment> segments,
                                        boolean bodyTap) {
        LinearLayout container = holder.markdownView;
        List<MarkdownParser.Segment> previous = holder.markdownSegments;
        while (holder.markdownChildren.size() > segments.size()) {
            MarkdownChild extra = holder.markdownChildren.remove(
                    holder.markdownChildren.size() - 1);
            detachView(extra.root);
        }
        for (int idx = 0; idx < segments.size(); idx++) {
            MarkdownParser.Segment segment = segments.get(idx);
            int type = markdownChildType(segment);
            MarkdownChild child;
            if (idx < holder.markdownChildren.size()
                    && holder.markdownChildren.get(idx).type == type) {
                child = holder.markdownChildren.get(idx);
            } else {
                child = createMarkdownChild(type, holder, bodyTap);
                if (idx < holder.markdownChildren.size()) {
                    MarkdownChild stale = holder.markdownChildren.set(idx, child);
                    detachView(stale.root);
                    container.addView(child.root, Math.min(idx, container.getChildCount()));
                } else {
                    holder.markdownChildren.add(child);
                    container.addView(child.root);
                }
            }
            MarkdownParser.Segment prevSegment = previous != null
                    && idx < previous.size() ? previous.get(idx) : null;
            if (!segment.equals(prevSegment)) {
                bindMarkdownChild(child, segment);
            }
        }
    }

    private static int markdownChildType(MarkdownParser.Segment segment) {
        switch (segment.kind) {
            case CODE_BLOCK:
                return MD_CODE;
            case TABLE:
                return MD_TABLE;
            case BLOCKQUOTE:
                return MD_QUOTE;
            case HORIZONTAL_RULE:
                return MD_RULE;
            default:
                return MD_TEXT;
        }
    }

    private MarkdownChild createMarkdownChild(int type, ItemViewHolder holder,
                                              boolean bodyTap) {
        MarkdownChild child = new MarkdownChild();
        child.type = type;
        switch (type) {
            case MD_QUOTE: {
                LinearLayout row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setLayoutParams(new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT));
                View bar = new View(this);
                bar.setBackgroundColor(mMuteColor);
                LinearLayout.LayoutParams barParams = new LinearLayout.LayoutParams(
                    dp(3), ViewGroup.LayoutParams.MATCH_PARENT);
                barParams.setMargins(0, dp(2), dp(10), dp(2));
                bar.setLayoutParams(barParams);
                row.addView(bar);
                TextView quote = makeText("", 15f, mMuteColor);
                quote.setLayoutParams(new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                row.addView(quote);
                child.root = row;
                child.textView = quote;
                break;
            }
            case MD_CODE:
            case MD_TABLE: {
                HorizontalScrollView scroll = new HorizontalScrollView(this);
                scroll.setHorizontalScrollBarEnabled(false);
                scroll.setLayoutParams(new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT));
                TextView block = makeText("", 12.5f, mInkColor);
                block.setTypeface(Typeface.MONOSPACE);
                block.setBackground(ContextCompat.getDrawable(this,
                    R.drawable.home_detail_background));
                block.setPadding(dp(12), dp(12), dp(12), dp(12));
                block.setLayoutParams(new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT));
                scroll.addView(block);
                child.root = scroll;
                child.textView = block;
                break;
            }
            case MD_RULE: {
                View rule = new View(this);
                rule.setBackgroundColor(mLineColor);
                rule.setLayoutParams(new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(1)));
                child.root = rule;
                break;
            }
            case MD_TEXT:
            default: {
                TextView text = makeText("", 15f, mInkColor);
                text.setLayoutParams(new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT));
                child.root = text;
                child.textView = text;
                break;
            }
        }
        if (bodyTap) {
            attachBodyTapToMarkdownChild(holder, child);
        }
        return child;
    }

    /**
     * Body-tap targets inside one pooled markdown child (#30),
     * attached only for expanded subagent-task output (agent rows
     * keep their static #28 rendering). The inner text view is the
     * click target — its bounds include the code block's text and
     * padding — for every kind, so link taps and long-press
     * selection keep winning via the TextView's own touch handling
     * (a consumed link/long-press never performs a click). A code/
     * table child's HorizontalScrollView root never performs a
     * click (its onTouchEvent owns scrolling), so the root only
     * observes, covering taps on the empty scroll area beside a
     * short block; a drag there exceeds slop and never toggles.
     */
    private void attachBodyTapToMarkdownChild(ItemViewHolder holder,
                                              MarkdownChild child) {
        if (child.textView != null) {
            attachBodyTap(holder, child.textView);
        }
        if (child.root == null || child.root == child.textView) return;
        if (child.type == MD_CODE || child.type == MD_TABLE) {
            attachBodyTapTouchOnly(holder, child.root);
        } else {
            attachBodyTap(holder, child.root);
        }
    }

    private void bindMarkdownChild(MarkdownChild child,
                                   MarkdownParser.Segment segment) {
        ViewGroup.MarginLayoutParams params =
            (ViewGroup.MarginLayoutParams) child.root.getLayoutParams();
        int top = 0;
        int bottom = dp(8);
        switch (segment.kind) {
            case HEADING:
                top = dp(segment.headingLevel <= 2 ? 10 : 8);
                bottom = dp(4);
                break;
            case LIST_ITEM:
                bottom = dp(2);
                break;
            case BLOCKQUOTE:
                top = dp(2);
                break;
            case CODE_BLOCK:
            case TABLE:
                top = dp(6);
                bottom = dp(8);
                break;
            case HORIZONTAL_RULE:
                top = dp(10);
                bottom = dp(10);
                break;
            default:
                break;
        }
        if (params != null) {
            params.topMargin = top;
            params.bottomMargin = bottom;
            child.root.setLayoutParams(params);
        }
        switch (segment.kind) {
            case HORIZONTAL_RULE:
                break;
            case CODE_BLOCK: {
                TextView block = child.textView;
                resetMarkdownTextView(block, 12.5f, Typeface.MONOSPACE, mInkColor);
                block.setBackground(ContextCompat.getDrawable(this,
                    R.drawable.home_detail_background));
                block.setPadding(dp(12), dp(12), dp(12), dp(12));
                block.setText(segment.text);
                break;
            }
            case TABLE:
                bindMarkdownTable(child.textView, segment);
                break;
            default:
                bindMarkdownInline(child.textView, segment);
                break;
        }
    }

    /** Full per-bind reset of a markdown TextView: size, typeface,
     *  color, background, movement and selection are all re-applied
     *  so a pooled view reused for a different segment kind can
     *  never leak the previous kind's styling or link handling.
     *  Text stays selectable throughout (long-press copy exposes
     *  the rendered spannable text). */
    private void resetMarkdownTextView(TextView view, float textSizeSp,
                                       Typeface typeface, int color) {
        view.setTextSize(textSizeSp);
        view.setTypeface(typeface);
        view.setTextColor(color);
        view.setBackground(null);
        view.setPadding(0, 0, 0, 0);
        view.setMovementMethod(null);
        view.setSingleLine(false);
        view.setHorizontallyScrolling(false);
        view.setTextIsSelectable(true);
    }

    private void bindMarkdownInline(TextView view, MarkdownParser.Segment segment) {
        boolean heading = segment.kind == MarkdownParser.SegmentKind.HEADING;
        boolean quote = segment.kind == MarkdownParser.SegmentKind.BLOCKQUOTE;
        resetMarkdownTextView(view,
                heading ? headingTextSize(segment.headingLevel) : 15f,
                heading ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT,
                quote ? mMuteColor : mInkColor);

        SpannableStringBuilder sb = new SpannableStringBuilder();
        String prefix = "";
        if (segment.kind == MarkdownParser.SegmentKind.LIST_ITEM) {
            prefix = MarkdownListMarker.prefix(segment.task,
                    segment.checked, segment.ordered, segment.number);
            int markerStart = sb.length();
            sb.append(prefix);
            sb.setSpan(new ForegroundColorSpan(
                            segment.task && segment.checked ? mLeafColor : mMuteColor),
                    markerStart, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        boolean hasLink = appendMarkdownSpans(sb, segment.spans);
        if (!prefix.isEmpty()) {
            // True hanging indent (#39; geometry in MarkdownListMarker):
            // LeadingMarginSpan shifts a line's start right by its
            // margin from the view's left edge (first line vs. rest).
            // Standard(0, markerWidth) puts the marker at the edge --
            // visible -- with the item text right after it at
            // markerWidth, and indents wrapped lines by markerWidth so
            // they align under the item text. The previous
            // Standard(-markerWidth, markerWidth) shifted the first
            // line markerWidth left of the edge, clipping the whole
            // marker (zero left padding here) -- bullets, numbers and
            // task glyphs were invisible.
            int markerWidth = Math.round(view.getPaint().measureText(prefix));
            if (markerWidth > 0 && sb.length() > 0) {
                sb.setSpan(new LeadingMarginSpan.Standard(
                                MarkdownListMarker.firstLineMarginPx(markerWidth),
                                MarkdownListMarker.restLineMarginPx(markerWidth)),
                        0, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
        }
        view.setText(sb);
        if (hasLink) {
            view.setMovementMethod(LinkMovementMethod.getInstance());
        }
    }

    private static float headingTextSize(int level) {
        switch (level) {
            case 1: return 21f;
            case 2: return 19f;
            case 3: return 17f;
            case 4: return 16f;
            case 5: return 15f;
            default: return 14f;
        }
    }

    /**
     * Appends inline span data to {@code sb} applying Quiet Terminal
     * styling; returns true when any link span was emitted (the
     * caller then installs the link movement method). Code spans
     * are monospace on the raised block color; emphasis flags stack
     * (bold code stays bold).
     */
    private boolean appendMarkdownSpans(SpannableStringBuilder sb,
                                        List<MarkdownParser.Span> spans) {
        boolean hasLink = false;
        for (MarkdownParser.Span span : spans) {
            int start = sb.length();
            sb.append(span.text);
            int end = sb.length();
            if (end <= start) continue;
            if (span.code) {
                sb.setSpan(new TypefaceSpan("monospace"), start, end,
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                sb.setSpan(new BackgroundColorSpan(mRaisedColor), start, end,
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                sb.setSpan(new ForegroundColorSpan(mClayColor), start, end,
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                sb.setSpan(new RelativeSizeSpan(0.92f), start, end,
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
            if (span.bold) {
                sb.setSpan(new StyleSpan(Typeface.BOLD), start, end,
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
            if (span.italic) {
                sb.setSpan(new StyleSpan(Typeface.ITALIC), start, end,
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
            if (span.strikethrough) {
                sb.setSpan(new StrikethroughSpan(), start, end,
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
            if (span.isLink()) {
                hasLink = true;
                final String url = span.url;
                sb.setSpan(new ForegroundColorSpan(mLeafColor), start, end,
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                sb.setSpan(new ClickableSpan() {
                    @Override public void onClick(View widget) {
                        openMarkdownLink(url);
                    }

                    @Override public void updateDrawState(TextPaint ds) {
                        ds.setColor(mLeafColor);
                        ds.setUnderlineText(true);
                    }
                }, start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
        }
        return hasLink;
    }

    private void openMarkdownLink(String url) {
        if (url == null || url.isEmpty()) return;
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
        } catch (Exception ignored) {
            // No browser / malformed URL: a tap must never crash the row.
        }
    }

    /**
     * Tables render as padded monospace lines inside their
     * horizontal scroll block: each column is padded to its widest
     * cell so columns align, the header row is bolded and a dashed
     * separator row follows it. Cell inline spans are preserved.
     */
    private void bindMarkdownTable(TextView view, MarkdownParser.Segment segment) {
        resetMarkdownTextView(view, 12f, Typeface.MONOSPACE, mInkColor);
        view.setBackground(ContextCompat.getDrawable(this,
            R.drawable.home_detail_background));
        view.setPadding(dp(12), dp(12), dp(12), dp(12));

        int cols = segment.headerCells.size();
        int[] widths = new int[cols];
        for (int c = 0; c < cols; c++) {
            widths[c] = MarkdownParser.Segment.plainOf(
                    segment.headerCells.get(c)).length();
        }
        for (List<List<MarkdownParser.Span>> row : segment.rows) {
            for (int c = 0; c < Math.min(cols, row.size()); c++) {
                widths[c] = Math.max(widths[c],
                        MarkdownParser.Segment.plainOf(row.get(c)).length());
            }
        }

        SpannableStringBuilder sb = new SpannableStringBuilder();
        boolean hasLink = appendTableRow(sb, segment.headerCells, widths);
        int headerEnd = sb.length();
        if (headerEnd > 0) {
            sb.setSpan(new StyleSpan(Typeface.BOLD), 0, headerEnd,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        sb.append('\n');
        int separatorStart = sb.length();
        for (int c = 0; c < cols; c++) {
            if (c > 0) sb.append("  ");
            for (int k = 0; k < widths[c]; k++) sb.append('-');
        }
        sb.setSpan(new ForegroundColorSpan(mMuteColor), separatorStart,
                sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        for (List<List<MarkdownParser.Span>> row : segment.rows) {
            sb.append('\n');
            hasLink |= appendTableRow(sb, row, widths);
        }
        view.setText(sb);
        if (hasLink) {
            view.setMovementMethod(LinkMovementMethod.getInstance());
        }
    }

    private boolean appendTableRow(SpannableStringBuilder sb,
                                   List<List<MarkdownParser.Span>> cells,
                                   int[] widths) {
        boolean hasLink = false;
        for (int c = 0; c < widths.length; c++) {
            if (c > 0) sb.append("  ");
            List<MarkdownParser.Span> cell = c < cells.size()
                    ? cells.get(c) : null;
            int plainLength = 0;
            if (cell != null) {
                hasLink |= appendMarkdownSpans(sb, cell);
                plainLength = MarkdownParser.Segment.plainOf(cell).length();
            }
            for (int pad = plainLength; pad < widths[c]; pad++) sb.append(' ');
        }
        return hasLink;
    }

    private ItemViewHolder createThoughtHolder(TimelineReducer.Item item) {
        final ItemViewHolder holder = new ItemViewHolder();
        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        column.setLayoutParams(new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        column.setPadding(0, dp(4), 0, dp(10));
        holder.root = column;

        final String key = thoughtKey(item);

        // Details/summary row: 44dp mute label, chevron pinned right.
        // Collapsed by default (mockup details), label carries the
        // thought duration once timed ("Thought · 4s").
        LinearLayout summary = new LinearLayout(this);
        summary.setOrientation(LinearLayout.HORIZONTAL);
        summary.setGravity(Gravity.CENTER_VERTICAL);
        summary.setMinimumHeight(dp(44));
        summary.setClickable(true);
        summary.setFocusable(true);
        summary.setLayoutParams(new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        holder.labelView = makeText("Thought", 14f, mMuteColor);
        holder.labelView.setLayoutParams(new LinearLayout.LayoutParams(0,
            ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        summary.addView(holder.labelView);

        holder.chevronView = UiIcons.make(this, R.drawable.ic_chevron, mMuteColor);
        holder.chevronView.setMinimumWidth(dp(44));
        holder.chevronView.setMinimumHeight(dp(44));
        summary.addView(holder.chevronView);
        column.addView(summary);

        // Expanded body follows the mockup pre block: raised, 12dp
        // radius, 12dp padding, mono 12sp.
        holder.bodyView = makeText("", 12f, mInkColor);
        holder.bodyView.setTypeface(Typeface.MONOSPACE);
        holder.bodyView.setBackground(
            ContextCompat.getDrawable(this, R.drawable.home_detail_background));
        holder.bodyView.setPadding(dp(12), dp(12), dp(12), dp(12));
        LinearLayout.LayoutParams bodyParams = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        bodyParams.setMargins(0, 0, 0, dp(8));
        holder.bodyView.setLayoutParams(bodyParams);
        holder.bodyView.setVisibility(View.GONE);
        column.addView(holder.bodyView);

        summary.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                boolean nowExpanded = !mExpandedThoughts.contains(key);
                if (nowExpanded) {
                    mExpandedThoughts.add(key);
                } else {
                    mExpandedThoughts.remove(key);
                }
                holder.bodyView.setVisibility(nowExpanded ? View.VISIBLE : View.GONE);
                UiIcons.setExpanded(holder.chevronView, nowExpanded);
            }
        });
        return holder;
    }

    private void bindThoughtHolder(ItemViewHolder holder, TimelineReducer.Item item) {
        holder.item = item;
        setTextIfChanged(holder.labelView, thoughtLabel(item, System.currentTimeMillis()));
        setTextIfChanged(holder.bodyView, mReducer.displayBody(item));
        boolean expanded = mExpandedThoughts.contains(thoughtKey(item));
        holder.bodyView.setVisibility(expanded ? View.VISIBLE : View.GONE);
        UiIcons.setExpanded(holder.chevronView, expanded);
    }

    private String thoughtLabel(TimelineReducer.Item item, long nowMs) {
        if (item.hasDuration()) {
            return "Thought \u00b7 " + TimelineReducer.formatDuration(item.durationMs(nowMs));
        }
        return "Thought";
    }

    private String thoughtKey(TimelineReducer.Item item) {
        if (item.id != null && !item.id.isEmpty()) return item.id;
        return "thought-" + System.identityHashCode(item);
    }

    private ItemViewHolder createErrorHolder() {
        final ItemViewHolder holder = new ItemViewHolder();
        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        column.setLayoutParams(new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        column.setPadding(0, dp(4), 0, dp(10));
        holder.root = column;

        holder.errorLabelView = makeText("", 14f, mClayColor);
        UiIcons.attachLeading(holder.errorLabelView, R.drawable.ic_dot, mClayColor, 6);
        holder.errorLabelView.setLayoutParams(new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        column.addView(holder.errorLabelView);

        holder.errorGuidanceView = makeText("", 14f, mInkColor);
        holder.errorGuidanceView.setTextIsSelectable(true);
        LinearLayout.LayoutParams guidanceParams = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        guidanceParams.setMargins(0, dp(2), 0, 0);
        holder.errorGuidanceView.setLayoutParams(guidanceParams);
        column.addView(holder.errorGuidanceView);

        holder.errorCleanedView = makeText("", 14f, mMuteColor);
        holder.errorCleanedView.setTextIsSelectable(true);
        LinearLayout.LayoutParams cleanedParams = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cleanedParams.setMargins(0, dp(2), 0, 0);
        holder.errorCleanedView.setLayoutParams(cleanedParams);
        holder.errorCleanedView.setVisibility(View.GONE);
        column.addView(holder.errorCleanedView);

        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams actionsParams = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        actionsParams.setMargins(0, dp(10), 0, 0);
        actions.setLayoutParams(actionsParams);
        holder.errorActionsRow = actions;

        holder.errorRetryButton = makeText("Retry", 14f, mInkColor);
        styleActionPill(holder.errorRetryButton);
        holder.errorRetryButton.setContentDescription("Retry");
        LinearLayout.LayoutParams retryParams = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        retryParams.setMargins(0, 0, dp(8), 0);
        holder.errorRetryButton.setLayoutParams(retryParams);
        holder.errorRetryButton.setVisibility(View.GONE);
        holder.errorRetryButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (mService == null || mActiveSessionId == null || mInFlight) return;
                TimelineReducer.Item current = holder.item;
                if (current == null || nullToEmpty(current.retryText).isEmpty()) return;
                sendPromptText(current.retryText, false);
            }
        });
        actions.addView(holder.errorRetryButton);

        holder.errorSwitchButton = makeText("Switch model", 14f, mInkColor);
        styleActionPill(holder.errorSwitchButton);
        holder.errorSwitchButton.setContentDescription("Switch model");
        LinearLayout.LayoutParams switchParams = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        switchParams.setMargins(0, 0, dp(8), 0);
        holder.errorSwitchButton.setLayoutParams(switchParams);
        holder.errorSwitchButton.setVisibility(View.GONE);
        holder.errorSwitchButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (mInFlight) return;
                showConfigPicker(ConfigChips.ID_MODEL);
            }
        });
        actions.addView(holder.errorSwitchButton);

        holder.errorTerminalButton = makeText("Open terminal", 14f, mInkColor);
        styleActionPill(holder.errorTerminalButton);
        holder.errorTerminalButton.setContentDescription("Open terminal");
        holder.errorTerminalButton.setLayoutParams(new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        holder.errorTerminalButton.setVisibility(View.GONE);
        holder.errorTerminalButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (mInFlight) return;
                Intent intent = new Intent(HomeActivity.this, TermuxActivity.class);
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
                try {
                    startActivity(intent);
                } catch (Exception e) {
                    showToast("Could not open terminal");
                }
            }
        });
        actions.addView(holder.errorTerminalButton);
        actions.setVisibility(View.GONE);
        column.addView(actions);

        LinearLayout detailsToggle = new LinearLayout(this);
        detailsToggle.setOrientation(LinearLayout.HORIZONTAL);
        detailsToggle.setGravity(Gravity.CENTER_VERTICAL);
        detailsToggle.setMinimumHeight(dp(44));
        detailsToggle.setClickable(true);
        detailsToggle.setFocusable(true);
        detailsToggle.setVisibility(View.GONE);
        TextView detailsLabel = makeText("Details", 14f, mMuteColor);
        detailsLabel.setGravity(Gravity.CENTER_VERTICAL);
        detailsLabel.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        detailsToggle.addView(detailsLabel);
        ImageView detailsChevron = UiIcons.make(this, R.drawable.ic_chevron, mMuteColor);
        detailsChevron.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        detailsToggle.addView(detailsChevron);
        holder.errorDetailsToggle = detailsToggle;
        holder.errorDetailsChevron = detailsChevron;
        detailsToggle.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                TimelineReducer.Item current = holder.item;
                if (current == null || current.id == null || current.id.isEmpty()) return;
                if (mExpandedErrorDetails.contains(current.id)) {
                    mExpandedErrorDetails.remove(current.id);
                } else {
                    mExpandedErrorDetails.add(current.id);
                }
                bindErrorHolder(holder, current);
            }
        });
        column.addView(holder.errorDetailsToggle);

        holder.errorDetailView = makeText("", 12f, mInkColor);
        holder.errorDetailView.setTypeface(Typeface.MONOSPACE);
        holder.errorDetailView.setBackground(
            ContextCompat.getDrawable(this, R.drawable.home_detail_background));
        holder.errorDetailView.setPadding(dp(12), dp(12), dp(12), dp(12));
        holder.errorDetailView.setTextIsSelectable(true);
        LinearLayout.LayoutParams detailParams = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        detailParams.setMargins(0, 0, 0, dp(8));
        holder.errorDetailView.setLayoutParams(detailParams);
        holder.errorDetailView.setVisibility(View.GONE);
        column.addView(holder.errorDetailView);
        return holder;
    }

    private void bindErrorHolder(ItemViewHolder holder, TimelineReducer.Item item) {
        holder.item = item;
        PromptError.Kind kind = item == null ? null : item.errorKind;
        String label = PromptError.label(kind);
        setTextIfChanged(holder.errorLabelView, label);
        holder.errorLabelView.setVisibility(View.VISIBLE);

        String body = item == null ? "" : nullToEmpty(item.body);
        String detail = item == null ? "" : nullToEmpty(item.detail);
        String guidanceText;
        String cleanedText = "";
        boolean showCleaned = false;
        if (kind == PromptError.Kind.GENERIC || kind == null) {
            guidanceText = body;
        } else {
            guidanceText = PromptError.guidance(kind);
            if (!body.isEmpty() && !body.equals(guidanceText)
                    && guidanceText.indexOf(body) < 0) {
                cleanedText = body;
                showCleaned = true;
            }
        }
        setTextIfChanged(holder.errorGuidanceView, guidanceText);
        holder.errorGuidanceView.setVisibility(
            guidanceText.isEmpty() ? View.GONE : View.VISIBLE);
        setTextIfChanged(holder.errorCleanedView, cleanedText);
        holder.errorCleanedView.setVisibility(showCleaned ? View.VISIBLE : View.GONE);

        String retryText = item == null ? "" : nullToEmpty(item.retryText);
        boolean showRetry = !retryText.isEmpty();
        ConfigOptionInfo model = ConfigChips.findById(
            mActiveConfigOptions, ConfigChips.ID_MODEL);
        boolean showSwitch = kind == PromptError.Kind.LIMIT
            && model != null && !model.options.isEmpty();
        boolean showTerminal = kind == PromptError.Kind.UNAUTHENTICATED;
        boolean showActions = showRetry || showSwitch || showTerminal;
        holder.errorRetryButton.setVisibility(showRetry ? View.VISIBLE : View.GONE);
        holder.errorSwitchButton.setVisibility(showSwitch ? View.VISIBLE : View.GONE);
        holder.errorTerminalButton.setVisibility(showTerminal ? View.VISIBLE : View.GONE);
        holder.errorActionsRow.setVisibility(showActions ? View.VISIBLE : View.GONE);

        boolean retryEnabled = showRetry && !mInFlight
            && mActiveSessionId != null && mService != null;
        boolean switchEnabled = showSwitch && !mInFlight && mPendingConfig == null;
        boolean terminalEnabled = showTerminal && !mInFlight;
        setErrorPillState(holder.errorRetryButton, retryEnabled);
        setErrorPillState(holder.errorSwitchButton, switchEnabled);
        setErrorPillState(holder.errorTerminalButton, terminalEnabled);

        String visibleText = guidanceText;
        if (showCleaned) {
            visibleText = visibleText.isEmpty() ? cleanedText
                : visibleText + "\n" + cleanedText;
        }
        boolean showDetails = !detail.isEmpty() && !detail.equals(visibleText);
        boolean expanded = item != null && item.id != null
            && mExpandedErrorDetails.contains(item.id);
        setTextIfChanged(holder.errorDetailView, detail);
        holder.errorDetailView.setVisibility(
            showDetails && expanded ? View.VISIBLE : View.GONE);
        holder.errorDetailsToggle.setVisibility(showDetails ? View.VISIBLE : View.GONE);
        holder.errorDetailsToggle.setContentDescription(
            expanded ? "Details, expanded" : "Details, collapsed");
        UiIcons.setExpanded(holder.errorDetailsChevron, expanded);
        holder.errorDetailsToggle.setEnabled(showDetails);
        holder.errorDetailsToggle.setAlpha(showDetails ? 1f : 0.4f);
    }

    private static void setErrorPillState(TextView pill, boolean enabled) {
        if (pill == null) return;
        pill.setEnabled(enabled);
        pill.setClickable(enabled);
        pill.setFocusable(enabled);
        pill.setAlpha(enabled ? 1f : 0.4f);
    }

    private ItemViewHolder createToolHolder() {
        final ItemViewHolder holder = new ItemViewHolder();
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setLayoutParams(new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        row.setClipChildren(false);
        holder.root = row;

        FrameLayout rail = new FrameLayout(this);
        rail.setClipChildren(false);
        rail.setLayoutParams(new LinearLayout.LayoutParams(dp(30),
            ViewGroup.LayoutParams.MATCH_PARENT));

        holder.lineView = new View(this);
        holder.lineView.setBackgroundColor(mLineColor);
        FrameLayout.LayoutParams lineParams = new FrameLayout.LayoutParams(dp(1),
            ViewGroup.LayoutParams.MATCH_PARENT);
        lineParams.gravity = Gravity.LEFT | Gravity.TOP;
        lineParams.setMargins(dp(9), dp(22), 0, 0);
        holder.lineView.setLayoutParams(lineParams);
        rail.addView(holder.lineView);

        holder.dotView = new StepDotView(this);
        FrameLayout.LayoutParams dotParams = new FrameLayout.LayoutParams(dp(37), dp(26));
        dotParams.gravity = Gravity.LEFT | Gravity.TOP;
        dotParams.setMargins(-dp(7), -dp(1), 0, 0);
        holder.dotView.setLayoutParams(dotParams);
        rail.addView(holder.dotView);
        row.addView(rail);

        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams contentParams = new LinearLayout.LayoutParams(0,
            ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        content.setLayoutParams(contentParams);
        content.setPadding(0, 0, 0, dp(22));
        holder.contentView = content;

        // Fixed child order (title, elapsed, write summary, body,
        // detail, actions); optional rows start GONE and are
        // shown/hidden by bind.
        holder.titleView = makeText("", 15f, mInkColor);
        holder.titleView.setTypeface(MEDIUM);
        holder.titleView.setLayoutParams(new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        content.addView(holder.titleView);

        holder.elapsedView = makeText("", 12f, mMuteColor);
        LinearLayout.LayoutParams elapsedParams = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        elapsedParams.setMargins(0, dp(2), 0, 0);
        holder.elapsedView.setLayoutParams(elapsedParams);
        holder.elapsedView.setVisibility(View.GONE);
        content.addView(holder.elapsedView);

        // Collapsed-write summary row (#29): shown only for successful
        // writes (WriteCollapse), replacing body/detail until the
        // user taps it open. Mirrors the thought/shell summary rows.
        LinearLayout writeSummary = new LinearLayout(this);
        writeSummary.setOrientation(LinearLayout.HORIZONTAL);
        writeSummary.setGravity(Gravity.CENTER_VERTICAL);
        writeSummary.setMinimumHeight(dp(44));
        writeSummary.setClickable(true);
        writeSummary.setFocusable(true);
        writeSummary.setLayoutParams(new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        holder.writeSummaryRow = writeSummary;

        holder.labelView = makeText("", 14f, mInkColor);
        holder.labelView.setMaxLines(1);
        holder.labelView.setEllipsize(TextUtils.TruncateAt.END);
        holder.labelView.setLayoutParams(new LinearLayout.LayoutParams(0,
            ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        writeSummary.addView(holder.labelView);

        holder.chevronView = UiIcons.make(this, R.drawable.ic_chevron, mMuteColor);
        holder.chevronView.setMinimumWidth(dp(44));
        holder.chevronView.setMinimumHeight(dp(44));
        writeSummary.addView(holder.chevronView);

        writeSummary.setVisibility(View.GONE);
        content.addView(writeSummary);

        writeSummary.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                TimelineReducer.Item current = holder.item;
                if (current == null || !WriteCollapse.collapsesByDefault(current)) return;
                String key = actionRowKey(current);
                boolean nowExpanded = BodyTap.toggle(mExpandedWrites, key);
                // Instant flip only: no render and no scroll (the
                // expanded content was already bound; BottomStick
                // owns following). Body taps (#30) share this
                // latch via BodyTap.toggle.
                applyToolDiffVisibility(holder, current, nowExpanded);
                UiIcons.setExpanded(holder.chevronView, nowExpanded);
            }
        });

        // Live task-card summary row (#35): shown only for task items
        // while pending/running/done (TaskCard), replacing the
        // title/elapsed lines with the one-line live summary.
        // Mirrors the write-summary row (#29) above.
        LinearLayout taskSummary = new LinearLayout(this);
        taskSummary.setOrientation(LinearLayout.HORIZONTAL);
        taskSummary.setGravity(Gravity.CENTER_VERTICAL);
        taskSummary.setMinimumHeight(dp(44));
        taskSummary.setClickable(true);
        taskSummary.setFocusable(true);
        taskSummary.setLayoutParams(new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        holder.taskSummaryRow = taskSummary;

        holder.taskLabelView = makeText("", 14f, mInkColor);
        holder.taskLabelView.setMaxLines(1);
        holder.taskLabelView.setEllipsize(TextUtils.TruncateAt.END);
        holder.taskLabelView.setLayoutParams(new LinearLayout.LayoutParams(0,
            ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        taskSummary.addView(holder.taskLabelView);

        holder.taskChevronView = UiIcons.make(this, R.drawable.ic_chevron, mMuteColor);
        holder.taskChevronView.setMinimumWidth(dp(44));
        holder.taskChevronView.setMinimumHeight(dp(44));
        taskSummary.addView(holder.taskChevronView);

        taskSummary.setVisibility(View.GONE);
        content.addView(taskSummary);

        taskSummary.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                TimelineReducer.Item current = holder.item;
                if (current == null || !TaskCard.collapsesByDefault(current)) return;
                String key = actionRowKey(current);
                boolean nowExpanded = BodyTap.toggle(mExpandedTasks, key);
                // Instant flip only: no render and no scroll (the
                // #29 write-toggle precedent; BottomStick owns
                // following, so a tap never force-scrolls). Body
                // taps (#30) share this latch via BodyTap.toggle.
                applyTaskExpandedVisibility(holder, current, nowExpanded);
                UiIcons.setExpanded(holder.taskChevronView, nowExpanded);
            }
        });

        // Generic tool-card summary row: shown only for non-task,
        // non-write, non-shell-fold tool items while pending/running/
        // done (ToolCollapse), replacing title/elapsed with a
        // one-line summary. Mirrors the write/task rows above.
        LinearLayout toolSummary = new LinearLayout(this);
        toolSummary.setOrientation(LinearLayout.HORIZONTAL);
        toolSummary.setGravity(Gravity.CENTER_VERTICAL);
        toolSummary.setMinimumHeight(dp(44));
        toolSummary.setClickable(true);
        toolSummary.setFocusable(true);
        toolSummary.setLayoutParams(new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        holder.toolSummaryRow = toolSummary;

        holder.toolLabelView = makeText("", 14f, mInkColor);
        holder.toolLabelView.setMaxLines(1);
        holder.toolLabelView.setEllipsize(TextUtils.TruncateAt.END);
        holder.toolLabelView.setLayoutParams(new LinearLayout.LayoutParams(0,
            ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        toolSummary.addView(holder.toolLabelView);

        holder.toolChevronView = UiIcons.make(this, R.drawable.ic_chevron, mMuteColor);
        holder.toolChevronView.setMinimumWidth(dp(44));
        holder.toolChevronView.setMinimumHeight(dp(44));
        toolSummary.addView(holder.toolChevronView);

        toolSummary.setVisibility(View.GONE);
        content.addView(toolSummary);

        toolSummary.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                TimelineReducer.Item current = holder.item;
                if (current == null || !ToolCollapse.collapsesByDefault(current)) return;
                String key = actionRowKey(current);
                boolean nowExpanded = BodyTap.toggle(mExpandedTools, key);
                applyToolExpandedVisibility(holder, current, nowExpanded);
                UiIcons.setExpanded(holder.toolChevronView, nowExpanded);
            }
        });

        holder.bodyView = makeText("", 13.5f, mMuteColor);
        LinearLayout.LayoutParams bodyParams = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        bodyParams.setMargins(0, dp(2), 0, 0);
        holder.bodyView.setLayoutParams(bodyParams);
        holder.bodyView.setVisibility(View.GONE);
        content.addView(holder.bodyView);

        // Expanded subagent-task output (#35) renders markdown into
        // this pooled column (the #28 agent-row machinery); shell
        // tasks and non-tasks keep the plain bodyView above.
        holder.markdownView = new LinearLayout(this);
        holder.markdownView.setOrientation(LinearLayout.VERTICAL);
        holder.markdownView.setClipChildren(false);
        LinearLayout.LayoutParams markdownParams = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        markdownParams.setMargins(0, dp(2), 0, 0);
        holder.markdownView.setLayoutParams(markdownParams);
        holder.markdownView.setVisibility(View.GONE);
        content.addView(holder.markdownView);

        holder.detailView = makeText("", 12f, mInkColor);
        holder.detailView.setTypeface(Typeface.MONOSPACE);
        holder.detailView.setBackground(
            ContextCompat.getDrawable(this, R.drawable.home_detail_background));
        holder.detailView.setPadding(dp(12), dp(12), dp(12), dp(12));
        LinearLayout.LayoutParams detailParams = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        detailParams.setMargins(0, dp(8), 0, 0);
        holder.detailView.setLayoutParams(detailParams);
        holder.detailView.setVisibility(View.GONE);
        content.addView(holder.detailView);

        // Rendered diff (#34): classified old/new lines for expanded
        // edit/write cards, between body and detail. Starts GONE;
        // bind shows it only when the item carries a diff.
        holder.diffView = new LinearLayout(this);
        holder.diffView.setOrientation(LinearLayout.VERTICAL);
        holder.diffView.setClipChildren(false);
        LinearLayout.LayoutParams diffParams = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        diffParams.setMargins(0, dp(4), 0, 0);
        holder.diffView.setLayoutParams(diffParams);
        holder.diffView.setVisibility(View.GONE);
        content.addView(holder.diffView);

        // Expanded-body tap (#30): tapping the body or the mono
        // detail block (whole view incl. padding) collapses
        // through the same latch as the summary rows above.
        // Attachments stay inert where the summary tap cannot
        // toggle (failed/running/non-write/non-task items):
        // collapseExpandedBody re-checks the summary guard.
        // The markdown column covers gaps/margins between its
        // children; task-markdown children attach in
        // createMarkdownChild (agent rows never attach).
        attachBodyTap(holder, holder.bodyView);
        attachBodyTap(holder, holder.detailView);
        attachBodyTap(holder, holder.markdownView);
        attachBodyTap(holder, holder.diffView);

        row.addView(content);
        return holder;
    }

    private void bindToolHolder(ItemViewHolder holder, TimelineReducer.Item item,
                                boolean isLast) {
        holder.item = item;
        // Fresh gesture record per bound item (#30 review): a
        // recycled holder must never judge this item's no-touch
        // activation (or suppress it) on a previous item's record.
        holder.bodyTapDownX = 0;
        holder.bodyTapDownY = 0;
        holder.bodyTapUpX = 0;
        holder.bodyTapUpY = 0;
        holder.bodyTapDownMs = 0;
        holder.bodyTapUpMs = 0;
        holder.bodyTapHasDown = false;
        holder.bodyTapHasUp = false;
        holder.bodyTapInvalidated = false;
        holder.lineView.setVisibility(isLast ? View.GONE : View.VISIBLE);
        // setState is a no-op for an unchanged state, so rebinding the
        // same running row never restarts the breathing halo.
        holder.dotView.setState(dotStateFor(item.status));

        String title = !nullToEmpty(item.title).isEmpty() ? item.title
            : (!nullToEmpty(item.toolName).isEmpty() ? item.toolName : "Tool");
        // Mockup parity: the live step title flips to "... is stopped".
        if (mStopped && item.status == TimelineReducer.Status.RUNNING) {
            title = title + " is stopped";
        }
        setTextIfChanged(holder.titleView, title);

        bindElapsed(holder.elapsedView, item, System.currentTimeMillis());

        String body = nullToEmpty(item.body);
        setTextIfChanged(holder.bodyView, body);

        // Tool detail stays plain monospace (#28): it is structured
        // command/cwd/path text, not prose markdown — its raised
        // mono block is already the code rendering, and parsing it
        // would strip legitimate shell asterisks/backticks.
        String detail = nullToEmpty(item.detail);
        setTextIfChanged(holder.detailView, detail);

        // Successful writes start collapsed (#29): the summary row
        // stands in for body/detail until manually expanded.
        // Running/failed writes and non-writes render exactly as
        // before. Visibility is re-derived from the item outcome on
        // every bind, so rebinds, later streaming items and replay
        // cannot re-expand an untouched row; a manual expand sticks
        // via mExpandedWrites (thought/shell-set semantics).
        boolean collapsible = WriteCollapse.collapsesByDefault(item);
        boolean writeExpanded = WriteCollapse.isExpanded(collapsible,
            mExpandedWrites.contains(actionRowKey(item)));
        // Task cards (#35) layer their own outcome-driven expansion
        // on the same holder; a task item is never a collapsible
        // write, so the two paths never both apply.
        boolean taskItem = TaskCard.isTask(item);
        boolean taskCollapsible = TaskCard.collapsesByDefault(item);
        boolean taskExpanded = TaskCard.isExpanded(item,
            mExpandedTasks.contains(actionRowKey(item)));
        // Generic tool cards collapse by default like task cards;
        // writes/tasks/shell-fold items are handled above or in their
        // own slot, so the policies never overlap.
        boolean toolCollapsible = ToolCollapse.collapsesByDefault(item);
        boolean toolExpanded = ToolCollapse.isExpanded(item,
            mExpandedTools.contains(actionRowKey(item)));
        boolean expanded = taskItem ? taskExpanded
            : (collapsible ? writeExpanded : toolExpanded);
        if (taskItem) {
            applyTaskExpandedVisibility(holder, item, expanded);
        } else {
            if (holder.markdownView != null) {
                holder.markdownView.setVisibility(View.GONE);
            }
            applyToolDiffVisibility(holder, item, expanded);
        }
        if (collapsible) {
            bindWriteSummary(holder, item, expanded);
            holder.writeSummaryRow.setVisibility(View.VISIBLE);
        } else {
            holder.writeSummaryRow.setVisibility(View.GONE);
        }

        if (taskItem) {
            // Background-shell output renders mono when expanded
            // (subagent output goes through the markdown column).
            if (TaskCard.isBackgroundShell(item)
                    && holder.bodyView.getTypeface() != Typeface.MONOSPACE) {
                holder.bodyView.setTypeface(Typeface.MONOSPACE);
            }
            holder.toolSummaryRow.setVisibility(View.GONE);
            if (taskCollapsible) {
                holder.taskSummaryRow.setVisibility(View.VISIBLE);
                bindTaskChrome(holder, item, System.currentTimeMillis());
            } else {
                // Failed task: the summary retires and the loud
                // rendering takes over — title + elapsed (bound
                // above) + expanded output, never auto-collapsed.
                holder.taskSummaryRow.setVisibility(View.GONE);
                holder.titleView.setVisibility(View.VISIBLE);
            }
        } else {
            holder.taskSummaryRow.setVisibility(View.GONE);
            if (toolCollapsible) {
                holder.toolSummaryRow.setVisibility(View.VISIBLE);
                bindToolChrome(holder, item, System.currentTimeMillis());
            } else {
                holder.toolSummaryRow.setVisibility(View.GONE);
                // Restore title/elapsed that a previous collapsed bind
                // on this holder hid (failed tool takes over loud).
                holder.titleView.setVisibility(View.VISIBLE);
            }
        }

        boolean showActions = item.status == TimelineReducer.Status.RUNNING
            && mInFlight && !mStopped
            && expanded
            && !mHiddenActionRows.contains(actionRowKey(item));
        if (showActions && holder.actionRowView == null) {
            holder.actionRowView = buildActionRow(item);
            holder.contentView.addView(holder.actionRowView);
        } else if (!showActions && holder.actionRowView != null) {
            detachView(holder.actionRowView);
            holder.actionRowView = null;
        }
    }

    /** Collapsed-write summary label (#29): basename in ink, then the
     *  "+N lines · dir/" detail muted. Rebuilt only when the plain
     *  summary changed, so ordinary rebinds never touch the row. */
    private void bindWriteSummary(ItemViewHolder holder, TimelineReducer.Item item,
                                  boolean expanded) {
        WriteCollapse.Summary summary = WriteCollapse.summary(item);
        String plain = summary.detail.isEmpty() ? summary.basename
            : summary.basename + " \u00b7 " + summary.detail;
        if (holder.writeSummaryText == null
                || !plain.equals(holder.writeSummaryText)) {
            SpannableStringBuilder sb = new SpannableStringBuilder(summary.basename);
            if (!summary.detail.isEmpty()) {
                int start = sb.length();
                sb.append(" \u00b7 ").append(summary.detail);
                sb.setSpan(new ForegroundColorSpan(mMuteColor), start, sb.length(),
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
            holder.labelView.setText(sb);
            holder.writeSummaryText = plain;
        }
        UiIcons.setExpanded(holder.chevronView, expanded);
    }

    /**
     * Expanded visibility for non-task tool cards (#34): a captured
     * diff replaces the raw body blob (the coloured diff view shows
     * instead), detail follows the same expanded state. Shared by
     * bind, the write-summary tap, and body-tap collapse so all three
     * flips agree. Collapsed summaries, running state, and failure
     * behaviour are untouched — this only governs what "expanded"
     * shows.
     */
    private void applyToolDiffVisibility(ItemViewHolder holder,
                                         TimelineReducer.Item item,
                                         boolean expanded) {
        String body = nullToEmpty(item.body);
        String detail = nullToEmpty(item.detail);
        boolean hasDiff = item.hasDiff();
        holder.bodyView.setVisibility(expanded && !body.isEmpty() && !hasDiff
            ? View.VISIBLE : View.GONE);
        if (holder.diffView != null) {
            if (expanded && hasDiff) bindDiffView(holder, item);
            holder.diffView.setVisibility(expanded && hasDiff
                ? View.VISIBLE : View.GONE);
        }
        holder.detailView.setVisibility(expanded && !detail.isEmpty()
            ? View.VISIBLE : View.GONE);
    }

    /**
     * Renders the classified diff (#34) into the holder's diff column:
     * old/new gutter numbers, a +/-/space sign, and the line text on a
     * translucent leaf (added) or bad (removed) background. Rebuilt
     * only when the item or its diff text changed; capped at
     * {@link #DIFF_MAX_RENDERED_LINES} rows with a footer.
     */
    private void bindDiffView(ItemViewHolder holder, TimelineReducer.Item item) {
        int key = 31 * item.diffOldText.hashCode() + item.diffNewText.hashCode();
        if (holder.diffItem == item && holder.diffKey == key
                && holder.diffView.getChildCount() > 0) {
            return;
        }
        List<DiffLines.Line> lines = DiffLines.diff(item.diffOldText,
                item.diffNewText);
        holder.diffView.removeAllViews();
        int shown = Math.min(lines.size(), DIFF_MAX_RENDERED_LINES);
        for (int i = 0; i < shown; i++) {
            DiffLines.Line line = lines.get(i);
            String sign = line.kind == DiffLines.LineKind.ADDED ? "+"
                    : (line.kind == DiffLines.LineKind.REMOVED ? "-" : " ");
            TextView row = makeText("", 12f,
                    line.kind == DiffLines.LineKind.CONTEXT
                            ? mMuteColor : mInkColor);
            row.setTypeface(Typeface.MONOSPACE);
            row.setText(padLineNo(line.oldLine) + " " + padLineNo(line.newLine)
                    + " " + sign + " " + line.text);
            if (line.kind == DiffLines.LineKind.ADDED) {
                row.setBackground(new ColorDrawable(Color.argb(42,
                        Color.red(mLeafColor), Color.green(mLeafColor),
                        Color.blue(mLeafColor))));
            } else if (line.kind == DiffLines.LineKind.REMOVED) {
                row.setBackground(new ColorDrawable(Color.argb(42,
                        Color.red(mBadColor), Color.green(mBadColor),
                        Color.blue(mBadColor))));
            }
            row.setPadding(dp(6), dp(1), dp(6), dp(1));
            row.setLayoutParams(new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT));
            holder.diffView.addView(row);
        }
        if (lines.size() > shown) {
            TextView footer = makeText(
                    "\u2026 " + (lines.size() - shown) + " more lines",
                    12f, mMuteColor);
            footer.setTypeface(Typeface.MONOSPACE);
            footer.setPadding(dp(6), dp(2), dp(6), dp(1));
            holder.diffView.addView(footer);
        }
        holder.diffItem = item;
        holder.diffKey = key;
    }

    private static String padLineNo(int lineNo) {
        if (lineNo <= 0) return "    ";
        String digits = Integer.toString(lineNo);
        StringBuilder sb = new StringBuilder();
        for (int i = digits.length(); i < 4; i++) sb.append(' ');
        return sb.append(digits).toString();
    }

    /** Expanded-body visibility for a task card (#35): shell tasks
     *  show mono output in bodyView, subagent tasks show markdown
     *  (#28 machinery) in the pooled column; detail (command/cwd)
     *  follows the same expanded state. Shared by bind and the
     *  summary tap handler so both flips agree. */
    private void applyTaskExpandedVisibility(ItemViewHolder holder,
                                             TimelineReducer.Item item,
                                             boolean expanded) {
        String body = nullToEmpty(item.body);
        String detail = nullToEmpty(item.detail);
        // Task cards never render the diff column (#34); a recycled
        // holder must not leak a previous write's diff into a task.
        if (holder.diffView != null) holder.diffView.setVisibility(View.GONE);
        if (TaskCard.isBackgroundShell(item)) {
            if (holder.markdownView != null) {
                holder.markdownView.setVisibility(View.GONE);
            }
            holder.bodyView.setVisibility(expanded && !body.isEmpty()
                ? View.VISIBLE : View.GONE);
        } else {
            // Subagent expanded text (#35 round 2): the parent's own
            // tool content (launch ack) followed by child-session
            // output routed into the card by the reducer.
            String child = nullToEmpty(item.childBody);
            String text = child.isEmpty() ? body
                : (body.isEmpty() ? child : body + "\n\n" + child);
            holder.bodyView.setVisibility(View.GONE);
            if (holder.markdownView != null) {
                holder.markdownView.setVisibility(expanded && !text.isEmpty()
                    ? View.VISIBLE : View.GONE);
                if (expanded && !text.isEmpty()) {
                    bindTaskMarkdown(holder, item, text);
                }
            }
        }
        holder.detailView.setVisibility(expanded && !detail.isEmpty()
            ? View.VISIBLE : View.GONE);
    }

    /**
     * Wires one expanded-body view for body-tap collapse (#30):
     * a non-consuming touch listener records raw down/up (never
     * handling the event, so text selection, links and ancestor
     * scroll interception keep their stock behaviour), and the
     * framework click — which Android only delivers for a short,
     * un-cancelled, in-bounds up that no long-press or link
     * consumed — re-checks the recorded gesture with
     * {@link BodyTap#isTap} before collapsing.
     */
    private void attachBodyTap(final ItemViewHolder holder, View view) {
        if (view == null) return;
        view.setOnTouchListener(bodyTapTouchListener(holder, false));
        view.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (bodyClickIsTap(holder)) {
                    collapseExpandedBody(holder);
                }
            }
        });
    }

    /**
     * Observe-only variant for HorizontalScrollView roots (#30):
     * such a view never performs a click, so a tap landing on it
     * alone (the empty scroll area beside a short code block) is
     * decided from the recorded gesture on the up event (a move
     * past touch slop at any point invalidates it). The collapse
     * is posted so the scroll view finishes its up/fling dispatch
     * first, pinned to the item bound at the up so a recycled
     * holder cannot collapse its new item; the collapse guard
     * makes any duplicate delivery a no-op.
     */
    private void attachBodyTapTouchOnly(final ItemViewHolder holder, View view) {
        if (view == null) return;
        view.setOnTouchListener(bodyTapTouchListener(holder, true));
    }

    private View.OnTouchListener bodyTapTouchListener(
            final ItemViewHolder holder, final boolean collapseOnUp) {
        return new View.OnTouchListener() {
            @Override public boolean onTouch(View v, MotionEvent event) {
                switch (event.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        holder.bodyTapDownX = event.getX();
                        holder.bodyTapDownY = event.getY();
                        holder.bodyTapUpX = holder.bodyTapDownX;
                        holder.bodyTapUpY = holder.bodyTapDownY;
                        holder.bodyTapDownMs = event.getEventTime();
                        holder.bodyTapUpMs = holder.bodyTapDownMs;
                        holder.bodyTapHasDown = true;
                        holder.bodyTapHasUp = false;
                        holder.bodyTapInvalidated = false;
                        break;
                    case MotionEvent.ACTION_POINTER_DOWN:
                        // Multi-touch is never a body tap.
                        holder.bodyTapHasDown = false;
                        holder.bodyTapHasUp = false;
                        holder.bodyTapInvalidated = true;
                        break;
                    case MotionEvent.ACTION_MOVE:
                        // Max-excursion latch: a drag that wandered
                        // past slop is invalidated even if it ends
                        // back near the down point within timeout
                        // (endpoint-only checks miss that round trip).
                        if (holder.bodyTapHasDown
                                && !holder.bodyTapInvalidated) {
                            double dx = (double) event.getX() - holder.bodyTapDownX;
                            double dy = (double) event.getY() - holder.bodyTapDownY;
                            double slop = ViewConfiguration.get(v.getContext())
                                .getScaledTouchSlop();
                            if (dx * dx + dy * dy > slop * slop) {
                                holder.bodyTapInvalidated = true;
                            }
                        }
                        break;
                    case MotionEvent.ACTION_UP:
                        if (holder.bodyTapHasDown) {
                            holder.bodyTapUpX = event.getX();
                            holder.bodyTapUpY = event.getY();
                            holder.bodyTapUpMs = event.getEventTime();
                            // Every up ends the in-flight record,
                            // tap or not; HasUp keeps the completed
                            // record for the click-path judgment.
                            holder.bodyTapHasDown = false;
                            holder.bodyTapHasUp = true;
                            if (collapseOnUp && !holder.bodyTapInvalidated
                                    && isRecordedBodyTap(holder)) {
                                holder.bodyTapHasUp = false;
                                // Pin the tapped item (its key derives
                                // from it): a holder recycled before
                                // this runs must not collapse its new
                                // item for the old gesture.
                                final TimelineReducer.Item tappedItem =
                                    holder.item;
                                v.post(new Runnable() {
                                    @Override public void run() {
                                        if (holder.item == tappedItem) {
                                            collapseExpandedBody(holder);
                                        }
                                    }
                                });
                            }
                        }
                        break;
                    case MotionEvent.ACTION_CANCEL:
                        // An ancestor scroll view intercepted the
                        // drag past touch slop: no click follows.
                        holder.bodyTapHasDown = false;
                        holder.bodyTapHasUp = false;
                        holder.bodyTapInvalidated = true;
                        break;
                    default:
                        break;
                }
                return false;
            }
        };
    }

    /** Recorded-gesture check against framework slop/timeout. */
    private boolean isRecordedBodyTap(ItemViewHolder holder) {
        ViewConfiguration config = ViewConfiguration.get(this);
        return BodyTap.isTap(holder.bodyTapDownX, holder.bodyTapDownY,
            holder.bodyTapUpX, holder.bodyTapUpY,
            holder.bodyTapUpMs - holder.bodyTapDownMs,
            config.getScaledTouchSlop(), config.getLongPressTimeout());
    }

    /**
     * Click-path tap check: a recorded touch gesture must pass
     * {@link BodyTap#isTap} (and is consumed either way); a click
     * with no touch record (accessibility / keyboard activation)
     * is trusted, because framework click dispatch already
     * classified it as an activation of this clickable view.
     */
    private boolean bodyClickIsTap(ItemViewHolder holder) {
        if (holder.bodyTapInvalidated) {
            holder.bodyTapInvalidated = false;
            holder.bodyTapHasUp = false;
            return false;
        }
        if (!holder.bodyTapHasUp) return true;
        boolean tap = isRecordedBodyTap(holder);
        holder.bodyTapHasUp = false;
        return tap;
    }

    /**
     * Body-tap collapse (#30): the expanded write/task body
     * collapses through the same expanded latch and instant
     * visibility flip as the summary-row tap (no render, no
     * scroll; BottomStick owns following). Guarded by the
     * summary tap's own rules, so a failed write/task, a running
     * write or a non-toggleable item can never be hidden from
     * the body either; a collapsed body is GONE and untappable,
     * so a body tap can only collapse, never expand.
     */
    private void collapseExpandedBody(ItemViewHolder holder) {
        TimelineReducer.Item current = holder.item;
        if (current == null) return;
        boolean taskItem = TaskCard.isTask(current);
        boolean toolItem = ToolCollapse.collapsesByDefault(current);
        String key = actionRowKey(current);
        Set<String> latch = taskItem ? mExpandedTasks
            : (toolItem ? mExpandedTools : mExpandedWrites);
        boolean manuallyExpanded = latch.contains(key);
        boolean currentlyExpanded = taskItem
            ? TaskCard.isExpanded(current, manuallyExpanded)
            : (toolItem
                ? ToolCollapse.isExpanded(current, manuallyExpanded)
                : WriteCollapse.isExpanded(current, manuallyExpanded));
        if (!BodyTap.collapsesOnBodyTap(current, currentlyExpanded)) return;
        BodyTap.toggle(latch, key);
        if (taskItem) {
            applyTaskExpandedVisibility(holder, current, false);
            UiIcons.setExpanded(holder.taskChevronView, false);
        } else if (toolItem) {
            applyToolExpandedVisibility(holder, current, false);
            UiIcons.setExpanded(holder.toolChevronView, false);
        } else {
            applyToolDiffVisibility(holder, current, false);
            UiIcons.setExpanded(holder.chevronView, false);
        }
    }

    /** Renders expanded subagent-task output through the pooled
     *  markdown column (same segment reconciliation as agent rows);
     *  unchanged text skips the rebuild, collapsed binds never
     *  parse. A holder changing items clears the pooled children. */
    private void bindTaskMarkdown(ItemViewHolder holder,
                                  TimelineReducer.Item item, String text) {
        if (holder.markdownOwner != item) {
            holder.markdownOwner = item;
            if (holder.markdownView != null) {
                holder.markdownView.removeAllViews();
            }
            holder.markdownChildren.clear();
            holder.markdownSegments = null;
            holder.markdownText = null;
        }
        if (holder.markdownText != null
                && (text == holder.markdownText
                    || text.contentEquals(holder.markdownText))) {
            return;
        }
        List<MarkdownParser.Segment> segments = MarkdownParser.parse(text);
        // Expanded subagent output is a toggleable body (#30).
        renderMarkdownSegments(holder, segments, true);
        holder.markdownText = text;
        holder.markdownSegments = segments;
    }

    /** Collapsed task-card chrome (#35): the one-line summary row
     *  replaces the title/elapsed lines (its detail carries live
     *  elapsed or frozen duration). Called from bind and from the
     *  elapsed ticker, which owns re-hiding elapsedView too. */
    private void bindTaskChrome(ItemViewHolder holder,
                                TimelineReducer.Item item, long nowMs) {
        holder.titleView.setVisibility(View.GONE);
        holder.elapsedView.setVisibility(View.GONE);
        bindTaskSummary(holder, item, nowMs);
    }

    /** Task summary label (#35): task label in ink, muted
     *  status/duration after it. Rebuilt only when the plain
     *  summary changed (a running card's duration changes it once
     *  per ticker second); the content description names the state
     *  and the tap action for accessibility. */
    private void bindTaskSummary(ItemViewHolder holder,
                                 TimelineReducer.Item item, long nowMs) {
        TaskCard.Summary summary = TaskCard.summary(item, nowMs);
        String plain = summary.detail.isEmpty() ? summary.label
            : summary.label + " \u00b7 " + summary.detail;
        if (holder.taskSummaryText == null
                || !plain.equals(holder.taskSummaryText)) {
            SpannableStringBuilder sb = new SpannableStringBuilder(summary.label);
            if (!summary.detail.isEmpty()) {
                int start = sb.length();
                sb.append(" \u00b7 ").append(summary.detail);
                sb.setSpan(new ForegroundColorSpan(mMuteColor), start, sb.length(),
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
            holder.taskLabelView.setText(sb);
            holder.taskSummaryText = plain;
        }
        boolean expanded = TaskCard.isExpanded(item,
            mExpandedTasks.contains(actionRowKey(item)));
        UiIcons.setExpanded(holder.taskChevronView, expanded);
        String description = plain + (expanded
            ? ". Expanded. Tap to collapse." : ". Tap to expand.");
        CharSequence currentDescription =
            holder.taskSummaryRow.getContentDescription();
        if (currentDescription == null
                || !description.contentEquals(currentDescription)) {
            holder.taskSummaryRow.setContentDescription(description);
        }
    }

    /** Collapsed generic-tool chrome: the one-line summary row
     *  replaces title/elapsed; called from bind and the elapsed
     *  ticker. */
    private void bindToolChrome(ItemViewHolder holder,
                                TimelineReducer.Item item, long nowMs) {
        holder.titleView.setVisibility(View.GONE);
        holder.elapsedView.setVisibility(View.GONE);
        bindToolSummary(holder, item, nowMs);
    }

    /** Generic tool summary label: tool label in ink, muted status/
     *  duration after it. Rebuilt only when the plain summary
     *  changed; the content description names state and tap action. */
    private void bindToolSummary(ItemViewHolder holder,
                                 TimelineReducer.Item item, long nowMs) {
        ToolCollapse.Summary summary = ToolCollapse.summary(item, nowMs);
        String plain = summary.detail.isEmpty() ? summary.label
            : summary.label + " \u00b7 " + summary.detail;
        if (holder.toolSummaryText == null
                || !plain.equals(holder.toolSummaryText)) {
            SpannableStringBuilder sb = new SpannableStringBuilder(summary.label);
            if (!summary.detail.isEmpty()) {
                int start = sb.length();
                sb.append(" \u00b7 ").append(summary.detail);
                sb.setSpan(new ForegroundColorSpan(mMuteColor), start, sb.length(),
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
            holder.toolLabelView.setText(sb);
            holder.toolSummaryText = plain;
        }
        boolean expanded = ToolCollapse.isExpanded(item,
            mExpandedTools.contains(actionRowKey(item)));
        UiIcons.setExpanded(holder.toolChevronView, expanded);
        String description = plain + (expanded
            ? ". Expanded. Tap to collapse." : ". Tap to expand.");
        CharSequence currentDescription =
            holder.toolSummaryRow.getContentDescription();
        if (currentDescription == null
                || !description.contentEquals(currentDescription)) {
            holder.toolSummaryRow.setContentDescription(description);
        }
    }

    /** Expanded-body visibility for a generic tool card: plain body
     *  and mono detail follow the expanded state; subagent markdown
     *  stays hidden. Shared by bind, summary tap and body tap. */
    private void applyToolExpandedVisibility(ItemViewHolder holder,
                                             TimelineReducer.Item item,
                                             boolean expanded) {
        if (holder.markdownView != null) {
            holder.markdownView.setVisibility(View.GONE);
        }
        // Body/detail/diff visibility is shared with the write path
        // (#34) so a diff on a generic tool card renders the same way.
        applyToolDiffVisibility(holder, item, expanded);
    }

    /** Elapsed label for a tool row: ticking while pending/running,
     *  frozen at its final duration afterwards; hidden when untimed. */
    private void bindElapsed(TextView elapsedView, TimelineReducer.Item item, long nowMs) {
        boolean timed = item.hasDuration()
            && (item.status == TimelineReducer.Status.PENDING
                || item.status == TimelineReducer.Status.RUNNING
                || item.status == TimelineReducer.Status.DONE
                || item.status == TimelineReducer.Status.FAILED);
        elapsedView.setVisibility(timed ? View.VISIBLE : View.GONE);
        if (timed) {
            setTextIfChanged(elapsedView,
                TimelineReducer.formatDuration(item.durationMs(nowMs)));
        }
    }

    /** Mockup dot classes: done/bad filled, part half-clay for pending,
     *  now = running (breathing leaf), stopped = hollow clay after Stop. */
    private StepDotView.State dotStateFor(TimelineReducer.Status status) {
        if (status == null) return StepDotView.State.BASE;
        switch (status) {
            case DONE:
                return StepDotView.State.DONE;
            case FAILED:
                return StepDotView.State.FAILED;
            case RUNNING:
                return mStopped ? StepDotView.State.STOPPED : StepDotView.State.NOW;
            case PENDING:
                return StepDotView.State.PART;
            default:
                return StepDotView.State.BASE;
        }
    }

    private String actionRowKey(TimelineReducer.Item item) {
        if (item.id != null && !item.id.isEmpty()) return item.id;
        return "tool-" + System.identityHashCode(item);
    }

    /** Live-step actions (mockup .acts): background collapses the row
     *  locally with toast feedback; Stop cancels the prompt (dot, title
     *  and status flip via {@link #requestStop()}). */
    private View buildActionRow(final TimelineReducer.Item item) {
        LinearLayout acts = new LinearLayout(this);
        acts.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams actsParams = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        actsParams.setMargins(0, dp(10), 0, 0);
        acts.setLayoutParams(actsParams);

        TextView background = makeText("Run in background", 14f, mInkColor);
        styleActionPill(background);
        LinearLayout.LayoutParams bgParams = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        bgParams.setMargins(0, 0, dp(8), 0);
        background.setLayoutParams(bgParams);
        background.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                mHiddenActionRows.add(actionRowKey(item));
                View acts = (View) v.getParent();
                if (acts != null) acts.setVisibility(View.GONE);
                showToast("Moved to background");
            }
        });
        acts.addView(background);

        TextView stop = makeText("Stop", 14f, mInkColor);
        styleActionPill(stop);
        stop.setLayoutParams(new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        stop.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                requestStop();
            }
        });
        acts.addView(stop);
        return acts;
    }

    private void styleActionPill(TextView pill) {
        pill.setGravity(Gravity.CENTER);
        pill.setMinimumHeight(dp(44));
        pill.setPadding(dp(16), 0, dp(16), 0);
        pill.setBackground(pillDrawable());
        pill.setClickable(true);
        pill.setFocusable(true);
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

    /** Re-presents backend-held permission snapshots (requests that
     *  arrived while this screen was paused, or for a just-loaded
     *  session). Idempotent per requestId via {@link PendingPermissions};
     *  foreign-session snapshots are dropped when the active id is known. */
    private void presentPendingPermissionSnapshots() {
        if (mService == null) return;
        List<JSONObject> snapshots = mService.getSamuraPendingPermissionSnapshots();
        if (snapshots == null) return;
        for (JSONObject snap : snapshots) {
            if (snap == null) continue;
            String requestId = snap.optString("requestId", "");
            if (requestId.isEmpty()) continue;
            String sessionId = snap.optString("sessionId", "");
            if (mActiveSessionId != null && !sessionId.isEmpty()
                    && !sessionId.equals(mActiveSessionId)) continue;
            try {
                JSONObject params = new JSONObject();
                params.put("sessionId", sessionId);
                JSONArray options = snap.optJSONArray("options");
                params.put("options", options == null ? new JSONArray() : options);
                JSONObject toolCall = snap.optJSONObject("toolCall");
                if (toolCall != null) params.put("toolCall", toolCall);
                JSONObject raw = new JSONObject();
                raw.put("params", params);
                addPermissionCard(requestId, params.optJSONArray("options"), raw);
            } catch (Exception ignored) {
            }
        }
    }

    private void addPermissionCard(String requestId, JSONArray options, JSONObject raw) {
        if (requestId == null) return;
        if (!mPermissionIds.admit(requestId)) return;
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
                button.setMinimumHeight(dp(44));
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
                        if (!mPermissionIds.claim(pending.requestId)) return;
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
        updatePermissionContainerVisibility();
    }

    private void removePermissionCard(PendingPermission pending) {
        mPendingPermissions.remove(pending);
        if (pending.cardView != null && pending.cardView.getParent() == mPermissionContainer) {
            mPermissionContainer.removeView(pending.cardView);
        }
        updatePermissionContainerVisibility();
    }

    private void clearPermissionCards() {
        mPermissionIds.clear();
        for (PendingPermission pending : mPendingPermissions) {
            if (pending.cardView != null
                    && pending.cardView.getParent() == mPermissionContainer) {
                mPermissionContainer.removeView(pending.cardView);
            }
        }
        mPendingPermissions.clear();
        updatePermissionContainerVisibility();
    }

    private void updatePermissionContainerVisibility() {
        if (mPermissionContainer == null) return;
        mPermissionContainer.setVisibility(
            mPendingPermissions.isEmpty() && mPendingElicitations.isEmpty()
                ? View.GONE : View.VISIBLE);
    }

    private void presentPendingElicitationSnapshots() {
        if (mService == null) return;
        List<JSONObject> snapshots = mService.getSamuraPendingElicitationSnapshots();
        if (snapshots == null) return;
        for (JSONObject snap : snapshots) {
            if (snap == null) continue;
            String requestId = snap.optString("requestId", "");
            if (requestId.isEmpty()) continue;
            String sessionId = snap.optString("sessionId", "");
            if (mActiveSessionId != null && !sessionId.isEmpty()
                    && !sessionId.equals(mActiveSessionId)) continue;
            try {
                JSONObject params = new JSONObject();
                params.put("sessionId", sessionId);
                String toolCallId = snap.optString("toolCallId", "");
                if (!toolCallId.isEmpty()) params.put("toolCallId", toolCallId);
                String message = snap.optString("message", "");
                if (!message.isEmpty()) params.put("message", message);
                JSONObject schema = snap.optJSONObject("requestedSchema");
                if (schema != null) params.put("requestedSchema", schema);
                JSONObject raw = new JSONObject();
                raw.put("params", params);
                addElicitationCard(requestId, raw);
            } catch (Exception ignored) {
            }
        }
    }

    private void addElicitationCard(final String requestId, JSONObject raw) {
        if (requestId == null) return;
        if (!mElicitationIds.admit(requestId)) return;
        JSONObject params = raw == null ? null : raw.optJSONObject("params");
        JSONObject schema = params == null ? null : params.optJSONObject("requestedSchema");
        String message = params == null ? "" : params.optString("message", "");
        if (message == null || message.trim().isEmpty()) message = "Question";
        final ElicitationForm.Form form = ElicitationForm.parse(schema);
        final ElicitationForm.Answer answer = new ElicitationForm.Answer();

        final PendingElicitation pending = new PendingElicitation(requestId);
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(ContextCompat.getDrawable(this, R.drawable.home_card_background));
        card.setPadding(dp(14), dp(14), dp(14), dp(14));
        LinearLayout.LayoutParams cardParams = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cardParams.setMargins(0, 0, 0, dp(10));
        card.setLayoutParams(cardParams);

        TextView titleView = makeText(message, 15f, mInkColor);
        titleView.setTypeface(MEDIUM);
        card.addView(titleView);

        if (form.isEmpty()) {
            TextView empty = makeText("No questions provided", 13.5f, mMuteColor);
            empty.setLayoutParams(marginParams(0, 8, 0, 0));
            card.addView(empty);
        } else {
            for (ElicitationForm.Field field : form.fields()) {
                card.addView(buildElicitationField(field, answer));
            }
        }

        final TextView errorView = makeText("", 12.5f, mBadColor);
        errorView.setVisibility(View.GONE);
        errorView.setLayoutParams(marginParams(0, 10, 0, 0));
        card.addView(errorView);

        LinearLayout buttonsRow = new LinearLayout(this);
        buttonsRow.setOrientation(LinearLayout.HORIZONTAL);
        buttonsRow.setLayoutParams(marginParams(0, 12, 0, 0));

        TextView cancelButton = makeText("Cancel", 14f, mInkColor);
        cancelButton.setTypeface(MEDIUM);
        cancelButton.setGravity(Gravity.CENTER);
        cancelButton.setMinimumHeight(dp(44));
        cancelButton.setBackground(pillDrawable());
        cancelButton.setClickable(true);
        cancelButton.setFocusable(true);
        LinearLayout.LayoutParams cancelParams = new LinearLayout.LayoutParams(0,
            ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        cancelParams.setMargins(dp(4), 0, dp(4), 0);
        cancelButton.setLayoutParams(cancelParams);
        cancelButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (pending.answered) return;
                pending.answered = true;
                if (!mElicitationIds.claim(pending.requestId)) return;
                removeElicitationCard(pending);
                if (mService != null) {
                    mService.samuraAnswerElicitation(pending.requestId, false, null);
                }
            }
        });
        buttonsRow.addView(cancelButton);

        TextView answerButton = makeText("Answer", 14f, mInkColor);
        answerButton.setTypeface(MEDIUM);
        answerButton.setGravity(Gravity.CENTER);
        answerButton.setMinimumHeight(dp(44));
        answerButton.setBackground(pillDrawable());
        answerButton.setClickable(true);
        answerButton.setFocusable(true);
        LinearLayout.LayoutParams answerParams = new LinearLayout.LayoutParams(0,
            ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        answerParams.setMargins(dp(4), 0, dp(4), 0);
        answerButton.setLayoutParams(answerParams);
        answerButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (pending.answered) return;
                String error = ElicitationForm.validationError(form, answer);
                if (error != null) {
                    errorView.setText(error);
                    errorView.setVisibility(View.VISIBLE);
                    return;
                }
                JSONObject content = ElicitationForm.toContent(form, answer);
                pending.answered = true;
                if (!mElicitationIds.claim(pending.requestId)) return;
                removeElicitationCard(pending);
                if (mService != null) {
                    mService.samuraAnswerElicitation(pending.requestId, true, content);
                }
            }
        });
        buttonsRow.addView(answerButton);
        card.addView(buttonsRow);

        pending.cardView = card;
        mPendingElicitations.add(pending);
        mPermissionContainer.addView(card);
        updatePermissionContainerVisibility();
    }

    private void removeElicitationCard(PendingElicitation pending) {
        mPendingElicitations.remove(pending);
        if (pending.cardView != null
                && pending.cardView.getParent() == mPermissionContainer) {
            mPermissionContainer.removeView(pending.cardView);
        }
        updatePermissionContainerVisibility();
    }

    private void clearElicitationCards() {
        mElicitationIds.clear();
        for (PendingElicitation pending : mPendingElicitations) {
            if (pending.cardView != null
                    && pending.cardView.getParent() == mPermissionContainer) {
                mPermissionContainer.removeView(pending.cardView);
            }
        }
        mPendingElicitations.clear();
        updatePermissionContainerVisibility();
    }

    private LinearLayout.LayoutParams marginParams(int left, int top, int right, int bottom) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.setMargins(dp(left), dp(top), dp(right), dp(bottom));
        return params;
    }

    private Drawable selectableRowDrawable(boolean selected) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setShape(GradientDrawable.RECTANGLE);
        drawable.setCornerRadius(dp(12));
        drawable.setColor(selected ? mLeafColor : mBgColor);
        drawable.setStroke(dp(1), selected ? mLeafColor : mLineColor);
        return drawable;
    }

    private void styleElicitationOption(ElicitationOptionRow row, boolean selected) {
        row.row.setBackground(selectableRowDrawable(selected));
        row.title.setTextColor(selected ? mBgColor : mInkColor);
        if (row.description != null) {
            row.description.setTextColor(selected ? mBgColor : mMuteColor);
        }
    }

    private EditText makeElicitationInput(String hint, int inputType) {
        EditText input = new EditText(this);
        if (inputType != 0) input.setInputType(inputType);
        input.setSingleLine(true);
        input.setTextSize(14f);
        input.setHint(hint);
        input.setTextColor(mInkColor);
        input.setHintTextColor(mMuteColor);
        input.setBackground(ContextCompat.getDrawable(this,
            R.drawable.home_composer_background));
        input.setPadding(dp(12), dp(10), dp(12), dp(10));
        input.setMinimumHeight(dp(44));
        return input;
    }

    private LinearLayout buildElicitationField(final ElicitationForm.Field field,
                                               final ElicitationForm.Answer answer) {
        LinearLayout container = new LinearLayout(this);
        container.setOrientation(LinearLayout.VERTICAL);
        container.setLayoutParams(marginParams(0, 12, 0, 0));

        String title = field.title;
        if (field.required) title = title + " *";
        TextView titleView = makeText(title, 13.5f, mInkColor);
        titleView.setTypeface(MEDIUM);
        container.addView(titleView);

        if (field.description != null && !field.description.trim().isEmpty()) {
            TextView descView = makeText(field.description, 12f, mMuteColor);
            descView.setLayoutParams(marginParams(0, 2, 0, 0));
            container.addView(descView);
        }

        if (ElicitationForm.TYPE_SELECT.equals(field.type)) {
            final String[] selected = new String[] {null};
            final String[] initialCustom = new String[] {null};
            if (field.hasDefault && field.defaultValue != null) {
                String dv = String.valueOf(field.defaultValue);
                boolean matches = false;
                for (ElicitationForm.Option option : field.options) {
                    if (option.value.equals(dv)) { matches = true; break; }
                }
                if (matches) {
                    selected[0] = dv;
                    answer.setSelection(field.key, dv);
                } else if (field.custom) {
                    initialCustom[0] = dv;
                    answer.setCustom(field.key, dv);
                }
            }
            final List<ElicitationOptionRow> optionRows = new ArrayList<>();
            final Runnable refreshOptions = new Runnable() {
                @Override public void run() {
                    for (ElicitationOptionRow row : optionRows) {
                        styleElicitationOption(row, row.value.equals(selected[0]));
                    }
                }
            };
            final EditText customInput = field.custom
                    ? makeElicitationInput(field.customTitle, EditorInfo.TYPE_CLASS_TEXT)
                    : null;
            for (ElicitationForm.Option option : field.options) {
                LinearLayout row = new LinearLayout(this);
                row.setOrientation(LinearLayout.VERTICAL);
                row.setPadding(dp(12), dp(10), dp(12), dp(10));
                row.setMinimumHeight(dp(44));
                row.setClickable(true);
                row.setFocusable(true);
                row.setLayoutParams(marginParams(0, 6, 0, 0));
                TextView optionTitle = makeText(option.title, 13.5f, mInkColor);
                optionTitle.setTypeface(MEDIUM);
                row.addView(optionTitle);
                TextView optionDesc = null;
                if (option.description != null && !option.description.isEmpty()) {
                    optionDesc = makeText(option.description, 11.5f, mMuteColor);
                    row.addView(optionDesc);
                }
                final ElicitationOptionRow optRow =
                        new ElicitationOptionRow(option.value, row, optionTitle, optionDesc);
                optionRows.add(optRow);
                final String value = option.value;
                row.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        selected[0] = value;
                        answer.setSelection(field.key, value);
                        if (customInput != null) {
                            customInput.setText("");
                            answer.setCustom(field.key, "");
                        }
                        refreshOptions.run();
                    }
                });
                container.addView(row);
            }
            if (customInput != null) {
                if (initialCustom[0] != null) customInput.setText(initialCustom[0]);
                customInput.setLayoutParams(marginParams(0, 8, 0, 0));
                customInput.addTextChangedListener(new TextWatcher() {
                    @Override public void beforeTextChanged(CharSequence s, int start,
                                                            int count, int after) { }
                    @Override public void onTextChanged(CharSequence s, int start,
                                                        int before, int count) { }
                    @Override public void afterTextChanged(Editable s) {
                        String value = s == null ? "" : s.toString();
                        answer.setCustom(field.key, value);
                        if (!value.trim().isEmpty()) {
                            selected[0] = null;
                            answer.clearSelection(field.key);
                            refreshOptions.run();
                        }
                    }
                });
                container.addView(customInput);
            }
            refreshOptions.run();
        } else if (ElicitationForm.TYPE_MULTISELECT.equals(field.type)) {
            final Set<String> selectedValues = new LinkedHashSet<>();
            if (field.hasDefault && field.defaultValue instanceof List) {
                for (Object v : (List<?>) field.defaultValue) {
                    if (v != null) selectedValues.add(String.valueOf(v));
                }
                answer.setMulti(field.key, selectedValues);
            }
            final List<ElicitationOptionRow> optionRows = new ArrayList<>();
            final Runnable refreshOptions = new Runnable() {
                @Override public void run() {
                    for (ElicitationOptionRow row : optionRows) {
                        styleElicitationOption(row, selectedValues.contains(row.value));
                    }
                }
            };
            for (ElicitationForm.Option option : field.options) {
                LinearLayout row = new LinearLayout(this);
                row.setOrientation(LinearLayout.VERTICAL);
                row.setPadding(dp(12), dp(10), dp(12), dp(10));
                row.setMinimumHeight(dp(44));
                row.setClickable(true);
                row.setFocusable(true);
                row.setLayoutParams(marginParams(0, 6, 0, 0));
                TextView optionTitle = makeText(option.title, 13.5f, mInkColor);
                optionTitle.setTypeface(MEDIUM);
                row.addView(optionTitle);
                TextView optionDesc = null;
                if (option.description != null && !option.description.isEmpty()) {
                    optionDesc = makeText(option.description, 11.5f, mMuteColor);
                    row.addView(optionDesc);
                }
                final ElicitationOptionRow optRow =
                        new ElicitationOptionRow(option.value, row, optionTitle, optionDesc);
                optionRows.add(optRow);
                final String value = option.value;
                row.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        if (!selectedValues.remove(value)) selectedValues.add(value);
                        answer.setMulti(field.key, selectedValues);
                        refreshOptions.run();
                    }
                });
                container.addView(row);
            }
            if (field.custom) {
                EditText customInput =
                        makeElicitationInput(field.customTitle, EditorInfo.TYPE_CLASS_TEXT);
                customInput.setLayoutParams(marginParams(0, 8, 0, 0));
                customInput.addTextChangedListener(new TextWatcher() {
                    @Override public void beforeTextChanged(CharSequence s, int start,
                                                            int count, int after) { }
                    @Override public void onTextChanged(CharSequence s, int start,
                                                        int before, int count) { }
                    @Override public void afterTextChanged(Editable s) {
                        answer.setCustom(field.key,
                                s == null ? "" : s.toString());
                    }
                });
                container.addView(customInput);
            }
            refreshOptions.run();
        } else if (ElicitationForm.TYPE_BOOLEAN.equals(field.type)) {
            final Boolean[] current = new Boolean[] {null};
            if (field.hasDefault && field.defaultValue instanceof Boolean) {
                current[0] = (Boolean) field.defaultValue;
                answer.setBoolean(field.key, current[0].booleanValue());
            }
            LinearLayout boolRow = new LinearLayout(this);
            boolRow.setOrientation(LinearLayout.HORIZONTAL);
            boolRow.setLayoutParams(marginParams(0, 6, 0, 0));
            final TextView yes = makeText("Yes", 13.5f, mInkColor);
            final TextView no = makeText("No", 13.5f, mInkColor);
            final Runnable refreshBool = new Runnable() {
                @Override public void run() {
                    styleBoolOption(yes, current[0] != null && current[0].booleanValue());
                    styleBoolOption(no, current[0] != null && !current[0].booleanValue());
                }
            };
            styleBoolButton(yes);
            styleBoolButton(no);
            LinearLayout.LayoutParams yesParams = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            yesParams.setMargins(dp(4), 0, dp(4), 0);
            yes.setLayoutParams(yesParams);
            LinearLayout.LayoutParams noParams = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            noParams.setMargins(dp(4), 0, dp(4), 0);
            no.setLayoutParams(noParams);
            yes.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    current[0] = Boolean.TRUE;
                    answer.setBoolean(field.key, true);
                    refreshBool.run();
                }
            });
            no.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    current[0] = Boolean.FALSE;
                    answer.setBoolean(field.key, false);
                    refreshBool.run();
                }
            });
            boolRow.addView(yes);
            boolRow.addView(no);
            container.addView(boolRow);
            refreshBool.run();
        } else if (ElicitationForm.TYPE_NUMBER.equals(field.type)) {
            int inputType = EditorInfo.TYPE_CLASS_NUMBER
                    | EditorInfo.TYPE_NUMBER_FLAG_SIGNED;
            if (!field.integer) inputType |= EditorInfo.TYPE_NUMBER_FLAG_DECIMAL;
            final EditText input = makeElicitationInput("Number", inputType);
            if (field.hasDefault && field.defaultValue != null) {
                String dv = String.valueOf(field.defaultValue);
                input.setText(dv);
                answer.setText(field.key, dv);
            }
            input.setLayoutParams(marginParams(0, 6, 0, 0));
            input.addTextChangedListener(new TextWatcher() {
                @Override public void beforeTextChanged(CharSequence s, int start,
                                                        int count, int after) { }
                @Override public void onTextChanged(CharSequence s, int start,
                                                    int before, int count) { }
                @Override public void afterTextChanged(Editable s) {
                    answer.setText(field.key, s == null ? "" : s.toString());
                }
            });
            container.addView(input);
        } else {
            final EditText input = makeElicitationInput("Type your answer",
                    EditorInfo.TYPE_CLASS_TEXT);
            if (field.hasDefault && field.defaultValue != null) {
                String dv = String.valueOf(field.defaultValue);
                input.setText(dv);
                answer.setText(field.key, dv);
            }
            input.setLayoutParams(marginParams(0, 6, 0, 0));
            input.addTextChangedListener(new TextWatcher() {
                @Override public void beforeTextChanged(CharSequence s, int start,
                                                        int count, int after) { }
                @Override public void onTextChanged(CharSequence s, int start,
                                                    int before, int count) { }
                @Override public void afterTextChanged(Editable s) {
                    answer.setText(field.key, s == null ? "" : s.toString());
                }
            });
            container.addView(input);
        }
        return container;
    }

    private void styleBoolButton(TextView button) {
        button.setTypeface(MEDIUM);
        button.setGravity(Gravity.CENTER);
        button.setMinimumHeight(dp(44));
        button.setClickable(true);
        button.setFocusable(true);
    }

    private void styleBoolOption(TextView button, boolean selected) {
        button.setBackground(selectableRowDrawable(selected));
        button.setTextColor(selected ? mBgColor : mInkColor);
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
        refreshActiveProjectFromService();
        final BottomSheetDialog dialog = new BottomSheetDialog(this);
        mSessionsDialog = dialog;
        dialog.setOnDismissListener(new DialogInterface.OnDismissListener() {
            @Override public void onDismiss(DialogInterface dismissed) {
                if (mSessionsDialog == dialog) {
                    mSessionsDialog = null;
                    mSessionsRows = null;
                    mProjectRows = null;
                    mOpenProjectSwipe = null;
                }
            }
        });
        showSessionsSheetContent(dialog);
        dialog.show();
        configureSessionsSheetBehavior(dialog);
        // Refresh on open: the rows above are the cached snapshot;
        // onAgentSessionsRefreshed rebuilds them once the agent's
        // current list (with titles) lands.
        mService.samuraRefreshSessions();
    }

    /** Builds the sessions-sheet content into the dialog (#26 added
     *  the grant manager, which reuses the whole sheet as its host so
     *  row rebuilds stay consistent). The caller owns show/behavior/
     *  dismiss wiring, except the refresh-on-open which only the
     *  primary open should trigger. */
    private void showSessionsSheetContent(final BottomSheetDialog dialog) {
        dialog.setOnDismissListener(new DialogInterface.OnDismissListener() {
            @Override public void onDismiss(DialogInterface dismissed) {
                if (mSessionsDialog == dialog) {
                    mSessionsDialog = null;
                    mSessionsRows = null;
                    mProjectRows = null;
                    mOpenProjectSwipe = null;
                }
            }
        });
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(18), dp(22), dp(18), dp(18));

        TextView heading = makeText(getString(R.string.home_sessions_title), 17f, mInkColor);
        heading.setTypeface(Typeface.DEFAULT_BOLD);
        LinearLayout.LayoutParams headingParams = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        headingParams.setMargins(0, 0, 0, dp(10));
        heading.setLayoutParams(headingParams);
        content.addView(heading);

        // Rows live in their own container so a refresh/delete
        // callback can rebuild them in place while the sheet stays
        // open (see rebuildSessionsRows).
        LinearLayout rows = new LinearLayout(this);
        rows.setOrientation(LinearLayout.VERTICAL);
        rows.setLayoutParams(new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        mSessionsRows = rows;
        fillSessionsRows(rows, dialog);
        content.addView(rows);

        TextView projectLabel = makeText("Project for new sessions", 13f, mMuteColor);
        LinearLayout.LayoutParams projectLabelParams = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        projectLabelParams.setMargins(0, dp(14), 0, dp(6));
        projectLabel.setLayoutParams(projectLabelParams);
        content.addView(projectLabel);

        LinearLayout projectRows = new LinearLayout(this);
        projectRows.setOrientation(LinearLayout.VERTICAL);
        projectRows.setLayoutParams(new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        mProjectRows = projectRows;
        fillProjectRows(projectRows);
        content.addView(projectRows);

        TextView newButton = makeText(getString(R.string.home_new_session), 15f, mBgColor);
        newButton.setTypeface(MEDIUM);
        newButton.setGravity(Gravity.CENTER);
        newButton.setMinimumHeight(dp(44));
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

        ScrollView scrollView = new ScrollView(this);
        // Bounded scroll viewport (#38): previously the ScrollView had
        // no height at all, so it measured as tall as the whole content
        // LinearLayout -- with a long list there was no bounded viewport
        // smaller than the content for drags to scroll, and the sheet's
        // default draggable behavior consumed the drag as a sheet drag
        // (collapse/dismiss) instead. Measure the content once and cap
        // the viewport at min(content, 85% of screen): short lists open
        // as compact sheets with New session visible, long lists open
        // expanded at max height and scroll inside the viewport. The
        // height is fixed at open, so a later row rebuild (refresh /
        // delete) never resizes the sheet under the user's finger.
        content.setLayoutParams(new ScrollView.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT));
        int screenWidthPx = getResources().getDisplayMetrics().widthPixels;
        int screenHeightPx = getResources().getDisplayMetrics().heightPixels;
        content.measure(
            View.MeasureSpec.makeMeasureSpec(screenWidthPx,
                View.MeasureSpec.AT_MOST),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        int scrollHeightPx = SessionsSheetSizing.boundedHeightPx(
            content.getMeasuredHeight(), screenHeightPx);
        scrollView.setLayoutParams(new ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, scrollHeightPx));
        scrollView.setNestedScrollingEnabled(true);
        scrollView.addView(content);
        dialog.setContentView(scrollView);
        styleSheet(dialog);
    }

    /**
     * Sessions-sheet behavior (#38): fit-to-contents, opened expanded,
     * draggable left at the Material default (true). Previously the
     * sheet had no explicit state/peek/fitToContents and its ScrollView
     * viewport was unbounded (as tall as the whole content), so nested
     * scrolling had no reliably scrollable child and BottomSheetBehavior
     * treated vertical drags inside the list as sheet drags --
     * collapsing or dismissing the sheet mid-scroll. With the bounded
     * viewport (see {@link #showSessionsSheet}), the ScrollView is a
     * real nested-scrolling child smaller than its content when the
     * list is long, so list scrolling wins mid-list in both directions;
     * the sheet drag only takes over for overscroll the list cannot
     * consume, preserving handle-drag dismissal past the dismiss
     * threshold. Dismissal also remains via scrim tap and back
     * (BottomSheetDialog defaults, untouched). Applied post-show (the
     * design_bottom_sheet container only exists once the dialog is
     * showing, same as {@link #applySheetStyle}); sessions sheet only
     * -- the context and config-picker sheets keep their default
     * behavior.
     */
    private void configureSessionsSheetBehavior(final BottomSheetDialog dialog) {
        View sheet = dialog.findViewById(
            com.google.android.material.R.id.design_bottom_sheet);
        if (sheet == null) {
            if (dialog.getWindow() != null) {
                dialog.getWindow().getDecorView().post(new Runnable() {
                    @Override public void run() {
                        View lateSheet = dialog.findViewById(
                            com.google.android.material.R.id.design_bottom_sheet);
                        if (lateSheet != null) {
                            applySessionsSheetBehavior(lateSheet);
                        }
                    }
                });
            }
            return;
        }
        applySessionsSheetBehavior(sheet);
    }

    private void applySessionsSheetBehavior(View sheet) {
        BottomSheetBehavior<View> behavior = BottomSheetBehavior.from(sheet);
        behavior.setFitToContents(true);
        behavior.setSkipCollapsed(true);
        behavior.setState(BottomSheetBehavior.STATE_EXPANDED);
    }

    /**
     * Project rows for the sessions sheet (#31): Home plus the project
     * directories under the app-home projects root, leaf-dotted at the
     * active project. Tapping a row persists it as the active project
     * for new sessions; the sheet stays open. An unselectable tap (the
     * directory vanished since the sheet opened) leaves the current
     * selection untouched and says so, rather than wiping a valid pick.
     */
    private void fillProjectRows(LinearLayout container) {
        container.removeAllViews();
        if (mActiveProjectNotice != null) {
            TextView notice = makeText(mActiveProjectNotice, 12f, mMuteColor);
            LinearLayout.LayoutParams noticeParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            noticeParams.setMargins(0, 0, 0, dp(4));
            notice.setLayoutParams(noticeParams);
            container.addView(notice);
        }
        if (mService == null) return;
        List<Projects.Entry> entries = mService.getSamuraProjects();
        final String activePath = mService.getSamuraActiveProjectPath();
        final File homeDir = new File(TermuxConstants.TERMUX_HOME_DIR_PATH);
        for (final Projects.Entry entry : entries) {
            final boolean active = entry.home
                    ? (activePath == null || activePath.isEmpty()
                            || Projects.isHome(activePath, homeDir))
                    : entry.path.equals(activePath);
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setMinimumHeight(dp(58));
            row.setPadding(dp(12), dp(8), dp(12), dp(8));
            row.setClickable(true);
            row.setFocusable(true);
            // Swipe-reveal rows carry an opaque foreground background so
            // the actions behind stay hidden while the row is closed
            // (#34). Home keeps the plain row (no actions offered).
            row.setBackground(active
                    ? ContextCompat.getDrawable(
                            this, R.drawable.home_raised_radius16)
                    : new ColorDrawable(mBgColor));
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
            texts.addView(makeText(entry.name, 15f, mInkColor));
            texts.addView(makeText(entry.path, 12f, mMuteColor));
            row.addView(texts);

            row.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    if (mService == null) return;
                    if (mService.samuraSetActiveProject(entry.path)) {
                        // Discard a fallback notice that was raised before
                        // this selection: the user just fixed the cause.
                        mService.takeSamuraProjectNotice();
                        mActiveProjectNotice = null;
                        refreshActiveProjectFromService();
                        if (mProjectRows != null) fillProjectRows(mProjectRows);
                        showToast("Project: " + Projects.shortName(
                                entry.path, TermuxConstants.TERMUX_HOME_DIR_PATH));
                    } else {
                        // The row died between open and tap: keep the
                        // previous selection and rebuild (the stale row
                        // drops out) instead of claiming success.
                        showToast("Project unavailable");
                        if (mProjectRows != null) fillProjectRows(mProjectRows);
                    }
                }
            });
            if (entry.home) {
                // Home is never renamed or deleted: plain row.
                container.addView(row);
            } else {
                container.addView(buildSwipeRevealRow(container, row, entry));
            }
        }

        // #32: create affordance — same flow, sandboxed to app home.
        TextView newProject = makeText("New project", 14f, mMuteColor);
        UiIcons.attachLeading(newProject, R.drawable.ic_plus, mMuteColor, 10);
        newProject.setGravity(Gravity.CENTER_VERTICAL);
        newProject.setMinimumHeight(dp(58));
        newProject.setPadding(dp(32), dp(8), dp(12), dp(8));
        newProject.setClickable(true);
        newProject.setFocusable(true);
        newProject.setContentDescription("Create a new project directory");
        newProject.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                showNewProjectSheet();
            }
        });
        container.addView(newProject);
    }

    /** Swipe-reveal wrapper for a project row (#34): Rename/Delete actions
     *  sit behind the row; a horizontal drag past half the reveal width
     *  latches open, releasing below springs back. Only one row stays
     *  open at a time; a tap on an open foreground closes it and
     *  consumes. Non-swipe taps fall through to the row's own click
     *  (set active project). */
    private View buildSwipeRevealRow(final ViewGroup container, final LinearLayout row,
            final Projects.Entry entry) {
        final int revealWidth = dp(56) * 2;
        FrameLayout wrap = new FrameLayout(this);
        wrap.setLayoutParams(new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        actions.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        actions.setMinimumHeight(dp(58));
        actions.setBackground(ContextCompat.getDrawable(this,
            R.drawable.home_raised_radius16));
        TextView renameButton = makeText("Rename", 13f, mInkColor);
        renameButton.setTypeface(MEDIUM);
        renameButton.setGravity(Gravity.CENTER);
        renameButton.setMinimumWidth(dp(56));
        renameButton.setMinimumHeight(dp(44));
        renameButton.setClickable(true);
        renameButton.setFocusable(true);
        renameButton.setContentDescription("Rename project " + entry.name);
        renameButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                showRenameProjectSheet(entry.path, entry.name);
            }
        });
        actions.addView(renameButton);
        TextView deleteButton = makeText("Delete", 13f, mBadColor);
        deleteButton.setTypeface(MEDIUM);
        deleteButton.setGravity(Gravity.CENTER);
        deleteButton.setMinimumWidth(dp(56));
        deleteButton.setMinimumHeight(dp(44));
        deleteButton.setClickable(true);
        deleteButton.setFocusable(true);
        deleteButton.setContentDescription("Delete project " + entry.name);
        deleteButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                showDeleteProjectSheet(entry.path, entry.name);
            }
        });
        actions.addView(deleteButton);
        wrap.addView(actions, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT));

        final float slop = ViewConfiguration.get(this).getScaledTouchSlop();
        row.setOnTouchListener(new View.OnTouchListener() {
            private float downX;
            private float downY;
            private boolean swiping;
            private boolean wasOpen;

            @Override public boolean onTouch(View v, MotionEvent event) {
                switch (event.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        downX = event.getRawX();
                        downY = event.getRawY();
                        wasOpen = mOpenProjectSwipe == v;
                        swiping = false;
                        return false;
                    case MotionEvent.ACTION_MOVE:
                        if (!swiping) {
                            // A vertical gesture belongs to the sheet's
                            // scroll; wait for horizontal intent past the
                            // slop before revealing.
                            if (Math.abs(event.getRawY() - downY) > slop) return false;
                            if (event.getRawX() - downX <= slop) return false;
                            swiping = true;
                            closeOpenSwipeRow(v);
                            container.requestDisallowInterceptTouchEvent(true);
                        }
                        float dxTotal = event.getRawX() - downX
                                + (wasOpen ? revealWidth : 0);
                        v.setTranslationX(ProjectRowSwipe.clampDx(dxTotal, revealWidth));
                        return true;
                    case MotionEvent.ACTION_UP:
                        if (!swiping) {
                            if (wasOpen) {
                                animateSwipeRow(v, 0);
                                mOpenProjectSwipe = null;
                                return true;
                            }
                            return false; // let the row click fire
                        }
                        if (ProjectRowSwipe.shouldOpen(
                                v.getTranslationX(), revealWidth)) {
                            animateSwipeRow(v, revealWidth);
                            mOpenProjectSwipe = v;
                        } else {
                            animateSwipeRow(v, 0);
                            if (mOpenProjectSwipe == v) mOpenProjectSwipe = null;
                        }
                        return true;
                    case MotionEvent.ACTION_CANCEL:
                        if (swiping) {
                            animateSwipeRow(v, 0);
                            if (mOpenProjectSwipe == v) mOpenProjectSwipe = null;
                            return true;
                        }
                        return false;
                    default:
                        return false;
                }
            }
        });
        wrap.addView(row);
        return wrap;
    }

    private void closeOpenSwipeRow(View exclude) {
        if (mOpenProjectSwipe != null && mOpenProjectSwipe != exclude) {
            animateSwipeRow(mOpenProjectSwipe, 0);
            mOpenProjectSwipe = null;
        }
    }

    private void animateSwipeRow(View row, float x) {
        row.animate().translationX(x).setDuration(120).start();
    }

    /** Name sheet for creating a project directory (#32): validates
     *  readably, refuses duplicates (no overwrite), and on success makes
     *  the new project active so the existing New-session button hosts a
     *  session there in the same flow. */
    private void showNewProjectSheet() {
        if (mService == null) return;
        final BottomSheetDialog dialog = new BottomSheetDialog(this);
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(18), dp(22), dp(18), dp(18));

        TextView heading = makeText("New project", 17f, mInkColor);
        heading.setTypeface(Typeface.DEFAULT_BOLD);
        LinearLayout.LayoutParams headingParams = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        headingParams.setMargins(0, 0, 0, dp(10));
        heading.setLayoutParams(headingParams);
        content.addView(heading);

        final EditText nameInput = new EditText(this);
        nameInput.setSingleLine();
        nameInput.setHint("Project name");
        nameInput.setTextColor(mInkColor);
        nameInput.setHintTextColor(mMuteColor);
        nameInput.setBackground(ContextCompat.getDrawable(this,
            R.drawable.home_composer_background));
        nameInput.setPadding(dp(12), dp(10), dp(12), dp(10));
        content.addView(nameInput);

        TextView createButton = makeText("Create project", 15f, mBgColor);
        createButton.setTypeface(MEDIUM);
        createButton.setGravity(Gravity.CENTER);
        createButton.setMinimumHeight(dp(44));
        createButton.setPadding(dp(16), dp(10), dp(16), dp(10));
        createButton.setBackground(ContextCompat.getDrawable(this,
            R.drawable.home_send_background));
        createButton.setClickable(true);
        createButton.setFocusable(true);
        LinearLayout.LayoutParams createParams = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        createParams.setMargins(0, dp(14), 0, 0);
        createButton.setLayoutParams(createParams);
        createButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (mService == null) return;
                String name = nameInput.getText() == null
                        ? "" : nameInput.getText().toString();
                String trimmed = name.trim();
                boolean duplicate = false;
                for (Projects.Entry entry : mService.getSamuraProjects()) {
                    if (entry.name.equals(trimmed)) duplicate = true;
                }
                if (mService.samuraCreateProject(name)) {
                    dialog.dismiss();
                    refreshActiveProjectFromService();
                    if (mProjectRows != null) fillProjectRows(mProjectRows);
                    showToast("Project: " + Projects.shortName(mActiveProjectPath,
                            TermuxConstants.TERMUX_HOME_DIR_PATH));
                } else if (duplicate) {
                    showToast("Project already exists");
                } else {
                    showToast("Enter a project name");
                }
            }
        });
        content.addView(createButton);

        dialog.setContentView(content);
        styleSheet(dialog);
        if (dialog.getWindow() != null) {
            dialog.getWindow().setSoftInputMode(
                WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE);
        }
        dialog.show();
        nameInput.requestFocus();
    }

    /** Rename sheet (#34): same validation as create, resolved against
     *  the row's own path, with readable duplicate/vanished messages. */
    private void showRenameProjectSheet(final String path, final String currentName) {
        if (mService == null) return;
        final BottomSheetDialog dialog = new BottomSheetDialog(this);
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(18), dp(22), dp(18), dp(18));

        TextView heading = makeText("Rename project", 17f, mInkColor);
        heading.setTypeface(Typeface.DEFAULT_BOLD);
        LinearLayout.LayoutParams headingParams = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        headingParams.setMargins(0, 0, 0, dp(10));
        heading.setLayoutParams(headingParams);
        content.addView(heading);

        final EditText nameInput = new EditText(this);
        nameInput.setSingleLine();
        nameInput.setHint("Project name");
        nameInput.setText(currentName);
        nameInput.setTextColor(mInkColor);
        nameInput.setHintTextColor(mMuteColor);
        nameInput.setBackground(ContextCompat.getDrawable(this,
            R.drawable.home_composer_background));
        nameInput.setPadding(dp(12), dp(10), dp(12), dp(10));
        content.addView(nameInput);

        TextView renameButton = makeText("Rename", 15f, mBgColor);
        renameButton.setTypeface(MEDIUM);
        renameButton.setGravity(Gravity.CENTER);
        renameButton.setMinimumHeight(dp(44));
        renameButton.setPadding(dp(16), dp(10), dp(16), dp(10));
        renameButton.setBackground(ContextCompat.getDrawable(this,
            R.drawable.home_send_background));
        renameButton.setClickable(true);
        renameButton.setFocusable(true);
        LinearLayout.LayoutParams buttonParams = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        buttonParams.setMargins(0, dp(14), 0, 0);
        renameButton.setLayoutParams(buttonParams);
        renameButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (mService == null) return;
                String name = nameInput.getText() == null
                        ? "" : nameInput.getText().toString();
                String trimmed = name.trim();
                boolean duplicate = false;
                for (Projects.Entry entry : mService.getSamuraProjects()) {
                    if (entry.name.equals(trimmed)
                            && !entry.path.equals(path)) duplicate = true;
                }
                if (mService.samuraRenameProject(path, name)) {
                    dialog.dismiss();
                    refreshActiveProjectFromService();
                    if (mProjectRows != null) fillProjectRows(mProjectRows);
                    rebuildSessionsRows();
                    showToast("Project: " + Projects.shortName(mActiveProjectPath,
                            TermuxConstants.TERMUX_HOME_DIR_PATH));
                } else if (duplicate) {
                    showToast("Project already exists");
                } else if (!Projects.isValidName(name)) {
                    showToast("Enter a project name");
                } else {
                    showToast("Project unavailable");
                }
            }
        });
        content.addView(renameButton);

        dialog.setContentView(content);
        styleSheet(dialog);
        dialog.show();
        nameInput.requestFocus();
    }

    /** Delete confirmation sheet (#34): blocked (readably) while any
     *  session lives inside the project. */
    private void showDeleteProjectSheet(final String path, final String name) {
        if (mService == null) return;
        final BottomSheetDialog dialog = new BottomSheetDialog(this);
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(18), dp(22), dp(18), dp(18));

        TextView heading = makeText("Delete " + name + "?", 17f, mInkColor);
        heading.setTypeface(Typeface.DEFAULT_BOLD);
        LinearLayout.LayoutParams headingParams = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        headingParams.setMargins(0, 0, 0, dp(10));
        heading.setLayoutParams(headingParams);
        content.addView(heading);

        boolean blocked = ProjectActions.sessionsInside(mergedSessionRows(), path);
        if (blocked) {
            TextView note = makeText(
                    "Sessions still live in this project — delete them first.",
                    13f, mMuteColor);
            note.setPadding(0, 0, 0, dp(12));
            content.addView(note);
        } else {
            TextView note = makeText(
                    "This deletes the project directory and its files.",
                    13f, mMuteColor);
            note.setPadding(0, 0, 0, dp(12));
            content.addView(note);
        }

        TextView deleteButton = makeText(blocked ? "Delete (blocked)" : "Delete",
                15f, mBadColor);
        deleteButton.setTypeface(MEDIUM);
        deleteButton.setGravity(Gravity.CENTER);
        deleteButton.setMinimumHeight(dp(44));
        deleteButton.setPadding(dp(16), dp(10), dp(16), dp(10));
        deleteButton.setBackground(ContextCompat.getDrawable(this,
            R.drawable.home_send_background));
        deleteButton.setClickable(true);
        deleteButton.setFocusable(true);
        deleteButton.setContentDescription("Confirm delete project " + name);
        LinearLayout.LayoutParams buttonParams = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        buttonParams.setMargins(0, dp(14), 0, 0);
        deleteButton.setLayoutParams(buttonParams);
        deleteButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (mService == null) return;
                if (mService.samuraDeleteProject(path)) {
                    dialog.dismiss();
                    refreshActiveProjectFromService();
                    if (mProjectRows != null) fillProjectRows(mProjectRows);
                    rebuildSessionsRows();
                    showToast("Project deleted");
                } else {
                    showToast("Project has sessions — delete them first");
                }
            }
        });
        content.addView(deleteButton);

        dialog.setContentView(content);
        styleSheet(dialog);
        dialog.show();
    }

    private void dismissSessionsSheet() {
        BottomSheetDialog dialog = mSessionsDialog;
        mSessionsDialog = null;
        mSessionsRows = null;
        mProjectRows = null;
        mOpenProjectSwipe = null;
        if (dialog != null) {
            try {
                dialog.dismiss();
            } catch (Exception ignored) {
            }
        }
    }

    /** Rebuilds the open sheet's rows from the current merged
     *  snapshot (agent list union local registry). */
    private void rebuildSessionsRows() {
        if (mSessionsRows == null || mSessionsDialog == null) return;
        fillSessionsRows(mSessionsRows, mSessionsDialog);
    }

    /**
     * Display rows for the sheet (#20): agent {@code session/list}
     * entries in agent (newest-first) order, then any local-registry
     * sessions the agent list did not return (e.g. beyond the
     * pagination guard, or created before the first refresh finished).
     * Union by sessionId so a local session is never hidden merely
     * because pagination truncated the agent list; for ids in both
     * sources the agent fields win, falling back to the registry
     * title/cwd only where the agent value is absent.
     */
    private List<AgentSessionInfo> mergedSessionRows() {
        Map<String, SessionRegistry.SessionInfo> registryById = new LinkedHashMap<>();
        List<SessionRegistry.SessionInfo> registrySessions =
                mService == null ? null : mService.getSamuraSessions();
        if (registrySessions != null) {
            for (SessionRegistry.SessionInfo info : registrySessions) {
                if (info != null && info.sessionId != null
                        && !info.sessionId.isEmpty()) {
                    registryById.put(info.sessionId, info);
                }
            }
        }
        List<AgentSessionInfo> rows = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        List<AgentSessionInfo> agentSessions =
                mService == null ? null : mService.getSamuraAgentSessions();
        if (agentSessions != null) {
            for (AgentSessionInfo info : agentSessions) {
                if (info == null || info.sessionId == null
                        || info.sessionId.isEmpty()
                        || !seen.add(info.sessionId)) continue;
                SessionRegistry.SessionInfo local = registryById.get(info.sessionId);
                String title = info.title != null && !info.title.isEmpty()
                        ? info.title : (local == null ? null : local.title);
                String cwd = info.cwd != null && !info.cwd.isEmpty()
                        ? info.cwd : (local == null ? "" : local.cwd);
                // Grants (#26): agent-reported set wins, local stored
                // grants fill in where the agent reported none yet.
                List<String> dirs = info.additionalDirectories != null
                        && !info.additionalDirectories.isEmpty()
                        ? info.additionalDirectories
                        : (local == null ? null : local.additionalDirectories);
                rows.add(new AgentSessionInfo(info.sessionId, cwd, title,
                        info.updatedAt, dirs));
            }
        }
        for (SessionRegistry.SessionInfo info : registryById.values()) {
            if (seen.add(info.sessionId)) {
                rows.add(new AgentSessionInfo(info.sessionId, info.cwd,
                        info.title, "", info.additionalDirectories));
            }
        }
        return rows;
    }

    private void fillSessionsRows(LinearLayout container,
                                  final BottomSheetDialog dialog) {
        container.removeAllViews();
        List<AgentSessionInfo> sessions = mergedSessionRows();
        if (sessions.isEmpty()) {
            container.addView(makeText("No sessions yet", 14f, mMuteColor));
        }
        // Grouped by project (#33): short-name headers, Home and Other
        // buckets, active project first then recency. Rows keep agent
        // order inside their group.
        List<SessionGroups.Group> groups = SessionGroups.group(sessions,
                TermuxConstants.TERMUX_HOME_DIR_PATH, mActiveProjectPath);
        for (final SessionGroups.Group group : groups) {
            final boolean canSetProject = group.canSetActiveProject();
            TextView groupHeader = makeText(group.header, 12f, mMuteColor);
            groupHeader.setAllCaps(true);
            groupHeader.setMinimumHeight(dp(44));
            groupHeader.setGravity(Gravity.CENTER_VERTICAL);
            groupHeader.setPadding(dp(12), dp(8), dp(12), dp(4));
            if (canSetProject) {
                groupHeader.setClickable(true);
                groupHeader.setFocusable(true);
                groupHeader.setContentDescription(
                        "Set active project " + group.header);
                groupHeader.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        if (mService == null) return;
                        if (mService.samuraSetActiveProject(group.projectPath)) {
                            refreshActiveProjectFromService();
                            rebuildSessionsRows();
                            showToast("Project: " + group.header);
                        } else {
                            showToast("Project unavailable");
                        }
                    }
                });
            }
            container.addView(groupHeader);
            for (final AgentSessionInfo info : group.sessions) {
            boolean active = info.sessionId != null
                    && info.sessionId.equals(mActiveSessionId);
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setMinimumHeight(dp(58));
            row.setPadding(dp(12), dp(8), dp(12), dp(8));
            row.setClickable(true);
            row.setFocusable(true);
            if (active) {
                row.setBackground(
                    ContextCompat.getDrawable(this, R.drawable.home_raised_radius16));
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
            // Sheet rows keep the FULL placeholder title verbatim
            // (#24): with several untitled sessions open, identical
            // "New session" rows would be indistinguishable — the ISO
            // suffix is the only differentiator here. Header/heading
            // map it to the short label instead (SessionTitle).
            final String name = info.title != null && !info.title.isEmpty()
                ? info.title : shortSessionId(info.sessionId == null ? "" : info.sessionId);
            texts.addView(makeText(name, 15f, mInkColor));
            // Only the Other bucket keeps the raw cwd subline: grouped
            // known projects carry their short name in the header above
            // (#33); Home is self-evident.
            if (group.other) {
                String sub = info.cwd != null && !info.cwd.isEmpty()
                        ? info.cwd : "Session";
                texts.addView(makeText(sub, 12f, mMuteColor));
            }
            // Granted directories (#26) are visible on the row itself,
            // in every bucket, not just inside the manager sheet.
            int dirCount = info.additionalDirectories == null
                    ? 0 : info.additionalDirectories.size();
            if (dirCount > 0) {
                texts.addView(makeText("+" + dirCount + " dir"
                        + (dirCount == 1 ? "" : "s"), 12f, mMuteColor));
            }
            row.addView(texts);

            // Delete affordance (#20): trailing text button with a
            // >=44dp touch target inside the >=58dp row. Clickable
            // children consume their own taps, so the row's switch
            // listener never fires. The sheet stays open: success
            // rebuilds the rows without the entry (for the active
            // session the screen goes session-less — no replacement
            // is created, see onAgentSessionsRefreshed); failure
            // rebuilds them re-enabled via the onStatus hook.
            // Fork (#62): trailing "Fork" button; consumes its own
            // taps so the row's switch listener never fires. The
            // backend copies the session at its current point under
            // the same project; the refreshed rows (below) show the
            // fork as its own openable session while this sheet
            // stays open. Failure surfaces as a readable status and
            // rebuilds the rows re-enabled (onStatus hook below).
            TextView forkButton = makeText("Fork", 13f, mLeafColor);
            forkButton.setTypeface(MEDIUM);
            forkButton.setGravity(Gravity.CENTER);
            forkButton.setMinimumWidth(dp(44));
            forkButton.setMinimumHeight(dp(44));
            forkButton.setPadding(dp(12), dp(10), dp(12), dp(10));
            forkButton.setClickable(true);
            forkButton.setFocusable(true);
            forkButton.setContentDescription("Fork session " + name);
            LinearLayout.LayoutParams forkParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            forkParams.setMargins(dp(8), 0, 0, 0);
            forkButton.setLayoutParams(forkParams);
            forkButton.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    v.setEnabled(false);
                    v.setAlpha(0.4f);
                    if (mService != null && info.sessionId != null
                            && !info.sessionId.isEmpty()) {
                        // Recorded before the binder call so the
                        // failure hook can tell this tap's status
                        // apart from another session's.
                        mPendingForkSessionId = info.sessionId;
                        mService.samuraForkSession(info.sessionId);
                    }
                }
            });
            row.addView(forkButton);

            // Directory grants (#26): trailing "Dirs" button beside
            // Delete; consumes its own taps so the row's switch
            // listener never fires, and opens the manager sheet for
            // this session while the sessions sheet stays underneath.
            TextView dirsButton = makeText("Dirs", 13f, mLeafColor);
            dirsButton.setTypeface(MEDIUM);
            dirsButton.setGravity(Gravity.CENTER);
            dirsButton.setMinimumWidth(dp(44));
            dirsButton.setMinimumHeight(dp(44));
            dirsButton.setPadding(dp(12), dp(10), dp(12), dp(10));
            dirsButton.setClickable(true);
            dirsButton.setFocusable(true);
            dirsButton.setContentDescription("Additional directories for " + name);
            LinearLayout.LayoutParams dirsParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            dirsParams.setMargins(dp(8), 0, 0, 0);
            dirsButton.setLayoutParams(dirsParams);
            final String dirsSessionId = info.sessionId;
            dirsButton.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    showAdditionalDirectoriesSheet(dirsSessionId);
                }
            });
            row.addView(dirsButton);

            TextView deleteButton = makeText("Delete", 13f, mBadColor);
            deleteButton.setTypeface(MEDIUM);
            deleteButton.setGravity(Gravity.CENTER);
            deleteButton.setMinimumWidth(dp(44));
            deleteButton.setMinimumHeight(dp(44));
            deleteButton.setPadding(dp(12), dp(10), dp(12), dp(10));
            deleteButton.setClickable(true);
            deleteButton.setFocusable(true);
            deleteButton.setContentDescription("Delete session " + name);
            LinearLayout.LayoutParams deleteParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            deleteParams.setMargins(dp(8), 0, 0, 0);
            deleteButton.setLayoutParams(deleteParams);
            deleteButton.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    v.setEnabled(false);
                    v.setAlpha(0.4f);
                    if (mService != null && info.sessionId != null
                            && !info.sessionId.isEmpty()) {
                        // Recorded before the binder call so the
                        // refreshed callback can attribute the coming
                        // eviction to this tap (ActiveSessionGuard).
                        mPendingDeleteSessionId = info.sessionId;
                        mService.samuraDeleteSession(info.sessionId);
                    }
                }
            });
            row.addView(deleteButton);

            row.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    dialog.dismiss();
                    if (info.sessionId != null) switchToSession(info.sessionId);
                }
            });
            container.addView(row);
            }
        }
    }

    /**
     * Additional-directories manager (#26): lists the session's grants
     * with per-row removal, plus an add path (absolute path input with
     * readable validation errors). Saves go through the service, which
     * persists the set per session and activates it agent-side via
     * resume — removal therefore takes effect from the next prompt,
     * with no history replay. The sessions sheet is dismissed first:
     * the dialog stack underneath this one is fragile (see the
     * sessions sheet's manual drag handling), and on close we reopen
     * the sessions sheet so its refreshed rows show the new grants.
     */
    private void showAdditionalDirectoriesSheet(final String sessionId) {
        if (mService == null || sessionId == null) return;
        if (mSessionsDialog != null) {
            mSessionsDialog.dismiss();
        }
        final BottomSheetDialog dialog = new BottomSheetDialog(this);
        final List<String> grants = new ArrayList<>(
            mService.getSamuraAdditionalDirectories(sessionId));
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(18), dp(22), dp(18), dp(18));

        TextView heading = makeText("Additional directories", 17f, mInkColor);
        heading.setTypeface(Typeface.DEFAULT_BOLD);
        LinearLayout.LayoutParams headingParams = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        headingParams.setMargins(0, 0, 0, dp(4));
        heading.setLayoutParams(headingParams);
        content.addView(heading);

        TextView hint = makeText(
            "Folders the agent may read in this session, beyond its "
                + "project folder. Changes apply on the next prompt.",
            13f, mMuteColor);
        LinearLayout.LayoutParams hintParams = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hintParams.setMargins(0, 0, 0, dp(10));
        hint.setLayoutParams(hintParams);
        content.addView(hint);

        final LinearLayout grantRows = new LinearLayout(this);
        grantRows.setOrientation(LinearLayout.VERTICAL);
        grantRows.setLayoutParams(new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        rebuildAdditionalDirectoryRows(grantRows, grants, sessionId);
        content.addView(grantRows);

        final EditText pathInput = new EditText(this);
        pathInput.setSingleLine();
        pathInput.setHint("/absolute/path");
        pathInput.setTextColor(mInkColor);
        pathInput.setHintTextColor(mMuteColor);
        pathInput.setBackground(ContextCompat.getDrawable(this,
            R.drawable.home_composer_background));
        pathInput.setPadding(dp(12), dp(10), dp(12), dp(10));
        LinearLayout.LayoutParams pathParams = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        pathParams.setMargins(0, dp(12), 0, 0);
        pathInput.setLayoutParams(pathParams);
        content.addView(pathInput);

        TextView addButton = makeText("Add directory", 15f, mBgColor);
        addButton.setTypeface(MEDIUM);
        addButton.setGravity(Gravity.CENTER);
        addButton.setMinimumHeight(dp(44));
        addButton.setPadding(dp(16), dp(10), dp(16), dp(10));
        addButton.setBackground(ContextCompat.getDrawable(this,
            R.drawable.home_send_background));
        addButton.setClickable(true);
        addButton.setFocusable(true);
        LinearLayout.LayoutParams addParams = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        addParams.setMargins(0, dp(12), 0, 0);
        addButton.setLayoutParams(addParams);
        addButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                String entered = pathInput.getText() == null
                        ? "" : pathInput.getText().toString().trim();
                if (entered.isEmpty()) {
                    showToast("Enter an absolute path");
                    return;
                }
                if (grants.contains(entered)) {
                    showToast("Already added: " + entered);
                    return;
                }
                List<String> next = new ArrayList<>(grants);
                next.add(entered);
                String error = saveAdditionalDirectories(sessionId, next);
                if (error != null) {
                    showToast(error);
                    return;
                }
                grants.clear();
                grants.addAll(next);
                pathInput.setText("");
                showToast("Added: " + entered);
                            rebuildAdditionalDirectoryRows(grantRows, grants, sessionId);
            }
        });
        content.addView(addButton);

        TextView doneButton = makeText("Done", 15f, mLeafColor);
        doneButton.setTypeface(MEDIUM);
        doneButton.setGravity(Gravity.CENTER);
        doneButton.setMinimumHeight(dp(44));
        doneButton.setPadding(dp(16), dp(10), dp(16), dp(10));
        doneButton.setClickable(true);
        doneButton.setFocusable(true);
        LinearLayout.LayoutParams doneParams = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        doneParams.setMargins(0, dp(6), 0, 0);
        doneButton.setLayoutParams(doneParams);
        doneButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                dialog.dismiss();
            }
        });
        content.addView(doneButton);

        ScrollView scrollView = new ScrollView(this);
        content.setLayoutParams(new ScrollView.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT));
        int screenWidthPx = getResources().getDisplayMetrics().widthPixels;
        int screenHeightPx = getResources().getDisplayMetrics().heightPixels;
        content.measure(
            View.MeasureSpec.makeMeasureSpec(screenWidthPx,
                View.MeasureSpec.AT_MOST),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        int scrollHeightPx = SessionsSheetSizing.boundedHeightPx(
            content.getMeasuredHeight(), screenHeightPx);
        scrollView.setLayoutParams(new ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, scrollHeightPx));
        scrollView.setNestedScrollingEnabled(true);
        scrollView.addView(content);
        dialog.setContentView(scrollView);
        styleSheet(dialog);
        dialog.setOnDismissListener(new DialogInterface.OnDismissListener() {
            @Override public void onDismiss(DialogInterface dismissed) {
                showSessionsSheet();
            }
        });
        dialog.show();
        configureSessionsSheetBehavior(dialog);
    }

    /** Rebuilds the grant rows of the additional-directories sheet
     *  (#26) from the working set: one row per grant with a Remove
     *  affordance, or an empty-state line. Removal saves immediately
     *  (and restores the row on error); the caller owns the working
     *  list so add/remove compose without re-reading the service. */
    private void rebuildAdditionalDirectoryRows(final LinearLayout container,
                                                final List<String> grants,
                                                final String sessionId) {
        container.removeAllViews();
        if (grants.isEmpty()) {
            TextView none = makeText("No additional directories", 13f, mMuteColor);
            none.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
            container.addView(none);
            return;
        }
        for (final String dir : new ArrayList<>(grants)) {
            LinearLayout grantRow = new LinearLayout(this);
            grantRow.setOrientation(LinearLayout.HORIZONTAL);
            grantRow.setGravity(Gravity.CENTER_VERTICAL);
            grantRow.setMinimumHeight(dp(44));
            LinearLayout.LayoutParams grantRowParams =
                new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            grantRowParams.setMargins(0, 0, 0, dp(2));
            grantRow.setLayoutParams(grantRowParams);
            TextView pathView = makeText(dir, 13f, mInkColor);
            pathView.setEllipsize(TextUtils.TruncateAt.MIDDLE);
            pathView.setMaxLines(1);
            pathView.setLayoutParams(new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            grantRow.addView(pathView);
            TextView removeButton = makeText("Remove", 13f, mBadColor);
            removeButton.setTypeface(MEDIUM);
            removeButton.setGravity(Gravity.CENTER);
            removeButton.setMinimumWidth(dp(56));
            removeButton.setMinimumHeight(dp(44));
            removeButton.setPadding(dp(12), dp(10), dp(12), dp(10));
            removeButton.setClickable(true);
            removeButton.setFocusable(true);
            removeButton.setContentDescription("Remove " + dir);
            removeButton.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    grants.remove(dir);
                    String error = saveAdditionalDirectories(sessionId, grants);
                    if (error != null) {
                        showToast(error);
                        grants.add(0, dir);
                    } else {
                        showToast("Removed: " + dir);
                    }
                    rebuildAdditionalDirectoryRows(container, grants, sessionId);
                }
            });
            grantRow.addView(removeButton);
            container.addView(grantRow);
        }
    }

    /** Persists + activates one session's grant set (#26); returns a
     *  readable error or null. Activation itself is async agent-side;
     *  a failure rolls the stored set back and reports via onStatus. */
    private String saveAdditionalDirectories(String sessionId, List<String> grants) {
        if (mService == null) return "backend unavailable";
        return mService.samuraSetAdditionalDirectories(sessionId, grants);
    }

    private void switchToSession(String sessionId) {
        // A deliberate switch supersedes any in-flight new-session
        // poll (e.g. one started by deleting the active session
        // while its fresh replacement is still being created): the
        // poll must never adopt that fresh session over the user's
        // chosen one and wipe its replay. The poll's adoption guard
        // (ActiveSessionGuard.shouldAdoptPolled) is the second line
        // of defence if a queued run slips through.
        mPolling = false;
        mPollSuccessToast = null;
        mPendingDeleteSessionId = null;
        mIntentionallyNoSession = false;
        mMainHandler.removeCallbacks(mPollRunnable);
        resetTimelineState();
        mActiveSessionId = sessionId;
        pushAgentUiSession();
        mReducer.setSessionId(sessionId);
        updateHeaderTitle();
        // Re-seed this session's queued chip (#67): a follow-up
        // queued before switching away is still waiting backend-side;
        // its text is not readable back, so the chip shows generic
        // until the backend transitions it.
        if (mService != null && mService.samuraHasQueuedPrompt(sessionId)) {
            mQueuedMessagePresent = true;
            refreshQueuedChip();
        }
        updateComposerState();
        updateStatusSubline();
        updateConfigChips();
        showToast("Switched to " + nameForSession(sessionId));
        // Replay updates fold into "Earlier". The silence watch only
        // starts on the first replay update (onUpdate), so a slow
        // first chunk cannot end load mode before replay begins.
        mReducer.setLoadMode(true);
        if (mService != null) mService.samuraLoadSession(sessionId);
        presentPendingPermissionSnapshots();
        presentPendingElicitationSnapshots();
    }

    private void startNewSessionFromSheet() {
        if (mService == null) return;
        mPendingDeleteSessionId = null;
        mIntentionallyNoSession = false;
        String previous = mService.getActiveSamuraSessionId();
        resetTimelineState();
        mActiveSessionId = null;
        pushAgentUiSession();
        updateHeaderTitle();
        updateComposerState();
        updateStatusSubline();
        updateConfigChips();
        mPollSuccessToast = "New session started";
        mService.samuraNewSession(mService.getSamuraActiveProjectCwd());
        refreshActiveProjectFromService();
        startPollForNewSession(previous);
    }

    /** Continue pill row, pinned under the last timeline item so it
     *  sits next to the partial output it resumes (same pill idiom as
     *  the mockup .acts row). Shown only in the reducer's stopped,
     *  finished state with a live session; see {@link #onContinueClicked()}. */
    private View buildContinueRow() {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams rowParams = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rowParams.setMargins(0, dp(6), 0, dp(22));
        row.setLayoutParams(rowParams);
        row.setVisibility(View.GONE);

        mContinueButton = makeText("Continue", 14f, mInkColor);
        styleActionPill(mContinueButton);
        mContinueButton.setContentDescription("Continue");
        mContinueButton.setLayoutParams(new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        mContinueButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { onContinueClicked(); }
        });
        row.addView(mContinueButton);
        return row;
    }

    private void updateContinueRowState() {
        if (mContinueRow == null || mContinueButton == null) return;
        boolean show = mReducer.canContinue()
            && mActiveSessionId != null && mService != null;
        mContinueRow.setVisibility(show ? View.VISIBLE : View.GONE);
        boolean enabled = show && !mInFlight;
        mContinueButton.setEnabled(enabled);
        mContinueButton.setAlpha(enabled ? 1f : 0.4f);
    }

    private boolean needsTicker() {
        return needsTickerIn(mItemViews) || needsTickerIn(mEarlierViews);
    }

    private boolean needsTickerIn(Map<String, ItemViewHolder> cache) {
        for (ItemViewHolder holder : cache.values()) {
            TimelineReducer.Item item = holder.item;
            if (item == null || !item.hasDuration() || item.endedMs > 0) continue;
            if (item.kind == TimelineReducer.Kind.THOUGHT && item.streaming) return true;
            if (item.kind == TimelineReducer.Kind.TOOL && holder.elapsedView != null
                    && (item.status == TimelineReducer.Status.RUNNING
                        || item.status == TimelineReducer.Status.PENDING)) return true;
        }
        return false;
    }

    private void updateTickerState() {
        if (mTickerRunning || !mResumed || isFinishing() || isDestroyed()) return;
        if (!needsTicker()) return;
        mTickerRunning = true;
        mMainHandler.postDelayed(mElapsedTicker, 1000);
    }

    private void refreshTickingDurations() {
        refreshTickingIn(mItemViews);
        refreshTickingIn(mEarlierViews);
    }

    private void refreshTickingIn(Map<String, ItemViewHolder> cache) {
        long now = System.currentTimeMillis();
        for (ItemViewHolder holder : cache.values()) {
            TimelineReducer.Item item = holder.item;
            if (item == null) continue;
            if (item.kind == TimelineReducer.Kind.THOUGHT && holder.labelView != null) {
                setTextIfChanged(holder.labelView, thoughtLabel(item, now));
            } else if (item.kind == TimelineReducer.Kind.TOOL
                    && holder.elapsedView != null) {
                bindElapsed(holder.elapsedView, item, now);
                // Collapsed task cards carry their elapsed in the
                // one-line summary (#35); tick that too (and re-hide
                // the elapsed line bindElapsed just re-showed).
                if (TaskCard.isTask(item)
                        && item.status != TimelineReducer.Status.FAILED
                        && holder.taskSummaryRow != null
                        && holder.taskSummaryRow.getVisibility() == View.VISIBLE) {
                    bindTaskChrome(holder, item, now);
                }
                // Collapsed generic tool cards tick their summary too.
                if (ToolCollapse.collapsesByDefault(item)
                        && holder.toolSummaryRow != null
                        && holder.toolSummaryRow.getVisibility() == View.VISIBLE) {
                    bindToolChrome(holder, item, now);
                }
            }
        }
    }

    private void resetTimelineState() {
        // Switch/adoption/new starts stuck (#25): the incoming
        // session's content opens pinned to its latest output. A
        // follow-scroll queued for the old session stays queued and
        // coalesces (it scrolls to the new bottom, then its render
        // requests a fresh one if still needed).
        mBottomStick.resetToStuck();
        mReducer.reset();
        mMainHandler.removeCallbacks(mElapsedTicker);
        mTickerRunning = false;
        mItemViews.clear();
        mEarlierViews.clear();
        mEarlierFold = null;
        if (mTimelineContainer != null) mTimelineContainer.removeAllViews();
        clearPermissionCards();
        clearElicitationCards();
        mExpandedThoughts.clear();
        mHiddenActionRows.clear();
        mExpandedShells.clear();
        mExpandedWrites.clear();
        mExpandedTasks.clear();
        mExpandedTools.clear();
        mExpandedErrorDetails.clear();
        mEarlierExpanded = false;
        mStopped = false;
        // A session transition abandons any in-flight config switch and
        // the previous session's confirmed options (and its picker); the
        // caller re-renders chips for the new active session right after.
        // It also clears the last backend status (#26): every caller is
        // a session transition (poll adoption, delete-reset, switch,
        // explicit new), and a status earned in the old session — above
        // all the delete path's "No session" — must not stick to the
        // new one. The intentionally-session-less display is unaffected:
        // its flag is set after this reset on the delete path and takes
        // precedence in currentStatusText. A config failure for the NEW
        // session cannot be eaten: it arrives via onStatus after the
        // transition (the stale-failure guard then matches the new
        // active id), and any failure queued before the transition
        // belonged to the abandoned pending switch cleared just below.
        mLastStatus = "";
        // Transient retry/compaction status (#20) belongs to the old
        // session: a switch/adoption never inherits it (a session that
        // compacted in the background shows no stale status on return).
        mSessionStatus = "";
        // Pending composer attachments belong to the old session's
        // composer (#22): clear them and delete their staged copies so
        // a switch/new/delete never inherits staged files.
        clearPendingAttachments();
        // Model capabilities are per-session confirmed state (#22):
        // forget the old session's resolution (and any lookup still
        // in flight for it — its callback then applies nothing) until
        // the new session's confirmed model resolves.
        mModelCapabilities = null;
        mCapabilitiesModelValue = null;
        mCapabilitiesPendingModelValue = null;
        // The queued follow-up chip is the old session's too (#67):
        // the backend queue stays pinned to its own session (and
        // re-seeds the chip on switch-back), but this driver never
        // shows another session's queue. The message itself is not
        // discarded by a switch — only Stop/remove/delete drop it.
        mQueuedMessagePresent = false;
        mQueueSendPending = false;
        mQueuedMessageText = null;
        mQueuedMessageAttachments.clear();
        refreshQueuedChip();
        mPendingConfig = null;
        mActiveConfigOptions = null;
        mChipRefreshAttempts = 0;
        mMainHandler.removeCallbacks(mChipRefreshRunnable);
        mChipRefreshPending = false;
        dismissConfigPicker();
        mMainHandler.removeCallbacks(mEndLoadRunnable);
        mInFlight = false;
        renderTimeline();
        updateRing();
        updateSlashRow();
    }

    private void scheduleEndLoadWatch() {
        mMainHandler.removeCallbacks(mEndLoadRunnable);
        mMainHandler.postDelayed(mEndLoadRunnable, 700);
    }

    private void showToast(String message) {
        if (mToast == null || message == null || message.isEmpty()) return;
        mToast.setText(message);
        mToast.setVisibility(View.VISIBLE);
        mMainHandler.removeCallbacks(mToastRunnable);
        mMainHandler.postDelayed(mToastRunnable, 1800);
    }

    private void showContextSheet() {
        final BottomSheetDialog dialog = new BottomSheetDialog(this);
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(18), dp(22), dp(18), dp(18));

        // Title/bar/text are filled by updateContextSheet() from the
        // reducer's current usage snapshot (same RingView.percentFor
        // the ring uses), and re-derived on every later ring update
        // while the sheet is open, so they always agree with it (#22).
        // No Compact action: there is no backend command path for it.
        TextView heading = makeText("", 17f, mInkColor);
        heading.setTypeface(Typeface.DEFAULT_BOLD);
        LinearLayout.LayoutParams headingParams = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        headingParams.setMargins(0, 0, 0, dp(10));
        heading.setLayoutParams(headingParams);
        content.addView(heading);

        ProgressBar bar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(1000);
        Drawable progressDrawable =
            ContextCompat.getDrawable(this, R.drawable.home_context_progress);
        if (progressDrawable != null) bar.setProgressDrawable(progressDrawable);
        bar.setLayoutParams(new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(8)));
        content.addView(bar);

        TextView detailView = makeText("", 14f, mMuteColor);
        LinearLayout.LayoutParams detailParams = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        detailParams.setMargins(0, dp(10), 0, 0);
        detailView.setLayoutParams(detailParams);
        content.addView(detailView);

        mContextDialog = dialog;
        mContextHeading = heading;
        mContextBar = bar;
        mContextDetail = detailView;
        dialog.setOnDismissListener(new DialogInterface.OnDismissListener() {
            @Override public void onDismiss(DialogInterface dismissed) {
                if (mContextDialog == dialog) {
                    mContextDialog = null;
                    mContextHeading = null;
                    mContextBar = null;
                    mContextDetail = null;
                }
            }
        });

        dialog.setContentView(content);
        styleSheet(dialog);
        updateContextSheet();
        dialog.show();
    }

    /** Re-derives the context sheet's title, bar, and detail text from
     *  the reducer's current usage snapshot -- the same values
     *  {@link #updateRing()} renders from. No-op while no context sheet
     *  is showing. The bar fill is the ring's integer percent x10 on a
     *  0-1000 scale, so bar and ring percent are identical. */
    private void updateContextSheet() {
        if (mContextHeading == null || mContextBar == null || mContextDetail == null) return;
        long used = mReducer.getUsageUsed();
        long size = mReducer.getUsageSize();
        int percent = RingView.percentFor(used, size);
        mContextHeading.setText(percent >= 0
            ? "Context is " + percent + "% full"
            : getString(R.string.home_context_title));
        mContextBar.setProgress(percent >= 0 ? percent * 10 : 0);
        mContextDetail.setText(contextDetailText(used, size));
    }

    /** Sheet detail line for a usage snapshot: compact counts (#27,
     *  e.g. "8K tokens used of 1M") when the session has reported
     *  them ("of Y" only when a size is known), and an honest
     *  unknown line before any usage -- never an invented
     *  "0 tokens used". Display-only formatting: the percent/ring
     *  computation above keeps using the raw counts. */
    private static String contextDetailText(long used, long size) {
        if (size > 0) {
            return TokenCounts.format(used) + " tokens used of " + TokenCounts.format(size);
        }
        if (used > 0) return TokenCounts.format(used) + " tokens used";
        return "No usage reported yet";
    }

    /**
     * Mockup terminal keys row, kept for fidelity: Samura has no PTY, so
     * only "/" (insert into the composer), the latch keys (visual only),
     * and the ••• expander do anything; every other key is a no-op.
     */
    private View buildKeysRow() {
        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        column.setLayoutParams(new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        column.addView(makeKeyRow(new String[] {"esc", "tab", "ctrl", "/", "\u2191", "\u2193", "\u2022\u2022\u2022"}, 6, 7));

        LinearLayout extra = new LinearLayout(this);
        extra.setOrientation(LinearLayout.VERTICAL);
        extra.setLayoutParams(new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        extra.setVisibility(View.GONE);
        mKeysExtra = extra;
        extra.addView(makeKeyRow(new String[] {"alt", "shift", "\u2014", "home", "\u2190", "\u2192", "end"}, 2, 7));
        extra.addView(makeKeyRow(new String[] {"pgup", "pgdn"}, 2, 7));
        column.addView(extra);
        return column;
    }

    private View makeKeyRow(String[] labels, int marginTopDp, int columns) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams rowParams = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rowParams.setMargins(0, dp(marginTopDp), 0, 0);
        row.setLayoutParams(rowParams);
        for (int i = 0; i < columns; i++) {
            if (i < labels.length) {
                row.addView(makeKeyButton(labels[i], i != columns - 1));
            } else {
                View spacer = new View(this);
                LinearLayout.LayoutParams spacerParams = new LinearLayout.LayoutParams(
                    0, dp(44), 1f);
                spacerParams.setMargins(0, 0, i == columns - 1 ? 0 : dp(2), 0);
                spacer.setLayoutParams(spacerParams);
                row.addView(spacer);
            }
        }
        return row;
    }

    private TextView makeKeyButton(final String label, boolean marginEnd) {
        final boolean latchable = "ctrl".equals(label) || "alt".equals(label)
            || "shift".equals(label);
        TextView key = makeText(label, 12.5f, mMuteColor);
        key.setTypeface(MEDIUM);
        key.setGravity(Gravity.CENTER);
        key.setBackground(keyBackground(false));
        key.setClickable(true);
        key.setFocusable(true);
        if (latchable) key.setTag(Boolean.FALSE);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, dp(44), 1f);
        params.setMargins(0, 0, marginEnd ? dp(2) : 0, 0);
        key.setLayoutParams(params);
        key.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if ("\u2022\u2022\u2022".equals(label)) {
                    if (mKeysExtra != null) {
                        mKeysExtra.setVisibility(mKeysExtra.getVisibility() == View.VISIBLE
                            ? View.GONE : View.VISIBLE);
                    }
                } else if (latchable) {
                    boolean on = !Boolean.TRUE.equals(v.getTag());
                    v.setTag(on);
                    v.setBackground(keyBackground(on));
                    key.setTextColor(on ? mBgColor : mMuteColor);
                } else if ("/".equals(label)) {
                    insertSlashFromKey();
                }
                // All other keys are no-ops: there is no PTY backend.
            }
        });
        return key;
    }

    private Drawable keyBackground(boolean on) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setShape(GradientDrawable.RECTANGLE);
        drawable.setCornerRadius(dp(10));
        drawable.setColor(on ? mLeafColor : Color.TRANSPARENT);
        return drawable;
    }

    private void insertSlashFromKey() {
        if (mInput == null || mInput.getText() == null) return;
        int start = mInput.getSelectionStart();
        int end = mInput.getSelectionEnd();
        if (start < 0) start = mInput.getText().length();
        if (end < start) end = start;
        mInput.getText().replace(start, end, "/");
        if (mInput.isEnabled()) mInput.requestFocus();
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
