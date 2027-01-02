package com.beautica.notification.inapp.repository;

import com.beautica.notification.inapp.entity.InAppNotification;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.UUID;

/**
 * Data access for the in-app notification feed (phase 332). Every write here is a bulk
 * {@code UPDATE}/{@code INSERT ... ON CONFLICT} — this table is never mutated through
 * {@code save()} on a loaded {@link InAppNotification} instance, so there is no
 * {@code findById}-then-{@code save} round trip anywhere in this interface.
 *
 * <p>Extends the bare {@link Repository} marker, not {@code JpaRepository} (audit-fix cycle 1,
 * finding 6, §B/IDOR territory): {@code JpaRepository} would inherit unscoped
 * {@code findById}/{@code findAll}/{@code deleteById}, none of which check
 * {@code recipient_user_id} against the caller — a latent "read/delete anyone's notification by
 * guessing its id" bug waiting for a careless call site. Every method below is either scoped to a
 * recipient explicitly, or is an aggregate/insert/delete that does not expose another user's row.
 */
public interface InAppNotificationRepository extends Repository<InAppNotification, UUID> {

    /**
     * The recipient's feed, newest first — rides {@code in_app_notification_feed_idx}
     * {@code (recipient_user_id, created_at DESC, id DESC)}. {@code id DESC} breaks ties
     * deterministically when two rows share a {@code created_at} (same-millisecond writes inside
     * one visit-level transaction).
     */
    Page<InAppNotification> findByRecipientUserIdOrderByCreatedAtDescIdDesc(
            UUID recipientUserId, Pageable pageable);

    /**
     * The bell red-dot count — rides the partial index {@code in_app_notification_unread_idx}
     * {@code (recipient_user_id) WHERE read_at IS NULL}.
     */
    long countByRecipientUserIdAndReadAtIsNull(UUID recipientUserId);

    /**
     * Phase 334 — the bell red-dot count, bounded at the SOURCE rather than merely clamped after a
     * full {@code COUNT(*)}: the driving subquery stops scanning
     * {@code in_app_notification_unread_idx} at 100 matched rows, so a recipient with an
     * unbounded backlog never pays for more than a 100-row index scan. {@code
     * NotificationFeedService#unreadCount} clamps the result to 99 (so the wire value never
     * silently implies "exactly 100" — the true count could be higher).
     */
    @Query(value = """
            SELECT COUNT(*) FROM (
                SELECT 1 FROM in_app_notification
                 WHERE recipient_user_id = :recipientUserId AND read_at IS NULL
                 LIMIT 100
            ) capped
            """, nativeQuery = true)
    long countUnreadCapped(@Param("recipientUserId") UUID recipientUserId);

    /**
     * Marks a single item read, scoped to its owning recipient so one user can never mark another
     * user's item read by guessing an id (Anti-Bug §B territory: this is the ownership guard, not
     * the caller's principal check). A no-op ({@code 0} rows) if the id does not exist, belongs to
     * someone else, or is already read.
     *
     * <p>{@code clearAutomatically = true}: a bulk JPQL {@code UPDATE} writes straight to the DB and
     * does not touch the persistence context, so an {@link InAppNotification} the caller already
     * loaded in the SAME transaction (e.g. an ownership check right before this call) would keep
     * reading a stale, pre-update {@code readAt} from Hibernate's first-level cache on any later
     * {@code findById} unless the context is cleared here.
     *
     * @return {@code 1} if this call marked the row read, {@code 0} otherwise
     */
    @Modifying(clearAutomatically = true)
    @Query("""
            UPDATE InAppNotification n
               SET n.readAt = :now
             WHERE n.id = :id
               AND n.recipientUserId = :recipientUserId
               AND n.readAt IS NULL
            """)
    int markRead(@Param("id") UUID id, @Param("recipientUserId") UUID recipientUserId, @Param("now") Instant now);

    /**
     * Marks every still-unread item created at or before {@code upTo} read, for one recipient —
     * the "mark all read" action. {@code upTo} is the client's page-load cutoff so an item that
     * arrives concurrently (e.g. a new booking notification, written after the client opened the
     * feed) is NOT swept up as read before the client ever saw it.
     *
     * <p>{@code clearAutomatically = true} — same reason as {@link #markRead}: a bulk update bypasses
     * the persistence context, so it must be cleared for a later {@code findById} in the same
     * transaction to see the fresh {@code readAt}.
     *
     * @return the number of rows marked read
     */
    @Modifying(clearAutomatically = true)
    @Query("""
            UPDATE InAppNotification n
               SET n.readAt = :now
             WHERE n.recipientUserId = :recipientUserId
               AND n.readAt IS NULL
               AND n.createdAt <= :upTo
            """)
    int markAllRead(@Param("recipientUserId") UUID recipientUserId, @Param("upTo") Instant upTo, @Param("now") Instant now);

    /** Ownership check without hydrating the row — used before a deep-link navigation (phase 334/364). */
    boolean existsByIdAndRecipientUserId(UUID id, UUID recipientUserId);

    /**
     * Inserts one feed row, or silently no-ops if {@code (recipient_user_id, dedup_key)} already
     * exists ({@code in_app_notification_dedup_uq}) — the idempotency guard for re-entrant
     * transitions (retry, a per-booking loop inside one whole-visit operation). {@code id} is
     * generated by the caller (mirrors every other {@code GenerationType.UUID} entity in this
     * codebase — a native INSERT bypasses Hibernate's id-generation strategy, so the caller must
     * supply one explicitly). {@code created_at} is left to the column's {@code DEFAULT now()};
     * {@code read_at} defaults to {@code NULL}.
     *
     * <p>Native, not JPQL: {@code type} is bound as its {@link Enum#name()} string against the
     * plain {@code VARCHAR} column, matching {@code AppointmentRepository#consumeCancelTokenHash}'s
     * convention for the same reason — there is no {@code @Enumerated} metadata to consult outside
     * an entity attribute path in a native query.
     *
     * @return {@code 1} if a row was inserted, {@code 0} if the conflict guard suppressed it
     */
    @Modifying
    @Query(value = """
            INSERT INTO in_app_notification
                (id, recipient_user_id, type, booking_id, appointment_id, salon_id, subject_user_id, dedup_key)
            VALUES (:id, :recipientUserId, :type, :bookingId, :appointmentId, :salonId, :subjectUserId, :dedupKey)
            ON CONFLICT (recipient_user_id, dedup_key) DO NOTHING
            """, nativeQuery = true)
    int insertIgnoringDuplicate(
            @Param("id") UUID id,
            @Param("recipientUserId") UUID recipientUserId,
            @Param("type") String type,
            @Param("bookingId") UUID bookingId,
            @Param("appointmentId") UUID appointmentId,
            @Param("salonId") UUID salonId,
            @Param("subjectUserId") UUID subjectUserId,
            @Param("dedupKey") String dedupKey);

    /**
     * Phase 333 perf follow-up — bulk counterpart of {@link #insertIgnoringDuplicate} for the
     * salon-closure / master-removal / master-self-delete cascades ({@code
     * BookingService#declineFutureConfirmed}), recipient = the booking's client only (rows 9/10 of
     * the matrix). ONE set-based statement writes a row for every {@code (booking, client)} pair in
     * {@code bookingIds} at once, so a cascade touching V visits costs the SAME ONE statement
     * whether V is 1, 20 or 60 — mirroring {@code BookingRepository#declineConfirmedBulk}'s
     * "one UPDATE ... WHERE id IN" shape for the identical reason: this method exists ONLY because a
     * per-visit Java loop calling {@code insertIgnoringDuplicate} once per representative id was
     * caught scaling the whole cascade's JDBC statement count with V by {@code
     * MasterSelfDeleteBookingDisposalIT#should_keepStatementCountFlat_asDistinctAppointmentVisitCountGrows}
     * (2026-09-28) — never re-introduce that Java-side loop.
     *
     * <p>{@code b.client_id IS NOT NULL} — a guest/walk-in booking's client is null and contributes
     * no row, exactly like {@link com.beautica.notification.inapp.service.InAppNotificationService}'s
     * per-row path. {@code IS DISTINCT FROM :actorUserId} is defence-in-depth (the client is never
     * the actor for any of this method's three callers — an owner/master closes/removes, never the
     * client themselves), mirroring every other write path's actor-exclusion rule uniformly rather
     * than special-casing this one as "structurally unreachable, so skip the guard".
     *
     * @return the number of rows actually inserted (may be less than {@code bookingIds.size()} —
     *         a guest booking or a conflict-suppressed duplicate contributes 0)
     */
    @Modifying
    @Query(value = """
            INSERT INTO in_app_notification (id, recipient_user_id, type, booking_id, salon_id, dedup_key)
            SELECT gen_random_uuid(), b.client_id, :type, b.id, m.salon_id, :type || ':' || b.id
              FROM bookings b
              JOIN masters m ON m.id = b.master_id
             WHERE b.id IN (:bookingIds)
               AND b.client_id IS NOT NULL
               AND b.client_id IS DISTINCT FROM :actorUserId
            ON CONFLICT (recipient_user_id, dedup_key) DO NOTHING
            """, nativeQuery = true)
    int insertClientOnlyBulk(
            @Param("type") String type,
            @Param("bookingIds") Collection<UUID> bookingIds,
            @Param("actorUserId") UUID actorUserId);

    /**
     * Phase 333 perf follow-up — bulk counterpart of {@link #insertIgnoringDuplicate} for the
     * CLIENT self-delete cascade ({@code BookingService#enqueueClientCancelledPerVisit}), recipient
     * = the provider set (salon owner + all active {@code SALON_ADMIN}s + the performing master's
     * own user — row 2 of the matrix). Computes the SAME recipient set {@code
     * InAppRecipientResolver#providerSet} does, per booking, entirely in SQL via a lateral join, so
     * a self-delete cancelling V standalone bookings (each its own "visit" — see {@code
     * SalonClosureBookingCandidate#visitKey()}) costs ONE statement regardless of V. See {@link
     * #insertClientOnlyBulk}'s javadoc for why a per-visit Java loop is never acceptable here — the
     * identical regression was caught on this method's own call site by {@code
     * ClientSelfDeleteBatchedCancelPerfIT#should_lowerPerBookingStatementCost_when_graphPreloadIsBatched}.
     *
     * <p>The lateral subquery's three legs mirror {@code InAppRecipientResolver#addMasterUser} /
     * {@code #addOwnerAndAdmins} exactly: the master's own user (if any — a detached master
     * contributes nothing), the salon owner (if the master belongs to a salon), and every active
     * {@code SALON_ADMIN} of that salon. {@code UNION} (not {@code UNION ALL}) de-duplicates within
     * one booking's own recipient set — the "owner who is also the performing {@code SALON_OWNER}-
     * type master gets ONE row, not two" rule — and the {@code (recipient_user_id, dedup_key)}
     * unique constraint's {@code ON CONFLICT DO NOTHING} de-duplicates ACROSS a re-entrant call.
     *
     * @return the number of rows actually inserted
     */
    @Modifying
    @Query(value = """
            INSERT INTO in_app_notification (id, recipient_user_id, type, booking_id, salon_id, dedup_key)
            SELECT gen_random_uuid(), recipient.user_id, :type, b.id, m.salon_id, :type || ':' || b.id
              FROM bookings b
              JOIN masters m ON m.id = b.master_id
              CROSS JOIN LATERAL (
                  SELECT m.user_id AS user_id WHERE m.user_id IS NOT NULL
                  UNION
                  SELECT s.owner_id FROM salons s WHERE s.id = m.salon_id
                  UNION
                  SELECT u.id FROM users u
                   WHERE u.salon_id = m.salon_id AND u.role = 'SALON_ADMIN' AND u.is_active = true
              ) recipient
             WHERE b.id IN (:bookingIds)
               AND recipient.user_id IS DISTINCT FROM :actorUserId
            ON CONFLICT (recipient_user_id, dedup_key) DO NOTHING
            """, nativeQuery = true)
    int insertProviderSetBulk(
            @Param("type") String type,
            @Param("bookingIds") Collection<UUID> bookingIds,
            @Param("actorUserId") UUID actorUserId);

    /**
     * Audit-fix cycle 1 (findings 1 &amp; 3) — single-EVENT counterpart of {@link #insertProviderSetBulk}
     * / {@link #insertClientOnlyBulk}, for every per-event write in {@code InAppNotificationService}
     * ({@code notifyBookingEvent}, {@code notifyVisitEvent}, {@code notifyRescheduled}, {@code
     * notifyReviewReceived}). ONE statement writes a row for every id in {@code recipientIds} at once,
     * replacing the K-round-trip {@code insertIgnoringDuplicate} loop those methods used to run per
     * event (master + owner + N admins) — caught scaling the JDBC statement count with the recipient
     * count by {@code StaffBookingIT}'s {@code CREATE_FIXED_STATEMENTS} gate and {@code
     * AppointmentItemCompleteIT#should_costPinnedStatementCount_when_completingSingleServiceVisit}.
     *
     * <p><b>Recipients are resolved in JAVA</b>, off the caller's own already-loaded {@code
     * Booking}/{@code Appointment} graph (finding 1 — {@code InAppNotificationService} no longer
     * reloads a booking/appointment by id at all), not re-derived in SQL from a booking id. This is
     * the opposite division of labour from {@link #insertProviderSetBulk}'s LATERAL shape, which MUST
     * compute recipients in SQL because its cascade callers ({@code
     * BookingService#cancelFutureConfirmedBookingsForClientSelfDelete} and siblings) never load a
     * {@code Booking} entity at all — reusing that LATERAL statement here would reintroduce the exact
     * reload this method exists to avoid. This method's own job is therefore only "write K rows in one
     * round trip", never "compute K rows from a booking id".
     *
     * <p>Driven by {@code users}, filtered by {@code IN (:recipientIds)} — every id the caller passes
     * is already a resolved user id ({@code Master.user}, {@code Salon.owner}, an active {@code
     * SALON_ADMIN} from {@code InAppRecipientResolver}), so the join is a cardinality-preserving
     * filter (one row in, one row out per existing id), never a widening one; a stale/foreign id
     * (defensive only — nothing in this codebase can produce one) simply contributes no row rather
     * than failing the whole insert.
     *
     * @return the number of rows actually inserted (fewer than {@code recipientIds.size()} when a
     *         conflict-suppressed duplicate or a stale id is present)
     */
    @Modifying
    @Query(value = """
            INSERT INTO in_app_notification
                (id, recipient_user_id, type, booking_id, appointment_id, salon_id, subject_user_id, dedup_key)
            SELECT gen_random_uuid(), u.id, :type, :bookingId, :appointmentId, :salonId, :subjectUserId, :dedupKey
              FROM users u
             WHERE u.id IN (:recipientIds)
            ON CONFLICT (recipient_user_id, dedup_key) DO NOTHING
            """, nativeQuery = true)
    int insertForRecipients(
            @Param("type") String type,
            @Param("recipientIds") Collection<UUID> recipientIds,
            @Param("bookingId") UUID bookingId,
            @Param("appointmentId") UUID appointmentId,
            @Param("salonId") UUID salonId,
            @Param("subjectUserId") UUID subjectUserId,
            @Param("dedupKey") String dedupKey);

    /**
     * Phase 474 audit-fix (perf, finding 1) — the MULTI-event form of {@link #insertForRecipients}: one
     * statement writes the feed rows of MANY booking/visit events of the same {@code type}, for a caller that
     * already holds every event's loaded graph (the schedule-override mass decline). Rows arrive as parallel
     * arrays ({@code recipientIds[i]} gets {@code bookingIds[i]} / {@code appointmentIds[i]} /
     * {@code salonIds[i]} / {@code dedupKeys[i]}) — the {@code unnest} shape {@link #insertModerationOutcomes}
     * already uses — so the bind count is fixed (six parameters) whatever the row count, and a write declining
     * V visits costs ONE statement, not V. Recipients/keys/salon are resolved in JAVA by the same switch
     * {@code notifyBookingEvent}/{@code notifyVisitEvent} use, so each row is byte-identical to what those
     * per-event calls would write (the SQL-LATERAL shape of {@link #insertProviderSetBulk} would re-derive the
     * salon from {@code masters.salon_id}, not the booking's own salon, and could not express the decline
     * recipient set). Driven by {@code users} like {@link #insertForRecipients} — deliberately NOT filtered to
     * active accounts (per-event parity; the reminder sweep filters inactive clients in its own target read,
     * {@code BookingRepository#findReminderFeedTargetsByIds}); {@code subject_user_id} stays
     * {@code NULL}. A {@code NULL} array element ({@code booking_id} of a visit-keyed row, {@code salon_id} of an
     * independent master) is bound as SQL {@code NULL}.
     *
     * @return the number of rows actually inserted
     */
    @Modifying
    @Query(value = """
            INSERT INTO in_app_notification
                (id, recipient_user_id, type, booking_id, appointment_id, salon_id, dedup_key)
            SELECT gen_random_uuid(), u.id, :type, v.booking_id, v.appointment_id, v.salon_id, v.dedup_key
              FROM unnest(CAST(:recipientIds AS uuid[]), CAST(:bookingIds AS uuid[]),
                          CAST(:appointmentIds AS uuid[]), CAST(:salonIds AS uuid[]), CAST(:dedupKeys AS text[]))
                   AS v(recipient_id, booking_id, appointment_id, salon_id, dedup_key)
              JOIN users u ON u.id = v.recipient_id
            ON CONFLICT (recipient_user_id, dedup_key) DO NOTHING
            """, nativeQuery = true)
    int insertEventRowsBulk(
            @Param("type") String type,
            @Param("recipientIds") UUID[] recipientIds,
            @Param("bookingIds") UUID[] bookingIds,
            @Param("appointmentIds") UUID[] appointmentIds,
            @Param("salonIds") UUID[] salonIds,
            @Param("dedupKeys") String[] dedupKeys);

    // ── Phase 339 — push twins ───────────────────────────────────────────────────────────────────
    // Each twin is its non-push sibling's statement, verbatim, wrapped as the data-modifying CTE
    // `ins` (RETURNING id) plus ONE outer INSERT into notification_outbox that selects only what
    // `ins` actually inserted — so a row suppressed by ON CONFLICT DO NOTHING never enqueues a
    // push, atomically, in the same statement and transaction (D3). The outbox row stores ids only:
    // event_type + aggregate_id (= the feed row id); payload stays NULL, status/attempts/created_at/
    // updated_at ride the V32 column DEFAULTs. The service picks a twin ONLY when FIREBASE_ENABLED
    // is true (D4).
    //
    // Token-less recipients get NO outbox row: the outer insert is gated on an active device token
    // for the feed row's recipient (EXISTS on idx_device_tokens_user_active), so a recipient with no
    // registered device never costs a drain slot. The feed row itself is still written — the feed is
    // the source of truth. Consequently the int returned is the OUTER insert's row count == push
    // outbox rows enqueued (<= feed rows actually inserted). A token registered AFTER the write is
    // not retro-pushed; the feed row is already there for the app to read.

    /**
     * Fan-out twin of {@link #insertForRecipients} (phase 772, D15): one {@code INAPP_PUSH} row per inserted feed row
     * when {@code push} and the recipient has a device, one {@code INAPP_TELEGRAM} row when {@code telegram} and the
     * recipient has an ACTIVE account link. Returns the number of outbox rows.
     */
    @Modifying
    @Query(value = """
            WITH ins AS (
                INSERT INTO in_app_notification
                    (id, recipient_user_id, type, booking_id, appointment_id, salon_id, subject_user_id, dedup_key)
                SELECT gen_random_uuid(), u.id, :type, :bookingId, :appointmentId, :salonId, :subjectUserId, :dedupKey
                  FROM users u
                 WHERE u.id IN (:recipientIds)
                ON CONFLICT (recipient_user_id, dedup_key) DO NOTHING
                RETURNING id, recipient_user_id
            )
            INSERT INTO notification_outbox (event_type, aggregate_id)
            SELECT 'INAPP_PUSH', ins.id FROM ins
             WHERE :push AND EXISTS (SELECT 1 FROM device_tokens dt
                            WHERE dt.user_id = ins.recipient_user_id AND dt.is_active)
            UNION ALL
            SELECT 'INAPP_TELEGRAM', ins.id FROM ins
             WHERE :telegram AND EXISTS (SELECT 1 FROM telegram_account_links tl
                            WHERE tl.user_id = ins.recipient_user_id AND tl.status = 'ACTIVE')
            """, nativeQuery = true)
    int insertForRecipientsWithFanOut(
            @Param("type") String type,
            @Param("recipientIds") Collection<UUID> recipientIds,
            @Param("bookingId") UUID bookingId,
            @Param("appointmentId") UUID appointmentId,
            @Param("salonId") UUID salonId,
            @Param("subjectUserId") UUID subjectUserId,
            @Param("dedupKey") String dedupKey,
            @Param("push") boolean push,
            @Param("telegram") boolean telegram);

    /**
     * B516 (AUTH-D19) — the account's own security notice: ONE row for {@code userId}, {@code subject_user_id} =
     * the same account, plus the changed value masked AT WRITE TIME ({@code masked_contact}, V249) so the feed shows
     * the value of that change, not the account's current one. Driven by {@code users} so a vanished account yields
     * no row instead of an FK failure.
     */
    @Modifying
    @Query(value = """
            INSERT INTO in_app_notification
                (id, recipient_user_id, type, subject_user_id, masked_contact, dedup_key)
            SELECT gen_random_uuid(), u.id, :type, u.id, :maskedContact, :dedupKey
              FROM users u
             WHERE u.id = :userId
            ON CONFLICT (recipient_user_id, dedup_key) DO NOTHING
            """, nativeQuery = true)
    int insertSecurityNotice(
            @Param("type") String type,
            @Param("userId") UUID userId,
            @Param("maskedContact") String maskedContact,
            @Param("dedupKey") String dedupKey);

    /** Push twin of {@link #insertSecurityNotice}. */
    @Modifying
    @Query(value = """
            WITH ins AS (
                INSERT INTO in_app_notification
                    (id, recipient_user_id, type, subject_user_id, masked_contact, dedup_key)
                SELECT gen_random_uuid(), u.id, :type, u.id, :maskedContact, :dedupKey
                  FROM users u
                 WHERE u.id = :userId
                ON CONFLICT (recipient_user_id, dedup_key) DO NOTHING
                RETURNING id, recipient_user_id
            )
            INSERT INTO notification_outbox (event_type, aggregate_id)
            SELECT 'INAPP_PUSH', ins.id FROM ins
             WHERE EXISTS (SELECT 1 FROM device_tokens dt
                            WHERE dt.user_id = ins.recipient_user_id AND dt.is_active)
            """, nativeQuery = true)
    int insertSecurityNoticeWithPush(
            @Param("type") String type,
            @Param("userId") UUID userId,
            @Param("maskedContact") String maskedContact,
            @Param("dedupKey") String dedupKey);

    /**
     * Phase 372 — one request-decision item for ONE recipient (the requester). Exactly one of
     * {@code categoryRequestId} / {@code suggestionId} is non-null, matching the type (enforced by
     * {@code in_app_notification_shape_chk}). Driven by {@code users} so a stale requester id yields no
     * row instead of an FK failure. {@code salon_id} / {@code subject_user_id} stay null (D8).
     */
    @Modifying
    @Query(value = """
            INSERT INTO in_app_notification
                (id, recipient_user_id, type, category_request_id, service_type_suggestion_id, dedup_key)
            SELECT gen_random_uuid(), u.id, :type, :categoryRequestId, :suggestionId, :dedupKey
              FROM users u
             WHERE u.id = :recipientId
            ON CONFLICT (recipient_user_id, dedup_key) DO NOTHING
            """, nativeQuery = true)
    int insertRequestDecision(
            @Param("type") String type,
            @Param("recipientId") UUID recipientId,
            @Param("categoryRequestId") Long categoryRequestId,
            @Param("suggestionId") UUID suggestionId,
            @Param("dedupKey") String dedupKey);

    /** Push twin of {@link #insertRequestDecision}. */
    @Modifying
    @Query(value = """
            WITH ins AS (
                INSERT INTO in_app_notification
                    (id, recipient_user_id, type, category_request_id, service_type_suggestion_id, dedup_key)
                SELECT gen_random_uuid(), u.id, :type, :categoryRequestId, :suggestionId, :dedupKey
                  FROM users u
                 WHERE u.id = :recipientId
                ON CONFLICT (recipient_user_id, dedup_key) DO NOTHING
                RETURNING id, recipient_user_id
            )
            INSERT INTO notification_outbox (event_type, aggregate_id)
            SELECT 'INAPP_PUSH', ins.id FROM ins
             WHERE EXISTS (SELECT 1 FROM device_tokens dt
                            WHERE dt.user_id = ins.recipient_user_id AND dt.is_active)
            """, nativeQuery = true)
    int insertRequestDecisionWithPush(
            @Param("type") String type,
            @Param("recipientId") UUID recipientId,
            @Param("categoryRequestId") Long categoryRequestId,
            @Param("suggestionId") UUID suggestionId,
            @Param("dedupKey") String dedupKey);

    /**
     * Phase 415 — every moderation-outcome row of ONE resolution (reporters, author, subject) in one statement:
     * {@code recipientIds[i]} gets type {@code types[i]} (the two arrays are parallel). The dedup key is built per row
     * as {@code <type>:<batchReportId>}, so a recipient with two roles (e.g. reporter + subject) gets two rows, and a
     * replay collapses via {@code ON CONFLICT DO NOTHING}. Only {@code moderated_target_type} and the key are set
     * (V219/V221 shape CHECK). Driven by {@code users} and filtered to active accounts, so a deleted or deactivated
     * recipient yields no row (D6). Audit-fix PERF 5: one round trip under the resolve locks, not one per group.
     */
    @Modifying
    @Query(value = """
            INSERT INTO in_app_notification (id, recipient_user_id, type, moderated_target_type, dedup_key)
            SELECT gen_random_uuid(), u.id, v.type, :targetType, v.type || ':' || CAST(:batchReportId AS text)
              FROM unnest(CAST(:recipientIds AS uuid[]), CAST(:types AS text[])) AS v(recipient_id, type)
              JOIN users u ON u.id = v.recipient_id AND u.is_active
            ON CONFLICT (recipient_user_id, dedup_key) DO NOTHING
            """, nativeQuery = true)
    int insertModerationOutcomes(
            @Param("recipientIds") UUID[] recipientIds,
            @Param("types") String[] types,
            @Param("targetType") String targetType,
            @Param("batchReportId") UUID batchReportId);

    /** Push twin of {@link #insertModerationOutcomes}. */
    @Modifying
    @Query(value = """
            WITH ins AS (
                INSERT INTO in_app_notification (id, recipient_user_id, type, moderated_target_type, dedup_key)
                SELECT gen_random_uuid(), u.id, v.type, :targetType, v.type || ':' || CAST(:batchReportId AS text)
                  FROM unnest(CAST(:recipientIds AS uuid[]), CAST(:types AS text[])) AS v(recipient_id, type)
                  JOIN users u ON u.id = v.recipient_id AND u.is_active
                ON CONFLICT (recipient_user_id, dedup_key) DO NOTHING
                RETURNING id, recipient_user_id
            )
            INSERT INTO notification_outbox (event_type, aggregate_id)
            SELECT 'INAPP_PUSH', ins.id FROM ins
             WHERE EXISTS (SELECT 1 FROM device_tokens dt
                            WHERE dt.user_id = ins.recipient_user_id AND dt.is_active)
            """, nativeQuery = true)
    int insertModerationOutcomesWithPush(
            @Param("recipientIds") UUID[] recipientIds,
            @Param("types") String[] types,
            @Param("targetType") String targetType,
            @Param("batchReportId") UUID batchReportId);

    /** Fan-out twin of {@link #insertEventRowsBulk}; see {@link #insertForRecipientsWithFanOut}. */
    @Modifying
    @Query(value = """
            WITH ins AS (
                INSERT INTO in_app_notification
                    (id, recipient_user_id, type, booking_id, appointment_id, salon_id, dedup_key)
                SELECT gen_random_uuid(), u.id, :type, v.booking_id, v.appointment_id, v.salon_id, v.dedup_key
                  FROM unnest(CAST(:recipientIds AS uuid[]), CAST(:bookingIds AS uuid[]),
                              CAST(:appointmentIds AS uuid[]), CAST(:salonIds AS uuid[]), CAST(:dedupKeys AS text[]))
                       AS v(recipient_id, booking_id, appointment_id, salon_id, dedup_key)
                  JOIN users u ON u.id = v.recipient_id
                ON CONFLICT (recipient_user_id, dedup_key) DO NOTHING
                RETURNING id, recipient_user_id
            )
            INSERT INTO notification_outbox (event_type, aggregate_id)
            SELECT 'INAPP_PUSH', ins.id FROM ins
             WHERE :push AND EXISTS (SELECT 1 FROM device_tokens dt
                            WHERE dt.user_id = ins.recipient_user_id AND dt.is_active)
            UNION ALL
            SELECT 'INAPP_TELEGRAM', ins.id FROM ins
             WHERE :telegram AND EXISTS (SELECT 1 FROM telegram_account_links tl
                            WHERE tl.user_id = ins.recipient_user_id AND tl.status = 'ACTIVE')
            """, nativeQuery = true)
    int insertEventRowsBulkWithFanOut(
            @Param("type") String type,
            @Param("recipientIds") UUID[] recipientIds,
            @Param("bookingIds") UUID[] bookingIds,
            @Param("appointmentIds") UUID[] appointmentIds,
            @Param("salonIds") UUID[] salonIds,
            @Param("dedupKeys") String[] dedupKeys,
            @Param("push") boolean push,
            @Param("telegram") boolean telegram);

    /** Fan-out twin of {@link #insertClientOnlyBulk}; see {@link #insertForRecipientsWithFanOut}. */
    @Modifying
    @Query(value = """
            WITH ins AS (
                INSERT INTO in_app_notification (id, recipient_user_id, type, booking_id, salon_id, dedup_key)
                SELECT gen_random_uuid(), b.client_id, :type, b.id, m.salon_id, :type || ':' || b.id
                  FROM bookings b
                  JOIN masters m ON m.id = b.master_id
                 WHERE b.id IN (:bookingIds)
                   AND b.client_id IS NOT NULL
                   AND b.client_id IS DISTINCT FROM :actorUserId
                ON CONFLICT (recipient_user_id, dedup_key) DO NOTHING
                RETURNING id, recipient_user_id
            )
            INSERT INTO notification_outbox (event_type, aggregate_id)
            SELECT 'INAPP_PUSH', ins.id FROM ins
             WHERE :push AND EXISTS (SELECT 1 FROM device_tokens dt
                            WHERE dt.user_id = ins.recipient_user_id AND dt.is_active)
            UNION ALL
            SELECT 'INAPP_TELEGRAM', ins.id FROM ins
             WHERE :telegram AND EXISTS (SELECT 1 FROM telegram_account_links tl
                            WHERE tl.user_id = ins.recipient_user_id AND tl.status = 'ACTIVE')
            """, nativeQuery = true)
    int insertClientOnlyBulkWithFanOut(
            @Param("type") String type,
            @Param("bookingIds") Collection<UUID> bookingIds,
            @Param("actorUserId") UUID actorUserId,
            @Param("push") boolean push,
            @Param("telegram") boolean telegram);

    /** Fan-out twin of {@link #insertProviderSetBulk}; see {@link #insertForRecipientsWithFanOut}. */
    @Modifying
    @Query(value = """
            WITH ins AS (
                INSERT INTO in_app_notification (id, recipient_user_id, type, booking_id, salon_id, dedup_key)
                SELECT gen_random_uuid(), recipient.user_id, :type, b.id, m.salon_id, :type || ':' || b.id
                  FROM bookings b
                  JOIN masters m ON m.id = b.master_id
                  CROSS JOIN LATERAL (
                      SELECT m.user_id AS user_id WHERE m.user_id IS NOT NULL
                      UNION
                      SELECT s.owner_id FROM salons s WHERE s.id = m.salon_id
                      UNION
                      SELECT u.id FROM users u
                       WHERE u.salon_id = m.salon_id AND u.role = 'SALON_ADMIN' AND u.is_active = true
                  ) recipient
                 WHERE b.id IN (:bookingIds)
                   AND recipient.user_id IS DISTINCT FROM :actorUserId
                ON CONFLICT (recipient_user_id, dedup_key) DO NOTHING
                RETURNING id, recipient_user_id
            )
            INSERT INTO notification_outbox (event_type, aggregate_id)
            SELECT 'INAPP_PUSH', ins.id FROM ins
             WHERE :push AND EXISTS (SELECT 1 FROM device_tokens dt
                            WHERE dt.user_id = ins.recipient_user_id AND dt.is_active)
            UNION ALL
            SELECT 'INAPP_TELEGRAM', ins.id FROM ins
             WHERE :telegram AND EXISTS (SELECT 1 FROM telegram_account_links tl
                            WHERE tl.user_id = ins.recipient_user_id AND tl.status = 'ACTIVE')
            """, nativeQuery = true)
    int insertProviderSetBulkWithFanOut(
            @Param("type") String type,
            @Param("bookingIds") Collection<UUID> bookingIds,
            @Param("actorUserId") UUID actorUserId,
            @Param("push") boolean push,
            @Param("telegram") boolean telegram);

    /**
     * Phase 339 — the push dispatcher's batch load by the feed rows' own ids (the outbox
     * {@code aggregate_id}s), ONE statement for the whole drain batch. Deliberately NOT a generic
     * {@code findAllById}: this interface omits unscoped finders on purpose (see the class javadoc),
     * and the only caller is the system-side dispatcher, which derives each recipient from the row
     * itself and never from a caller input. Absent ids (purged / cascaded rows) are simply missing.
     */
    @Query("SELECT n FROM InAppNotification n WHERE n.id IN :ids")
    List<InAppNotification> findAllForPushDispatch(@Param("ids") Collection<UUID> ids);

    /**
     * Retention sweep (phase 335): deletes up to {@code limit} rows older than {@code cutoff},
     * oldest-first. Bounded via a driving subquery — Postgres {@code DELETE} has no {@code LIMIT}
     * clause of its own — mirroring the bounded-delete shape used elsewhere in this codebase for
     * housekeeping sweeps.
     *
     * <p>{@code ORDER BY created_at, id} (audit-fix cycle 1, finding 4) — {@code id} is a tiebreak
     * for deterministic batch membership when two or more rows share a {@code created_at} (same-
     * millisecond writes inside one visit-level transaction, e.g. {@link #insertForRecipients}).
     * Without it, Postgres may return an arbitrary subset of the tied rows for a given {@code LIMIT},
     * which is harmless for correctness (every tied row is still {@code < cutoff} and eligible) but
     * makes batch boundaries non-reproducible across repeated runs with the same inputs — undesirable
     * for a query a test or an operator might want to reason about deterministically. {@code id} adds
     * no extra index requirement: it is only a tiebreak for rows Postgres has already located via
     * {@code in_app_notification_created_idx} on {@code created_at}, not a widening of the WHERE
     * predicate.
     *
     * <p>{@code FOR UPDATE SKIP LOCKED} (Phase 336 audit-fix): two overlapping sweeps (multi-instance
     * deploy, or a manual run racing the schedule) each lock a DISJOINT batch instead of contending for
     * the same rows and deadlocking on the DELETE; a skipped (locked) row is simply picked up by the next
     * batch/run. It does not change which index drives the subquery.
     *
     * <p><b>Why the locking select is a {@code MATERIALIZED} CTE, not an {@code IN}-sublink.</b> The
     * earlier form {@code DELETE ... WHERE id IN (SELECT id ... LIMIT :limit FOR UPDATE SKIP LOCKED)}
     * could delete MORE than {@code limit} rows: when the planner picks a nested-loop semi-join with
     * the sublink on the inner side, the {@code LockRows} subquery is re-scanned per outer row, and on
     * each re-scan it skips the tuples this same {@code DELETE} has already removed (self-modified, so
     * "locked") and returns the next ones past the {@code LIMIT}. Reproduced on PostgreSQL 18 with 20
     * eligible rows: {@code LIMIT 5} deleted 12. A batch that returns {@code != limit} also ends the
     * {@code InAppNotificationCleanupJob} loop early, so the per-run budget accounting broke too (the
     * plan flip is statistics-driven, which is why it surfaced only in one CI shard ordering). The
     * {@code MATERIALIZED} CTE evaluates {@code LIMIT}/{@code FOR UPDATE SKIP LOCKED} exactly once —
     * the same fix and rationale as {@code NotificationOutboxRepository#claimPendingBatch} and
     * {@code ReviewInviteRepository#purgeTerminalBefore}.
     *
     * @return the number of rows actually deleted (never more than {@code limit}; may be less)
     */
    @Modifying
    @Query(value = """
            WITH doomed AS MATERIALIZED (
                SELECT id FROM in_app_notification
                 WHERE created_at < :cutoff
                 ORDER BY created_at, id
                 LIMIT :limit
                 FOR UPDATE SKIP LOCKED
            )
            DELETE FROM in_app_notification n USING doomed WHERE n.id = doomed.id
            """, nativeQuery = true)
    int deleteCreatedBefore(@Param("cutoff") Instant cutoff, @Param("limit") int limit);
}
