#!/usr/bin/env bash
# Runs on the EC2 box. Pulls the requested image tag and restarts only what changed.
# Invoked by .github/workflows/deploy.yml over SSH; safe to run by hand.
set -euo pipefail

TAG="${1:-latest}"
cd /opt/hooksmith

echo "[deploy] pulling tag ${TAG}"
# The registry packages are public, so no docker login is needed on the box.
TAG="${TAG}" docker compose pull api worker

echo "[deploy] starting"
TAG="${TAG}" docker compose up -d --remove-orphans --wait --wait-timeout 180

echo "[deploy] containers"
docker compose ps

echo "[deploy] pruning old images"
docker image prune -f --filter "until=168h" >/dev/null

echo "[deploy] health"
curl -fsS http://localhost:8080/health
echo
