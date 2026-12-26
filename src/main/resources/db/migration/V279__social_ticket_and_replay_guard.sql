-- Phase 671 (B671) — short-lived social tickets bound to a purpose, and the single-use replay guard.
CREATE TABLE social_signup_ticket (
  id                      UUID PRIMARY KEY,
  token_hash              CHAR(64) NOT NULL UNIQUE,   -- sha256 of the opaque ticket (TokenGenerator.hash)
  purpose                 VARCHAR(16) NOT NULL CHECK (purpose IN ('SIGNUP','ACCOUNT_EXISTS')),
  matched_user_id         UUID REFERENCES users(id) ON DELETE CASCADE,  -- set iff ACCOUNT_EXISTS
  provider                VARCHAR(16) NOT NULL CHECK (provider IN ('GOOGLE','APPLE')),
  subject                 VARCHAR(255) NOT NULL,
  email                   VARCHAR(320),
  email_verified          BOOLEAN NOT NULL DEFAULT FALSE,
  is_private_email        BOOLEAN NOT NULL DEFAULT FALSE,
  given_name              VARCHAR(100),
  family_name             VARCHAR(100),
  apple_refresh_token_enc BYTEA,
  failed_attempts         INT NOT NULL DEFAULT 0,     -- link-login wrong passwords; burned at 5
  expires_at              TIMESTAMPTZ NOT NULL,       -- created + 15 min
  consumed_at             TIMESTAMPTZ,
  created_at              TIMESTAMPTZ NOT NULL DEFAULT now(),
  CONSTRAINT ck_social_ticket_hash CHECK (token_hash ~ '^[0-9a-f]{64}$'),
  CONSTRAINT ck_social_ticket_failed_attempts CHECK (failed_attempts >= 0),
  CONSTRAINT ck_social_ticket_match CHECK ((purpose = 'ACCOUNT_EXISTS') = (matched_user_id IS NOT NULL))
);
CREATE INDEX ix_social_signup_ticket_expires ON social_signup_ticket (expires_at);
-- ON DELETE CASCADE from users scans this column; partial because only ACCOUNT_EXISTS tickets set it.
CREATE INDEX ix_social_signup_ticket_matched_user ON social_signup_ticket (matched_user_id) WHERE matched_user_id IS NOT NULL;

CREATE TABLE auth_replay_guard (
  key_hash   CHAR(64) NOT NULL,
  kind       VARCHAR(24) NOT NULL,   -- GOOGLE_ID_TOKEN | APPLE_ID_TOKEN | APPLE_NONCE | APPLE_EVENT
  expires_at TIMESTAMPTZ NOT NULL,
  PRIMARY KEY (kind, key_hash),
  CONSTRAINT ck_auth_replay_guard_kind CHECK (kind IN ('GOOGLE_ID_TOKEN','APPLE_ID_TOKEN','APPLE_NONCE','APPLE_EVENT')),
  CONSTRAINT ck_auth_replay_guard_hash CHECK (key_hash ~ '^[0-9a-f]{64}$')
);
CREATE INDEX ix_auth_replay_guard_expires ON auth_replay_guard (expires_at);
