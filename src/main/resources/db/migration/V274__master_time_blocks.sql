-- Phase 611 — master calendar notes (SCH-70..73): a private description plus an instant range [starts_at, ends_at)
-- on one master; while a row exists no slot overlapping it is offered or accepted (merged into the slot busy
-- intervals and the post-lock overlap checks). Never exposed to clients. Hard deletes; rows die with the master.
-- New table only: no lock on hot tables beyond the FK validation on an empty table. Lock guard, house pattern
-- (V138/V272/V273).
SET LOCAL lock_timeout = '5s';
SET LOCAL statement_timeout = '60s';

CREATE TABLE master_time_blocks (
    id          UUID         PRIMARY KEY DEFAULT gen_random_uuid(),
    master_id   UUID         NOT NULL REFERENCES masters (id) ON DELETE CASCADE,
    starts_at   TIMESTAMPTZ  NOT NULL,
    ends_at     TIMESTAMPTZ  NOT NULL,
    description VARCHAR(200) NOT NULL,
    created_by  UUID         REFERENCES users (id) ON DELETE SET NULL,
    created_at  TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at  TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT chk_master_time_blocks_range CHECK (ends_at > starts_at),
    CONSTRAINT chk_master_time_blocks_description CHECK (char_length(btrim(description)) BETWEEN 1 AND 200),
    -- No control characters (tab, LF and CR stay allowed): matches the request-side @Pattern.
    CONSTRAINT chk_master_time_blocks_description_chars CHECK (description !~ '[\x01-\x08\x0B\x0C\x0E-\x1F\x7F]')
);

-- Overlap reads: WHERE master_id = ? AND starts_at < ? AND ends_at > ?. Leading with ends_at bounds the scan to notes
-- ending after the window start, so a master's expired history is never walked; starts_at rides along for the filter.
CREATE INDEX idx_master_time_blocks_master_range ON master_time_blocks (master_id, ends_at, starts_at);

-- FK column used by ON DELETE SET NULL.
CREATE INDEX idx_master_time_blocks_created_by ON master_time_blocks (created_by) WHERE created_by IS NOT NULL;
