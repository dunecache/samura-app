#!/usr/bin/env python3
"""session/fork, session/resume, session/close wire capture (#55).

On one prompted session plus one never-prompted session, captures:
  - fork with a wrong cwd (expect directory-mismatch error), then fork
    with the session's own cwd; what the fork contains (load replays
    its history) and how it appears in session/list
  - resume (re-attach without replay) vs load (with replay): update
    counts during each
  - close on the prompted fork (survives in list? still loadable?),
    close on a never-prompted session (discarded?), load-after-close,
    and close of an unknown id

Env: BIN, HOME_DIR, SPIKE_PREFIX   same as probe_bionic.py
     SPIKE_FIXTURE_NAME            output basename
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
FIX = os.path.join(os.path.dirname(os.path.abspath(__file__)),
                   "fixtures-fork-resume-close")
PROMPT = "Reply with the single word ok."


def save(name, obj):
    os.makedirs(FIX, exist_ok=True)
    with open(os.path.join(FIX, name), "w") as f:
        json.dump(obj, f, indent=2, default=str)
    print(f"wrote fixtures-fork-resume-close/{name}")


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


class Acp:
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
        """Returns (response, notifications seen while waiting)."""
        self.next_id += 1
        rid = self.next_id
        self.send({"jsonrpc": "2.0", "id": rid, "method": method,
                   "params": params})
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
        raise TimeoutError(f"timeout waiting for {method}")

    def _answer_reverse(self, msg):
        method = msg.get("method")
        if method == "session/request_permission":
            opts = msg.get("params", {}).get("options", [])
            chosen = next((o for o in opts if o.get("kind") == "allow_once"),
                          opts[0] if opts else None)
            outcome = ({"outcome": "selected", "optionId": chosen["optionId"]}
                       if chosen else {"outcome": "cancelled"})
            self.send({"jsonrpc": "2.0", "id": msg["id"],
                       "result": {"outcome": outcome}})
            return
        if method == "elicitation/create":
            self.send({"jsonrpc": "2.0", "id": msg["id"],
                       "result": {"action": "cancel"}})
            return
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

    def prompt(self, sid, text, timeout=300):
        return self.request("session/prompt", {
            "sessionId": sid,
            "prompt": [{"type": "text", "text": text}]}, timeout=timeout)


def update_kinds(notes):
    kinds = []
    for msg in notes:
        upd = (msg.get("params") or {}).get("update") or {}
        if upd.get("sessionUpdate"):
            kinds.append(upd["sessionUpdate"])
    return kinds


def list_ids(acp):
    resp, _ = acp.request("session/list", {})
    sessions = (resp.get("result") or {}).get("sessions") or []
    return resp, {s.get("sessionId"): s for s in sessions}


def main():
    home = HOME_DIR
    cwd = f"{home}/tmp-acp-spike-fork55"
    os.makedirs(cwd, exist_ok=True)
    e = env(home)
    subprocess.run(["git", "init", "-q", cwd], env=e)
    proc = subprocess.Popen([BIN, "acp"], stdin=subprocess.PIPE,
                            stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                            env=e, cwd=cwd)
    acp = Acp(proc)
    s = {}
    try:
        init, _ = acp.request("initialize", {
            "protocolVersion": 1,
            "clientCapabilities": {
                "fs": {"readTextFile": False, "writeTextFile": False},
                "terminal": False,
                "elicitation": {"form": {}},
            },
            "clientInfo": {"name": "samura-spike-fork55", "version": "0.0.1"},
        }, timeout=90)
        s["initialize"] = init
        created, _ = acp.request("session/new",
                                 {"cwd": cwd, "mcpServers": []})
        sid = created.get("result", {}).get("sessionId")
        s["session_new"] = created
        print("session:", sid, flush=True)
        if not sid:
            save(os.environ.get("SPIKE_FIXTURE_NAME", "fork_failed.json"),
                 {"summary": s, "lines": acp.lines})
            return 2
        resp, _ = acp.prompt(sid, PROMPT)
        s["prompt"] = resp

        wrong, _ = acp.request("session/fork", {
            "sessionId": sid, "cwd": cwd + "-wrong", "mcpServers": []})
        s["fork_wrong_cwd"] = wrong

        forked, _ = acp.request("session/fork", {
            "sessionId": sid, "cwd": cwd, "mcpServers": []})
        s["fork"] = forked
        fork_id = forked.get("result", {}).get("sessionId")
        s["fork_id"] = fork_id

        list_resp, by_id = list_ids(acp)
        s["list_after_fork"] = list_resp
        s["fork_in_list"] = fork_id in by_id
        s["fork_list_entry"] = by_id.get(fork_id)

        if fork_id:
            loaded, load_notes = acp.request("session/load", {
                "sessionId": fork_id, "cwd": cwd, "mcpServers": []})
            s["load_fork"] = loaded
            s["load_fork_update_kinds"] = update_kinds(load_notes)

        resumed, resume_notes = acp.request("session/resume", {
            "sessionId": sid, "cwd": cwd, "mcpServers": []})
        s["resume_source"] = resumed
        s["resume_update_kinds"] = update_kinds(resume_notes)

        if fork_id:
            closed, _ = acp.request("session/close",
                                    {"sessionId": fork_id})
            s["close_fork"] = closed
            _, by_id2 = list_ids(acp)
            s["fork_in_list_after_close"] = fork_id in by_id2
            reloaded, _ = acp.request("session/load", {
                "sessionId": fork_id, "cwd": cwd, "mcpServers": []})
            s["load_fork_after_close"] = reloaded

        fresh, _ = acp.request("session/new",
                               {"cwd": cwd, "mcpServers": []})
        fresh_id = fresh.get("result", {}).get("sessionId")
        s["fresh_session"] = fresh
        if fresh_id:
            closed_fresh, _ = acp.request("session/close",
                                          {"sessionId": fresh_id})
            s["close_never_prompted"] = closed_fresh
            _, by_id3 = list_ids(acp)
            s["never_prompted_in_list_after_close"] = fresh_id in by_id3
            loaded_fresh, _ = acp.request("session/load", {
                "sessionId": fresh_id, "cwd": cwd, "mcpServers": []})
            s["load_never_prompted_after_close"] = loaded_fresh

        unknown, _ = acp.request("session/close",
                                 {"sessionId": "ses_does-not-exist-probe55"})
        s["close_unknown"] = unknown

        save(os.environ.get("SPIKE_FIXTURE_NAME", "fork_resume_close.json"),
             {"summary": s, "lines": acp.lines})
        print(json.dumps({k: s[k] for k in s if k not in ("initialize",)},
                         indent=2, default=str)[:3000])
        return 0
    finally:
        try:
            proc.terminate()
            proc.wait(timeout=5)
        except Exception:
            proc.kill()
        err = proc.stderr.read().decode(errors="replace") if proc.stderr else ""
        print("--- stderr tail ---\n", err[-1200:])


if __name__ == "__main__":
    sys.exit(main())
