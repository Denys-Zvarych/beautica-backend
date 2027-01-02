-- non-destructive
-- Reason: one nullable column without a default on telegram_links; no rewrite, no scan.
-- Phase 772 (D30): when the number's SIM was last proven for this chat, written by the phone share itself.
SET LOCAL lock_timeout = '3s';
ALTER TABLE telegram_links ADD COLUMN sms_proved_at timestamptz;
COMMENT ON COLUMN telegram_links.sms_proved_at IS
    'Phase 772 D30: creation time of the SMS-confirmed LINK booking whose page made the link; NULL = no proof';
