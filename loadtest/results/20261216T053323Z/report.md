# Hooksmith load-test report

Runs per scenario: 3 · commit `9be1ad28952750ba40424405197e4caa37dde561` · workstation: AMD Ryzen 5 5600H with Radeon Graphics, 12 threads, 14 GiB RAM · kernel 7.3.8-zen1-1-zen

All services ran in Docker on one host over the compose bridge: the api, the worker, Postgres, and a single-process Python receiver. No mocks, no network hops to a real customer endpoint.

Effective per-endpoint cap recorded with each measurement: B=[2], B4=[2], C1=[2], C2 cap2=[2], C2 cap8=[8].

## Scenario A — ingest throughput

`POST /events` at a constant offered rate, 30 s per stage, 3 healthy endpoints (fan-out 3). Queues truncated between stages; endpoints re-registered per stage. Latency is the API response time as k6 saw it.

| offered req/s | achieved req/s (median) | p50 ms | p95 ms | p99 ms | failed | dropped iters | events (median) |
|---|---|---|---|---|---|---|---|
| 25 | 25.03 | 4.68 | 5.18 | 5.66 | 0 | 0 | 751 |
| 50 | 50.00 | 4.69 | 5.17 | 5.67 | 0 | 0 | 1,500 |
| 100 | 100.01 | 4.12 | 4.62 | 4.96 | 0 | 0 | 3,001 |
| 200 | 200.00 | 3.80 | 4.17 | 4.50 | 0 | 0 | 6,000 |
| 400 | 399.97 | 3.93 | 4.36 | 4.57 | 0 | 0 | 12,001 |
| 800 | 799.91 | 3.60 | 4.29 | 4.65 | 0 | 0 | 24,000 |

The top stage (800 req/s offered) completed cleanly, so this shows the highest rate tested, not a measured ceiling. A ceiling claim needs a first failing stage.

Important: at 800 req/s with fan-out 3, ingestion *creates* ~2,400 deliveries/s while the worker drains at ~11.96/s (scenario B). The API keeps accepting because writes are cheap, but the delivery backlog grows without bound at that rate. This stage measures **API accept capacity**, not sustainable end-to-end throughput; the sustainable ingest rate for this worker is bounded by its drain rate divided by fan-out (~4.00 req/s at fan-out 3).

## Scenario B — delivery drain, healthy baseline

120 events × 3 endpoints. Drain is measured in Postgres from the last accepted event to the last delivery reaching `delivered` (both on the DB clock). Attempt latency is worker-side `delivery_attempts.duration_ms` (HTTP time only; queue wait is separate).

| run | healthy drain | healthy deliveries/s | healthy attempt p50 ms | healthy attempt p95 ms | healthy max in flight | bad max in flight | run valid |
|---|---|---|---|---|---|---|---|
| 1 | 30.26 s | 11.90 | 3.00 | 5.00 | 6 | — | yes |
| 2 | 30.01 s | 11.99 | 3.00 | 5.00 | 6 | — | yes |
| 3 | 30.10 s | 11.96 | 3.00 | 5.00 | 6 | — | yes |

Valid runs: 3 of 3. Medians use valid runs only.

Median **30.10 s** for 360 deliveries at **11.96 deliveries/s**, attempt p95 5.00 ms.

## Scenario B4 — pool-ceiling control (4 healthy endpoints)

Same batch with four healthy endpoints, so the per-endpoint cap (2) no longer binds and the worker pool (8) is the limit. Run to show where the 3-endpoint baseline sits relative to the pool ceiling.

| run | healthy drain | healthy deliveries/s | healthy attempt p50 ms | healthy attempt p95 ms | healthy max in flight | bad max in flight | run valid |
|---|---|---|---|---|---|---|---|
| 1 | 30.13 s | 15.93 | 5.00 | 7.00 | 8 | — | yes |
| 2 | 30.36 s | 15.81 | 5.00 | 7.00 | 8 | — | yes |
| 3 | 31.19 s | 15.39 | 4.00 | 7.00 | 8 | — | yes |

Median **30.36 s** for 480 deliveries at **15.81 deliveries/s**.

## Scenario C1 — one connection-refused endpoint

Same batch plus an endpoint on a closed port inside the compose network. Refusals fail in well under a millisecond, so this shows the failure path and healthy isolation, not thread starvation.

| run | healthy drain | healthy deliveries/s | healthy attempt p50 ms | healthy attempt p95 ms | healthy max in flight | bad max in flight | run valid |
|---|---|---|---|---|---|---|---|
| 1 | 29.96 s | 12.02 | 4.00 | 5.00 | 6 | 2 | yes |
| 2 | 31.36 s | 11.48 | 3.00 | 5.00 | 6 | 2 | yes |
| 3 | 30.19 s | 11.92 | 3.00 | 5.00 | 6 | 2 | yes |

Median healthy drain **30.19 s** at **11.92 deliveries/s**; the refused endpoint peaked at 2 attempt(s) in flight.

## Scenario C2 — one hanging endpoint (5 s per attempt), per-endpoint cap 2

Same batch with an endpoint that accepts the connection and sleeps 5 s. This is what a refused connection cannot show: a healthy-but-slow receiver holding slots.

| run | healthy drain | healthy deliveries/s | healthy attempt p50 ms | healthy attempt p95 ms | healthy max in flight | bad max in flight | run valid |
|---|---|---|---|---|---|---|---|
| 1 | 285.97 s | 1.26 | 3.00 | 5.00 | 6 | 2 | yes |
| 2 | 289.00 s | 1.25 | 3.00 | 4.00 | 6 | 2 | yes |
| 3 | 292.08 s | 1.23 | 3.00 | 5.00 | 6 | 2 | yes |

Median healthy drain **289.00 s** at **1.25 deliveries/s** — **0.10×** the 3-endpoint baseline. The hanging endpoint peaked at 2 attempts in flight: the cap held.

Healthy-delivery progress after the batch was posted (median across runs, of 360):

| +30 s | +60 s | +90 s |
|---|---|---|
| 52 | 87 | 124 |

Why healthy throughput falls even though the cap holds: `DeliveryRepository.claim` locks a `LIMIT`-bounded candidate window *before* ranking by endpoint. A capped endpoint's pending backlog ages at the head of the due index, occupies most of the window, and is then filtered out by the cap — so each poll returns fewer healthy rows. The cap bounds the bad endpoint's concurrency; it does not stop its backlog from crowding the claim window.

The control makes the trade explicit. With the cap off, the hanging endpoint took most of the pool and healthy throughput *rose* (its backlog drained instead of aging at the head of the window), while the bad endpoint's own deliveries were sent 8-at-a-time and mostly blocked 5 s each. The cap is still the right default — it keeps one receiver from holding every thread — but this run does not support 'the cap protects healthy throughput' as a claim. It supports 'the cap bounds one endpoint's concurrency; the claim window is the throughput limiter under a sustained bad-endpoint backlog.'

Sampled evidence: the hanging endpoint occupied a median **75.0%** of the 8-row claim window (max 100.0%) across 421 observations while its in-flight count stayed at 2.

## Scenario C2 control — same hang, cap raised to 8 (pool size)

The cap is effectively disabled to separate the two effects: how much the cap protects, and what the hanging endpoint does when it can take the whole pool. Control only; not a recommended setting.

| run | healthy drain | healthy deliveries/s | healthy attempt p50 ms | healthy attempt p95 ms | healthy max in flight | bad max in flight | run valid |
|---|---|---|---|---|---|---|---|
| 1 | 96.70 s | 3.72 | 3.00 | 5.00 | 6 | 8 | yes |
| 2 | 96.15 s | 3.74 | 3.00 | 5.00 | 6 | 8 | yes |
| 3 | 98.11 s | 3.67 | 3.00 | 4.00 | 4 | 8 | yes |

Median healthy drain **96.70 s** at **3.72 deliveries/s**; hanging endpoint peaked at 8 attempts in flight.

Cap 2 healthy throughput is **0.34×** the cap-8 control. Because it is lower, the cap is not a throughput multiplier for healthy traffic in this workload; the claim-window ranking is what limits healthy deliveries while the bad backlog exists. State the isolation guarantee (one endpoint cannot exceed its cap) and the measured cost together, never the cap alone.

## Safe to claim — and what not to claim

These are the only phrasings the evidence supports. Every number is a median of 3 valid run(s) of 3 in `20261216T053323Z/`; invalid runs are listed with their reason and excluded from every median.

- **Drain:** "drains a 360-delivery backlog in ~30.10 s (~11.96 deliveries/s) on a single worker with an 8-thread pool and a per-endpoint cap of 2, measured locally against a localhost receiver."
- **Ingest:** "sustained 800 accepted `POST /events` per second at fan-out 3 with p95 4.29 ms and no errors, measured locally." Only if the table shows that stage clean.
- **Isolation:** "with one endpoint hanging 5 s per attempt, the per-endpoint cap held it to 2 concurrent attempts and the worker kept draining healthy deliveries at 1.25/s (0.10× baseline)."

Do **not** claim:

- "Handles X req/s in production" or any internet-facing latency — everything here is localhost/compose-bridge with no TLS, DNS, or WAN RTT.
- Numbers for the deployed `t4g.small` — this is a workstation-class CPU with other desktop load. Re-run `./loadtest/run.sh` on the box before quoting it.
- Multi-worker or horizontal scaling — one worker process, one JVM.
- Receiver capacity — the receiver is single-process Python and would itself be the ceiling in any larger run.
- "No throughput impact from slow endpoints" — the C2 result shows the opposite nuance; quote the isolation bullet, not a zero-impact claim.

## What this suite can and cannot measure

Can: API ingest throughput and response percentiles at a fixed fan-out; worker wall-clock drain time for a known backlog; per-attempt HTTP latency distribution and queue wait; healthy-vs-bad endpoint behaviour with a genuinely hanging receiver; retry-path progress to terminal state.

Cannot: internet latency/TLS/DNS; deployed-instance capacity; multi-worker scaling; long-run GC or leak behaviour; receiver-side scalability; payloads near the 64 KiB cap (tests use small bodies); fairness beyond the 500 ms poll granularity.

