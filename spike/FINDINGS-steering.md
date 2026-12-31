# Prompt steering semantics — findings (issue #54)

**Agent:** OpenCode 2.3.2, ACP service `packages/cli/src/acp/`
(`agent.ts`, `service.ts`, `turn.ts`) at tag `v2.3.2`.
**Probe:** `spike/probe_steering.py`.
**Evidence level:** shapes/semantics read from the pinned source;
backend behavior implemented and unit-tested in this change
(fake-agent tests below). On-device capture remains (commands at
the end) — no fixture here claims a device run.

## Result (source-verified)

The agent **does** accept mid-turn steering, via an interim
extension, and **rejects** a second plain prompt:

| Attempt while a prompt is in flight | Outcome |
|---|---|
| `session/prompt` (2nd) | Rejected synchronously, before any turn setup: agent error `Session already has an active ACP prompt: <sessionId>` (`ServiceFailureError` → JSON-RPC `-32603` internal error). Nothing is queued agent-side. |
| `_session/steering {sessionId, prompt:[…]}` | `{outcome:"injected"}` — the message is submitted into the running turn (core `session.prompt` with `delivery:"steer"`, `resume:false`; synthetic embedded-context parts likewise steered). The running turn's eventual reply incorporates it; the steering request itself returns as soon as it is submitted, it does not wait for turn end. |
| `_session/steering` on an idle session | `{outcome:"promptRequired", reason:"noRunningTurn"}` — and **no turn is started** (`resume:false` is commented in source: "a steer never starts a turn"; if the turn ends between the agent's check and submit, the message stays queued in core rather than starting one). |
| `session/cancel` (notification) | Interrupts the running ACP turn (fiber removed; core interrupt; wind-down drain bounded by a 5s cancel-drain timeout before abandon). The in-flight `session/prompt` request then resolves with stopReason `cancel`/`interrupted` mapping as today. |

Advertisement: `initialize` returns
`_meta: {steering: {supported: true}}` ("Interim extension until ACP
has native mid-turn steering" — `agent.ts`). The request params are
schema-checked agent-side (`{sessionId: string, prompt: array}` of
normal ACP prompt blocks); a malformed shape gets invalid-params.

Unknown session steering: `sessions.require` fails first with
session-not-found (`-32602`).

So the three candidate semantics resolve to: **steer if running,
else queue-and-deliver as the next prompt; never a second prompt.**

## What Samura does with this (implemented here)

`AcpClient.steer()` + `SamuraBackend.sendPromptOrSteer()`:

- Idle → normal `session/prompt` (`PromptDispatch.SENT`).
- In flight → `_session/steering`:
  - `injected` → done (`STEERED`), nothing queued.
  - `promptRequired` (turn ended between check and steer), any
    other/unknown outcome, or a steer request error → depth-1
    per-session queue (`QUEUED`, latest message wins); delivered
    exactly once as the next prompt at the in-flight prompt's
    completion. On delivery no `onPromptFinished` fires for the
    superseded prompt — the turn continues from the driver's
    perspective (service-layer status/wakelock remain in-flight)
    and the single completion callback fires when the queued
    prompt finishes.
- Stop (`cancelPrompt`) discards the queued message before
  cancelling, so a cancelled turn never delivers it. Session
  delete/close confirmations also discard that session's queue;
  queues are pinned to their connection generation, so a respawn
  drops (never misdelivers) a stale queue. Session-switch
  isolation is by queue key: session A's queued message can only
  deliver on session A's prompt completion.
- Permission/question cards are not behind the queue: they ride
  the running turn's own ask queue agent-side, and steering does
  not touch them (a steer can be injected while a permission card
  is pending; the card still blocks the turn until answered, and
  the queued follow-up still waits for turn end).

Deliberately **not** changed: the composer still locks during a
prompt (`HomeActivity.updateComposerState` disables the input and
turns Send into Stop). Unlocking it with a visible queued chip is
ticket #67; the dispatch API above is what it will call
(`TermuxService.samuraSendPromptOrSteer`, with the same
started-bookkeeping as `samuraSendPrompt`).

## Tests (this change)

- `AcpClientTest`: `_session/steering` params shape; `injected` and
  `promptRequired`/`noRunningTurn` parsing.
- `SamuraBackendTest` (fake agent): idle dispatch sends directly;
  injected steer produces no second prompt; `promptRequired`
  queues and delivers exactly once with a single completion
  callback; cancel discards the queue; no-handle dispatch fails
  through the existing prompt-failed path.

## On-device capture (remaining)

```
BIN=$HOME/opencode-minimal/bin/opencode HOME_DIR=~/scratch54 \
SPIKE_PREFIX=$HOME/opencode-minimal \
python3 spike/probe_steering.py
```

The probe runs a 25s `sleep` tool turn, tries a second prompt and
a steer mid-turn, then steers again on idle, and records each
response plus whether the steered marker reaches the final reply.
Fixture: `spike/fixtures-steering/steering.json`. A device run
that contradicts the table above (e.g. second prompt accepted)
falsifies the source reading and should update this file before
#67 builds on it.

## Recommendation

Build #67 on **steer-first, queue-on-promptRequired** exactly as
above. Stop must remain one-tap and must discard the queue (done
backend-side; the composer work in #67 must not gate Stop behind
the queued chip). Do not implement client-side "next prompt"
queueing that fires immediately at prompt-finish without trying
the steer first — mid-turn injection is strictly better UX and
the agent already supports it.
