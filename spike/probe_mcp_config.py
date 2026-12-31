#!/usr/bin/env python3
"""Remote-MCP-from-config ACP capture (#53).

Configures a remote HTTP MCP server in a scratch project opencode.jsonc
ONLY (no app code, no ACP mcpServers), creates a session with the same
params Samura sends (mcpServers: []), and prompts the agent to call the
server's echo tool. Records whether the server connected (agent stderr
"mcp connected" lines + the test server's own request log), whether
the tool was offered/called, and any failure attribution.

Env:
  BIN, HOME_DIR, SPIKE_PREFIX      same as probe_bionic.py
  SPIKE_MCP_URL                    MCP endpoint (default http://127.0.0.1:8123/mcp)
  SPIKE_MCP_TOKEN                  if set, written as an Authorization
                                   header in the scratch config AND
                                   expected by mcp_test_server.py.
                                   Never written to the fixture.
  SPIKE_MCP_LOG                    path of mcp_test_server.py's log;
                                   its tail is copied into the fixture
  SPIKE_MCP_WRONG_TOKEN=1          configure a wrong bearer token
                                   (expect 401 attribution path)
  SPIKE_MCP_UNREACHABLE=1          point the config at a dead port
                                   (expect connect-failure attribution)
  SPIKE_FIXTURE_NAME               output basename
"""
import json
import os
import select
import subprocess
import sys
import time

BIN = os.environ["BIN"]
HOME_DIR = os.path.abspath(os.environ["HOME_DIR"])
PREFIX = os.environ.get("SPIKE_PREFIX", "")
FIX = os.path.join(os.path.dirname(os.path.abspath(__file__)), "fixtures-mcp-config")
URL = os.environ.get("SPIKE_MCP_URL", "http://127.0.0.1:8123/mcp")
TOKEN = os.environ.get("SPIKE_MCP_TOKEN", "")
LOG = os.environ.get("SPIKE_MCP_LOG", "")
PROMPT = (
    "Use the `echo` tool provided by the MCP server named `probe` "
    "exactly once, with text `samura-probe-ok`. Then reply with the "
    "tool's exact output and nothing else."
)


def scrub(obj):
    text = json.dumps(obj, indent=2, default=str)
    if TOKEN:
        text = text.replace(TOKEN, "<redacted-mcp-token>")
    return json.loads(text)


def save(name, obj):
    os.makedirs(FIX, exist_ok=True)
    with open(os.path.join(FIX, name), "w") as f:
        json.dump(scrub(obj), f, indent=2, default=str)
    print(f"wrote fixtures-mcp-config/{name}")


def env(home):
    e = {
        "HOME": home, "PREFIX": PREFIX, "TERM": "xterm-256color",
        "LANG": "en_US.UTF-8", "TMPDIR": f"{home}/tmp", "TEMP": f"{home}/tmp",
        "TMP": f"{home}/tmp", "SHELL": f"{PREFIX}/bin/bash",
        "PATH": f"{PREFIX}/bin:/data/data/com.termux/files/usr/bin:/system/bin",
        "LD_LIBRARY_PATH": PREFIX + "/lib",
        "SSL_CERT_FILE": f"{PREFIX}/etc/tls/cert.pem",
        "NODE_EXTRA_CA_CERTS": f"{PREFIX}/etc/tls/cert.pem",
        "CURL_CA_BUNDLE": f"{PREFIX}/etc/tls/cert.pem",
        "ANDROID_ROOT": "/system",
    }
    os.makedirs(e["TMPDIR"], exist_ok=True)
    return e


def write_config(cwd):
    # codemode:false exposes the tools directly (the v2 default routes
    # them through Code Mode), so a missing echo tool in the capture
    # can only mean the connection/tool-list failed, not discovery.
    server = {"type": "remote", "url": URL, "oauth": False, "codemode": False}
    if os.environ.get("SPIKE_MCP_UNREACHABLE"):
        server["url"] = "http://127.0.0.1:9/mcp"
    token = TOKEN
    if os.environ.get("SPIKE_MCP_WRONG_TOKEN"):
        token = "wrong-token-for-probe-53"
    if token:
        server["headers"] = {"Authorization": "Bearer " + token}
    config = {"mcp": {"servers": {"probe": server}}}
    path = os.path.join(cwd, "opencode.jsonc")
    with open(path, "w") as f:
        json.dump(config, f, indent=2)
    return path


class Acp:
    def __init__(self, proc):
        self.p = proc
        self.buf = b""
        self.next_id = 0
        self.lines = []
        self.reverse = []

    def send(self, obj):
        self.lines.append({"dir": "->", "msg": obj})
        self.p.stdin.write((json.dumps(obj) + "\n").encode())
        self.p.stdin.flush()

    def request(self, method, params, timeout=90):
        self.next_id += 1
        rid = self.next_id
        self.send({"jsonrpc": "2.0", "id": rid, "method": method, "params": params})
        return self.wait_for(lambda m: m.get("id") == rid, timeout)

    def wait_for(self, pred, timeout):
        deadline = time.time() + timeout
        pending = []
        while time.time() < deadline:
            msg = self._read_one(deadline)
            if msg is None:
                break
            self.lines.append({"dir": "<-", "msg": msg})
            if "method" in msg and "id" in msg:
                self._answer_reverse(msg)
                continue
            if pred(msg):
                return msg, pending
            pending.append(msg)
        raise TimeoutError(f"timeout, pending={len(pending)} last={self.lines[-3:]}")

    def _answer_reverse(self, msg):
        method = msg.get("method")
        if method == "session/request_permission":
            opts = msg.get("params", {}).get("options", [])
            chosen = next((o for o in opts if o.get("kind") == "allow_once"),
                          opts[0] if opts else None)
            outcome = ({"outcome": "selected", "optionId": chosen["optionId"]}
                       if chosen else {"outcome": "cancelled"})
            self.reverse.append({"method": method, "result": {"outcome": outcome}})
            self.send({"jsonrpc": "2.0", "id": msg["id"],
                       "result": {"outcome": outcome}})
            return
        self.reverse.append({"method": method, "unknown": True})
        self.send({"jsonrpc": "2.0", "id": msg["id"],
                   "error": {"code": -32601,
                             "message": f"method not found: {method}"}})

    def _read_one(self, deadline):
        while b"\n" not in self.buf:
            left = deadline - time.time()
            if left <= 0:
                return None
            r, _, _ = select.select([self.p.stdout], [], [], left)
            if not r:
                return None
            chunk = os.read(self.p.stdout.fileno(), 65536)
            if not chunk:
                return None
            self.buf += chunk
        line, self.buf = self.buf.split(b"\n", 1)
        line = line.strip()
        if not line:
            return self._read_one(deadline)
        try:
            return json.loads(line)
        except json.JSONDecodeError:
            self.lines.append({"dir": "<- (unparsed)",
                               "raw": line.decode(errors="replace")[:500]})
            return self._read_one(deadline)

    def collect_until(self, rid, timeout=300):
        notes, deadline = [], time.time() + timeout
        while time.time() < deadline:
            msg = self._read_one(deadline)
            if msg is None:
                break
            self.lines.append({"dir": "<-", "msg": msg})
            if "method" in msg and "id" in msg:
                self._answer_reverse(msg)
                continue
            if msg.get("id") == rid:
                return msg, notes
            notes.append(msg)
        raise TimeoutError("prompt response never arrived")


def main():
    home = HOME_DIR
    cwd = f"{home}/tmp-acp-spike-mcp53"
    os.makedirs(cwd, exist_ok=True)
    e = env(home)
    subprocess.run(["git", "init", "-q", cwd], env=e)
    config_path = write_config(cwd)
    log_before = 0
    if LOG and os.path.exists(LOG):
        with open(LOG) as f:
            log_before = len(f.readlines())
    proc = subprocess.Popen([BIN, "acp"], stdin=subprocess.PIPE,
                            stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                            env=e, cwd=cwd)
    acp = Acp(proc)
    summary = {"config": config_path,
               "url": ("http://127.0.0.1:9/mcp"
                       if os.environ.get("SPIKE_MCP_UNREACHABLE") else URL),
               "authHeaderConfigured": bool(TOKEN or os.environ.get("SPIKE_MCP_WRONG_TOKEN"))}
    try:
        init, _ = acp.request("initialize", {
            "protocolVersion": 1,
            "clientCapabilities": {
                "fs": {"readTextFile": False, "writeTextFile": False},
                "terminal": False,
                "elicitation": {"form": {}},
            },
            "clientInfo": {"name": "samura-spike-mcp53", "version": "0.0.1"},
        }, timeout=90)
        summary["initialize"] = init
        created, _ = acp.request("session/new",
                                 {"cwd": cwd, "mcpServers": []})
        sid = created.get("result", {}).get("sessionId")
        summary["session_new"] = created
        print("session:", sid, flush=True)
        if not sid:
            save(os.environ.get("SPIKE_FIXTURE_NAME", "mcp_config_failed.json"),
                 {"summary": summary, "lines": acp.lines})
            return 2
        acp.next_id += 1
        rid = acp.next_id
        acp.send({"jsonrpc": "2.0", "id": rid, "method": "session/prompt",
                  "params": {"sessionId": sid,
                             "prompt": [{"type": "text", "text": PROMPT}]}})
        resp, notes = acp.collect_until(rid, timeout=300)
        summary["prompt"] = resp
        tool_updates = []
        for msg in notes:
            upd = (msg.get("params") or {}).get("update") or {}
            if "tool_call" in str(upd.get("sessionUpdate", "")):
                tool_updates.append({
                    "sessionUpdate": upd.get("sessionUpdate"),
                    "toolCallId": upd.get("toolCallId"),
                    "title": upd.get("title"),
                    "rawInput": upd.get("rawInput"),
                    "status": upd.get("status"),
                })
        summary["tool_updates"] = tool_updates
        summary["echo_tool_seen"] = any(
            "echo" in json.dumps(t).lower() for t in tool_updates)
        if LOG and os.path.exists(LOG):
            with open(LOG) as f:
                summary["mcp_server_log_tail"] = f.readlines()[log_before:]
        if os.environ.get("SPIKE_FIXTURE_NAME"):
            name = os.environ["SPIKE_FIXTURE_NAME"]
        elif os.environ.get("SPIKE_MCP_UNREACHABLE"):
            name = "mcp_unreachable.json"
        elif os.environ.get("SPIKE_MCP_WRONG_TOKEN"):
            name = "mcp_wrong_token.json"
        else:
            name = "mcp_echo_ok.json"
        save(name, {"summary": summary, "lines": acp.lines,
                    "reverse": acp.reverse})
        print("echo tool seen:", summary["echo_tool_seen"], flush=True)
        return 0
    finally:
        try:
            proc.terminate()
            proc.wait(timeout=5)
        except Exception:
            proc.kill()
        err = proc.stderr.read().decode(errors="replace") if proc.stderr else ""
        mcp_lines = [l for l in err.splitlines() if "mcp" in l.lower()]
        print("--- stderr mcp lines ---\n", "\n".join(mcp_lines[-20:]))


if __name__ == "__main__":
    sys.exit(main())
