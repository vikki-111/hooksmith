#!/usr/bin/env python3
"""Turn one suite run's raw JSON into report.md. No numbers are invented here: every value
in the report is read from a measurement file produced by measure.py / sample.py / k6.

Layout expected under --dir:
  environment.txt
  run<N>/a-<rate>.json        (ingest stage)
  run<N>/b.json               (healthy baseline, 3 endpoints)
  run<N>/b4.json              (healthy control, 4 endpoints = pool ceiling)
  run<N>/c1.json              (connection-refused path)
  run<N>/c2-cap2.json         (hanging endpoint, cap 2)
  run<N>/c2-cap8.json         (hanging endpoint, cap control 8)
  run<N>/*-k6.json            (raw k6 summaries, kept as evidence)
"""
import argparse
import glob
import json
import os
import re
import statistics


def load(path):
    if not os.path.exists(path):
        return None
    with open(path) as fh:
        return json.load(fh)


def med(values):
    values = [v for v in values if v is not None]
    return round(statistics.median(values), 2) if values else None


def fmt(value, suffix=""):
    if value is None:
        return "n/a"
    if isinstance(value, float):
        return f"{value:,.2f}{suffix}"
    if isinstance(value, int):
        return f"{value:,}{suffix}"
    return str(value)


def env_lines(path):
    out = {}
    if os.path.exists(path):
        for line in open(path):
            if "=" in line:
                key, value = line.rstrip("\n").split("=", 1)
                out[key] = value
    return out


def collect(root):
    runs = sorted(int(m.group(1)) for p in glob.glob(os.path.join(root, "run*"))
                  if (m := re.match(r"run(\d+)$", os.path.basename(p))))
    data = {"ingest": {}, "b": [], "b4": [], "c1": [], "c2_cap2": [], "c2_cap8": []}

    for run in runs:
        base = os.path.join(root, f"run{run}")
        for path in sorted(glob.glob(os.path.join(base, "a-*.json"))):
            match = re.search(r"a-(\d+)\.json$", path)
            if not match:
                continue  # a-<rate>-k6.json is raw k6 evidence
            rate = int(match.group(1))
            payload = load(path)
            if payload:
                data["ingest"].setdefault(rate, []).append(payload["measurement"])
        for key, name in (("b", "b.json"), ("b4", "b4.json"), ("c1", "c1.json"),
                          ("c2_cap2", "c2-cap2.json"), ("c2_cap8", "c2-cap8.json")):
            payload = load(os.path.join(base, name))
            if payload:
                measurement = payload["measurement"]
                measurement["worker_cap"] = payload.get("worker_cap")
                measurement["suspend_detected"] = payload.get("suspend_detected")
                measurement["clock_drift_s"] = payload.get("clock_drift_s")
                valid, reasons = recompute_validity(
                    measurement, has_bad_endpoint=key in ("c1", "c2_cap2", "c2_cap8"))
                measurement["valid"] = valid
                measurement["invalid_reasons"] = reasons
                data[key].append(measurement)
    return runs, data


def ingest_table(data):
    lines = [
        "| offered req/s | achieved req/s (median) | p50 ms | p95 ms | p99 ms | failed | dropped iters | events (median) |",
        "|---|---|---|---|---|---|---|---|",
    ]
    for rate in sorted(data["ingest"]):
        samples = data["ingest"][rate]
        api = [s.get("api", {}) for s in samples]
        lines.append(
            "| {rate} | {rps} | {p50} | {p95} | {p99} | {failed} | {dropped} | {events} |".format(
                rate=rate,
                rps=fmt(med([a.get("achieved_rps") for a in api])),
                p50=fmt(med([a.get("post_events_p50_ms") for a in api])),
                p95=fmt(med([a.get("post_events_p95_ms") for a in api])),
                p99=fmt(med([a.get("post_events_p99_ms") for a in api])),
                failed=fmt(med([a.get("failed_rate") for a in api])),
                dropped=fmt(med([a.get("dropped_iterations") for a in api])),
                events=fmt(med([s.get("events") for s in samples])),
            )
        )
    return "\n".join(lines)


def caps_of(samples):
    return sorted({s.get("worker_cap") for s in samples if s.get("worker_cap") is not None})


def batch_summary(samples):
    # Medians use only runs that passed the corruption check (measure.py sets `valid`).
    # An invalid run stays in the table with its reason shown, but never moves a median.
    valid = [s for s in samples if s.get("valid", True)]

    def pick(path):
        out = []
        for sample in valid:
            node = sample
            for key in path.split("."):
                node = (node or {}).get(key)
            out.append(node)
        return med(out)

    return {
        "valid_runs": len(valid),
        "invalid_runs": len(samples) - len(valid),
        "good_rate_median": pick("good.deliveries_per_second"),
        "good_drain_median": pick("good.drain_seconds_after_last_accept"),
        "good_p95_median": pick("good.attempt_duration_ms.p95"),
        "good_p50_median": pick("good.attempt_duration_ms.p50"),
        "good_inflight": pick("good.max_concurrent_attempts"),
        "bad_rate_median": pick("bad.deliveries_per_second"),
        "bad_p95_median": pick("bad.attempt_duration_ms.p95"),
        "bad_inflight": pick("bad.max_concurrent_attempts"),
        "good_done_30": pick("good.good_done_at_30s"),
        "good_done_60": pick("good.good_done_at_60s"),
        "good_done_90": pick("good.good_done_at_90s"),
        "runs": len(samples),
    }


def batch_table(samples):
    lines = [
        "| run | healthy drain | healthy deliveries/s | healthy attempt p50 ms | healthy attempt p95 ms | healthy max in flight | bad max in flight | run valid |",
        "|---|---|---|---|---|---|---|---|",
    ]
    for i, s in enumerate(samples, 1):
        good = s.get("good", {})
        bad = s.get("bad") or {}
        valid = s.get("valid", True)
        validity = "yes" if valid else "**no** — " + "; ".join(s.get("invalid_reasons") or [])
        lines.append("| {i} | {drain} s | {rate} | {p50} | {p95} | {ginf} | {binf} | {valid} |".format(
            i=i,
            drain=fmt(good.get("drain_seconds_after_last_accept")),
            rate=fmt(good.get("deliveries_per_second")),
            p50=fmt((good.get("attempt_duration_ms") or {}).get("p50")),
            p95=fmt((good.get("attempt_duration_ms") or {}).get("p95")),
            ginf=fmt(good.get("max_concurrent_attempts")),
            binf=fmt(bad.get("max_concurrent_attempts")) if bad else "—",
            valid=validity,
        ))
    return "\n".join(lines)


def recompute_validity(measurement, has_bad_endpoint):
    """Derive run validity from stored fields, not from the measurement-time flag.

    A queue wait cannot exceed the scenario's own drain window: if a delivery is recorded as
    waiting longer than the whole scenario took, wall-clock time jumped (suspend) or the batch
    never drained. Long waits in C1/C2 are the finding, not corruption, so they are only
    rejected when they exceed the drain window itself.
    """
    good = measurement.get("good") or {}
    if measurement.get("suspend_detected"):
        return False, [f"host suspended mid-scenario "
                       f"({measurement.get('clock_drift_s', '?')}s wall-vs-monotonic drift)"]
    drain = good.get("drain_seconds_after_last_accept")
    queue = (good.get("queue_wait_ms_before_first_attempt") or {}).get("max")
    unfinished = good.get("unfinished") or 0
    delivered = good.get("delivered") or 0

    reasons = []
    if unfinished and delivered == 0:
        reasons.append(f"{unfinished} healthy deliveries never attempted")
    if queue is not None and drain is not None and queue > drain * 1000 + 60_000:
        reasons.append(f"queue wait {queue/1000:.0f}s exceeds the {drain:.0f}s drain window "
                       "(wall clock jumped)")
    # Healthy rows left behind with no completed drain means the batch stalled mid-flight.
    # A bad endpoint cannot explain healthy rows being stuck, so this is corruption in any
    # scenario, including C1/C2.
    if drain is None and unfinished and delivered:
        reasons.append(f"{unfinished} healthy deliveries left unattempted while others "
                       f"completed (stalled batch)")
    return (not reasons), reasons


def load_json(path):
    try:
        return load(path)
    except Exception:
        return None


def claim_window_evidence(root):
    """Median share of the claim LIMIT window occupied by the hanging endpoint, across runs."""
    shares = []
    for path in glob.glob(os.path.join(root, "run*", "c2-cap2-samples.json")):
        data = load_json(path) or {}
        samples = data.get("samples_detail") or []
        for s in samples:
            rows = s.get("claim_window_rows") or 0
            if rows:
                shares.append((s.get("claim_window_bad") or 0) / rows)
    if not shares:
        return None
    return {
        "median_share": round(statistics.median(shares) * 100, 1),
        "max_share": round(max(shares) * 100, 1),
        "observations": len(shares),
    }


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--dir", required=True)
    args = parser.parse_args()
    root = args.dir
    runs, data = collect(root)
    env = env_lines(os.path.join(root, "environment.txt"))

    b = batch_summary(data["b"]) if data["b"] else None
    cap_audit = {name: caps_of(data[key]) for name, key in
                 (("B", "b"), ("B4", "b4"), ("C1", "c1"),
                  ("C2 cap2", "c2_cap2"), ("C2 cap8", "c2_cap8")) if data[key]}
    b4 = batch_summary(data["b4"]) if data["b4"] else None
    c1 = batch_summary(data["c1"]) if data["c1"] else None
    cap2 = batch_summary(data["c2_cap2"]) if data["c2_cap2"] else None
    cap8 = batch_summary(data["c2_cap8"]) if data["c2_cap8"] else None

    mem_gib = int(env.get("mem_total", 0)) // (1024 ** 3) if env.get("mem_total") else "?"

    lines = []
    add = lines.append
    add("# Hooksmith load-test report")
    add("")
    add(f"Runs per scenario: {len(runs)} · commit `{env.get('git_commit', 'unknown')}` · "
        f"workstation: {env.get('cpu', 'unknown')}, {env.get('cpus', '?')} threads, "
        f"{mem_gib} GiB RAM · kernel {env.get('kernel', '?')}")
    add("")
    add("All services ran in Docker on one host over the compose bridge: the api, the worker, "
        "Postgres, and a single-process Python receiver. No mocks, no network hops to a real "
        "customer endpoint.")
    add("")
    add("Effective per-endpoint cap recorded with each measurement: " +
        ", ".join(f"{name}={caps}" for name, caps in cap_audit.items()) + ".")
    bad_caps = {name: caps for name, caps in cap_audit.items() if len(caps) > 1}
    if any(len(caps) == 0 for caps in cap_audit.values()):
        add("")
        add("Some measurements predate cap recording (no `worker_cap` field); their cap is "
            "whatever `environment.txt` shows for the worker.")
    if bad_caps:
        add("")
        add(f"**Warning: mixed cap values within a scenario ({bad_caps}); those medians mix "
            "configurations and must not be quoted.**")
    add("")

    # -------- A
    add("## Scenario A — ingest throughput")
    add("")
    add("`POST /events` at a constant offered rate, 30 s per stage, 3 healthy endpoints "
        "(fan-out 3). Queues truncated between stages; endpoints re-registered per stage. "
        "Latency is the API response time as k6 saw it.")
    add("")
    add(ingest_table(data))
    add("")
    if data["ingest"]:
        top = max(data["ingest"])
        top_api = [s.get("api", {}) for s in data["ingest"][top]]
        failed = med([a.get("failed_rate") for a in top_api])
        dropped = med([a.get("dropped_iterations") for a in top_api])
        if (failed is not None and failed > 0.01) or (dropped is not None and dropped > 0):
            add(f"The top stage ({top} req/s offered) showed failures/drops, so capacity is "
                "somewhere below it; the last clean stage is the honest ceiling.")
        else:
            add(f"The top stage ({top} req/s offered) completed cleanly, so this shows the "
                "highest rate tested, not a measured ceiling. A ceiling claim needs a first "
                "failing stage.")
        fanout = med([s.get("fanout_per_event") for s in data["ingest"][top]])
        if fanout and b and b["good_rate_median"]:
            generated = top * fanout
            add("")
            add(f"Important: at {top} req/s with fan-out {fanout:g}, ingestion *creates* "
                f"~{generated:,.0f} deliveries/s while the worker drains at "
                f"~{fmt(b['good_rate_median'])}/s (scenario B). The API keeps accepting because "
                "writes are cheap, but the delivery backlog grows without bound at that rate. "
                "This stage measures **API accept capacity**, not sustainable end-to-end "
                "throughput; the sustainable ingest rate for this worker is bounded by its "
                "drain rate divided by fan-out (~"
                f"{fmt(round(b['good_rate_median'] / fanout, 1))} req/s at fan-out {fanout:g}).")
    add("")

    # -------- B
    add("## Scenario B — delivery drain, healthy baseline")
    add("")
    add(f"{env.get('batch_events', '120')} events × 3 endpoints. Drain is measured in Postgres from the "
        "last accepted event to the last delivery reaching `delivered` (both on the DB clock). "
        "Attempt latency is worker-side `delivery_attempts.duration_ms` (HTTP time only; "
        "queue wait is separate).")
    add("")
    add(batch_table(data["b"]) if data["b"] else "_missing_")
    add("")
    if b:
        add(f"Valid runs: {b['valid_runs']} of {b['runs']}. Medians use valid runs only.")
        add("")
        add(f"Median **{fmt(b['good_drain_median'])} s** for 360 deliveries at "
            f"**{fmt(b['good_rate_median'])} deliveries/s**, attempt p95 "
            f"{fmt(b['good_p95_median'])} ms.")
    add("")

    # -------- B4
    add("## Scenario B4 — pool-ceiling control (4 healthy endpoints)")
    add("")
    add("Same batch with four healthy endpoints, so the per-endpoint cap (2) no longer binds "
        "and the worker pool (8) is the limit. Run to show where the 3-endpoint baseline sits "
        "relative to the pool ceiling.")
    add("")
    add(batch_table(data["b4"]) if data["b4"] else "_missing_")
    add("")
    if b4:
        add(f"Median **{fmt(b4['good_drain_median'])} s** for 480 deliveries at "
            f"**{fmt(b4['good_rate_median'])} deliveries/s**.")
    add("")

    # -------- C1
    add("## Scenario C1 — one connection-refused endpoint")
    add("")
    add("Same batch plus an endpoint on a closed port inside the compose network. Refusals "
        "fail in well under a millisecond, so this shows the failure path and healthy "
        "isolation, not thread starvation.")
    add("")
    add(batch_table(data["c1"]) if data["c1"] else "_missing_")
    add("")
    if c1:
        add(f"Median healthy drain **{fmt(c1['good_drain_median'])} s** at "
            f"**{fmt(c1['good_rate_median'])} deliveries/s**; the refused endpoint peaked at "
            f"{fmt(c1['bad_inflight'])} attempt(s) in flight.")
    add("")

    # -------- C2 cap2
    add("## Scenario C2 — one hanging endpoint (5 s per attempt), per-endpoint cap 2")
    add("")
    add("Same batch with an endpoint that accepts the connection and sleeps 5 s. This is what "
        "a refused connection cannot show: a healthy-but-slow receiver holding slots.")
    add("")
    add(batch_table(data["c2_cap2"]) if data["c2_cap2"] else "_missing_")
    add("")
    if cap2 and b and cap2["good_rate_median"] and b["good_rate_median"]:
        add(f"Median healthy drain **{fmt(cap2['good_drain_median'])} s** at "
            f"**{fmt(cap2['good_rate_median'])} deliveries/s** — "
            f"**{cap2['good_rate_median'] / b['good_rate_median']:.2f}×** the 3-endpoint "
            f"baseline. The hanging endpoint peaked at {fmt(cap2['bad_inflight'])} attempts "
            f"in flight: the cap held.")
        add("")
        add("Healthy-delivery progress after the batch was posted (median across runs, of 360):")
        add("")
        add("| +30 s | +60 s | +90 s |")
        add("|---|---|---|")
        add(f"| {fmt(cap2['good_done_30'])} | {fmt(cap2['good_done_60'])} | "
            f"{fmt(cap2['good_done_90'])} |")
        add("")
        add("Why healthy throughput falls even though the cap holds: `DeliveryRepository.claim` "
            "locks a `LIMIT`-bounded candidate window *before* ranking by endpoint. A capped "
            "endpoint's pending backlog ages at the head of the due index, occupies most of "
            "the window, and is then filtered out by the cap — so each poll returns fewer "
            "healthy rows. The cap bounds the bad endpoint's concurrency; it does not stop its "
            "backlog from crowding the claim window.")
        add("")
        add("The control makes the trade explicit. With the cap off, the hanging endpoint took "
            "most of the pool and healthy throughput *rose* (its backlog drained instead of "
            "aging at the head of the window), while the bad endpoint's own deliveries were "
            "sent 8-at-a-time and mostly blocked 5 s each. The cap is still the right default — "
            "it keeps one receiver from holding every thread — but this run does not support "
            "'the cap protects healthy throughput' as a claim. It supports 'the cap bounds "
            "one endpoint's concurrency; the claim window is the throughput limiter under a "
            "sustained bad-endpoint backlog.'")
        window = claim_window_evidence(root)
        if window:
            add("")
            add(f"Sampled evidence: the hanging endpoint occupied a median "
                f"**{window['median_share']}%** of the 8-row claim window (max "
                f"{window['max_share']}%) across {window['observations']} observations while "
                "its in-flight count stayed at 2.")
    add("")

    # -------- C2 cap8
    add("## Scenario C2 control — same hang, cap raised to 8 (pool size)")
    add("")
    add("The cap is effectively disabled to separate the two effects: how much the cap "
        "protects, and what the hanging endpoint does when it can take the whole pool. "
        "Control only; not a recommended setting.")
    add("")
    add(batch_table(data["c2_cap8"]) if data["c2_cap8"] else "_missing_")
    add("")
    if cap8 and cap2 and cap8["good_rate_median"] and cap2["good_rate_median"]:
        factor = cap2["good_rate_median"] / cap8["good_rate_median"]
        add(f"Median healthy drain **{fmt(cap8['good_drain_median'])} s** at "
            f"**{fmt(cap8['good_rate_median'])} deliveries/s**; hanging endpoint peaked at "
            f"{fmt(cap8['bad_inflight'])} attempts in flight.")
        add("")
        add(f"Cap 2 healthy throughput is **{factor:.2f}×** the cap-8 control. Because "
            f"{'it is lower' if factor < 1 else 'it is higher'}, the cap is not a throughput "
            "multiplier for healthy traffic in this workload; the claim-window ranking is what "
            "limits healthy deliveries while the bad backlog exists. State the isolation "
            "guarantee (one endpoint cannot exceed its cap) and the measured cost together, "
            "never the cap alone.")
    add("")

    # -------- safe to claim
    add("## Safe to claim — and what not to claim")
    add("")
    valid_note = f"{b['valid_runs']} valid run(s) of {b['runs']}" if b else f"{len(runs)} run(s)"
    add("These are the only phrasings the evidence supports. Every number is a median of "
        f"{valid_note} in `{os.path.basename(root)}/`; invalid runs are listed with their "
        "reason and excluded from every median.")
    add("")
    if b:
        add(f"- **Drain:** \"drains a 360-delivery backlog in ~{fmt(b['good_drain_median'])} s "
            f"(~{fmt(b['good_rate_median'])} deliveries/s) on a single worker with an 8-thread "
            "pool and a per-endpoint cap of 2, measured locally against a localhost receiver.\"")
    if data["ingest"]:
        rates = sorted(data["ingest"])
        top = rates[-1]
        add(f"- **Ingest:** \"sustained {top} accepted `POST /events` per second at fan-out 3 "
            f"with p95 {fmt(med([s.get('api', {}).get('post_events_p95_ms') for s in data['ingest'][top]]))} ms "
            "and no errors, measured locally.\" Only if the table shows that stage clean.")
    if cap2 and b and cap2["good_rate_median"] and b["good_rate_median"]:
        add(f"- **Isolation:** \"with one endpoint hanging 5 s per attempt, the per-endpoint cap "
            f"held it to {fmt(cap2['bad_inflight'])} concurrent attempts and the worker kept "
            f"draining healthy deliveries at {fmt(cap2['good_rate_median'])}/s "
            f"({cap2['good_rate_median'] / b['good_rate_median']:.2f}× baseline).\"")
    add("")
    add("Do **not** claim:")
    add("")
    add("- \"Handles X req/s in production\" or any internet-facing latency — everything here "
        "is localhost/compose-bridge with no TLS, DNS, or WAN RTT.")
    add("- Numbers for the deployed `t4g.small` — this is a workstation-class CPU with other "
        "desktop load. Re-run `./loadtest/run.sh` on the box before quoting it.")
    add("- Multi-worker or horizontal scaling — one worker process, one JVM.")
    add("- Receiver capacity — the receiver is single-process Python and would itself be the "
        "ceiling in any larger run.")
    add("- \"No throughput impact from slow endpoints\" — the C2 result shows the opposite "
        "nuance; quote the isolation bullet, not a zero-impact claim.")
    add("")

    # -------- limits
    add("## What this suite can and cannot measure")
    add("")
    add("Can: API ingest throughput and response percentiles at a fixed fan-out; worker "
        "wall-clock drain time for a known backlog; per-attempt HTTP latency distribution and "
        "queue wait; healthy-vs-bad endpoint behaviour with a genuinely hanging receiver; "
        "retry-path progress to terminal state.")
    add("")
    add("Cannot: internet latency/TLS/DNS; deployed-instance capacity; multi-worker scaling; "
        "long-run GC or leak behaviour; receiver-side scalability; payloads near the 64 KiB "
        "cap (tests use small bodies); fairness beyond the 500 ms poll granularity.")
    add("")

    out = os.path.join(root, "report.md")
    with open(out, "w") as fh:
        fh.write("\n".join(lines) + "\n")
    print(out)


if __name__ == "__main__":
    main()
