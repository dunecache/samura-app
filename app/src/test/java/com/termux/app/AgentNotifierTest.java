package com.termux.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.service.notification.StatusBarNotification;

import com.termux.R;
import com.termux.app.backend.AgentAttention;
import com.termux.app.backend.AgentStatus;
import com.termux.shared.termux.TermuxConstants.TERMUX_APP.TERMUX_SERVICE;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowNotification;
import org.robolectric.shadows.ShadowNotificationManager;
import org.robolectric.shadows.ShadowPendingIntent;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28)
public class AgentNotifierTest {

    private Context context;
    private NotificationManager notificationManager;
    private AgentNotifier notifier;

    @Before
    public void setUp() {
        context = RuntimeEnvironment.getApplication();
        notificationManager = (NotificationManager)
                context.getSystemService(Context.NOTIFICATION_SERVICE);
        notificationManager.cancelAll();
        AgentNotifier.createChannels(context);
        notifier = new AgentNotifier(context);
    }

    @Test
    public void channelsCreatedWithExpectedImportanceAndNames() {
        NotificationChannel status =
                notificationManager.getNotificationChannel(AgentNotifier.CHANNEL_STATUS);
        NotificationChannel needsYou =
                notificationManager.getNotificationChannel(AgentNotifier.CHANNEL_NEEDS_YOU);
        NotificationChannel done =
                notificationManager.getNotificationChannel(AgentNotifier.CHANNEL_DONE);
        assertNotNull(status);
        assertNotNull(needsYou);
        assertNotNull(done);
        assertEquals(NotificationManager.IMPORTANCE_LOW, status.getImportance());
        assertEquals(NotificationManager.IMPORTANCE_HIGH, needsYou.getImportance());
        assertEquals(NotificationManager.IMPORTANCE_HIGH, done.getImportance());
        assertEquals(context.getString(R.string.samura_status_channel_name),
                status.getName().toString());
        assertEquals(context.getString(R.string.samura_needs_you_channel_name),
                needsYou.getName().toString());
        assertEquals(context.getString(R.string.samura_done_channel_name),
                done.getName().toString());
    }

    @Test
    public void statusNotificationBuildsOngoingSilentWithSingleStopAction() {
        AgentStatus.Snapshot snapshot = new AgentStatus.Snapshot(
                AgentStatus.State.RUNNING, "Agent running", "ses_1");
        Notification notification = notifier.buildStatusNotification(snapshot);
        assertNotNull(notification);
        ShadowNotification shadow = Shadows.shadowOf(notification);
        assertEquals(context.getString(R.string.application_name),
                shadow.getContentTitle().toString());
        assertEquals("Agent running", shadow.getContentText().toString());
        assertTrue((notification.flags & Notification.FLAG_ONGOING_EVENT) != 0);
        assertTrue((notification.flags & Notification.FLAG_ONLY_ALERT_ONCE) != 0);
        assertFalse(shadow.isWhenShown());
        assertEquals(AgentNotifier.CHANNEL_STATUS, notification.getChannelId());

        assertNotNull(notification.actions);
        assertEquals(1, notification.actions.length);
        Notification.Action action = notification.actions[0];
        assertEquals(context.getString(R.string.notification_action_stop),
                action.title.toString());
        ShadowPendingIntent shadowAction = Shadows.shadowOf(action.actionIntent);
        assertTrue(shadowAction.isServiceIntent());
        Intent stop = shadowAction.getSavedIntent();
        assertEquals(TermuxService.class.getName(),
                stop.getComponent().getClassName());
        assertEquals(TERMUX_SERVICE.ACTION_STOP_SERVICE, stop.getAction());
    }

    @Test
    public void statusContentIntentTargetsStateSession() {
        AgentStatus.Snapshot done = new AgentStatus.Snapshot(
                AgentStatus.State.DONE, "Done — Fix tests", "ses_1");
        Notification doneNotification = notifier.buildStatusNotification(done);
        ShadowPendingIntent doneIntent =
                Shadows.shadowOf(doneNotification.contentIntent);
        assertTrue(doneIntent.isActivityIntent());
        Intent saved = doneIntent.getSavedIntent();
        assertEquals(HomeActivity.class.getName(), saved.getComponent().getClassName());
        assertTrue((saved.getFlags() & Intent.FLAG_ACTIVITY_CLEAR_TOP) != 0);
        assertTrue((saved.getFlags() & Intent.FLAG_ACTIVITY_SINGLE_TOP) != 0);
        assertEquals("ses_1", saved.getStringExtra(AgentNotifier.EXTRA_SESSION_ID));

        AgentStatus.Snapshot starting = new AgentStatus.Snapshot(
                AgentStatus.State.STARTING, "Starting", null);
        Notification startingNotification = notifier.buildStatusNotification(starting);
        Intent startingIntent = Shadows.shadowOf(startingNotification.contentIntent)
                .getSavedIntent();
        assertEquals(HomeActivity.class.getName(),
                startingIntent.getComponent().getClassName());
        assertFalse(startingIntent.hasExtra(AgentNotifier.EXTRA_SESSION_ID));
    }

    @Test
    public void setupFailedContentIntentTargetsSetupActivity() {
        AgentStatus.Snapshot failed = new AgentStatus.Snapshot(
                AgentStatus.State.SETUP_FAILED, "Setup failed", null);
        Notification notification = notifier.buildStatusNotification(failed);
        ShadowPendingIntent pending = Shadows.shadowOf(notification.contentIntent);
        assertTrue(pending.isActivityIntent());
        Intent intent = pending.getSavedIntent();
        assertEquals(SetupActivity.class.getName(),
                intent.getComponent().getClassName());
        assertTrue((intent.getFlags() & Intent.FLAG_ACTIVITY_CLEAR_TOP) != 0);
        assertTrue((intent.getFlags() & Intent.FLAG_ACTIVITY_SINGLE_TOP) != 0);
    }

    @Test
    public void updateStatusPostsUntaggedNotificationAndSurvivesPopReconcile() {
        notifier.updateStatus(new AgentStatus.Snapshot(
                AgentStatus.State.READY, "Ready", null));
        notifier.post("ses_a", "r1", AgentAttention.Kind.NEEDS_YOU,
                "Needs you", "Allow bash?");

        StatusBarNotification status = findActive(null, AgentNotifier.STATUS_NOTIFICATION_ID);
        assertNotNull(status);
        assertEquals(context.getString(R.string.application_name),
                Shadows.shadowOf(status.getNotification()).getContentTitle().toString());

        notifier.reconcileOnStart();
        assertNotNull(findActive(null, AgentNotifier.STATUS_NOTIFICATION_ID));
        assertNull(findActive(AgentNotifier.TAG, null));
    }

    @Test
    public void postReplacesSameSessionPopOnNewerEvent() {
        notifier.post("ses_a", "r1", AgentAttention.Kind.NEEDS_YOU,
                "Needs you", "Allow bash?");
        StatusBarNotification first = findActive(AgentNotifier.TAG, null);
        assertNotNull(first);
        int firstId = first.getId();

        notifier.post("ses_a", null, AgentAttention.Kind.DONE,
                "Done", "Fix tests finished");
        notifier.post("ses_b", null, AgentAttention.Kind.DONE,
                "Done", "Other finished");

        int count = 0;
        StatusBarNotification sameSession = null;
        StatusBarNotification otherSession = null;
        for (StatusBarNotification sbn : active()) {
            if (!AgentNotifier.TAG.equals(sbn.getTag())) continue;
            count++;
            if ("Fix tests finished".equals(
                    Shadows.shadowOf(sbn.getNotification()).getContentText().toString())) {
                sameSession = sbn;
            } else if ("Other finished".equals(
                    Shadows.shadowOf(sbn.getNotification()).getContentText().toString())) {
                otherSession = sbn;
            }
        }
        assertEquals(2, count);
        assertNotNull(sameSession);
        assertNotNull(otherSession);
        assertEquals(firstId, sameSession.getId());
        assertEquals(AgentNotifier.CHANNEL_DONE,
                sameSession.getNotification().getChannelId());
        assertEquals("Samura · Done",
                Shadows.shadowOf(sameSession.getNotification()).getContentTitle().toString());
        assertTrue(otherSession.getId() != firstId);
    }

    @Test
    public void permissionPopUsesDeepLinkExtras() {
        notifier.post("ses_a", "req_1", AgentAttention.Kind.NEEDS_YOU,
                "Needs you", "Allow bash?");
        StatusBarNotification sbn = findActive(AgentNotifier.TAG, null);
        assertNotNull(sbn);
        Notification notification = sbn.getNotification();
        assertEquals(AgentNotifier.CHANNEL_NEEDS_YOU, notification.getChannelId());
        assertEquals("Samura · Needs you",
                Shadows.shadowOf(notification).getContentTitle().toString());
        assertEquals("Allow bash?", Shadows.shadowOf(notification).getContentText().toString());
        Intent intent = Shadows.shadowOf(notification.contentIntent).getSavedIntent();
        assertEquals(HomeActivity.class.getName(), intent.getComponent().getClassName());
        assertEquals("ses_a", intent.getStringExtra(AgentNotifier.EXTRA_SESSION_ID));
        assertEquals("req_1", intent.getStringExtra(AgentNotifier.EXTRA_REQUEST_ID));
    }

    @Test
    public void cancelSessionAndCancelStaleNeedsYou() {
        notifier.post("ses_a", "r1", AgentAttention.Kind.NEEDS_YOU,
                "Needs you", "Allow bash?");
        notifier.post("ses_b", "r2", AgentAttention.Kind.NEEDS_YOU,
                "Needs you", "Allow edit?");
        notifier.cancelSession("ses_a");
        assertEquals(1, countTagged());
        assertEquals("Allow edit?", Shadows.shadowOf(
                findActive(AgentNotifier.TAG, null).getNotification()).getContentText().toString());

        notifier.cancelStaleNeedsYou(java.util.Collections.singleton("ses_b"));
        assertEquals(1, countTagged());
        notifier.cancelStaleNeedsYou(java.util.Collections.<String>emptySet());
        assertEquals(0, countTagged());

        notifier.post("ses_c", null, AgentAttention.Kind.DONE,
                "Done", "Fix tests finished");
        notifier.cancelStaleNeedsYou(java.util.Collections.<String>emptySet());
        assertEquals(1, countTagged());
    }

    @Test
    public void cancelAllClearsTaggedPops() {
        notifier.updateStatus(new AgentStatus.Snapshot(
                AgentStatus.State.READY, "Ready", null));
        notifier.post("ses_a", "r1", AgentAttention.Kind.NEEDS_YOU,
                "Needs you", "Allow bash?");
        notifier.post("ses_b", null, AgentAttention.Kind.DONE,
                "Done", "Other finished");
        notifier.cancelAll();
        assertEquals(0, countTagged());
        assertNotNull(findActive(null, AgentNotifier.STATUS_NOTIFICATION_ID));
    }

    @Test
    public void doneTitleUpdateReplacesBodyInPlace() {
        notifier.post("ses_a", null, AgentAttention.Kind.DONE,
                "Done", "New session finished");
        StatusBarNotification first = findActive(AgentNotifier.TAG, null);
        assertNotNull(first);
        int id = first.getId();

        notifier.updateDoneTitle("ses_a", "Fix tests");

        StatusBarNotification updated = findActive(AgentNotifier.TAG, null);
        assertNotNull(updated);
        assertEquals(id, updated.getId());
        assertEquals(1, countTagged());
        assertEquals("Fix tests finished",
                Shadows.shadowOf(updated.getNotification()).getContentText().toString());
        assertEquals("Samura \u00b7 Done",
                Shadows.shadowOf(updated.getNotification()).getContentTitle().toString());

        // unchanged title is a no-op
        notifier.updateDoneTitle("ses_a", "Fix tests");
        assertEquals("Fix tests finished",
                Shadows.shadowOf(findActive(AgentNotifier.TAG, null)
                        .getNotification()).getContentText().toString());
    }

    @Test
    public void doneTitleUpdateSkipsFailedAndDismissedPops() {
        notifier.post("ses_a", null, AgentAttention.Kind.DONE,
                "Finished with an error", "boom");
        notifier.updateDoneTitle("ses_a", "Fix tests");
        assertEquals("boom", Shadows.shadowOf(
                findActive(AgentNotifier.TAG, null).getNotification())
                .getContentText().toString());

        notifier.post("ses_b", null, AgentAttention.Kind.DONE,
                "Done", "New session finished");
        notifier.cancelSession("ses_b");
        notifier.updateDoneTitle("ses_b", "Fix tests");
        assertEquals(1, countTagged());
    }

    private StatusBarNotification[] active() {
        StatusBarNotification[] active = notificationManager.getActiveNotifications();
        return active == null ? new StatusBarNotification[0] : active;
    }

    private StatusBarNotification findActive(String tag, Integer id) {
        for (StatusBarNotification sbn : active()) {
            if (tag == null ? sbn.getTag() == null : tag.equals(sbn.getTag())) {
                if (id == null || id == sbn.getId()) return sbn;
            }
        }
        return null;
    }

    private int countTagged() {
        int count = 0;
        for (StatusBarNotification sbn : active()) {
            if (AgentNotifier.TAG.equals(sbn.getTag())) count++;
        }
        return count;
    }
}
