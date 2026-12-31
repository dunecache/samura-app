#!/usr/bin/env python3
"""Prompt-steering wire capture (#54).

Starts a long first prompt (a bash `sleep`), then, while it is in
flight, tries every plausible follow-up shape and records the outcome
of each:

  a) a second plain session/prompt (same session)
  b) the _session/steering extension request
then waits for the first prompt to finish and tries (b) again on the
idle session. Verdict material: accepted/queued/rejected per attempt,
from the agent's own responses (plus whether the steered text reaches
the model's final reply).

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
FIX = os.path.join(os.path.dirname(os.path.abspath(__file__)), "fixtures-steering")
PROMPT1 = ("Use the bash tool to run the command `sleep 25`, wait for "
           "it to complete, then reply with the single word done.")
PROMPT2 = "second prompt while first is running (probe #54 shape a)"
STEER_TEXT = ("STEERED-MARKER: when you reply after the sleep, include "
              "the exact word steered-ok in your reply.")


def save(name, obj):
    os.makedirs(FIX, exist_ok=True)
    with open(os.path.join(FIX, name), "w") as f:
        json.dump(obj, f, indent=2, default=str)
    print(f"wrote fixtures-steering/{name}")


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
        self.responses = {}
        self.notes = []
        self.tool_running = False
        self.agent_text = []

    def send(self, obj):
        self.lines.append({"dir": "->", "msg": obj})
        self.p.stdin.write((json.dumps(obj) + "\n").encode())
        self.p.stdin.flush()

    def send_request(self, method, params):
        self.next_id += 1
        rid = self.next_id
        self.send({"jsonrpc": "2.0", "id": rid, "method": method,
                   "params": params})
        return rid

    def request(self, method, params, timeout=90):
        rid = self.send_request(method, params)
        self.pump_until(lambda: rid in self.responses, timeout)
        return self.responses[rid]

    def pump_until(self, pred, timeout):
        deadline = time.time() + timeout
        while time.time() < deadline:
            if pred():
                return True
            msg = self._read_one(deadline)
            if msg is None:
                break
            self._dispatch(msg)
        return pred()

    def _dispatch(self, msg):
        self.lines.append({"dir": "<-", "msg": msg})
        if "method" in msg and "id" in msg:
            self._answer_reverse(msg)
            return
        if "method" in msg:  # notification
            self.notes.append(msg)
            upd = (msg.get("params") or {}).get("update") or {}
            kind = upd.get("sessionUpdate")
            if kind == "tool_call_update" and upd.get("status") == "in_progress":
                self.tool_running = True
            if kind == "agent_message_chunk":
                content = upd.get("content") or {}
                if content.get("type") == "text":
                    self.agent_text.append(content.get("text", ""))
            return
        if "id" in msg:
            self.responses[msg["id"]] = msg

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


def outcome_of(resp):
    if resp is None:
        return {"status": "timeout/no response"}
    if "error" in resp:
        return {"status": "error", "error": resp["error"]}
    return {"status": "result", "result": resp.get("result")}


def main():
    home = HOME_DIR
    cwd = f"{home}/tmp-acp-spike-steer54"
    os.makedirs(cwd, exist_ok=True)
    e = env(home)
    subprocess.run(["git", "init", "-q", cwd], env=e)
    proc = subprocess.Popen([BIN, "acp"], stdin=subprocess.PIPE,
                            stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                            env=e, cwd=cwd)
    acp = Acp(proc)
    summary = {"attempts": {}}
    try:
        init = acp.request("initialize", {
            "protocolVersion": 1,
            "clientCapabilities": {
                "fs": {"readTextFile": False, "writeTextFile": False},
                "terminal": False,
                "elicitation": {"form": {}},
            },
            "clientInfo": {"name": "samura-spike-steer54", "version": "0.0.1"},
        }, timeout=90)
        summary["initialize"] = init
        created = acp.request("session/new", {"cwd": cwd, "mcpServers": []})
        sid = created.get("result", {}).get("sessionId")
        summary["session_new"] = created
        print("session:", sid, flush=True)
        if not sid:
            save(os.environ.get("SPIKE_FIXTURE_NAME", "steering_failed.json"),
                 {"summary": summary, "lines": acp.lines})
            return 2

        rid1 = acp.send_request("session/prompt", {
            "sessionId": sid,
            "prompt": [{"type": "text", "text": PROMPT1}]})
        summary["attempts"]["prompt1_sent_id"] = rid1
        acp.pump_until(lambda: acp.tool_running, 60)
        summary["attempts"]["prompt1_tool_running"] = acp.tool_running

        rid_a = acp.send_request("session/prompt", {
            "sessionId": sid,
            "prompt": [{"type": "text", "text": PROMPT2}]})
        acp.pump_until(lambda: rid_a in acp.responses, 30)
        summary["attempts"]["second_session_prompt"] = outcome_of(
            acp.responses.get(rid_a))

        rid_b = acp.send_request("_session/steering", {
            "sessionId": sid,
            "prompt": [{"type": "text", "text": STEER_TEXT}]})
        acp.pump_until(lambda: rid_b in acp.responses, 30)
        summary["attempts"]["steer_while_running"] = outcome_of(
            acp.responses.get(rid_b))

        acp.pump_until(lambda: rid1 in acp.responses, 300)
        summary["attempts"]["prompt1"] = outcome_of(acp.responses.get(rid1))
        summary["agent_text_after_prompt1"] = "".join(acp.agent_text)
        summary["steered_text_in_final_reply"] = (
            "steered-ok" in "".join(acp.agent_text))

        rid_d = acp.send_request("_session/steering", {
            "sessionId": sid,
            "prompt": [{"type": "text", "text": "steer on idle (probe #54)"}]})
        acp.pump_until(lambda: rid_d in acp.responses, 30)
        summary["attempts"]["steer_while_idle"] = outcome_of(
            acp.responses.get(rid_d))

        save(os.environ.get("SPIKE_FIXTURE_NAME", "steering.json"),
             {"summary": summary, "lines": acp.lines,
              "notes": acp.notes})
        print(json.dumps(summary["attempts"], indent=2, default=str))
        return 0
    finally:
        try:
            proc.terminate()
            proc.wait(timeout=5)
        except Exception:
            proc.kill()
        err = proc.stderr.read().decode(errors="replace") if proc.stderr else ""
        print("--- stderr tail ---\n", err[-1500:])


if __name__ == "__main__":
    sys.exit(main())
