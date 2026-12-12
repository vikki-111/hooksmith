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
