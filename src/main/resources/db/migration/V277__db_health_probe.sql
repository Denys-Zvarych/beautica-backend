-- Phase 667: single-row table the DbLatencyProbe updates + commits once a minute to time a WAL fsync.
CREATE TABLE db_health_probe (
    id        smallint    PRIMARY KEY CHECK (id = 1),
    probed_at timestamptz NOT NULL DEFAULT now()
);

INSERT INTO db_health_probe (id, probed_at) VALUES (1, now());
