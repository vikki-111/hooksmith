# Hooksmith

A webhook delivery platform: clients register HTTP endpoints, ingest events, and Hooksmith
delivers signed, at-least-once HTTP callbacks with retry, backoff, and a dead-letter path.

Local only: no AWS, no queue broker, no auth. Postgres is both the store and the queue.
Milestone 2 adds replay, attempt history, per-endpoint isolation, and liveness reporting.

## The hard parts

- **At-least-once, explicitly.** A crash between "receiver returned 200" and "we recorded it"
  means the delivery is sent again. Event identity is stable across attempts so receivers can
  deduplicate.
- **Claiming is atomic.** One `UPDATE ... FROM (SELECT ... FOR UPDATE SKIP LOCKED)` both picks
  due rows and flips them to `sending`, returning the attempt number. Two workers cannot claim
  the same row.
- **Fencing token.** Outcome updates match on `status='sending' AND attempt_count = :attempt`,
  so a worker that stalled past its lease cannot overwrite the attempt that replaced it.
- **Leases, not hopes.** A row stuck in `sending` past 20 s is reclaimed: back to `pending` if
  attempts remain, `dead` if the budget is spent.
- **Byte-identical retries.** The envelope is serialized once at ingestion and stored as text.
  Every attempt sends those exact bytes; the signature is recomputed over them.

## Inspect and replay

```bash
curl -s localhost:8080/status | jq                  # is anything delivering?
curl -s localhost:8080/dead | jq                    # what needs attention
curl -s localhost:8080/deliveries/$ID/attempts | jq # why did it fail
curl -s -X POST localhost:8080/deliveries/$ID/replay # retry after fixing the receiver
```

`docs/RUNBOOK.md` covers worker-down, graveyard endpoints, rejected signatures, and the
database-unavailable story.

## Failure demos

```bash
python3 demo/failures.py kill-worker     # lease reclaims a killed worker mid-delivery
python3 demo/failures.py backlog         # events accepted while down, drained on return
python3 demo/failures.py dead-and-replay # dead -> fixed -> replayed -> delivered
python3 demo/failures.py status          # liveness reporting
```

## Run the demo

```bash
./scripts/demo.sh --assert          # builds and runs the real containers
./scripts/demo.sh --assert --local  # jars on the host, faster iteration
```

This starts Postgres, a receiver on `:9000`, the api on `:8080`, and the worker, then drives:

| Event | Endpoint | Status | Attempts |
|---|---|---|---|
| A | good | delivered | 1 |
| A | flaky | delivered | 3 |
| B | good | delivered | 1 |
| B | graveyard | dead | 5 |

Watch the retries live with `tail -f logs/worker.log`. Add `--keep` to leave services running.

## Tests

```bash
mvn verify
```

Unit tests cover signing, backoff bounds, and the secret cipher. Integration tests run against a
real Postgres in Testcontainers and cover the claim race, fencing, lease recovery, the retry
ladder, attempt history, replay, per-endpoint isolation, timeouts, connection failures, and a
receiver that verifies signatures independently.

## Receiver contract

Every attempt sends:

```
POST {your-url}
Content-Type: application/json
User-Agent: hooksmith/1.0
X-Hooksmith-Event-Id:   <uuid, stable across attempts>
X-Hooksmith-Delivery-Id:<uuid, stable per event+endpoint>
X-Hooksmith-Timestamp:  <epoch seconds, fresh per attempt>
X-Hooksmith-Signature:  v1=<hex hmac>
```

Signature is `HMAC-SHA256(secret, timestamp + "." + raw request body)`, lowercase hex.

To verify: reject timestamps outside 300 s, recompute the HMAC over the raw body, compare with
`v1=`, then deduplicate on the `id` inside the body (the headers are not signed).

## Layout

```
core/    signer, backoff, secret cipher, status enum, Flyway migration
api/     endpoint registration, ingestion, delivery status
worker/  claim loop, HTTP delivery, retry policy, lease reclaimer
demo/    independent Python receiver, demo driver, failure scenarios
deploy/  EC2 provisioning, backups, CloudWatch, remote deploy script
```

`Dockerfile` builds both services from one multi-stage recipe (`--build-arg MODULE=api|worker`).
`docker-compose.yml` runs all three containers. The deployed target is a single `t4g.small`;
see `deploy/README.md`.

## Deployment

`deploy/README.md` covers the live target: one `t4g.small` running the three containers behind
an Elastic IP, with images built in GitHub Actions and pulled on the box.

```bash
docker build --platform linux/arm64 --build-arg MODULE=api -t hooksmith-api .
```

## Stable sender IP

Customers allowlist the address that sends their webhooks, so the outbound IP is part of the
contract, not an infrastructure detail. The EC2 deployment attaches an Elastic IP for exactly
this reason: the worker always calls from one address. A deployment without a stable egress IP
breaks every customer who has an allowlist.

## Design

`SPEC.md` is the contract and the reasoning: delivery semantics, the claim protocol, the crash
window, retry numbers, and what is deliberately out of scope.
