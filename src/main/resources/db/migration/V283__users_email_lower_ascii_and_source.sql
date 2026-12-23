-- non-destructive
-- Reason: every ADD CHECK is on a column added NULL by this file, or on emails this file lower-cases first (the previous app already writes lower-cased emails).
-- B689 (D2) — the Google / Apple email can become the notifications email.
-- users.email is lower-cased (ASCII, locale-free: Postgres lower() follows the DB ctype) and pinned by CHECK. No
-- NOT VALID branch: Postgres checks a NOT VALID constraint on every UPDATE of an existing row.
-- A lock timeout rolls the whole file back (nothing written): redeploy at a quiet hour.
SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '60s';

-- Case-variant duplicates must be resolved by hand. WHERE email IS NOT NULL is load-bearing: phone-only accounts.
DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM users WHERE email IS NOT NULL
               GROUP BY translate(email, 'ABCDEFGHIJKLMNOPQRSTUVWXYZ', 'abcdefghijklmnopqrstuvwxyz')
               HAVING count(*) > 1) THEN
        RAISE EXCEPTION 'V283: case-variant duplicate emails, resolve by hand';
    END IF;
END $$;

UPDATE users
SET email = translate(email, 'ABCDEFGHIJKLMNOPQRSTUVWXYZ', 'abcdefghijklmnopqrstuvwxyz')
WHERE email <> translate(email, 'ABCDEFGHIJKLMNOPQRSTUVWXYZ', 'abcdefghijklmnopqrstuvwxyz');

ALTER TABLE users
    ADD CONSTRAINT users_email_lower_ascii
        CHECK (email = translate(email, 'ABCDEFGHIJKLMNOPQRSTUVWXYZ', 'abcdefghijklmnopqrstuvwxyz')),
    -- which provider manages users.email; NULL = set by the user, or none
    ADD COLUMN email_source VARCHAR(16)
        CONSTRAINT users_email_source_check CHECK (email_source IN ('GOOGLE', 'APPLE')),
    -- the confirmed email the user had when a provider took over (restored on release)
    ADD COLUMN manual_email VARCHAR(255)
        CONSTRAINT users_manual_email_lower_ascii
            CHECK (manual_email = translate(manual_email, 'ABCDEFGHIJKLMNOPQRSTUVWXYZ', 'abcdefghijklmnopqrstuvwxyz')),
    ADD CONSTRAINT users_manual_email_needs_source
        CHECK (manual_email IS NULL OR email_source IS NOT NULL),
    ADD CONSTRAINT users_managed_email_confirmed
        CHECK (email_source IS NULL OR (email IS NOT NULL AND email_verified));
