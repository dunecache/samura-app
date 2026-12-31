# Agent notifications and foreground status — design

Date: 2026-12-17 · Status: draft for owner approval (revised: sticky status
+ transient pop; automatic wakelock) · Tracker: new parent "Agent
notifications" + child tickets on `dunecache/samura` (published with
`to-tickets`).

## Why

Agent turns can run for minutes. Users background Samura (switch to another
app or lock the screen) while the agent works, then have no signal that it
either **finished** or is **blocked waiting for them** (an Allow-tool
permission card). Today `TermuxService` forwards backend events only to an
attached `HomeActivity`; with no activity attached the events are dropped
(`TermuxService.java:129-170`).

The only notification today is the Termux foreground notification. It was
built for a terminal: it shows `N sessions`, an **Acquire wakelock** toggle,
an **Exit** action, and appends `(wake lock held)` to the text
(`TermuxService.java:1149-1209`). Samura never creates a `TermuxSession` and
never acquires the wakelock itself (the only callers are the notification
action and the `termux-wake-lock` command), so in practice it permanently
reads `0 sessions`; the toggle controls a lock the app does not need; and
Exit tears down the ACP backend.

The restructure spec already assigns the permission-notification duty to
the service: on `session/request_permission` it "posts a notification so the
user can return and answer"
(`docs/superpowers/specs/2026-12-13-acp-backend-restructure-design.md:340-347`).
That was never built. This design builds it, replaces the Termux
notification with a live Samura status that stays in the shade, adds a
transient pop when the agent needs the user, and makes the wakelock
automatic and turn-scoped.

## What it is (owner words)

The notification **stays** and tracks the agent: running, waiting for a
permission, done, error. When I've left the app (another app is foreground,
or the screen is off) and the agent either **finished** a turn or **needs
me** (a permission card is waiting), it also **pops** — heads-up,
sound/vibrate, including with the screen off. Tapping a notification takes
me back to **that session**, with the pending answer card shown if there is
one. While I'm looking at the app, the status still updates but nothing
pops.

So: two notifications. One sticky status (the foreground notification) and
one transient pop. The sticky one is what stays.

The wakelock is automatic: held only while a turn is actually running,
released when it finishes or blocks waiting for me.

## Goals

1. Replace the Termux foreground notification with a sticky status that
   tracks the agent: `Starting`, `Ready`, `Agent running`, `Waiting for
   you`, `Done`, `Finished with an error`.
2. On a permission request while the user is away (or when the user leaves
   with one still unanswered), post a transient "Needs you" heads-up.
3. On turn completion while the user is away, post a transient "Done"
   heads-up.
4. Suppress pops while a `HomeActivity` is resumed; the sticky status still
   updates.
5. Tapping either notification opens `HomeActivity` on the relevant session
   and presents any pending permission card.
6. Survive activity destruction: both notifications are owned by
   `TermuxService`, which outlives the activity and is a foreground service.
7. Clear a session's pop when the user returns to/answers it; keep pops for
   sessions the user hasn't seen. The sticky status updates in place.
8. Keep both decision policies pure and unit-tested (repo pattern:
   `ActiveSessionGuard`, `ConfigChips`, `PendingPermissions`).
9. Two agent pop channels so the user can tune each; both are heads-up.
   The status channel is low importance and silent.
10. Hold a partial wakelock automatically only while at least one turn is
    running; release on finish, cancel, error, permission wait, and service
    destroy. No Wi-Fi lock. No battery-optimization prompt from a turn.

## Non-goals

- **Free-text "questions" from the agent.** ACP exposes no proven question
  reverse-request; the first-screen spec already lists question cards as
  unverified (`2026-12-13-first-screen-design.md` non-goals). If OpenCode's
  question tool reaches ACP as its own method, wiring it is a separate
  backend ticket (a probe first). v1 "needs you" = permission requests.
- **Inline Allow/Reject actions on the notification.** Answering without
  seeing the tool-call detail is risky; v1 opens the card.
- **A separate notification per subagent/task.** Subagent completion rides
  inside the session's turn/permission events; no extra trigger.
- **Progress, elapsed time, token counts, or a session list in the status.**
  The status shows the state and the relevant session/tool title, nothing
  more.
- **One notification that both sticks and pops.** Impossible cleanly: a
  low-importance ongoing notification cannot heads-up, and a high-importance
  one would pop on `Agent running` too. We keep the two layers.
- **Manual wakelock control or a Wi-Fi lock.** The wakelock is automatic
  and power-only.
- **Notification settings UI / snooze / mute.** OS channel controls only.
- **Auto-stopping the service when idle.** Stop stays explicit.
- **Foreground detection beyond "a HomeActivity is resumed."** Multi-window
  both-resumed is accepted as "watching."

## Anti-goals (fail even if it works)

- Popping while the user is actively watching (noise, trains dismissal).
- Popping on a user-initiated **cancel** (they stopped it; they know).
- Dropping a pending permission because the activity was destroyed.
- A notification that opens a **fresh empty session** instead of the
  notified one.
- A stale pop that never clears after the user answers.
- A sticky status that reads `0 sessions` or exposes a wakelock toggle or
  Exit.
- A sticky status stuck on `Waiting for you` / `Done` after the user has
  answered or acknowledged it.
- Two pops for the same event, or a pop for a session that already has a
  newer one.
- A wakelock held while the agent is idle or waiting for a permission.
- A battery-optimization system dialog triggered by a turn.
- The service stopping itself because `updateNotification()` sees no
  sessions or tasks.

## Constraints (binding, from the code)

- **Service owns the backend; the activity listener is null while paused.**
  `HomeActivity` registers `mBackendListener` in `onResume` and clears it in
  `onPause` (`HomeActivity.java:866-884`, `tryRegisterListener`/
  `clearListener`). Notification triggers must live in the service's own
  `mBackendListener`, not the driver.
- **`onPromptFinished` carries the session id and stop reason/error**
  (`BackendListener.java:18-24`).
- **`onPermissionRequest` carries `raw` including
  `params.toolCall.{name,title}`** — use the title for the notification text.
- **`HomeActivity` always starts a fresh session on connect**
  (`handleSessionOnConnect`, `HomeActivity.java:970-992`); a deep link must
  override this path.
- **`HomeActivity` has no `launchMode`** in the manifest. Reuse the instance
  with `FLAG_ACTIVITY_CLEAR_TOP | FLAG_ACTIVITY_SINGLE_TOP` + `onNewIntent`,
  or set `singleTask`; builder settles (recommend the intent flags to avoid
  changing launcher behavior).
- **`targetSdkVersion=28`** (`gradle.properties:19`): no runtime
  `POST_NOTIFICATIONS` request is required; on Android 13+ the OS shows the
  permission prompt when the first channel is created. Add the manifest
  permission defensively for a future target bump; do not build a request
  flow in v1.
- **Plain framework Views, JUnit4 pure helpers**, CI is the build/test
  evidence path (repo rule). No local Gradle build as proof.
- **The service already creates its foreground channel** in
  `setupNotificationChannel()` (`TermuxService.java:1211-1216`); add the
  status and agent channels there.
- **A foreground service must keep a notification for its whole lifetime,
  and a channel's importance is fixed when it is created.** The sticky
  status is that notification. The pops must be separate high-importance
  notifications, not a mutation of the status.
- **The wakelock today is manual and terminal-shaped.**
  `actionAcquireWakeLock()` (`TermuxService.java:670-697`) takes a
  `PARTIAL_WAKE_LOCK` plus a `WIFI_MODE_FULL_HIGH_PERF` Wi-Fi lock and
  requests battery-optimization exemption; `buildNotification()` exposes a
  toggle and raises priority while held. Samura never calls the acquire
  action.
- **`updateNotification()` self-stops the service** when no wakelock,
  sessions, or tasks exist (`TermuxService.java:1219-1226`). Samura always
  has zero sessions/tasks, so this path must be removed or reworked before
  the status uses it.
- **Prompt lifecycle is observable in the service:** start at
  `samuraSendPrompt` (`TermuxService.java:297-299`), permission wait at
  `onPermissionRequest` (`:143-147`), answer at `samuraAnswerPermission`
  (`:305-307`), finish/cancel/error at `onPromptFinished` (`:149-152`).
- **Multiple sessions and multiple permissions are possible.** The status
  needs a precedence rule; the wakelock needs a pending-permission count
  per session, not a boolean.

## Approaches considered

### Attention pop

1. **Service-owned attention monitor — CHOSEN (owner-picked 2026-12-17).**
   `TermuxService` observes backend events itself, tracks whether a
   `HomeActivity` is resumed, and posts pops. It is the only component that
   survives backgrounding and activity death, and the restructure spec
   already places permission notification duty there.
2. **Activity-owned notifier.** `HomeActivity` posts on its own
   `onPause`/event. Simpler (all state is local) but dies when Android
   reclaims the activity and cannot notify after the app is swiped away —
   fails the pocket case.
3. **Make the sticky status itself the pop.** Rejected: a low-importance
   ongoing notification cannot heads-up; a high-importance one would pop on
   every state change, including `Agent running`.

### Status + pop shape

1. **Static presence + pop.** The sticky one says only `Samura is running`;
   pops carry all state. Rejected by the owner: the status should track the
   agent, not sit still.
2. **Sticky status + separate transient pop — CHOSEN (owner-picked
   2026-12-17).** The status is the live surface; the pop is the attention
   event.
3. **One notification that both sticks and pops.** Rejected (see above).

### Wakelock

1. **Manual toggle (status quo).** Rejected: Samura never uses it, and it
   is terminal-shaped.
2. **Automatic turn-scoped wakelock — CHOSEN.** Held only while a turn is
   actually running.
3. **No wakelock.** Rejected: a long tool run with the screen off can stall,
   the exact case Termux's wakelock existed for.

## What it looks like

The sticky status, through its states:

```
┌──────────────────────────────────────────┐
│ [icon] Samura · Starting                  │
│ [icon] Samura · Ready                     │
│ [icon] Samura · Agent running             │
│ [icon] Samura · Waiting for you — Allow bash? │
│ [icon] Samura · Done — <session>          │
│ [icon] Samura · Finished with an error    │
└──────────────────────────────────────────┘
```

It stays in the shade and updates in place; one `Stop` action. Silent, low
importance.

The transient pops, only while the user is away:

```
┌──────────────────────────────────────────┐
│ [icon] Samura · Needs you                 │
│ Allow bash?                               │
│ Tap to review and answer                  │  ← heads-up, sound/vibrate
└──────────────────────────────────────────┘

┌──────────────────────────────────────────┐
│ [icon] Samura · Done                      │
│ <session title> finished                  │  ← heads-up, sound/vibrate
└──────────────────────────────────────────┘
```

While the user is watching: the status updates, the pops are not posted.

## How it works

### 1. Sticky status notification

- The foreground notification. One ID (reuse `TERMUX_APP_NOTIFICATION_ID` or
  a new Samura id; builder call), channel `samura_status`,
  `IMPORTANCE_LOW`, silent, ongoing, no timestamp.
- Content title `Samura`; content text from the status policy; small icon
  `ic_service_notification`; brand color.
- Content intent: a deep link to the session that produced the current
  status (`WAITING` > `RUNNING` > `DONE`/`ERROR`, most recent first); for
  `STARTING` / `READY` / `SETUP_FAILED`, a normal `HomeActivity` launch
  (whether a setup failure opens the setup screen is a builder call). It
  does not follow `setAgentUiSession`; the status always opens the session
  that produced its state.
- One action: **Stop** (`ACTION_STOP_SERVICE`), replacing Exit. No wakelock
  action, no session/task counts, no priority change when a lock is held.
- `runStartForeground()` posts it in `onCreate`/`onStartCommand` as
  `Starting`; it updates from service events thereafter.
- Rework `updateNotification()`: it must rebuild the status and never
  self-stop. Service stop happens only through the Stop action or
  `requestStopService()`.
- Remove the unused wakelock strings/actions from the notification path
  (the constants and legacy actions may stay for upstream compatibility;
  builder call).

**Status policy — `backend/AgentStatus.java`** (name builder call). A pure
state helper, unit-tested. State:

```
enum State { STARTING, READY, RUNNING, WAITING, DONE, ERROR, SETUP_FAILED }
```

Inputs are the same service events as the pop policy, plus backend readiness
from `ProvisioningState` (`Phase.READY` / `Phase.FAILED`) and an
"acknowledged" signal (the user opened the app from outside or tapped the
notification). Precedence when sessions disagree:

1. `WAITING` — any session has an unanswered permission.
2. `RUNNING` — any turn is in flight and no permission is pending.
3. `SETUP_FAILED` — the backend could not be provisioned/started.
4. `DONE` / `ERROR` — the most recent turn ended, nothing is running or
   pending.
5. `READY` — backend ready, nothing else.
6. `STARTING` — backend not ready yet.

Text:

| State | Text |
|---|---|
| STARTING | `Starting` |
| READY | `Ready` |
| RUNNING | `Agent running` |
| WAITING | `Waiting for you — Allow <tool>?`; with more than one, `Waiting for you — <n> permissions` |
| DONE | `Done — <session title>` |
| ERROR | `Finished with an error` (or the error text) |
| SETUP_FAILED | `Setup failed` |

- The session/tool title comes from the most recent event that produced the
  state. Fallbacks: tool title → name → `"tool"`; session title →
  `"Session"`.
- `DONE` / `ERROR` persists while the user is watching. It becomes `READY`
  when the user opens the app from outside (or taps the notification) or a
  new turn starts; it does not auto-revert just because the user is already
  watching.
- `WAITING` → `RUNNING` when the last pending permission is answered and
  the turn resumes; → `DONE` if the turn ends.

### 2. Transient pop notification

- Channels, created in `setupNotificationChannel()`:
  - `samura_agent_needs_you` — `IMPORTANCE_HIGH` (heads-up, sound/vibrate).
  - `samura_agent_done` — `IMPORTANCE_HIGH` (heads-up, sound/vibrate;
    owner chose both to pop).
- One notification per session. Keep
  `Map<String,Integer> sessionId → notificationId` with a base offset (e.g.
  `2000`) so ids are stable and collision-free. Group key
  `samura_agent`; a group summary is optional (builder call).
- Post with `R.drawable.ic_service_notification`, brand color, content
  title `Samura · <heading>`, content text `<body>` from the pop policy,
  `setAutoCancel(true)`, and a `PendingIntent` to `HomeActivity` with
  `EXTRA_SESSION_ID` (and `EXTRA_REQUEST_ID` when known) using
  `FLAG_ACTIVITY_CLEAR_TOP | FLAG_ACTIVITY_SINGLE_TOP` (+ `IMMUTABLE` on
  API 23+). The session title comes from the persisted registry /
  `session/list` snapshot; the notifier does not invent one.
- Replace a session's existing pop on a newer event for that session.
- Cancel on answer, on the user opening that session, and on cancel.
- Post only when `uiResumed == false`. The status still updates.

### 3. Automatic turn-scoped wakelock

- Pure policy (name/placement builder call, e.g.
  `backend/TurnWakeLockPolicy`): per-session in-flight prompt plus a
  pending-permission **count**. Events `onPromptStarted`,
  `onPermissionRequested`, `onPermissionAnswered`, `onPromptFinished`,
  `onServiceDestroy`; `shouldHold()` = any session has an in-flight prompt
  and a pending-permission count of zero.
- Android wrapper owns `PowerManager.WakeLock` (`PARTIAL_WAKE_LOCK`,
  `samura:turn`). Acquire on transition `false → true`, release on
  `true → false`.
- Service wiring: `samuraSendPrompt` → started; `onPermissionRequest` →
  requested; `samuraAnswerPermission` → answered; `onPromptFinished` →
  finished; `onDestroy` → destroy.
- No Wi-Fi lock. No battery-optimization request in this path. (If we ever
  want the exemption, ask once in setup; v1 does not.)
- Defensive max-hold timeout (e.g. one hour) is a builder call; every normal
  terminal path releases first.
- No UI and no notification text change; log only.

### 4. Foreground + shown-session tracking (activity → service)

`HomeActivity` already flips `mResumed` in `onResume`/`onPause`. Add two
binder calls on `TermuxService`:

- `setAgentUiResumed(boolean)` — called in `onResume(true)` / `onPause(false)`.
  The service holds `uiResumed` (volatile). `uiResumed == true` is the sole
  pop-suppression condition: another app foreground or screen off both drive
  `onPause`, so `false` covers the owner's two away cases. (Optional
  defensive extra: also treat `PowerManager.isInteractive()==false` as away;
  not required.)
  - Push the current state on bind: `HomeActivity.onServiceConnected` calls
    `setAgentUiResumed(mResumed)` so the service never assumes "away" during
    a cold start where `onResume` beat `onServiceConnected`.
  - Do not treat a configuration change as away: skip the `onPause` push
    when `isChangingConfigurations()`, and debounce the remaining
    `onPause(false)` by ~750 ms, cancelled by a quick `onResume(true)`. A
    rotation or transient pause must not fire a pop.
- `setAgentUiSession(String sessionId)` — called whenever the active session
  is adopted/switched (`switchToSession`, poll adoption, delete reset). Lets
  the service clear the shown session's pop on resume. It does not retarget
  the status deep link; the status always opens the session that produced
  its current state.

### 5. Pop policy — `backend/AgentAttention.java`

Stateless decision helper, unit-tested like `ActiveSessionGuard`:

```
enum Event { PERMISSION, FINISHED, FAILED, CANCELLED }
enum Kind  { NEEDS_YOU, DONE, NONE }

/** heading + body are the notification's content title/text. */
Decision decide(Event event, String toolTitle, String sessionTitle,
                String errorMessage, boolean uiResumed)
```

Rules:

| Event | uiResumed | Decision |
|---|---|---|
| PERMISSION | true | NONE (card is on screen) |
| PERMISSION | false | NEEDS_YOU, heading `Needs you`, body `Allow <toolTitle>?` |
| FINISHED | true | NONE |
| FINISHED | false | DONE, heading `Done`, body `<sessionTitle> finished` |
| FAILED | true | NONE |
| FAILED | false | DONE, heading `Finished with an error`, body `<errorMessage>` (fallback `Finished with an error`) |
| CANCELLED | any | NONE (and clear that session's pop) |

`sessionTitle` falls back to `"Session"` when the service has no title for
the id. `errorMessage` falls back as shown.

A companion rule the service applies on pause (see §7): if the user leaves
with an unanswered permission, that is a NEEDS_YOU for that session.

### 6. Service wiring — `TermuxService`

Extend the service's own `mBackendListener` (independent of the driver):

- `onPermissionRequest(...)`: forward to driver as today; update the status
  (WAITING); then, if `!uiResumed`, post a pop via
  `agentNotifier.onEvent(sessionId, PERMISSION, toolTitle(raw))`.
- `onPromptFinished(...)`: forward to driver; update the status; classify:
  - the service recorded a **user-initiated** cancel for this session
    (`samuraCancelPrompt` sets a per-session flag, cleared on finish) →
    `CANCELLED`
  - any other `"cancel"` / non-normal stop reason or error → `FAILED`
    (backend-initiated cancels and timeouts are worth a pop)
  - else → `FINISHED`
  then, if `!uiResumed`, `agentNotifier.onEvent(...)`. The backend must pass
  an explicit success/failure outcome (extend `BackendListener` /
  `SamuraBackend`); do not infer failure from the stop-reason string.
- **Backend handle loss / restart:** `SamuraBackend`'s watcher can respawn a
  dead ACP handle without emitting a finish for the in-flight turn. The
  service must synthesize `FAILED` for every in-flight session on handle
  loss/restart: release the wakelock, move the status to `ERROR`, and post a
  pop if away. Otherwise the status sticks on `Agent running` and the lock
  stays held until the defensive timeout.
- **Backend readiness:** drive the status from `ProvisioningState`
  (`Phase.READY` / `Phase.FAILED`), not the free-form `onStatus` string.
  A failed provision/start shows `Setup failed`.
- `samuraSendPrompt(...)`: update the status (RUNNING); acquire the wakelock.
- `samuraAnswerPermission(...)`: after answering, tell the notifier to
  cancel that session's pop (it may be replaced by a later Done); update the
  status; re-acquire the wakelock if this turn resumes.
- `setAgentUiResumed(false)`: **re-evaluate pending permissions across all
  sessions** — pending permission snapshots already carry every session's
  request (`AcpClient.pendingPermissionSnapshots()`). Post/refresh NEEDS_YOU
  for each session with an unanswered permission. This closes both gaps: a
  permission that arrived while the user was watching and they then
  backgrounded without answering, and a permission left unanswered in a
  session the user switched away from.
- `setAgentUiResumed(true)` / `setAgentUiSession(id)`: cancel the shown
  session's pop; update the status.
- Backend readiness / `onStatus`: update the status (`Starting` → `Ready`).

The notifier keeps a per-session set of pending permission request ids so
"answer" only clears when that session has no other unanswered permission
left; the authoritative source is `AcpClient.pendingPermissionSnapshots()`,
reconciled on answer and on pause.

### 7. Deep link — `HomeActivity`

- Parse `EXTRA_SESSION_ID` / `EXTRA_REQUEST_ID` from the launch intent in
  `onCreate` and from `onNewIntent` (add the override). Store a pending
  target; do not switch until the service is bound **and the backend is
  ready** — `samuraLoadSession` is a no-op while `mSamuraBackend == null`
  (`TermuxService.java:273-275`), so switching on bind alone would land on
  the right id with an empty timeline (the "fresh empty session" anti-goal).
- **Cold-start call:** hold the target through startup/provisioning (show
  the existing starting UI); once the backend is available, load the target
  session instead of creating a fresh one — the same way
  `handleSessionOnConnect` already supersedes the backend's startup
  `loadOrNew()`. Reuse/generalize the existing new-session poll path to wait
  for backend availability then load. Clear the target on success.
- In `handleSessionOnConnect`, if a pending target exists and is in the known
  session list (persisted registry or agent `session/list` snapshot) after
  readiness, call `switchToSession(target)` (or `samuraLoadSession` if the
  backend auto-loaded a different active id) instead of the fresh-session
  path. If the target is gone/unloadable, fall back to the normal
  fresh-session behavior with a toast/status.
- After switching, `presentPendingPermissionSnapshots()` (already called by
  `switchToSession`) renders the card; optionally scroll to it. Clear the
  pop for that session once shown.
- Re-tapping while already showing that session just re-presents snapshots.
- Opening the app from outside (or tapping a notification) acknowledges
  `DONE` / `ERROR` and moves the status back to `READY`; a finish while the
  user is already watching keeps `DONE` / `ERROR` until the next turn.

### 8. Notification permission (Android 13+)

Add `<uses-permission android:name="android.permission.POST_NOTIFICATIONS" />`
to the manifest for forward-compat. With `targetSdk 28` no runtime request
is coded; the OS prompts when the `needs_you` channel is first created. If
the user denies, pops silently don't show (acceptable v1; a settings hint is
a later ticket). The sticky status is the foreground notification and is
subject to the same OS behavior.

### 9. Clearing, stale notifications, and process death

Pending permissions live only in the live `AcpClient` map; posted
notifications are system-owned and outlive the process. So a pop must never
outlive its pending request:

- Tag every pop (constant tag, e.g. `samura_agent`).
- `TermuxService.onDestroy()` (and explicit stop) cancels all pops
  (best-effort) and releases the wakelock.
- On service start, reconcile: cancel any surviving pops carrying our tag
  (via `NotificationManager.getActiveNotifications()` on API 23+, guarded
  for minSdk 21) before posting new ones. This covers an abrupt process kill
  where `onDestroy` never ran. The sticky status is recreated by
  `startForeground`.
- Tapping a stale/unknown-session pop falls back per §7 (toast, fresh
  session) and the start reconciliation clears it.

| Moment | Sticky status | Pop |
|---|---|---|
| Backend ready | `Ready` | — |
| Prompt starts | `Agent running` | — |
| Permission request, watching | `Waiting for you` | none |
| Permission request, away | `Waiting for you` | Needs you |
| Permission answered, turn resumes | `Agent running` | cancel that session's |
| Permission answered, turn ends | `Done` | cancel |
| Prompt finished, watching | `Done` | none |
| Prompt finished, away | `Done` | Done |
| Prompt failed, away | `Finished with an error` | Error pop |
| User cancels turn | `Ready` / next state | cancel that session's, post nothing |
| User opens the app | `DONE`/`ERROR` → `Ready` | cancel shown session's |
| Service destroyed / next start | recreated | cancel all tagged pops; release wakelock |

| Wakelock moment | Effect |
|---|---|
| Prompt starts | acquire |
| Permission request arrives | release if no other turn is running |
| Permission answered | acquire if this turn resumes |
| Prompt finishes / cancels / errors | release if no other turn is running |
| Service destroyed | release |

### 10. Builder-check calls (settled as the builder's, not the owner's)

- **Cold-start deep link** (§7): hold target until backend ready, then load
  instead of fresh session; unknown target falls back with a status.
- **Pause re-evaluation** (§6): covers every session with an unanswered
  permission, not just the shown one.
- **Stale pops** (§9): tagged, cancelled on service destroy and reconciled
  on next start.
- **Subagent permission session id**: v1 treats the reverse request's
  `sessionId` as authoritative; an id the UI cannot load falls back per §7.
  Builder should probe during implementation whether subagent permission
  requests report a child session id the UI does not know; if so, settle
  parent-mapping or suppression then (does not change the notification
  triggers).
- **Sticky status is global**, with the precedence in §1; pops are
  per-session.
- **Status intent target** is the session that produced the state
  (`WAITING` > `RUNNING` > `DONE`/`ERROR`); `setAgentUiSession` does not
  retarget it.
- **`DONE` / `ERROR` persists while watching** and reverts to `READY` on an
  app-open from outside (or a notification tap) or a new turn.
- **Provisioning failure** is a distinct `SETUP_FAILED` state driven by
  `ProvisioningState`, not `Starting` forever.
- **Mid-turn backend death** synthesizes `FAILED` for in-flight sessions
  (release lock, status error, pop if away).
- **Prompt outcome is typed** (explicit success/failure from
  `SamuraBackend`), not inferred from the stop-reason string.
- **Stop action** on the status; no Exit. If the builder prefers zero
  actions, move Stop in-app — but the default is the notification action.
- **Both pops heads-up**; the Done channel is high importance.
- **Wakelock released on permission wait**, re-acquired on answer; use a
  pending-permission **count** per session, not a boolean.
- **Pending-permission source of truth** is
  `AcpClient.pendingPermissionSnapshots()`; the notifier's per-session
  request-id set is a cache reconciled against the snapshots on answer and
  on pause.
- **Notification body text**: Done shows `<session title> finished`; Failed
  shows the error message; both fall back as specified in §5.
- **Initial `uiResumed` push on bind**, and `onPause` debounced / ignored
  during configuration changes.
- **User-initiated cancel is tracked explicitly**, not inferred from the
  stop-reason string.
- **`updateNotification()` never self-stops.**
- **No Wi-Fi lock; no battery-optimization prompt in the turn path.**

## What's left to the builder

- Exact placement/names of `AgentAttention`, `AgentStatus`, `AgentNotifier`,
  and the wakelock policy; whether the notifier folds into `TermuxService`.
- Sticky status notification ID and whether to reuse
  `TERMUX_APP_NOTIFICATION_ID`.
- Group summary vs plain per-session pops.
- Whether `Done` includes a short final-message snippet (would need the
  service to track the last `agent_message_chunk`; v1 says no).
- Scroll-to-permission-card behavior on deep link.
- Localized strings and channel names.
- Which session's tool title to show when two permissions are pending at
  once (recommend: most recent request).
- Defensive screen-interactive check vs relying on `onPause` alone.
- The subagent-session-id probe noted in §10.
- Wakelock safety timeout (if any) and lock tag.
- Whether to delete the now-unused Termux wakelock strings/actions or leave
  them for upstream compatibility.
- Exact status text for `STARTING` vs `READY` (and whether `STARTING` is
  worth a distinct state).
- Exact API shape for the typed prompt outcome (new `BackendListener`
  method vs an enum argument) and the handle-loss callback.
- Whether `SETUP_FAILED` opens the setup screen or plain `HomeActivity`.

## Testing

Unit tests (`app/src/test`, JUnit4) for `AgentAttention`:

- permission + away → NEEDS_YOU with heading `Needs you`, body `Allow <tool>?`
- permission + resumed → NONE
- finished + away → DONE with body `<session title> finished`
- finished + resumed → NONE
- failed + away → DONE, heading `Finished with an error`, body the error
- cancelled → NONE
- tool title fallback (title → name → `"tool"`)
- session title fallback (`"Session"`), error-message fallback

Unit tests for `AgentStatus`:

- starting → ready
- provisioning failure → setup failed
- prompt start → running
- permission request → waiting (with tool title; multiple → count)
- answer last permission, turn resumes → running
- answer last permission, turn ends → done
- finish away → done; fail → error
- precedence: waiting beats running beats setup-failed beats done/error
  beats ready
- done/error persists while watching; → ready on app-open acknowledgment
- multiple sessions: one waiting, one running → waiting
- text fallbacks (tool, session, error)

Unit tests for the wakelock policy:

- prompt start → hold
- permission request → release when no other turn is running
- permission request → still hold when another turn is running
- two outstanding permissions in one session: answer one → still released
- answer the last one → re-acquire
- finish/cancel/error → release
- two sessions: one waiting, one running → hold
- service destroy → release

On-device verification (CI build + manual, per repo rule):

- Sticky status goes `Starting` → `Ready`; no `0 sessions`, no wakelock
  toggle, no Exit; Stop stops the service and backend.
- Background the app, send a prompt: status `Agent running`, Done pops;
  screen-off variant.
- Trigger a bash permission (`bash=ask`), background **before** the request
  and **after** it arrives: status `Waiting for you`, Needs-you pops in both
  cases.
- Leave an unanswered permission in session A, switch to B, background;
  confirm A's Needs-you still fires (cross-session pause rule) and the
  status says waiting.
- Tap the status and each pop: lands on the right session; permission card
  shown.
- Tap a notification during cold start/provisioning: ends on the right
  session, not a fresh one.
- Answer the card: pop clears; status moves to running/done.
- Swipe the app away while a prompt runs; confirm the pop still fires.
- Kill the process with a Needs-you showing; reopen: the stale pop is gone
  (start reconciliation).
- Android 13+ first-run notification prompt appears.
- Watching the app: status updates, no pops on finish or permission.
- `dumpsys power` shows the partial wakelock only during a running turn,
  released on permission wait and finish; no Wi-Fi lock; no
  battery-optimization dialog appears mid-turn.
- Break provisioning: the sticky status shows `Setup failed`, not
  `Starting` forever.
- Kill the ACP handle mid-turn: status goes to error, the wakelock releases,
  and an error pop appears when away.
