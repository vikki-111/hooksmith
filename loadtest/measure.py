#!/usr/bin/env python3
"""Post-run measurement straight from Postgres.

Reads only. Everything it reports is computed from rows this run produced.

Modes:
  ingest  --tag T --summary k6.json
          events accepted, fan-out check, API latency/throughput from the k6 summary.
  batch   --tag T [--bad-mark M]
          delivery-engine numbers for a fan-out batch:
            * drain window from the last accepted event (DB clock) to last terminal row
            * per-attempt duration_ms percentiles (worker-side HTTP time)
            * queue wait before the first attempt
            * max concurrent attempts per group, from attempt intervals
            * good deliveries done by +30/60/90 s, for scenarios that never fully drain
          With --bad-mark, endpoints whose URL contains M are the "bad" group.
"""
import argparse
import json
import os
import subprocess
from datetime import datetime, timezone


def psql(sql):
    url = os.environ.get(
        "HOOKSMITH_DB_URL_PSQL",
        "postgresql://hooksmith:hooksmith@127.0.0.1:5432/hooksmith",
    )
    out = subprocess.run(
        ["psql", url, "-X", "-q", "-A", "-t", "-F", "\t", "-c", sql],
        capture_output=True, text=True, check=False,
    )
    if out.returncode != 0:
        raise SystemExit(f"psql failed: {out.stderr.strip()}")
    return [line.split("\t") for line in out.stdout.splitlines() if line]


def one(sql):
    rows = psql(sql)
    return rows[0] if rows else None


def pct(values):
    if not values:
        return None
    values = sorted(values)

    def p(q):
        # Nearest-rank; same shape as k6's percentiles without interpolation.
        idx = min(len(values) - 1, max(0, int(round(q * (len(values) - 1) + 0.5)) - 1))
        return values[idx]

    return {
        "count": len(values),
        "p50": p(0.50),
        "p95": p(0.95),
        "p99": p(0.99),
        "max": values[-1],
        "mean": round(sum(values) / len(values), 1),
    }


def epoch_col(sql_expr):
    return sql_expr


def group_clause(mark, negate=False):
    if not mark:
        return "TRUE" if not negate else "FALSE"
    op = "NOT LIKE" if negate else "LIKE"
    return f"ep.url {op} '%{mark}%'"


def sweep_max_overlap(rows):
    """rows: (group, start_epoch, finish_epoch). Returns {group: max concurrent}."""
    by_group = {}
    for group, start, finish in rows:
        by_group.setdefault(group, []).append((float(start), float(finish)))
    peaks = {}
    for group, spans in by_group.items():
        events = []
        for start, finish in spans:
            events.append((start, 1))
            events.append((finish if finish >= start else start, -1))
        events.sort()
        current = peak = 0
        for _, delta in events:
            current += delta
            peak = max(peak, current)
        peaks[group] = peak
    return peaks


def measure_batch(tag, bad_mark):
    good = group_clause(bad_mark, negate=True) if bad_mark else "TRUE"
    bad = group_clause(bad_mark) if bad_mark else "FALSE"

    window = one(f"""
        SELECT to_char(max(created_at) AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.US"Z"')
        FROM events WHERE type = '{tag}'
    """)
    if not window or window[0] in (None, ""):
        return {"error": f"no events for tag {tag}"}
    window_start = datetime.fromisoformat(window[0].replace("Z", "+00:00")).timestamp()

    counts = one(f"""
        SELECT
          count(*) FILTER (WHERE {good}) AS good_total,
          count(*) FILTER (WHERE {good} AND d.status = 'delivered') AS good_delivered,
          count(*) FILTER (WHERE {good} AND d.status = 'dead') AS good_dead,
          count(*) FILTER (WHERE {good} AND d.status IN ('pending','sending')) AS good_unfinished,
          count(*) FILTER (WHERE {bad}) AS bad_total,
          count(*) FILTER (WHERE {bad} AND d.status = 'delivered') AS bad_delivered,
          count(*) FILTER (WHERE {bad} AND d.status = 'dead') AS bad_dead,
          count(*) FILTER (WHERE {bad} AND d.status IN ('pending','sending')) AS bad_unfinished,
          count(DISTINCT d.event_id) AS events
        FROM deliveries d
        JOIN endpoints ep ON ep.id = d.endpoint_id
        JOIN events e ON e.id = d.event_id
        WHERE e.type = '{tag}'
    """)
    (good_total, good_delivered, good_dead, good_unfinished,
     bad_total, bad_delivered, bad_dead, bad_unfinished, events) = (int(x) for x in counts)

    good_drain = None
    good_rate = None
    if good_delivered and good_unfinished == 0 and good_dead == 0:
        end = one(f"""
            SELECT to_char(max(d.delivered_at) AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.US"Z"')
            FROM deliveries d JOIN endpoints ep ON ep.id = d.endpoint_id
            JOIN events e ON e.id = d.event_id
            WHERE e.type = '{tag}' AND {good} AND d.status = 'delivered'
        """)
        if end and end[0] not in (None, ""):
            end_epoch = datetime.fromisoformat(end[0].replace("Z", "+00:00")).timestamp()
            good_drain = round(end_epoch - window_start, 3)
            if good_drain > 0:
                good_rate = round(good_delivered / good_drain, 2)

    done_at = {}
    for horizon in (30, 60, 90):
        row = one(f"""
            SELECT count(*)
            FROM deliveries d JOIN endpoints ep ON ep.id = d.endpoint_id
            JOIN events e ON e.id = d.event_id
            WHERE e.type = '{tag}' AND {good} AND d.status = 'delivered'
              AND d.delivered_at <= to_timestamp({window_start} + {horizon})
        """)
        done_at[f"good_done_at_{horizon}s"] = int(row[0]) if row else None

    durations_good = [float(r[0]) for r in psql(f"""
        SELECT a.duration_ms FROM delivery_attempts a
        JOIN deliveries d ON d.id = a.delivery_id
        JOIN endpoints ep ON ep.id = d.endpoint_id
        JOIN events e ON e.id = d.event_id
        WHERE e.type = '{tag}' AND {good}
    """)]
    durations_bad = [float(r[0]) for r in psql(f"""
        SELECT a.duration_ms FROM delivery_attempts a
        JOIN deliveries d ON d.id = a.delivery_id
        JOIN endpoints ep ON ep.id = d.endpoint_id
        JOIN events e ON e.id = d.event_id
        WHERE e.type = '{tag}' AND {bad}
    """)]

    bad_errors = {}
    if bad_mark:
        for err, n in psql(f"""
            SELECT coalesce(a.error, 'none'), count(*) FROM delivery_attempts a
            JOIN deliveries d ON d.id = a.delivery_id
            JOIN endpoints ep ON ep.id = d.endpoint_id
            JOIN events e ON e.id = d.event_id
            WHERE e.type = '{tag}' AND {bad}
            GROUP BY 1 ORDER BY 2 DESC LIMIT 5
        """):
            bad_errors[err[:80]] = int(n)

    queue_wait = [float(r[0]) for r in psql(f"""
        SELECT extract(epoch FROM (min(a.started_at) - d.created_at)) * 1000
        FROM deliveries d
        JOIN endpoints ep ON ep.id = d.endpoint_id
        JOIN events e ON e.id = d.event_id
        LEFT JOIN delivery_attempts a ON a.delivery_id = d.id
        WHERE e.type = '{tag}' AND {good}
        GROUP BY d.id, d.created_at
        HAVING min(a.started_at) IS NOT NULL
    """)]

    overlap_rows = psql(f"""
        SELECT CASE WHEN {bad} THEN 'bad' ELSE 'good' END,
               extract(epoch FROM a.started_at),
               extract(epoch FROM a.finished_at)
        FROM delivery_attempts a
        JOIN deliveries d ON d.id = a.delivery_id
        JOIN endpoints ep ON ep.id = d.endpoint_id
        JOIN events e ON e.id = d.event_id
        WHERE e.type = '{tag}'
    """)
    overlap = sweep_max_overlap([(g, s, f if f not in (None, "") else s) for g, s, f in overlap_rows])

    # Corruption check: a suspend or stall shows up as a delivery that starts or finishes long
    # after the batch should have drained, or as rows the worker never attempted. Such a run is
    # still recorded but flagged, and report.py excludes flagged runs from medians.
    flagged_reasons = []
    if good_unfinished > 0 and good_delivered < good_total:
        flagged_reasons.append(f"{good_unfinished} healthy deliveries never completed")
    max_queue = max(queue_wait) if queue_wait else 0
    if max_queue > 120_000:
        flagged_reasons.append(f"queue wait {max_queue/1000:.0f}s exceeds any plausible drain "
                               "(suspend or clock jump during the run)")

    return {
        "events": events,
        "window_start_epoch": round(window_start, 3),
        "valid": not flagged_reasons,
        "invalid_reasons": flagged_reasons,
        "good": {
            "total": good_total,
            "delivered": good_delivered,
            "dead": good_dead,
            "unfinished": good_unfinished,
            "drain_seconds_after_last_accept": good_drain,
            "deliveries_per_second": good_rate,
            **done_at,
            "attempt_duration_ms": pct(durations_good),
            "queue_wait_ms_before_first_attempt": pct(queue_wait),
            "max_concurrent_attempts": overlap.get("good"),
        },
        "bad": {
            "total": bad_total,
            "delivered": bad_delivered,
            "dead": bad_dead,
            "unfinished": bad_unfinished,
            "attempt_duration_ms": pct(durations_bad),
            "max_concurrent_attempts": overlap.get("bad"),
            "errors": bad_errors,
        } if bad_mark else None,
    }


def measure_ingest(tag, summary_path):
    events_row = one(f"""
        SELECT count(DISTINCT e.id), count(DISTINCT d.event_id),
               count(d.id)
        FROM events e LEFT JOIN deliveries d ON d.event_id = e.id
        WHERE e.type = '{tag}'
    """)
    events = int(events_row[0]) if events_row else 0
    deliveries = int(events_row[2]) if events_row else 0
    result = {
        "events": events,
        "deliveries": deliveries,
        "fanout_per_event": round(deliveries / events, 2) if events else None,
        "api": {},
    }
    if summary_path and os.path.exists(summary_path):
        summary = json.load(open(summary_path))
        metrics = summary.get("metrics", {})
        got = lambda k: (metrics.get(k) or {}).get("values", {})
        sub = got("http_req_duration{name:POST /events}") or got("http_req_duration")
        http_reqs = int(got("http_reqs").get("count", 0) or 0)
        run_ms = float(summary.get("state", {}).get("testRunDurationMs", 0) or 0)
        result["api"] = {
            "http_reqs": http_reqs,
            "run_seconds": round(run_ms / 1000.0, 3),
            "achieved_rps": round(http_reqs / (run_ms / 1000.0), 2) if run_ms > 0 else None,
            "post_events_p50_ms": sub.get("p(50)") if sub.get("p(50)") is not None else sub.get("med"),
            "post_events_p95_ms": sub.get("p(95)"),
            "post_events_p99_ms": sub.get("p(99)"),
            "failed_rate": got("http_req_failed").get("rate"),
            "dropped_iterations": int(got("dropped_iterations").get("count", 0) or 0),
        }
    return result


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--tag", required=True)
    parser.add_argument("--mode", choices=["batch", "ingest"], required=True)
    parser.add_argument("--bad-mark", default=None)
    parser.add_argument("--summary", default=None)
    parser.add_argument("--out", required=True)
    args = parser.parse_args()

    data = (measure_batch(args.tag, args.bad_mark) if args.mode == "batch"
            else measure_ingest(args.tag, args.summary))

    os.makedirs(os.path.dirname(args.out), exist_ok=True)
    with open(args.out, "w") as fh:
        json.dump({"tag": args.tag, "mode": args.mode, "bad_mark": args.bad_mark,
                   "measurement": data}, fh, indent=2)
    print(json.dumps(data, indent=2))


if __name__ == "__main__":
    main()
