package com.beautica.notification.entity;

/**
 * Domain event types that may appear in the notification outbox.
 *
 * <p>Values must match the DB CHECK constraint {@code chk_outbox_event}
 * defined in {@code V32__create_notification_outbox.sql} and last widened in
 * {@code V243} (via {@code V94}, {@code V109}, {@code V131}, {@code V156}, {@code V161}, {@code V184}, {@code V223},
 * {@code V238}, {@code V240}) — keep this enum in
 * lockstep with the current CHECK, not just the V32 original.
 * Any divergence causes an {@link IllegalArgumentException} during Hibernate hydration.
 *
 * <p>Using a typed enum instead of a raw {@code String} prevents unknown event names
 * from reaching the outbox and makes exhaustive-switch analysis possible at compile time.
 */
public enum OutboxEventType {

    /** A new booking has been created and auto-confirmed (track 24.x — no approval step). */
    NEW_BOOKING,

    /** An existing booking changed status (e.g. CONFIRMED → COMPLETED). */
    STATUS_CHANGED,

    /** A client cancelled a confirmed booking. */
    CLIENT_CANCELLED,

    /** A salon owner or admin sent an invite to a new master or admin. */
    INVITE,

    /**
     * A client moved an existing CONFIRMED booking to a new time (Phase 19.2). Per the track
     * 24.x auto-confirm state machine the booking stays CONFIRMED at the new time — the
     * provider (master / salon-admin) is simply notified of the new time.
     */
    BOOKING_RESCHEDULED,

    /** A booking was completed; prompt the client to leave a rating + comment (Phase 18.1). */
    REVIEW_REQUESTED,

    /**
     * Nudges the PROVIDER (never the client) that an elapsed {@code CONFIRMED} booking is still
     * awaiting closure (Phase 29.5 — see {@code com.beautica.booking.domain.BookingClosureRule}).
     * This is a work-queue reminder, not a status transition: nothing that enqueues or drains this
     * event may ever write {@code bookings.status} — see {@code ClosureReminderArchitectureTest}.
     */
    CLOSURE_REMINDER,

    /**
     * Notifies the CLIENT (or guest) that the SALON they had a future booking with was deleted by
     * its owner and the booking was auto-declined (Phase 269/293). One entry per affected VISIT,
     * never per booking (D12) — {@code aggregate_id} is the representative booking of the visit
     * (lowest {@code starts_at}, tied on {@code id}), deduplicated on
     * {@code coalesce(appointment_id, id)} exactly like the locked one-SMS-per-visit rule
     * (Phase 260 / 22.13). See {@code SalonService#deactivateSalon} and
     * {@code BookingService#declineFutureConfirmedBookingsForSalonClosure}.
     */
    SALON_CLOSED,

    /**
     * Notifies the CLIENT (or guest) that the MASTER they had a future booking with was removed
     * from the salon and the booking was auto-declined (Phase 298). One entry per affected VISIT,
     * never per booking — same D12 per-visit contract as {@link #SALON_CLOSED} — {@code
     * aggregate_id} is the representative booking of the visit (lowest {@code starts_at}, tied on
     * {@code id}), deduplicated on {@code coalesce(appointment_id, id)}.
     *
     * <p>Deliberately NOT a reuse of {@link #SALON_CLOSED}: the salon did not close, only the
     * master left it, and the two facts must never be conflated in billable client-facing copy.
     * See {@code SalonService#removeMaster} and
     * {@code BookingService#declineFutureConfirmedBookingsForMasterRemoval}.
     */
    MASTER_REMOVED,

    /**
     * One Android push for ONE in-app feed row (Phase 339). {@code aggregate_id} is the
     * {@code in_app_notification.id}; the row carries NO payload — ids only, the title/body are
     * rendered at send time by {@code InAppPushDispatcher} so nothing personal sits in the outbox.
     *
     * <p>Written ONLY by the data-modifying-CTE twins in {@code InAppNotificationRepository}, in the
     * same statement as the feed row (a deduplicated feed row never enqueues a push), and ONLY when
     * {@code FIREBASE_ENABLED=true} — prod stays dark with zero outbox churn. Widened into the CHECK
     * by {@code V184__outbox_event_type_inapp_push.sql}.
     */
    INAPP_PUSH,

    /**
     * Phase 431 — the PERFORMING master's "the salon moved your booking" e-mail. Its own row (own
     * retry state), enqueued beside the client/guest {@link #BOOKING_RESCHEDULED} row only when the
     * master is not the actor. Payload {@code {"actorUserId":"<uuid>"}}; aggregate = booking id.
     */
    MASTER_BOOKING_RESCHEDULED,

    /**
     * Phase 431 — the PERFORMING master's "the salon cancelled your booking / visit" e-mail. Its own
     * row beside the client/guest {@link #STATUS_CHANGED} row of a provider decline, only when the
     * master is not the actor. Payload {@code {"actorUserId":"<uuid>"}}; aggregate = booking id (the
     * visit's first item for a whole-visit decline).
     */
    MASTER_BOOKING_DECLINED,

    /**
     * Phase 491 — the REQUESTER's e-mail that an admin approved or rejected their category request or
     * service-type suggestion (NTF-35). One row per decision, in the decision transaction. {@code
     * aggregate_id} is the requester's user id ({@code platform_categories.id} is a BIGINT); the payload
     * holds ids and the flag only — {@code kind}, {@code requestId}, {@code approved},
     * {@code recipientUserId}. The name and the admin's reason are read at drain time, so no free text
     * sits in the outbox. Widened into the CHECK by {@code V238__outbox_event_type_request_decided.sql}.
     */
    REQUEST_DECIDED,

    /**
     * Phase 494 — a REGISTERED client's 24 h or 2 h reminder e-mail for one APP booking (NTF-47). One row per
     * booking, never per visit (NTF-D11), enqueued by {@code BookingReminderJob} in the same transaction as the
     * {@code reminder_sent} / {@code reminder_2h_sent} claim. {@code aggregate_id} is the booking id; the payload
     * holds ids only — {@code bookingId}, {@code kind} ({@link com.beautica.notification.service.ReminderKind}) and
     * {@code claimedAt} (epoch seconds of the claiming sweep tick).
     * The drain re-reads the booking and skips a no-longer-due one. Widened into the CHECK by
     * {@code V240__registered_booking_reminders.sql}.
     */
    BOOKING_REMINDER,

    /**
     * Phase 496 (NTF-49) — the registered client's own receipt (+ CANCEL .ics) for cancelling ONE booking in the app.
     * Its own row beside the master's {@link #CLIENT_CANCELLED} row (audit-fix cycle 1): each recipient keeps its own
     * retry state, so a failed receipt never re-sends the master's e-mail. Enqueued solely by the authenticated client
     * self-cancel, one row per booking (NTF-D11); no payload, aggregate = booking id. Widened into the CHECK by
     * {@code V243__outbox_event_type_client_receipts.sql}.
     */
    CLIENT_CANCEL_RECEIPT,

    /**
     * Phase 496 (NTF-49) — the registered client's own «ви перенесли запис» receipt (+ REQUEST .ics) for a
     * client-initiated reschedule. Its own row beside the master's client-initiated {@link #BOOKING_RESCHEDULED} row
     * (audit-fix cycle 1, same reason as {@link #CLIENT_CANCEL_RECEIPT}); no payload, aggregate = booking id. The drain
     * skips it once the booking left {@code CONFIRMED}. Widened into the CHECK by V243.
     */
    CLIENT_RESCHEDULE_RECEIPT,

    /**
     * Phase 772 (D15) — one Telegram message for one feed row ({@code aggregate_id} = the feed row id). Admitted by
     * V290; written by the feed fan-out statements of {@code InAppNotificationRepository}, sent by
     * {@code TelegramAccountDispatcher}. At most once: a stranded row is dead-lettered.
     */
    INAPP_TELEGRAM,

    /**
     * Phase 772 (D11) — the security-notice e-mail of a new account Telegram link; {@code aggregate_id} = the user id,
     * no payload. Widened into the CHECK by V290.
     */
    TELEGRAM_LINKED_EMAIL
}
