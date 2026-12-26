-- non-destructive
-- Reason: validates the four V280 NOT VALID CHECKs, which every existing row satisfies (V280 only added the SECURITY_IDENTITY_LINKED / SECURITY_IDENTITY_UNLINKED literals and branches).
-- B672 (D14) — VALIDATE half of the V280 NOT VALID / VALIDATE split (V256 + V257 house style).
-- VALIDATE CONSTRAINT takes SHARE UPDATE EXCLUSIVE on in_app_notification: the scan blocks neither readers nor
-- writers. Each statement is its own scan.
SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '5min';

ALTER TABLE in_app_notification VALIDATE CONSTRAINT in_app_notification_type_chk;
ALTER TABLE in_app_notification VALIDATE CONSTRAINT in_app_notification_shape_chk;
ALTER TABLE in_app_notification VALIDATE CONSTRAINT in_app_notification_dedup_key_chk;
ALTER TABLE in_app_notification VALIDATE CONSTRAINT in_app_notification_masked_contact_chk;
