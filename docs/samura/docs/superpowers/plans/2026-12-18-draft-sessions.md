# Draft sessions — create a session only on first prompt

Date: 2026-12-18 · Status: ready for execution · Scope: backend, service, home screen (`samura-app` repo, worktree branch `feature/draft-sessions`)

Binding design: `docs/superpowers/specs/2026-12-18-draft-sessions-design.md`.

## Global Constraints

- Work in the `samura-app` repo worktree on branch `feature/draft-sessions`; commits tagged `(draft-sessions)`.
- Java 8 source level: no `var`, no switch expressions, no pattern matching, no `String.repeat`, no Java 9+ APIs.
- Plain framework Views and existing AndroidX/Material dependencies only; no new libraries.
- New `BackendListener` callbacks must be `default` methods so existing implementations keep compiling.
- Keep readable status/error shapes consistent with `PromptError` and existing status filters.
- Build/test evidence comes from GitHub Actions only (`gh run watch --repo dunecache/samura-app`; workflow `.github/workflows/build-apk.yml` runs `:app:testDebugUnitTest` + `:app:assembleDebug` on `feature/**`). Do NOT run local Gradle/emulator builds (local Gradle fails on missing NDK `source.properties`).
- TDD: write/adapt tests first, then implementation. Existing suites stay green except explicitly superseded launch/auto-create/suppression/poll expectations; adapt/refactor those tests as specified.
- No new code comments unless required by an existing public contract; keep the repo's existing comment style only where editing adjacent code.
- Do not add unrelated changes; `docs/` and parent-repo untracked files are outside this worktree.

## Review Focus

- **Lifecycle boundary:** PREPARING attempts are invisible to registry, service bookkeeping, notifications, and UI. DISPATCH is the single adoption boundary.
- **Cold start is draft:** initialize never auto-loads or auto-creates; `getActiveSessionId()` reflects only a session loaded/created on the current live handle.
- **Draft send:** one backend call creates in the active project, captures config, settles the remembered model, then registers + adopts + prompts.
- **Cancellation/abandon:** Stop/cancel/switch/New session/unknown deep link/activity destruction during PREPARING abandons the attempt and best-effort deletes any created-but-unprompted session; Stop after DISPATCH is normal cancel by session id.
- **Event filtering:** while the UI is in draft (`mActiveSessionId == null`), session-scoped events for background sessions are ignored; only the adopted dispatch session binds.
- **Explicit recovery:** a session still shown in a foreground activity when the backend respawns is reloaded by the UI through `loadSession` after READY; backend never auto-reloads.

## File Structure

```
app/src/main/java/com/termux/app/backend/
├── BackendListener.java       add default onSessionCreated / onDraftSendFailed
├── SamuraBackend.java         draft attempt state machine, live active id, no loadOrNew, delete/load updates
├── SessionRegistry.java       remove suppressAutoCreate field/key/accessors
app/src/main/java/com/termux/app/
├── TermuxService.java         draft binder methods, service bookkeeping/forwarding; temp samuraNewSession shim removed Task 2
├── HomeActivity.java          draft landing/rendering/send/stop/error/retry/event filters/deep link/delete/switch/respawn reload; remove poll machinery
app/src/main/java/com/termux/app/home/
├── ActiveSessionGuard.java    remove shouldAdoptPolled; statusText(stopped, inFlight, lastStatus)
├── DraftSessionGuard.java     new pure draft guards/filters
├── TimelineReducer.java       add removePendingLocalEcho()
app/src/test/java/com/termux/app/backend/
├── SamuraBackendTest.java     helper-based migration, draft-send/cancel/failure/respawn/delete tests
├── SessionRegistryTest.java   remove suppression tests, legacy-key ignored test
app/src/test/java/com/termux/app/
├── TermuxServiceDraftTest.java (new) service bookkeeping/forwarding tests
├── HomeDraftTest.java          (new, Task 2) focused Robolectric draft UI tests where feasible
app/src/test/java/com/termux/app/home/
├── ActiveSessionGuardTest.java adapt status/reset tests, remove poll tests
├── DraftSessionGuardTest.java  (new, Task 2)
├── TimelineReducerTest.java    add removePendingLocalEcho tests
```

## Task 1: Backend draft-send lifecycle + service binder/bookkeeping (with temporary legacy shims)

### Scope

Work in `app/` of the `samura-app` repo worktree; Java 8; no local Gradle; CI-only evidence. Add backend draft-send state machine, live-active semantics, remove auto-load/auto-create and suppression, add service draft binder/bookkeeping, and migrate/add backend/service tests. Keep the old UI compiling/working for this task via temporary shims; Task 2 migrates UI and removes them.

### Backend APIs and state (`SamuraBackend`, `BackendListener`, `SessionRegistry`)

**`BackendListener`** — add two `default` methods (no-op bodies), before/alongside existing callbacks:
```java
default void onSessionCreated(String sessionId, List<ConfigOptionInfo> configOptions) { }
default void onDraftSendFailed(String status) { }
```
`configOptions` on `onSessionCreated` is a non-null list (possibly empty) of captured options for the new session. `onDraftSendFailed` receives the same readable status string emitted through `onStatus`.

**`SessionRegistry`** — remove `KEY_SUPPRESS_AUTO_CREATE`, `suppressAutoCreate` field, `isSuppressAutoCreate()`, `setSuppressAutoCreate(...)`, and all load/save/corrupt-handling references to them. Stored old `"sessions.suppressAutoCreate.v1"` data must simply be ignored (other fields still load; no corruption). `activeId` persistence remains as metadata only.

**`SamuraBackend` live active** — add a lock-guarded/volatile `liveActiveSessionId`:
- `getActiveSessionId()` returns `liveActiveSessionId` (NOT `registry.getActiveId()`), null at cold start and until this run explicitly loads or creates a session.
- Clear `liveActiveSessionId` whenever the live handle is invalidated/removed: `stop()`, watcher-detected dead handle, `connectProvider` invalidation, spawn/initialize failure/respawn. A new handle starts with no live active session.
- `loadSession` success sets registry active + live active + stores config + saves; remove suppression mutation. Explicit `loadSession` must abandon any PREPARING draft attempt first (cancel/abandon semantics below).
- `deleteSession` uses live-active authority: `wasActive = sid.equals(liveActiveSessionId)` (under lock). On confirmed success always remove registry entry/config/cached snapshot, bump `agentSessionsGeneration`; if `wasActive` clear `liveActiveSessionId` and registry active (via remove) and emit status `"No session"`; otherwise refresh agent sessions. No suppression mutation. Failure leaves state unchanged as today.
- `initialize` success: remove `loadOrNew(h)` entirely; no `session/new` and no `session/load` on start. Keep the rest (resolve active project, `refreshAgentSessions(h)`, prune, `"acp ready"` status, `provisioningState.ready()`). Keep `resolveActiveProjectLocked()` at initialize (no session side effect; preserves one-shot missing-project fallback notice at startup); draft send still resolves cwd via `activeProjectCwd()`.
- Remove `loadOrNew` method. Remove suppression branches in `createNewSession`/load paths.
- `stop()` clears any draft attempt (mark abandoned/ignore late callbacks), clears `liveActiveSessionId`, destroys handle as today.

**Draft attempt state machine** — add lock-guarded `DraftAttempt` (static inner class or equivalent) with: generation/id, handle, text, resolved cwd, sessionId (null until `session/new` succeeds), captured `List<ConfigOptionInfo>` (server defaults then settled options), abandoned/failed/dispatched flags. Only one PREPARING attempt may exist at a time. Add public methods:
- `public void sendDraftPrompt(final String text)`
- `public void cancelDraftPrompt()`

**`sendDraftPrompt` behavior:**
1. If no live handle (`handle == null || !handle.isAlive()`), emit `onStatus("session/new failed: acp not running")` and `onDraftSendFailed("session/new failed: acp not running")` once each, no registry/active changes. (If `text == null` treat as `""`; still send one prompt like existing prompt path.)
2. If a PREPARING attempt already exists (not abandoned/dispatched), ignore the second call silently (no status, no failure callback).
3. Under lock create attempt with unique attempt id/generation, handle, text, cwd = `activeProjectCwd()` (resolves active project + fallback notice as today), capture remembered model. Fire no callbacks under `lock`.
4. Send `session/new` via `AcpClient.newSessionFull(cwd, ...)`.
   - **Success:** under lock verify attempt still current/not abandoned and `handle == attempt.handle && handle.isAlive()`. If abandoned/stale: ignore registration; issue best-effort `session/delete` for returned id if handle alive (or let cancel path already do it), no registry/active/config/callback/prompt. Otherwise store `attempt.sessionId` and parsed config options on the attempt (do NOT write registry/active/config map, do NOT emit `onSessionCreated`/`onConfigChanged` yet). Then settle remembered model (below). Do not emit `onConfigChanged` during PREPARING.
   - **Error:** finalize attempt as failed once (under lock verify current, clear attempt), outside lock emit `onStatus("session/new failed: <message>")` and `onDraftSendFailed(<same status>)`; no registry/active/config/prompt. `<message>` from error `message` or `error.toString()`, `"unknown error"` if null.
5. **PREPARING model settle** (after `session/new` success): if remembered model exists in registry:
   - if model option not offered or no model option: emit status `"remembered model unavailable: <remembered>"` and continue to dispatch;
   - if remembered equals current model value: continue immediately;
   - else issue `setConfigOption(sessionId, "model", remembered)`; on confirmation, store parsed options on the attempt only (no `onConfigChanged`); on error emit status `"session/set_config_option failed [<sessionId>]: <message>"` and still continue; on stale/abandoned callback ignore (and if a dispatch/delete already happened do nothing). Do not update remembered/recent storage during this internal settle.
   - When settle confirms or fails/unavailable/current-return, attempt proceeds to dispatch.
6. **DISPATCH** (single locked step immediately before prompting) — verify attempt still current, not abandoned, handle alive and same handle:
   - register `new SessionRegistry.SessionInfo(id, cwd, null)`; `registry.setActive(id)`; `liveActiveSessionId = id`; `registry.save()`;
   - store captured options via `storeConfigOptionsLocked(id, attempt.configOptions)` when non-empty;
   - bump `agentSessionsGeneration`;
   - clear `draftAttempt` (attempt marked dispatched), capture `storedOptions` (non-null immutable list, empty when none).
   Outside lock, in order:
   1. `listener.onSessionCreated(id, storedOptions)` synchronously (before any prompt/update);
   2. if stored options non-empty, `listener.onConfigChanged(id, storedOptions)`;
   3. `sendPrompt(id, text)` (existing prompt path: title refresh scheduling, prompt error/status/outcome);
   4. `refreshAgentSessions(handle)` afterward.
   If at dispatch the attempt was abandoned/stale or handle dead/changed: do not register/active/prompt; fail attempt once with `"session/new failed: acp not running"` if handle dead/changed or just abandon if already cancelled (no status for cancel); best-effort delete captured session id if handle alive.
7. **PREPARING failure invariants:** any failure in PREPARING (creation error, dead/stale handle, handle loss, connectProvider invalidation) leaves no registry entry, no live/registry active change, no config state, no prompt; emits the readable `"session/new failed: ..."` status (or existing model failure status) and `onDraftSendFailed` once via attempt guard. If `sessionId` was already captured when the attempt fails due handle loss/invalidation, best-effort `session/delete` it when handle still alive; otherwise ignore (best-effort).
8. **`cancelDraftPrompt()`:** current PREPARING attempt only. Mark abandoned and clear current attempt. If `sessionId` is known, issue best-effort `session/delete` immediately on the attempt handle (ignore result/errors); if not yet known, leave abandoned marker so a late `session/new` success triggers best-effort `session/delete` and never registers/prompts. Ignore late model/config/prompt callbacks via attempt identity/abandoned flag. Emit no status and no `onDraftSendFailed` for cancellation. After DISPATCH (attempt cleared), `cancelDraftPrompt()` is a no-op; post-dispatch stop uses existing `cancelPrompt(sessionId)`.
9. **Abandon triggers:** explicit `cancelDraftPrompt()`, `loadSession(...)`, service/UI activity destruction calls cancel, `stop()`, `connectProvider` handle invalidation (fail attempt once with `"session/new failed: connection changed before agent confirmed"` + `onDraftSendFailed`; then respawn), watcher handle death (fail attempt once with a readable `"session/new failed: acp not running"` or `"session/new failed: connection lost"` + `onDraftSendFailed`), and backend handle replacement/stale generation callbacks. Service/UI "New session", switch, unknown deep link call `cancelDraftPrompt()` before resetting. All listener callbacks fire outside `lock`.

**Temporary compatibility shims (Task 1 only):**
- Retain `SamuraBackend.newSession(String cwd)` and its legacy creation helper (e.g. `createNewSession`) so the old `HomeActivity` keeps compiling/working during this task. The shim must maintain old explicit-create semantics: require live handle (else `onStatus("acp not running")`), call `session/new`, register entry, set registry active + `liveActiveSessionId`, save, capture config, fire `onConfigChanged`, apply remembered model as before, refresh agent sessions. New draft tests must not use this shim.
- Retain `TermuxService.samuraNewSession(String cwd)` delegating to backend shim until Task 2.
- Do not retain `loadOrNew`, suppression APIs, or startup auto-load/auto-create.

### Service (`TermuxService`)

- Add binder methods:
```java
public void samuraSendDraftPrompt(String text) {
    if (mSamuraBackend != null) mSamuraBackend.sendDraftPrompt(text);
}
public void samuraCancelDraftPrompt() {
    if (mSamuraBackend != null) mSamuraBackend.cancelDraftPrompt();
}
```
  Keep `samuraNewSession(String cwd)` shim for Task 1.
- Extend the internal `mBackendListener`:
  - `onSessionCreated(String sessionId, List<ConfigOptionInfo> options)`:
    1. under `mAgentNotifyLock`: remove `sessionId` from `mUserCancelledSessions` and `mHandleLostFailedSessions`; call `mAgentStatus.promptStarted(sessionId)`; `mTurnWakeLockPolicy.onPromptStarted(sessionId)`; cancel that session's transient pop (`mAgentNotifier.cancelSession(sessionId)` when non-null); `applyTurnWakeLockLocked()`; `updateNotification()`.
    2. then forward to `mBackendDriverListener.onSessionCreated(sessionId, options)` if non-null (outside the lock).
    This ensures notification/wakelock/agent-status bookkeeping for the new id happens before the UI sees the id and before prompt streaming starts.
  - `onDraftSendFailed(String status)`: forward to `mBackendDriverListener.onDraftSendFailed(status)` only; no agent-status/wakelock/notification bookkeeping or residue (PREPARING has no bookkeeping).
- Existing `onStatus` / `onUpdate` / config / prompt-finished/internal listener forwarding stays compatible; `onSessionCreated` and `onDraftSendFailed` are the only new forwarding callbacks.
- `samuraSendDraftPrompt` and `samuraCancelDraftPrompt` must not touch `mUserCancelledSessions`/`mHandleLostFailedSessions`/`mAgentStatus`/wake lock themselves; bookkeeping happens only at dispatch callback.

### Tests (Task 1)

Adapt `SamuraBackendTest` with a helper (e.g. `startLoadedSession`) used by tests that just need a live loaded `ses_1`:
- Seed `factory.seedListSessions` with a `ses_1` entry only if absent (no duplicate ids), seed registry entry (`SessionInfo("ses_1", cwd, null)`) and active metadata before start, start backend, await READY via `lastState.snapshot().phase == READY` (not agent list; tests with `listError`/pagination must still work), call `backend.loadSession("ses_1")`, await `backend.getActiveSessionId().equals("ses_1")` and non-empty config captured. Helper must not use legacy `newSession` and must not await agent-list refresh.
- Replace ~99 repeated `await("active session", () -> backend.getActiveSessionId() != null)` startup blocks with the helper or explicit seed/load where a test needs custom state; preserve tests' original assertions.
- Rewrite/replace explicitly superseded startup/auto-create/suppression tests:
  - `startOrderAndNewSessionWhenNoActive` → startup order + READY + no `session/new`/`session/load` + live active null + list refresh still occurs (seed sessions to verify list).
  - `startLoadsStoredActiveSession` → persisted active id not auto-loaded; no `session/load`, live active null, registry/sheet retains session; explicit `loadSession` then loads and sets live active.
  - `existingSessionLoadKeepsRecordedCwd` → explicit load after READY keeps cwd (no auto load expectation).
  - suppression tests (`deleteActiveLeavesNoSessionAndSuppressesAutoCreate`, `suppressedAutoCreateSkipsSessionNewAndStillReachesReady`, `loadSessionAndExplicitNewSessionClearSuppression`) → replace with no-suppression tests: delete active clears live/registry active, emits `"No session"`, evicts config, does not create replacement; delete non-active keeps live active/config; old persisted suppression key ignored (registry test).
  - `watcherRestartsDeadAcpAndReloadsSession` → respawn does NOT auto-load/create; live active cleared; explicit `loadSession` after respawn works and sets active/config.
  - `connectProviderWritesCredentialAndRespawnsWithReload` → keep credential writes; respawn does not auto-load/create; explicit load works.
  - `coldStartAutoCreatedSessionUsesActiveProject` / `newSessionForwardsActiveProjectCwd` / `missingActiveProjectFallsBackToHomeWithOneShotNotice` / `explicitNewSessionCwdStillVerbatim` → cover via draft-send tests (cwd from active project; missing project falls back to `TEST_HOME` with one-shot `PROJECT_UNAVAILABLE_NOTICE` and clears stored project path; explicit new session test adapted to draft-send cwd or legacy shim test only if still needed).
  - remembered-model `newSession*` tests → rewrite against `sendDraftPrompt`: model applied before prompt dispatch (assert server method order `session/new`, `session/set_config_option`, `session/prompt`), no `onConfigChanged` before dispatch/`onSessionCreated`, confirmed options captured in `onSessionCreated` at dispatch, failure keeps server default + emits status + still prompts, unavailable model emits status + still prompts, already-current skips set.
- Add new draft tests:
  - Cold start emits neither `session/new` nor `session/load`, reaches READY, refreshes list, `getActiveSessionId()==null`.
  - `sendDraftPrompt` success: one `session/new` with active project cwd; `onSessionCreated` fires once before prompt; config options delivered; `onConfigChanged` (if options) after `onSessionCreated`; prompt sent on returned id; registry entry (id, cwd, null title), registry/live active set; agent refresh after dispatch.
  - `session/new` failure: no registry/live active/config/prompt; readable `"session/new failed: <message>"` status and matching `onDraftSendFailed` once; a later draft send succeeds (draft remains usable).
  - No live handle: `"session/new failed: acp not running"` status + `onDraftSendFailed` once; no prompt/state.
  - Double `sendDraftPrompt` while PREPARING: second ignored silently; exactly one `session/new` and one prompt.
  - Cancel while PREPARING before `session/new` returns: use test gate/latch in `FakeServer` to hold response; cancel then release; created id receives best-effort `session/delete`, no registration/active/config/prompt/status/failure; subsequent explicit load/draft send unaffected by late callbacks.
  - Cancel after `session/new` returns during model settle: gate `set_config_option`; cancel; release; delete issued, no prompt/registration, late config callback ignored.
  - Cancel after DISPATCH: `cancelDraftPrompt` does not delete; normal `cancelPrompt(id)` still cancels/removes running prompt.
  - Explicit `loadSession` while PREPARING abandons attempt (deletes created id, no prompt/register) and loads target.
  - Handle loss during PREPARING (dead handle + watcher respawn): fails attempt once with readable `session/new failed: ...` + `onDraftSendFailed`, no registration/prompt; late success ignored; explicit reload works after respawn.
  - `connectProvider` invalidation during PREPARING fails attempt once with readable status/failure; no registration/prompt.
  - `deleteSession` active vs non-active using live active authority (persisted active from prior run but not live does not count as active delete); no suppression state.
- `SessionRegistryTest`: remove suppression tests; add legacy suppress key ignored on load and not emitted on save.
- Service test `TermuxServiceDraftTest` (Robolectric, in `com.termux.app`): construct service without `onCreate` (or safe minimal setup), drive internal `mBackendListener` reflectively with a driver listener:
  - `onSessionCreated` applies `AgentStatus.promptStarted`, `TurnWakeLockPolicy.onPromptStarted`, notification update (null notifier safe), clears cancel/handle-lost sets, then forwards to driver — verify bookkeeping is already visible when driver callback runs and options forwarded unchanged.
  - `onDraftSendFailed` forwards once and leaves `AgentStatus`/wake lock with no in-flight residue.
  - `samuraSendDraftPrompt`/`samuraCancelDraftPrompt` compile/forward when backend present or no-op when null (no bookkeeping).
- Keep `FakeServer` test hooks minimal (e.g. `newSessionError`, `newSessionEntered`/`newSessionRelease` gate, `configEntered`/`configRelease` gate) and add `RecordingListener` fields/order tracking for `onSessionCreated`/`onDraftSendFailed`.

### Commit/report contract

- Write/adapt tests first, then implementation; commit tests and implementation with messages tagged `(draft-sessions)` (separate test-then-impl commits preferred for TDD evidence).
- Do not run local Gradle. Push branch `feature/draft-sessions`, watch GitHub CI (`gh run list --repo dunecache/samura-app --branch feature/draft-sessions`, `gh run watch --repo dunecache/samura-app <run-id>`), and fix red CI before reporting DONE. The controller may also push/watch after you report.
- Report file: `<workspace>/task-1-report.md`; final message only status, commits, CI result summary, concerns, report path.

## Task 2: Draft-session UI migration + pure helpers + removal of legacy shims

### Scope

Migrate `HomeActivity` to the draft lifecycle, add/adapt pure helpers and tests, remove all poll machinery and Task 1 shims; Java 8; no local Gradle; CI-only evidence.

### Pure helpers

**New `app/src/main/java/com/termux/app/home/DraftSessionGuard.java`** (final utility class):
```java
public static boolean canPromptDraft(boolean serviceConnected, boolean backendReady, boolean inFlight)
    // serviceConnected && backendReady && !inFlight
public static boolean shouldAdoptDraft(String activeSessionId, boolean inFlight, String newSessionId)
    // activeSessionId == null && inFlight && newSessionId != null && !newSessionId.isEmpty()
public static boolean shouldHandleDraftFailure(String activeSessionId, boolean inFlight)
    // activeSessionId == null && inFlight
public static boolean isDraftFilteredStatus(String status)
    // true for legacy "No session", readiness "acp ready", or status starting with "session/new failed:"
    // false for null/empty and all other statuses (remembered model unavailable, Session not found, ...)
```

**`ActiveSessionGuard`**:
- Remove `shouldAdoptPolled` and its polling branch.
- Change status signature to `public static String statusText(boolean stopped, boolean inFlight, String lastStatus)` with precedence: `Stopped` when stopped; else `Working` when inFlight; else `lastStatus` when non-null/non-empty; else `Idle`. (No `intentionallyNoSession`, no polling, no active-session parameter.)
- Keep `shouldResetAfterDelete(...)` delete-reset guard unchanged.

**`TimelineReducer`**: add `public synchronized void removePendingLocalEcho()` that removes optimistic local-echo user items still awaiting reconciliation (`Kind.USER` with `localEcho == true`); adopted real user messages, agent/tool/error items, usage, and prompt lifecycle flags are untouched; no-op when none. Keep `setSessionId` post-hoc binding behavior (a different id clears usage only).

### `HomeActivity` behavior

**Fields/cleanup:**
- Add `private boolean mBackendReady;` track from every provisioning snapshot.
- Remove: `mSessionInitDone`, `mIntentionallyNoSession`, `mPolling`, `mPollPreviousId`, `mPollAttempts`, `mPollSuccessToast`, `mPollRunnable`, `startPollForNewSession`, `mPollSuccessToast` toast, poll constants `POLL_MAX_ATTEMPTS` and `POLL_SLOW_INTERVAL_MS`. Keep `POLL_INTERVAL_MS` for chip retry timing.
- Remove all `samuraNewSession` calls/UI plumbing. Keep background session backend active marker untouched when entering a draft.

**Draft helper (`enterDraft`)**: if `mService != null && mActiveSessionId == null && mInFlight`, call `mService.samuraCancelDraftPrompt()` (abandon PREPARING). If a live session is shown/in-flight (`mActiveSessionId != null`), do NOT cancel it or clear backend active. Then `resetTimelineState()`; set `mActiveSessionId = null`; `pushAgentUiSession()`; refresh active project; `updateHeaderTitle(); updateComposerState(); updateStatusSubline(); updateConfigChips()`. No backend session creation, no poll, no toast.

**Provisioning listener:**
- On every snapshot set `mBackendReady = snapshot != null && snapshot.phase == READY` (safe before posting). On READY post to main:
  - if finishing/destroyed return;
  - if `mPendingDeepLinkSessionId != null` → `resolvePendingDeepLink()` (handle/clear pending) and return;
  - else if `mActiveSessionId != null` → reload shown session: capture id, `resetTimelineState()`, bind same id (`mReducer.setSessionId(id)`), set load mode (`mReducer.setLoadMode(true)`), `updateHeaderTitle/updateComposerState/updateStatusSubline/updateConfigChips`, `mService.samuraLoadSession(id)`, `presentPendingPermissionSnapshots()`, `presentPendingElicitationSnapshots()`; no toast; no session/new;
  - else → `updateComposerState(); updateStatusSubline();` (draft).
- On FAILED: update composer/status; preserve current pending deep-link failure handling (if pending deep link: clear it, show toast/status `"Setup failed"` as today). On any other non-READY phase: update composer/status (draft disabled until READY), do not clear pending deep link.

**Header/status/composer:**
- `updateHeaderTitle`: when `mActiveSessionId == null`, title `"New session"`; else existing `nameForSession(id)`. Append `" · <project>"` when active project is non-Home as today.
- `currentStatusText`: derive status from `mLastStatus`; if `mActiveSessionId == null && DraftSessionGuard.isDraftFilteredStatus(status)` treat as empty; return `ActiveSessionGuard.statusText(mStopped, mInFlight, status)`.
- `onStatus` handler: while draft (`mActiveSessionId == null`) ignore storing `DraftSessionGuard.isDraftFilteredStatus(status)` in `mLastStatus`; still update subline. Other draft statuses (e.g. `remembered model unavailable:`, `Session not found`) are shown. Keep existing stale-config and prompt-error filtering for sessions. In draft, `session/new failed:` is filtered from subline because the error card owns it; clear `mLastStatus` in draft-failure handler.
- `updateComposerState`: for draft, composer enabled/send pre-send enabled only when `DraftSessionGuard.canPromptDraft(mService != null, mBackendReady, mInFlight)`; composer disabled while in-flight; send button stays enabled while draft in-flight to act as Stop (shows stop icon/description). For live sessions keep existing enablement (`mActiveSessionId != null && mService != null && !mInFlight` for input; send enabled with session).
- `updateConfigChips`: in draft (`mActiveSessionId == null`) chips disabled with unknown labels and do not arm chip-retry loop; adoption populates options and enables chips.

**Draft send / adoption / failure / stop:**
- `onSendClicked`: if service null return; if `mInFlight` → `requestStop()`; if text empty return; if draft and `!DraftSessionGuard.canPromptDraft(true, mBackendReady, false)` return; otherwise send (draft vs session).
- Draft first send: same optimistic path as live send (clear input, append local user echo, reset stopped/load mode, mark reducer prompt started, set `mInFlight = true`, `mLastSentText = text`, render, update composer/status, reset scroll stick) then `refreshActiveProjectFromService()` and call `mService.samuraSendDraftPrompt(text)` (no session id).
- `onSessionCreated(sessionId, options)` backend listener handler: post to main; act only if `DraftSessionGuard.shouldAdoptDraft(mActiveSessionId, mInFlight, sessionId)`. Adopt without resetting timeline: set `mActiveSessionId = sessionId`; `mReducer.setSessionId(sessionId)`; set `mActiveConfigOptions` from callback list (copy, empty allowed); `pushAgentUiSession()`; refresh project/header title; update composer/status/chips; keep local echo and `mInFlight`; no load mode, no toast, no timeline reset.
- `onDraftSendFailed(status)` handler: post to main; act only if `DraftSessionGuard.shouldHandleDraftFailure(mActiveSessionId, mInFlight)`. Clear `mInFlight = false`, `mStopped = false`, finish reducer prompt (`onPromptFinished(false)`), keep local echo, append prompt-error card via `PromptError.classify/clean` with `retryText = mLastSentText` and readable failure body/detail (strip `"session/new failed: "` prefix for raw/classification if present), clear `mLastStatus = ""`, update composer/status/render. Stay draft (`mActiveSessionId` remains null).
- Error-card Retry (`createErrorHolder`/`bindErrorHolder`): visible when retryText non-empty and not in flight; enabled when `mService != null` and (`mActiveSessionId != null` or `DraftSessionGuard.canPromptDraft(true, mBackendReady, false)`). Clicking retry calls the shared send path (draft first send when active null, existing session send otherwise), keeps `clearInput=false`. Switch-model/terminal actions stay session-only as today (config options null in draft).
- `requestStop`: if `mActiveSessionId == null` (draft PREPARING): call `mService.samuraCancelDraftPrompt()` when service non-null; set `mInFlight=false`, `mStopped=false`; `mReducer.removePendingLocalEcho()`; ensure reducer prompt finished without stopped latch; restore `mLastSentText` into `mInput` only when composer text is empty (selection at end); no error card; update composer/status/render; stays promptable draft. If `mActiveSessionId != null`: existing normal cancel (`samuraCancelPrompt(mActiveSessionId)`, `mStopped=true`, `markCancelled`, update status/render) — includes post-DISPATCH adoption.
- `onContinueClicked`: only when active session non-null as today.

**Event filtering while draft:**
- `onUpdate`: if `mActiveSessionId == null` return; else existing session-id guard.
- `onPermissionRequest` / `onElicitationRequest`: if `mActiveSessionId == null` return; else existing guard. `presentPendingPermissionSnapshots` / `presentPendingElicitationSnapshots`: return early while `mActiveSessionId == null`.
- `onConfigChanged` / `onConfigFailed`: ignore while `mActiveSessionId == null`; keep existing session-id guards for live sessions.
- `onPromptFinished` (both overloads): require `mActiveSessionId != null && mActiveSessionId.equals(sessionId)` (fix existing `mActiveSessionId == null || equals` bug so background finishes never affect draft). On matching failure keep existing error card/status behavior.

**Lifecycle / navigation / deep links / delete:**
- `handleSessionOnConnect`: no `samuraNewSession`, no poll. If pending deep link exists, leave for READY resolution; otherwise `enterDraft()` (after refreshing project). Service reconnect/recreation always lands in draft (unless deep link resolves to a load).
- `resolvePendingDeepLink`: clear pending; if target equals `mActiveSessionId` → acknowledge/set UI session/present snapshots; if known (`isKnownSession`) → `switchToSession(target)`; else `fallbackFromUnknownDeepLink()`. `fallbackFromUnknownDeepLink`: `enterDraft()`, refresh project, set `mLastStatus = "Session not found"`, `showToast("Session not found")`, update status — no backend new session, no poll.
- `switchToSession`: abandon PREPARING if `mActiveSessionId == null && mInFlight` (`mService.samuraCancelDraftPrompt()`), clear pending delete; `resetTimelineState()`; set active id; push; bind reducer; `updateHeaderTitle/updateComposerState/updateStatusSubline/updateConfigChips`; toast `"Switched to <name>"`; set load mode; `samuraLoadSession(id)`; present snapshots. No poll fields.
- `startNewSessionFromSheet` (sheet already dismisses): `enterDraft()`, refresh active project; no backend call, no toast "New session started". Do not clear a background live session's backend active marker.
- `onAgentSessionsRefreshed`: keep `ActiveSessionGuard.shouldResetAfterDelete(...)` logic; when true clear `mPendingDeleteSessionId`, `resetTimelineState()`, set `mActiveSessionId = null`, push null, update header/composer/status/chips (draft promptable) — no poll start, no `mIntentionallyNoSession`/suppression. Deleting background/non-shown sessions just refreshes rows/title.
- `onDestroy`: while `mActiveSessionId == null && mInFlight` call `mService.samuraCancelDraftPrompt()` even when `isChangingConfigurations()` (abandon PREPARING on destruction/rotation); after dispatch do not cancel prompt (background continues; recreated activity starts draft). Do not abandon on `onPause`/backgrounding.
- Draft is not persisted; recreated activity/process starts empty draft.

### Remove legacy shims

- Remove `TermuxService.samuraNewSession(String cwd)`.
- Remove `SamuraBackend.newSession(String cwd)` and legacy creation helper(s) no longer used by draft dispatch (e.g. old `createNewSession`/`applyRememberedModel` if superseded by draft-settle helpers); keep only what draft dispatch and normal APIs need. Ensure no remaining `HomeActivity` references.
- `SamuraBackend` must no longer contain `loadOrNew` or suppression code.

### Tests (Task 2)

- Add `DraftSessionGuardTest`: all four helpers (`canPromptDraft`, `shouldAdoptDraft`, `shouldHandleDraftFailure`, `isDraftFilteredStatus`) truth tables and edge cases (`null`/empty ids/statuses, draft filters vs remembered-model/`Session not found` statuses).
- Adapt `ActiveSessionGuardTest`: delete `shouldAdoptPolled` tests; update `statusText` calls for 3-arg precedence (Stopped > Working > lastStatus > Idle; empty status falls to Idle); keep delete-reset guard tests (truncation/switch scenarios unchanged).
- Extend `TimelineReducerTest` for `removePendingLocalEcho`: removes unadopted local echo, leaves adopted user messages/agent/tool/error items and usage/prompt flags, no-op when none, post-hoc `setSessionId` keeps local echo and binds new id.
- Add focused Robolectric `HomeDraftTest` (in `com.termux.app`) covering UI transitions where feasible using a real service instance without `onCreate`/with reflection and driving the activity's backend listener (or extracted helpers where the view harness is not viable); required behaviors:
  - launch lands promptable draft (`New session` header/title, composer/send enabled at READY, status Idle, active id null, no backend session created);
  - first draft send shows local echo + Working/in-flight, adoption callback sets active id without resetting timeline, binds reducer id, applies options, updates header/chips;
  - draft failure clears in-flight, keeps echo, appends error card with `retryText`, stays draft, Retry enabled and sends again; status not stuck on failure;
  - Stop during PREPARING clears in-flight/stopped, removes echo, restores prompt to empty composer, no error card; post-dispatch Stop uses normal cancel path;
  - `New session` resets locally to draft without toast/backend creation; switching abandons PREPARING; unknown deep link shows `"Session not found"` status/toast and promptable draft;
  - delete-active resets to promptable draft; draft ignores background `onUpdate`/config/permission/elicitation/`onPromptFinished` events;
  - READY with a shown session reloads it via `samuraLoadSession` without toast/new session; pending deep link resolves known id via switch/load;
  - destruction during PREPARING requests draft cancel even on config change; after dispatch it does not cancel in-flight prompt; pause does not abandon.
  If an activity-level Robolectric harness cannot exercise a specific wiring point without production test seams, cover the pure decision path and note the deferred UI-only check in the task report (do not add speculative seams).
- Existing suites (`ConfigChipsTest`, `PromptErrorTest`, `SessionTitleTest`, `SessionGroupsTest`, `SessionsSheetSizingTest`, `AgentNotifierTest`, `AgentStatusTest`, `TurnWakeLockPolicyTest`, etc.) stay green.
- Add/adjust tests if any existing tests reference removed fields/APIs (`mSessionInitDone`, poll constants, suppression APIs).

### Commit/report contract

- Write/adapt tests first then implementation; commits tagged `(draft-sessions)` (tests/impl order preferred).
- Do not run local Gradle. Push branch `feature/draft-sessions`, watch CI (`gh run list --repo dunecache/samura-app --branch feature/draft-sessions`, `gh run watch --repo dunecache/samura-app <run-id>`), fix red CI before DONE.
- Report file: `<workspace>/task-2-report.md`; final message only status, commits, CI result summary, concerns, report path.

## Notes and Rulings

- `resolveActiveProjectLocked()` stays at initialize (no session side effect) so missing-project fallback notice still surfaces at startup; cwd is also resolved at draft-send time. If wrong, only the timing of that notice changes (first send vs startup).
- Service `samuraSendDraftPrompt`/`samuraCancelDraftPrompt` delegate to the backend when present and no-op when absent (matching existing `samuraSendPrompt`); no bookkeeping until dispatch callback.
- Cold start/activity recreation always lands in draft; respawn/provider-restart of a still-shown session reloads explicitly from UI on READY.
- Old unused sessions remain for manual delete; no cleanup/migration.
- No new libraries, no protocol changes, no persisted drafts, no draft config-chip presets.
