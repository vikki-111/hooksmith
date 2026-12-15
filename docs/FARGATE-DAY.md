# Fargate day

A one-day exercise to build the AWS-native version of Hooksmith, verify it, and tear it down.
The purpose is learning, not production. The EC2 deployment in `deploy/README.md` is what stays
live.

**Time box:** one day. If it is not working by hour six, destroy everything and write down what
you learned. The teardown is the deliverable.

## Before spending anything

1. **Billing alarm at $5, $10, $25.** Screenshot it. Do this before creating any resource.
2. Confirm which plan the account is on. ECS is expected to need the Paid plan; check in the
   console rather than assuming.
3. Create a dedicated tag `project=hooksmith` and enable cost allocation.
4. Write the destroy script *first* (step 6).

## Target architecture

```
Internet
   │
API Gateway (HTTP API)  ── public ──►  api  (Fargate, 0.5 vCPU / 1 GB)
                                          │
                                          └──► RDS Postgres (db.t4g.micro, single-AZ)
                                          ▲
worker (Fargate, 0.5 vCPU / 1 GB) ────────┘
   └── needs egress to customer URLs ──► NAT Gateway  (or public subnet, cheaper, unstable IP)
```

Decisions to make on the day, and why they matter:

- **Queue: keep Postgres.** The claim query and lease already work; SQS would introduce a second
  retry owner that fights the lease. This is SCOPE R1/A4, and the answer is "Postgres stays the
  queue."
- **NAT or public subnet.** NAT (~$32/month) gives the worker a stable egress IP. Public subnet
  is cheaper and gives a random IP each restart, which breaks customer allowlists. For a
  one-day exercise, pick public and note the trade.
- **ALB or API Gateway.** API Gateway HTTP API is cheaper at zero volume and needs no ALB.
- **Images.** `build.yml` builds arm64 only. Fargate with Graviton (`ARM64` runtime platform) is
  cheaper and reuses the same images. If you pick x86, widen the build to multi-arch first.

## Steps

1. RDS `db.t4g.micro`, 20 GB, single-AZ, no multi-AZ, no performance insights.
2. Security groups: RDS accepts 5432 **only** from the two task security groups.
3. Secrets Manager: `db-password`, `secret-key`. Task definitions reference them via `secrets`,
   never plain environment variables for these two.
4. ECR is not needed: task definitions pull from ghcr.io. (If you'd rather use ECR, add a
   re-tag step; it costs ~$0.10/month for the images.)
5. Two task definitions, two services, `desiredCount: 1` each. Worker on the `ARM64` platform,
   no ingress.
6. API Gateway HTTP API with a `$default` route proxying to the api service (via its private IP
   or an internal ALB if you add one).

## Verification (the point of the day)

- `GET {api-gateway-url}/health` returns `up`.
- Register an endpoint pointing at a receiver you control, ingest an event, watch it deliver.
- `GET /status` reports a fresh heartbeat and a zero backlog.
- Kill the worker task; confirm a delivery stuck in `sending` is reclaimed by the lease and
  delivered after the replacement task starts. **This is the one behaviour that proves the
  design survives containers.**
- Check CloudWatch: logs from both tasks, and the memory metric below 85%.

## Teardown (do it the same day)

```bash
# deploy/destroy.sh — write this before step 1
aws ecs update-service --cluster hooksmith --service api --desired-count 0
aws ecs update-service --cluster hooksmith --service worker --desired-count 0
# then delete services, task definitions, RDS (skip final snapshot only for a throwaway),
# secrets, API Gateway, NAT gateway/EIP, security groups, and finally the log groups.
```

Then confirm in Billing that the day's spend is a few dollars and falling to zero.

## What to keep in the repo

- the Terraform or CLI scripts, so the exercise is reproducible
- the verification output (the reclaim demo is the interesting one)
- a short note on what cost what, and which decision you would change

## What not to do

- Do not leave RDS running "just in case". It is the most expensive idle resource here.
- Do not create a NAT gateway and forget it; it bills hourly.
- Do not point a real domain at this. It is torn down in hours.
