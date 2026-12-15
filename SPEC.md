# Hooksmith — Milestone 1: Delivery Core

**Status:** Draft for critique. Nothing below is implemented yet.

**Confirmed decisions:** Stripe-style contract (four headers, HMAC-SHA256). Worker crash window handled by a lease (`sending` + `claimed_at`), option 1.

---

## 1. What "done" means

`./scripts/demo.sh` brings up Postgres, the api, the worker, and a local receiver, then drives this scenario:

1. Register `good` (always 200) and `flaky` (500, 500, then 200).
2. Ingest event A. The worker delivers `good` on attempt 1; `flaky` fails attempts 1 and 2, succeeds on attempt 3.
3. Register `graveyard` (always 500). Ingest event B. The graveyard delivery fails five times, with growing gaps, and lands in `dead`.
4. `GET /events/{id}` shows, per delivery: status, attempt count, last HTTP status, last error, next scheduled attempt, delivered-at.

The automated tests in section 12 must pass. The claim protocol and the crash window must be explainable without notes (sections 5.5 and 5.6).

**This milestone is not:** AWS, SQS, an outbox, Secrets Manager, CI/CD, api auth, ordering guarantees, a UI, or manual replay.

---

## 2. Delivery contract

This is the contract a customer's receiver implements. It is frozen for milestone 1.

### 2.1 Request

```
POST {endpoint.url}
Content-Type: application/json

<exact body bytes>
```

Headers on every attempt:

| Header | Value |
|---|---|
| `X-Hooksmith-Event-Id` | Event UUID. Same on every attempt, every endpoint. |
| `X-Hooksmith-Delivery-Id` | Delivery UUID. Same on every attempt, unique per (event, endpoint). |
| `X-Hooksmith-Timestamp` | Decimal epoch seconds, generated fresh for this attempt. |
| `X-Hooksmith-Signature` | `v1=<lowercase hex HMAC-SHA256>` |

The body is the event envelope, serialized once at ingestion:

```json
{"id":"0c4f2a7e-9b1d-4c3a-9f2e-2a6b8d1c0e11","type":"order.shipped","created_at":"2026-12-12T02:31:00Z","data":{"order_id":42}}
```

The event ID in the body is the same value as `X-Hooksmith-Event-Id`.

### 2.2 Signature

```
canonical = timestamp_header_bytes + b"." + raw_body_bytes
signature = HMAC-SHA256(key = secret_utf8_bytes, message = canonical)
header    = "v1=" + lowercase_hex(signature)
```

- `timestamp_header_bytes` are the ASCII digits exactly as sent in the header, not a parsed and reformatted integer.
- `raw_body_bytes` are the bytes on the wire, which are the exact bytes stored in `events.payload` (UTF-8), never a re-serialization.
- The secret is the full string returned by `POST /endpoints`, including the `whsec_` prefix.
- The timestamp and signature are recomputed for every attempt. The body and both IDs are identical on every attempt.

### 2.3 Receiver verification

1. Read the timestamp header as an integer. Reject if `abs(now_epoch_seconds - timestamp) > 300` (five-minute replay window).
2. Recompute the HMAC over the timestamp header string, `.`, and the raw request body. Compare with the header in constant time after stripping `v1=`.
3. Deduplicate on the **`id` field inside the signed body**, after verification. The body is covered by the signature; the headers are not. Convenience check: if `X-Hooksmith-Event-Id` is present it must equal the body `id`, and a mismatch is rejected. The header is for logging and routing, never the trust anchor. Do not dedupe on a header value alone.

### 2.4 Test vector

```
secret    = whsec_test_secret_123
timestamp = 1700000000
body      = {"type":"order.shipped","order_id":42}
canonical = 1700000000.{"type":"order.shipped","order_id":42}
signature = v1=37333f76add3277fd6d4821ad6e9809bb13ea348b1904584c486751b6dc086df
```

Verified independently with `openssl dgst -sha256 -hmac` and Python `hmac`. The body has no trailing newline. This vector goes into `SignatureTest`.

### 2.5 Why this shape

- Signing `timestamp + "." + body` binds freshness and content; neither can change without invalidating the signature.
- A fresh timestamp per attempt keeps retries inside the receiver's replay window.
- Stable IDs make receiver-side dedupe trivial; at-least-once delivery makes duplicates expected, not exceptional.
- The `v1=` prefix leaves room for algorithm rotation.

---

## 3. HTTP API

No authentication, no tenancy in this milestone. The api is a local development service.

### 3.1 `POST /endpoints`

Request:

```json
{"url":"http://localhost:9000/good"}
```

Response `201`:

```json
{"id":"a1b2c3d4-...","url":"http://localhost:9000/good","secret":"whsec_<64 hex chars>","created_at":"2026-12-12T02:30:00Z"}
```

- The secret is 32 random bytes from `SecureRandom`, hex-encoded, prefixed `whsec_`.
- It is returned exactly once. There is no endpoint that returns it again.
- URL must be an absolute `http` or `https` URL.
- No SSRF filtering in this milestone: `http://169.254.169.254/`, `http://127.0.0.1:22/`, and RFC1918 hosts are all registrable. This is deliberate — the demo requires `localhost`. The AWS milestone must add a destination policy (reject loopback, link-local, and private ranges; egress through a proxy) before this service is exposed to anyone but the developer.
- Duplicate URLs are allowed; each registration is a separate endpoint with its own secret.

### 3.2 `POST /events`

Request:

```json
{"type":"order.shipped","data":{"order_id":42}}
```

Response `202`:

```json
{"id":"0c4f2a7e-...","deliveries":2}
```

In one transaction: insert the event, select all currently registered endpoints, insert one `pending` delivery per endpoint with `next_attempt_at = now()`. Then respond.

- New endpoints registered after ingestion do not receive past events.
- No endpoints registered: event is stored, `deliveries` is `0`.
- `type` must match `[A-Za-z0-9._-]{1,100}`. `data` must be present and is any JSON value (normally an object).
- Envelope size is capped at **64 KiB** (UTF-8 bytes after serialization). Larger requests get `400 {"error":"payload exceeds 65536 bytes"}`. The cap is checked after serialization, so it is exact.
- The event envelope is serialized once at ingestion with Jackson and stored; that exact string is what every attempt sends.

### 3.3 `GET /events/{id}`

Response `200`:

```json
{
  "event": {
    "id": "0c4f2a7e-...",
    "type": "order.shipped",
    "created_at": "2026-12-12T02:31:00Z",
    "payload": { "id": "0c4f2a7e-...", "type": "order.shipped", "created_at": "2026-12-12T02:31:00Z", "data": {"order_id": 42} }
  },
  "deliveries": [
    {
      "id": "d9e8f7a6-...",
      "endpoint_id": "a1b2c3d4-...",
      "endpoint_url": "http://localhost:9000/flaky",
      "status": "pending",
      "attempt_count": 2,
      "last_status": 500,
      "last_error": "HTTP 500",
      "next_attempt_at": "2026-12-12T02:31:07.412Z",
      "claimed_at": null,
      "delivered_at": null,
      "created_at": "2026-12-12T02:31:00Z"
    }
  ]
}
```

- `payload` is the stored envelope parsed for display only. The send path never parses or re-serializes it.
- `next_attempt_at` is null for `delivered` and `dead`; null while a delivery is `sending`.
- Deliveries are ordered by `created_at`, then `id`.
- Unknown ID: `404 {"error":"event not found"}`.

### 3.4 `GET /health`

`200 {"status":"up"}`. Used by the demo script to know when the api is ready.

### 3.5 `GET /status`

Milestone 2. Reports whether anything is actually delivering.

```json
{"status":"degraded","message":"no worker heartbeat within 30s; pending deliveries are not being attempted",
 "last_heartbeat":null,"backlog":12,"in_flight":0,"dead":3,"oldest_due":"2026-12-14T18:00:00Z"}
```

- `status` is `up` when any worker heartbeat is under 30 s old, otherwise `degraded`.
- `backlog` counts `pending`, `in_flight` counts `sending`, `dead` counts `dead`.
- `oldest_due` is the earliest pending `next_attempt_at`; it shows how far behind the queue is.
- A customer seeing `degraded` with a rising `backlog` knows events are being accepted and not
  delivered. That is the worker-down promise.

### 3.6 `GET /deliveries/{id}`

Milestone 2. One delivery in any state, including a replay.

```json
{"id":"...","event_id":"...","event_type":null,"endpoint_id":"...","endpoint_url":"...",
 "status":"dead","attempt_count":5,"last_status":500,"last_error":"HTTP 500",
 "created_at":"2026-12-14T18:00:00Z"}
```

Unknown ID: `404 {"error":"delivery not found"}`.

### 3.7 `GET /deliveries/{id}/attempts`

Milestone 2. The per-attempt timeline, ordered by attempt.

```json
[{"attempt":1,"started_at":"...","duration_ms":120,"http_status":500,
  "error":"HTTP 500","outcome":"failed"}]
```

- `outcome` is `delivered`, `failed`, or `lease_expired`.
- `http_status` is null when no response arrived.
- A delivery's `attempt_count` and the number of attempt rows agree: they are written in one
  transaction.

### 3.8 `POST /deliveries/{id}/replay`

Milestone 2. Replays a `dead` delivery.

Response `200`:

```json
{"delivery_id":"<new id>","replay_of":"<dead id>","status":"pending"}
```

- Only `dead` deliveries can be replayed; anything else is `400`.
- The replay is a **new** delivery for the same event and endpoint, with `attempt_count = 0`.
- The event ID is unchanged, so receivers deduplicating on the signed body id still suppress a
  duplicate side effect.
- The original dead row is never modified.
- Unknown delivery: `404`. A delivery replayed concurrently: `400`.

### 3.9 `GET /dead`

Milestone 2. Dead deliveries, newest first. `?limit=` is bounded to 1–200, default 50. Used by
the operator to find something to replay.

### 3.10 `GET /endpoints/{id}/deliveries`

Milestone 2. Paginated history for one endpoint. `?offset=` (default 0) and `?limit=` (default
50, max 200). Newest first. This answers "is it just this endpoint that is failing".

### 3.11 Errors

- `400` for validation failures, body `{"error":"<message>"}`.
- `404` for unknown event or delivery IDs.
- No other error contract in this milestone.

---

## 4. Data model

```sql
CREATE TABLE endpoints (
  id          uuid        PRIMARY KEY,
  url         text        NOT NULL,
  secret_enc  text        NOT NULL,
  created_at  timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE events (
  id          uuid        PRIMARY KEY,
  type        text        NOT NULL,
  payload     text        NOT NULL,
  created_at  timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE deliveries (
  id              uuid        PRIMARY KEY,
  event_id        uuid        NOT NULL REFERENCES events(id),
  endpoint_id     uuid        NOT NULL REFERENCES endpoints(id),
  status          text        NOT NULL CHECK (status IN ('pending','sending','delivered','dead')),
  attempt_count   int         NOT NULL DEFAULT 0,
  claimed_at      timestamptz,
  next_attempt_at timestamptz,
  last_status     int,
  last_error      text,
  delivered_at    timestamptz,
  created_at      timestamptz NOT NULL DEFAULT now(),
  UNIQUE (event_id, endpoint_id),
  CHECK (status <> 'pending' OR next_attempt_at IS NOT NULL),
  CHECK (status = 'sending' OR claimed_at IS NULL)
);

CREATE INDEX deliveries_due_idx
  ON deliveries (next_attempt_at) WHERE status = 'pending';

CREATE INDEX deliveries_sending_idx
  ON deliveries (claimed_at) WHERE status = 'sending';
```

### 4.1 Payload is `text`, holding the exact bytes

Yes. `events.payload` stores the UTF-8 JSON envelope exactly as it will be sent. Every attempt sends `payload.getBytes(UTF_8)` unchanged. This guarantees:

- retries are byte-identical, so the body the receiver deduplicates or hashes never drifts;
- the HMAC always matches the bytes on the wire;
- there is one serialization point, at ingestion, instead of one per attempt.

`jsonb` is deliberately not used: Postgres normalizes `jsonb` (key order, whitespace), so a round trip would change bytes. The send path never deserializes/reserializes. `GET /events/{id}` may parse the text for display; that is a read-only convenience.

### 4.2 Secret is encrypted at rest

`secret_enc` stores `v1:` + base64(12-byte random IV || ciphertext || 16-byte GCM tag), encrypted with AES-256-GCM. The key is 32 bytes supplied base64-encoded in `HOOKSMITH_SECRET_KEY`, read by both api (encrypt on registration) and worker (decrypt before signing). The api and worker fail at startup if the key is missing or the wrong length.

- Hashing is impossible: the worker must recover the secret to compute an HMAC.
- Plaintext is avoidable; this protects against a database dump or backup leak, and is the seam where the AWS milestone swaps in KMS/Secrets Manager without changing the column format.
- Honest limit: if an attacker has the host, they have the env key too. This is defense against database-only exposure, not host compromise.
- Key loss means endpoint secrets are unrecoverable; affected endpoints must be re-registered. Key rotation is out of scope.

### 4.3 Attempts

`deliveries` carries the latest attempt's outcome: `attempt_count`, `last_status`, `last_error`. A separate per-attempt history table is not in this milestone; the worker log is the attempt timeline. (This differs from the earlier two-table answer; the milestone message scopes the schema to three tables. See section 15.)

### 4.4 Clock

Scheduling uses Postgres `now()` exclusively, so multiple workers and the api share one clock. The outbound `X-Hooksmith-Timestamp` uses the worker's wall clock; the receiver's five-minute window tolerates normal skew.

---

## 5. Worker protocol

### 5.1 Loop

One poller thread plus a fixed pool of 8 delivery threads.

- Every 500 ms, if the pool has free slots, claim up to that many due rows and submit each to the pool.
- Every 5 s, run the lease reclaimer.
- Claiming is one atomic SQL statement (below); no row-level application locking.

### 5.2 Claim

```sql
UPDATE deliveries d
SET status          = 'sending',
    claimed_at      = now(),
    next_attempt_at = NULL,
    attempt_count   = d.attempt_count + 1
FROM (
  SELECT id
  FROM deliveries
  WHERE status = 'pending'
    AND next_attempt_at <= now()
  ORDER BY next_attempt_at, id
  FOR UPDATE SKIP LOCKED
  LIMIT :n
) due
WHERE d.id = due.id
RETURNING d.id, d.event_id, d.endpoint_id, d.attempt_count;
```

This is the milestone's SELECT ... FOR UPDATE SKIP LOCKED plus the conditional pending → sending update, collapsed into one atomic statement. The inner SELECT locks candidate rows; `SKIP LOCKED` makes a second worker step over any row another transaction holds; the outer UPDATE flips exactly the rows this statement locked. Two workers cannot claim the same row. `ClaimIT` proves it with two connections.

`attempt_count` is incremented at claim, not on failure. It counts attempts that started, including one whose outcome was lost to a crash. This is what keeps lease accounting honest: a crashed attempt is not free.

After claiming, the worker loads the event payload and endpoint URL/secret by join:

```sql
SELECT e.payload, ep.url, ep.secret_enc
FROM events e, endpoints ep
WHERE e.id = :event_id AND ep.id = :endpoint_id;
```

### 5.3 Send

- `java.net.http.HttpClient`, no redirects followed.
- Connect timeout 2 s; total request timeout 7 s (roughly 5 s read budget after connect).
- `User-Agent: hooksmith/1.0` on every send; receivers log it.
- `Retry-After` is ignored. Backoff is ours; a receiver cannot negotiate timing.
- POST the stored payload bytes with the four headers, `Content-Type: application/json`, body discarded on read.
- Each attempt: decrypt secret, compute `timestamp = epochSecond(now)`, compute signature over `timestamp + "." + payload bytes`, send.

### 5.4 Record

Success (HTTP 200–299):

```sql
UPDATE deliveries
SET status = 'delivered',
    claimed_at = NULL,
    next_attempt_at = NULL,
    last_status = :http_status,
    last_error = NULL,
    delivered_at = now()
WHERE id = :id AND status = 'sending' AND attempt_count = :attempt;
```

Failure (anything else, or an exception):

```sql
UPDATE deliveries
SET status = CASE WHEN attempt_count >= :max_attempts THEN 'dead' ELSE 'pending' END,
    claimed_at = NULL,
    next_attempt_at = CASE WHEN attempt_count >= :max_attempts THEN NULL
                           ELSE now() + (:delay_ms * interval '1 millisecond') END,
    last_status = :http_status,   -- NULL when no response
    last_error = :error
WHERE id = :id AND status = 'sending' AND attempt_count = :attempt;
```

**The `attempt_count = :attempt` guard is a fencing token, and it is required.** `:attempt` is the value returned by the claim, carried through the attempt. `status = 'sending'` alone cannot distinguish attempt 1 from attempt 2: both are `sending`. Concrete failure it prevents:

1. Worker A claims attempt 1 at `t1`, then stalls (GC pause, VM freeze, debugger).
2. At `t1 + 20 s` the reclaimer flips the row to `pending`; worker B claims it, `attempt_count = 2`.
3. A wakes up and finishes its HTTP call. Without the token, its update matches B's claim (`status='sending'`) and clobbers B's live attempt: it schedules a retry, and a third claim can start while B's request is still on the wire.
4. With the token, A's update carries `:attempt = 1`, the row is at 2, zero rows are affected, and A's stale outcome is dropped.

If an outcome update affects zero rows, the worker logs `stale outcome dropped` with the attempt it held. This is expected under lease expiry, not an error.

The reclaimer does not need a token: it creates the new state, it never races a live owner.

`last_error` is `HTTP <code>` for non-2xx responses, or `<ExceptionClass>: <message>` truncated to 500 chars for timeouts, DNS failures, connection refused, TLS failures, and decrypt failures. `last_status` is NULL when no HTTP response arrived.

### 5.5 Lease and crash recovery

Claiming sets `status='sending'` and `claimed_at=now()`. If the worker dies mid-call, nobody flips the row, so a reclaimer runs every 5 s:

```sql
UPDATE deliveries
SET status = CASE WHEN attempt_count >= :max_attempts THEN 'dead' ELSE 'pending' END,
    claimed_at = NULL,
    next_attempt_at = CASE WHEN attempt_count >= :max_attempts THEN NULL ELSE now() END,
    last_error = 'lease expired: no outcome recorded'
WHERE status = 'sending'
  AND claimed_at < now() - (:lease_ms * interval '1 millisecond')
RETURNING id, attempt_count, status;
```

Lease duration: **20 s**, and the worker refuses to start if the lease is shorter than the connect plus request timeout: a lease below one request's budget reclaims healthy in-flight attempts, turning "slow" into "dead".

The worst-case request budget is 7 s. `claimed_at` starts ticking at claim and the send starts when a pool thread picks the row up, so the honest comparison is not `2 × 7 s`; the pool claims only into free slots, which keeps that gap near zero. 20 s leaves 13 s of slack over one request. Worst-case crash recovery is lease 20 s + reclaim interval 5 s = 25 s.

If the crashed attempt was the final attempt (`attempt_count = 5`), the reclaimer marks the delivery `dead`: the attempt budget is spent, and we cannot know whether the receiver processed it. If it was not final, the row returns to `pending` with `next_attempt_at = now()`, and the duplicate attempt is counted as the next attempt.

### 5.6 Crash-window walkthrough

Receiver got the POST and returned 200. Before the worker records `delivered`, the process dies.

1. Row is `sending`, `attempt_count = n`, `claimed_at` frozen.
2. After 20 s, any worker's reclaimer sees it expired.
3. If `n < 5`: row becomes `pending`, due now. It is claimed again, `attempt_count = n+1`, and the same event ID, delivery ID, and body are sent with a new timestamp and signature.
4. The receiver deduplicates on the `id` in the signed body (or its own idempotency key), so the duplicate is harmless. This is the duplicate the platform promised.
5. If `n = 5`: row becomes `dead`, queryable, no further sends.

This is why the lease is the honest choice: `sending` means "a worker owned this and did not record an outcome", not "delivered". The database row is the source of truth, and the signed body ID absorbs the ambiguity.

One subtlety worth stating: in this scenario the receiver sees **two** sends of the same event — the crashed attempt and the reclaim. Both carry the same body and event ID, and different timestamps/signatures. That is one duplicate, not a storm. The fencing token is what prevents a *third* send from being started while the second is still on the wire.

### 5.7 Shutdown and multiple workers

On SIGTERM the poller stops claiming and waits up to 20 s for in-flight sends. Any row still `sending` is left to another worker or the next startup's reclaimer. Multiple workers are safe by construction; run `--scale` later, or start a second worker locally to demo it. The demo uses one.

---

## 6. Retry policy

| Parameter | Value |
|---|---|
| Base | 2 s |
| Cap | 60 s (hard ceiling on the delay) |
| Max attempts | 5 |

Formula, where `n` is the attempt that just failed (`1..4`):

```
nominal(n) = 2s * 2^(n-1)                  // 2, 4, 8, 16
delay(n)   = min(60s, nominal(n) * (1 + U[0,1)))   // uniform, [nominal, 2*nominal)
next_attempt_at = now() + delay
```

| Failed attempt | Nominal | Actual delay | Cumulative worst-case |
|---|---|---|---|
| 1 | 2 s | 2–4 s | ~4 s |
| 2 | 4 s | 4–8 s | ~12 s |
| 3 | 8 s | 8–16 s | ~28 s |
| 4 | 16 s | 16–32 s | ~60 s |
| 5 | — | dead | — |

Why these numbers:

- **Base 2 s:** retries are visible in a demo and a real receiver that briefly restarts recovers quickly.
- **Cap 60 s:** with five attempts the cap never binds in this milestone (it matters if `MAX_ATTEMPTS` is raised); it keeps a poison endpoint from creating unbounded gaps.
- **Max 5:** enough attempts to exercise backoff, bounded demo time (30–60 s to `dead`), and no forever-retrying poison endpoints.
- **Jitter:** without it, every delivery that failed at the same moment retries at the same instant, producing a synchronized retry storm against a recovering endpoint. Each delivery picks its own point in a 2×-wide window.

### 6.1 Jitter formula deviation (needs your confirmation)

The milestone formula `nominal * random(0,1]` produces delays in `(0, nominal]`, but the milestone test requires `2 ≤ delay ≤ 4` after attempt 1. Those cannot both hold: full jitter would allow 0.1 s.

Resolution used here: `delay = min(cap, nominal * (1 + U[0,1)))`, i.e. `[nominal, 2*nominal)`. After attempt 1 that is `[2, 4)` seconds, which satisfies the stated test bound and still decorrelates retries across a 2× window. If you actually want AWS-style full jitter, the assertion becomes `0 < delay ≤ 2`, and I will change both.

---

## 7. Timeouts and failure classification

| Outcome | Classification | `last_status` | `last_error` |
|---|---|---|---|
| HTTP 200–299 | success | code | null |
| HTTP 300–599 | failure, retry | code | `HTTP <code>` |
| Connect timeout (2 s) | failure, retry | null | `HttpConnectTimeoutException: ...` |
| Request timeout (7 s) | failure, retry | null | `HttpTimeoutException: ...` |
| DNS failure | failure, retry | null | `UnknownHostException: ...` |
| Connection refused | failure, retry | null | `ConnectException: ...` |
| TLS failure | failure, retry | null | `SSLException: ...` |
| Secret decrypt failure | failure, retry | null | `secret decrypt failed` |

- Redirects are not followed; 3xx is a failure.
- All non-2xx responses are retried, including 4xx. The receiver may be misconfigured or the endpoint may be fixed before the attempt cap. This is the Stripe default; it is also what "anything else → retry" says. `410 Gone` is the one exception worth adding later, because it is an explicit "stop sending"; noted, not built.
- `Retry-After` is ignored.
- Response bodies are never stored. `last_status` and `last_error` are the whole record for this milestone.
- No response body size limit is imposed; the body is discarded as it is read.

---

## 8. State machine

```
                 claim (attempt_count++)
  pending ───────────────────────────────► sending
     ▲                                        │
     │   failure, attempt < 5                 │  2xx
     │   next_attempt_at = now + backoff      ▼
     └──────────────────────────────────  delivered (terminal)
     │
     │   failure, attempt = 5
     ▼
   dead (terminal)

  sending ── lease expired, attempt < 5 ──► pending (next_attempt_at = now)
  sending ── lease expired, attempt = 5 ──► dead
```

- `delivered` and `dead` are terminal. The claim query only selects `pending`.
- `pending` always has a `next_attempt_at`; `sending` has `claimed_at` and no meaningful `next_attempt_at`.
- Only `sending` may have `claimed_at` (DB CHECK), so state corruption is visible instead of silent.
- `attempt_count` is the number of attempts started, including the in-flight one. It is also the fencing token carried through each attempt: outcome updates match on `id`, `status='sending'`, **and** the attempt number they claimed.

---

## 9. Runtime and repository layout

Maven multi-module build, Java 21 release target (toolchain here is 27), Spring Boot 4.2.x.

```
hooksmith/
├── pom.xml                  parent, dependency management
├── core/                    signer, backoff, secret cipher, status enum, envelope record
│   └── src/main/resources/db/migration/V1__init.sql
├── api/                     Spring MVC + JDBC; controllers, repositories, fan-out
├── worker/                  Spring Boot (no web); poller, claimer, sender, reclaimer
├── demo/
│   ├── receiver.py          /good /flaky /graveyard, in-memory flaky counter
│   └── demo.py              drives the scenario, polls status, asserts with --assert
├── scripts/demo.sh          compose + build + start services + run demo.py
├── docker-compose.yml       Postgres 16 only
└── README.md
```

- Why a `core` module: the signer, backoff math, and secret cipher are shared by the worker and the tests. Duplicating them across modules would let the test copy and the production copy drift, which is the one drift this project cannot afford.
- Spring JDBC's `JdbcClient` (the fluent API over `JdbcTemplate`), not JPA. The claim is explicit SQL; mapping entities would hide the only interesting query in the system.
- Flyway migrations live in `core`, so both apps see the same schema on the classpath. Both run Flyway at startup; Flyway's Postgres advisory lock makes concurrent migration safe.
- DTOs are Java records. No Lombok, no MapStruct, no abstraction over the queue. Postgres is the queue; an SQS port would be speculative until the AWS milestone.
- `docker-compose.yml` runs Postgres only, as specified. It pins `postgres:16` (16.15 is already local; nothing in the design needs 17). `scripts/demo.sh` starts the three JVM/Python processes on the host and traps cleanup.

### 9.1 Configuration

| Key | Default | Used by |
|---|---|---|
| `HOOKSMITH_DB_URL` | `jdbc:postgresql://localhost:5432/hooksmith` | both |
| `HOOKSMITH_DB_USER` / `_PASSWORD` | `hooksmith` / `hooksmith` | both |
| `HOOKSMITH_SECRET_KEY` | required, base64 32 bytes, no default in code | both |
| `HOOKSMITH_WORKER_POOL` | `8` | worker |
| `HOOKSMITH_MAX_ATTEMPTS` | `5` | worker |
| `HOOKSMITH_BACKOFF_BASE_MS` | `2000` | worker |
| `HOOKSMITH_BACKOFF_CAP_MS` | `60000` | worker |
| `HOOKSMITH_CONNECT_TIMEOUT_MS` | `2000` | worker |
| `HOOKSMITH_REQUEST_TIMEOUT_MS` | `7000` | worker |
| `HOOKSMITH_LEASE_MS` | `20000` | worker |
| `HOOKSMITH_POLL_MS` | `500` | worker |
| `HOOKSMITH_RECLAIM_MS` | `5000` | worker |

The demo script exports a fixed development key with a warning; tests generate one. A missing key is a startup failure, not a silent plaintext fallback.

---

## 10. Logs

One line per claimed attempt, one per outcome, one per reclaim. Worker identity is hostname + pid so two workers are distinguishable.

```
worker=box:1234 claimed delivery=d9e8... event=0c4f... endpoint=a1b2... attempt=1/5
worker=box:1234 attempt delivery=d9e8... event=0c4f... endpoint=a1b2... POST http://localhost:9000/flaky -> 500 (142 ms) retry_in=3.2s
worker=box:1234 attempt delivery=d9e8... attempt=2/5 -> 500 (151 ms) retry_in=7.4s
worker=box:1234 attempt delivery=d9e8... attempt=3/5 -> 200 (98 ms) delivered
worker=box:1234 attempt delivery=77aa... attempt=5/5 -> 500 (160 ms) attempts exhausted -> dead
worker=box:1234 reclaimed delivery=77aa... (lease expired, attempt=5) -> dead
```

The api's status endpoint is the durable view; logs are for watching the story in real time.

---

## 11. Guarantees

- **At-least-once.** Every accepted event produces a delivery per endpoint at ingestion time. Retries and crash recovery can send the same delivery more than once. There is no exactly-once.
- **Stable identity.** Event ID and delivery ID are constant across all attempts; body bytes are constant; timestamp and signature change per attempt.
- **Deduplication is the receiver's job.** Use the `id` inside the signed body after verifying; the `X-Hooksmith-Event-Id` header must match it but is not itself signed.
- **Ordering: Hooksmith provides no ordering guarantee.** Deliveries for the same endpoint may be attempted out of order, and a retry may arrive after a newer event. Receivers that need order must use the event's `created_at` or their own sequencing.
- **At most five attempts started per delivery** (one in-flight at a time; lease expiry can add a duplicate send, never a concurrent sixth).
- **Terminal states are never claimed again.**
- **Replay preserves identity.** A replayed delivery carries the original event ID and body bytes, so a receiver's dedupe on the signed body id still applies. Replay creates a new delivery ID and a fresh attempt sequence.
- **Per-endpoint isolation.** At most `PER_ENDPOINT_LIMIT` (default 2) deliveries per endpoint are in flight at once, so one dead endpoint cannot consume the worker pool.

---

## 12. Tests

| Test | What it proves |
|---|---|
| `SignatureTest` (core, unit) | Known vector produces the exact header; body/timestamp tampering changes it; verification round-trips. |
| `BackoffTest` (core, unit) | 10,000 samples per level fall in `[2,4)`, `[4,8)`, `[8,16)`, `[16,32)` seconds; with base 40 s, samples reach the 60 s cap and never exceed it; nominal growth is exponential. |
| `ClaimIT` (worker, Testcontainers) | Two connections claim one due row concurrently: exactly one row returned total, DB ends `sending`, `attempt_count=1`; a subsequent claim gets zero. |
| `FencingIT` (worker, Testcontainers) | Simulates the stalled-owner scenario: claim attempt 1, expire the lease, reclaim as attempt 2, then apply attempt 1's late success/failure. Both update zero rows; the row remains `sending` at attempt 2 with worker B's ownership; B's outcome then applies. |
| `LeaseIT` (worker, Testcontainers) | An abandoned `sending` row older than 20 s is reclaimed to `pending` (attempt 2 next); a live `sending` row is untouched; a final-attempt abandoned row becomes `dead`; reclaimer is idempotent. |
| `DeliveryIT` (worker, Testcontainers + in-process `HttpServer`) | `good` → delivered attempt 1, never retried. `flaky` 500/500/200 → delivered attempt 3, count/last_status correct. `graveyard` 500 ×5 → dead, count 5, no further claims, row unchanged afterward. Connection refused → failure recorded with null status and non-null error. One receiver verifies the real signature and timestamp and asserts both IDs match the row. |
| `ApiIT` (api, Testcontainers + MockMvc) | Register returns a secret once; ingest creates one pending delivery per endpoint; GET shows fan-out and fields; secret never appears in GET; a 65 KiB payload is rejected 400; validation/404 behavior. |
| `SecretCipherTest` (core, unit) | AES-GCM round trip; tampered ciphertext fails; wrong key fails. |
| `AttemptHistoryIT` (worker) | Attempts are recorded in order with their outcomes; duplicates per attempt number are ignored; attempts vanish with their delivery. |
| `ReplayIT` (worker) | Replay creates a new pending row pointing at the dead one, keeps the same event and endpoint, leaves the original untouched, is claimable, applies only to dead rows, and allows repeated replays. |
| `IsolationIT` (worker) | One endpoint cannot exceed its in-flight cap; a capped endpoint does not block others; capacity frees when an attempt finishes; endpoints below the cap are unaffected. |
| `DeadLetterIT` (api) | Dead deliveries are listable; replay returns a new id and preserves the original; the replay keeps the event id; non-dead and unknown deliveries are rejected; attempt history is exposed. |
| `StatusIT` (api) | `/status` is degraded with no heartbeat, up with a fresh one, degraded when stale, reports counts and oldest due; endpoint history paginates. |
| `demo/failures.py` (end-to-end) | A killed worker is reclaimed by its lease and delivers on attempt 2 with `lease_expired` in history; a backlog drains; a dead delivery replays after the endpoint is fixed; `/status` reflects liveness. |
| `demo/demo.py --assert` (end-to-end, real processes) | The exact milestone demo: two events, three endpoints, final statuses and attempt counts as in section 13. |

Integration tests use compressed backoff (base 100 ms, cap 1 s) so the suite runs fast; they assert attempt counts and states, while `BackoffTest` owns the real timing bounds. `DeliveryIT` uses a fresh schema per class and truncates between tests.

The two-worker requirement is tested at the claim boundary, which is the only place a race exists. `ClaimIT` runs the claim from two independent connections with a barrier.

---

## 13. Demo script

`./scripts/demo.sh`:

1. `docker compose up -d --wait` (Postgres).
2. `mvn -q -DskipTests package`; start receiver on `:9000`, api on `:8080`, worker (logs to `logs/`).
3. Run `python3 demo/demo.py --assert`:
   - register `good` and `flaky`;
   - ingest event A (`order.shipped`);
   - poll event A until all deliveries terminal (timeout 120 s);
   - register `graveyard`;
   - ingest event B (`invoice.paid`);
   - poll event B until all deliveries terminal;
   - print the per-delivery table and exit non-zero on any mismatch.
4. Leave services running with `--keep`, otherwise trap and stop them.

Expected final table:

| Event | Endpoint | Status | Attempts | Last status |
|---|---|---|---|---|
| A | good | delivered | 1 | 200 |
| A | flaky | delivered | 3 | 200 |
| B | good | delivered | 1 | 200 |
| B | flaky | delivered | 1 | 200 |
| B | graveyard | dead | 5 | 500 |

Flaky's event-B attempt is its fourth receiver request, so it returns 200 immediately. The receiver starts fresh each demo run; its counter resets, and `demo.sh` says so if the receiver is already running.

To watch live: `tail -f logs/worker.log` in another terminal.

---

## 13.3 Deployment (milestone 3)

The deployed shape is one EC2 `t4g.small` (Graviton, 2 GB) running Postgres, the api, and the
worker as three containers, with an Elastic IP.

- **The Elastic IP is a contract requirement.** Customers allowlist the sender address, so the
  worker must have a stable egress IP. This is why the single instance wins over a load-balanced
  Fargate deployment, which would need a NAT gateway to match it.
- **Failure granularity is the instance.** At-least-once delivery holds while the box is up. The
  claim, lease, and fencing logic is unchanged; there is no redundancy above a single node.
- **Images, not jars, are the deploy artifact.** GitHub Actions builds `linux/arm64` images and
  pushes them to ghcr; the box does `docker compose pull && up -d`.
- **Secrets** come from SSM Parameter Store at provision time into a mode-600 `.env`; they are
  never in the repository or the image.
- **Backups** are a nightly `pg_dump` to S3 via a systemd timer. A single node has no managed
  backups, so this is the only recovery path.
- **Budget:** ~$18/month of credits. The Free plan closes after six months, so an always-live
  deployment eventually requires the Paid plan; see `deploy/README.md` for the lifecycle.

Fargate + RDS + API Gateway is a separate, time-boxed exercise (`docs/FARGATE-DAY.md`) whose
output is scripts and evidence, not a running environment.

## 14. Deferred / out of scope

Shipped in milestone 2: manual replay, per-attempt history, per-endpoint in-flight isolation,
worker liveness, endpoint delivery history, single-delivery lookup, attempt timeline, and
`410 Gone` as a permanent failure. See §3.5–3.10 and §12.

Still out of scope:

- AWS, SQS, outbox, Secrets Manager, CI/CD, ECS, CloudWatch.
- api authentication and multi-tenancy. Replay is an unauthenticated operator endpoint; it is
  local-only until this lands.
- Event-type subscriptions. Fan-out is all endpoints at ingestion time.
- **SSRF destination filtering.** Endpoints may be loopback, link-local, or private addresses,
  because the demo needs `localhost`. AWS milestone: block loopback/link-local/RFC1918 and route
  egress through a proxy.
- **Signature-verified dedupe on the receiving side.** Hooksmith ships a signed body `id`;
  receiver SDK-level helpers are out of scope.
- Endpoint deletion/listing, idempotency keys on `POST /events`, metrics, dashboards, receiver
  SDKs.
- Retention/pruning of delivered and dead rows; everything is kept.
- Secret rotation; changing a secret means re-registering the endpoint.
- Circuit breaking. Isolation is a concurrency cap, not automatic endpoint ejection.

Each deferred item has a clear seam: auth adds a tenant column and a filter; subscriptions add
`endpoint.event_types` and a predicate in fan-out; SSRF filtering lives in the URL validator
behind a configurable allowlist; SQS replaces the claim/reclaim queries with broker semantics
behind the same `DeliveryWorker` boundary.

---

## 15. Decisions (reviewed and confirmed)

1. **Jitter:** `[nominal, 2*nominal)`, average 1.5× nominal, ~45 s to dead across four retries. Self-consistent with the `2 ≤ delay ≤ 4` test; not AWS full jitter. Confirmed.
2. **Deferrals:** all confirmed, with the SSRF limitation now explicit in §3.1 and §14.
3. **`attempt_count` at claim:** confirmed, and it doubles as the fencing token in §5.4. A late outcome from a stale attempt is rejected by `attempt_count = :attempt`.
4. **Secret encryption:** AES-256-GCM retained; KMS/Secrets Manager is the seam.
5. **Compose = Postgres only:** confirmed. Dockerfiles are the AWS milestone.
6. **No per-endpoint isolation:** confirmed; starvation risk accepted and written down.
7. **Retry 4xx:** confirmed, `410 Gone` noted as a future no-retry.
8. **No `GET /deliveries/{id}`:** confirmed.

Polish applied: `User-Agent: hooksmith/1.0`, `Retry-After` ignored, `CHECK (status='sending' OR claimed_at IS NULL)`, lease 20 s, 64 KiB envelope cap.

---

## 16. Acceptance checklist

Milestone 1:

- [ ] `docker compose up -d --wait` yields a healthy Postgres.
- [ ] Register good/flaky, ingest A: good delivered attempt 1; flaky 500, 500, 200.
- [ ] Register graveyard, ingest B: graveyard reaches 5 attempts and `dead`; no attempts after.
- [ ] `GET /events/{id}` shows status, attempt_count, last_status, last_error, next_attempt_at for every delivery.
- [ ] `mvn verify` passes all unit and integration tests in section 12.
- [ ] Two-connection claim race test claims exactly one row.
- [ ] Stale-attempt outcome (wrong fencing token) updates zero rows; the live attempt is unaffected.
- [ ] Abandoned `sending` row is reclaimed within 25 s; final-attempt variant becomes `dead`.
- [ ] Signature vector matches; a live receiver accepts only correctly signed, fresh requests.
- [ ] I can explain the claim protocol and the crash window without notes.

Milestone 2:

- [ ] `GET /deliveries/{id}` resolves a delivery in any state, including a replay.
- [ ] `GET /deliveries/{id}/attempts` returns one row per attempt, matching `attempt_count`.
- [ ] `POST /deliveries/{id}/replay` on a dead delivery yields a new pending row with the same event ID; the original stays dead; a non-dead delivery is `400`.
- [ ] `GET /dead` lists dead deliveries newest first.
- [ ] `GET /endpoints/{id}/deliveries` paginates endpoint history.
- [ ] `GET /status` reports `degraded` with no heartbeat, `up` with a fresh one, and correct backlog, in-flight, and dead counts.
- [ ] One endpoint cannot exceed the per-endpoint in-flight cap, and a capped endpoint does not block others.
- [ ] `410 Gone` goes dead in one attempt; other 4xx responses still retry.
- [ ] `demo/failures.py kill-worker` recovers a killed worker via the lease, with `lease_expired` in attempt history.
- [ ] `demo/failures.py dead-and-replay` reaches dead, replays after the receiver is fixed, and delivers.
- [ ] `docs/RUNBOOK.md` describes worker-down, graveyard, signature rejection, and database outage.
