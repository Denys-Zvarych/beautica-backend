-- non-destructive
-- Reason: two new tables with their own indexes; nothing existing changes, the previous build never reads them.
-- Phase 772: Telegram links that belong to an account (guest links stay in telegram_links / telegram_link_tokens).
SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '15s';
CREATE TABLE telegram_account_links (
    user_id           uuid        PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
    phone_hash        bytea       NOT NULL,
    chat_id           bigint      NOT NULL,
    status            varchar(16) NOT NULL,
    linked_at         timestamptz NOT NULL,
    status_changed_at timestamptz NOT NULL,
    CONSTRAINT ux_tg_account_links_chat       UNIQUE (chat_id),
    CONSTRAINT chk_tg_account_link_status     CHECK (status IN ('ACTIVE', 'BLOCKED')),
    CONSTRAINT chk_tg_account_link_phone_hash CHECK (octet_length(phone_hash) = 32)
);
CREATE INDEX idx_tg_account_links_blocked ON telegram_account_links(status_changed_at) WHERE status = 'BLOCKED';

CREATE TABLE telegram_account_link_tokens (
    token_hash      bytea       PRIMARY KEY,
    user_id         uuid        NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    booking_id      uuid, -- foreign key in V290
    expires_at      timestamptz NOT NULL,
    claimed_chat_id bigint,
    claimed_at      timestamptz,
    finished_at     timestamptz,
    question_phone_hash      bytea,       -- both set = question of D25
    question_phone_proved_at timestamptz,
    created_at      timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT chk_tg_account_token_claim      CHECK ((claimed_chat_id IS NULL) = (claimed_at IS NULL)),
    CONSTRAINT chk_tg_account_token_finished   CHECK (finished_at IS NULL OR claimed_at IS NOT NULL),
    CONSTRAINT chk_tg_account_token_hash_len   CHECK (octet_length(token_hash) = 32),
    CONSTRAINT chk_tg_account_token_question_pair CHECK ((question_phone_hash IS NULL) = (question_phone_proved_at IS NULL)),
    CONSTRAINT chk_tg_account_token_question   CHECK (question_phone_hash IS NULL
        OR (octet_length(question_phone_hash) = 32 AND claimed_chat_id IS NOT NULL AND booking_id IS NULL AND finished_at IS NULL))
);
CREATE INDEX idx_tg_account_tokens_user    ON telegram_account_link_tokens(user_id);
CREATE INDEX idx_tg_account_tokens_booking ON telegram_account_link_tokens(booking_id) WHERE booking_id IS NOT NULL;
CREATE INDEX idx_tg_account_tokens_chat    ON telegram_account_link_tokens(claimed_chat_id) WHERE claimed_chat_id IS NOT NULL;
CREATE INDEX idx_tg_account_tokens_expiry  ON telegram_account_link_tokens(expires_at);
CREATE UNIQUE INDEX ux_tg_account_question_chat ON telegram_account_link_tokens(claimed_chat_id) WHERE question_phone_hash IS NOT NULL;
CREATE UNIQUE INDEX ux_tg_account_question_user ON telegram_account_link_tokens(user_id) WHERE question_phone_hash IS NOT NULL;
