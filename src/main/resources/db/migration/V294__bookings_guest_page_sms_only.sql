-- non-destructive
-- Reason: one nullable column on bookings, its default set by a second statement; no rewrite, no scan.
-- Phase 772 (D30): true = the address of this booking's guest page never went to a Telegram chat. Rows older than
-- the release stay NULL (= unknown = no SIM proof). Two statements on purpose: ADD COLUMN ... DEFAULT true would
-- fill the old rows too. New rows of the previous build get the default.
SET LOCAL lock_timeout = '3s';
ALTER TABLE bookings ADD COLUMN guest_page_sms_only boolean;
ALTER TABLE bookings ALTER COLUMN guest_page_sms_only SET DEFAULT true;
COMMENT ON COLUMN bookings.guest_page_sms_only IS
    'Phase 772 D30: false once the guest page address went to a Telegram chat; NULL = unknown (no SIM proof)';
