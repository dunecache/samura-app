#!/usr/bin/env python3
"""Minimal remote (Streamable HTTP) MCP test server for probe #53.

Implements just enough of the MCP "legacy" handshake for OpenCode
2.3.2's client: initialize, ping, tools/list (one `echo` tool),
tools/call, prompts/list, resources/list. Stateless: JSON responses,
no Mcp-Session-Id issued, GET returns 405.

Env:
  SPIKE_MCP_PORT    listen port (default 8123), loopback only
  SPIKE_MCP_TOKEN   if set, require `Authorization: Bearer <token>`
                    (anything else gets HTTP 401 + WWW-Authenticate)
  SPIKE_MCP_LOG     JSON-lines request log path (default stderr).
                    The token itself is never logged, only whether a
                    bearer header was present and correct.

Run next to probe_mcp_config.py, then point the probe at it:

  SPIKE_MCP_TOKEN=probe-secret python3 spike/mcp_test_server.py &
  SPIKE_MCP_URL=http://127.0.0.1:8123/mcp SPIKE_MCP_TOKEN=probe-secret \
    BIN=... HOME_DIR=... SPIKE_PREFIX=... python3 spike/probe_mcp_config.py
"""
import hashlib
import json
import os
import sys
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

PORT = int(os.environ.get("SPIKE_MCP_PORT", "8123"))
TOKEN = os.environ.get("SPIKE_MCP_TOKEN", "")
LOG_PATH = os.environ.get("SPIKE_MCP_LOG", "")


def log(entry):
    line = json.dumps(entry)
    if LOG_PATH:
        with open(LOG_PATH, "a") as f:
            f.write(line + "\n")
    print(line, file=sys.stderr, flush=True)


def bearer_ok(handler):
    if not TOKEN:
        return True
    expected = "Bearer " + TOKEN
    got = handler.headers.get("Authorization", "")
    # Constant-time-ish compare; only the boolean is ever logged.
    return len(got) == len(expected) and all(
        a == b for a, b in zip(got, expected))


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, fmt, *args):  # keep stderr for the JSON log
        pass

    def _send_json(self, status, obj):
        body = json.dumps(obj).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self):
        log({"ts": time.time(), "method": "GET", "path": self.path,
             "status": 405})
        self._send_json(405, {"error": "stateless probe server: no GET stream"})

    def do_POST(self):
        length = int(self.headers.get("Content-Length") or 0)
        raw = self.rfile.read(length) if length else b""
        try:
            msg = json.loads(raw.decode() or "{}")
        except Exception:
            msg = {}
        rpc_id = msg.get("id")
        method = msg.get("method", "")
        ok = bearer_ok(self)
        log({
            "ts": time.time(),
            "method": method,
            "id": rpc_id,
            "protocolVersion": (msg.get("params") or {}).get("protocolVersion"),
            "auth": "ok" if ok else ("none" if not TOKEN else "bad"),
            "authHeaderSha256Prefix": (
                hashlib.sha256(
                    self.headers.get("Authorization", "").encode()
                ).hexdigest()[:8] if self.headers.get("Authorization") else None),
        })
        if not ok:
            body = json.dumps({
                "jsonrpc": "2.0", "id": rpc_id,
                "error": {"code": -32001, "message": "unauthorized"},
            }).encode()
            self.send_response(401)
            self.send_header("Content-Type", "application/json")
            self.send_header("WWW-Authenticate", 'Bearer resource_metadata=""')
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)
            return
        if rpc_id is None:  # notification (e.g. notifications/initialized)
            self.send_response(202)
            self.send_header("Content-Length", "0")
            self.end_headers()
            return
        result, error = self._handle(method, msg.get("params") or {})
        if error is not None:
            self._send_json(200, {"jsonrpc": "2.0", "id": rpc_id, "error": error})
        else:
            self._send_json(200, {"jsonrpc": "2.0", "id": rpc_id, "result": result})

    def _handle(self, method, params):
        if method == "initialize":
            return {
                "protocolVersion": params.get("protocolVersion") or "2025-06-18",
                "capabilities": {"tools": {"listChanged": False}},
                "serverInfo": {"name": "samura-probe-mcp", "version": "0.1.0"},
            }, None
        if method == "ping":
            return {}, None
        if method == "tools/list":
            return {"tools": [{
                "name": "echo",
                "title": "Echo",
                "description": (
                    "Echoes the given text back unchanged. Use this "
                    "when asked to echo text via the probe MCP server."),
                "inputSchema": {
                    "type": "object",
                    "properties": {"text": {"type": "string"}},
                    "required": ["text"],
                },
            }]}, None
        if method == "tools/call":
            args = params.get("arguments") or {}
            text = str(args.get("text", ""))
            return {
                "content": [{"type": "text", "text": "echo: " + text}],
                "isError": False,
            }, None
        if method == "prompts/list":
            return {"prompts": []}, None
        if method == "resources/list":
            return {"resources": []}, None
        if method == "resources/templates/list":
            return {"resourceTemplates": []}, None
        return None, {"code": -32601, "message": "method not found: " + method}


def main():
    server = ThreadingHTTPServer(("127.0.0.1", PORT), Handler)
    print(f"samura probe MCP server on http://127.0.0.1:{PORT}/mcp "
          f"(auth {'required' if TOKEN else 'open'})", flush=True)
    server.serve_forever()


if __name__ == "__main__":
    main()
