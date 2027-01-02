-- non-destructive
-- Reason: chk_outbox_event is re-added as a strict superset (every prior value kept, two new values).
--
-- V291 — Phase 772: INAPP_TELEGRAM (one Telegram message for one feed row; aggregate = feed-row id) and
-- TELEGRAM_LINKED_EMAIL (the security notice e-mail of a new account link; aggregate = user id, no payload).
-- Same shape as V243: notification_outbox is a small, swept table; lock_timeout bounds the wait.
-- Rollback image: the previous app never writes either new value.
SET LOCAL lock_timeout = '5s';

ALTER TABLE notification_outbox DROP CONSTRAINT IF EXISTS chk_outbox_event;

ALTER TABLE notification_outbox
    ADD CONSTRAINT chk_outbox_event CHECK (
        event_type IN ('NEW_BOOKING','STATUS_CHANGED','CLIENT_CANCELLED','INVITE',
                       'BOOKING_RESCHEDULED','REVIEW_REQUESTED','CLOSURE_REMINDER','SALON_CLOSED',
                       'MASTER_REMOVED','INAPP_PUSH',
                       'MASTER_BOOKING_RESCHEDULED','MASTER_BOOKING_DECLINED',
                       'REQUEST_DECIDED','BOOKING_REMINDER',
                       'CLIENT_CANCEL_RECEIPT','CLIENT_RESCHEDULE_RECEIPT',
                       'INAPP_TELEGRAM','TELEGRAM_LINKED_EMAIL'));
