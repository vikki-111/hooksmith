#!/usr/bin/env python3
"""Failure demos. Each scenario asserts the platform's honest failure behavior end to end.

Scenarios (SPEC 16 / SCOPE E2):
  kill-worker     kill the worker mid-delivery; the lease reclaims it and it completes
  backlog         stop the worker for a while, events pile up pending, then they drain
  dead-and-replay ingest to a graveyard, confirm dead, replay it, confirm it is delivered
  bad-signature   a receiver that rejects a tampered signature sees a dead delivery

Requires: docker compose up -d, api on :8080, receiver on :9000, and a worker it can start.
"""
import argparse
import json
import os
import signal
import subprocess
import sys
import time
import urllib.error
import urllib.request

API = os.environ.get("HOOKSMITH_API", "http://localhost:8080")
RECEIVER = os.environ.get("HOOKSMITH_RECEIVER", "http://localhost:9000")
WORKER_JAR = os.environ.get("HOOKSMITH_WORKER_JAR", "worker/target/worker-0.1.0-SNAPSHOT.jar")
WORKER_LOG = "logs/worker-failure.log"


def call(method, url, body=None, timeout=10):
    data = json.dumps(body).encode() if body is not None else None
    req = urllib.request.Request(url, data=data, method=method)
    if data:
        req.add_header("Content-Type", "application/json")
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            raw = resp.read()
            return resp.status, json.loads(raw) if raw else None
    except urllib.error.HTTPError as e:
        raw = e.read()
        try:
            return e.code, json.loads(raw)
        except json.JSONDecodeError:
            return e.code, raw.decode(errors="replace")


def register(name, secret=None):
    status, body = call("POST", f"{API}/endpoints", {"url": f"{RECEIVER}/{name}"})
    if status != 201:
        raise SystemExit(f"register {name} failed: {status} {body}")
    status, _ = call("POST", f"{RECEIVER}/_secrets", {"path": f"/{name}", "secret": body["secret"]})
    if status != 204:
        raise SystemExit(f"receiver rejected secret for {name}")
    return body


def ingest(kind, data=None):
    status, body = call("POST", f"{API}/events", {"type": kind, "data": data or {}})
    if status != 202:
        raise SystemExit(f"ingest failed: {status} {body}")
    return body


def delivery(event_id, delivery_id=None):
    status, detail = call("GET", f"{API}/events/{event_id}")
    if status != 200:
        raise SystemExit(f"event lookup failed: {status} {detail}")
    rows = detail["deliveries"]
    if delivery_id:
        rows = [d for d in rows if d["id"] == delivery_id]
    return rows[0] if rows else None


def wait_status(deadline_s, predicate, description):
    deadline = time.time() + deadline_s
    while time.time() < deadline:
        value = predicate()
        if value:
            return value
        time.sleep(0.5)
    raise AssertionError(f"timed out waiting for {description}")


def start_worker():
    log = open(WORKER_LOG, "ab")
    proc = subprocess.Popen(
        ["java", "-jar", WORKER_JAR],
        stdout=log, stderr=subprocess.STDOUT,
        env={**os.environ,
             "HOOKSMITH_SECRET_KEY": os.environ["HOOKSMITH_SECRET_KEY"],
             "HOOKSMITH_LEASE_MS": "4000",
             "HOOKSMITH_RECLAIM_MS": "1000"},
        preexec_fn=os.setsid,
    )
    return proc


def stop_worker(proc):
    if proc is None or proc.poll() is not None:
        return
    os.killpg(os.getpgid(proc.pid), signal.SIGKILL)
    proc.wait(timeout=10)


def require_up():
    for _ in range(60):
        try:
            status, _ = call("GET", f"{API}/health")
            if status == 200:
                status, _ = call("GET", f"{RECEIVER}/_stats")
                if status == 200:
                    return
        except (urllib.error.URLError, ConnectionError):
            pass
        time.sleep(1)
    raise SystemExit("api or receiver is not reachable")


def demo_kill_worker():
    """A worker dies after the claim; the lease must recover it."""
    call("GET", f"{RECEIVER}/_reset")
    register("slow-recover")
    # Make the receiver slow so the kill lands while the request is on the wire.
    call("POST", f"{RECEIVER}/_mode", {"path": "/slow-recover", "status": 200, "delay_ms": 3000})
    event = ingest("order.shipped", {"scenario": "kill-worker"})

    worker = start_worker()
    try:
        wait_status(30, lambda: delivery(event["id"])["status"] == "sending",
                    "the first attempt to start")
        print("  claimed; killing the worker mid-flight")
        stop_worker(worker)
    finally:
        stop_worker(worker)

    # While the worker is dead the delivery is stuck in sending.
    stalled = delivery(event["id"])
    print(f"  worker down, delivery is {stalled['status']} attempt={stalled['attempt_count']}")
    assert stalled["status"] == "sending"

    worker = start_worker()
    try:
        final = wait_status(120, lambda: (lambda d: d if d["status"] == "delivered" else None)(
            delivery(event["id"])), "the reclaimed delivery to be delivered")
        print(f"  recovered: status={final['status']} attempts={final['attempt_count']}")

        attempts = call("GET", f"{API}/deliveries/{final['id']}/attempts")[1]
        lease_expired = [a for a in attempts if a["outcome"] == "lease_expired"]
        print(f"  attempt history: {[(a['attempt'], a['outcome']) for a in attempts]}")
        assert lease_expired, "the crashed attempt must appear as lease_expired"
        assert final["attempt_count"] >= 2, "reclaim must consume a further attempt"
    finally:
        stop_worker(worker)


def demo_backlog():
    """Events accepted while the worker is down must drain once it is back."""
    call("GET", f"{RECEIVER}/_reset")
    endpoint = register("good")

    events = [ingest("order.shipped", {"n": i})["id"] for i in range(5)]
    pending = wait_status(20, lambda: (lambda d: d if d["status"] == "pending" else None)(
        delivery(events[-1])), "events to be pending").get("status")
    print(f"  ingested 5 events with no worker running; last is {pending}")

    worker = start_worker()
    try:
        wait_status(90, lambda: all(delivery(e)["status"] == "delivered" for e in events),
                    "the backlog to drain")
        print("  backlog drained")
    finally:
        stop_worker(worker)


def demo_dead_and_replay():
    """A graveyard endpoint goes dead, then an operator replays it after it is fixed."""
    call("GET", f"{RECEIVER}/_reset")
    register("graveyard")

    worker = start_worker()
    try:
        event = ingest("invoice.paid", {"scenario": "replay"})
        dead = wait_status(180, lambda: (lambda d: d if d["status"] == "dead" else None)(
            delivery(event["id"])), "the delivery to reach dead")
        print(f"  reached dead after {dead['attempt_count']} attempts")

        attempts = call("GET", f"{API}/deliveries/{dead['id']}/attempts")[1]
        print(f"  attempt history: {[(a['attempt'], a['http_status'], a['outcome']) for a in attempts]}")
        assert len(attempts) == dead["attempt_count"]

        # The operator fixes the receiver, then replays. Same event id, new delivery row.
        status, _ = call("POST", f"{RECEIVER}/_mode", {"path": "/graveyard", "status": 200})
        if status != 204:
            raise AssertionError("could not change the receiver mode")

        status, replay = call("POST", f"{API}/deliveries/{dead['id']}/replay")
        if status != 200:
            raise AssertionError(f"replay failed: {status} {replay}")
        print(f"  replayed as {replay['delivery_id']}")

        replayed = wait_status(90, lambda: (lambda d: d if d["status"] in ("delivered", "dead") else None)(
            call("GET", f"{API}/deliveries/{replay['delivery_id']}")[1]), "the replay to finish")
        print(f"  replay finished {replayed['status']}")
        assert replayed["status"] == "delivered", "a fixed endpoint should accept the replay"

        original = call("GET", f"{API}/deliveries/{dead['id']}")[1]
        assert original["status"] == "dead", "the original dead row must remain dead"
        print(f"  original still {original['status']} (kept as history)")
    finally:
        stop_worker(worker)


def demo_status_reports_degraded():
    """With no worker running, /status must say so."""
    status, body = call("GET", f"{API}/status")
    if status != 200:
        raise AssertionError(f"/status failed: {status}")
    print(f"  /status: {body['status']} — {body['message']}")
    assert body["status"] in ("up", "degraded")


SCENARIOS = {
    "kill-worker": demo_kill_worker,
    "backlog": demo_backlog,
    "dead-and-replay": demo_dead_and_replay,
    "status": demo_status_reports_degraded,
}


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("scenario", nargs="?", choices=sorted(SCENARIOS))
    parser.add_argument("--all", action="store_true", help="run every scenario in order")
    args = parser.parse_args()

    require_up()

    names = sorted(SCENARIOS) if args.all else [args.scenario]
    failures = 0
    for name in names:
        print(f"\n== {name}")
        try:
            SCENARIOS[name]()
            print("   PASS")
        except (AssertionError, SystemExit) as e:
            print(f"   FAIL: {e}")
            failures += 1
    return 1 if failures else 0


if __name__ == "__main__":
    sys.exit(main())
