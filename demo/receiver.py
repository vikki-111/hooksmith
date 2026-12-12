#!/usr/bin/env python3
"""Demo receiver. Independently verifies the HMAC signature so a Java signer bug shows up here.

Endpoints:
  /good       always 200
  /flaky      500 twice, then 200
  /graveyard  always 500
  /verify     always 200, verifies timestamp + signature against the shared secret
"""
import hashlib
import hmac
import json
import os
import sys
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

SECRET = os.environ.get("HOOKSMITH_DEMO_SECRET", "")
TOLERANCE_SECONDS = 300
attempts = {}
seen_events = []
MAX_BODY = 1_000_000


def verify(timestamp_header, signature_header, body):
    if not SECRET:
        return True, "no secret configured"
    try:
        ts = int(timestamp_header)
    except (TypeError, ValueError):
        return False, "bad timestamp"
    now = int(time.time())
    if abs(now - ts) > TOLERANCE_SECONDS:
        return False, "timestamp outside window"
    expected = "v1=" + hmac.new(
        SECRET.encode(), str(ts).encode() + b"." + body, hashlib.sha256
    ).hexdigest()
    if not signature_header:
        return False, "missing signature"
    if signature_header != expected:
        return False, "signature mismatch"
    return True, "ok"


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, fmt, *args):
        sys.stdout.write("[receiver] " + (fmt % args) + "\n")
        sys.stdout.flush()

    def do_POST(self):
        length = int(self.headers.get("Content-Length", "0"))
        if length > MAX_BODY:
            self.send_response(413)
            self.send_header("Content-Length", "0")
            self.end_headers()
            return
        body = self.rfile.read(length) if length else b""

        event_id = self.headers.get("X-Hooksmith-Event-Id")
        delivery_id = self.headers.get("X-Hooksmith-Delivery-Id")
        timestamp = self.headers.get("X-Hooksmith-Timestamp")
        signature = self.headers.get("X-Hooksmith-Signature")

        ok, why = verify(timestamp, signature, body)
        if not ok:
            sys.stdout.write(
                f"[receiver] REJECT {self.path} delivery={delivery_id} reason={why}\n"
            )
            self.send_response(401)
            self.send_header("Content-Length", "0")
            self.end_headers()
            return

        path = self.path.split("?")[0]
        n = attempts.get(path, 0) + 1
        attempts[path] = n
        seen_events.append({"event_id": event_id, "delivery_id": delivery_id, "path": path})

        if path == "/flaky":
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
            payload = json.dumps(
                {"attempts": attempts, "seen": len(seen_events), "events": seen_events[-20:]}
            ).encode()
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(payload)))
            self.end_headers()
            self.wfile.write(payload)
            return
        if self.path == "/_reset":
            attempts.clear()
            seen_events.clear()
            self.send_response(204)
            self.send_header("Content-Length", "0")
            self.end_headers()
            return
        self.send_response(404)
        self.send_header("Content-Length", "0")
        self.end_headers()


def main():
    port = int(os.environ.get("HOOKSMITH_DEMO_PORT", "9000"))
    server = ThreadingHTTPServer(("127.0.0.1", port), Handler)
    sys.stdout.write(f"[receiver] listening on 127.0.0.1:{port}\n")
    sys.stdout.flush()
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    main()
