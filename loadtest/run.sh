#!/usr/bin/env bash
# Load-test suite for Hooksmith. Real Postgres, real api, real worker, real receiver.
#
#   ./loadtest/run.sh [--runs N] [--quick] [--no-reset]
#
# Each run executes:
#   A   ingest throughput   POST /events at 25..800 req/s, 30 s per stage (3 healthy endpoints)
#   B   delivery drain      120 events -> 360 deliveries, drain timed from Postgres
#   C1  failure path        same batch plus one connection-refused endpoint
#   C2  hanging endpoint    same batch plus one endpoint that sleeps 5 s per attempt
#   C2c cap-disabled control  C2 repeated with HOOKSMITH_PER_ENDPOINT_LIMIT=8
#
# Everything is containerized. The only host requirement is docker compose plus curl/jq/psql.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

# The deployed box keeps its real DB password in .env (written by provision.sh from SSM).
# Source it when present so the suite works there unchanged; local runs keep the default.
if [ -f "$ROOT/.env" ]; then
  set -a; . "$ROOT/.env"; set +a
fi

RUNS=3
QUICK=0
SKIP_STACK=0
SMOKE=0
INTO=""
RUN_NUMBER=""
ONLY=""
while [ $# -gt 0 ]; do
  case "$1" in
    --runs=*) RUNS="${1#*=}"; shift ;;
    --quick) QUICK=1; shift ;;
    --no-stack) SKIP_STACK=1; shift ;;
    --smoke) SMOKE=1; RUNS=1; QUICK=1; shift ;;
    --into=*) INTO="${1#*=}"; shift ;;
    --run-number=*) RUN_NUMBER="${1#*=}"; shift ;;
    --only=*) ONLY="${1#*=}"; shift ;;
    *) echo "unknown arg: $1 (use --runs=N, --quick, --no-stack, --smoke, --into=STAMP, --run-number=N, --only=LIST)" >&2; exit 2 ;;
  esac
done

if [ "$SMOKE" -eq 1 ]; then
  RATES="25"; DURATION="5s"; BATCH_COUNT=12; BATCH_VUS=4
elif [ "$QUICK" -eq 1 ]; then
  RATES="25 100 400"; DURATION="10s"; BATCH_COUNT=60; BATCH_VUS=8
else
  RATES="${LOADTEST_RATES:-25 50 100 200 400 800}"; DURATION="${LOADTEST_DURATION:-30s}"; BATCH_COUNT=120; BATCH_VUS=8
fi

API=http://localhost:8080
R_MAIN=http://localhost:9000      # demo-receiver admin + secrets
R_HANG_ADMIN=http://localhost:9001
R_HANG_URL=http://hang-receiver:9001   # worker-reachable name
WORKER_MAIN_URL=http://demo-receiver:9000
DB_URL_PSQL="postgresql://hooksmith:${HOOKSMITH_DB_PASSWORD:-hooksmith}@127.0.0.1:5432/hooksmith"
K6_IMAGE=grafana/k6:2.4.0
TAG_IMAGE="${LOADTEST_TAG:-loadtest}"

if [ -n "$INTO" ]; then
  STAMP="$INTO"
  OUT="loadtest/results/$STAMP"
  mkdir -p "$OUT"
  COMMANDS="$OUT/commands.txt"
  touch "$COMMANDS"
else
  STAMP="$(date -u +%Y%m%dT%H%M%SZ)"
  OUT="loadtest/results/$STAMP"
  mkdir -p "$OUT"
  COMMANDS="$OUT/commands.txt"
  : > "$COMMANDS"
fi

log() { echo "[loadtest] $*"; }
note() { echo "$*" | tee -a "$COMMANDS" >/dev/null; }

psql_q() { psql "$DB_URL_PSQL" -X -q -A -t -F' ' -c "$1"; }

# CLOCK_MONOTONIC stops while the machine sleeps; wall clock does not. A wall-minus-monotonic
# drift across a scenario means the host suspended mid-measurement, and the numbers are void.
mono_secs() { cut -d. -f1 /proc/uptime; }

mark_suspend() { # <measurement.json> <wall_delta_s> <mono_delta_s>
  local path="$1" wall="$2" mono="$3"
  [ -f "$path" ] || return 0
  python3 -c '
import json, sys
path, drift = sys.argv[1], int(sys.argv[2])
data = json.load(open(path))
data["suspend_detected"] = drift > 15
data["clock_drift_s"] = drift
json.dump(data, open(path, "w"), indent=2)
' "$path" $(( wall - mono ))
}

wait_api() {
  for _ in $(seq 1 120); do
    curl -fsS "$API/health" >/dev/null 2>&1 && return 0
    sleep 1
  done
  echo "api did not become healthy" >&2; exit 1
}

ensure_hang_receiver() {
  local net
  net="$(docker inspect hooksmith-api-1 --format '{{range $k,$v := .NetworkSettings.Networks}}{{$k}}{{end}}' 2>/dev/null || true)"
  [ -n "$net" ] || { echo "cannot find the compose network; is the stack up?" >&2; exit 1; }
  if ! docker ps --format '{{.Names}}' | grep -qx hang-receiver; then
    docker rm -f hang-receiver >/dev/null 2>&1 || true
    docker run -d --network "$net" --name hang-receiver \
      -p 127.0.0.1:9001:9001 -v "$ROOT/demo:/demo:ro" \
      -e HOOKSMITH_DEMO_PORT=9001 python:3.12-alpine python3 /demo/receiver.py >/dev/null
    for _ in $(seq 1 30); do
      curl -fsS "$R_HANG_ADMIN/_stats" >/dev/null 2>&1 && break
      sleep 0.5
    done
  fi
}

# Wait until the worker has nothing in flight, so a truncation cannot race a live send.
quiesce() {
  for _ in $(seq 1 60); do
    local inflight
    inflight="$(psql_q "SELECT count(*) FROM deliveries WHERE status='sending';")"
    [ "$inflight" = "0" ] && return 0
    sleep 0.5
  done
  log "warning: deliveries still sending after 30s; truncating anyway (stale outcomes are dropped)"
}

reset_queue() { # [fast]
  # Never TRUNCATE while a send can be mid-transaction: the AccessExclusiveLock deadlocks
  # against the worker's outcome write. A short lock_timeout plus retry makes the reset safe
  # even if a claim lands between the quiesce check and the truncate.
  quiesce
  local attempt
  for attempt in 1 2 3 4 5 6 7 8 9 10; do
    if psql "$DB_URL_PSQL" -q -v ON_ERROR_STOP=1 \
        -c "SET lock_timeout = '2s';" \
        -c "TRUNCATE delivery_attempts, deliveries, events, endpoints, worker_heartbeat RESTART IDENTITY CASCADE;" 2>/dev/null; then
      break
    fi
    log "truncate contended (attempt $attempt/10); waiting for the worker to settle"
    sleep 1
  done
  curl -fsS "$R_MAIN/_reset" >/dev/null || true
  curl -fsS "$R_HANG_ADMIN/_reset" >/dev/null || true
}

register_endpoint() { # <admin-base> <worker-url>
  local admin="$1" url="$2" path secret
  path="/${url##*/}"
  secret="$(curl -fsS -X POST "$API/endpoints" -H 'Content-Type: application/json' \
    -d "{\"url\":\"$url\"}" | jq -r '.secret')"
  if [ -n "$admin" ]; then
    curl -fsS -X POST "$admin/_secrets" -H 'Content-Type: application/json' \
      -d "{\"path\":\"$path\",\"secret\":\"$secret\"}" >/dev/null
  fi
}

register_healthy() { # <n> [prefix]
  local n="${1:-3}" prefix="${2:-h}" i
  for i in $(seq 1 "$n"); do
    register_endpoint "$R_MAIN" "$WORKER_MAIN_URL/$prefix$i"
  done
}

set_hang_delay() { # <ms>
  curl -fsS -X POST "$R_HANG_ADMIN/_mode" -H 'Content-Type: application/json' \
    -d "{\"path\":\"/hang\",\"status\":200,\"delay_ms\":${1:-5000}}" >/dev/null
}

set_worker_cap() { # <cap>
  log "recreating worker with HOOKSMITH_PER_ENDPOINT_LIMIT=$1"
  HOOKSMITH_PER_ENDPOINT_LIMIT="$1" TAG="$TAG_IMAGE" \
    docker compose --profile demo up -d --no-deps --force-recreate worker >/dev/null
  # Wait for a heartbeat newer than the recreate started, not just any row: the table keeps
  # the old worker's row, so a row count proves nothing.
  local since fresh
  since="$(date -u +%Y-%m-%dT%H:%M:%S)"
  for _ in $(seq 1 120); do
    fresh="$(psql_q "SELECT count(*) FROM worker_heartbeat WHERE heartbeat > '$since'::timestamptz;")"
    [ "$fresh" != "0" ] && return 0
    sleep 1
  done
  log "warning: worker heartbeat not refreshed after recreate"
}

k6_run() { # <script> <outdir> <env...>
  local script="$1" outdir="$2"; shift 2
  note "docker run --rm --network host -v \"\$PWD/loadtest:/lt:ro\" -v \"\$PWD/$outdir:/out\" $* $K6_IMAGE run --quiet /lt/k6/$script"
  chmod 0777 "$ROOT/$outdir"
  docker run --rm --network host --user "$(id -u):$(id -g)" \
    -v "$ROOT/loadtest:/lt:ro" -v "$ROOT/$outdir:/out" \
    -e BASE_URL="$API" \
    "$@" \
    "$K6_IMAGE" run --quiet "/lt/k6/$script"
}

record_cap() { # <measurement.json>
  # Stamp the worker's effective cap onto every batch measurement. Without this, a leaked
  # control value (e.g. 8 from the C2 control) silently changes what a later scenario measured.
  local path="$1" cap
  [ -f "$path" ] || return 0
  cap="$(docker exec hooksmith-worker-1 env | sed -n 's/^HOOKSMITH_PER_ENDPOINT_LIMIT=//p' | tr -d '\r')"
  python3 - "$path" "${cap:-unknown}" <<'PY'
import json, sys
path, cap = sys.argv[1], sys.argv[2]
data = json.load(open(path))
data["worker_cap"] = int(cap) if cap.isdigit() else None
json.dump(data, open(path, "w"), indent=2)
PY
}

wait_good_drained() { # <tag> <bad-mark-or-empty> <timeout-s>
  local tag="$1" mark="${2:-}" timeout="$3" start now left sql
  start=$(date +%s)
  while :; do
    if [ -n "$mark" ]; then
      sql="SELECT count(*) FROM deliveries d JOIN endpoints ep ON ep.id=d.endpoint_id JOIN events e ON e.id=d.event_id WHERE e.type='$tag' AND ep.url NOT LIKE '%$mark%' AND d.status IN ('pending','sending');"
    else
      sql="SELECT count(*) FROM deliveries d JOIN events e ON e.id=d.event_id WHERE e.type='$tag' AND d.status IN ('pending','sending');"
    fi
    left="$(psql_q "$sql")"
    [ "$left" = "0" ] && return 0
    now=$(date +%s)
    [ $((now - start)) -ge "$timeout" ] && { log "drain wait timed out with $left healthy rows left (tag=$tag)"; return 1; }
    sleep 1
  done
}

scenario_a() { # <run-dir>
  local dir="$1" rate
  for rate in $RATES; do
    reset_queue fast
    register_healthy 3 h
    log "A: ${rate} req/s for $DURATION"
    k6_run ingest.js "$dir" \
      -e RATE="$rate" -e DURATION="$DURATION" \
      -e RUN_TAG="lt.a.r${RUN_NO}.r${rate}" \
      -e SUMMARY_PATH="/out/a-${rate}-k6.json"
    python3 loadtest/measure.py --mode ingest --tag "lt.a.r${RUN_NO}.r${rate}" \
      --summary "$dir/a-${rate}-k6.json" --out "$dir/a-${rate}.json" >/dev/null
  done
  reset_queue fast
}

scenario_b() { # <run-dir>
  local dir="$1" tag="lt.b.r${RUN_NO}"
  reset_queue
  register_healthy 3 h
  log "B: $BATCH_COUNT events x 3 healthy endpoints"
  k6_run batch.js "$dir" \
    -e COUNT="$BATCH_COUNT" -e VUS="$BATCH_VUS" -e RUN_TAG="$tag" -e SUMMARY_PATH="/out/b-k6.json"
  wait_good_drained "$tag" "" 300 || true
  finish_batch "$tag" "$dir/b.json" "" 
}

scenario_b4() { # <run-dir> -- 4 healthy endpoints: the 8-slot pool ceiling without any bad endpoint
  local dir="$1" tag="lt.b4.r${RUN_NO}"
  reset_queue
  register_healthy 4 h
  log "B4: $BATCH_COUNT events x 4 healthy endpoints (pool-ceiling control)"
  k6_run batch.js "$dir" \
    -e COUNT="$BATCH_COUNT" -e VUS="$BATCH_VUS" -e RUN_TAG="$tag" -e SUMMARY_PATH="/out/b4-k6.json"
  wait_good_drained "$tag" "" 300 || true
  finish_batch "$tag" "$dir/b4.json" ""
}

scenario_c1() { # <run-dir>
  local dir="$1" tag="lt.c1.r${RUN_NO}"
  reset_queue
  register_healthy 3 h
  # Nothing listens on 9101 inside the compose network: connection refused.
  register_endpoint "" "http://demo-receiver:9101/dead"
  log "C1: $BATCH_COUNT events, 3 healthy + 1 connection-refused endpoint"
  k6_run batch.js "$dir" \
    -e COUNT="$BATCH_COUNT" -e VUS="$BATCH_VUS" -e RUN_TAG="$tag" -e SUMMARY_PATH="/out/c1-k6.json"
  wait_good_drained "$tag" "/dead" 120 || true
  finish_batch "$tag" "$dir/c1.json" "/dead"
}

scenario_c2() { # <run-dir> <label>
  local dir="$1" label="$2" tag="lt.c2.r${RUN_NO}" timeout=300
  reset_queue
  register_healthy 3 h
  register_endpoint "$R_HANG_ADMIN" "$R_HANG_URL/hang"
  set_hang_delay 5000
  log "C2[$label]: $BATCH_COUNT events, 3 healthy + 1 endpoint hanging 5s per attempt"
  k6_run batch.js "$dir" \
    -e COUNT="$BATCH_COUNT" -e VUS="$BATCH_VUS" -e RUN_TAG="$tag" -e SUMMARY_PATH="/out/c2-${label}-k6.json"
  python3 loadtest/sample.py --tag "$tag" --bad-mark "/hang" --seconds "$timeout" \
    --out "$dir/c2-${label}-samples.jsonl" >/dev/null || true
  finish_batch "$tag" "$dir/c2-${label}.json" "/hang"
}

finish_batch() { # <tag> <out.json> <bad-mark or "">
  # Measure, then stamp (a) the effective cap and (b) whether the host suspended during the
  # scenario. The drift check compares wall clock to CLOCK_MONOTONIC, which pauses in sleep.
  local tag="$1" out="$2" mark="${3:-}" args=() w0 m0
  [ -n "$mark" ] && args=(--bad-mark "$mark")
  w0=$(date +%s); m0=$(mono_secs)
  python3 loadtest/measure.py --mode batch --tag "$tag" "${args[@]}" --out "$out" >/dev/null
  mark_suspend "$out" $(( $(date +%s) - w0 )) $(( $(mono_secs) - m0 ))
  record_cap "$out"
}

# ---------------------------------------------------------------- environment
# A suspend mid-run corrupts drain timings (queue waits become hours). Block sleep for the
# duration when systemd-inhibit is available; otherwise warn loudly and continue.
INHIBIT_PID=""
if command -v systemd-inhibit >/dev/null 2>&1 && [ -z "${LOADTEST_NO_INHIBIT:-}" ]; then
  systemd-inhibit --what=sleep:idle:handle-lid-switch:handle-power-key \
    --why="hooksmith load test" --mode=block sleep infinity >/dev/null 2>&1 &
  INHIBIT_PID=$!
  log "sleep inhibited for the suite (pid $INHIBIT_PID)"
fi
cleanup_inhibit() { [ -n "$INHIBIT_PID" ] && kill "$INHIBIT_PID" 2>/dev/null || true; }
trap cleanup_inhibit EXIT

if [ "$SKIP_STACK" -eq 0 ]; then
  log "bringing the stack up (images tagged $TAG_IMAGE; HEAD jars were built into them)"
  TAG="$TAG_IMAGE" docker compose --profile demo up -d --wait --wait-timeout 300 \
    postgres api worker demo-receiver >/dev/null
fi
wait_api
ensure_hang_receiver

psql_q "SELECT 1" >/dev/null
if [ -z "$INTO" ]; then
log "recording environment"
{
  echo "stamp=$STAMP"
  echo "git_commit=$(git rev-parse HEAD)"
  echo "git_dirty=$(git status --porcelain | wc -l)"
  echo "cpu=$(lscpu | grep -m1 'Model name' | sed 's/.*: *//')"
  echo "cpus=$(nproc)"
  echo "mem_total=$(free -b | awk '/^Mem:/ {print $2}')"
  echo "kernel=$(uname -r)"
  echo "batch_events=$BATCH_COUNT"
  echo "api_image=$(docker inspect hooksmith-api-1 --format '{{.Config.Image}}')"
  echo "worker_image=$(docker inspect hooksmith-worker-1 --format '{{.Config.Image}}')"
  echo "worker_env=$(docker exec hooksmith-worker-1 env | grep '^HOOKSMITH_' \
    | grep -vE 'SECRET_KEY|PASSWORD' | sort | tr '\n' ' ')"
  docker image inspect "$(docker inspect hooksmith-api-1 --format '{{.Image}}')" --format 'api_image_created={{.Created}}'
  docker image inspect "$(docker inspect hooksmith-worker-1 --format '{{.Image}}')" --format 'worker_image_created={{.Created}}'
} > "$OUT/environment.txt"
cat "$OUT/environment.txt" >> "$COMMANDS"
fi

# Which scenarios to run. --only=a,b4 re-runs a subset into an existing stamp, for the case
# where one scenario was invalidated (e.g. the host suspended mid-run).
SCENARIOS=(a b b4 c1 c2_cap2 c2_cap8)
if [ -n "$ONLY" ]; then
  SCENARIOS=()
  for name in ${ONLY//,/ }; do SCENARIOS+=("$name"); done
fi

run_scenario() { # <name> <dir>
  case "$1" in
    a)       scenario_a "$2" ;;
    b)       scenario_b "$2" ;;
    b4)      scenario_b4 "$2" ;;
    c1)      scenario_c1 "$2" ;;
    c2_cap2) set_worker_cap 2; scenario_c2 "$2" "cap2" ;;
    c2_cap8) set_worker_cap 8; scenario_c2 "$2" "cap8" ;;
    *) echo "unknown scenario: $1" >&2; exit 2 ;;
  esac
}

RUN_NO="${RUN_NUMBER:-1}"
FIRST_RUN="$RUN_NO"
LAST_RUN=$(( FIRST_RUN + RUNS - 1 ))
while [ "$RUN_NO" -le "$LAST_RUN" ]; do
  dir="$OUT/run$RUN_NO"
  mkdir -p "$dir"
  log "=== run $RUN_NO (of $RUNS) ==="
  # The C2 control leaves the worker at cap 8. Restore the production cap before measuring
  # anything else, or the baseline scenarios silently run in the wrong configuration.
  if [ -z "$ONLY" ] || [[ ",$ONLY," == *",b,"* || ",$ONLY," == *",b4,"* || ",$ONLY," == *",c1,"* || ",$ONLY," == *",c2_cap2,"* ]]; then
    set_worker_cap 2
  fi
  for name in "${SCENARIOS[@]}"; do run_scenario "$name" "$dir"; done
  RUN_NO=$((RUN_NO+1))
done
set_worker_cap 2

python3 loadtest/report.py --dir "$OUT"
log "results written to $OUT"
log "open $OUT/report.md"
