#!/usr/bin/env python3
"""Sampling mode for C2: watch queue progress while a bad endpoint lags.

Reads only from Postgres. Writes one JSONL sample per interval with:
  * delivered counts for the healthy endpoints and the bad endpoint
  * currently in-flight (status='sending') per group
  * max concurrent attempts observed so far per group (from delivery_attempts)

The group is defined by URL: endpoints whose URL contains BAD_MARK are "bad".
"""
import argparse
import json
import os
import subprocess
import sys
import time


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


def group_sql(tag, mark):
    return f"""
        SELECT
          count(*) FILTER (WHERE ep.url LIKE '%{mark}%' AND d.status = 'delivered') AS bad_done,
          count(*) FILTER (WHERE ep.url LIKE '%{mark}%' AND d.status = 'sending')   AS bad_inflight,
          count(*) FILTER (WHERE ep.url NOT LIKE '%{mark}%' AND d.status = 'delivered') AS good_done,
          count(*) FILTER (WHERE ep.url NOT LIKE '%{mark}%' AND d.status = 'sending')   AS good_inflight,
          count(*) FILTER (WHERE ep.url NOT LIKE '%{mark}%' AND d.status IN ('pending','sending')) AS good_left,
          count(*) FILTER (WHERE ep.url LIKE '%{mark}%' AND d.status IN ('pending','sending'))     AS bad_left,
          count(*) FILTER (WHERE ep.url LIKE '%{mark}%' AND d.status = 'pending') AS bad_pending
        FROM deliveries d
        JOIN endpoints ep ON ep.id = d.endpoint_id
        JOIN events e ON e.id = d.event_id
        WHERE e.type = '{tag}'
    """


def claim_window_sql(tag, mark, window):
    """What the claim query's LIMIT window would contain right now: the oldest due rows,
    exactly what it locks before applying the per-endpoint cap."""
    return f"""
        SELECT
          count(*) FILTER (WHERE ep.url LIKE '%{mark}%') AS bad_in_window,
          count(*) AS window_rows
        FROM (
          SELECT d.id, d.endpoint_id
          FROM deliveries d
          JOIN events e ON e.id = d.event_id
          WHERE e.type = '{tag}' AND d.status = 'pending' AND d.next_attempt_at <= now()
          ORDER BY d.next_attempt_at, d.id
          LIMIT {window}
        ) w
        JOIN deliveries d ON d.id = w.id
        JOIN endpoints ep ON ep.id = d.endpoint_id
    """


def max_overlap(tag, mark):
    """Max simultaneous attempts per group, from recorded attempt intervals."""
    rows = psql(f"""
        SELECT ep.url, extract(epoch FROM a.started_at),
               extract(epoch FROM a.finished_at)
        FROM delivery_attempts a
        JOIN deliveries d ON d.id = a.delivery_id
        JOIN endpoints ep ON ep.id = d.endpoint_id
        JOIN events e ON e.id = d.event_id
        WHERE e.type = '{tag}'
    """)
    groups = {"bad": [], "good": []}
    for url, start, finish in rows:
        g = "bad" if mark in url else "good"
        groups[g].append((float(start), float(finish)))
    result = {}
    for g, spans in groups.items():
        events = []
        for s, f in spans:
            events.append((s, 1))
            events.append((f, -1))
        events.sort()
        current = peak = 0
        for _, delta in events:
            current += delta
            peak = max(peak, current)
        result[g] = peak
    return result


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--tag", required=True)
    parser.add_argument("--bad-mark", required=True, help="substring identifying the bad endpoint URL")
    parser.add_argument("--seconds", type=int, default=90)
    parser.add_argument("--interval", type=float, default=2.0)
    parser.add_argument("--window", type=int, default=8, help="claim LIMIT (worker pool size)")
    parser.add_argument("--out", required=True)
    args = parser.parse_args()

    os.makedirs(os.path.dirname(args.out), exist_ok=True)
    start = time.time()
    samples = []
    with open(args.out, "w") as fh:
        while True:
            elapsed = round(time.time() - start, 1)
            row = psql(group_sql(args.tag, args.bad_mark))
            window_row = psql(claim_window_sql(args.tag, args.bad_mark, args.window))
            if row:
                vals = row[0]
                win = window_row[0] if window_row else ["0", "0"]
                sample = {
                    "elapsed_s": elapsed,
                    "bad_done": int(vals[0] or 0),
                    "bad_inflight": int(vals[1] or 0),
                    "good_done": int(vals[2] or 0),
                    "good_inflight": int(vals[3] or 0),
                    "good_left": int(vals[4] or 0),
                    "bad_left": int(vals[5] or 0),
                    "bad_pending": int(vals[6] or 0),
                    "claim_window_rows": int(win[1] or 0),
                    "claim_window_bad": int(win[0] or 0),
                }
                fh.write(json.dumps(sample) + "\n")
                fh.flush()
                samples.append(sample)
                # Stop when the healthy group is done. The bad group may keep retrying for
                # minutes (backoff ladder); its terminal state is measure.py's job, not ours.
                if sample["good_left"] == 0:
                    break
            if elapsed >= args.seconds:
                break  # hard cap; record whatever state exists
            time.sleep(args.interval)

    overlap = max_overlap(args.tag, args.bad_mark)
    summary = {
        "tag": args.tag,
        "bad_mark": args.bad_mark,
        "stopped_reason": ("healthy_drained" if samples and samples[-1]["good_left"] == 0
                           else "timeout"),
        "observation_seconds": samples[-1]["elapsed_s"] if samples else 0,
        "good_total": samples[-1]["good_done"] + samples[-1]["good_left"] if samples else 0,
        "bad_total": samples[-1]["bad_done"] + samples[-1]["bad_left"] if samples else 0,
        "good_done_final": samples[-1]["good_done"] if samples else 0,
        "bad_done_final": samples[-1]["bad_done"] if samples else 0,
        "good_done_at_30s": next((s["good_done"] for s in samples if s["elapsed_s"] >= 30), None),
        "good_done_at_60s": next((s["good_done"] for s in samples if s["elapsed_s"] >= 60), None),
        "good_done_at_90s": next((s["good_done"] for s in samples if s["elapsed_s"] >= 90), None),
        "max_inflight_bad": overlap["bad"],
        "max_inflight_good": overlap["good"],
        "samples": len(samples),
        "samples_detail": samples,
    }
    with open(args.out.replace(".jsonl", ".json"), "w") as fh:
        json.dump(summary, fh, indent=2)
    print(json.dumps(summary, indent=2))


if __name__ == "__main__":
    main()
