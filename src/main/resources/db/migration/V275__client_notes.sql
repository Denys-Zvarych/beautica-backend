-- Phase 622 (CLI-105..111, MED-66, SUP-78) — provider-private client notes, stage 1 (independent master).
--
-- One note per booking (UNIQUE booking_id). The performing master is the booking's master_id, so no master column.
-- salon_id is NULL for every row written in phase 622 (set from the booking in the salon stage, 624).
-- author_user_id is SET NULL on user delete: a departed salon master's note stays (624).
-- text_sealed holds 'v1:<base64>' (AES-256-GCM, CLIENT_NOTE_KEY, bound to the row id); the plaintext never reaches the DB.
-- "text or photo" is a service rule (it spans two tables), pinned by tests, not a CHECK.

-- Lock guard (same values and rationale as V138 / V118 / V119 / V121 / V128 / V137): the FKs below take a SHARE ROW
-- EXCLUSIVE lock on bookings / users / salons while they are added, so a long wait would queue live traffic behind this
-- migration. lock_timeout makes the lock wait fail fast (5s) instead of eating the statement budget; statement_timeout
-- bounds the whole migration. SET LOCAL: scoped to Flyway's per-migration transaction, never leaks to the pooled
-- connection.
SET LOCAL lock_timeout = '5s';
SET LOCAL statement_timeout = '1min';

CREATE TABLE client_notes (
    id             uuid        PRIMARY KEY,
    booking_id     uuid        NOT NULL UNIQUE REFERENCES bookings (id) ON DELETE CASCADE,
    salon_id       uuid        NULL REFERENCES salons (id) ON DELETE CASCADE,
    author_user_id uuid        NULL REFERENCES users (id) ON DELETE SET NULL,
    text_sealed    text        NULL,
    version        bigint      NOT NULL DEFAULT 0,
    created_at     timestamptz NOT NULL DEFAULT now(),
    updated_at     timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT chk_client_notes_text_sealed_format
        CHECK (text_sealed IS NULL OR text_sealed LIKE 'v1:%')
);

CREATE INDEX idx_client_notes_author ON client_notes (author_user_id);
CREATE INDEX idx_client_notes_salon ON client_notes (salon_id) WHERE salon_id IS NOT NULL;

CREATE TABLE client_note_photos (
    id           uuid        PRIMARY KEY,
    note_id      uuid        NOT NULL REFERENCES client_notes (id) ON DELETE CASCADE,
    position     smallint    NOT NULL CHECK (position IN (0, 1)),
    object_key   text        NOT NULL UNIQUE,
    content_type text        NOT NULL,
    size_bytes   integer     NOT NULL,
    created_at   timestamptz NOT NULL DEFAULT now(),
    UNIQUE (note_id, position),
    CONSTRAINT chk_client_note_photos_key_format
        CHECK (object_key ~ '^client-notes/[0-9a-f-]+/[0-9a-f-]+\.(jpg|png|webp)$'),
    CONSTRAINT chk_client_note_photos_content_type
        CHECK (content_type IN ('image/jpeg', 'image/png', 'image/webp')),
    CONSTRAINT chk_client_note_photos_size
        CHECK (size_bytes > 0)
);

-- External-storage contract: object_key points into the PRIVATE R2 bucket. ON DELETE CASCADE removes the rows only,
-- so every delete path (author delete, client erase, guest anonymisation, master self-delete) reads the keys first
-- and purges them after commit (ClientNoteService#deleteForBookings, AfterCommitBlobPurger).
