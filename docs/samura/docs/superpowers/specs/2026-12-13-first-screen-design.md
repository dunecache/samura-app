# Samura first screen — design

- **Status:** Draft for owner approval (not yet approved; nothing built from this doc until approved)
- **Date:** 2026-12-13
- **Base:** `dunecache/samura-app` PR #4 (`feature/acp-backend` → `master`, head `b2a8aa6`, open, not merged); backend in `app/app/src/main/java/com/termux/app/backend/`
- **Visual reference:** `~/quiet-terminal-stubbed.html` (“Quiet Terminal”, stubbed FakeServer UI); previews captured in `~/samura-preview-tmp/` (boot/working timeline, approval prompt, sessions sheet, context sheet, empty new-session state)

## 1. Intent and why

Samura has a finished, CI-green backend that owns one PTY-less `opencode acp` subprocess and exposes it to a future UI (`SamuraBackend`, wired in `TermuxService`). There is no product screen yet: the launcher activity is still upstream Termux’s terminal host.

This design covers the **first product screen** only: the conversation screen a user lands on when Samura opens, built natively over the existing backend. Later screens (settings, codebase, context management) and backend/runtime changes are follow-ups, not part of this slice.

Why this slice first: it is the screen every other Samura surface hangs off (sessions, permissions, composer), and it proves the backend contract end-to-end (prompt → streaming updates → permission → answer) in the shape real users will see.

## 2. Goals

1. **Launch always lands fresh (owner-picked).** Opening Samura shows the empty new-session state (“What should we work on?”) bound to a newly created session — never auto-resumes the previous active session’s timeline. Previous sessions are reached only via the sessions sheet (§2.5), which loads them with replay. No terminal surface. Consequence: the launch path does not exercise `loadSession` replay; the sheet-load path does (§8.2).
2. **Live conversation rendering.** User messages, streamed assistant text, thinking chunks, and tool calls appear as they arrive from ACP `session/update` notifications, with auto-scroll to bottom when already at bottom.
3. **Composer.** A text field + send action sends a prompt to the active session; while a prompt is in flight the action becomes stop/cancel. Queued/second prompts while busy are out of scope for v1 (send is disabled or queues locally — builder settles per §9, my call: disabled with the stop action available).
4. **Permission prompts.** Agent `session/request_permission` requests render inline above the composer with the agent-supplied options as buttons; choosing one answers exactly once via the existing registry. A permission pending while the screen is absent is re-presented from the backend snapshot when the screen returns.
5. **Sessions, minimal.** A sessions sheet (header button) listing known sessions (title/id, cwd, active marker), tap to load (with replay, §8.2), plus “New session” (cwd = `$HOME`, matching `SamuraBackend.newSession`’s existing home-dir default in `loadOrNew`). Launch creates the fresh session through this same new-session path (my call, §10): composer is disabled until the new session id arrives, then enabled; the backend’s own auto-load of its remembered active session at startup is superseded for UI purposes by this explicit new session.
6. **Status is readable.** Backend status strings (`onStatus`) — starting, acp ready, proxy unavailable, prompt errors including unauthenticated/quota errors — show as a human-readable status line/toast, never a hang or crash. Unknown/malformed updates are ignored (backend transport already guarantees the reader survives).
7. **Looks like the stub, dark theme.** Warm dark palette and layout hierarchy from `quiet-terminal-stubbed.html` (see §7), implemented in framework Views (§4).

## 3. Non-goals (explicitly deferred, with trigger)

| Stub feature | Why deferred | Revisit when |
|---|---|---|
| Context ring / % full (header) | Backend has partial `usage_update` token counts (fixtures: `totalTokens`, input/output/cached) but no context-limit source; stub invents 1,048,576 | A real limit source exists (config/usage payload) |
| Model / effort / Build-Plan chips in composer | Backend discards `configOptions` (model select exists in `session/new`/`session/load` results, spike fixtures); no set-model/effort/mode API | `AcpClient` exposes config options + setters |
| Slash-command palette, `@` file mentions | `available_commands_update` is real, but no command execution/files API in backend; files listing not built | Backend gains command/file surfaces |
| Terminal keys row (esc/tab/ctrl/…) | Samura has no PTY/terminal by design; row is a stub leftover | Never, unless a terminal surface returns |
| Codebase / Reducing / Monorepo / Settings views, theme toggle (light) | Separate screens; each needs data APIs that don’t exist | After first screen ships; design each as its own slice |
| Question / plan / subagent / summary / revert cards | No proven ACP equivalents in fixtures (`question`/`plan` are stub inventions; tool calls may carry task-like calls, unverified) | Fixture capture proves the update shapes |
| Diff rendering | `tool_call` payloads may carry locations/content, unverified as diffs | Fixture capture of an edit tool call |
| Hope2333 native bionic binary swap (approach B) | Runtime swap under the same ACP contract; promising (~66MB bionic vs 231MB musl+proxy+preload) but `opencode acp` behaviour in our prefix is unproven | Time-boxed spike after first screen; see §5 |
| Task 3 identity split (`dev.samura`, terminal-module strip) and Task 2 bootstrap release | Owned/gated separately (Task 3 = UI-phase start in the restructure plan; Task 2 = other agent). First screen is built on the current `com.termux` skeleton and becomes installable-alongside-Stock-Termux only after Task 3 | Task 3 lands before on-device verification (plan Task 9) |

## 4. Constraints (binding)

- **Approach A** (owner-picked 2026-12-13): native Android chat UI over the shipped ACP backend (musl binary, `proxy.py` 18080, `libresolvefix`). No PTY, no `opencode serve` HTTP.
- **Plain framework Views, no Compose dependency** — per restructure plan Task 8 (“single-activity plain-Views driver (no Compose dependency)”). RecyclerView/ListView from the existing AndroidX/Material transitive deps is fine; adding Compose is out of scope.
- **Build/test in CI only** (owner rule): GitHub Actions on `dunecache/samura-app` (`.github/workflows/build-apk.yml`: unit tests + `assembleDebug`, Gradle cache, 429 retries). No local Gradle/emulator builds as evidence.
- **Backend contract as shipped**, except the named prerequisites in §8. UI consumes `TermuxService`’s binder API (`getSamuraBackend()`, `samuraNewSession/LoadSession/SendPrompt/CancelPrompt/AnswerPermission`, `setSamuraBackendListener()`) and `BackendListener` (`onStatus`, `onUpdate(JSONObject)`, `onPermissionRequest`). All callbacks marshalled to the main thread by the screen.
- **Stacking:** work lands on top of PR #4’s branch (or a stacked branch) — PR #4 is not merged. (Owner may instead merge #4 first; see §10.)
- arm64-only / targetSdk 28 posture unchanged by UI work.

## 5. Approaches considered

- **A. Native chat UI over shipped backend — CHOSEN.** Conversation screen over ACP stdio backend. Proven runtime on reference device (spike + Task 9 pending); keeps musl/proxy/preload complexity in bootstrap, invisible to UI.
- **B. Native chat UI, swap runtime to Hope2333 bionic binary.** Same screen/backend contract, bootstrap ships Hope’s ~66MB native bionic OpenCode (`Hope2333/opencode-termux`, MIT) instead of musl+loader+`proxy.py`+`libresolvefix`. Cleaner runtime if `acp`/auth/DNS/plugins behave identically under `dev.samura`; unproven (their repo is TUI packaging for stock Termux; GUI explicitly out of scope; no in-repo evidence of exercising `opencode acp`). Deferred to a time-boxed spike; trigger: spike proves initialize/new/load/prompt/permission against the bionic binary in our prefix layout.
- **C. Embed upstream TUI (PTY terminal surface) as first screen.** Rejected: reverses the recorded “drop PTY entirely” decision, shelves the ACP backend, `shift+tab` agent-cycle unreachable on Termux soft keyboard (Hope README documents the `cli.json` `tab` remap workaround), and the product feels like stock Termux.

## 6. How it fits what exists today

- `TermuxActivity` (launcher, 1,013 lines) still hosts the upstream `TerminalView` via `activity_termux.xml` (`TermuxActivityRootView`, drawer, terminal toolbar). Per plan Task 8, this activity is replaced by the single-activity driver; terminal hosting removal itself belongs to Task 3. For this slice: the first screen is a new activity (or `TermuxActivity`’s content replaced) — builder settles exact surgery to minimise churn in the plan phase, with the constraint that the launcher must open the conversation screen, not a terminal.
- `TermuxService` already starts/stops `SamuraBackend` off the main thread and forwards `BackendListener` events to a volatile driver listener (`setSamuraBackendListener`). Events fired before a driver registers are dropped for that driver — §8 handles replay/snapshot recovery.
- Real ACP update kinds (spike fixtures in `spike/fixtures/`): `user_message_chunk`, `agent_message_chunk`, `agent_thought_chunk`, `tool_call`, `tool_call_update`, `usage_update`, `available_commands_update`. Permission params carry `toolCall{toolCallId,name,title,kind,status,locations}` + `options[{optionId,kind,name}]` (fixture `permission_result.json`; validated live answers `{outcome:{outcome:"selected",optionId}}`).

## 7. Screen design (first screen slice)

Text sketch (matches stub hierarchy; stub-only elements marked ✂ deferred per §3):

```
┌────────────────────────────────────────┐
│ [≡]  <session title>        (✂ ring)   │  header: sessions sheet button,
│      <status line>                     │  title (session name or id), status
├────────────────────────────────────────┤
│  ● Earlier … (folded history, replay)  │
│  ● <step/tool rows with ● ○ ◐ dots>    │
│    assistant text (streaming ▍)        │
│    Thought for Ns  ▸ (collapsed)       │
│  ┌ permission card (when pending) ──┐  │
│  │ Allow <tool>?  <cmd/title>       │  │
│  │ [Allow once] [Always] [Reject]   │  │  buttons = agent options, verbatim
│  └──────────────────────────────────┘  │
│        [ ✂ lens pill when scrolled ]   │
├────────────────────────────────────────┤
│  [ Add a note for the agent      ▲/■ ] │  composer; ▲ send, ■ cancel-in-flight
│  (✂ Build · model · effort chips)      │
│  (✂ terminal keys row)                 │
└────────────────────────────────────────┘
Sessions sheet (bottom sheet): session rows (active highlighted;
title-or-id, cwd, status word when known), [New session], (✂ other tabs)
Empty state: “New session / Idle”, heading “What should we work on?”,
sub “Describe a task below.”, composer only.
```

**Update mapping (ACP `session/update` → UI):**

| Update kind | UI |
|---|---|
| `user_message_chunk` | Sent bubble, right-aligned. On live send the screen adds the bubble itself; on replay-after-load it arrives via load — dedupe by content/position is builder’s call (§9), must not double-render. |
| `agent_message_chunk` | Assistant text block; chunks append to the current streaming block (cursor `▍` while streaming). |
| `agent_thought_chunk` | Collapsed mono “Thought…N s” fold, expandable to the thought text. |
| `tool_call` / `tool_call_update` | Timeline row: kind label (from `toolCall.name/kind`), title, status word (pending/running/done/failed from `status`), elapsed timer while pending/running, expandable detail (locations/cmd/raw fields as text). Shell/read/etc. are *not* permission-gated in UI — gating is whatever the agent requests. |
| `usage_update` | Secondary status text (“<tokens> tokens”) when present; no ring (§3). |
| `available_commands_update` | Stored, unused in v1. |
| unknown / malformed | Ignored (logged by existing layers). |

**Permission card:** buttons rendered from the agent’s `options` array (`optionId` + `name`), never hardcoded labels except as fallback. Tap → `answerPermission(requestId, optionId)` exactly once; card dismisses. Multiple pending → stack/queue in arrival order (snapshot order is map order; v1 renders all outstanding, builder settles stacking UI).

**Visual tokens (from stub CSS, dark only):** bg `#1d1c18`, raised `#27261f`, line `#35332b`, ink `#e2dfd2`, mute `#9b978a`, leaf `#a3b588` (primary/send/live-dot/selected), clay `#d0a868` (partial/ask), bad `#d58a7c` (failed/rejected). Typography: system sans for UI text, system monospace for tool/cmd/code (stub’s Plus Jakarta Sans/JetBrains Mono are *not* bundled in v1 — no font downloads; builder may revisit). Touch targets ≥44dp, safe-area insets respected, reduced-motion respected (no breathe animation assumed).

## 8. Backend prerequisites (contract fixes before UI locks on)

These are small, named, and precede/within the first plan tasks — not new features:

1. **Prompt lifecycle signal.** Today `SamuraBackend.sendPrompt` forwards completion nowhere (`onOk` is a no-op; errors go to `onStatus`); the UI cannot reliably know working→idle or morph send→stop. Add a minimal lifecycle callback (e.g. `BackendListener.onPromptFinished(sessionId, stopReason/error)` or status constants) with a unit test, keeping existing callbacks compatible.
2. **Replay on sheet-load (not on launch).** Driver registration is late-tolerant by design, but events before registration are lost to that driver. Launch never loads the old active session (§2.1), so replay is needed only when the user taps a session in the sheet: the screen calls `loadSession(sessionId)` and treats arriving updates as replay (same reducer as live, §7 dedupe rule); pending permissions re-present from `AcpClient.pendingPermissionSnapshots()` (§2.4). No backend change needed if load replays updates as the spike’s `session_load` fixture implies — plan’s first task verifies this assumption against fixtures/code and adjusts (worst case: backend gains an explicit replay-on-register snapshot; cost is small).
3. **API name drift (deferred minor from final review).** `TermuxService` exposes `getSamuraSessions()`/`samura*` vs plan’s `getSessions()`-style names. Rename or alias *before* UI code locks onto the names; keep both during transition if cheaper. Builder settles.
4. **Status strings** stay freeform in v1; UI displays them verbatim. No parsing contracts invented.

Nothing else in the backend changes in this slice: no configOptions exposure, no history API beyond load replay, no model/effort setters (§3).

## 9. Left to the builder (settled in the plan, not owner questions)

- Exact activity surgery (new activity vs replacing `TermuxActivity` content), manifest edits, and how the placeholder terminal activity is retired/excluded in this slice vs Task 3.
- Reducer design: pure-Java `update → timeline item` mapping + append/patch semantics for chunks and tool-call updates, kept unit-testable under Robolectric/JUnit like existing backend tests.
- Send-while-busy behaviour (my call in §2.3: send disabled, stop available), queueing explicitly deferred.
- Layout/resource structure, dp values translated from stub px, scroll/auto-scroll/lens-pill behaviour, expand/collapse state retention across recomposition/replay.
- Copy-button affordance (stub has Copy on tool rows): include if trivial via clipboard, else defer — builder’s call.
- Accessibility labels for icon buttons; TalkBack order for permission card.

## 10. Owner decisions (2026-12-13)

1. **Scope:** minimal slice — §2 as written, all §3 deferrals out of v1.
2. **Launch:** always fresh empty new-session screen (§2.1); no auto-resume.
3. **Task 3:** separate gate after the first screen; built on the current `com.termux` skeleton, CI-gated.
4. **Base:** stacked on PR #4 (`feature/acp-backend`, head `b2a8aa6`).

Resolved by a builder-check subagent pass, which surfaced only these four questions (all now decided above); no other gaps were reported.

## 11. Verification (planned, gated)

- Unit tests (CI): reducer mapping per fixture update kinds, permission snapshot re-presentation, prompt lifecycle callback.
- CI: `:app:testDebugUnitTest` + `assembleDebug` (+ lint per existing workflow practice) green on the branch; APK artifact uploaded.
- On-device (plan Task 9, gated on Task 2 bootstrap release + Task 3 identity): fresh install alongside stock Termux, backend reaches “acp connected”, launch shows the fresh empty screen (not the previous session), prompt streams, permission approve *and* reject exercised, sheet-load replays an old session, kill-mid-prompt relaunch sweep+reload. Not part of this slice’s merge gate beyond CI.
