-- Phase 589 (B589) — review-account flag (AUTH-90). Marks the Google Play reviewer accounts so the booking wall
-- (BOOK-90, GST-89, CLI-103, CLI-104) can keep them apart from real users. Set ONLY by operator SQL after deploy;
-- the JPA mapping is read-only and no DTO carries it.
-- Non-destructive: ADD COLUMN with a constant DEFAULT is metadata-only on PostgreSQL 11+ (no table rewrite, brief
-- ACCESS EXCLUSIVE lock). Lock guard, house pattern (V138/V272): fail fast at 5s instead of queueing behind traffic.
-- Deterministic and replay-safe on a clean DB: every row gets false.
SET LOCAL lock_timeout = '5s';
SET LOCAL statement_timeout = '60s';

ALTER TABLE users ADD COLUMN is_review_account BOOLEAN NOT NULL DEFAULT false;

-- Tiny partial index (a handful of rows): the provider client list / card wall (CLI-104) reads "all flagged users" as a
-- hashed subplan; this keeps that read off the users heap. Plain CREATE INDEX: the index is empty, so it builds instantly.
CREATE INDEX ix_users_is_review_account ON users (id) WHERE is_review_account;
