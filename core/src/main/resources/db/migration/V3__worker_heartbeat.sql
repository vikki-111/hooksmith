-- Milestone 2: worker liveness. The api cannot see the worker process, so the worker writes a
-- heartbeat and the api reports staleness. A stale heartbeat means "nothing is being delivered",
-- which is exactly what a customer needs to know when everything sits in pending.

CREATE TABLE worker_heartbeat (
  worker_id   text        PRIMARY KEY,
  heartbeat   timestamptz NOT NULL DEFAULT now()
);

CREATE INDEX worker_heartbeat_recent_idx ON worker_heartbeat (heartbeat DESC);
