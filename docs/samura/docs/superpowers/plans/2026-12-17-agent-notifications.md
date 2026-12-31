# Samura agent status and notifications — implementation plan (delta)

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Finish hardening the existing agent status/notification implementation so it matches the approved design: sticky status, transient away pops, typed prompt outcomes, session deep links with cold-start readiness, and an automatic turn-scoped wakelock.

**Architecture:** The service-owned baseline already exists in the `app/` repo. `TermuxService` owns notification/wakelock state; pure policies live in `com.termux.app.backend` (`AgentAttention`, `AgentStatus`, `TurnWakeLockPolicy`); `com.termux.app.AgentNotifier` owns channels/pops and will also own the sticky status notification. This plan is a **delta** against that baseline, not a clean-slate rewrite. The backend expands its nested typed `PromptOutcome` for cancellation, discards terminal-session pending requests, and keeps the existing handle-loss callback. `AgentStatus`/`TurnWakeLockPolicy` gain order-preserving snapshot reconciliation; `TermuxService` serializes state and syncs the wakelock from snapshots; `HomeActivity` uses typed outcomes and acknowledges status separately from presence.

**Tech Stack:** Java, Android framework Notifications/Views, Gradle, JUnit4, Robolectric. CI runs `./gradlew test` in `app/`.

**Spec:** `docs/superpowers/specs/2026-12-17-agent-notifications-design.md`

## Global Constraints

- `app/` is the Android app repo (its own git repo, ignored by the outer docs repo). Implement under `app/`; task header paths are from the outer root (`app/app/src/...`), inside the app repo they are `app/src/...`. Use `git -C app ...` for git commands.
- **Baseline already contains notification work (#46/#49/#50/#51, including question/elicitation support #52)** in the committed tree at `57b2b33`:
  - `app/app/src/main/java/com/termux/app/AgentNotifier.java`
  - `app/app/src/main/java/com/termux/app/backend/AgentAttention.java`
  - `app/app/src/main/java/com/termux/app/backend/AgentStatus.java`
  - `app/app/src/main/java/com/termux/app/backend/TurnWakeLockPolicy.java`
  - integration in `TermuxService`, `HomeActivity`, `BackendListener`, `SamuraBackend`, `AcpClient`, manifest, strings, and policy tests.
  **Do not reset or discard this work.** Adapt these files in place. Preserve existing elicitation/question (`QUESTION`, `PendingElicitation`, `answerElicitation`) behavior.
- `targetSdkVersion=28`, `minSdkVersion=21`, `compileSdkVersion=36`. `POST_NOTIFICATIONS` is already in `AndroidManifest.xml`; keep it, and do **not** add a runtime request flow.
- Plain framework Views and JUnit4/Robolectric tests only. Pure policy decisions stay free of Android imports; `AgentAttention.toolTitle*`/parsers may use `org.json`.
- Work is owned by `TermuxService`; it must keep working with no `HomeActivity` attached. `HomeActivity`'s listener is cleared on pause; notification triggers live in the service's own listener.
- Two notification layers: low-importance ongoing status (`samura_status`) and separate high-importance transient pops (`samura_agent_needs_you`, `samura_agent_done`). Channel importance is immutable; create in `AgentNotifier.createChannels` / `setupNotificationChannel`.
- Pops only while `uiResumed == false`; status still updates while watching. No pops on user-initiated cancel.
- Status deep link targets the session that produced the current state (`WAITING > RUNNING > DONE/ERROR`); `SETUP_FAILED` opens `SetupActivity`; `STARTING`/`READY` open `HomeActivity` with no session. Cold-start links wait for backend readiness; unknown targets fall back with a status.
- Wakelock: automatic `PARTIAL_WAKE_LOCK` only while at least one session has an in-flight prompt and zero pending permissions/questions. No Wi-Fi lock, no battery-optimization request in this path, release on wait/finish/cancel/error/destroy, re-acquire on answer. Per-session pending **count**, not a boolean.
- `updateNotification()` must never self-stop the service. Stop only via the notification Stop action or explicit `requestStopService()`.
- Pending permissions/questions use `AcpClient.pendingPermissionSnapshots()`/`pendingElicitationSnapshots()` as source of truth; reconcile notifier/status/wakelock on answer and pause.
- Prompt outcome is typed (`BackendListener.PromptOutcome`), not inferred from stop-reason strings in `AgentAttention`. Backend handle loss synthesizes `FAILED` for every in-flight prompt.
- Status readiness is driven by `ProvisioningState` (`Phase.READY`/`Phase.FAILED`), not free-form `onStatus`.
- Keep legacy Termux wake-lock actions/constants and wake-lock UI strings for upstream compatibility, but not in the notification UI. `ACTION_STOP_SERVICE` remains the single notification action.
- Acknowledgment (`DONE`/`ERROR` → `READY`) is separate from presence. Rotation must not count as away or acknowledge. A finish while watching persists until the user opens from outside/taps a notification or starts a new turn.
- Do not commit unless the implementing session is explicitly asked to commit; each task lists a suggested commit for that case.

## Review Focus

- **Permission while away** — `onPermissionRequest` posts one `NEEDS_YOU` pop per session (`Allow <tool>?`); tap opens that session and presents the card. A permission arriving while watching, followed by leaving, re-evaluates all snapshots on pause.
- **Finished while away vs watching** — away yields a `DONE` pop with `<session title> finished`; watching yields none but sticky status shows `Done — <session title>` and persists until acknowledged or a new turn.
- **Typed failures and mid-turn ACP death** — JSON error, dead handle, `cancel` stop reason, non-normal stop reason (`max_tokens`/`max_turn_requests`/timeout), and unexpected handle loss all resolve to a failure pop when away; handle loss releases the lock and leaves status on `ERROR`, never stuck on `Agent running`.
- **User cancel** — `samuraCancelPrompt` only clears state if the session is in flight; it tracks user cancellation explicitly so the later backend completion does not pop or overwrite status. A backend-initiated cancel/non-normal stop that the user did not request is a failure pop.
- **Wakelock edge cases** — two pending permissions in one session: answering one keeps lock released; answering the last re-acquires; another running session keeps lock held; snapshot reconciliation keeps counts accurate.
- **Cold-start deep link** — tapping during provisioning waits for `Phase.READY` and lands on the target if known; unknown falls back; `SETUP_FAILED` status opens setup.
- **Self-stop landmine** — `updateNotification()` never calls `requestStopService()`; status updates are safe with zero sessions/tasks.
- **Sticky status content** — no session/task counts, no wakelock toggle, no Exit; one Stop action; silent low-importance ongoing status; sessionless states open `HomeActivity`, `SETUP_FAILED` opens `SetupActivity`.

## File Structure

Modify existing main sources under `app/app/src/main/java/com/termux/app/`:
- `backend/BackendListener.java` — expand nested `PromptOutcome` to `{SUCCESS, CANCELLED, FAILED}`.
- `backend/SamuraBackend.java` — classify stop reason into typed outcome; discard pending requests on terminal/cancel; keep watcher handle-loss callback.
- `backend/AcpClient.java` — add per-session discard helpers for pending permissions and elicitations.
- `backend/AgentAttention.java` — type-only prompt outcome classification; JSON-null-safe tool-title extraction; keep `QUESTION`/`pendingNotices`.
- `backend/AgentStatus.java` — order-preserving snapshot reconciliation; `isInFlight`.
- `backend/TurnWakeLockPolicy.java` — snapshot/count sync helpers.
- `AgentNotifier.java` — extract/build/update sticky status notification, `SetupActivity` content intent, string-resource channel names.
- `TermuxService.java` — state lock, notifier-owned status, sync wake counts, typed outcome mapping, guarded cancel, separate acknowledgment, setup-failed intent.
- `HomeActivity.java` — typed `onPromptFinished`; acknowledge separately from presence; verify deep-link/pending-card behavior.

Modify resources only as listed:
- `app/app/src/main/res/values/strings.xml` — add channel-name strings (`notification_action_stop` and `POST_NOTIFICATIONS` already exist).
- `app/app/src/main/AndroidManifest.xml` — verify `POST_NOTIFICATIONS` is present; no edit expected.

Tests:
- Modify: `app/app/src/test/java/com/termux/app/backend/AgentAttentionTest.java`
- Modify: `app/app/src/test/java/com/termux/app/backend/AgentStatusTest.java`
- Modify: `app/app/src/test/java/com/termux/app/backend/TurnWakeLockPolicyTest.java`
- Modify: `app/app/src/test/java/com/termux/app/backend/SamuraBackendTest.java`
- Modify: `app/app/src/test/java/com/termux/app/backend/AcpClientTest.java`
- Create: `app/app/src/test/java/com/termux/app/AgentNotifierTest.java`

---

### Task 1: Expand typed prompt outcome and discard terminal pending requests

**Files:**
- Modify: `app/app/src/main/java/com/termux/app/backend/BackendListener.java`
- Modify: `app/app/src/main/java/com/termux/app/backend/SamuraBackend.java`
- Modify: `app/app/src/main/java/com/termux/app/backend/AcpClient.java`
- Modify: `app/app/src/test/java/com/termux/app/backend/SamuraBackendTest.java`
- Modify: `app/app/src/test/java/com/termux/app/backend/AcpClientTest.java`

**Interfaces:**
- `BackendListener.PromptOutcome` remains nested; change to:
  ```java
  enum PromptOutcome { SUCCESS, CANCELLED, FAILED }
  ```
  Keep the legacy `onPromptFinished(String, String)` and default 3-arg `onPromptFinished(String, String, PromptOutcome)` delegating to it for compatibility.
- `SamuraBackend`:
  ```java
  static BackendListener.PromptOutcome classifyStopReason(String stopReason);
  ```
  `null`/blank/`end_turn` (trimmed, case-insensitive) → `SUCCESS`; `cancel` → `CANCELLED`; anything else (`max_tokens`, `max_turn_requests`, timeout, unknown) → `FAILED`.
- `AcpClient`:
  ```java
  public int discardPendingPermissions(String sessionId);
  public int discardPendingElicitations(String sessionId);
  ```
  Remove records whose `params.sessionId` matches; if `sessionId` is null/empty remove all pending records. Return the number removed. Preserve existing `pendingPermissionSnapshots()`/`pendingElicitationSnapshots()` behavior.

**Steps:**
- [ ] **Step 1: Update backend tests first**

In `SamuraBackendTest.java`:
- Add `volatile String promptStopReason = "end_turn";` to `FakeServer`/`FakeFactory`, use it in the gated and non-gated `session/prompt` result lines instead of hard-coded `end_turn`.
- Update existing assertions to `PromptOutcome.SUCCESS` where `end_turn` and `PromptOutcome.FAILED` for error/dead handle.
- Add:
  - `promptCancelStopReasonFiresCancelledOutcome` — factory `promptStopReason = "cancel"`, await outcome `CANCELLED` with reason `cancel`.
  - `nonNormalStopReasonFiresFailedOutcome` — `"max_tokens"` (and/or `"timeout"`) awaits `FAILED`.
  - `promptTerminalDiscardsPendingPermissionsForSession` — fake handle/client has pending requests for sessions A and B; finishing A's prompt leaves only B's snapshot.
  - Existing watcher handle-loss test keeps asserting `onBackendHandleLost()` fires once per live-handle death (no duplicate on respawn).
- In `AcpClientTest.java`:
  - Update no-op listener only if needed for the enum expansion.
  - Add tests that `discardPendingPermissions("ses_a")` removes only that session's requests and returns the count, `discardPendingPermissions(null)` removes all, and the elicitation equivalent behaves the same.

- [ ] **Step 2: Implement**

- Expand `BackendListener.PromptOutcome`; update Javadocs. Keep the default 3-arg method delegating to the legacy 2-arg method.
- In `SamuraBackend`:
  - Add `classifyStopReason`.
  - In `sendPrompt` result callback, compute `stop = r == null ? "end_turn" : r.optString("stopReason", "end_turn")` and call `onPromptDone(promptHandle, sessionId, stop, classifyStopReason(stop))`.
  - Keep error callback and dead-handle path using `PromptOutcome.FAILED`.
  - In `onPromptDone(AcpHandle h, String sessionId, String reason, PromptOutcome outcome)`: call `h.client().discardPendingPermissions(sessionId)` and `h.client().discardPendingElicitations(sessionId)` when the handle/client is available, then `listener.onPromptFinished(sessionId, reason, outcome)` and `scheduleTitleRefreshAfterPrompt(h, sessionId)`. (Ordering: discard before listener so any pause/answer reconciliation triggered by the callback sees terminal state.)
  - In `cancelPrompt(String sessionId)`: discard pending permissions/elicitations for that session on the current handle before `cancelSession(sessionId)`.
  - Do not clear `onBackendHandleLost` callback behavior; the service already synthesizes failure for running sessions on it.
- In `AcpClient`: implement the two discard methods against `pendingPermissions`/`pendingElicitations` using a key-removal list to avoid concurrent modification; guard null.

- [ ] **Step 3: Verify**

Run: `cd app && ./gradlew test --tests 'com.termux.app.backend.SamuraBackendTest' --tests 'com.termux.app.backend.AcpClientTest'`
Expected: all pass, including cancel/non-normal typed outcomes, per-session discard, and handle-loss callback.

- [ ] **Step 4: Suggested commit (only if explicitly asked)**

```bash
git -C app add app/src/main/java/com/termux/app/backend/BackendListener.java \
  app/src/main/java/com/termux/app/backend/SamuraBackend.java \
  app/src/main/java/com/termux/app/backend/AcpClient.java \
  app/src/test/java/com/termux/app/backend/SamuraBackendTest.java \
  app/src/test/java/com/termux/app/backend/AcpClientTest.java
git -C app commit -m "feat: typed cancel outcomes and terminal pending request cleanup"
```

### Task 2: Harden pure attention policy (`AgentAttention`)

**Files:**
- Modify: `app/app/src/main/java/com/termux/app/backend/AgentAttention.java`
- Modify: `app/app/src/test/java/com/termux/app/backend/AgentAttentionTest.java`

**Interfaces change:**
Replace the string-based overload with typed classification (keep `decide`, `toolTitleFromRaw`, `toolTitleFromToolCall`, `pendingNotices`):
```java
public static Event classifyPromptOutcome(boolean userCancelled,
                                          BackendListener.PromptOutcome outcome);
```
Rules: user-cancelled always `CANCELLED`; `SUCCESS` → `FINISHED`; `CANCELLED` (backend-initiated) and `FAILED`/null → `FAILED`. No stop-reason substring inspection remains.

- [ ] **Step 1: Update/add tests**

In `AgentAttentionTest.java`:
- Replace `classifyPromptOutcome` tests with typed cases: user cancel wins over any outcome; `SUCCESS` → `FINISHED`; `CANCELLED` → `FAILED`; `FAILED` → `FAILED`; null → `FAILED`.
- Add explicit JSON `null` tool-title/name fallback test (title `JSONObject.NULL` falls back to name, then `tool`).
- Keep existing decide, pending-notice, and `QUESTION` tests passing.

- [ ] **Step 2: Implement**

- Update `classifyPromptOutcome` to typed signature; remove `isNormalStopReason`, `Locale` import, and stop-reason logic.
- Fix `toolTitleFromToolCall` to treat explicit JSON `null` as absent (`isNull("title") ? "" : optString("title", "")`, same for `name`) before blank checks.
- Preserve `Event.QUESTION`, combined `pendingNotices` ordering/latest-per-session behavior, and all current fallbacks.

- [ ] **Step 3: Verify**

Run: `cd app && ./gradlew test --tests 'com.termux.app.backend.AgentAttentionTest'`
Expected: all pass.

- [ ] **Step 4: Suggested commit (only if explicitly asked)**

```bash
git -C app add app/src/main/java/com/termux/app/backend/AgentAttention.java \
  app/src/test/java/com/termux/app/backend/AgentAttentionTest.java
git -C app commit -m "refactor: typed attention outcome classification"
```

### Task 3: Harden pure status policy (`AgentStatus`)

**Files:**
- Modify: `app/app/src/main/java/com/termux/app/backend/AgentStatus.java`
- Modify: `app/app/src/test/java/com/termux/app/backend/AgentStatusTest.java`

**Interfaces/behavior changes:**
```java
public synchronized boolean isInFlight(String sessionId);
```
- `reconcilePermissions(List<PendingPermission>)` and `reconcileElicitations(List<PendingElicitation>)` must preserve existing arrival order for still-present request ids, append new ids in snapshot order, and drop absent ids (instead of clearing and re-inserting in arbitrary snapshot order). Skip null entries and blank request ids as today; normalize fallback titles.
- Keep existing method names and semantics for `provisioning`, `promptStarted`, `permissionRequested`, `permissionAnswered`, `elicitationRequested`, `elicitationAnswered`, `promptFinished(boolean failed, ...)`, `promptCancelled`, `acknowledged`, `runningSessionIds`, `sessionFor*`, `snapshot`, `parseSnapshots`, `parseElicitationSnapshots`.

- [ ] **Step 1: Add failing tests**

Extend `AgentStatusTest.java` with:
- `isInFlightTracksStartedAndFinished` (and cancellation/handle completion).
- `reconcilePermissionsPreservesExistingOrderAndDropsAbsent` — seed pending with `r1,s1` then `r2,s2`; reconcile `[r2, r3]`; assert order `r2` (existing slot) then `r3` (appended), target/last request is `r3`, and `r1` gone.
- `reconcileElicitationsPreservesExistingOrderAndDropsAbsent`.
- `acknowledgedOnlyClearsTerminal` — waiting/running unaffected; done/error → ready.
- `provisioningFailureAndRecovery` — FAILED → `SETUP_FAILED`, then READY/Bootstrap transitions as expected.
- Keep existing precedence/multiple-session/elicitation tests.

- [ ] **Step 2: Implement**

- Add `isInFlight(String sessionId)` checking normalized `running` key.
- Rewrite both reconcile methods:
  1. Build a map of incoming snapshot entries by normalized non-blank request id, preserving snapshot order for new entries.
  2. Build a new `LinkedHashMap`: iterate current map entries in order; if the id is still incoming, update/reuse at the same position; mark consumed.
  3. Iterate incoming snapshots in order; append entries not consumed.
  4. Replace the field map atomically under synchronized method.
  Keep anonymous id generation for entries with blank ids when called directly (as currently) and ensure no duplicate ids.

- [ ] **Step 3: Verify**

Run: `cd app && ./gradlew test --tests 'com.termux.app.backend.AgentStatusTest'`
Expected: all pass.

- [ ] **Step 4: Suggested commit (only if explicitly asked)**

```bash
git -C app add app/src/main/java/com/termux/app/backend/AgentStatus.java \
  app/src/test/java/com/termux/app/backend/AgentStatusTest.java
git -C app commit -m "fix: preserve pending order when reconciling agent status"
```

### Task 4: Sync wakelock policy from authoritative pending counts

**Files:**
- Modify: `app/app/src/main/java/com/termux/app/backend/TurnWakeLockPolicy.java`
- Modify: `app/app/src/test/java/com/termux/app/backend/TurnWakeLockPolicyTest.java`

**Interfaces to add (keep existing request-id methods):**
```java
public synchronized void syncPendingPermissions(Map<String, Integer> countsBySession);
public synchronized void syncPendingElicitations(Map<String, Integer> countsBySession);
public synchronized int pendingPermissionCount(String sessionId);
public synchronized int pendingElicitationCount(String sessionId);
```
`syncPending*` replaces all per-session counts from the map: null map means empty; entries with null/blank session id or non-positive/null counts are omitted; positive counts are represented with synthetic request ids (`__sync_0`, `__sync_1`, ...) so `shouldHold()` uses the same any-pending check. Preserve in-flight flags. `pending*Count` returns 0 for unknown/blank sessions.

- [ ] **Step 1: Add failing tests**

Extend `TurnWakeLockPolicyTest.java`:
- `syncPendingPermissionsReplacesCountsAndReleasesLock` — two permissions in one session via sync → released; sync same session to 1 → still released; sync to 0 → held again while in flight.
- `syncPendingPermissionsKeepsOtherRunningSessionHoldingLock` — s1 has pending count, s2 has none in flight → held.
- `syncPendingElicitationsAlsoBlocksLock` and combined sync.
- `syncNullOrZeroCountsClearsPending`.
- `pendingPermissionCountAndElicitationCountArePerSessionAndNeverNegative`.
- Keep existing two-permission, cross-session, finish/cancel/destroy tests.

- [ ] **Step 2: Implement**

- Add sync methods replacing `pendingBySession`/`pendingElicitationsBySession` with synthetic-id sets; keep request-id add/remove behavior unchanged.
- Add count helpers reading current set sizes.
- Ensure `onPromptFinished` and `onServiceDestroy` clear both pending maps as today.

- [ ] **Step 3: Verify**

Run: `cd app && ./gradlew test --tests 'com.termux.app.backend.TurnWakeLockPolicyTest'`
Expected: all pass.

- [ ] **Step 4: Suggested commit (only if explicitly asked)**

```bash
git -C app add app/src/main/java/com/termux/app/backend/TurnWakeLockPolicy.java \
  app/src/test/java/com/termux/app/backend/TurnWakeLockPolicyTest.java
git -C app commit -m "feat: reconcile turn wakelock from pending snapshots"
```

### Task 5: Move status notification into `AgentNotifier` and add tests

**Files:**
- Modify: `app/app/src/main/java/com/termux/app/AgentNotifier.java`
- Modify: `app/app/src/main/res/values/strings.xml`
- Create: `app/app/src/test/java/com/termux/app/AgentNotifierTest.java`
- Verify only: `app/app/src/main/AndroidManifest.xml` (`POST_NOTIFICATIONS` already present).

**Interfaces to add on `AgentNotifier`:**
```java
public static final int STATUS_NOTIFICATION_ID = TermuxConstants.TERMUX_APP_NOTIFICATION_ID;
public Notification buildStatusNotification(AgentStatus.Snapshot status);
public void updateStatus(AgentStatus.Snapshot status);
```
Keep existing constants/API (`CHANNEL_STATUS`, `CHANNEL_NEEDS_YOU`, `CHANNEL_DONE`, `TAG`, extras, `createChannels`, `launchIntent`, `pendingIntentFlags`, `reconcileOnStart`, `cancelAll`, `cancelSession`, `cancelStaleNeedsYou`, `post`).

**Steps:**
- [ ] **Step 1: Add resources and tests**

Strings (`res/values/strings.xml`, keeping legacy wakelock/Exit strings):
- `samura_status_channel_name` = `Samura status`
- `samura_needs_you_channel_name` = `Samura · Needs you`
- `samura_done_channel_name` = `Samura · Done`

`AgentNotifierTest.java` (Robolectric, `@RunWith(RobolectricTestRunner.class)`, `@Config(sdk = 28)`; use `NotificationManager`/`Shadows.shadowOf`):
- `channelsCreatedWithExpectedImportanceAndNames` — status low, needs-you/done high; names from resources.
- `statusNotificationBuildsOngoingSilentWithSingleStopAction` — `RUNNING` snapshot; title application name, text `Agent running`, ongoing, only-alert-once, show-when false, exactly one action titled `Stop` whose PendingIntent is a service intent with `ACTION_STOP_SERVICE`.
- `statusContentIntentTargetsStateSession` — `DONE` snapshot with session id targets `HomeActivity`, has `CLEAR_TOP|SINGLE_TOP` flags and `EXTRA_SESSION_ID`; `STARTING`/`READY` target `HomeActivity` without session extra.
- `setupFailedContentIntentTargetsSetupActivity` — `SETUP_FAILED` snapshot targets `SetupActivity` with `CLEAR_TOP|SINGLE_TOP`.
- `updateStatusPostsUntaggedNotificationAndSurvivesPopReconcile` — `updateStatus` posts status id untagged; a tagged pop is cancelled by `reconcileOnStart()` while status remains.
- `postReplacesSameSessionPopOnNewerEvent` — post `NEEDS_YOU` then `DONE` for same session: one active tagged notification, latest channel/heading/body; different session gets a separate id.
- `cancelSessionAndCancelStaleNeedsYou` — cancel only the named session; stale Needs-you clears only sessions no longer pending and never a newer `DONE`.
- `permissionPopUsesDeepLinkExtras` — post permission; active pop channel `CHANNEL_NEEDS_YOU`, title `Samura · Needs you`, body `Allow bash?`, content intent extras `EXTRA_SESSION_ID`/`EXTRA_REQUEST_ID`.
- `cancelAllClearsTaggedPops`.

- [ ] **Step 2: Implement**

- `createChannels(Context)` reads the three new strings; keep API-level O guard and importance values.
- Move the status builder logic currently in `TermuxService.buildNotification()` into `AgentNotifier.buildStatusNotification`:
  - Snapshot text, title `application_name`, channel `CHANNEL_STATUS`, priority low, silent mode, small icon/color, show-when false, only-alert-once true, ongoing true.
  - Exactly one Stop action with `pendingIntentFlags()` and `TERMUX_SERVICE.ACTION_STOP_SERVICE` service intent.
  - Content intent:
    - `State.SETUP_FAILED` → explicit `SetupActivity` intent with `FLAG_ACTIVITY_CLEAR_TOP | FLAG_ACTIVITY_SINGLE_TOP` (request code distinct from Stop/pops, e.g. 2).
    - `status.sessionId != null` → `launchIntent(context, status.sessionId, null)`.
    - otherwise → explicit `HomeActivity` intent with no session extra (request code 0).
  - `updateStatus(snapshot)` builds and posts untagged via `notificationManager.notify(STATUS_NOTIFICATION_ID, notification)`; guard null notificationManager/status.
- Keep pop behavior unchanged unless a test exposes a real defect; preserve signature-based no-re-alert and per-session ids.

- [ ] **Step 3: Verify**

Run: `cd app && ./gradlew test --tests 'com.termux.app.AgentNotifierTest'`
Expected: all pass.

- [ ] **Step 4: Suggested commit (only if explicitly asked)**

```bash
git -C app add app/src/main/java/com/termux/app/AgentNotifier.java \
  app/src/main/res/values/strings.xml \
  app/src/test/java/com/termux/app/AgentNotifierTest.java
git -C app commit -m "feat: notifier-owned sticky status notification"
```

### Task 6: Harden `TermuxService` state, wiring, cancel, and lifecycle

**Files:**
- Modify: `app/app/src/main/java/com/termux/app/TermuxService.java`

**State/serialization:**
- Add `private final Object mAgentNotifyLock = new Object();` guarding `mAgentStatus`, `mTurnWakeLockPolicy`, `mAgentNotifier` state calls, `mAgentUiResumed`, `mAgentUiSessionId`, `mUserCancelledSessions`, `mHandleLostFailedSessions`, and wakelock transitions.
- Convert `applyTurnWakeLock()` to `applyTurnWakeLockLocked()` and call only while holding `mAgentNotifyLock`; keep `mTurnWakeLock` tag `"samura:turn"`, `PARTIAL_WAKE_LOCK`, non-reference-counted, one-hour defensive timeout, no Wi-Fi lock/battery-optimization calls. Keep legacy `mWakeLock`/`mWifiLock` paths for upstream actions.
- Use `AgentNotifier.STATUS_NOTIFICATION_ID` for `startForeground` and `updateNotification`; initialize `mAgentNotifier` before `runStartForeground()` as today.

- [ ] **Step 1: Use notifier status API and locks**

- Replace `TermuxService.buildNotification()` body with a delegation to `mAgentNotifier.buildStatusNotification(mAgentStatus.snapshot())` (return null only if notifier unavailable); `setupNotificationChannel()` continues to call `AgentNotifier.createChannels(this)`; `runStartForeground()` starts foreground with `AgentNotifier.STATUS_NOTIFICATION_ID` and the delegated notification.
- Keep `updateNotification()` guarded by `mServiceDestroyed`, rebuilding and posting the untagged status; verify it has **no** `requestStopService()` branch (remove only if any remains).
- `mProvisioningListener`: under `mAgentNotifyLock` call `mAgentStatus.provisioning(snapshot.phase)`, `updateNotification()`.
- `onDestroy`: set `mServiceDestroyed` first; unsubscribe provisioning; under lock `mTurnWakeLockPolicy.onServiceDestroy()`, `applyTurnWakeLockLocked()`, `mAgentNotifier.cancelAll()`, then `mAgentNotifier = null`; clear user-cancel/handle-lost tracking; keep backend stop and legacy release/stopForeground.

- [ ] **Step 2: Sync snapshots and wire listener state**

Create a single locked helper, e.g. `reconcilePendingLocked(boolean away, String onlySessionIdIfReposting)` used by pause and answer paths:
- Parse permissions/elicitations via `AgentStatus.parseSnapshots(...)` / `parseElicitationSnapshots(...)`.
- `mAgentStatus.reconcilePermissions(parsed)` / `reconcileElicitations(elicitations)`.
- Build per-session count maps and call `mTurnWakeLockPolicy.syncPendingPermissions(counts)` / `syncPendingElicitations(...)`.
- Update notifier cache/pops: cancel stale Needs-you for sessions no longer pending; when `away` (or not resumed) post `AgentAttention.pendingNotices(parsed, elicitations, true)`; for answer path only repost/clear the affected behavior as today.
- Call `applyTurnWakeLockLocked()` and `updateNotification()`.

Wire:
- `mBackendListener.onPermissionRequest` and `onElicitationRequest`: forward driver as today; under lock update status/wakelock policy, `postAttention(...)`, `applyTurnWakeLockLocked()`, `updateNotification()`.
- `mBackendListener.onPromptFinished(sessionId, reason, outcome)`:
  - forward typed outcome to driver;
  - if `mHandleLostFailedSessions.remove(sessionId)` return (handle-loss synthesis already handled it);
  - under lock compute `boolean userCancelled = mUserCancelledSessions.remove(sessionId);` and `event = AgentAttention.classifyPromptOutcome(userCancelled, outcome)`; release wake policy for session, resolve session title, update status:
    - `CANCELLED` → `promptCancelled`, cancel that session pop;
    - `FAILED` → `promptFinished(sessionId, true, title, reason)`, cancel pop when resumed, `postAttention(FAILED)`;
    - `FINISHED` → `promptFinished(sessionId, false, title, null)`, cancel pop when resumed, `postAttention(FINISHED)`.
  - `applyTurnWakeLockLocked(); updateNotification();`
- `mBackendListener.onBackendHandleLost`: keep existing synthesis for `mAgentStatus.runningSessionIds()`; under lock for each running session mark `mHandleLostFailedSessions`, release policy, set status `ERROR` `"Backend connection lost"`, cancel/update pop (FAILED when away), then clear pending permissions/elicitations, sync wake counts to empty, cancel stale Needs-you, apply lock/update status. Ensure no duplicate terminal callback/pop if a late prompt result arrives; clear the guard for that session on a fresh `samuraSendPrompt`.
- `samuraSendPrompt`: clear cancel/handle-lost flags, update status/wakelock and cancel old pop under lock, then call backend outside lock (preserve state-before-forward so dead-handle synchronous finish restores terminal state).
- `samuraCancelPrompt`: under lock only mutate state when `mAgentStatus.isInFlight(sessionId)`: add `mUserCancelledSessions`, clear status via `promptCancelled`, release wake policy, cancel that pop, apply lock/update. Always forward `mSamuraBackend.cancelPrompt(sessionId)` outside lock. A stray cancel for an idle/terminal session must not clear `DONE`/`ERROR`.
- `samuraAnswerPermission` / `samuraAnswerElicitation`: call backend, then under lock reconcile snapshots (sync counts) + update lock/status.
- `setAgentUiResumed(boolean)`: **do not acknowledge** here. Set flag under lock; when `true`, cancel the shown session's pop and update status if needed; when `false`, run full snapshot reconciliation with `away=true`.
- `setAgentUiSession(String)`: under lock set id and cancel that session's pop when non-null.
- `acknowledgeAgentStatus()`: under lock `mAgentStatus.acknowledged()` and update notification.

- [ ] **Step 3: Verify**

Run: `cd app && ./gradlew test`
Then inspect:
```bash
grep -n "requestStopService" app/app/src/main/java/com/termux/app/TermuxService.java
grep -n "onPromptFinished" app/app/src/main/java/com/termux/app
grep -n "WifiLock\|requestDisableBatteryOptimizations" app/app/src/main/java/com/termux/app/TermuxService.java
```
Expected: no `requestStopService()` inside `updateNotification()`; all call sites use typed `PromptOutcome`; no Wi-Fi/battery optimization calls from the turn path.

- [ ] **Step 4: Suggested commit (only if explicitly asked)**

```bash
git -C app add app/src/main/java/com/termux/app/TermuxService.java
git -C app commit -m "fix: serialize agent notification state and reconcile turn wakelock"
```

### Task 7: `HomeActivity` typed outcomes and separated acknowledgment

**Files:**
- Modify: `app/app/src/main/java/com/termux/app/HomeActivity.java`

**Steps:**
- [ ] **Step 1: Use typed prompt outcome**

Replace the 2-arg `mBackendListener.onPromptFinished` handler (currently substring-classifying `"cancel"` and using `PromptError.isNormalStopReason`) with the 3-arg override:
```java
@Override public void onPromptFinished(final String sessionId,
                                       String stopReasonOrError,
                                       BackendListener.PromptOutcome outcome) { ... }
```
- `cancelled = outcome == BackendListener.PromptOutcome.CANCELLED`.
- `errorFinish = outcome == BackendListener.PromptOutcome.FAILED` (use existing `PromptError.clean`/`classify` for error text on failure).
- `SUCCESS` is a normal finish. Remove stop-reason substring classification from this handler. Keep `mStopped`/reducer behavior otherwise. Leave legacy 2-arg override/absence if needed for old callers, but ensure the service's typed forwarding reaches the 3-arg method.

- [ ] **Step 2: Acknowledge separately from presence**

- Current `TermuxService.setAgentUiResumed(true)` will no longer clear terminal status. In `HomeActivity`:
  - `onResume`: keep `mResumed = true`, debounce cancellation, `tryRegisterListener()`, `pushUiStateToService()`, ticker/config updates; if `mService != null && !isChangingConfigurations()` call `mService.acknowledgeAgentStatus()` (opening from outside resumes here).
  - `onServiceConnected`: after `pushUiStateToService()`, if `mResumed && !isChangingConfigurations()` call `acknowledgeAgentStatus()`.
  - `onNewIntent`: keep `setIntent`, `captureDeepLink`, `if (mResumed) mService.setAgentUiResumed(true);`, and `mService.acknowledgeAgentStatus()` on a notification tap, then handle pending deep link.
  - Keep `onPause` debounce (`AWAY_DEBOUNCE_MS = 750`) skipping `isChangingConfigurations()` and `onDestroy` pushing away when not changing config so rotation never pops or acknowledges.
- Preserve existing `pushUiStateToService`/`pushAgentUiSession` calls at session adoption/switch/delete, `captureDeepLink` extra consumption, provisioning listener, `handlePendingDeepLinkIfReady`, unknown-target fallback, and pending permission/elicitation presentation. Verify no double acknowledgment causes a finish-while-watching to clear before the user leaves/reopens.

- [ ] **Step 3: Verify**

Run: `cd app && ./gradlew test`
Expected: full unit suite passes; manual on-device matrix in Task 8 covers tap/cold-start/rotation/background.

- [ ] **Step 4: Suggested commit (only if explicitly asked)**

```bash
git -C app add app/src/main/java/com/termux/app/HomeActivity.java
git -C app commit -m "feat: home uses typed outcomes and separates status acknowledgment"
```

### Task 8: Final verification and on-device checklist

**Files:** none (verification only).

- [ ] **Step 1: Full unit suite**

Run: `cd app && ./gradlew test`
Expected: all existing and new tests pass (`AgentAttentionTest`, `AgentStatusTest`, `TurnWakeLockPolicyTest`, `AgentNotifierTest`, `SamuraBackendTest`, `AcpClientTest`, and all other suites).

- [ ] **Step 2: Static checks**

```bash
grep -n "requestStopService" app/app/src/main/java/com/termux/app/TermuxService.java
grep -n "onPromptFinished" app/app/src/main/java/com/termux/app
grep -n "POST_NOTIFICATIONS\|samura_status\|samura_agent" app/app/src/main/AndroidManifest.xml app/app/src/main/res/values/strings.xml app/app/src/main/java/com/termux/app/AgentNotifier.java
grep -n "WifiLock\|requestDisableBatteryOptimizations" app/app/src/main/java/com/termux/app/TermuxService.java
```
Expected: no self-stop in `updateNotification`; typed `PromptOutcome` everywhere on the notification path; no string classification in `AgentAttention`; channels/permission present; no turn-path Wi-Fi/battery-optimization calls.

- [ ] **Step 3: On-device verification (required before claiming done)**

1. Fresh install: sticky status `Starting` → `Ready`; no `0 sessions`, no wakelock toggle, no Exit; Stop action stops service/backend.
2. Background and send a prompt: sticky `Agent running`; finishing while away posts Done pop `<session title> finished`; screen-off variant still pops.
3. With `bash=ask`, background before and after the request arrives: sticky `Waiting for you — Allow bash?`; Needs-you pop in both cases; tapping opens that session with the permission card.
4. Leave an unanswered permission in session A, switch to B, background: A's Needs-you still fires; sticky status says waiting.
5. Tap sticky status and each pop: lands on originating session, permission card shown, pop clears for that session; `SETUP_FAILED` status opens setup screen.
6. Tap notification during cold start/provisioning: waits, then lands on right session, never fresh empty; unknown/stale target falls back with status.
7. Answer the card: pop clears; sticky moves to `Agent running` or `Done`; `dumpsys power` shows `samura:turn` partial lock only while a turn runs, released on permission wait and finish; no Wi-Fi lock; no battery-optimization dialog mid-turn.
8. Watching: status updates, no pops on finish/permission; finish while watching keeps `Done` until next turn or leaving and reopening; rotation does not pop or clear `Done`.
9. Swipe app away while prompt runs: pop still fires; kill process with a Needs-you showing and reopen: stale pop gone (start reconciliation on API 23+).
10. Break provisioning: sticky shows `Setup failed`, not `Starting` forever. Kill ACP handle mid-turn: status becomes error, wakelock releases, error pop appears when away; no duplicate pop when stale result arrives.
11. User-initiated Cancel from notification-less UI: no pop, status clears to next state, lock releases; backend-initiated cancel/non-normal stop while away yields an error pop.
12. Android 13+ fresh install: first channel creation triggers OS notification-permission prompt; no in-app request flow.

- [ ] **Step 4: Commit only if the implementation session was explicitly asked to commit; otherwise leave changes unstaged for review.**
