#!/usr/bin/env bash
# Nightly logical backup to S3. Installed as a systemd timer by provision.sh.
#
# A single EC2 box has no managed backups, so this is the only thing standing between a
# corrupted volume and every delivery record being gone. It is deliberately boring.
set -euo pipefail

BUCKET="${HOOKSMITH_BACKUP_BUCKET:?set HOOKSMITH_BACKUP_BUCKET}"
RETENTION_DAYS="${HOOKSMITH_BACKUP_RETENTION_DAYS:-14}"
STAMP="$(date -u +%Y%m%dT%H%M%SZ)"
FILE="/opt/hooksmith/backups/hooksmith-${STAMP}.sql.gz"

mkdir -p /opt/hooksmith/backups

docker compose -f /opt/hooksmith/docker-compose.yml exec -T postgres \
  pg_dump -U hooksmith -d hooksmith --no-owner --clean --if-exists \
  | gzip -9 > "$FILE"

aws s3 cp "$FILE" "s3://${BUCKET}/postgres/${STAMP}.sql.gz" --only-show-errors
rm -f "$FILE"

# Prune remote backups past the retention window.
cutoff="$(date -u -d "${RETENTION_DAYS} days ago" +%Y-%m-%d)"
aws s3 ls "s3://${BUCKET}/postgres/" | while read -r _ _ _ name; do
  [ -z "${name:-}" ] && continue
  day="${name%%T*}"
  if [[ "$day" < "$cutoff" ]]; then
    aws s3 rm "s3://${BUCKET}/postgres/${name}" --only-show-errors
  fi
done

echo "backup ${STAMP} complete"
