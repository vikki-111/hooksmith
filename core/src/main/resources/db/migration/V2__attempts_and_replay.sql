-- Milestone 2: attempt history, replay lineage, and the constraint change that allows
-- a replayed delivery to coexist with the original for the same (event, endpoint).

-- A replayed delivery is a new row pointing at the dead delivery it came from.
ALTER TABLE deliveries
  ADD COLUMN replay_of uuid REFERENCES deliveries(id);

-- New rows are original deliveries; only a replay sets replay_of. The partial unique index
-- keeps "one original delivery per (event, endpoint)" while allowing any number of replays.
ALTER TABLE deliveries DROP CONSTRAINT deliveries_event_id_endpoint_id_key;

CREATE UNIQUE INDEX deliveries_original_idx
  ON deliveries (event_id, endpoint_id)
  WHERE replay_of IS NULL;

-- One row per attempt that started. Written alongside the outcome update, in the same
-- transaction, so a row that says "delivered on attempt 3" always has three attempts.
CREATE TABLE delivery_attempts (
  id            bigserial   PRIMARY KEY,
  delivery_id   uuid        NOT NULL REFERENCES deliveries(id) ON DELETE CASCADE,
  attempt       int         NOT NULL,
  started_at    timestamptz NOT NULL,
  finished_at   timestamptz NOT NULL DEFAULT now(),
  duration_ms   int         NOT NULL,
  http_status   int,
  error         text,
  outcome       text        NOT NULL CHECK (outcome IN ('delivered','failed','lease_expired')),
  UNIQUE (delivery_id, attempt)
);

CREATE INDEX delivery_attempts_delivery_idx ON delivery_attempts (delivery_id, attempt);

-- Replay is an operator action; record who triggered it and when.
ALTER TABLE deliveries
  ADD COLUMN replayed_at timestamptz;

CREATE INDEX deliveries_dead_idx
  ON deliveries (created_at DESC)
  WHERE status = 'dead';
