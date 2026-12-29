-- Phase 770: copy the client's note from the appointment to its bookings (BOOK-40, GST-21).
-- Skips anonymised guest rows (GST-51) and bookings of deleted accounts. updated_at stays: it is the .ics SEQUENCE.
-- Row locks only, taken in id order. Idempotent.
SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '15s';

WITH target AS MATERIALIZED (
    SELECT b.id, a.client_comment
      FROM bookings b
      JOIN appointments a ON a.id = b.appointment_id
     WHERE a.client_comment IS NOT NULL
       AND b.client_comment IS NULL
       AND b.guest_pii_anonymised_at IS NULL
       AND b.client_detached_at IS NULL
       AND a.client_detached_at IS NULL
       AND a.client_id IS NOT DISTINCT FROM b.client_id
     ORDER BY b.id
       FOR NO KEY UPDATE OF b
)
UPDATE bookings b
   SET client_comment = t.client_comment
  FROM target t
 WHERE b.id = t.id;
