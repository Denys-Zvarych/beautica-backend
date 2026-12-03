package com.beautica.booking.repository;

import com.beautica.booking.entity.Appointment;
import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

/**
 * Data access for the multi-service single-visit aggregate header (BE-3). Overlap protection stays
 * per-child-row on {@code bookings} (the {@code no_overlapping_bookings} EXCLUDE constraint), so this
 * repository holds only the aggregate save + the idempotent-replay lookup.
 */
public interface AppointmentRepository extends JpaRepository<Appointment, UUID> {

    /**
     * The client's live (CONFIRMED) appointment for a given idempotency key, if any — the
     * idempotent-replay lookup, aligned to the partial-unique index
     * {@code ux_appointments_client_idempotency_key_active} (V124,
     * {@code WHERE idempotency_key IS NOT NULL AND status = 'CONFIRMED'}). Filtering by
     * {@code status = CONFIRMED} lets the planner use that partial index rather than scanning all
     * rows, exactly as {@code BookingRepository#findActiveByClientIdAndIdempotencyKey} does for the
     * single-service path.
     *
     * <p>Returns only the header — the caller re-reads the chained bookings via
     * {@code BookingRepository#findByAppointmentIdWithGraph} to build the response.
     */
    @Query("""
            SELECT a FROM Appointment a
            WHERE a.client.id = :clientId
              AND a.idempotencyKey = :idempotencyKey
              AND a.status = com.beautica.booking.enums.BookingStatus.CONFIRMED
            """)
    Optional<Appointment> findActiveByClientIdAndIdempotencyKey(
            @Param("clientId") UUID clientId,
            @Param("idempotencyKey") String idempotencyKey);

    // ── CLIENT account self-deletion detach loop (Phase 338 — supersedes Phase 300 D4) ────────

    /**
     * Every visit header still attached to {@code clientId} — the header-side twin of {@link
     * com.beautica.booking.repository.BookingRepository#findByClientId}, used by {@code
     * ClientAccountDeletionService} AFTER the client's future {@code CONFIRMED} booking legs have
     * already been cancelled through the ordinary client-cancel path (Phase 338 — KEPT, never
     * physically deleted). Every header this returns is therefore unconditionally detached via
     * {@link Appointment#detachClient(String, java.time.Instant)} — a header can no longer end up
     * CHILDLESS via this flow (every leg it ever had still exists, cancelled or otherwise), so the
     * caller no longer needs to partition survivors from childless headers the way Phase 300 D4
     * required.
     */
    List<Appointment> findByClientId(UUID clientId);

    // ── Guest (LINK) visit cancel by link (BE-7) ──────────────────────────────
    /**
     * Resolves a guest (LINK) visit by the hash of its one-time cancel token ({@code cancel_token_hash},
     * see {@code CancelTokenHasher}) for the public cancel page — the visit-level analogue of
     * {@code BookingRepository#findByCancelTokenHashWithGraph}. Rides the V206 partial-unique index
     * {@code ux_appointments_cancel_token_hash} (UNIQUE over non-NULL rows only). A consumed token's
     * hash is {@code NULL} (nulled by {@link #consumeCancelTokenHash}), so a replayed link returns
     * empty. Header only — the caller reads the chained items via
     * {@code BookingRepository#findByAppointmentIdWithGraph} for the master/service labels + eviction.
     */
    @Query("SELECT a FROM Appointment a WHERE a.cancelTokenHash = :cancelTokenHash")
    Optional<Appointment> findByCancelTokenHash(@Param("cancelTokenHash") String cancelTokenHash);

    /**
     * Phase 435 — the sealed visit cancel token (V230) by header id, scalar, for {@code GuestBookingPageLinks} when the
     * caller's booking holds an uninitialised header proxy (the outbox drain loads bookings without the header and runs
     * outside a transaction). Primary-key probe; empty when the header is gone or carries no sealed token.
     */
    @Query("SELECT a.cancelTokenSealed FROM Appointment a WHERE a.id = :id AND a.cancelTokenSealed IS NOT NULL")
    Optional<String> findCancelTokenSealedById(@Param("id") UUID id);

    /**
     * Atomically consumes a visit's cancel token: flips a still-{@code CONFIRMED} guest visit HEADER to
     * {@code CANCELLED}, stamps {@code CLIENT_CANCELLED}, and nulls the token hash, in a single conditional
     * UPDATE. Mirrors {@code BookingRepository#consumeCancelTokenHash} lifted to the aggregate header: of N
     * concurrent {@code POST /cancel/{token}} requests, exactly ONE affects 1 row (the winner cancels
     * the visit's items + fires the side-effects); every other affects 0 → mapped to 404. The child
     * {@code bookings} rows are cancelled separately by {@code BookingRepository#cancelItemsByAppointmentId}.
     *
     * <p><b>{@code lock_timeout} (cycle-3 audit finding 2).</b> This writes the SAME {@code appointments}
     * header row the four whole-visit transitions lock via {@link #lockHeaderRegardlessOfStatus}, but
     * previously fused no {@code set_config('lock_timeout', '3s', true)} — the only header writer that
     * didn't, unlike {@link #lockHeaderIfConfirmed} and {@link #lockHeaderRegardlessOfStatus}. A guest
     * clicking their cancel link while a provider transition holds the header lock could park this
     * request's Hikari connection on an unbounded implicit UPDATE row-lock wait instead of failing fast
     * with the same clean 409 every other header path now gives. Fused via a {@code FROM (SELECT
     * set_config(...))} join source rather than the sibling lock methods' {@code SELECT ... FOR UPDATE}
     * shape — an {@code UPDATE} has no target-list slot to smuggle the {@code set_config} call into, so
     * the GUC is set via a 1-row join source instead; Postgres evaluates that source (and therefore the
     * {@code set_config} call) before attempting the implicit row lock the {@code UPDATE} itself takes on
     * its single matching row, identically bounding the wait to 3s. The table write order
     * ({@code appointments} then {@code bookings}, via {@code BookingRepository#cancelItemsByAppointmentId})
     * is unchanged — only the timeout was missing.
     *
     * @return the number of header rows updated — {@code 1} for the winner, {@code 0} otherwise
     */
    @Modifying
    @Query(value = """
            UPDATE appointments
               SET status = 'CANCELLED',
                   cancellation_reason = 'CLIENT_CANCELLED',
                   cancel_token_hash = NULL,
                   cancel_token_sealed = NULL
              FROM (SELECT set_config('lock_timeout', '3s', true)) AS lock_cfg
             WHERE appointments.cancel_token_hash = :cancelTokenHash
               AND appointments.status = 'CONFIRMED'
            """, nativeQuery = true)
    int consumeCancelTokenHash(@Param("cancelTokenHash") String cancelTokenHash);

    // ── Pre-lock existence/ownership check (cycle-3 audit finding 1) ─────────────────────────────
    /**
     * Resolves a visit header's {@code client_id} column WITHOUT hydrating an {@link Appointment}
     * entity — the pre-lock CLIENT ownership check {@code AppointmentTransitionService} uses on the
     * per-service client paths (originally written for the whole-visit cancel, removed in phase 475).
     *
     * <p><b>Why native/scalar, not {@code findById}.</b> If this check loaded a managed
     * {@code Appointment} entity, the SUBSEQUENT {@link #lockHeaderRegardlessOfStatus} +
     * {@code AppointmentTransitionService#lockHeaderForWholeVisitTransition}'s post-lock
     * {@code findById} would return that SAME cached instance from the persistence-context identity
     * map instead of re-querying — Hibernate never overwrites an already-managed entity's fields from
     * a later query's resultset. That would silently defeat the "fresh snapshot taken AFTER the lock"
     * invariant {@code AppointmentCrossPathTransitionConcurrencyIT} depends on: a concurrently
     * committed status change (or the sibling items behind it) would go unseen by the very check that
     * exists to catch it. A scalar native query never touches the entity manager, so it cannot poison
     * the cache the later, genuinely-fresh entity load relies on.
     *
     * <p>Returns {@link Optional#empty()} for BOTH a missing appointment id AND an existing row whose
     * {@code client_id} column is {@code NULL} (a guest/LINK visit, which no CLIENT can own) — the
     * caller collapses both to the same uniform 403 (no existence oracle), matching the original
     * {@code appointment.getClient() == null} guard this replaces.
     */
    @Query(value = "SELECT client_id FROM appointments WHERE id = :appointmentId", nativeQuery = true)
    Optional<UUID> findClientIdById(@Param("appointmentId") UUID appointmentId);

    // ── Per-item header recompute (BE-4/track 27.x lost-update fix) ──────────────────────────────
    /**
     * Explicitly locks the visit HEADER row via {@code SELECT ... FOR UPDATE} if (and only if) it is
     * still {@code CONFIRMED} — a no-op read (0 rows, no lock taken) once it has already left
     * CONFIRMED. MUST be called, in the SAME transaction, before the caller writes its own child
     * row — see {@code AppointmentTransitionService#lockHeaderBeforeItemTransition} — and again
     * (in spirit; the actual lock is already held) before
     * {@link #collapseHeaderIfNoConfirmedSiblingsRemain} runs — see that method's Javadoc for why
     * this explicit lock is the load-bearing part of the fix, not a defensive extra.
     *
     * <p><b>{@code lock_timeout} (cycle-2 audit finding 2).</b> Fuses
     * {@code set_config('lock_timeout', '3s', true)} into the SAME statement/round-trip, mirroring
     * {@code BookingRepository#acquireAdvisoryLockWithTimeout}'s exact shape — this lock previously
     * had none, unlike every other lock path in this codebase, so a contended header could park a
     * Hikari connection for the full pool connection-timeout instead of failing fast with a 409. A
     * wait exceeding 3s aborts with Postgres {@code 55P03 lock_not_available}
     * ({@link org.springframework.dao.CannotAcquireLockException}), and a genuine deadlock aborts
     * with {@code 40P01} ({@link org.springframework.dao.DeadlockLoserDataAccessException}) — both
     * are {@link org.springframework.dao.PessimisticLockingFailureException} subtypes, mapped to the
     * same clean 409 by {@code GlobalExceptionHandler#handlePessimisticLockingFailure}. The
     * {@code SELECT id FROM (...) locked} outer wrapper exists only so the native query's scalar
     * result type stays a single {@code id} column despite the inner query's {@code set_config}
     * expression sharing its target list — the {@code set_config} call is guaranteed to run before
     * the inner query's {@code FOR UPDATE} lock attempt (verified against a real Postgres 16 before
     * landing this version: a concurrent holder of the row reliably aborts this statement at ~3.0s,
     * not the un-timed-out default — {@code lock_timeout} defaults to {@code 0}/disabled).
     *
     * @return the header's id if it was CONFIRMED and is now locked by this transaction, empty if it
     *         had already left CONFIRMED (nothing to lock, nothing to collapse)
     */
    @Query(value = """
            SELECT id FROM (
                SELECT set_config('lock_timeout', '3s', true) AS lock_cfg, a.id AS id
                  FROM appointments a
                 WHERE a.id = :appointmentId AND a.status = 'CONFIRMED'
                 FOR UPDATE
            ) locked
            """, nativeQuery = true)
    Optional<UUID> lockHeaderIfConfirmed(@Param("appointmentId") UUID appointmentId);

    /**
     * Phase 436 audit-fix (perf L2) — {@link #lockHeaderIfConfirmed} that also re-checks, in the SAME locking
     * statement, that the header still holds {@code cancelTokenHash}: the guest partial-cancel path locks the header
     * and confirms its token is not consumed in one round-trip, instead of a second hash lookup under the lock. Same
     * {@code lock_timeout} fusion and wrapper as {@link #lockHeaderIfConfirmed}.
     *
     * @return the header's id if it is CONFIRMED, still carries this token hash and is now locked; empty otherwise
     *         (consumed / unknown token, or the header left CONFIRMED) — the caller maps that to 404
     */
    @Query(value = """
            SELECT id FROM (
                SELECT set_config('lock_timeout', '3s', true) AS lock_cfg, a.id AS id
                  FROM appointments a
                 WHERE a.id = :appointmentId AND a.status = 'CONFIRMED'
                   AND a.cancel_token_hash = :cancelTokenHash
                 FOR UPDATE
            ) locked
            """, nativeQuery = true)
    Optional<UUID> lockHeaderIfConfirmedWithToken(
            @Param("appointmentId") UUID appointmentId,
            @Param("cancelTokenHash") String cancelTokenHash);

    /**
     * Unconditionally locks the visit HEADER row via {@code SELECT ... FOR UPDATE}, regardless of
     * its status — the status-agnostic counterpart of {@link #lockHeaderIfConfirmed}, used by the
     * former WHOLE-VISIT transition methods (removed in phase 475; today's caller is
     * {@code BookingService}) AFTER each method's own unlocked authorization check has already succeeded, but before any
     * chained item is loaded or mutated (cycle-3 audit finding 1 — a cycle-2 wording error had this
     * called at the literal top of each method, BEFORE authorization, letting a non-owner force a
     * real row lock with a guessed UUID; see {@code AppointmentTransitionService
     * #lockHeaderForWholeVisitTransition}'s Javadoc for the full account).
     *
     * <p><b>Why not reuse {@link #lockHeaderIfConfirmed}.</b> That method's CONFIRMED-only
     * precondition is wrong for these callers: they must still distinguish "already terminal" (a
     * 400/409, evaluated in Java against the entity loaded right after this lock) from "does not
     * exist" (the uniform 403 collapsed with "exists but foreign" — Finding 8, no existence oracle)
     * even once the header has already left CONFIRMED, so the row must be locked and returned
     * regardless of its current status; validating status stays a Java-side concern here, not a SQL
     * precondition.
     *
     * <p><b>Lock order (cycle-2 audit finding 1 — lock-order inversion / deadlock risk).</b>
     * Global lock order: client(1) advisory → master(0) advisory → {@code appointments} header row →
     * {@code bookings} rows (the reschedule paths take the header AFTER both advisory locks; the
     * header-only decline/cancel/complete paths take no advisory lock). Establishes the
     * {@code appointments}-row-before-{@code bookings}-rows order for the whole-visit family: the
     * per-item paths ({@code BookingService#cancelBooking},
     * {@code AppointmentTransitionService#declineAppointmentItem}) already lock the header before
     * writing their own single child row (via {@link #lockHeaderIfConfirmed}); this method gives the
     * whole-visit callers the identical ordering guarantee, taken explicitly and eagerly — a real,
     * immediately-executed statement — rather than relying on Hibernate's {@code order_updates}
     * flush ordering (transaction-scoped, sorts within a table, not coordinated across tables with
     * this native lock) to happen to emit the header UPDATE before the item UPDATEs at commit-time
     * flush.
     *
     * <p>{@code lock_timeout} fused exactly as {@link #lockHeaderIfConfirmed} — see that method's
     * Javadoc for the full rationale and the empirical verification.
     *
     * @return the header's id if it exists (and is now locked by this transaction), empty if the
     *         appointment id does not exist at all — the caller maps that to the SAME uniform 403 an
     *         existing-but-foreign visit gets
     */
    @Query(value = """
            SELECT id FROM (
                SELECT set_config('lock_timeout', '3s', true) AS lock_cfg, a.id AS id
                  FROM appointments a
                 WHERE a.id = :appointmentId
                 FOR UPDATE
            ) locked
            """, nativeQuery = true)
    Optional<UUID> lockHeaderRegardlessOfStatus(@Param("appointmentId") UUID appointmentId);

    /**
     * Collapses the visit HEADER to a terminal state in ONE conditional {@code UPDATE} — the
     * per-item counterpart of {@link #consumeCancelTokenHash}, applied to BOTH callers that recompute the
     * header after a single chained item transitions (provider per-service decline AND the track
     * 27.x client per-leg cancel): {@code AppointmentTransitionService
     * #collapseHeaderAfterItemTransition} (both the internal provider-decline caller and the
     * package-private client-cancel facade, {@code #collapseAppointmentHeaderAfterClientItemCancel},
     * delegate here). Callers MUST hold the lock from {@link #lockHeaderIfConfirmed} — acquired
     * earlier in the SAME transaction, now BEFORE the caller's own child-row write (cycle-2 audit
     * finding 1) rather than immediately before this method — see "Concurrency" below for why the
     * lock is not optional.
     *
     * <p><b>Replaces a read-then-conditionally-write pair</b> that was a genuine lost-update race
     * under Postgres READ COMMITTED: the old code ran {@code SELECT} the sibling items, checked
     * "does any remain CONFIRMED" in Java, then conditionally {@code UPDATE}d the header in a second
     * statement. Two legs of the SAME visit transitioned truly concurrently could each run their
     * {@code SELECT} before either transaction committed the other's sibling write, so BOTH observed
     * the other sibling as still {@code CONFIRMED} and neither flipped the header — it stranded at
     * {@code CONFIRMED} with zero {@code CONFIRMED} children, permanently (no later event re-triggers
     * the recompute).
     *
     * <p><b>Concurrency — why {@link #lockHeaderIfConfirmed} is required, not a bare conditional
     * UPDATE.</b> The obvious-looking fix — folding {@code NOT EXISTS (SELECT 1 FROM bookings ...)}
     * straight into THIS statement's {@code WHERE} clause with no separate lock step — was tried and
     * measured NOT to close the race (verified against a real Postgres 16 harness before landing this
     * version): Postgres only takes a row lock on a candidate row once the row has PASSED the full
     * {@code WHERE} clause; a row whose {@code NOT EXISTS} subquery reads as false (because, under
     * each transaction's own READ COMMITTED snapshot, the OTHER leg's sibling row is still
     * {@code CONFIRMED} — neither has committed yet) is never locked at all, so two concurrent
     * {@code UPDATE}s can each independently and "correctly" (per their own snapshot) conclude "a
     * sibling remains" and both no-op — no blocking, no serialization, header stranded exactly as
     * before. {@code SELECT ... FOR UPDATE} on the header FIRST is what actually creates the
     * serialization point: it forces the second transaction to BLOCK until the first commits: once
     * unblocked, THIS statement runs as a fresh READ COMMITTED statement with a fresh snapshot that
     * correctly reflects the first transaction's now-committed sibling write, so the second
     * transaction's {@code NOT EXISTS} check is now evaluated against up-to-date data. (Postgres's
     * per-row {@code EvalPlanQual} recheck on a blocked {@code UPDATE} re-fetches only the
     * TARGET row itself — it does not reliably refresh an unrelated table's subquery baked into the
     * same statement's {@code WHERE}/{@code SET}, which is exactly why folding the check into one
     * statement without a preceding lock is insufficient here, unlike {@link #consumeCancelTokenHash}'s
     * single self-contained-row condition, which needs no separate lock.)
     *
     * <p><b>Also removes the over-fetch</b> the old code paid on every call: it no longer loads the
     * visit's chained {@code Booking} rows — with their 5-way {@code JOIN FETCH} graph (master,
     * master.user, master.salon, masterService, serviceDefinition) — purely to read {@code
     * .getStatus()} on each. The "any sibling still CONFIRMED" predicate now lives entirely in SQL.
     *
     * <p><b>Naturally idempotent.</b> The {@code status = 'CONFIRMED'} precondition means a replay
     * (header already collapsed by the winning call) is a harmless 0-row {@code UPDATE}, not an
     * error — no distinct "already handled" branch is needed by the caller.
     *
     * <p><b>{@code note} is written unconditionally alongside {@code status}/{@code reason} in the
     * SAME statement</b>, so {@code chk_appointment_client_cancellation_note_status} (V124: the note
     * column is legal only when {@code status = 'CANCELLED'}) can never observe a partial write —
     * Postgres evaluates row {@code CHECK} constraints against a row's values AFTER the whole
     * {@code UPDATE} statement is applied, never against an intermediate per-column state. Callers
     * that never write a header note (the provider per-service decline path — its note lives on the
     * declined CHILD row, never the header) pass {@code note = null}, which trivially satisfies the
     * constraint regardless of the resulting status.
     *
     * <p>Native SQL, not JPQL: {@code target}/{@code reason} are passed as their enum {@code .name()}
     * strings (matching the {@code VARCHAR} columns via {@code @Enumerated(STRING)}) so there is no
     * ambiguity in how a bare Java enum would otherwise be bound to a native query parameter (Hibernate
     * has no {@code @Enumerated} metadata to consult outside an entity attribute path).
     *
     * <p>{@code flushAutomatically = true} flushes any pending change on the just-transitioned CHILD
     * row (persisted moments earlier in the SAME transaction via {@code bookingRepository.save(...)})
     * BEFORE this statement runs — without it the {@code NOT EXISTS} subquery below (plain SQL
     * against the DB, bypassing the Hibernate session) could still see the child's PRE-transition
     * status and wrongly conclude a CONFIRMED sibling remains. {@code clearAutomatically = true}
     * detaches the persistence context afterwards so an {@code Appointment} entity a caller loaded
     * EARLIER in the same transaction (e.g. {@code declineAppointmentItem}'s header load for
     * authz/target-lookup) cannot be left silently stale relative to the row this statement just
     * changed.
     *
     * @return 1 if this call collapsed the header, 0 if a CONFIRMED sibling remains or the header had
     *         already left CONFIRMED (harmless replay)
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query(value = """
            UPDATE appointments
               SET status = :target,
                   cancellation_reason = :reason,
                   client_cancellation_note = :note
             WHERE id = :appointmentId
               AND status = 'CONFIRMED'
               AND NOT EXISTS (
                   SELECT 1 FROM bookings b
                    WHERE b.appointment_id = :appointmentId
                      AND b.status = 'CONFIRMED'
               )
            """, nativeQuery = true)
    int collapseHeaderIfNoConfirmedSiblingsRemain(
            @Param("appointmentId") UUID appointmentId,
            @Param("target") String target,
            @Param("reason") String reason,
            @Param("note") String note);

    // ── Batched multi-VISIT decline (Phase 337 perf re-audit, Finding 1) ─────────────────────────

    /**
     * Bulk twin of {@link #lockHeaderIfConfirmed} — locks EVERY still-{@code CONFIRMED} header in
     * {@code appointmentIds} via {@code SELECT ... FOR UPDATE} in ONE round trip, instead of one
     * lock statement per distinct appointment-visit. Used ONLY by {@code
     * AppointmentTransitionService#declineAppointmentItemsBulk} (the batched sibling of {@link
     * #lockHeaderIfConfirmed}'s per-visit caller, {@code declineAppointmentItemsAfterAuth}) — the
     * O(1)-statement leg of {@code BookingService#declineFutureConfirmed}'s appointment-visit
     * decline, shared by all three of its callers (salon closure, master removal, master
     * self-delete).
     *
     * <p><b>Deterministic {@code ORDER BY id} — deadlock avoidance, not cosmetic.</b> {@code
     * appointments.id} is a UUID primary key with a btree index; a {@code WHERE id IN (:ids) ORDER
     * BY id} predicate lets the planner satisfy the ordering via that SAME index (no separate
     * {@code Sort} node), so rows are locked in ascending-id order as the index scan yields them.
     * Two concurrent calls to this method over overlapping id sets therefore always attempt their
     * locks in the SAME relative order and can never deadlock against each other — the standard
     * technique for bulk row locking, mirrored here at the header level exactly as {@code
     * BookingRepository#declineConfirmedBulk} already relies on Postgres's own per-row evaluation
     * for the (unordered, single-statement) bookings write.
     *
     * <p>{@code lock_timeout} fused exactly as {@link #lockHeaderIfConfirmed} — a header contended
     * by an unrelated concurrent writer aborts this whole batch with a clean 409 after 3s rather
     * than parking a Hikari connection indefinitely.
     *
     * @return the ids, a subset of {@code appointmentIds} (never a superset), that were CONFIRMED
     *         and are now locked by this transaction — {@code
     *         AppointmentTransitionService#declineAppointmentItemsBulk} MUST pass exactly this set,
     *         never the full input set, to {@link #collapseHeadersIfNoConfirmedSiblingsRemainBulk}
     */
    @Query(value = """
            SELECT id FROM (
                SELECT set_config('lock_timeout', '3s', true) AS lock_cfg, a.id AS id
                  FROM appointments a
                 WHERE a.id IN (:appointmentIds) AND a.status = 'CONFIRMED'
                 ORDER BY a.id
                 FOR UPDATE
            ) locked
            """, nativeQuery = true)
    List<UUID> lockHeadersIfConfirmedBulk(@Param("appointmentIds") Collection<UUID> appointmentIds);

    /**
     * Bulk twin of {@link #collapseHeaderIfNoConfirmedSiblingsRemain} — collapses EVERY header in
     * {@code appointmentIds} that has no CONFIRMED child left, in ONE conditional {@code UPDATE},
     * instead of one collapse statement per visit. Callers MUST have already locked every id in
     * {@code appointmentIds} via {@link #lockHeadersIfConfirmedBulk} in the SAME transaction — same
     * "why the lock is not optional" rationale as the per-visit method's own Javadoc (a bare
     * conditional {@code UPDATE} with no preceding lock cannot serialize against a truly-concurrent
     * sibling transition; the lock step is what forces the second transaction to observe the
     * first's committed write).
     *
     * <p><b>No {@code flushAutomatically}/{@code clearAutomatically}, unlike the per-visit method.</b>
     * The per-visit path needs {@code flushAutomatically = true} to flush a pending ORM-managed
     * child {@code save()} before this statement's {@code NOT EXISTS} subquery runs. This bulk
     * caller never goes through the ORM for the child write at all — {@code
     * BookingRepository#declineConfirmedBulk} is a native statement that writes straight through to
     * the database, visible to this later statement in the SAME transaction without any Hibernate
     * flush. {@code clearAutomatically} is likewise unneeded: this leg never loads an {@code
     * Appointment} or child {@code Booking} entity into the persistence context in the first place,
     * so there is nothing stale to detach.
     *
     * @param appointmentIds the ids {@link #lockHeadersIfConfirmedBulk} actually locked — passing a
     *                       wider set is harmless (a not-locked id's row simply fails the {@code
     *                       status = 'CONFIRMED'} predicate as a no-op replay) but wastes a row scan
     * @param target         {@link com.beautica.booking.enums.BookingStatus#name()} — always {@code
     *                       DECLINED} for this cascade's three callers
     * @param reason         {@link com.beautica.booking.enums.CancellationReason#name()} — always
     *                       {@code PROVIDER_UNAVAILABLE}
     * @param note           always {@code null} (D5 — whole-visit decline carries no reason); kept
     *                       as a parameter, not hardcoded, for the same future-reuse rationale
     *                       {@link BookingRepository#declineConfirmedBulk}'s own {@code
     *                       providerComment} parameter documents
     * @return the ids, a subset of {@code appointmentIds}, that THIS CALL actually collapsed
     */
    @Query(value = """
            UPDATE appointments
               SET status = :target,
                   cancellation_reason = :reason,
                   client_cancellation_note = :note
             WHERE id IN (:appointmentIds)
               AND status = 'CONFIRMED'
               AND NOT EXISTS (
                   SELECT 1 FROM bookings b
                    WHERE b.appointment_id = appointments.id
                      AND b.status = 'CONFIRMED'
               )
            RETURNING id
            """, nativeQuery = true)
    List<UUID> collapseHeadersIfNoConfirmedSiblingsRemainBulk(
            @Param("appointmentIds") Collection<UUID> appointmentIds,
            @Param("target") String target,
            @Param("reason") String reason,
            @Param("note") String note);

    // ── Guest-PII retention / erase (phase 373) ───────────────────────────────
    /**
     * Retention-job header claim, step 1 (phase 373 D3/D6, audit-fix cycle 1): anonymises the visit
     * headers of the booking rows the SAME batch transaction just anonymised
     * ({@code BookingRepository#anonymiseDueGuestBookings}), once NO child of the header is left
     * un-anonymised. Same field treatment and {@code FOR UPDATE SKIP LOCKED} claim shape.
     *
     * <p>{@code = ANY (ARRAY(subquery))} on purpose (audit-fix cycle 2): the ARRAY subquery is an
     * InitPlan evaluated once over {@code bookings_pkey}, and its result becomes an
     * {@code Index Cond} on {@code appointments_pkey}. A plain {@code IN (subquery)} let the planner
     * pick a merge semi join that walks the whole open-header index in id order.
     *
     * <p>A header whose last two children were claimed by two concurrent instances can be missed by
     * both (each still sees the other's child as un-anonymised); {@link #anonymiseLeftoverGuestAppointments}
     * picks it up.
     *
     * @param bookingIds the booking ids returned by this batch's booking claim (non-empty, ≤ batch size)
     */
    @Modifying
    @Query(value = """
            UPDATE appointments a
               SET guest_name = :sentinel,
                   guest_surname = NULL,
                   guest_phone = NULL,
                   client_comment = NULL,
                   client_cancellation_note = NULL,
                   cancel_token_hash = NULL,
                   cancel_token_sealed = NULL,
                   guest_pii_anonymised_at = now(),
                   updated_at = now()
             WHERE a.id IN (
                   SELECT x.id FROM appointments x
                    WHERE x.id = ANY (ARRAY(
                          SELECT cb.appointment_id FROM bookings cb
                           WHERE cb.id IN (:bookingIds)
                             AND cb.appointment_id IS NOT NULL))
                      AND x.client_id IS NULL
                      AND x.guest_pii_anonymised_at IS NULL
                      AND x.client_detached_at IS NULL
                      AND x.booking_source IN ('LINK', 'STAFF')
                      AND NOT EXISTS (
                          SELECT 1 FROM bookings b
                           WHERE b.appointment_id = x.id
                             AND b.guest_pii_anonymised_at IS NULL)
                    FOR UPDATE SKIP LOCKED)
            RETURNING a.id
            """, nativeQuery = true)
    List<UUID> anonymiseGuestAppointmentsOfBookings(
            @Param("bookingIds") Collection<UUID> bookingIds,
            @Param("sentinel") String sentinel);

    /**
     * Retention-job header claim, step 2 — ended-visit sweep (phase 373 audit-fix cycle 2). A header
     * is due once it HAS children, NONE of them ends at or after the cutoff, and all of them are
     * anonymised — independent of the header's own {@code created_at}, so a late-recorded past visit
     * is not kept beyond {@code ends_at} + 12 months when step 1 missed its header in a race.
     * Candidates are driven from items anonymised since {@code recentSince} through the partial index
     * {@code idx_bookings_guest_pii_anonymised_visit} — never a scan of every open header.
     *
     * <p>The locking select is a {@code MATERIALIZED} CTE so {@code LIMIT}/{@code SKIP LOCKED} is evaluated exactly
     * once: the former {@code WHERE a.id IN (SELECT ... LIMIT n FOR UPDATE SKIP LOCKED)} form, under a nested-loop
     * semi-join that re-scans the sublink per outer row, skipped the rows it had already updated and claimed more
     * than {@code n} (same defect as {@code InAppNotificationRepository#deleteCreatedBefore}; pinned by
     * {@code GuestPiiRetentionIT}).
     */
    @Modifying
    @Query(value = """
            WITH due AS MATERIALIZED (
                SELECT x.id FROM appointments x
                 WHERE x.id IN (
                       SELECT r.appointment_id FROM bookings r
                        WHERE r.appointment_id IS NOT NULL
                          AND r.guest_pii_anonymised_at IS NOT NULL
                          AND r.guest_pii_anonymised_at >= :recentSince)
                   AND x.client_id IS NULL
                   AND x.guest_pii_anonymised_at IS NULL
                   AND x.client_detached_at IS NULL
                   AND x.booking_source IN ('LINK', 'STAFF')
                   AND NOT EXISTS (
                       SELECT 1 FROM bookings b
                        WHERE b.appointment_id = x.id
                          AND (b.ends_at >= :cutoff OR b.guest_pii_anonymised_at IS NULL))
                 ORDER BY x.id
                 LIMIT :batchSize
                 FOR UPDATE SKIP LOCKED
            )
            UPDATE appointments a
               SET guest_name = :sentinel,
                   guest_surname = NULL,
                   guest_phone = NULL,
                   client_comment = NULL,
                   client_cancellation_note = NULL,
                   cancel_token_hash = NULL,
                   cancel_token_sealed = NULL,
                   guest_pii_anonymised_at = now(),
                   updated_at = now()
              FROM due
             WHERE a.id = due.id
            RETURNING a.id
            """, nativeQuery = true)
    List<UUID> anonymiseEndedGuestAppointments(
            @Param("cutoff") OffsetDateTime cutoff,
            @Param("recentSince") OffsetDateTime recentSince,
            @Param("sentinel") String sentinel,
            @Param("batchSize") int batchSize);

    /**
     * Retention-job header claim, step 3 — the bounded leftover sweep (phase 373, audit-fix cycle 1).
     * Catches a child-less (orphan) header — due by its OWN age, {@code created_at < cutoff}, so a
     * fresh child-less header is NOT anonymised early — and, as a backstop, any old header whose
     * children are all anonymised but which steps 1 and 2 missed. Rides the partial
     * index {@code idx_appointments_guest_pii_due (created_at)}, whose predicate matches this WHERE.
     * {@code MATERIALIZED} CTE claim for the same reason as {@link #anonymiseEndedGuestAppointments}.
     */
    @Modifying
    @Query(value = """
            WITH due AS MATERIALIZED (
                SELECT x.id FROM appointments x
                 WHERE x.client_id IS NULL
                   AND x.guest_pii_anonymised_at IS NULL
                   AND x.client_detached_at IS NULL
                   AND x.created_at < :cutoff
                   AND x.booking_source IN ('LINK', 'STAFF')
                   AND NOT EXISTS (
                       SELECT 1 FROM bookings b
                        WHERE b.appointment_id = x.id
                          AND b.guest_pii_anonymised_at IS NULL)
                 ORDER BY x.created_at
                 LIMIT :batchSize
                 FOR UPDATE SKIP LOCKED
            )
            UPDATE appointments a
               SET guest_name = :sentinel,
                   guest_surname = NULL,
                   guest_phone = NULL,
                   client_comment = NULL,
                   client_cancellation_note = NULL,
                   cancel_token_hash = NULL,
                   cancel_token_sealed = NULL,
                   guest_pii_anonymised_at = now(),
                   updated_at = now()
              FROM due
             WHERE a.id = due.id
            RETURNING a.id
            """, nativeQuery = true)
    List<UUID> anonymiseLeftoverGuestAppointments(
            @Param("cutoff") OffsetDateTime cutoff,
            @Param("sentinel") String sentinel,
            @Param("batchSize") int batchSize);

    /**
     * Internal erase path (phase 373 D9): anonymises every not-yet-anonymised guest/walk-in visit
     * header of one E.164 phone, ignoring age.
     */
    @Modifying
    @Query(value = """
            UPDATE appointments
               SET guest_name = :sentinel,
                   guest_surname = NULL,
                   guest_phone = NULL,
                   client_comment = NULL,
                   client_cancellation_note = NULL,
                   cancel_token_hash = NULL,
                   cancel_token_sealed = NULL,
                   guest_pii_anonymised_at = now(),
                   updated_at = now()
             WHERE guest_phone = :phone
               AND client_id IS NULL
               AND guest_pii_anonymised_at IS NULL
               AND client_detached_at IS NULL
               AND booking_source IN ('LINK', 'STAFF')
            RETURNING id
            """, nativeQuery = true)
    List<UUID> anonymiseGuestAppointmentsByPhone(
            @Param("phone") String phone,
            @Param("sentinel") String sentinel);

    /**
     * Locks (id order) the phone's upcoming guest/walk-in visit headers: header {@code CONFIRMED} and
     * at least one {@code CONFIRMED} item not yet ended (phase 373 D12 step 2). See
     * {@code BookingRepository#lockUpcomingGuestSingleBookingIdsByPhone} for the race rationale. Fused
     * transaction-local 3s {@code lock_timeout} ({@code FOR UPDATE OF a} keeps the lock on the header only).
     */
    @Query(value = """
            SELECT a.id FROM appointments a
            CROSS JOIN (SELECT set_config('lock_timeout', '3s', true)) lock_cfg
             WHERE a.guest_phone = :phone
               AND a.client_id IS NULL
               AND a.guest_pii_anonymised_at IS NULL
               AND a.client_detached_at IS NULL
               AND a.booking_source IN ('LINK', 'STAFF')
               AND a.status = 'CONFIRMED'
               AND EXISTS (
                   SELECT 1 FROM bookings b
                    WHERE b.appointment_id = a.id
                      AND b.status = 'CONFIRMED'
                      AND b.ends_at > :now)
             ORDER BY a.id
             FOR UPDATE OF a
            """, nativeQuery = true)
    List<UUID> lockUpcomingGuestVisitIdsByPhone(
            @Param("phone") String phone,
            @Param("now") OffsetDateTime now);

    /**
     * Tokenless counterpart of {@link #consumeCancelTokenHash} for a STAFF walk-in visit header (phase 373
     * D12): same status flip and reason, guarded on {@code CONFIRMED} and account-less, and stamps
     * {@code updated_at} (D12). Returns 0 when a concurrent cancel already won.
     */
    @Modifying
    @Query(value = """
            UPDATE appointments
               SET status = 'CANCELLED',
                   cancellation_reason = 'CLIENT_CANCELLED',
                   cancel_token_hash = NULL,
                   cancel_token_sealed = NULL,
                   updated_at = now()
             WHERE id = :id
               AND status = 'CONFIRMED'
               AND client_id IS NULL
            """, nativeQuery = true)
    int cancelGuestVisitById(@Param("id") UUID id);

    /**
     * B527 (CLI-62) — header twin of {@link BookingRepository#attachGuestRowsByPhone}: the visit headers go first, then
     * the rows (a header and its rows always share one phone), inside the caller's transaction and under the same
     * per-phone lock. Same predicate; {@code guest_phone} cleared on the header too.
     *
     * @return headers attached
     */
    @org.springframework.data.jpa.repository.Modifying(flushAutomatically = true)
    @org.springframework.data.jpa.repository.Query(value = """
            UPDATE appointments
               SET client_id = :clientId,
                   client_linked_at = :at,
                   client_link_reason = :reason,
                   guest_phone = NULL,
                   cancel_token_hash = NULL,
                   cancel_token_sealed = NULL,
                   updated_at = :at
             WHERE client_id IS NULL
               AND guest_phone = :phone
               AND guest_pii_anonymised_at IS NULL
               AND client_detached_at IS NULL
               AND booking_source IN ('LINK', 'STAFF')
               AND NOT EXISTS (SELECT 1 FROM bookings rb
                                 JOIN masters rm ON rm.id = rb.master_id
                                 LEFT JOIN users rmu ON rmu.id = rm.user_id
                                 LEFT JOIN salons rs ON rs.id = rm.salon_id
                                 LEFT JOIN users rso ON rso.id = rs.owner_id
                                WHERE rb.appointment_id = appointments.id
                                  AND (rmu.is_review_account OR rso.is_review_account))
            """, nativeQuery = true)
    int attachGuestVisitsByPhone(@org.springframework.data.repository.query.Param("phone") String phone,
                                 @org.springframework.data.repository.query.Param("clientId") java.util.UUID clientId,
                                 @org.springframework.data.repository.query.Param("reason") String reason,
                                 @org.springframework.data.repository.query.Param("at") java.time.Instant at);
}
