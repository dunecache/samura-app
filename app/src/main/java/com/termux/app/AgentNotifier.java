package com.termux.app;

import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.service.notification.StatusBarNotification;

import com.termux.R;
import com.termux.app.backend.AgentAttention;
import com.termux.app.backend.AgentStatus;
import com.termux.shared.notification.NotificationUtils;
import com.termux.shared.termux.TermuxConstants;
import com.termux.shared.termux.TermuxConstants.TERMUX_APP.TERMUX_SERVICE;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Service-owned agent notifications (#46/#49/#50/#51): per-session
 * transient pops with a stable tag + id map, and stale-pop
 * reconciliation on service start.
 */
public final class AgentNotifier {

    public static final String CHANNEL_STATUS = "samura_status";
    public static final String CHANNEL_NEEDS_YOU = "samura_agent_needs_you";
    public static final String CHANNEL_DONE = "samura_agent_done";

    /** Tag shared by every transient agent pop; the sticky status is untagged. */
    public static final String TAG = "samura_agent";

    public static final String EXTRA_SESSION_ID = "com.termux.app.agent.session_id";
    public static final String EXTRA_REQUEST_ID = "com.termux.app.agent.request_id";

    public static final int STATUS_NOTIFICATION_ID =
            TermuxConstants.TERMUX_APP_NOTIFICATION_ID;
    private static final int POP_ID_BASE = 2000;
    private static final int BRAND_COLOR = 0xFF607D8B;

    public enum PopKind { NEEDS_YOU, DONE }

    private final Context context;
    private final NotificationManager notificationManager;
    private final Map<String, Integer> idsBySession = new HashMap<>();
    private final Map<String, PopKind> kindBySession = new HashMap<>();
    private final Map<String, String> signatureBySession = new HashMap<>();
    private final Map<String, String> headingBySession = new HashMap<>();
    private final Map<String, String> requestIdBySession = new HashMap<>();
    private int nextId = POP_ID_BASE;

    public AgentNotifier(Context context) {
        this.context = context.getApplicationContext();
        this.notificationManager = (NotificationManager) this.context
                .getSystemService(Context.NOTIFICATION_SERVICE);
    }

    /** Creates the sticky status channel and both high-importance pop channels. */
    public static void createChannels(Context context) {
        if (context == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        NotificationUtils.setupNotificationChannel(context, CHANNEL_STATUS,
                context.getString(R.string.samura_status_channel_name),
                NotificationManager.IMPORTANCE_LOW);
        NotificationUtils.setupNotificationChannel(context, CHANNEL_NEEDS_YOU,
                context.getString(R.string.samura_needs_you_channel_name),
                NotificationManager.IMPORTANCE_HIGH);
        NotificationUtils.setupNotificationChannel(context, CHANNEL_DONE,
                context.getString(R.string.samura_done_channel_name),
                NotificationManager.IMPORTANCE_HIGH);
    }

    /** Builds the sticky low-importance foreground status notification. */
    public Notification buildStatusNotification(AgentStatus.Snapshot status) {
        if (notificationManager == null || status == null) return null;
        Intent contentIntent;
        int requestCode;
        if (status.state == AgentStatus.State.SETUP_FAILED) {
            contentIntent = new Intent(context, SetupActivity.class);
            contentIntent.setFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP
                    | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            requestCode = 2;
        } else if (status.sessionId != null) {
            contentIntent = launchIntent(context, status.sessionId, null);
            requestCode = 100 + (status.sessionId.hashCode() & 0x3fffffff);
        } else {
            contentIntent = new Intent(context, HomeActivity.class);
            requestCode = 0;
        }
        PendingIntent pendingContentIntent = PendingIntent.getActivity(context,
                requestCode, contentIntent, pendingIntentFlags());
        Notification.Builder builder = NotificationUtils.geNotificationBuilder(
                context, CHANNEL_STATUS, Notification.PRIORITY_LOW,
                context.getString(R.string.application_name), status.text, null,
                pendingContentIntent, null, NotificationUtils.NOTIFICATION_MODE_SILENT);
        if (builder == null) return null;
        builder.setShowWhen(false);
        builder.setOnlyAlertOnce(true);
        builder.setSmallIcon(R.drawable.ic_service_notification);
        builder.setColor(BRAND_COLOR);
        builder.setOngoing(true);
        Intent stopIntent = new Intent(context, TermuxService.class)
                .setAction(TERMUX_SERVICE.ACTION_STOP_SERVICE);
        builder.addAction(android.R.drawable.ic_menu_close_clear_cancel,
                context.getString(R.string.notification_action_stop),
                PendingIntent.getService(context, 1, stopIntent,
                        pendingIntentFlags()));
        return builder.build();
    }

    /** Posts/updates the sticky status notification in place (untagged). */
    public void updateStatus(AgentStatus.Snapshot status) {
        if (notificationManager == null) return;
        Notification notification = buildStatusNotification(status);
        if (notification == null) return;
        notificationManager.notify(STATUS_NOTIFICATION_ID, notification);
    }

    /** Deep-link intent targeting a session (and optionally a pending request). */
    public static Intent launchIntent(Context context, String sessionId,
                                      String requestId) {
        Intent intent = new Intent(context, HomeActivity.class);
        intent.setFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP
                | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        if (sessionId != null && !sessionId.isEmpty()) {
            intent.putExtra(EXTRA_SESSION_ID, sessionId);
        }
        if (requestId != null && !requestId.isEmpty()) {
            intent.putExtra(EXTRA_REQUEST_ID, requestId);
        }
        return intent;
    }

    public static int pendingIntentFlags() {
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            flags |= PendingIntent.FLAG_IMMUTABLE;
        }
        return flags;
    }

    /**
     * Cancels any surviving tagged pops (best effort). Called on service
     * start before posting new ones, and on service destroy. The sticky
     * foreground status is untagged and is left alone.
     */
    public void reconcileOnStart() {
        List<Integer> known;
        synchronized (this) {
            known = new ArrayList<>(idsBySession.values());
            idsBySession.clear();
            kindBySession.clear();
            signatureBySession.clear();
            headingBySession.clear();
            requestIdBySession.clear();
        }
        if (notificationManager == null) return;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            try {
                StatusBarNotification[] active =
                        notificationManager.getActiveNotifications();
                if (active != null) {
                    for (StatusBarNotification sbn : active) {
                        if (sbn != null && TAG.equals(sbn.getTag())) {
                            notificationManager.cancel(TAG, sbn.getId());
                        }
                    }
                }
            } catch (RuntimeException ignored) {
                // Best-effort reconciliation; fall back to known ids.
            }
        }
        for (Integer id : known) {
            if (id != null) notificationManager.cancel(TAG, id);
        }
    }

    public void cancelAll() {
        reconcileOnStart();
    }

    public void cancelSession(String sessionId) {
        if (sessionId == null) return;
        Integer id;
        synchronized (this) {
            id = idsBySession.remove(sessionId);
            kindBySession.remove(sessionId);
            signatureBySession.remove(sessionId);
            headingBySession.remove(sessionId);
            requestIdBySession.remove(sessionId);
        }
        if (id != null && notificationManager != null) {
            notificationManager.cancel(TAG, id);
        }
    }

    /** Cancels Needs-you pops for sessions no longer in the pending set. */
    public void cancelStaleNeedsYou(Collection<String> pendingSessions) {
        List<String> stale = new ArrayList<>();
        synchronized (this) {
            for (Map.Entry<String, PopKind> e : kindBySession.entrySet()) {
                if (e.getValue() == PopKind.NEEDS_YOU
                        && (pendingSessions == null
                                || !pendingSessions.contains(e.getKey()))) {
                    stale.add(e.getKey());
                }
            }
        }
        for (String sessionId : stale) cancelSession(sessionId);
    }

    public void post(String sessionId, String requestId,
                     AgentAttention.Kind kind, String heading, String body) {
        if (notificationManager == null) return;
        if (kind == null || kind == AgentAttention.Kind.NONE) return;
        if (sessionId == null) sessionId = "";
        final int id;
        boolean unchanged;
        String signature = signature(kind, requestId, heading, body);
        synchronized (this) {
            Integer existing = idsBySession.get(sessionId);
            if (existing == null) {
                existing = nextId++;
                idsBySession.put(sessionId, existing);
            }
            id = existing;
            kindBySession.put(sessionId,
                    kind == AgentAttention.Kind.NEEDS_YOU
                            ? PopKind.NEEDS_YOU : PopKind.DONE);
            headingBySession.put(sessionId, heading == null ? "" : heading);
            requestIdBySession.put(sessionId, requestId == null ? "" : requestId);
            unchanged = signature.equals(signatureBySession.get(sessionId));
            signatureBySession.put(sessionId, signature);
        }
        if (unchanged && isActiveAndShowing(id)) return;
        String channelId = kind == AgentAttention.Kind.NEEDS_YOU
                ? CHANNEL_NEEDS_YOU : CHANNEL_DONE;
        Notification notification = buildPopNotification(id, sessionId, requestId,
                channelId, heading, body, false);
        if (notification == null) return;
        notificationManager.notify(TAG, id, notification);
    }

    /**
     * Silently updates the body of a showing "Done" pop for
     * {@code sessionId} when the session's semantic title lands after
     * the prompt finished. Failed pops and other kinds are untouched;
     * dismissed pops are not resurrected; the notification id and
     * alert state are preserved.
     */
    public void updateDoneTitle(String sessionId, String title) {
        if (notificationManager == null || sessionId == null
                || title == null || title.trim().isEmpty()) {
            return;
        }
        AgentAttention.Decision decision = AgentAttention.decide(
                AgentAttention.Event.FINISHED, null, title, null, false);
        final int id;
        final String requestId;
        String signature = signature(decision.kind, null,
                decision.heading, decision.body);
        synchronized (this) {
            Integer existing = idsBySession.get(sessionId);
            if (existing == null) return;
            if (kindBySession.get(sessionId) != PopKind.DONE) return;
            if (!decision.heading.equals(headingBySession.get(sessionId))) return;
            if (signature.equals(signatureBySession.get(sessionId))) return;
            id = existing;
            requestId = requestIdBySession.get(sessionId);
            signatureBySession.put(sessionId, signature);
            headingBySession.put(sessionId, decision.heading);
        }
        if (!isActiveAndShowing(id)) return;
        Notification notification = buildPopNotification(id, sessionId, requestId,
                CHANNEL_DONE, decision.heading, decision.body, true);
        if (notification == null) return;
        notificationManager.notify(TAG, id, notification);
    }

    private static String signature(AgentAttention.Kind kind, String requestId,
                                    String heading, String body) {
        return kind + "|" + (requestId == null ? "" : requestId) + "|"
                + (heading == null ? "" : heading) + "|"
                + (body == null ? "" : body);
    }

    private Notification buildPopNotification(int id, String sessionId,
                                              String requestId, String channelId,
                                              String heading, String body,
                                              boolean silent) {
        Intent launch = launchIntent(context, sessionId, requestId);
        PendingIntent contentIntent = PendingIntent.getActivity(context, id,
                launch, pendingIntentFlags());
        Notification.Builder builder = NotificationUtils.geNotificationBuilder(
                context, channelId, Notification.PRIORITY_HIGH,
                "Samura \u00b7 " + heading, body, body,
                contentIntent, null,
                silent ? NotificationUtils.NOTIFICATION_MODE_SILENT
                        : NotificationUtils.NOTIFICATION_MODE_SOUND_AND_VIBRATE);
        if (builder == null) return null;
        builder.setSmallIcon(R.drawable.ic_service_notification);
        builder.setColor(BRAND_COLOR);
        builder.setAutoCancel(true);
        builder.setGroup(TAG);
        builder.setOnlyAlertOnce(true);
        return builder.build();
    }

    /** Guarded API 23+ check so an unchanged re-post does not re-alert a
     *  still-visible pop (swiped-away or dismissed pops do re-post). */
    private boolean isActiveAndShowing(int id) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return false;
        try {
            StatusBarNotification[] active =
                    notificationManager.getActiveNotifications();
            if (active == null) return false;
            for (StatusBarNotification sbn : active) {
                if (sbn != null && TAG.equals(sbn.getTag())
                        && sbn.getId() == id) {
                    return true;
                }
            }
        } catch (RuntimeException ignored) {
        }
        return false;
    }
}
