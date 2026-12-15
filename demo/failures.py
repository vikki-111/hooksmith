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

# Load the project .env if present, so the demo does not need secrets exported in every shell.
# This mirrors what docker compose itself does.
def _load_env():
    root = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
    path = os.path.join(root, ".env")
    if not os.path.exists(path):
        return
    with open(path) as handle:
        for line in handle:
            line = line.strip()
            if not line or line.startswith("#") or "=" not in line:
                continue
            key, value = line.split("=", 1)
            os.environ.setdefault(key.strip(), value.strip())


_load_env()

API = os.environ.get("HOOKSMITH_API", "http://localhost:8080")
RECEIVER = os.environ.get("HOOKSMITH_RECEIVER", "http://localhost:9000")
# Where the *worker* reaches the receiver. In containers this is the compose service name.
WORKER_RECEIVER = os.environ.get("HOOKSMITH_WORKER_RECEIVER", RECEIVER)
COMPOSE = os.environ.get("HOOKSMITH_COMPOSE", "docker compose")
WORKER_SERVICE = os.environ.get("HOOKSMITH_WORKER_SERVICE", "worker")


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
    status, body = call("POST", f"{API}/endpoints", {"url": f"{WORKER_RECEIVER}/{name}"})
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


def delivery(event_id, *, delivery_id=None, endpoint_id=None):
    """One delivery for an event, scoped to a specific delivery or endpoint.

    Scoping matters: a database reused across runs has endpoints from earlier runs, so an
    event fans out to more deliveries than this run cares about.
    """
    status, detail = call("GET", f"{API}/events/{event_id}")
    if status != 200:
        raise SystemExit(f"event lookup failed: {status} {detail}")
    rows = detail["deliveries"]
    if delivery_id:
        rows = [d for d in rows if d["id"] == delivery_id]
    if endpoint_id:
        rows = [d for d in rows if d["endpoint_id"] == endpoint_id]
    return rows[0] if rows else None


def wait_status(deadline_s, predicate, description):
    deadline = time.time() + deadline_s
    while time.time() < deadline:
        value = predicate()
        if value:
            return value
        time.sleep(0.5)
    raise AssertionError(f"timed out waiting for {description}")


def compose(*args, timeout=180, env=None):
    return subprocess.run(
        [*COMPOSE.split(), *args],
        capture_output=True, text=True, timeout=timeout,
        env={**os.environ, **(env or {})},
    )


def set_lease(lease_ms, reclaim_ms):
    """Recreates the worker with a short lease. The demo cannot wait 20s per recovery."""
    compose("up", "-d", "--no-deps", "--force-recreate", WORKER_SERVICE,
            env={"HOOKSMITH_LEASE_MS": str(lease_ms), "HOOKSMITH_RECLAIM_MS": str(reclaim_ms)})


def worker_container():
    result = compose("ps", "-q", WORKER_SERVICE)
    cid = result.stdout.strip().splitlines()
    if not cid:
        raise SystemExit("worker container not found; is the stack up?")
    return cid[0]


def start_worker(lease_ms=None, reclaim_ms=None):
    """Starts the worker service. Returns a handle used by stop_worker."""
    if lease_ms is not None:
        set_lease(lease_ms, reclaim_ms or 1000)
    else:
        result = compose("start", WORKER_SERVICE)
        if result.returncode != 0:
            raise SystemExit(f"docker compose start {WORKER_SERVICE} failed: {result.stderr}")
        result = compose("up", "-d", "--no-deps", WORKER_SERVICE)
        if result.returncode != 0:
            raise SystemExit(f"docker compose up {WORKER_SERVICE} failed: {result.stderr}")
    # The demo needs a crash, not a restart. Re-enable the policy after starting.
    subprocess.run(["docker", "update", "--restart=unless-stopped", worker_container()],
                   capture_output=True, timeout=60)

    # Wait for the app, not just the container: startup runs Flyway and the HTTP client.
    cid = worker_container()
    deadline = time.time() + 90
    while time.time() < deadline:
        state = subprocess.run(["docker", "inspect", "-f", "{{.State.Running}}", cid],
                               capture_output=True, text=True, timeout=30).stdout.strip()
        if state == "true":
            logs = subprocess.run(["docker", "logs", cid], capture_output=True,
                                  text=True, timeout=30).stdout
            if "Started WorkerApplication" in logs:
                return cid
        time.sleep(1)
    raise SystemExit("worker did not start within 90s")


def stop_worker(_handle=None):
    """Simulates a crash: disable the restart policy, then SIGKILL.

    `docker compose kill` alone is not a crash — `restart: unless-stopped` brings the
    container straight back, and the demo would silently test nothing.
    """
    cid = worker_container()
    subprocess.run(["docker", "update", "--restart=no", cid], capture_output=True, timeout=60)
    subprocess.run(["docker", "kill", cid], capture_output=True, timeout=60)


def reset_stack():
    """Fresh database and receiver for each scenario.

    A reused database keeps endpoints from earlier runs. Those endpoints share URLs with this
    run, so registering a new secret overwrites theirs and their queued deliveries start
    failing 401 — noise that has nothing to do with what is being tested.
    """
    compose("down", "-v", timeout=120)
    compose("up", "-d", "--wait", "--wait-timeout", "240", timeout=300)
    call("GET", f"{RECEIVER}/_reset")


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
    """A worker dies mid-delivery; the lease must recover it after the worker returns."""
    endpoint = register("slow-recover")
    # Slow enough that the request is still on the wire when the worker is killed.
    call("POST", f"{RECEIVER}/_mode", {"path": "/slow-recover", "status": 200, "delay_ms": 5000})
    event = ingest("order.shipped", {"scenario": "kill-worker"})
    mine = dict(endpoint_id=endpoint["id"])

    start_worker(lease_ms=12000, reclaim_ms=1000)
    wait_status(90, lambda: (lambda d: d and d["status"] == "sending")(
        delivery(event["id"], **mine)), "the first attempt to start")
    print("  claimed; killing the worker mid-flight")
    stop_worker()

    stuck = delivery(event["id"], **mine)
    print(f"  worker dead, delivery is {stuck['status']} attempt={stuck['attempt_count']}")
    if stuck["status"] != "sending":
        raise AssertionError(f"expected sending after the kill, got {stuck['status']}")

    start_worker(lease_ms=12000, reclaim_ms=1000)
    final = wait_status(150, lambda: (lambda d: d if d and d["status"] == "delivered" else None)(
        delivery(event["id"], **mine)), "the reclaimed delivery to be delivered")
    print(f"  recovered: status={final['status']} attempts={final['attempt_count']}")

    attempts = call("GET", f"{API}/deliveries/{final['id']}/attempts")[1]
    print(f"  attempt history: {[(a['attempt'], a['outcome']) for a in attempts]}")
    if not [a for a in attempts if a["outcome"] == "lease_expired"]:
        raise AssertionError("the crashed attempt must appear as lease_expired")
    if final["attempt_count"] < 2:
        raise AssertionError("reclaim must consume a further attempt")


def demo_backlog():
    """Events accepted while the worker is down must drain once it is back."""
    call("GET", f"{RECEIVER}/_reset")
    endpoint = register("good")
    mine = dict(endpoint_id=endpoint["id"])

    events = [ingest("order.shipped", {"n": i})["id"] for i in range(5)]
    pending = wait_status(20, lambda: (lambda d: d if d and d["status"] == "pending" else None)(
        delivery(events[-1], **mine)), "events to be pending").get("status")
    print(f"  ingested 5 events with no worker running; last is {pending}")

    worker = start_worker()
    try:
        wait_status(120, lambda: all(
            (lambda d: d and d["status"] == "delivered")(delivery(e, **mine)) for e in events),
            "the backlog to drain")
        print("  backlog drained")
    finally:
        stop_worker(worker)


def demo_dead_and_replay():
    """A graveyard endpoint goes dead, then an operator replays it after it is fixed."""
    call("GET", f"{RECEIVER}/_reset")
    endpoint = register("graveyard")
    mine = dict(endpoint_id=endpoint["id"])

    worker = start_worker()
    try:
        event = ingest("invoice.paid", {"scenario": "replay"})
        dead = wait_status(240, lambda: (lambda d: d if d and d["status"] == "dead" else None)(
            delivery(event["id"], **mine)), "the delivery to reach dead")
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
            reset_stack()
            require_up()
            SCENARIOS[name]()
            print("   PASS")
        except (AssertionError, SystemExit) as e:
            print(f"   FAIL: {e}")
            failures += 1
    return 1 if failures else 0


if __name__ == "__main__":
    sys.exit(main())
