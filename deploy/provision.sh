#!/usr/bin/env bash
# One-time bootstrap for a fresh t4g.small running Ubuntu 24.04 arm64.
# Run as root: sudo ./provision.sh
#
# Prerequisites created beforehand (see deploy/README.md):
#   - EC2 instance with an IAM instance profile that can read SSM and write the backup bucket
#   - SSM parameters /hooksmith/prod/db-password and /hooksmith/prod/secret-key
#   - S3 bucket for backups
set -euo pipefail

REPO_DIR=/opt/hooksmith
PARAM_PREFIX="${PARAM_PREFIX:-/hooksmith/prod}"

info() { printf '[provision] %s\n' "$*"; }
fail() { printf '[provision] ERROR: %s\n' "$*" >&2; exit 1; }

if [ "$(id -u)" -ne 0 ]; then
  fail "run as root (sudo ./provision.sh)"
fi

info "base packages"
apt-get update -y
apt-get install -y --no-install-recommends ca-certificates curl unzip jq postgresql-client

# AWS CLI v2 from the official installer. Ubuntu 24.04 does not package `awscli`, so the
# obvious `apt-get install awscli` fails and leaves a half-provisioned box.
if ! command -v aws >/dev/null; then
  info "installing AWS CLI v2"
  arch="$(dpkg --print-architecture)"
  curl -fsSL "https://awscli.amazonaws.com/awscli-exe-linux-${arch}.zip" -o /tmp/awscliv2.zip
  unzip -q /tmp/awscliv2.zip -d /tmp
  /tmp/aws/install
  rm -rf /tmp/aws /tmp/awscliv2.zip
fi

info "docker"
if ! command -v docker >/dev/null; then
  install -m 0755 -d /etc/apt/keyrings
  curl -fsSL https://download.docker.com/linux/ubuntu/gpg -o /etc/apt/keyrings/docker.asc
  chmod a+r /etc/apt/keyrings/docker.asc
  . /etc/os-release
  printf 'deb [arch=%s signed-by=/etc/apt/keyrings/docker.asc] https://download.docker.com/linux/ubuntu %s stable\n' \
    "$(dpkg --print-architecture)" "${VERSION_CODENAME}" > /etc/apt/sources.list.d/docker.list
  apt-get update -y
  apt-get install -y docker-ce docker-ce-cli containerd.io docker-compose-plugin
fi
systemctl enable --now docker

info "application directory"
mkdir -p "$REPO_DIR"/{logs,backups}
chmod 750 "$REPO_DIR"

# Secrets come from SSM. Never from the repo, never from a checked-in .env.
if [ ! -f "$REPO_DIR/.env" ]; then
  info "fetching secrets from SSM under ${PARAM_PREFIX}"

  if ! DB_PASSWORD=$(aws ssm get-parameter --name "${PARAM_PREFIX}/db-password" \
        --with-decryption --query Parameter.Value --output text 2>/dev/null); then
    fail "cannot read ${PARAM_PREFIX}/db-password; check the parameter name and the instance profile"
  fi
  if ! SECRET_KEY=$(aws ssm get-parameter --name "${PARAM_PREFIX}/secret-key" \
        --with-decryption --query Parameter.Value --output text 2>/dev/null); then
    fail "cannot read ${PARAM_PREFIX}/secret-key; check the parameter name and the instance profile"
  fi

  if [ -z "$DB_PASSWORD" ] || [ -z "$SECRET_KEY" ]; then
    fail "SSM parameters resolved to empty values"
  fi

  # The AES key must decode to exactly 32 bytes. Catching that here beats starting the worker
  # and watching every decrypt fail.
  if ! printf '%s' "$SECRET_KEY" | base64 -d 2>/dev/null | wc -c | grep -qx 32; then
    fail "secret-key must be base64 for exactly 32 bytes (openssl rand -base64 32)"
  fi

  umask 077
  cat > "$REPO_DIR/.env" <<EOF
HOOKSMITH_DB_PASSWORD=${DB_PASSWORD}
HOOKSMITH_SECRET_KEY=${SECRET_KEY}
TAG=latest
EOF
  chmod 600 "$REPO_DIR/.env"
  info "wrote ${REPO_DIR}/.env"
else
  info ".env already exists, leaving it alone"
fi

info "cloudwatch agent"
if ! command -v amazon-cloudwatch-agent-ctl >/dev/null; then
  arch="$(dpkg --print-architecture)"
  curl -fsSL "https://s3.amazonaws.com/amazoncloudwatch-agent/ubuntu/${arch}/latest/amazon-cloudwatch-agent.deb" \
    -o /tmp/cw.deb
  dpkg -i /tmp/cw.deb
  rm -f /tmp/cw.deb
fi

install -m 644 "$(dirname "$0")/cloudwatch-agent.json" \
  /opt/aws/amazon-cloudwatch-agent/etc/amazon-cloudwatch-agent.json
amazon-cloudwatch-agent-ctl -a fetch-config -m ec2 -s \
  -c file:/opt/aws/amazon-cloudwatch-agent/etc/amazon-cloudwatch-agent.json

info "backup timer"
install -m 755 "$(dirname "$0")/backup.sh" /usr/local/bin/hooksmith-backup
install -m 644 "$(dirname "$0")/hooksmith-backup.service" /etc/systemd/system/hooksmith-backup.service
install -m 644 "$(dirname "$0")/hooksmith-backup.timer" /etc/systemd/system/hooksmith-backup.timer
systemctl daemon-reload
systemctl enable --now hooksmith-backup.timer

info "done"
cat <<EOF

Next:
  1. copy docker-compose.yml to ${REPO_DIR} (or clone the repo there)
  2. set HOOKSMITH_BACKUP_BUCKET in /etc/systemd/system/hooksmith-backup.service
  3. run deploy/remote-deploy.sh latest
EOF
