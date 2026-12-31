# session/fork, session/resume, session/close wire shapes — findings (issue #55)

**Agent:** OpenCode 2.3.2, ACP service `packages/cli/src/acp/`
(`agent.ts`, `service.ts`, `sessions.ts`) + ACP SDK 1.6.0 schema,
at tag `v2.3.2`.
**Probe:** `spike/probe_fork_resume_close.py`.
**Evidence level:** shapes/semantics read from the pinned source +
SDK schema; backend wrappers implemented and unit-tested here
(fake-agent). On-device capture remains (commands at the end).

## Advertised capabilities

`initialize` → `agentCapabilities.sessionCapabilities:
{additionalDirectories: {}, close: {}, delete: {}, fork: {},
list: {}, resume: {}}`, `loadSession: true` (`service.ts`).
All three methods below are registered handlers in `agent.ts`;
none is called by Samura today.

## Shapes

### session/fork

Request: `{sessionId, cwd, mcpServers?, additionalDirectories?, _meta?}`
(`cwd` and `sessionId` required). Response:
`{sessionId (new), configOptions}` — same shape as `session/new`.

Semantics (`service.forkSession`):
- `cwd` **must resolve to the source session's own directory**;
  otherwise `SessionDirectoryMismatchError` → `-32602` invalid
  params, `session <id> does not belong to cwd: <cwd>`.
  (SDK-unstable fields `cursorId`, `systemPrompt`, `configOptions`
  exist in the schema but this agent ignores them; it does parse
  `additionalDirectories` and activates them on the fork.)
- The fork is a core `session.fork` copy: full message history up
  to the fork point, then independent. It inherits the source's
  additional-directory grants, replaced by the request's.
- The fork is **attached** server-side (like `session/new`) and
  returned config options are the fork's current selection.
- It therefore appears in `session/list` like any other session.
- No guard against forking while the source has a prompt in
  flight — unprobed on device; don't lean on it (see
  Recommendation).

### session/resume

Request: `{sessionId, cwd, mcpServers?, additionalDirectories?, _meta?}`.
Response: `{configOptions}` (no `sessionId`).

Semantics (`service.resumeSession`): same cwd-must-match rule and
error as fork/load. Re-attaches the session and activates the
requested additional directories, then returns options **without
replaying history** — the mirror image of `session/load`, which
streams the full `session/update` history before returning
`{configOptions}` (`ACPReplay.history`). Unknown session →
session-not-found `-32602` (via `getSession`).

### session/close

Request: `{sessionId}` only. Response: `{}`.

Semantics (`service.closeSession` → `turn.close` +
`sessions.detach` + `discardUnprompted`):
- Detaches the session from this connection and frees its
  resources. If an ACP prompt is running for it, that turn is
  interrupted (fiber removed); otherwise the core session is
  interrupted.
- **Never-prompted sessions are deleted, prompted ones survive:**
  a session created via `session/new` on this connection that has
  zero messages is removed agent-side on close (`discardUnprompted`
  checks `message.list` first, so another client having used it
  keeps it alive). A prompted session remains in `session/list`
  and can be re-attached by `session/load` (with replay) or
  `session/resume` (without).
- After close, `session/prompt` for that id fails
  session-not-found until re-attached.
- Closing an unknown/already-closed id is effectively a no-op
  success (interrupt miss is swallowed; detach is a no-op), so
  close is idempotent from the client's side.
- Contrast `session/delete`: unconditional removal + detach +
  turn cancel; close is the detach-with-maybe-discard above.

## Parameter rules (summary)

| Method | Required | cwd rule | On wrong/unknown |
|---|---|---|---|
| `fork` | sessionId, cwd | = source session's directory | `-32602` mismatch / not-found |
| `resume` | sessionId, cwd | = session's directory | `-32602` mismatch / not-found |
| `close` | sessionId | — (no cwd field) | no-op `{}` |

`mcpServers` defaults to the empty list Samura already sends;
config-file servers are unaffected either way (#53).

## Implemented here (backend only)

- `AcpClient.forkSession/resumeSession/closeSession` with the
  shapes above (wire-tested in `AcpClientTest`, incl. a
  missing-`sessionId` fork result treated as an error and
  close-params carrying no `cwd`).
- `SamuraBackend.forkSession`: cwd from the registry (the agent
  rejects any other), fork registered under the source cwd/title
  on agent confirmation only, config options stored + notified,
  list refreshed, **active session unchanged**; failures surface
  as `session/fork failed [<id>]: …` with no registry mutation.
- `SamuraBackend.resumeSession`: mirror of `loadSession` minus
  replay (sets active, clears auto-create suppression, stores
  options).
- `SamuraBackend.closeSession`: discards pending
  permission/questions + any queued follow-up for the session,
  evicts cached config options, keeps the registry entry and
  list snapshot; when the closed session was active it sets
  persisted auto-create suppression (so a respawn doesn't
  immediately re-attach it) and surfaces `No session`, like
  delete-active. Failures change nothing.
- `TermuxService` passthroughs `samuraForkSession` /
  `samuraResumeSession` / `samuraCloseSession`, including the
  no-backend readable-failure shapes.
- `SamuraBackendTest` (fake agent): fork registration without
  switching active + refreshed list contains the fork; fork
  error leaves registry untouched; fork-without-handle status;
  resume sets active + stores config with the session's cwd;
  close-active suppression semantics; close error leaves state.

No UI in this change: the sessions-sheet Fork action is #62.

## Ranking for UI investment

1. **Fork — build first (#62).** High user value (branch an idea
   without disturbing the original), low risk: one call, confirmed
   state only, appears in the existing list/grouping/delete flows
   untouched. Gate the row action on the source being idle until
   fork-during-prompt is probed on device.
2. **Resume — keep backend-only for now.** Correct primitive for
   re-opening a session whose timeline the UI already holds, and
   strictly cheaper than load (no replay stream). It earns UI
   only if/when a switch path stops rebuilding from load; wiring
   it behind the current load-based switching today would
   double-attach for no visible gain.
3. **Close — skip as a user action.** No user-visible verb maps
   to it ("archive" would really be delete; "close" would confuse
   by detaching a session that then still lists). Its value is
   internal (releasing a switched-away session) and its
   never-prompted-discard behavior is exactly the kind of
   surprising side effect that should not be exposed as a button.

## On-device capture (remaining)

```
BIN=$HOME/opencode-minimal/bin/opencode HOME_DIR=~/scratch55 \
SPIKE_PREFIX=$HOME/opencode-minimal \
python3 spike/probe_fork_resume_close.py
```

Captures: wrong-cwd fork error, fork + list presence, load-fork
replay update kinds vs resume update kinds (expect replay only on
load), fork survives close in list + load-after-close, fresh
never-prompted session gone after close + load-after-close error,
unknown-id close. Fixture:
`spike/fixtures-fork-resume-close/fork_resume_close.json`.
