# Load test suite

Five scenarios against the real stack: Docker Compose Postgres, the api, the worker, and
receivers on the compose network. No mocks, no stubbed HTTP, no simulated queue. Every number in
`results/<stamp>/report.md` comes from Postgres rows or the k6 summary; nothing is hand-typed.

## What it measures, and from where

| Scenario | What runs | Where the number comes from |
|---|---|---|
| **A — ingest** | `POST /events` at a constant offered rate per stage, 3 healthy endpoints (fan-out 3), 30 s per stage, queues truncated between stages | k6 summary: achieved req/s, p50/p95/p99, failure rate, dropped iterations |
| **B — drain baseline** | 120 events × 3 endpoints = 360 deliveries | Postgres: last `events.created_at` → last `deliveries.delivered_at`; per-attempt `duration_ms`; queue wait = `created_at` → first `started_at` |
| **B4 — pool-ceiling control** | Same batch, 4 healthy endpoints so the per-endpoint cap stops binding and the 8-thread pool is the limit | as B |
| **C1 — refusal path** | Batch plus one endpoint on a closed port (`demo-receiver:9101`) | as B, split into healthy vs bad groups |
| **C2 — hanging endpoint** | Batch plus one endpoint that accepts the connection and sleeps 5 s (`hang-receiver:9001`) | as B; sampler records in-flight and done-over-time per group |
| **C2 control — cap 8** | C2 repeated with `HOOKSMITH_PER_ENDPOINT_LIMIT=8` (cap effectively off) | as C2 |

C2 is the scenario that matters for the fairness cap. A refused connection fails in a
millisecond and never occupies a thread for long; a hanging receiver holds its slots for the
full 5 s, which is what the cap exists to contain.

## Run it

```bash
# full suite: 3 runs of every scenario, medians in the report
./loadtest/run.sh

# one pass with reduced rates/counts, for a quick sanity check after changing the harness
./loadtest/run.sh --quick

# harness smoke test: 1 rate, 5 s stage, 12-event batches
./loadtest/run.sh --smoke
```

Requirements: Docker + Compose, `curl`, `jq`, `psql` on the host. The suite starts the compose
stack itself (`--no-stack` skips that if it is already up), creates the `hang-receiver` sidecar
container on the compose network, and uses `grafana/k6:2.4.0` as a container — no host k6
install.

Output lands in `loadtest/results/<UTC stamp>/`:

```
environment.txt      commit, CPU, RAM, kernel, image IDs, effective worker env
commands.txt         every command the suite ran, including each k6 invocation
run<N>/a-<rate>.json measurement per ingest stage
run<N>/a-<rate>-k6.json   raw k6 summary (evidence, not reformatted)
run<N>/b.json b4.json c1.json
run<N>/c2-cap2.json c2-cap8.json
run<N>/c2-*-samples.jsonl per-2 s sampler output during C2
report.md            medians across runs + safe-to-claim section
```

To re-run a single scenario, use the k6 container directly; the exact command is recorded in
`commands.txt` for every invocation, e.g.:

```bash
docker run --rm --network host --user "$(id -u):$(id -g)" \
  -v "$PWD/loadtest:/lt:ro" -v "$PWD/loadtest/results/<stamp>/run1:/out" \
  -e BASE_URL=http://localhost:8080 \
  -e RATE=400 -e DURATION=30s -e RUN_TAG=lt.a.manual -e SUMMARY_PATH=/out/manual-k6.json \
  grafana/k6:2.4.0 run --quiet /lt/k6/ingest.js
```

## Environment the numbers belong to

Read `environment.txt` in the results directory before quoting anything. The run that produced
the committed results ran on a 12-thread workstation with all services in Docker on the same
host; the worker reached receivers over the compose bridge, not the internet.

Rules that keep the numbers honest:

- **Localhost only.** No TLS, DNS, or WAN RTT in any latency figure. A "deliveries/s" number
  here is a claim about this worker and this claim query, not about customer networks.
- **One worker.** Pool 8, per-endpoint cap 2, poll 500 ms, lease 20 s. No horizontal scaling
  was measured.
- **Receiver is not the point.** The demo receiver is single-process Python with a GIL; it is
  fine for these volumes and would be the ceiling at higher ones.
- **Not the deployed instance.** The `t4g.small` target has fewer cores and a shared 2 GB
  budget. Re-run this suite on the box before quoting numbers for it; the suite is
  containerized, so it is the same command.
- **Workstation noise.** Other desktop work on the host is uncontrolled. Three runs with a
  median is the mitigation; treat differences under ~10% as noise.

## Reading the C2 result

The per-endpoint cap bounds how many deliveries to one endpoint are in flight. It does **not**
prevent a lagging endpoint's pending backlog from crowding the claim query's candidate window
(`DeliveryRepository.claim` locks a `LIMIT`-bounded window before ranking by endpoint). The
report states the measured healthy-throughput cost of that behavior rather than claiming the
cap makes a hanging endpoint free.

## Harness notes

- Resets truncate `delivery_attempts, deliveries, events, endpoints, worker_heartbeat` with a
  2 s lock timeout and retry. Truncating while a send is in flight can deadlock against the
  outcome update; the suite quiesces first and retries if a claim still lands.
- The cap is changed by recreating the worker container with a different
  `HOOKSMITH_PER_ENDPOINT_LIMIT`; the suite waits for a *fresh* heartbeat before continuing, not
  just for the container to start.
- `docker-compose.yml` reads the cap as `${HOOKSMITH_PER_ENDPOINT_LIMIT:-2}` so the suite can
  pass a control value without editing the file.
- k6 runs as the invoking host user so it can write summaries into the mounted results
  directory.

## Re-running one scenario

If a scenario is invalidated (the report marks it `**no**` with a reason, e.g. the host
suspended mid-run), re-run only that scenario into the same results directory:

```bash
./loadtest/run.sh --into=<stamp> --run-number=3 --runs=1 --only=c2_cap2
```

`--only` takes a comma-separated list of `a,b,b4,c1,c2_cap2,c2_cap8`. The report is regenerated
at the end. Validity is recomputed at report time, so a re-measured run replaces the flagged one.

Two guards keep a suspended host from poisoning numbers:

- The suite blocks sleep via `systemd-inhibit` (sleep, idle, lid switch, power key) for its
  duration when available. Set `LOADTEST_NO_INHIBIT=1` to skip it.
- Every batch measurement also records wall-clock minus `CLOCK_MONOTONIC` drift. A drift over
  15 s means the host slept, and `report.py` marks that run invalid regardless of its numbers.
