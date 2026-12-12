# Hooksmith

A webhook delivery platform: clients register HTTP endpoints, ingest events, and Hooksmith
delivers signed, at-least-once HTTP callbacks with retry, backoff, and a dead-letter path.

Milestone 1 is local only. No AWS, no queue, no auth. Postgres is both the store and the queue.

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

## Run the demo

```bash
./scripts/demo.sh --assert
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
ladder, timeouts, connection failures, and a receiver that verifies signatures independently.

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
demo/    independent Python receiver and demo driver
```

Postgres is the only container. `docker-compose.yml` runs it; the services run on the host.

## Design

`SPEC.md` is the contract and the reasoning: delivery semantics, the claim protocol, the crash
window, retry numbers, and what is deliberately out of scope.
