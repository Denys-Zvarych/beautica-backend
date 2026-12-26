-- non-destructive
-- Reason: additive columns only (one with a constant default).
-- B689 (D2 step 7) — per-identity adoption refusal and Apple relay event ordering. One table per file.
SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '60s';

ALTER TABLE user_identity
    ADD COLUMN email_adoption_blocked BOOLEAN NOT NULL DEFAULT FALSE,
    ADD COLUMN email_relay_event_at TIMESTAMPTZ;
