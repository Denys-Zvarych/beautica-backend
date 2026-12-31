-- non-destructive
-- Reason: validates the four V291 NOT VALID CHECKs, which every existing row satisfies (V291 only added the SECURITY_TELEGRAM_LINKED literal and branch).
-- Phase 772 — VALIDATE half of the V291 NOT VALID / VALIDATE split (V285 + V286 house style).
SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '5min';

ALTER TABLE in_app_notification VALIDATE CONSTRAINT in_app_notification_type_chk;
ALTER TABLE in_app_notification VALIDATE CONSTRAINT in_app_notification_shape_chk;
ALTER TABLE in_app_notification VALIDATE CONSTRAINT in_app_notification_dedup_key_chk;
ALTER TABLE in_app_notification VALIDATE CONSTRAINT in_app_notification_masked_contact_chk;
