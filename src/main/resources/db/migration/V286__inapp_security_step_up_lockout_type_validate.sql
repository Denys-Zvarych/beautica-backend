-- non-destructive
-- Reason: validates the four V285 NOT VALID CHECKs, which every existing row satisfies (V285 only added the SECURITY_STEP_UP_LOCKOUT literal and branch).
-- B689 — VALIDATE half of the V285 NOT VALID / VALIDATE split (V280 + V281 house style).
SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '5min';

ALTER TABLE in_app_notification VALIDATE CONSTRAINT in_app_notification_type_chk;
ALTER TABLE in_app_notification VALIDATE CONSTRAINT in_app_notification_shape_chk;
ALTER TABLE in_app_notification VALIDATE CONSTRAINT in_app_notification_dedup_key_chk;
ALTER TABLE in_app_notification VALIDATE CONSTRAINT in_app_notification_masked_contact_chk;
