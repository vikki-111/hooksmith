#!/usr/bin/env bash
# One-time bootstrap for a fresh t4g.small running Ubuntu 24.04 arm64.
# Run as root: sudo ./provision.sh
#
# What it does:
#   1. installs Docker and the CloudWatch agent
#   2. creates /opt/hooksmith and a .env from SSM Parameter Store (never from the repo)
#   3. installs the nightly pg_dump timer to S3
#   4. installs the CloudWatch agent config
#
# It does NOT create AWS resources. The EIP, S3 bucket, SSM parameters and IAM instance
# profile are created with the AWS CLI or console first; see deploy/README.md.
set -euo pipefail

REPO_DIR=/opt/hooksmith
PARAM_PREFIX="${PARAM_PREFIX:-/hooksmith/prod}"

if [ "$(id -u)" -ne 0 ]; then
  echo "run as root" >&2
  exit 1
fi

echo "[provision] base packages"
apt-get update -y
apt-get install -y --no-install-recommends ca-certificates curl unzip jq postgresql-client awscli

echo "[provision] docker"
if ! command -v docker >/dev/null; then
  install -m 0755 -d /etc/apt/keyrings
  curl -fsSL https://download.docker.com/linux/ubuntu/gpg -o /etc/apt/keyrings/docker.asc
  chmod a+r /etc/apt/keyrings/docker.asc
  . /etc/os-release
  echo "deb [arch=$(dpkg --print-architecture) signed-by=/etc/apt/keyrings/docker.asc] \
https://download.docker.com/linux/ubuntu ${VERSION_CODENAME} stable" > /etc/apt/sources.list.d/docker.list
  apt-get update -y
  apt-get install -y docker-ce docker-ce-cli containerd.io docker-compose-plugin
fi
systemctl enable --now docker

echo "[provision] application directory"
mkdir -p "$REPO_DIR"/{logs,backups}
chmod 750 "$REPO_DIR"

# Secrets come from SSM, not the repository and not a checked-in .env.
if [ ! -f "$REPO_DIR/.env" ]; then
  echo "[provision] fetching secrets from SSM under ${PARAM_PREFIX}"
  DB_PASSWORD=$(aws ssm get-parameter --name "${PARAM_PREFIX}/db-password" \
    --with-decryption --query Parameter.Value --output text)
  SECRET_KEY=$(aws ssm get-parameter --name "${PARAM_PREFIX}/secret-key" \
    --with-decryption --query Parameter.Value --output text)

  umask 077
  cat > "$REPO_DIR/.env" <<EOF
HOOKSMITH_DB_PASSWORD=${DB_PASSWORD}
HOOKSMITH_SECRET_KEY=${SECRET_KEY}
TAG=latest
EOF
  chmod 600 "$REPO_DIR/.env"
else
  echo "[provision] .env already exists, leaving it alone"
fi

echo "[provision] cloudwatch agent"
if ! command -v amazon-cloudwatch-agent-ctl >/dev/null; then
  curl -fsSL "https://s3.amazonaws.com/amazoncloudwatch-agent/ubuntu/arm64/latest/amazon-cloudwatch-agent.deb" \
    -o /tmp/cw.deb
  dpkg -i /tmp/cw.deb
fi
install -m 644 "$(dirname "$0")/cloudwatch-agent.json" /opt/aws/amazon-cloudwatch-agent/etc/amazon-cloudwatch-agent.json
amazon-cloudwatch-agent-ctl -a fetch-config -m ec2 -s \
  -c file:/opt/aws/amazon-cloudwatch-agent/etc/amazon-cloudwatch-agent.json

echo "[provision] backup timer"
install -m 755 "$(dirname "$0")/backup.sh" /usr/local/bin/hooksmith-backup
install -m 644 "$(dirname "$0")/hooksmith-backup.service" /etc/systemd/system/hooksmith-backup.service
install -m 644 "$(dirname "$0")/hooksmith-backup.timer" /etc/systemd/system/hooksmith-backup.timer
systemctl daemon-reload
systemctl enable --now hooksmith-backup.timer

echo "[provision] done"
echo "Next: copy docker-compose.yml to ${REPO_DIR}, then run deploy/remote-deploy.sh"
