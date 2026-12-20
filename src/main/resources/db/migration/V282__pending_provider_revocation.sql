-- B674 (D7) — retried queue of provider refresh-token revocations (Apple /auth/revoke). A row is enqueued in the same
-- transaction as the unlink / account deletion / expired-ticket sweep that makes the token unneeded, so a revocation
-- never blocks the delete. No user_id: the row outlives the user row and holds no PII beyond the AES-GCM sealed token
-- and the AES-GCM sealed Apple sub (subject_enc, ruling M1: the job checks, just before the POST, that no identity or
-- redeemable ticket holds the same sub, because Apple's revoke ends the whole authorization).
CREATE TABLE pending_provider_revocation (
  id              UUID PRIMARY KEY,
  provider        VARCHAR(16)  NOT NULL CHECK (provider IN ('APPLE')),
  client_id       VARCHAR(255) NOT NULL,
  token_enc       BYTEA        NOT NULL,
  subject_enc     BYTEA        NOT NULL,
  token_type_hint VARCHAR(16)  NOT NULL DEFAULT 'refresh_token' CHECK (token_type_hint IN ('refresh_token')),
  attempts        INT          NOT NULL DEFAULT 0 CHECK (attempts >= 0),
  next_attempt_at TIMESTAMPTZ  NOT NULL,
  created_at      TIMESTAMPTZ  NOT NULL DEFAULT now()
);

-- The claim query: WHERE next_attempt_at <= now() ORDER BY next_attempt_at.
CREATE INDEX ix_pending_provider_revocation_next ON pending_provider_revocation (next_attempt_at);

-- DV1: the client ID (bundle ID) the Apple refresh token was issued to, from the verified token's `aud`. Revocation
-- must use it (Apple /auth/revoke client_id and client_secret `sub`), not whichever client ID is configured first.
-- Nullable: no row carries a token yet (the flag has been off since V278), the CHECK is the real invariant.
-- non-destructive
-- both CHECKs are on apple_client_id, added NULL in this file; apple_refresh_token_enc was never written before B674, so no row or old-release write can violate them
ALTER TABLE user_identity
  ADD COLUMN apple_client_id VARCHAR(255),
  ADD CONSTRAINT ck_user_identity_apple_client_id
    CHECK (apple_refresh_token_enc IS NULL OR apple_client_id IS NOT NULL);

ALTER TABLE social_signup_ticket
  ADD COLUMN apple_client_id VARCHAR(255),
  ADD CONSTRAINT ck_social_signup_ticket_apple_client_id
    CHECK (apple_refresh_token_enc IS NULL OR apple_client_id IS NOT NULL);
