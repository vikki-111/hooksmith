# Hooksmith runbook

Operational procedures for the local deployment (milestone 2). Each section names the symptom,
how to confirm it, and what to do. These are the failures worth knowing before one happens.

## Is anything delivering?

```bash
curl -s localhost:8080/status | jq
```

| Field | Means |
|---|---|
| `status: up` | A worker heartbeat arrived within 30 s |
| `status: degraded` | No worker is running, or it is wedged |
| `backlog` | Pending deliveries; growing means nothing is being delivered |
| `in_flight` | Claims currently on the wire |
| `dead` | Deliveries that exhausted retries and need an operator |
| `oldest_due` | How far behind the queue is |

`degraded` with a rising `backlog` is the worker-is-down signature. The queue is not lost;
nothing claims it until a worker returns.

## The worker is down

Symptom: `/status` is `degraded`, `backlog` climbs, customers report nothing arriving.

1. Confirm: `tail -50 logs/worker.log` and check the process.
2. Restart it. Nothing manual is needed: undelivered rows stay `pending` with their
   `next_attempt_at` intact, and the new worker claims them on the next poll.
3. Watch `backlog` fall. A large backlog drains at pool size × throughput; with 8 slots and
   fast endpoints that is roughly 8 requests at a time.
4. Deliveries that were `sending` when the worker died are reclaimed after the lease (20 s by
   default) and retried. The receiver may see a duplicate; that is at-least-once by design.

Do **not** edit `deliveries` rows by hand while a worker is running. The fencing token protects
you from stale writes, not from a manual edit that contradicts a live attempt.

## An endpoint is a graveyard

Symptom: one endpoint's deliveries keep failing while others are fine.

1. `GET /endpoints/{id}/deliveries` — confirm the failures are all one endpoint.
2. `GET /deliveries/{id}/attempts` — read the error per attempt. `ConnectException` means DNS
   or refused; `HttpTimeoutException` means slow or wedged; `HTTP 4xx/5xx` means the receiver is
   answering and unhappy.
3. Isolation: the claim caps in-flight deliveries per endpoint
   (`HOOKSMITH_PER_ENDPOINT_LIMIT`, default 2), so a dead endpoint cannot consume the pool.
4. Let it reach `dead`, fix the receiver, then replay (below). Do not raise the attempt cap to
   paper over an outage; five attempts over ~45 s is the contract.

## Replaying a dead delivery

```bash
curl -s localhost:8080/dead | jq            # find it
curl -s localhost:8080/deliveries/$ID/attempts | jq   # confirm why it died
curl -s -X POST localhost:8080/deliveries/$ID/replay | jq
```

- The replay creates a **new** delivery row with the **same event id**. Receivers deduplicating
  on the signed body id will suppress a duplicate side effect.
- The original dead row is never modified. It stays as history.
- The replayed row is a normal `pending` delivery: it goes through the same claim, retry, and
  lease path. If it fails again it lands back in `dead` after the same cap.
- Replay only applies to `dead` deliveries. A 400 means the row was not dead (or another
  operator replayed it first).

## Duplicates at the receiver

Expected, not a bug.

- A crash between the receiver's 200 and our outcome write means the delivery is retried.
- A lease expiry mid-call means the reclaim re-sends.
- The event id is stable across every attempt, and the body is byte-identical. Receivers must
  deduplicate on the body `id` after verifying the signature.

If a customer reports a duplicate **side effect**, the likely cause is deduplicating on the
`X-Hooksmith-Event-Id` header alone, or on a value from the body that is not the `id`.

## Signatures are being rejected

Symptom: receiver returns 401 and reports a signature mismatch.

1. Confirm both sides use the same endpoint secret. `POST /endpoints` returns it once and it is
   never readable again; a lost secret means re-registering the endpoint.
2. Confirm the receiver hashes the **raw body bytes**, not a re-serialized JSON object. Key
   order and whitespace matter.
3. Confirm it hashes `timestamp + "." + body` with the timestamp **as sent**, not reformatted.
4. Confirm the timestamp is inside 300 s. A receiver with a badly skewed clock rejects
   everything; that is a receiver problem, and the window is fixed by contract.

## The database is unavailable

Symptom: api returns 500, worker logs JDBC errors, `/status` may fail outright.

- The api and worker both fail fast; nothing is acknowledged that was not stored, so no event
  is silently lost.
- On recovery, restart both. Flyway validates the schema on startup and refuses to run if the
  migration history does not match, which is the correct failure: do not bypass it.
- In-flight attempts during the outage are lost from the worker's perspective; their leases
  expire and they are reclaimed.

## Reading a delivery's story without the api

```sql
SELECT d.status, d.attempt_count, d.last_status, d.last_error,
       a.attempt, a.http_status, a.error, a.outcome, a.duration_ms
FROM deliveries d
LEFT JOIN delivery_attempts a ON a.delivery_id = d.id
WHERE d.id = '<uuid>'
ORDER BY a.attempt;
```

Attempt history is written in the same transaction as the outcome, so the two never disagree.

## The instance is the failure domain

On the single-node deployment, "the worker is down" and "the box is down" are different
incidents with the same symptom.

- `docker compose ps` distinguishes them: if Postgres is up but the worker is not, it is a
  container problem; if nothing answers, it is the instance.
- While the instance is down, events cannot be ingested either, because the api is on the same
  box. Customers see connection failures, not silent acceptance. That is honest but it is a
  hard stop.
- On restart, `restart: unless-stopped` brings the containers back and leases recover any
  delivery that was mid-flight. The duplicate risk is unchanged.

The one thing that is *not* recoverable from the box itself is the database volume. That is what
the nightly S3 dump exists for; see "Restore" in `deploy/README.md`.

## Known limits of this deployment

- No authentication. Anything that reaches the api can register endpoints and read state.
- No SSRF filtering: loopback, link-local, and private addresses are registrable by design.
- No ordering guarantee between deliveries.
- Dead deliveries are retained indefinitely; there is no pruning or archival.
- One endpoint secret, no rotation; changing it means re-registering.
- The lease is 20 s, so crash recovery can take up to 25 s. That is a deliberate trade against
  reclaiming a live call.
