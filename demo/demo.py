#!/usr/bin/env python3
"""Drives the SPEC.md section 13 demo and asserts the expected final table."""
import argparse
import json
import os
import sys
import time
import urllib.error
import urllib.request

API = os.environ.get("HOOKSMITH_API", "http://localhost:8080")
# Where the driver reaches the receiver (host side).
RECEIVER = os.environ.get("HOOKSMITH_RECEIVER", "http://localhost:9000")
# Where the *worker* reaches the receiver. Inside containers this is the compose service name;
# on the EC2 box the worker calls real public URLs, so this is never used there.
WORKER_RECEIVER = os.environ.get("HOOKSMITH_WORKER_RECEIVER", RECEIVER)
SECRET = os.environ.get("HOOKSMITH_DEMO_SECRET", "")


def call(method, url, body=None):
    data = json.dumps(body).encode() if body is not None else None
    req = urllib.request.Request(url, data=data, method=method)
    if data:
        req.add_header("Content-Type", "application/json")
    try:
        with urllib.request.urlopen(req, timeout=10) as resp:
            raw = resp.read()
            return resp.status, json.loads(raw) if raw else None
    except urllib.error.HTTPError as e:
        raw = e.read()
        try:
            return e.code, json.loads(raw)
        except json.JSONDecodeError:
            return e.code, raw.decode(errors="replace")


def wait_for_api(timeout=90):
    deadline = time.time() + timeout
    while time.time() < deadline:
        try:
            status, _ = call("GET", f"{API}/health")
            if status == 200:
                return
        except (urllib.error.URLError, ConnectionError):
            pass
        time.sleep(1)
    raise SystemExit(f"api did not become healthy within {timeout}s")


def wait_terminal(event_id, timeout=120):
    deadline = time.time() + timeout
    last = None
    while time.time() < deadline:
        status, detail = call("GET", f"{API}/events/{event_id}")
        if status != 200:
            time.sleep(1)
            continue
        last = detail
        if all(d["status"] in ("delivered", "dead") for d in detail["deliveries"]):
            return detail
        time.sleep(1)
    raise SystemExit(f"event {event_id} did not reach terminal state: {last}")


def register(path):
    """Registers one endpoint. `path` is like "/good"; the stored URL is worker-reachable."""
    url = WORKER_RECEIVER + path
    status, body = call("POST", f"{API}/endpoints", {"url": url})
    if status != 201:
        raise SystemExit(f"register failed: {status} {body}")
    # The receiver verifies independently against the secret the API minted.
    tell_receiver(path, body["secret"])
    return body


def tell_receiver(path, secret):
    status, _ = call("POST", f"{RECEIVER}/_secrets", {"path": path, "secret": secret})
    if status != 204:
        raise SystemExit(f"receiver rejected secret registration: {status}")


def ingest(event_type, data):
    status, body = call("POST", f"{API}/events", {"type": event_type, "data": data})
    if status != 202:
        raise SystemExit(f"ingest failed: {status} {body}")
    return body


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--assert", action="store_true", dest="do_assert")
    parser.add_argument("--keep", action="store_true", help="leave services running")
    args = parser.parse_args()

    wait_for_api()

    # Reset the receiver so the flaky counter starts from zero, as the script assumes.
    try:
        call("GET", f"{RECEIVER}/_reset")
    except (urllib.error.URLError, ConnectionError) as e:
        raise SystemExit(f"receiver is not reachable at {RECEIVER}: {e}")

    good = register("/good")
    flaky = register("/flaky")
    print(f"registered good={good['id']}")
    print(f"registered flaky={flaky['id']}")

    event_a = ingest("order.shipped", {"order_id": 42})
    print(f"\nevent A = {event_a['id']} ({event_a['deliveries']} deliveries)")
    detail_a = wait_terminal(event_a["id"])

    graveyard = register("/graveyard")
    print(f"registered graveyard={graveyard['id']}")

    event_b = ingest("invoice.paid", {"invoice_id": 7})
    print(f"event B = {event_b['id']} ({event_b['deliveries']} deliveries)")
    detail_b = wait_terminal(event_b["id"])

    # Only judge the endpoints this run registered. A previous run may have left endpoints on
    # the same URLs, and their deliveries are not this run's business.
    ours = {good["id"], flaky["id"], graveyard["id"]}
    rows = []
    for detail in (detail_a, detail_b):
        label = "A" if detail is detail_a else "B"
        for d in detail["deliveries"]:
            if d["endpoint_id"] not in ours:
                continue
            rows.append((label, d["endpoint_url"].rsplit("/", 1)[-1], d["status"],
                         d["attempt_count"], d["last_status"]))

    print("\n Event  Endpoint    Status     Attempts  Last status")
    print(" " + "-" * 56)
    for r in rows:
        print(f" {r[0]:<6} {r[1]:<11} {r[2]:<10} {r[3]:<9} {r[4]}")

    if not args.do_assert:
        return 0

    def find(event, endpoint):
        matches = [r for r in rows if r[0] == event and r[1] == endpoint]
        if not matches:
            raise SystemExit(f"missing delivery row for {event}/{endpoint}")
        return matches[0]

    failures = []
    checks = [
        ("A good delivered in 1", find("A", "good")[2:4] == ("delivered", 1)),
        ("A flaky delivered in 3", find("A", "flaky")[2:4] == ("delivered", 3)),
        ("B good delivered in 1", find("B", "good")[2:4] == ("delivered", 1)),
        ("B graveyard dead at 5", find("B", "graveyard")[2:4] == ("dead", 5)),
    ]
    for name, ok in checks:
        print(f"  {'PASS' if ok else 'FAIL'}  {name}")
        if not ok:
            failures.append(name)

    if failures:
        print(f"\n{len(failures)} assertion(s) failed")
        return 1
    print("\nall assertions passed")
    return 0


if __name__ == "__main__":
    sys.exit(main())
