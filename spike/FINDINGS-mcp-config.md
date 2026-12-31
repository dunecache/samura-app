# Remote MCP from config file — findings (issue #53)

**Agent:** OpenCode 2.3.2 (the version Samura provisions,
`SAMURA_OPENCODE_VERSION` in `app/build.gradle`), ACP service in
`packages/cli/src/acp/` at tag `v2.3.2` of `anomalyco/opencode`,
MCP core in `packages/core/src/mcp/`.
**Probe:** `spike/probe_mcp_config.py` +
`spike/mcp_test_server.py` (minimal Streamable HTTP MCP server).
**Evidence level:** config/wire semantics below are read from the
pinned agent source; the test server half was executed locally
against a spec-shaped MCP client in the sandbox (results recorded
under "Locally executed"). The on-device run (stripped bootstrap,
real `opencode acp`) is scripted but not yet captured — exact
commands at the end. No fixture in this change claims otherwise.

## Result (source-verified)

A remote HTTP MCP server declared in project/global config connects
with **no app involvement**: Samura's `session/new`
(`mcpServers: []`, `AcpClient.sessionParams`) does not disable
config servers — ACP-attached servers are *additive* on top of
config-file servers.

Wire/config facts:

- Agent advertises `agentCapabilities.mcpCapabilities:
  {http: true, sse: false}` on initialize (`service.ts`).
- V2 config shape (docs `mcp-servers.mdx` at the tag): server names
  live under `mcp.servers`, **not** directly under `mcp` (that was
  the 1.x shape):

  ```jsonc
  {
    "mcp": { "servers": {
      "probe": { "type": "remote", "url": "https://…/mcp",
                   "headers": {"Authorization": "Bearer …"},
                   "oauth": false,        // or an OAuthConfig object
                   "disabled": true,      // optional
                   "codemode": false,     // optional; default true
                   "timeout": {"startup": …, "catalog": …, "execution": …} }
    } }
  }
  ```

- Servers connect automatically for the session's location; status
  is one of `connected | pending | disabled | failed(error) |
  needs_auth(error)` (`packages/schema/src/mcp.ts`). The agent logs
  `mcp connected` with the tool count, or `mcp connect failed` with
  the status. A failed server does not block the prompt: the tool
  is simply absent, and a model call to it gets
  `MCP server "<name>" is not connected: <error>. Reconnect it
  from /mcps.` as the tool result.
- Default `codemode: true` exposes a server's tools through Code
  Mode instead of as direct tools. The probe sets
  `codemode: false` so a missing tool can only mean
  connection/list failure.
- ACP-attached servers (ticket #64's path) are a different route:
  `session/new|load|fork|resume` `mcpServers[]` entries of
  `{name, type:"http", url, headers:[{name,value}]}` are registered
  per-session via `experimental.mcp.add` keyed by name+location
  (`sessions.ts: registerMcp`), with **`oauth: false` forced** —
  header auth only on that path (see #64). A same-name ACP server
  replaces the config-defined one for that session; `sse`/`acp`
  typed entries are rejected (`-32602`, "Only stdio and HTTP MCP
  servers are supported").
- Nothing in ACP exposes MCP server status back to the client (no
  method in `agent.ts`); status exists only in the core HTTP API /
  TUI (`/mcps`, `opencode mcp list`). That bounds ticket #65 (see
  Recommendation).

## Locally executed (sandbox, this change)

`spike/mcp_test_server.py` against a hand-written spec-shaped
client: `initialize` negotiates `2025-06-18`,
`notifications/initialized` → 202, `tools/list` returns the `echo`
tool, `tools/call` round-trips (`echo: samura-probe-ok`), missing/
wrong bearer → HTTP 401 + `WWW-Authenticate`, unknown method →
`-32601`. The JSON-lines request log records method + auth verdict
only (token prefix hash, never the token). So the server half of
the probe is proven; the agent half awaits the device run.

## Failure attribution the probe distinguishes

| Observation | Attribution |
|---|---|
| No request reaches the test server log | Agent never connected: config not loaded (wrong shape/path/precedence), DNS/connect/TLS failure before HTTP — agent stderr `mcp connect failed` carries the transport error |
| Log shows 401s | Auth: header/oauth mode mismatch (server requires bearer the config doesn't send, or sends one it rejects) |
| Log shows initialize (+ tools/list) 200, prompt has no echo tool_call | Protocol/tool-list: server connected but tools not offered (codemode discovery, protocol revision) |
| tools/call logged, model reply lacks echo output | Model-side: tool called but result not used |

Bootstrap-specific risks the device run must confirm or refute:
proxy env vars are stripped for the bionic child
(`EnvBuilder.bionicEnv`), TLS roots come from
`$PREFIX/etc/tls/cert.pem` (`SSL_CERT_FILE` /
`NODE_EXTRA_CA_CERTS` are set), and DNS resolution runs inside the
stripped bootstrap. A public-HTTPS server exercises all three;
the loopback test server exercises none of them — run both if the
loopback run passes and general connectivity is in doubt.

## On-device capture (remaining)

```
# terminal 1 (test server):
SPIKE_MCP_TOKEN=probe-secret SPIKE_MCP_LOG=~/mcp53.log \
  python3 spike/mcp_test_server.py &
# terminal 2 (probe; HOME is a scratch home with a working model):
BIN=$HOME/opencode-minimal/bin/opencode HOME_DIR=~/scratch53 \
SPIKE_PREFIX=$HOME/opencode-minimal \
SPIKE_MCP_URL=http://127.0.0.1:8123/mcp SPIKE_MCP_TOKEN=probe-secret \
SPIKE_MCP_LOG=~/mcp53.log python3 spike/probe_mcp_config.py
# failure variants: SPIKE_MCP_WRONG_TOKEN=1 / SPIKE_MCP_UNREACHABLE=1
```

Fixtures land in `spike/fixtures-mcp-config/` (token scrubbed).

## Recommendation

- **#64 (per-session HTTP MCP via ACP) is viable as scoped**, with
  one correction: ACP-attached servers are header-auth only
  (`oauth:false` forced agent-side), and same-name replacement of
  config servers is per-session. This change adds the
  `mcpServers` parameter plumbing to `AcpClient`
  (`newSessionFull`/`loadSession`/`forkSession`/`resumeSession`
  overloads; empty default preserves today's behavior) with wire
  tests — the remaining #64 work is the settings UI + secrets
  storage.
- **#65 (MCP status/OAuth surface) is not viable "as scoped"
  over ACP**: there is no ACP method for server list/status/
  connect/disconnect or MCP OAuth sign-in. It needs a new surface
  (drive the core server API the ACP child embeds, or the
  `opencode mcp` CLI from the terminal) — re-scope #65 around
  that choice before estimating.
- Config-file MCP needs **zero** app changes today; users can
  already add remote servers by editing `opencode.jsonc` in a
  project (or `~/.config/opencode/opencode.jsonc`), subject to
  the device run confirming bootstrap networking.

No app behavior changed for #53 itself; this is a probe ticket.
