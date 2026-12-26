-- Phase 671 (B671) — social sign-in identity model.
-- password_hash becomes nullable: a social-only account has no password (readers hardened in B672).
ALTER TABLE users ALTER COLUMN password_hash DROP NOT NULL;

CREATE TABLE user_identity (
  id                      UUID PRIMARY KEY,
  user_id                 UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  provider                VARCHAR(16) NOT NULL CHECK (provider IN ('GOOGLE','APPLE')),
  subject                 VARCHAR(255) NOT NULL,
  email                   VARCHAR(320),            -- provider snapshot, display only (AUTH-103)
  email_verified          BOOLEAN NOT NULL DEFAULT FALSE,
  is_private_email        BOOLEAN NOT NULL DEFAULT FALSE,   -- Apple relay
  email_relay_disabled    BOOLEAN NOT NULL DEFAULT FALSE,   -- Apple email-disabled event
  apple_refresh_token_enc BYTEA,                   -- AES-GCM, B674
  created_at              TIMESTAMPTZ NOT NULL DEFAULT now(),
  updated_at              TIMESTAMPTZ NOT NULL DEFAULT now(),
  last_login_at           TIMESTAMPTZ,
  CONSTRAINT ux_user_identity_provider_subject UNIQUE (provider, subject),
  CONSTRAINT ux_user_identity_user_provider UNIQUE (user_id, provider)
);
