-- Phase 786 D2: counts that decide about an alarm and must survive a restart, one row per name
-- (app-check:<build>, app-check:other, app-check-proof:<app id>). No person, IP, phone or token is stored.
CREATE TABLE watch_state (
    name              VARCHAR(160) PRIMARY KEY CHECK (name <> ''),
    last_ok_at        TIMESTAMPTZ,
    streak            INTEGER NOT NULL DEFAULT 0 CHECK (streak >= 0),
    streak_started_at TIMESTAMPTZ,
    last_refused_at   TIMESTAMPTZ,
    ok_count          BIGINT NOT NULL DEFAULT 0 CHECK (ok_count >= 0),
    refused_count     BIGINT NOT NULL DEFAULT 0 CHECK (refused_count >= 0),
    last_alert_at     TIMESTAMPTZ
);
