-- Phase 627 (MED-71, SUP-77) — durable retry queue for private (client-note) blob deletes.
-- Rows are inserted in the transaction that dereferences the key; deleted when R2 confirms.
SET LOCAL lock_timeout = '5s';
SET LOCAL statement_timeout = '1min';

CREATE TABLE private_blob_purge (
    key             VARCHAR(1024) PRIMARY KEY,               -- S3 key max = 1024 bytes
    enqueued_at     TIMESTAMPTZ   NOT NULL DEFAULT now(),
    attempts        INTEGER       NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    next_attempt_at TIMESTAMPTZ   NOT NULL,
    last_error      VARCHAR(200),
    -- mirrors client_note_photo.object_key (V275): only well-formed private client-note keys are ever queued
    CONSTRAINT chk_private_blob_purge_key_format CHECK (key ~ '^client-notes/[0-9a-f-]+/[0-9a-f-]+\.(jpg|png|webp)$')
);

CREATE INDEX idx_private_blob_purge_next_attempt ON private_blob_purge (next_attempt_at);
