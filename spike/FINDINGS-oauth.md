# OAuth provider sign-in paths on Android — findings (issue #68)

**Agent:** OpenCode 2.3.2, ACP `packages/cli/src/acp/service.ts`,
auth CLI `packages/cli/src/commands/handlers/auth/login.ts`,
provider plugins `packages/core/src/plugin/provider/`, MCP OAuth
`packages/core/src/mcp/oauth.ts`, at tag `v2.3.2`.
**Probe:** `spike/probe_oauth_paths.py` (ACP variants + bounded,
cancelled CLI initiations; codes scrubbed; `auth export` never run).
**Evidence level:** flows/shapes read from the pinned source;
ProviderCatalog metadata + tests implemented here. No real
sign-in was completed in the sandbox (no subscription accounts,
no device) — per-path device steps at the end.

## Headline: ACP cannot sign a provider in

`initialize` always advertises exactly one auth method:

```json
{"id": "opencode-login", "name": "Login with opencode",
 "description": "Run `opencode auth login` in the terminal"}
```

- Only if the client sends `clientCapabilities.auth.terminal`
  does it gain `"type": "terminal", "args": ["--login"]`.
- Only if the client also sends
  `clientCapabilities._meta["terminal-auth"] === true` does it
  gain `_meta["terminal-auth"]:
  {command: "opencode", args: ["auth", "login"], label: "OpenCode Login"}`.
- `authenticate {methodId: "opencode-login"}` returns `{}` and
  **does nothing** (no login is performed); any other methodId is
  `-32602` unknown-auth-method.

Samura today sends neither capability (`AcpClient.initialize`) and
ignores the result; connect is API-key-only
(`ProviderCredentials.save` writes `{type:"key"}` rows,
`SamuraBackend.connectProvider` then restarts the ACP generation).
So #69's choice is binary: **run the agent's terminal-auth command**
(the method the agent actually offers), or drive the core
integration HTTP API the CLI uses (not ACP; more surface, and the
ACP child embeds its server internally). Recommendation below
picks terminal-auth first.

## Per-provider flows in the bundled agent (CLI `auth login`)

The CLI drives core "integrations": `connect` → attempt
`{attemptID, mode, url, instructions, paste?}` → poll `status`
every 500ms (mode `auto`) or paste a `code` (mode `code`);
interrupting the CLI cancels the attempt via a finalizer. On
Android the relevant question per flow is only: *does anything
need to land back on a local port, and can the user get there
from the phone browser?*

| Provider (catalog id) | Agent method(s) | Shape | Android verdict |
|---|---|---|---|
| `github-copilot` | `device` | RFC 8628 device-code, mode auto (agent polls token endpoint); form: `deploymentType` github.com/enterprise (+enterprise URL) | **Best fit.** No listener, no callback, no app-link return: user opens `verification_uri` in the phone browser, enters `user_code`, approves, returns. Browser-closed/denied are just expiry/error states. |
| `opencode` (and `opencode-go`) | device (ConsoleAccess) | Device-code auto-poll against the OpenCode console server | Same as Copilot: **device-code, viable** |
| `openai` | `chatgpt-headless` | Device-code (`auth.openai.com/codex/device`), auto-poll | **Viable** (preferred OpenAI path) |
| `openai` | `chatgpt-browser` (legacy) | Loopback auto: agent binds `http://localhost:1455/auth/callback` (fallback 1457, PKCE+state), **with paste-the-redirect-URL fallback** (`submit` state-checked) | Plausible but second choice: needs the system browser to reach a loopback port held by the `opencode` process (device-global loopback on Android ⇒ expected to work; still must be proven on device), plus fixed-port collision handling. Paste fallback covers reachability failure. |
| `anthropic` | `claude-login` (**external**) | Login belongs to a separate `claude` CLI binary; the plugin never sees a token; without it the connection reports `needs_auth` ("Claude Code is not installed…") | **Not viable in Samura**: the stripped bootstrap ships no `claude` binary. Stays API-key-only. |
| `gitlab` (not in catalog) | loopback | Fixed `http://127.0.0.1:8080/callback`, auto + paste submit; hard error if the port is busy | Same loopback caveats, no fallback port. Only relevant if GitLab enters the catalog. |
| `google` | — | No OAuth integration in core at this tag (Vertex = API key/ADC) | **API-key-only** |
| everything else in `ProviderCatalog` | — | key method only | **API-key-only** |

Mode `code` (paste an authorization code into the terminal) is
the generic fallback shape: the CLI prompts on the same terminal,
which in Samura means the user pastes from the browser into the
Samura terminal tab — workable without any return-to-app plumbing.

MCP-server OAuth (ticket #65's concern, distinct from provider
OAuth): core registers each remote MCP server as an OAuth
integration and runs a loopback listener on `127.0.0.1`
(ephemeral port unless `oauth.callback_port`/`redirect_uri` pin
one), PKCE + 32-byte state, paste fallback
(`packages/core/src/mcp/oauth.ts`). Same Android loopback
question as `chatgpt-browser`, plus it lives behind the core API
Samura doesn't currently drive.

## Return-to-app analysis (reasoned, to be device-proven)

- **Device-code paths need none.** The "return" is the user
  switching back; completion is detected by the login process
  polling. The one UX requirement: Samura must keep the
  URL+code visible/persistent for the attempt's life (denied ⇒
  poll error; closed browser ⇒ code remains valid until expiry;
  expired ⇒ clear retry). In a terminal-auth runner the CLI
  prints `Enter code: …` + URL in the terminal tab; v1 can live
  with that, a nicer sheet is #69 polish.
- **Loopback paths:** the listener is held by whichever
  `opencode` process runs the login. Under terminal-auth that's
  a child of Samura's terminal session on the same device, so a
  browser `ACTION_VIEW` to the authorize URL followed by the
  provider's redirect to `127.0.0.1:1455/…` should connect
  (Android loopback is not per-app namespaced). Failure modes
  that must be device-checked: ports 1455/1457 or 8080 already
  bound by another app; a VPN app breaking loopback; the
  redirect landing on `localhost` vs `127.0.0.1` (the agent
  handles both spellings for MCP OAuth; the OpenAI browser
  method listens on `localhost`).
- **Invocation detail for #69:** the provisioned binary lives at
  `<runtimeRoot>/versions/<ver>/bin/opencode`, not on the
  terminal `PATH`. A terminal-auth runner must spawn it by
  absolute path with the backend's bionic env (HOME etc.), the
  same env `AcpClient`'s child gets — copying the agent-supplied
  command string into a shell is not acceptable (below).

## Security notes

- **Secrets at rest:** credentials live in
  `~/.local/share/opencode/opencode.db` (`credential` table) —
  the same store Samura already writes API keys into
  (`ProviderCredentials`), in app-private storage. OAuth rows
  hold access+refresh tokens with expiry. Samura must keep its
  current discipline: never echo secrets into status/UI/logs
  (today's connect flow doesn't).
- **Device codes are initiation secrets.** Anyone holding the URL
  + `user_code` can attach *their* account to this Samura
  install (which is the flow's purpose) — so the code must only
  ever be shown to the user who started sign-in, never fetched
  from untrusted content or auto-opened from a third party.
  Short-lived + single-purpose, but treat like a pairing code.
- **Loopback listeners are reachable by any app on the device.**
  Mitigations are built into the agent: unguessable `state`
  (32 random bytes) gates acceptance (wrong state ⇒ error page;
  note the OpenAI browser method *fails the attempt* on a bad
  callback, so a hostile app can at worst force a retry), PKCE
  binds code exchange to the initiating process, and a pasted
  redirect is state-checked before use. Residual risk is
  denial-of-service (nuisance callback), not token theft.
- **Do not add a custom-scheme app-link return** for OAuth: any
  app can claim a scheme. Device-code, loopback, and paste have
  no scheme-hijack surface — another reason to prefer them.
- **Terminal-auth argv must be fixed**, not agent-controlled:
  run the provisioned binary + `auth login` (with Samura-chosen
  target/method) via an argv array, never a shell string built
  from the agent's `_meta` values.

## Recommendation (for #69)

Support, in order:

1. **`github-copilot` (device), `opencode`/`opencode-go`
   (device), `openai` via `chatgpt-headless` (device)** — via a
   terminal-auth runner: advertise `auth.terminal` + `_meta`
   `terminal-auth` in `AcpClient.initialize` *once the runner
   exists*, spawn `auth login <target> --method <id>` (Copilot
   needs `--answer deploymentType=github.com`), let the user
   complete the browser step, then reuse the existing
   credential-change path (restart ACP generation) so models
   appear. Cancel = kill the attempt process (CLI finalizer
   cancels server-side); expiry/deny = retry button.
2. `openai` `chatgpt-browser` loopback only if device-code is
   ever withdrawn upstream — paste fallback makes it the
   backup, not the lead.
3. **API-key-only:** `anthropic` (external CLI not shipped),
   `google`, and every other catalog entry.

This change adds the picker metadata that encodes the split —
`ProviderCatalog.AuthKind` (`OAUTH_DEVICE` for github-copilot +
opencode, `OAUTH_DEVICE_OR_BROWSER` for openai, `EXTERNAL_CLI`
for anthropic, `API_KEY` elsewhere) with `supportsOAuth()` —
and tests pinning it. No sign-in flow runs yet; that's #69,
gated on the two device checks below.

## Remaining device verification

```
BIN=$HOME/opencode-minimal/bin/opencode HOME_DIR=~/scratch68 \
SPIKE_PREFIX=$HOME/opencode-minimal \
python3 spike/probe_oauth_paths.py
```

Plus, manually once: complete the Copilot device flow end-to-end
from a terminal session shaped like Samura's (absolute binary
path, backend env), confirm models appear after restart; and
confirm the `chatgpt-browser` loopback callback succeeds/fails
as predicted from the phone browser (paste fallback exercised).
Fixtures (codes scrubbed): `spike/fixtures-oauth/oauth_paths.json`.
