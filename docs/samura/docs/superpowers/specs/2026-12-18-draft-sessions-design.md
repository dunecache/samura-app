# Draft sessions — create a session only on first prompt

Date: 2026-12-18 · Status: draft for owner approval · Scope: session creation lifecycle across `app/` (backend, service, home screen). A `samura-app` change; this repo holds the spec.

## Why

Opening and closing Samura repeatedly leaves unused sessions in the sessions sheet. Every launch, activity reconnect, and "New session" tap creates an ACP session eagerly:

- `HomeActivity.handleSessionOnConnect` calls `samuraNewSession` on every connect (`HomeActivity.java:1221-1244`);
- the sheet's "New session" calls it again (`HomeActivity.java:5683-5699`);
- the backend's `loadOrNew` auto-loads the remembered active session or creates a new one on every initialize (`SamuraBackend.java:1383-1412`);
- the poll loop exists only to adopt that auto-created id (`HomeActivity.java:474-527`).

The owner wants the `opencode` behavior: a new conversation is only a draft; no `session/new` happens until the user actually sends a prompt. Owner picked approach A below (backend owns draft-to-session creation as one step).

## What the user sees

```
Launch / reopen app
┌────────────────────────────────────────┐
│ [≡]  New session · <project>            │  header title "New session"
│      Idle                               │  no "Starting session"/dead "No session"
├────────────────────────────────────────┤
│                                        │
│        What should we work on?          │  empty state, composer enabled
│        Describe a task below.           │
│                                        │
│  [ Add a note for the agent       ▲ ]  │
└────────────────────────────────────────┘

Type a first prompt and send:
  local user bubble appears immediately (existing optimistic echo),
  session/new runs once, then session/prompt on the new id;
  header/title, config chips, permissions and streaming behave as today.
```

- Closing and reopening without sending leaves no new session behind.
- Sessions sheet "New session" closes the sheet and returns to this empty draft; no network call.
- Deleting the active session also lands in this same promptable draft (no dead end).
- The draft never appears in the sessions sheet and is never persisted.

## Goals

1. **No session without a prompt.** Launch, activity reconnect/recreation, sheet "New session", unknown deep-link fallback, and deleting the active session never send `session/new`. Startup also does not auto-load the old active session.
2. **First prompt from a draft creates and prompts in one user action.** One service call runs the sequence the backend owns: create session in the active project → capture config → apply remembered model → send prompt → publish the new active session.
3. **No orphan or unused sessions.** A session that is not being prompted is never registered, listed, or left behind by a cancelled/abandoned draft send.
4. **Draft is usable.** The composer is enabled in the draft once the backend is ready, with the same local echo, in-flight stop, error card + Retry, and streaming behavior as a live session.
5. **Existing session behavior unchanged.** Loading, switching, deleting, grouping, rename, project selection, remembered model, notifications, wakelocks, and deep links to real sessions keep working.

## Non-goals

- **Pre-session model/mode/effort picking.** Config chips need `session/new`/`load` options; they stay disabled in the draft and the first prompt uses the remembered model as today. A draft config preset is out of scope.
- **Persisting drafts.** Unsent composer text/draft survives neither process death nor rotation; the draft is the blank new screen.
- **Cleaning up old unused sessions.** Sessions already created by older builds stay in the list and are deleted manually.
- **Attachment-specific work.** The composer-attachments work is not built; its send path should later ride the same draft-send seam. No attachment UI here.
- **Changing ACP or `opencode acp`.** No protocol changes; only Samura's local lifecycle.
- **Always keeping an active backend session for the service.** Notifications and deep links are keyed per session id and do not require a loaded active session at rest.

## Constraints

- Plain framework Views, existing AndroidX/Material deps, no new libraries.
- Build/test via the app repo's CI (`.github/workflows/build-apk.yml`); no local Gradle/emulator evidence.
- Backend stays the owner of registry, config options, remembered model, active project, and session lifecycle; the home package must not depend on backend internals beyond existing APIs.
- Keep existing session APIs and callbacks compatible where other code still uses them; new callbacks may have defaults.
- Readable status/error shapes stay consistent with `PromptError` and existing status filters.
- Ultra-concise App repo tests follow existing patterns (pure helpers, Robolectric where needed).

## Approaches considered

1. **Backend owns the draft; one call creates + prompts (chosen).** Cold start stops auto-load/auto-create. The UI shows a no-session draft; the first send hands the prompt to the backend, which creates the session, applies remembered model, and dispatches the prompt, publishing the new id before streaming. The backend already owns every piece of that sequence and the registry; the UI cannot race a two-step create-then-send. The old post-delete session-less state becomes the normal draft; suppression is removed as a special case.
2. **UI coordinates lazy creation.** UI holds a draft flag; first send calls existing `samuraNewSession`, waits via the existing poll for the id, then sends the prompt. Less backend change, but first send becomes two round trips with new races (switch while creating, creation succeeds but prompt fails leaving the unused session this work is meant to eliminate, more poll states).
3. **Create eagerly, delete if untouched.** Keep today's flow and delete empty auto-created sessions on exit/launch. Small UI change, but sessions still exist on the agent side, cleanup cannot run after a kill, and it races the user typing.

## Design

### Model: draft vs session

A **draft** is a UI state with no shown session: `mActiveSessionId == null`, the timeline is empty (or holds a pending first send), and no session is created for it. It is the launch state, the sheet "New session" state, the post-delete state, and the unknown-deep-link fallback. A **session** is any id loaded by `session/load` (sheet tap, deep link, respawn reload) or registered by `session/new` at first-prompt dispatch.

The draft is purely a UI state: entering a draft locally ("New session", launch) needs no backend call and does not clear a session the backend still has loaded/running in the background. At cold backend start the backend has no live active session; after that its active id is simply the last session it loaded or created this run, which may be a background session while the UI is in draft. "Backend has no session for a draft" means the draft owns no session; it does not require clearing another session's active marker.

Local registry metadata (titles, cwds, remembered model, active project) persists as today. The persisted "active id" is not auto-loaded at cold start and is not treated as a live active session on a new backend run.

### Backend — `SamuraBackend`

- **Cold start:** after `initialize`, do not call `loadOrNew` — no automatic `session/load` and no `session/new`. The backend's live active id starts empty (`getActiveSessionId()` returns null until this run explicitly loads or creates a session). `refreshAgentSessions` and READY publication still happen as today. Persisted sessions are still merged/listed for the sessions sheet.
- **Existing-session recovery across a backend respawn:** a session that is still shown in a live foreground activity when the ACP handle dies and respawns is reloaded through the explicit load path once the backend is ready again (the UI/service re-issues `loadSession` for the id it still shows; the UI replays that conversation through the existing load path rather than leaving a dead session on screen). This is an explicit reload of an existing session, never a new one. Cold launch and activity recreation do not trigger it (they land in draft).
- **Remove `suppressAutoCreate`** (registry field, persistence, and branches) — there is no auto-create path left to suppress. Delete-active simply clears active; there is no replacement session.
- **Replace the explicit `newSession` entry point** with a draft-send path used only by the first prompt. Input: prompt text (future attachments extend the payload); cwd resolved from the active project at send time, using the existing `activeProjectCwd()` resolution/fallback notice. Guards: require a live handle (readable status/failure otherwise); allow only one draft attempt in flight at a time; a second call while one is pending is ignored/rejected (the UI also disables send in flight).
- **Draft-send state machine.** The attempt has two phases; **prompt dispatch is the boundary**:

  **PREPARING** — nothing is registered, active, or shown as a session yet.
  1. Send `session/new` with the resolved cwd.
  2. On success, keep the returned id and parsed config options on the attempt (do **not** write registry/active or notify the driver yet).
  3. If a remembered model differs and is offered, run the existing apply and wait for its `set_config_option` confirmation (or failure, which keeps the server default with today's status; unavailable/current proceed immediately as today). This preserves "a new session starts on the remembered model" for the first turn instead of racing it.
  4. If the attempt is cancelled/abandoned while PREPARING: never register or prompt. If `session/new` already succeeded (or succeeds later), best-effort `session/delete` that id so no unprompted session remains. Report a cancelled outcome and ignore any late callbacks via an attempt generation guard.
  5. Any failure in PREPARING (creation error, dead/stale handle): no registry entry, no active id, no prompt; surface the readable failure and the draft-failure outcome.

  **DISPATCH** — exactly one step under the lock/handle checks, immediately before prompting.
  1. If the attempt was cancelled/abandoned first, take the PREPARING cancel path (delete best-effort, no registration, no prompt).
  2. Register the session info (cwd, no title), set it active, save, store the captured config options, bump the session-list refresh generation.
  3. Notify the new session id to the service/driver **before** the prompt starts and before any updates for it stream, so the service registers prompt bookkeeping and the UI binds the timeline.
  4. Send `session/prompt` through the existing prompt path (title refresh scheduling, `onPromptFinished`, error classification, pending permission/elicitation handling).

  After DISPATCH the session is an ordinary prompted session: prompt failure follows the existing path (the session exists because the user prompted it), and cancellation is the normal `cancelPrompt(sessionId)`. There is no UI adoption rollback: the UI only learns the new id at DISPATCH.
- `session/new failed: ...` statuses stay readable/classifiable; the draft-failure outcome lets the UI show the existing error card + Retry while staying in draft.

### Service — `TermuxService`

- Replace `samuraNewSession` with draft-send/cancel binder methods (names builder's call, e.g. `samuraSendDraftPrompt(text)` / `samuraCancelDraftPrompt()`).
- Extend `BackendListener` (default methods if useful) with the two draft outcomes the UI needs before `onPromptFinished` exists:
  - new session created/adopted with its id (so the UI can bind the reducer/timeline before prompt updates);
  - draft send failed before prompting (so the UI clears in-flight, shows the error/Retry, and stays in draft).
- **Notifications/wakelock:** the service cannot mark `promptStarted(sessionId)` at call time because the id is not known yet. On the session-created callback it performs the same bookkeeping `samuraSendPrompt` does today (cancel that session's pop, `mAgentStatus.promptStarted`, turn wakelock policy, update notification) **before** forwarding the event to the activity, so notifications, wakelock, stop, and notification taps behave identically once a prompt is running. Draft-send failure before prompting leaves no agent-status/wakelock residue. Draft cancel before the prompt is sent clears any pending draft bookkeeping.
- UI session reporting (`setAgentUiSession`) works unchanged: draft reports null; once created the UI reports the new id.

### UI — `HomeActivity`

- **Launch/connect:** `handleSessionOnConnect` lands in the draft instead of calling `samuraNewSession`; provisioning READY/FAILED updates refresh the draft's composer/status (not gated behind a one-shot session init). Deep-link handling stays; unknown target shows "Session not found" and lands in the draft (no replacement session). Remove the new-session poll machinery (`mPollRunnable`, poll fields/toast, `startPollForNewSession`, `mPolling`) and the poll-only `ActiveSessionGuard.shouldAdoptPolled` / polling status branch. Keep the delete reset guard (adapt to "backend active is null → draft").
- **Draft rendering:**
  - Header title: `New session` (with ` · <project short name>` when a non-Home project is active), matching today's placeholder display without a session id.
  - Empty state ("What should we work on?") shows when the timeline is empty, as today.
  - Status subline: `Working` while a draft prompt is in flight, else the last backend status, else `Idle` once usable; no `Starting session` poll text and no permanent `No session` state. The legacy delete-active `No session` status is filtered while in draft so a deleted session lands in the same `Idle` draft as launch. Remove/replace `mIntentionallyNoSession`.
  - Composer: enabled in draft when the service is connected, provisioning is READY, and not in flight. Send enabled under the same condition; empty text is ignored. Config chips stay disabled (no options); ring shows unknown/dash as today without usage.
- **First send from draft:**
  - Same optimistic path as `sendPromptText`: clear input, append local user bubble, set in flight, show Working/stop action, then call the draft-send binder method (no session id passed).
  - The UI learns the new id only at DISPATCH (the backend has already created the session, captured config, and settled the remembered model): adopt the new id **without resetting the timeline** (keep the local echo), bind the reducer to the new id (`setSessionId` supports post-hoc binding), push agent UI session, update header/composer/chips/status. Config capture for the new id is delivered after adoption and fills chips; subsequent updates stream normally and reconcile with the local echo through the existing reducer rules.
  - On failure before dispatch (PREPARING): clear in-flight, append the existing prompt-error card with `retryText = mLastSentText` while staying in draft (`mActiveSessionId == null`); keep the local echo. Retry from that card in draft goes through the same first-send path.
  - Stop while the draft attempt is PREPARING: abandon it (the backend deletes any created-but-unprompted session best-effort). The UI clears in-flight, removes the unsent local echo, puts the prompt text back in the composer (when the composer is empty), and returns to the promptable draft with no error card. Once DISPATCH has happened (id adopted), Stop behaves as today: normal cancel on the new session (stopped state + Continue).
- **Draft event filtering:** while in draft, session-scoped events (`onUpdate`, config changes/failures, permission/elicitation requests, `onPromptFinished`) are ignored unless they belong to the current draft attempt's adopted session (which sets `mActiveSessionId`, so the normal session filters apply). A background session's updates/finish must never render into or clear state on a draft.
- **Backend respawn while a session is shown:** when the handle is lost and the backend becomes ready again, the screen reloads the session it still shows through the existing load/replay path (see backend recovery above); no new session is created. Draft/cold launch does not reload anything.
- **Reconnect/recreation:** activity recreation while a session was showing lands in the draft (same "always fresh" connect rule, now with no created session); the previous conversation stays in the sessions sheet and notifications/deep links still open it. A draft attempt still in PREPARING when the activity is destroyed is abandoned (best-effort delete, no prompt); backgrounding/pausing does not abandon it. Once DISPATCH has happened, the prompt keeps running in the background, the recreated activity lands in draft, and the session appears in the sheet/notifications as usual.
- **Sheet "New session":** close sheet, reset to empty draft locally with no backend call and no "New session started" toast. If a draft attempt is PREPARING, abandon it first (same stop/abandon rules). If a live session was active, it keeps running in the background and the backend's active marker stays on it; a dispatched prompt also keeps running.
- **Delete active:** existing delete flow returns to the draft; the draft is promptable (composer enabled), timeline/config reset, header `New session`. Delete guard must still ignore truncated snapshots during switches. Deleting a background backend-active session while the UI shows another session or draft only refreshes the list.
- **Switch/load session:** discard draft local state (timeline/local echo/error) and abandon any PREPARING draft attempt; switched-to session loads/replays as today. Late callbacks from the abandoned attempt are ignored (attempt/session guard).
- **Unchanged:** live-session send/cancel/continue, permission and elicitation cards/snapshots, timeline reducer/replay, session sheet content/grouping/projects/rename/delete, config chips behavior in sessions, deep links to real sessions, close confirmation, notifications UI.

### Edge cases settled

| Case | Behavior |
|---|---|
| Launch, close, relaunch, never type | Zero `session/new`; draft each time; no new sheet rows. |
| Cold backend start after prior active session | No `session/load`, no `session/new`; draft; session remains listed. |
| Activity reconnect/rotation mid-session | Lands in draft; no new session; session still in sheet. |
| Backend respawn while a session is still shown | Shown session reloaded via load/replay after READY; no new session; follow-up prompts work. |
| Double-tap send / concurrent draft sends | UI in-flight disables send; backend accepts only one pending draft attempt. |
| Backend not ready when draft send tapped | Composer/send disabled until provisioning READY (same effective gating as today's session wait); typed draft text stays in the field if readiness arrives. |
| `session/new` fails | No registry/active entry, no prompt; error card + Retry in draft; readable status. |
| Remembered model apply fails | Existing status; prompt proceeds on server default; session exists. |
| Stop before DISPATCH (during PREPARING) | Attempt abandoned; created session deleted best-effort; no prompt/registration; local echo removed, prompt text restored to composer, promptable draft, no error card. |
| Switch / New session / activity destruction while PREPARING | Attempt abandoned; created session deleted best-effort; no prompt, no registry/active adoption, no orphan row. |
| Stop after DISPATCH | Normal stop/Continue on the created session. |
| Activity destruction after DISPATCH | Prompt keeps running in background; recreated activity lands draft; session in sheet/notifications. |
| Delete active session | Promptable draft, not a dead state. |
| Unknown deep link | "Session not found" toast; draft. |
| Backend handle lost during draft attempt | PREPARING → failure/abandon per stage, no orphan; DISPATCHED → existing prompt failure/handle-lost path; draft stays promptable after respawn. |

### Calls made (not owner decisions)

- Draft config chips disabled; no pre-prompt model/effort/mode selection in this slice.
- Draft not persisted across recreation/process death.
- Unknown deep link falls back to draft with toast.
- Already-created unused sessions are left in the sheet for manual delete.
- Suppression flag is removed rather than repurposed.
- Backend clears live active state at cold start while keeping persisted session metadata; entering a draft from an active session does not clear a background session's backend active marker.
- Prompt dispatch is the adoption boundary: PREPARING attempts are invisible to registry/UI; Stop/cancel during PREPARING deletes any created session best-effort and restores the typed prompt to the composer; only after DISPATCH is the session adopted and Stop a normal cancel.
- Activity destruction while PREPARING abandons the attempt; pausing/backgrounding does not.
- A session shown in a live foreground activity survives a backend respawn via explicit reload/replay; cold start and activity recreation stay in draft.
- Exact method/callback names, helper extraction, and internal cancellation mechanics are the builder's call; observable behavior above is binding.

## Tests / verification

App repo CI (`:app:testDebugUnitTest` + `assembleDebug`) with app-repo tests following existing conventions; on-device check deferred to the APK round.

- **Backend (`SamuraBackendTest`):**
  - cold startup with cold registry and with persisted prior active sends neither `session/new` nor `session/load`, still reaches READY and refreshes the list;
  - draft send success: one `session/new` in the active project, remembered-model settle before dispatch, registry/active/config stored at dispatch, session-created notification precedes prompt, prompt sent on returned id, title refresh scheduled;
  - draft send with remembered model: model set confirmed before prompt; failure keeps server default and still prompts; current/unavailable model cases match today;
  - draft send `session/new` failure: no registry/active entry, no prompt, failure outcome + readable status;
  - cancel/abandon while PREPARING (before and after `session/new` returns, including during model settle): created session deleted best-effort, never registered/adopted/prompted, no late publish over newer session/load;
  - post-DISPATCH cancel/error uses normal cancel/prompt-failure path;
  - double draft attempt ignored/rejected; handle loss per phase;
  - reload of a still-shown session after respawn (explicit load, no `session/new`).
  - Existing `newSession`/suppression/`loadOrNew` tests rewritten to the new lifecycle.
- **Service/notifications:** dispatch triggers promptStarted/wakelock/notification bookkeeping with the new id before prompt streams; PREPARING failure leaves no residue; PREPARING cancel clears pending attempt; existing live-session tests unchanged.
- **UI/helpers:** draft decisions/state transitions covered through pure helpers where possible (replace/adapt `ActiveSessionGuard` tests) plus focused Robolectric checks: launch draft with no backend calls, header/status/composer in draft, first send adopts id at dispatch without restarting timeline, PREPARING failure error card + Retry from draft, Stop during PREPARING restores prompt/removes echo, New session resets locally, delete-active promptable draft, unknown deep link draft, pending draft abandoned on switch/destruction, draft ignores background session events, backend-respawn reload of shown session, post-DISPATCH recreation keeps prompt running.
- Existing session, config-chip, notification, deep-link, and reducer suites stay green (minus explicitly superseded launch/poll expectations).
