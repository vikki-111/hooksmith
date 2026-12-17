# Deploying Hooksmith to a single EC2 instance

One `t4g.small` (Graviton, 2 GB) runs Postgres, the api, and the worker as three containers.
Postgres remains the queue. This is the deployment that stays live; the Fargate exercise in
`docs/FARGATE-DAY.md` is a learning exercise only.

## Why this shape

- **The EIP is a product feature.** Customers allowlist the sender IP. A stable Elastic IP means
  the platform's outbound address never changes, which a load-balanced Fargate setup would not
  give without a NAT gateway.
- **One box, honest about it.** At-least-once delivery holds while the instance is up. The claim
  and lease logic is unchanged; the failure granularity is now the instance, not the process.
- **Cheap.** ~$18/month of AWS credits: t4g.small (~$12.26), 30 GB gp3 (~$2.40), EIP (~$3.65).

## Prerequisites

Create these once, with the AWS CLI or console (they are not created by `provision.sh`):

| Resource | Value |
|---|---|
| EC2 instance | Ubuntu 24.04, arm64, `t4g.small`, 30 GB gp3 |
| Elastic IP | associated with the instance |
| Security group | inbound 22 from your IP, 80/443 from `0.0.0.0/0` (or only your IP) |
| IAM instance profile | `CloudWatchAgentServerPolicy`, `AmazonSSMReadOnlyAccess`, S3 write on the backup bucket |
| SSM parameters | `/hooksmith/prod/db-password` (SecureString), `/hooksmith/prod/secret-key` (SecureString) |
| S3 bucket | `hooksmith-backups-<unique>` with a lifecycle expiry as a second line of defence |

Generate the AES key once, then store it:

```bash
openssl rand -base64 32 | tr -d '\n'   # paste into /hooksmith/prod/secret-key
openssl rand -hex 24                    # paste into /hooksmith/prod/db-password
```

The key must stay the same for the instance's lifetime. Changing it makes every stored endpoint
secret undecryptable, and those endpoints must be re-registered.

## First deploy

```bash
# on the instance
sudo apt-get install -y git
sudo git clone https://github.com/vikki-111/hooksmith.git /opt/hooksmith
cd /opt/hooksmith
sudo ./deploy/provision.sh
sudo cp docker-compose.yml /opt/hooksmith/
```

`provision.sh` installs Docker and the CloudWatch agent, writes `/opt/hooksmith/.env` from SSM
(mode 600), and installs the nightly backup timer.

Then deploy images. The registry packages are public, so the box needs no registry credentials:

```bash
cd /opt/hooksmith
TAG=latest sudo -E docker compose pull api worker
TAG=latest sudo -E docker compose up -d --wait
curl -s localhost:8080/health
```

## GitHub Actions

`.github/workflows/build.yml` runs on every push: `mvn verify`, then builds arm64 images and
pushes `ghcr.io/<owner>/hooksmith-{api,worker}` tagged `latest`, `sha-<short>`, and `vX.Y.Z`.

`.github/workflows/deploy.yml` deploys on a `v*` tag or manual dispatch.

Repository secrets:

| Secret | Value |
|---|---|
| `DEPLOY_HOST` | the Elastic IP |
| `DEPLOY_USER` | `ubuntu` |
| `DEPLOY_SSH_KEY` | private key for that user |
| `DEPLOY_HOST_KEY` | output of `ssh-keyscan <eip>` |

Make the two ghcr packages **public** (GitHub → your profile → Packages → the package →
Package settings → Change visibility → Public). This is the step most likely to be missed.

If the packages stay private, `docker compose pull` on the box fails with
`denied: denied` or `unauthorized`, which looks like a registry outage. The fix is either
making them public, or adding a classic PAT with `read:packages` on the box:

```bash
echo "$GHCR_TOKEN" | docker login ghcr.io -u vikki-111 --password-stdin
```

A public package plus no login on the server is the simplest thing that works, and this repo is
already public.

Deploy is `docker compose pull && docker compose up -d`. Nothing is copied over SSH except the
command.

## Rollback

Images are tagged with the commit sha. Redeploy any previous sha:

```bash
ssh ubuntu@<eip> "cd /opt/hooksmith && ./deploy/remote-deploy.sh <older-sha>"
```

Migrations are forward-only. Flyway runs at startup and refuses to start if the schema does not
match, which is the correct failure: do not edit `flyway_schema_history` to force it.

## Backups

`hooksmith-backup.timer` runs `pg_dump | gzip | aws s3 cp` nightly at 03:15 UTC and prunes
backups older than `HOOKSMITH_BACKUP_RETENTION_DAYS` (default 14). Set the bucket in
`/etc/systemd/system/hooksmith-backup.service`.

Restore:

```bash
aws s3 cp s3://<bucket>/postgres/<stamp>.sql.gz .
gunzip -c <stamp>.sql.gz | docker compose exec -T postgres psql -U hooksmith -d hooksmith
```

Verify the restore path once. A backup that has never been restored is a hypothesis.

## Operations

- **Liveness:** `curl -s localhost:8080/status | jq` — `degraded` means nothing is delivering.
- **Logs:** `docker compose logs -f worker`, mirrored to CloudWatch under `/hooksmith/worker`.
- **Alarms to create:** instance status check failed; `mem_used_percent > 85`; `disk_used_percent
  > 80`; a CloudWatch Logs metric filter on `"attempts exhausted"` above a threshold.
- **Restart safety:** every service has `restart: unless-stopped`, and Docker is enabled at boot.

`docs/RUNBOOK.md` is the incident guide; it applies unchanged.

## Memory budget

The box has 2 GB and the three services share it. The heap caps are set in the compose file rather than in a deploy script, so the budget is visible where the containers are defined:

| Service | `-Xmx` | Notes |
|---|---|---|
| api | 512m | Tomcat + Flyway at startup |
| worker | 384m | 8 delivery threads, mostly I/O |
| postgres | ~500m | `shared_buffers=256MB`, 60 connections, no JIT |

If `mem_used_percent` sits near 85%, the first lever is the worker pool (`HOOKSMITH_WORKER_POOL`), not the heap: the worker is I/O-bound, and fewer threads costs throughput you do not need.

## The lease and slow receivers

The worker refuses to start if `HOOKSMITH_LEASE_MS` is below the connect plus request timeout. This was found while building the containerized failure demo: a 5 s receiver against a 4 s lease caused a *healthy* retry to be reclaimed mid-call and the delivery to be marked dead for being slow.

Do not shorten the lease to make a demo move faster. Shorten the receiver delay instead, or raise the request timeout deliberately and keep the lease above it.

## Free-tier reality

The Free plan gives up to $200 of credits and **the account closes after 6 months**. A project
meant to stay live needs the Paid plan, which bills after credits run out.

The intended lifecycle: run it during application season and whenever an interviewer might look,
then snapshot and terminate. A stopped instance still bills EBS and the EIP (~$6/month), so a
long pause means terminate, not stop. Keep the repo, the Runbook, and a demo recording as the
permanent evidence.

Teardown checklist:

1. `docker compose down` (leaves the volume; that is intentional until the backup is verified)
2. confirm the final backup exists in S3
3. terminate the instance (EBS goes with it)
4. release the Elastic IP
5. delete the S3 bucket only if the backups are archived elsewhere

## Load testing on the box

`loadtest/` runs unchanged on the instance: it is containerized, reads `.env` for the DB
password, and needs the same host tools provision.sh already installs (`psql`, `curl`, `jq`).

Rates are overridable, so the 2 GB box can run a ladder it survives rather than one sized for a
desktop:

```bash
cd /opt/hooksmith
sudo LOADTEST_RATES="10 20 40 80" LOADTEST_DURATION=20s ./loadtest/run.sh --no-stack
```

Notes for a box run:

- Use `--no-stack`: the deployed stack is already up, and recreating it mid-suite would restart
  the worker under measurement.
- Expect **lower** numbers than the workstation report: 2 vCPU vs 12 threads, and the api,
  worker, Postgres, and receivers all share 2 GB. The heap caps are 512m/384m; if
  `mem_used_percent` climbs, the worker is the first thing to squeeze.
- The suite recreates the worker to flip `HOOKSMITH_PER_ENDPOINT_LIMIT` for the C2 control and
  restores it to 2 at the end. Do not run it while customers depend on delivery.
- The C2 scenario takes ~5 minutes per run (289 s drain at cap 2); use `--only=b` for a quick
  delivery-rate check without the hang scenarios.
- Quote box numbers separately from workstation numbers; the report's `environment.txt` records
  which machine produced them.

The committed workstation report (`loadtest/results/`) is evidence for the *worker design*, not
a capacity claim for `t4g.small`. A t4g number needs its own run and its own report.
