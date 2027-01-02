-- contract-of: V289
-- Why contract-of V289: the flagged step is a foreign key on V289's telegram_account_link_tokens. The table is new and
-- empty and the previous build never uses it, so a rollback to that build on this schema is safe.
-- Phase 772: apart from V289 so that no transaction locks both users and bookings (a live booking could deadlock).
SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '15s';
ALTER TABLE telegram_account_link_tokens
    ADD CONSTRAINT fk_tg_account_tokens_booking
        FOREIGN KEY (booking_id) REFERENCES bookings(id) ON DELETE CASCADE;
