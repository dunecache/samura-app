#!/usr/bin/env python3
"""OAuth provider sign-in path capture (#68). Two halves:

A) ACP layer: what initialize advertises for each clientCapabilities
   shape Samura could send (today / auth.terminal / terminal-auth
   meta), and what authenticate does with the advertised method.
B) CLI layer: initiate (then cancel) one real flow per path —
   GitHub Copilot device-code, OpenAI device-code, OpenAI loopback
   browser (probes the callback listener, then cancels), and the
   Anthropic external-CLI method — recording URLs/instructions/
   listener behaviour. Short-lived codes in the output are scrubbed
   before saving; no credential material is ever captured (the
   `auth export` command is deliberately NOT run).

Env: BIN, HOME_DIR, SPIKE_PREFIX   same as probe_bionic.py
     SPIKE_SKIP_CLI=1              ACP half only
     SPIKE_FIXTURE_NAME            output basename
"""
import json
import os
import re
import select
import shutil
import signal
import socket
import subprocess
import sys
import time
import urllib.request
import urllib.error

BIN = os.environ["BIN"]
HOME_DIR = os.path.abspath(os.environ["HOME_DIR"])
PREFIX = os.environ.get("SPIKE_PREFIX", "")
FIX = os.path.join(os.path.dirname(os.path.abspath(__file__)), "fixtures-oauth")
SCRUBS = [
    (re.compile(r"(Enter code:\s*)\S+"), r"\1<scrubbed>"),
    (re.compile(r"(user_code=)[^&\s\"']+"), r"\1<scrubbed>"),
    (re.compile(r"(device_code=)[^&\s\"']+"), r"\1<scrubbed>"),
    (re.compile(r"\b[A-Z0-9]{4,}-[A-Z0-9]{4,}\b"), "<scrubbed-code>"),
]


def scrub(text):
    if not isinstance(text, str):
        text = json.dumps(text, default=str)
    for pat, repl in SCRUBS:
        text = pat.sub(repl, text)
    return text


def save(name, obj):
    os.makedirs(FIX, exist_ok=True)
    text = scrub(json.dumps(obj, indent=2, default=str))
    with open(os.path.join(FIX, name), "w") as f:
        f.write(text + "\n")
    print(f"wrote fixtures-oauth/{name}")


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


# ---------- A) ACP layer ----------

class AcpOnce:
    """One-shot ACP client: spawn, one/few requests, done."""

    def __init__(self, proc):
        self.p = proc
        self.buf = b""
        self.next_id = 0
        self.lines = []

    def send(self, obj):
        self.lines.append({"dir": "->", "msg": obj})
        self.p.stdin.write((json.dumps(obj) + "\n").encode())
        self.p.stdin.flush()

    def request(self, method, params, timeout=90):
        self.next_id += 1
        rid = self.next_id
        self.send({"jsonrpc": "2.0", "id": rid, "method": method,
                   "params": params})
        deadline = time.time() + timeout
        while time.time() < deadline:
            msg = self._read_one(deadline)
            if msg is None:
                break
            self.lines.append({"dir": "<-", "msg": msg})
            if "method" in msg and "id" in msg:
                self.send({"jsonrpc": "2.0", "id": msg["id"], "error": {
                    "code": -32601, "message": "probe: method not found"}})
                continue
            if msg.get("id") == rid:
                return msg
        raise TimeoutError(method)

    def _read_one(self, deadline):
        while b"\n" not in self.buf:
            left = deadline - time.time()
            if left <= 0:
                return None
            r, _, _ = select.select([self.p.stdout], [], [], left)
            if not r:
                return None
            chunk = os.read(self.p.stdout.fileno(), 65536)
            if not_chunk if False else not chunk:
                return None
            self.buf += chunk
        line, self.buf = self.buf.split(b"\n", 1)
        line = line.strip()
        if not line:
            return self._read_one(deadline)
        return json.loads(line)


def acp_variant(name, caps, cwd, e, extra_requests):
    proc = subprocess.Popen([BIN, "acp"], stdin=subprocess.PIPE,
                            stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                            env=e, cwd=cwd)
    acp = AcpOnce(proc)
    out = {"variant": name}
    try:
        init = acp.request("initialize", {
            "protocolVersion": 1,
            "clientCapabilities": caps,
            "clientInfo": {"name": "samura-spike-oauth68", "version": "0.0.1"},
        }, timeout=90)
        result = init.get("result") or {}
        out["authMethods"] = result.get("authMethods")
        out["agentCapabilities"] = result.get("agentCapabilities")
        out["meta"] = result.get("_meta")
        out["initialize_error"] = init.get("error")
        for label, method, params in extra_requests:
            out[label] = acp.request(method, params, timeout=30)
    finally:
        try:
            proc.terminate()
            proc.wait(timeout=5)
        except Exception:
            proc.kill()
    return out


# ---------- B) CLI layer ----------

def run_cli(args, cwd, e, capture_seconds):
    """Run, capture output for a bounded window, SIGINT (the CLI's
    finalizers cancel the sign-in attempt on interrupt), then kill."""
    proc = subprocess.Popen([BIN] + args, stdin=subprocess.DEVNULL,
                            stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                            env=e, cwd=cwd, text=True)
    out = []
    deadline = time.time() + capture_seconds
    fd = proc.stdout.fileno()
    os.set_blocking(fd, False)
    while time.time() < deadline and proc.poll() is None:
        r, _, _ = select.select([proc.stdout], [], [], 0.5)
        if r:
            try:
                chunk = os.read(fd, 65536).decode(errors="replace")
            except BlockingIOError:
                chunk = ""
            if chunk:
                out.append(chunk)
    if proc.poll() is None:
        proc.send_signal(signal.SIGINT)
        try:
            proc.wait(timeout=10)
        except subprocess.TimeoutExpired:
            proc.kill()
            proc.wait(timeout=5)
    try:
        rest = proc.stdout.read() or ""
        if rest:
            out.append(rest)
    except Exception:
        pass
    return {"args": args, "exitCode": proc.returncode,
            "output": scrub("".join(out))[-4000:]}


def probe_loopback(args, cwd, e):
    proc = subprocess.Popen([BIN] + args, stdin=subprocess.DEVNULL,
                            stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                            env=e, cwd=cwd, text=True)
    record = {"args": args, "port": None, "callbackResponse": None}
    try:
        for port in (1455, 1457):
            deadline = time.time() + 30
            while time.time() < deadline and proc.poll() is None:
                try:
                    with socket.create_connection(("127.0.0.1", port), timeout=1):
                        record["port"] = port
                        break
                except OSError:
                    time.sleep(0.5)
            if record["port"]:
                break
        if record["port"]:
            url = (f"http://127.0.0.1:{record['port']}/auth/callback"
                   "?state=probe68-wrong-state")
            try:
                with urllib.request.urlopen(url, timeout=5) as resp:
                    record["callbackResponse"] = {
                        "status": resp.status,
                        "body": scrub(resp.read().decode(errors="replace"))[:500]}
            except urllib.error.HTTPError as err:
                record["callbackResponse"] = {
                    "status": err.code,
                    "body": scrub(err.read().decode(errors="replace"))[:500]}
            except Exception as err:  # recorded, not fatal
                record["callbackResponse"] = {"error": str(err)}
    finally:
        if proc.poll() is None:
            proc.send_signal(signal.SIGINT)
            try:
                proc.wait(timeout=10)
            except subprocess.TimeoutExpired:
                proc.kill()
                proc.wait(timeout=5)
        record["exitCode"] = proc.returncode
        try:
            record["output"] = scrub(proc.stdout.read() or "")[-2000:]
        except Exception:
            record["output"] = ""
    return record


def main():
    home = HOME_DIR
    cwd = f"{home}/tmp-acp-spike-oauth68"
    os.makedirs(cwd, exist_ok=True)
    e = env(home)
    subprocess.run(["git", "init", "-q", cwd], env=e)
    summary = {}

    base_caps = {
        "fs": {"readTextFile": False, "writeTextFile": False},
        "terminal": False,
        "elicitation": {"form": {}},
    }
    summary["acp_samura_today"] = acp_variant(
        "samura-today (no auth capability)", base_caps, cwd, e, [])
    terminal_caps = dict(base_caps, auth={"terminal": True})
    summary["acp_terminal_auth"] = acp_variant(
        "auth.terminal=true", terminal_caps, cwd, e, [
            ("authenticate_opencode_login", "authenticate",
             {"methodId": "opencode-login"}),
            ("authenticate_bogus", "authenticate", {"methodId": "bogus"}),
        ])
    meta_caps = dict(terminal_caps)
    meta_caps["_meta"] = {"terminal-auth": True}
    summary["acp_terminal_auth_meta"] = acp_variant(
        "auth.terminal=true + _meta terminal-auth", meta_caps, cwd, e, [])

    if not os.environ.get("SPIKE_SKIP_CLI"):
        summary["cli"] = {}
        summary["cli"]["auth_list"] = run_cli(
            ["auth", "list", "--format", "json"], cwd, e, 30)
        summary["cli"]["copilot_device"] = run_cli(
            ["auth", "login", "github-copilot", "--method", "device",
             "--answer", "deploymentType=github.com"], cwd, e, 25)
        summary["cli"]["openai_device"] = run_cli(
            ["auth", "login", "openai", "--method", "chatgpt-headless"],
            cwd, e, 25)
        summary["cli"]["openai_browser_loopback"] = probe_loopback(
            ["auth", "login", "openai", "--method", "chatgpt-browser"],
            cwd, e)
        summary["cli"]["anthropic_external"] = {
            "claudeBinaryOnPath": shutil.which("claude", path=e["PATH"]) is not None,
            **run_cli(["auth", "login", "anthropic",
                       "--method", "claude-login"], cwd, e, 20),
        }

    save(os.environ.get("SPIKE_FIXTURE_NAME", "oauth_paths.json"),
         {"summary": summary})
    print(json.dumps(summary, indent=2, default=str)[:4000])
    return 0


if __name__ == "__main__":
    sys.exit(main())
