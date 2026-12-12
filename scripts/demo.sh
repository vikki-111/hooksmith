#!/usr/bin/env bash
# Brings up Postgres, the receiver, the api, and the worker, then drives the demo.
# Usage: ./scripts/demo.sh [--assert] [--keep]
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

ASSERT=""
KEEP=0
for arg in "$@"; do
  case "$arg" in
    --assert) ASSERT="--assert" ;;
    --keep) KEEP=1 ;;
  esac
done

# A fixed development key. Not a secret; the API refuses to start without one.
export HOOKSMITH_SECRET_KEY="${HOOKSMITH_SECRET_KEY:-$(head -c 32 /dev/urandom | base64)}"
export HOOKSMITH_DEMO_SECRET="${HOOKSMITH_DEMO_SECRET:-whsec_demo_secret}"
mkdir -p logs

cleanup() {
  if [ "$KEEP" -eq 0 ]; then
    echo "[demo] stopping services"
    [ -n "${API_PID:-}" ] && kill "$API_PID" 2>/dev/null || true
    [ -n "${WORKER_PID:-}" ] && kill "$WORKER_PID" 2>/dev/null || true
    [ -n "${RECEIVER_PID:-}" ] && kill "$RECEIVER_PID" 2>/dev/null || true
    wait 2>/dev/null || true
  else
    echo "[demo] --keep set; services still running"
    echo "  api      pid ${API_PID:-?}  http://localhost:8080"
    echo "  worker   pid ${WORKER_PID:-?}  logs/worker.log"
    echo "  receiver pid ${RECEIVER_PID:-?}  http://localhost:9000"
  fi
}
trap cleanup EXIT

echo "[demo] starting Postgres"
docker compose up -d --wait

echo "[demo] building"
mvn -q -DskipTests package

echo "[demo] starting receiver"
HOOKSMITH_DEMO_SECRET="$HOOKSMITH_DEMO_SECRET" python3 demo/receiver.py > logs/receiver.log 2>&1 &
RECEIVER_PID=$!

echo "[demo] starting api"
java -jar api/target/api-0.1.0-SNAPSHOT.jar > logs/api.log 2>&1 &
API_PID=$!

echo "[demo] starting worker"
java -jar worker/target/worker-0.1.0-SNAPSHOT.jar > logs/worker.log 2>&1 &
WORKER_PID=$!

HOOKSMITH_API=http://localhost:8080 \
HOOKSMITH_RECEIVER=http://localhost:9000 \
  python3 demo/demo.py $ASSERT
