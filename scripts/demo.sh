#!/usr/bin/env bash
# Drives the acceptance demo against a real stack.
#
#   ./scripts/demo.sh --assert          containers (same artifacts as the EC2 deployment)
#   ./scripts/demo.sh --assert --local  JARs on the host (faster iteration)
#
# The container path builds the images locally and runs api, worker, and Postgres through
# docker compose, so the demo exercises exactly what deploy/ ships.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

ASSERT=""
KEEP=0
LOCAL=0
for arg in "$@"; do
  case "$arg" in
    --assert) ASSERT="--assert" ;;
    --keep) KEEP=1 ;;
    --local) LOCAL=1 ;;
  esac
done

# One key for the whole run: the api encrypts endpoint secrets and the worker must decrypt them.
export HOOKSMITH_SECRET_KEY="${HOOKSMITH_SECRET_KEY:-$(head -c 32 /dev/urandom | base64)}"
mkdir -p logs

cleanup() {
  if [ "$LOCAL" -eq 1 ] && [ "$KEEP" -eq 0 ]; then
    echo "[demo] stopping host services"
    [ -n "${API_PID:-}" ] && kill "$API_PID" 2>/dev/null || true
    [ -n "${WORKER_PID:-}" ] && kill "$WORKER_PID" 2>/dev/null || true
  fi
  [ -n "${RECEIVER_PID:-}" ] && kill "$RECEIVER_PID" 2>/dev/null || true

  if [ "$LOCAL" -eq 0 ] && [ "$KEEP" -eq 0 ]; then
    echo "[demo] stopping containers"
    docker compose down -v >/dev/null 2>&1 || true
  fi
  wait 2>/dev/null || true
}
trap cleanup EXIT

echo "[demo] resetting the database"
docker compose down -v >/dev/null 2>&1 || true

if [ "$LOCAL" -eq 1 ]; then
  echo "[demo] starting receiver on the host"
  python3 demo/receiver.py > logs/receiver.log 2>&1 &
  RECEIVER_PID=$!
  WORKER_RECEIVER="http://localhost:9000"

  echo "[demo] building jars"
  mvn -q -DskipTests package
  docker compose up -d --wait postgres

  echo "[demo] starting api and worker from jars"
  java -jar api/target/api-0.1.0-SNAPSHOT.jar > logs/api.log 2>&1 &
  API_PID=$!
  java -jar worker/target/worker-0.1.0-SNAPSHOT.jar > logs/worker.log 2>&1 &
  WORKER_PID=$!
else
  echo "[demo] building images and starting the stack"
  docker compose --profile demo up -d --build --wait --wait-timeout 240
  docker compose logs -f worker > logs/worker.log 2>&1 &
  echo "[demo] worker logs are also in logs/worker.log"
  # The worker resolves the receiver by compose service name, not localhost.
  WORKER_RECEIVER="http://demo-receiver:9000"
fi

HOOKSMITH_API=http://localhost:8080 \
HOOKSMITH_RECEIVER=http://localhost:9000 \
HOOKSMITH_WORKER_RECEIVER="$WORKER_RECEIVER" \
  python3 demo/demo.py $ASSERT
