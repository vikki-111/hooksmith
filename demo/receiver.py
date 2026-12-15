#!/usr/bin/env python3
"""Demo receiver. Independently verifies the HMAC signature so a Java signer bug shows up here.

Endpoints:
  /good       always 200
  /flaky      500 twice, then 200
  /graveyard  always 500
  /verify     always 200 after verification

Control:
  POST /_secrets   {"path":"/good","secret":"whsec_..."}  register a signing secret
  POST /_mode      {"path":"/graveyard","status":200,"delay_ms":0}
                   change how a path behaves (used to "fix" an endpoint before replay)
  GET  /_stats     counters and recently seen deliveries
  GET  /_reset     clear counters
"""
import hashlib
import hmac
import json
import os
import sys
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

TOLERANCE_SECONDS = 300
attempts = {}
seen_events = []
secrets = {}
modes = {}
MAX_BODY = 1_000_000


def verify(path, timestamp_header, signature_header, body):
    secret = secrets.get(path)
    if secret is None:
        return False, "no secret registered for this path"
    try:
        ts = int(timestamp_header)
    except (TypeError, ValueError):
        return False, "bad timestamp"
    now = int(time.time())
    if abs(now - ts) > TOLERANCE_SECONDS:
        return False, "timestamp outside window"
    expected = "v1=" + hmac.new(
        secret.encode(), str(ts).encode() + b"." + body, hashlib.sha256
    ).hexdigest()
    if not signature_header:
        return False, "missing signature"
    if not hmac.compare_digest(signature_header, expected):
        return False, "signature mismatch"
    return True, "ok"


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, fmt, *args):
        sys.stdout.write("[receiver] " + (fmt % args) + "\n")
        sys.stdout.flush()

    def _respond(self, status, payload=None):
        data = json.dumps(payload).encode() if payload is not None else b""
        self.send_response(status)
        if payload is not None:
            self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        if data:
            self.wfile.write(data)

    def do_POST(self):
        path = self.path.split("?")[0]
        length = int(self.headers.get("Content-Length", "0"))
        if length > MAX_BODY:
            self._respond(413)
            return
        body = self.rfile.read(length) if length else b""

        if path == "/_secrets":
            try:
                doc = json.loads(body)
                secrets[doc["path"]] = doc["secret"]
            except (ValueError, KeyError):
                self._respond(400, {"error": "expected {path, secret}"})
                return
            self._respond(204)
            return

        if path == "/_mode":
            try:
                doc = json.loads(body)
                modes[doc["path"]] = {
                    "status": int(doc.get("status", 200)),
                    "delay_ms": int(doc.get("delay_ms", 0)),
                }
                attempts.pop(doc["path"], None)
            except (ValueError, KeyError):
                self._respond(400, {"error": "expected {path, status?, delay_ms?}"})
                return
            self._respond(204)
            return

        event_id = self.headers.get("X-Hooksmith-Event-Id")
        delivery_id = self.headers.get("X-Hooksmith-Delivery-Id")
        timestamp = self.headers.get("X-Hooksmith-Timestamp")
        signature = self.headers.get("X-Hooksmith-Signature")

        ok, why = verify(path, timestamp, signature, body)
        if not ok:
            sys.stdout.write(
                f"[receiver] REJECT {path} delivery={delivery_id} reason={why}\n"
            )
            self._respond(401)
            return

        n = attempts.get(path, 0) + 1
        attempts[path] = n
        seen_events.append({"event_id": event_id, "delivery_id": delivery_id, "path": path})

        mode = modes.get(path)
        if mode is not None:
            if mode["delay_ms"]:
                try:
                    time.sleep(mode["delay_ms"] / 1000.0)
                except Exception:
                    pass
            status = mode["status"]
        elif path == "/flaky":
            status = 500 if n <= 2 else 200
        elif path == "/graveyard":
            status = 500
        else:
            status = 200

        sys.stdout.write(
            f"[receiver] {path} delivery={delivery_id} attempt={n} -> {status}\n"
        )
        self.send_response(status)
        self.send_header("Content-Length", "0")
        self.end_headers()

    def do_GET(self):
        if self.path == "/_stats":
            self._respond(200, {
                "attempts": attempts,
                "seen": len(seen_events),
                "events": seen_events[-20:],
                "secrets_registered": sorted(secrets),
                "modes": modes,
            })
            return
        if self.path == "/_reset":
            attempts.clear()
            seen_events.clear()
            modes.clear()
            self._respond(204)
            return
        self._respond(404)


def main():
    port = int(os.environ.get("HOOKSMITH_DEMO_PORT", "9000"))
    # Bind all interfaces by default: inside a container, 127.0.0.1 is unreachable from the
    # worker and from the published port. HOOKSMITH_DEMO_BIND narrows it when desired.
    bind = os.environ.get("HOOKSMITH_DEMO_BIND", "0.0.0.0")
    server = ThreadingHTTPServer((bind, port), Handler)
    sys.stdout.write(f"[receiver] listening on {bind}:{port}\n")
    sys.stdout.flush()
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    main()
