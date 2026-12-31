package com.beautica.booking.repository;

import com.beautica.common.util.PlaceholderPhone;
import com.beautica.common.repository.TransactionLockTimeout;
import com.beautica.booking.dto.GuestCancelTokenTarget;
import com.beautica.booking.dto.GuestVisitItem;
import com.beautica.booking.entity.Booking;
import com.beautica.booking.enums.BookingStatus;
import com.beautica.booking.enums.CancellationReason;
import com.beautica.booking.repository.BookingViewAccess;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.sql.Date;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * <b>Every {@code m.user} join in this interface — fetch or projection — is a LEFT join, and must
 * stay one, with exactly ONE named exception listed below</b> (V157, phase 294 D1; the "fetch"-only
 * wording was corrected by the 2026-09 audit, finding 8, which found four INNER
 * {@code JOIN m.user}/{@code JOIN bm.user} PROJECTION joins hiding behind a sentence that only ever
 * spoke about fetch joins). {@code masters.user_id} became nullable when salon deletion started
 * hard-deleting staff accounts: a booking whose master has been detached still belongs to the
 * client who made it and must still load. An INNER {@code JOIN FETCH m.user} silently DROPS such a
 * row from the result set, which surfaces as a 404 on the client's own past booking rather than as
 * an error anywhere near the cause. Result sets are byte-for-byte identical for every attached
 * master, so the relaxation costs nothing today; the entity-count and statement-count gates in
 * {@code BookingPriceRangeContractIT} are unaffected (a to-one fetch join adds columns, never rows).
 * Read the provider's name through {@code Master#displayFirstName()} / {@code displayLastName()},
 * never {@code getMaster().getUser()}.
 *
 * <p><b>The ONE remaining INNER {@code bm.user} projection join is {@link #findViewAccessById}, and
 * the reason it stays is NOT the reason its former twin stayed.</b> Both were once described here as
 * "equivalently benign, because fail-closed". Fail-closed is not the same as harmless, and the
 * cycle-2 audit (finding 5) separated the two cases:
 * <ul>
 *   <li>{@link #findCompletionAccessById} MOVED to a LEFT join. It is live-wired into four
 *       {@code AuthorizationService} SpEL predicates ({@code canCancelBooking},
 *       {@code canCompleteBooking}, {@code canRescheduleBooking}, {@code canReviewClient}), so the
 *       dropped row was denying a SALON OWNER complete/decline/reschedule/review-client on a booking
 *       whose master account had been deleted — a 403 for the wrong party, not merely a safe one.
 *       See that method's javadoc.</li>
 *   <li>{@link #findViewAccessById} stays INNER purely because NOTHING REACHES IT. Its only two
 *       callers, {@code AuthorizationService#canViewBooking} and {@code #canManageBooking}, are
 *       themselves named by no {@code @PreAuthorize} SpEL and no service anywhere in {@code
 *       src/main} — the whole chain is dead. No production request observes its result, so nothing
 *       is being denied, and there is no behaviour to preserve or regression test to write.
 *       <b>The moment that chain acquires a live caller, relax this join too</b> — do not inherit
 *       the old "fail-closed, therefore benign" reasoning, which is exactly what hid finding 5 for
 *       a cycle.</li>
 * </ul>
 * Either way the {@code v.masterUserId().equals(actorId)} reads in {@code AuthorizationService} are
 * already null-guarded (2026-09 audit finding 7), so relaxing the remaining join is a one-line edit
 * plus a regression test, not a null-dereference hunt. Contrast
 * {@link #findAllCompletionAccessByAppointmentId}, where an inner join silently defeated an ALL-ROWS
 * contract and was an authorization BYPASS (2026-09 audit finding 2).
 */
public interface BookingRepository extends JpaRepository<Booking, UUID>, BookingRepositoryCustom,
        TransactionLockTimeout {

    // ── ID-only paginated queries — two-query pattern (Fix H1 — HHH90003004) ──
    //
    // JOIN FETCH + Pageable on a collection path forces Hibernate to load all rows
    // into memory and paginate in the application layer (HHH90003004). The fix is a
    // two-query pattern: (1) paginate on IDs only (no JOIN FETCH → correct SQL LIMIT/
    // OFFSET), then (2) batch-hydrate the full graph for only those IDs.

    @Query(value = """
            SELECT b.id FROM Booking b
            WHERE b.client.id = :clientId
            ORDER BY b.startsAt DESC
            """,
            countQuery = """
            SELECT COUNT(b) FROM Booking b
            WHERE b.client.id = :clientId
            """)
    Page<UUID> findIdsByClientId(@Param("clientId") UUID clientId, Pageable pageable);

    @Query(value = """
            SELECT b.id FROM Booking b
            WHERE b.client.id = :clientId AND b.status = :status
            ORDER BY b.startsAt DESC
            """,
            countQuery = """
            SELECT COUNT(b) FROM Booking b
            WHERE b.client.id = :clientId AND b.status = :status
            """)
    Page<UUID> findIdsByClientIdAndStatus(
            @Param("clientId") UUID clientId,
            @Param("status") BookingStatus status,
            Pageable pageable);

    // ── Phase 26.1 — collapsed filtered query family ───────────────────────────
    //
    // findIdsByMasterId / findIdsByMasterIdAndStatus and findIdsBySalonIds /
    // findIdsBySalonIdsAndStatus collapsed into ONE filtered query per scope, so
    // 26.2 (date range), 26.3 (sort) and 26.4 (service filter) each edit a single
    // query instead of four.
    //
    // Phase 26.1 audit fix (Finding 1 — HIGH, backend-perf): findIdsByMasterIdFiltered and
    // findIdsBySalonIdsFiltered originally used the (:statuses IS NULL OR b.status IN :statuses)
    // sentinel idiom here. That idiom is NOT sargable — PgJDBC's default prepareThreshold=5 makes
    // Postgres fall back to a GENERIC plan after the 5th execution, one that cannot see the bound
    // value and so cannot fold away the dead OR branch (measured ~19x slower on a 503k-row table,
    // scaling with the provider's row count). Both methods now live in BookingRepositoryCustom /
    // BookingRepositoryCustomImpl, built dynamically via org.springframework.data.jpa.domain
    // .Specification (see BookingSpecifications for the full rationale) so the emitted SQL
    // contains ONLY the predicates actually requested — no dead branch, and each predicate shape
    // gets its own Postgres plan-cache entry. Method signatures are unchanged, so every caller
    // (BookingService) needed no changes. Phase 26.3 replaced the (then still hardcoded)
    // ORDER BY b.startsAt DESC with a translation of pageable.getSort() into Criteria Orders —
    // see BookingRepositoryCustomImpl.findIdPage — because Sort.getProperty() is a validated,
    // whitelisted value by the time it reaches this layer (BookingService#normalizeBookingSort).
    //
    // hydrateClientBookingDetails (formerly findClientBookingDetails) carried the same sentinel
    // idiom — Finding 2 (MEDIUM) — on THREE predicates (statuses, from/toExclusive, serviceIds),
    // deliberately left as-is through Phase 26.4 because a straight Specification/Criteria
    // rewrite would have had to re-express the query's five PII salon-precedence CASE WHEN
    // expressions in a second language. Phase 26.7.1 closed this gap via a hybrid: filtering
    // moved to BookingRepositoryCustom#findIdsByClientIdFiltered (a Specification ID page, same
    // sargable shape as findIdsByMasterIdFiltered), and the JPQL projection above was reduced to
    // a pure WHERE b.id IN :ids hydrate — the SELECT/CASE block itself was never touched. See
    // that method's javadoc for the full history.

    @Query(value = """
            SELECT b.id FROM Booking b
            JOIN b.master m
            JOIN m.salon s
            JOIN s.owner o
            WHERE s.id = :salonId
            AND o.id = :ownerId
            AND m.isActive = true
            ORDER BY b.startsAt DESC
            """,
            countQuery = """
            SELECT COUNT(b) FROM Booking b
            JOIN b.master m
            JOIN m.salon s
            JOIN s.owner o
            WHERE s.id = :salonId
            AND o.id = :ownerId
            AND m.isActive = true
            """)
    Page<UUID> findIdsBySalonIdAndOwnerId(
            @Param("salonId") UUID salonId,
            @Param("ownerId") UUID ownerId,
            Pageable pageable);

    @Query(value = """
            SELECT b.id FROM Booking b
            JOIN b.master m
            JOIN m.salon s
            JOIN s.owner o
            WHERE s.id = :salonId
            AND o.id = :ownerId
            AND m.isActive = true
            AND b.status = :status
            ORDER BY b.startsAt DESC
            """,
            countQuery = """
            SELECT COUNT(b) FROM Booking b
            JOIN b.master m
            JOIN m.salon s
            JOIN s.owner o
            WHERE s.id = :salonId
            AND o.id = :ownerId
            AND m.isActive = true
            AND b.status = :status
            """)
    Page<UUID> findIdsBySalonIdAndOwnerIdAndStatus(
            @Param("salonId") UUID salonId,
            @Param("ownerId") UUID ownerId,
            @Param("status") BookingStatus status,
            Pageable pageable);

    // ── SALON_OWNER multi-salon queries (Fix HIGH-1) ───────────────────────────
    //
    // The previous approach resolved salonId via userRepository.findSalonIdById which only
    // returns a value for invited roles (SALON_ADMIN, SALON_MASTER). For SALON_OWNER the
    // relationship is stored on Salon.owner_id, not User.salonId — always returning empty.
    // findIdsBySalonIdsFiltered accepts a pre-resolved list of salonIds (from SalonRepository
    // .findIdsByOwnerIdAndIsActiveTrue) and joins through master → salon, covering all active
    // salons owned by the actor in a single query. Implemented in BookingRepositoryCustomImpl
    // (Specification-based, see the Phase 26.1 audit-fix comment above / BookingSpecifications)
    // rather than as a @Query here.

    // The provider "Графік" (calendar) query — a booking is born CONFIRMED (track 24.x
    // auto-confirm), so it appears here the instant it is created.
    @Query(value = """
            SELECT b.id FROM Booking b
            WHERE b.master.id = :masterId
            AND b.startsAt >= :from
            AND b.startsAt < :to
            AND b.status IN (com.beautica.booking.enums.BookingStatus.CONFIRMED,
                             com.beautica.booking.enums.BookingStatus.COMPLETED)
            ORDER BY b.startsAt ASC
            """,
            countQuery = """
            SELECT COUNT(b) FROM Booking b
            WHERE b.master.id = :masterId
            AND b.startsAt >= :from
            AND b.startsAt < :to
            AND b.status IN (com.beautica.booking.enums.BookingStatus.CONFIRMED,
                             com.beautica.booking.enums.BookingStatus.COMPLETED)
            """)
    Page<UUID> findActiveIdsByMasterIdAndStartsAtBetween(
            @Param("masterId") UUID masterId,
            @Param("from") OffsetDateTime from,
            @Param("to") OffsetDateTime to,
            Pageable pageable);

    // ── Phase 26.5 — GET /bookings/me/booked-days (day-rail dot set) ──────────
    //
    // THE RAIL MUST AGREE WITH THE LIST IT NAVIGATES TO. A dot exists to say "tap here and
    // you will find bookings"; a dot on a day the destination list renders empty is a
    // user-visible lie. So a query below carries a status predicate only where a locked decision
    // pinned its own screen's DEFAULT visibility rule — today that is the master rail alone; the
    // other two are deliberately unfiltered (see below). Where a status is unknown to one side,
    // the rail and the list must still make the SAME choice about it — see the allow-list
    // paragraph below, which is how that agreement is preserved.
    //
    // findBookedDatesByMasterId (master's own «Мої записи» rail) — EXCLUDES CANCELLED and
    // DECLINED (locked product decision, user, 2026-08-13). That screen hides both by
    // default: they are one unit to the user, because the who-cancelled distinction was
    // collapsed on 2026-07-15 and both now render the identical «Скасовано» badge. A day
    // whose ONLY bookings are cancelled/declined must therefore NOT be dotted — tapping it
    // would open an empty day. NOT_COMPLETED (no-show) is deliberately NOT excluded: it
    // stays visible in that list as the master's own record of a client who did not turn
    // up, and it feeds the two-sided client rating. COMPLETED and CONFIRMED obviously stay.
    //
    // The predicate is written as an ALLOW-list (`IN ('CONFIRMED','COMPLETED','NOT_COMPLETED')`),
    // NOT as the deny-list `NOT IN ('CANCELLED','DECLINED')` that expresses the same product rule
    // more directly. The two are LOGICALLY IDENTICAL and cannot diverge: chk_booking_status pins
    // the domain to exactly five values — V113__remove_pending_booking_status.sql:14 backfilled
    // every PENDING row to CONFIRMED, :33-37 rebuilt the constraint as ('CONFIRMED','DECLINED',
    // 'COMPLETED','NOT_COMPLETED','CANCELLED'), and V115:25 ran VALIDATE CONSTRAINT on it, so the
    // allow-list is the exact set complement of the deny-list at the DB level. ('PENDING' is
    // retired for good; no PENDING row can exist or be inserted — do not re-derive this.)
    //
    // WHY THE ALLOW-LIST FORM IS LOAD-BEARING (backend-perf HIGH, 2026-08-13). The IN form is
    // byte-for-byte the WHERE clause of the partial index
    // idx_bookings_master_past_partition_starts_at (V130__bookings_partition_past_master_index.sql
    // :67-69). Postgres's predicate_implied_by is a SYNTACTIC matcher: it proves the IN form
    // implies that index predicate trivially, and cannot prove it of the NOT IN form at all.
    // Measured on local Postgres, 100,053 bookings, post-VACUUM ANALYZE, over the real client
    // window (mobile sends today ± 180 days, booked_days_notifier.dart:86 — a 361-day span):
    //   NOT IN => Bitmap Heap Scan on idx_bookings_master_starts_at, 3,038 rows dropped by a
    //             post-fetch Filter, 269 shared buffers;
    //   IN     => Index Only Scan using idx_bookings_master_past_partition_starts_at,
    //             Heap Fetches: 0, 40 shared buffers.
    // 6.7x the buffer traffic. And the Seq Scan that V130 was written to eliminate is REACHABLE on
    // the NOT IN form — an earlier revision of this comment claimed it "was not reproduced here",
    // which was a single-window artifact and is RETRACTED. Plan sweep (backend-perf, 2026-08-13,
    // 50,000-booking master inside the same 100,053-booking dataset, post-VACUUM ANALYZE):
    //   366d cap, recent      NOT IN: SEQ SCAN, 90,525 rows dropped by Filter, 2,179 buffers,
    //                                 11.7 ms  |  IN: Index Only Scan, 79 buffers, 4.5 ms
    //   366d cap, 2026-fwd    NOT IN: SEQ SCAN, 2,179 buffers, 13.5 ms
    //                                 |  IN: Index Only Scan, 52 buffers, 2.4 ms
    //   366d cap, 2024        NOT IN: Bitmap Heap Scan, 6,588 rows dropped by Filter, 577 buffers,
    //                                 4.9 ms   |  IN: Index Only Scan, 81 buffers
    //   real client window    NOT IN: Bitmap Heap Scan, 271 buffers, 2.5 ms
    //   (361d, today ± 180)           |  IN: Index Only Scan, 43 buffers, 1.9 ms
    // Every window returns the IDENTICAL 354-row result (symmetric-difference check = 0): this is
    // purely a plan difference, never a semantic one. Not every window degrades — the 2024 row is a
    // span sitting wholly inside that master's dense history, so the range predicate estimates low
    // and a bitmap path still wins for both forms. The Seq Scan appears when a 366-day window
    // reaches the master's SPARSE FORWARD TAIL (start >= ~2026-01-01): the planner over-estimates
    // there (17,243 rows estimated vs 5,745 actual) and seq cost 4263.27 undercuts the bitmap
    // alternative. That is a shape production traffic grows into, not a synthetic one.
    //
    // AND THE REAL CLIENT WINDOW SITS 2.2% FROM THAT CLIFF. On today ± 180 days the planner chooses
    // Bitmap Heap at cost=1456.19..4155.68 over a forced Seq Scan at cost=0.00..4245.59 — a 2.2%
    // margin that a single ANALYZE re-sample can flip. So the allow-list is LOAD-BEARING, not
    // cosmetic or stylistic: it takes the choice away from the planner by giving the status
    // predicate an index it can syntactically match. Do NOT rewrite this back to the more readable
    // NOT IN form believing the regression is hypothetical — it has been measured at 30x buffers
    // and 3.5x latency, and the window production actually sends is marginal. The NOT IN plan is
    // the one free to degrade that way precisely because it has no matchable index for the status
    // predicate at all and is left to the planner's row estimates (Anti-Bug §E).
    //
    // V130's own header (:30-37)
    // already establishes this precedent on the sibling query: BookingSpecifications#partition
    // carries a logically redundant statusIn(...) conjunct existing purely to make this same index
    // matchable. This is the second instance of the same rule, not a new one.
    //
    // A SIXTH STATUS IS NOT A SILENT EVENT. Adding one requires a migration that rewrites
    // chk_booking_status (that is the only way a new value can ever be stored), and that migration
    // is the review checkpoint — grep for the constraint and this query is found. So the allow-list
    // does not hide a future status behind an invisible default; it makes the reviewer name it.
    //
    // AND THE ALLOW-LIST IS THE SHAPE THAT KEEPS RAIL AND LIST AGREEING. Mobile's day list calls
    // GET /bookings/me with an explicit status ALLOW-list on the wire
    // (BookingStatus.visibleInDayListByDefault — `filterable` minus {CANCELLED, DECLINED}), because
    // that endpoint has no "exclude" parameter. Matching that shape here means an unknown sixth
    // status is treated the SAME way by both sides — neither dots it nor lists it — instead of the
    // deny-list's split verdict (rail dots the day, list returns nothing, so the master taps into
    // an empty day). Agreement is the invariant this whole block exists to protect; the allow-list
    // preserves it, the deny-list breaks it in the cosmetic direction. (Mobile still renders any
    // row it does decode: an unrecognised wire status becomes BookingStatus.unknown, never a
    // dropped row — so a genuinely reachable booking is never invisible in the list itself.)
    //
    // findBookedDatesBySalonIds / findBookedDatesByClientId deliberately carry NO status
    // predicate — unchanged. The 2026-08-13 decision was scoped to the MASTER's rail only;
    // the owner and client screens have not had their list filters changed, so adding one
    // here would break the very agreement this block exists to preserve. Revisit only
    // together with those screens' own default filters.
    //
    // (Contrast findActiveIdsByMasterIdAndStartsAtBetween above, whose CONFIRMED/COMPLETED
    // allow-list serves a different question — "which bookings are live" — not "which days
    // does the list have rows for".)
    //
    // Native + SELECT DISTINCT on a timezone-converted date expression: JPQL has no
    // AT TIME ZONE function, and grouping must happen in Postgres, not by loading every booking row
    // into heap and reducing in Java. Note the two cardinalities are very different and only the
    // first is bounded by the date span: at most 367 rows are RETURNED (the range is inclusive of
    // both bounds and ScheduleDateMath#assertSpanWithinMax caps the span at 366), but the number of
    // rows SCANNED to produce them is the master's whole booking volume inside that window and is
    // unbounded by anything here — measured at 4,558 index entries for a 10,000-booking master on
    // the real 361-day client window. That is exactly why the index match below is load-bearing:
    // the DISTINCT is cheap, the scan feeding it is not. The half-open
    // [:from, :toExclusive) bound on starts_at mirrors BookingService's LocalDate ->
    // OffsetDateTime conversion (from.atStartOfDay(TimeZones.KYIV), to.plusDays(1)
    // .atStartOfDay(TimeZones.KYIV)) exactly, so a dot here and a day-filtered result on
    // GET /bookings/me agree on the RANGE. (They agree on the ROW SET too, provided the
    // caller asks GET /bookings/me for the same statuses its screen shows — for the master
    // rail that means passing status=CONFIRMED,COMPLETED,NOT_COMPLETED, now literally the same
    // allow-list this query names, so the two sides are textually comparable rather than
    // complementary — see the allow-list paragraph above. GET /bookings/me's
    // "no status param => no filter" contract is unchanged.)
    //
    // The 'Europe/Kyiv' literal below cannot be replaced with a bound parameter reliably
    // (AT TIME ZONE's right-hand operand is polymorphic; Postgres can fail to infer a bound
    // parameter's type there) nor with a reference to the Java constant TimeZones.KYIV
    // (native SQL has no access to JVM constants) — it is intentionally a literal, kept in
    // sync with TimeZones.KYIV's value ("Europe/Kyiv") by convention. Update both together.
    //
    // Return type is java.sql.Date, NOT java.time.LocalDate (CRITICAL fix, backend-qa
    // BookingMyBookedDaysIT, 2026-07-17). A native scalar projection returns the raw JDBC type
    // the driver produces for a `date` column — java.sql.Date — and Spring Data's
    // QueryExecutionResultHandler / GenericConversionService has no java.sql.Date -> LocalDate
    // converter registered for that path (that conversion machinery is Hibernate's
    // entity-attribute JSR-310 support, which a native scalar projection never goes through).
    // Declaring List<LocalDate> here made every call 500 with ConverterNotFoundException. The
    // caller (BookingService#getMyBookedDays) converts via java.sql.Date::toLocalDate, which is
    // lossless here because the value is already the Kyiv calendar date computed by the
    // `AT TIME ZONE 'Europe/Kyiv'` expression above, not a UTC-zoned instant — toLocalDate() on a
    // java.sql.Date reads its stored year/month/day fields directly, no zone reinterpretation.

    @Query(value = """
            SELECT DISTINCT (b.starts_at AT TIME ZONE 'Europe/Kyiv')::date AS d
            FROM bookings b
            WHERE b.master_id = :masterId
              AND b.starts_at >= :from
              AND b.starts_at < :toExclusive
              AND b.status IN ('CONFIRMED', 'COMPLETED', 'NOT_COMPLETED')
            ORDER BY d
            """, nativeQuery = true)
    List<Date> findBookedDatesByMasterId(
            @Param("masterId") UUID masterId,
            @Param("from") OffsetDateTime from,
            @Param("toExclusive") OffsetDateTime toExclusive);

    @Query(value = """
            SELECT DISTINCT (b.starts_at AT TIME ZONE 'Europe/Kyiv')::date AS d
            FROM bookings b
            WHERE b.salon_id IN (:salonIds)
              AND b.starts_at >= :from
              AND b.starts_at < :toExclusive
            ORDER BY d
            """, nativeQuery = true)
    List<Date> findBookedDatesBySalonIds(
            @Param("salonIds") Collection<UUID> salonIds,
            @Param("from") OffsetDateTime from,
            @Param("toExclusive") OffsetDateTime toExclusive);

    @Query(value = """
            SELECT DISTINCT (b.starts_at AT TIME ZONE 'Europe/Kyiv')::date AS d
            FROM bookings b
            WHERE b.client_id = :clientId
              AND b.starts_at >= :from
              AND b.starts_at < :toExclusive
            ORDER BY d
            """, nativeQuery = true)
    List<Date> findBookedDatesByClientId(
            @Param("clientId") UUID clientId,
            @Param("from") OffsetDateTime from,
            @Param("toExclusive") OffsetDateTime toExclusive);

    /**
     * Batch-hydrates a bounded set of booking IDs with the full association graph.
     * Always called with the result of an ID-only page query, so the IN list size
     * equals the configured page size (default 20) — never unbounded.
     *
     * <p><b>Phase 242 — the fetched salon is {@code b.salon}, NOT {@code m.salon}.</b> The address
     * block {@code BookingDetailResponse#from} renders is the BOOKING's snapshot (see that class's
     * javadoc), and it reads real properties ({@code getName()}, {@code getStreet()},
     * {@code getLocationNote()}) which INITIALISE the proxy — unlike {@code salonId}'s
     * identifier-only read, which was free. Leaving the fetch on {@code m.salon} would therefore
     * cost one extra SELECT per distinct booked salon per page, exactly the N+1 this query exists
     * to prevent. Consequence to keep in mind: {@code master.getSalon()} is no longer fetch-joined
     * here.
     *
     * <p><b>Why that consequence is free on this path — and what would make it not free.</b> Be
     * precise about which dereferences are actually cheap, because the two look alike:
     * {@code getSalon().getId()} is an identifier read Hibernate serves off an UNINITIALISED
     * proxy without a statement, but {@code getSalon().getOwner()} — {@code AuthorizationService}'s
     * ownership walk — is a PROPERTY read that INITIALISES the {@code Salon} proxy (only the
     * trailing {@code .getId()} on the resulting {@code User} proxy is free). The reason it still
     * costs nothing here is NOT proxy-avoidance, it is FK coincidence: in the ordinary (un-rotated)
     * shape {@code bookings.salon_id == masters.salon_id}, so {@code master.getSalon()} resolves to
     * the {@code Salon} this query already materialised from {@code b.salon} in the persistence
     * context and there is no proxy left to initialise. When the two FKs DIVERGE — the master has
     * rotated salons since the booking, or gone independent — that walk issues a real
     * {@code SELECT ... FROM salons}, measured at 3 &rarr; 4 statements on the detail read
     * ({@code BookingPriceRangeContractIT#OWNER_DETAIL_STATEMENTS_ROTATED}). The conclusion (free
     * on the aligned shape, which is what this list path serves) is unchanged; the stated reason
     * is. Since the phase-242 audit's finding 1, {@code AuthorizationService#enforceCanViewBooking}
     * no longer runs that walk at all for the owning CLIENT; since its finding 2, neither does
     * {@code BookingService#computeProviderCanReviewClient}, which used to re-enter the identical
     * walk on {@code GET /bookings/&#123;id&#125;} a few statements later and cancelled out the
     * first fix on that surface. The walk survives for the salon OWNER, who genuinely needs the
     * row to authorize.
     *
     * <p><b>Deliberately does NOT fetch the salon's {@code owner}</b> — as with
     * {@link #findByIdWithFullGraph}.
     * {@code Salon.owner} is {@code LAZY}, so the fetch join was never an EAGER mitigation, and
     * none of this method's three callers dereferences it: {@code BookingDetailResponse#from}
     * (via {@code BookingService#listProviderBookings}) reads only the salon's name / street /
     * buildingNo / locationNote plus its cityId / districtId, {@code BookingResponse#from} (via
     * {@code MasterService#getMasterCalendar}) touches no salon at all, and
     * {@code NotificationOutboxDrainWorker#dispatchAll} never calls {@code getSalon()}. Restoring
     * it costs an extra join to {@code users} and a full {@code User} row — {@code password_hash}
     * included — hydrated per distinct salon on every provider booking-list and master-calendar
     * page. {@link #findByIdWithFullGraph} does not fetch {@code s.owner} either, for the same
     * reason: the {@code AuthorizationService} ownership checks its callers feed read
     * {@code master.getSalon().getOwner().getId()}, whose FINAL hop — the {@code User} identifier —
     * is served off the uninitialised {@code User} proxy without a statement, so the fetch bought
     * nothing there and was removed alongside this one. (The EARLIER hop, {@code getOwner()}
     * itself, does initialise the {@code Salon}; fetching {@code s.owner} would not have avoided
     * that, it would only have added the {@code users} row on top.)
     *
     * <p>The "no caller dereferences it" half of that claim is now enforced, not merely asserted:
     * {@code BookingPriceRangeContractIT#should_notScaleStatementCount_when_salonMasterPageHasManyBookings}
     * pins the statement count of a provider page whose rows carry a REAL salon — the only fixture
     * shape in which a {@code Salon.owner} proxy exists at all — so a regression that starts walking
     * it shows up as 6 -&gt; 7 there. Note the gate detects a dereference of a non-identifier
     * property on the {@code Salon}; the {@code User} identifier at the end of
     * {@code getOwner().getId()} is served off the uninitialised {@code User} proxy and costs
     * nothing, which is why {@code AuthorizationService}'s checks would not have needed
     * {@code s.owner} fetched even if they did run here.
     */
    @Query("""
            SELECT b FROM Booking b
            LEFT JOIN FETCH b.client
            JOIN FETCH b.master m
            LEFT JOIN FETCH m.user
            LEFT JOIN FETCH b.salon
            JOIN FETCH b.masterService ms
            JOIN FETCH ms.serviceDefinition
            WHERE b.id IN :ids
            """)
    List<Booking> findAllByIdsWithGraph(@Param("ids") List<UUID> ids);

    /**
     * How many DISTINCT {@code STAFF} walk-in VISITS have been created for one recipient phone since
     * {@code since} — the per-recipient SMS-spend cap enforced by
     * {@code StaffBookingService#assertWalkInSmsBudgetForPhone} (SEC MEDIUM, 2026-08-18; widened to
     * count visits rather than rows, Phase 22.13).
     *
     * <p><b>The unit is the VISIT, not the row.</b> {@code registerWalkInConfirmationSms} fires
     * exactly once per visit regardless of its service count (Phase 22.13), so a query that counted
     * {@code bookings} rows would let a single N-service walk-in burn N units of a budget that exists
     * to cap MESSAGES: a 5-service visit would exhaust {@code MAX_WALK_INS_PER_PHONE_PER_WINDOW} by
     * itself and 429 the very next legitimate walk-in for that phone for the rest of the window.
     *
     * <p>{@code coalesce(b.appointment_id, b.id)} is load-bearing. Pre-22.12 STAFF rows have
     * {@code appointment_id = NULL} and each one IS its own visit — collapsing every NULL row into
     * one {@code DISTINCT} bucket via a bare {@code appointment_id} would silently hand a prober an
     * unlimited budget, since a NULL {@code appointment_id} means "no header", not "the same header".
     * Falling back to the row's own {@code id} keeps every legacy row counted individually while every
     * post-22.12 visit's N chained rows collapse to the one header they share.
     *
     * <p>Counted in the DB rather than in an in-memory bucket so the limit survives a restart and
     * holds across instances; {@code bookings} already records the exact fact being limited.
     *
     * <p><b>Every status counts, deliberately.</b> The cost being bounded is the CONFIRMATION SMS,
     * which is dispatched at create time and cannot be recalled — so a create/cancel loop must not
     * refund budget. Filtering to {@code CONFIRMED} would make cancelling the way to reset the cap,
     * i.e. would hand the attacker the lever this query exists to remove.
     *
     * <p>{@code BookingSource.STAFF} scopes it to the walk-in path only: a guest (LINK) booking's
     * phone is OTP-verified and already throttled by {@code PhoneOtpService}, and an APP booking has
     * no {@code guestPhone} at all.
     *
     * <p>Native, not JPQL: {@code coalesce} over an FK id and a PK id is awkward to express in JPQL,
     * and the predicate already mirrors {@code idx_bookings_staff_walkin_phone} (V138:
     * {@code (guest_phone, created_at) WHERE booking_source = 'STAFF'}) expressed in SQL — served by
     * that index for the range, then a per-row heap fetch of {@code appointment_id}. Not index-only,
     * and deliberately not widened to make it so: the matched set is bounded by the cap this very
     * query enforces, so the extra heap fetch is cheap by construction.
     *
     * <p>The row-counting predecessor of this query has been DELETED, not left beside this one — two
     * counters with different denominators is precisely how a future edit re-introduces the
     * row-vs-visit bug.
     */
    @Query(value = """
            SELECT count(DISTINCT coalesce(b.appointment_id, b.id))
              FROM bookings b
             WHERE b.guest_phone = :phone
               AND b.booking_source = 'STAFF'
               AND b.created_at > :since
            """, nativeQuery = true)
    long countStaffWalkInVisitsForPhoneSince(@Param("phone") String phone, @Param("since") Instant since);

    /**
     * B527 audit (HIGH) — the attached half of the per-phone walk-in cap: STAFF visits created since {@code since} that
     * were attached to this CLIENT account at create (their {@code guest_phone} is NULL, so
     * {@link #countStaffWalkInVisitsForPhoneSince} cannot see them). Same distinct-visit denominator. Bounded by the
     * client's own STAFF rows in the window.
     */
    @Query(value = """
            SELECT count(DISTINCT coalesce(b.appointment_id, b.id))
              FROM bookings b
             WHERE b.client_id = :clientId
               AND b.booking_source = 'STAFF'
               AND b.created_at > :since
            """, nativeQuery = true)
    long countStaffVisitsForClientSince(@Param("clientId") UUID clientId, @Param("since") Instant since);

    /**
     * Phase 431 — one phone's SMS activity since {@code since}, both halves in ONE statement: the walk-in
     * VISITS {@link #countStaffWalkInVisitsForPhoneSince} counts (same predicate, same V138 index) and the
     * guest reschedule SMS sent to that phone. Used ONLY by {@code GuestRescheduleSmsBudget#tryReserve},
     * which spends the shared {@link PhoneSmsBudgetUsage#total()}. The walk-in create keeps calling
     * {@link #countStaffWalkInVisitsForPhoneSince} alone (pre-431 plan and verdict, user rule 2026-10-30:
     * one provider's reschedule SMS must never block another's walk-in), so it never scans the send log.
     *
     * <p>The send log stores no phone: its destination is the booking's own {@code guest_phone}, reached
     * by PK join from the {@code sent_at}-indexed window. Callers hold {@link #acquireWalkInPhoneLock}
     * first, so neither half can be read stale. Aliases are quoted so the projection getters match.
     */
    @Query(value = """
            SELECT (SELECT count(DISTINCT coalesce(b.appointment_id, b.id))
                      FROM bookings b
                     WHERE b.guest_phone = :phone
                       AND b.booking_source = 'STAFF'
                       AND b.created_at > :since) AS "walkInVisits",
                   (SELECT count(*)
                      FROM guest_reschedule_sms_sends s
                      JOIN bookings rb ON rb.id = s.booking_id
                     WHERE rb.guest_phone = :phone
                       AND s.sent_at > :since) AS "rescheduleSends"
            """, nativeQuery = true)
    PhoneSmsBudgetUsage countPhoneSmsBudgetUsedSince(@Param("phone") String phone, @Param("since") Instant since);

    /**
     * Phase 478 audit-fix cycle 1 — everything the walk-in provider-cancellation message budget
     * ({@code GuestRescheduleSmsBudget#tryReserveWalkInCancellation}) needs, in ONE statement under the per-phone lock:
     * <ul>
     *   <li>{@code walkInVisits} + {@code rescheduleSends} — the shared per-phone budget, same predicates as
     *       {@link #countPhoneSmsBudgetUsedSince};</li>
     *   <li>{@code visitCharged} — another service line of the same walk-in visit ({@code appointmentId}, may be
     *       {@code null}) was already DECLINED and its cancellation message reserved since {@code since} (GST-75: the
     *       visit already spent its budget charge, so this line's message goes out without spending another). Known
     *       edge (accepted, no {@code kind} column): a RESCHEDULE reservation on a sibling that was later declined
     *       also counts as "already charged";</li>
     *   <li>{@code cancellationMessages} — DECLINED walk-in lines of this phone, other than {@code bookingId}, whose
     *       cancellation message was released in the window: their own reservation row, or a reservation on a
     *       DECLINED sibling of their visit (the free-ride lines, which hold no row). Feeds the hard per-phone
     *       ceiling. Conservative: a declined sibling whose message is still queued counts already.
     *       Driven from the {@code sent_at}-windowed send log (cost bounded by the window, not the phone's
     *       history), fanned out to {@code c} by PK or {@code idx_bookings_appointment}. The charged reservation's
     *       booking must carry the same phone — visit lines share one guest phone, and erasure/retention null it
     *       per phone or long after the window.</li>
     * </ul>
     */
    @Query(value = """
            SELECT (SELECT count(DISTINCT coalesce(b.appointment_id, b.id))
                      FROM bookings b
                     WHERE b.guest_phone = :phone
                       AND b.booking_source = 'STAFF'
                       AND b.created_at > :since) AS "walkInVisits",
                   (SELECT count(*)
                      FROM guest_reschedule_sms_sends s
                      JOIN bookings rb ON rb.id = s.booking_id
                     WHERE rb.guest_phone = :phone
                       AND s.sent_at > :since) AS "rescheduleSends",
                   (CAST(:appointmentId AS uuid) IS NOT NULL AND EXISTS (
                        SELECT 1
                          FROM guest_reschedule_sms_sends s
                          JOIN bookings sib ON sib.id = s.booking_id
                         WHERE sib.appointment_id = CAST(:appointmentId AS uuid)
                           AND sib.id <> :bookingId
                           AND sib.status = 'DECLINED'
                           AND s.sent_at > :since)) AS "visitCharged",
                   (SELECT count(*)
                      FROM (SELECT sib.id
                              FROM guest_reschedule_sms_sends s
                              JOIN bookings sib ON sib.id = s.booking_id
                             WHERE s.sent_at > :since
                               AND sib.guest_phone = :phone
                               AND sib.booking_source = 'STAFF'
                               AND sib.status = 'DECLINED'
                               AND sib.id <> :bookingId
                            UNION
                            SELECT c.id
                              FROM guest_reschedule_sms_sends s
                              JOIN bookings sib ON sib.id = s.booking_id
                              JOIN bookings c ON c.appointment_id = sib.appointment_id
                             WHERE s.sent_at > :since
                               AND sib.guest_phone = :phone
                               AND sib.status = 'DECLINED'
                               AND c.guest_phone = :phone
                               AND c.booking_source = 'STAFF'
                               AND c.status = 'DECLINED'
                               AND c.id <> :bookingId) cm) AS "cancellationMessages"
            """, nativeQuery = true)
    WalkInCancellationBudgetUsage readWalkInCancellationBudgetSince(@Param("phone") String phone,
                                                                    @Param("appointmentId") UUID appointmentId,
                                                                    @Param("bookingId") UUID bookingId,
                                                                    @Param("since") Instant since);

    /**
     * Phase 431 — provider reschedules of one guest booking/visit ({@code scopeId}: the appointment id
     * for a visit, else the booking id) since {@code since}. Callers hold the per-master advisory lock,
     * which every reschedule of that booking/visit also takes, so count-then-insert cannot race.
     * Index {@code idx_guest_provider_reschedules_scope_at}.
     */
    @Query(value = """
            SELECT count(*) FROM guest_provider_reschedules
             WHERE scope_id = :scopeId AND rescheduled_at > :since
            """, nativeQuery = true)
    long countGuestProviderReschedulesSince(@Param("scopeId") UUID scopeId, @Param("since") Instant since);

    /** Phase 431 — records one provider reschedule of a guest booking/visit (see the count above). */
    @Modifying
    @Query(value = """
            INSERT INTO guest_provider_reschedules (scope_id, booking_id, rescheduled_at)
            VALUES (:scopeId, :bookingId, :at)
            """, nativeQuery = true)
    int recordGuestProviderReschedule(@Param("scopeId") UUID scopeId, @Param("bookingId") UUID bookingId,
                                      @Param("at") Instant at);

    /** Phase 431 — retention: rows past the 24 h window are dead weight. */
    @Modifying
    @Query(value = "DELETE FROM guest_provider_reschedules WHERE rescheduled_at < :cutoff", nativeQuery = true)
    int deleteGuestProviderReschedulesBefore(@Param("cutoff") Instant cutoff);

    // ── Client booking-detail projection (Phase 19.3; sentinel removed Phase 26.7.1) ──
    /**
     * Hydrates a bounded set of booking ids into the enriched
     * {@link com.beautica.booking.dto.BookingDetailResponse} projection for {@code GET
     * /bookings/me} (CLIENT role): every field that DTO needs for a client row, plus a
     * {@code reviewExists} flag via {@code LEFT JOIN Review}. {@code mu.professionalTitle} rides
     * the same {@code JOIN m.user mu} already used for {@code mu.firstName}/{@code mu.lastName}
     * — no additional join, and the column is nullable (a master may never have set a title).
     *
     * <p>Phase B1's {@code m.avgRating}/{@code m.reviewCount} likewise ride the {@code JOIN
     * b.master m} alias this query has always carried (it already selects {@code m.id}) — two more
     * scalars on the same {@code masters} row, so no additional join and no aggregate subquery.
     * They are selected RAW; the zero-review-to-null rule is applied once, in Java, by {@code
     * BookingDetailResponse#masterAvgRatingOrNull}, shared with the entity mapper path so the two
     * cannot drift.
     *
     * <p><b>Phase 242 — {@code s} is {@code LEFT JOIN b.salon}, the BOOKING's own snapshot, not
     * {@code LEFT JOIN m.salon}.</b> That is a one-line RE-POINT of an alias this query has always
     * carried, not an added join: {@code s} is referenced ONLY by {@code s.name} and the five
     * {@code CASE WHEN} columns below, all of which are display fields describing the premises the
     * client is travelling to. Keying them off the master's LIVE affiliation served a rotated
     * master's NEW salon's {@code locationNote} — a door code for premises the client never booked
     * at — on every OLD booking. {@code b.salon.id} (Phase B2) now resolves through the very same
     * alias, so {@code salonId} and {@code salonName} can no longer disagree.
     *
     * <p>{@code locationNote}, {@code street}, {@code buildingNo}, {@code cityId} and
     * {@code districtId} are resolved by {@code CASE WHEN s.id IS NOT NULL THEN s.X ELSE mu.X END}
     * — salon-presence wins outright, even when the salon's own column is {@code NULL}. This
     * mirrors {@link com.beautica.booking.dto.BookingDetailResponse#from} exactly: {@code salon
     * != null ? salon.getX() : masterUser.getX()}, with {@code salon = booking.getSalon()} on both
     * sides. <b>Do not use {@code COALESCE(s.X, mu.X)}
     * here</b> — {@code COALESCE} falls through to the master's own value whenever the salon's
     * column is {@code NULL}, which for a salon booking leaks the master's personal
     * data (e.g. their home door code). Phase 242 changed WHICH salon the predicate keys off and
     * nothing about the predicate itself. Riding the {@code LEFT JOIN b.salon s} /
     * {@code JOIN m.user mu} aliases — no additional join (still 7).
     *
     * <p><b>Phase 26.7.1 — the sentinel is gone; this is now a pure {@code IN :ids} hydrate.</b>
     * Prior to this phase the {@code WHERE} clause carried {@code b.client.id = :clientId} plus
     * three {@code (:x IS NULL OR …)} sentinel predicates (statuses, {@code CAST}-guarded
     * {@code from}/{@code toExclusive}, and {@code serviceIds}) — the same non-sargable idiom
     * Phase 26.1 removed from the provider paths (Finding 2, MEDIUM, backend-perf), left
     * deliberately unconverted here because a straight Criteria rewrite would have had to
     * re-express the five PII {@code CASE WHEN} salon-precedence expressions below in a second
     * language (Option A in the phase doc), risking a silent leak of a salon-employed master's
     * home address onto a salon booking. Phase 26.7.1's hybrid (Option C) resolves this without
     * that risk: the filtering — the mandatory {@code b.client.id = :clientId} scope plus the
     * optional status/date-range/serviceId predicates — moved to a dynamic
     * {@link org.springframework.data.jpa.domain.Specification} ID page,
     * {@code BookingRepositoryCustom#findIdsByClientIdFiltered} (see
     * {@link BookingSpecifications#clientIdEquals}), built with the exact same sargable,
     * no-dead-branch technique as {@code findIdsByMasterIdFiltered}. THIS method now does only
     * the hydrate half: given a bounded page of ids from that ID-page query, it re-emits the
     * verbatim {@code SELECT new ClientBookingDetailProjection(…)} projection — including all
     * five {@code CASE WHEN} expressions, copied character-for-character, never re-expressed —
     * against a single {@code WHERE b.id IN :ids}. No sentinel, no {@code CAST}, no {@code
     * :clientId}/{@code :statuses}/{@code :from}/{@code :toExclusive}/{@code :serviceIds}
     * parameters remain on this query; ownership and filtering are enforced entirely upstream, on
     * the ID page. {@code BookingService#listClientBookings} composes the two calls and
     * re-imposes the ID page's order onto these hydrated rows (an {@code IN} clause does not
     * guarantee row order), mirroring the provider path's
     * {@code findIdsByMasterIdFiltered}/{@code findIdsBySalonIdsFiltered} +
     * {@code findAllByIdsWithGraph} two-query pattern exactly.
     *
     * <p><b>{@code JOIN b.client} is an INNER join here on purpose, and that is not the bug it is on
     * {@link #findByIdWithFullGraph}.</b> This query serves the CLIENT listing only, whose ID page
     * is {@code b.client.id = :clientId} — so every id it is ever handed already has a client. A
     * null-client row ({@code booking_source} {@code 'LINK'} guest or {@code 'STAFF'} walk-in, V89 /
     * V137 {@code chk_bookings_guest_fields}: {@code client_id IS NULL}) can therefore never reach
     * this method's {@code :ids}, and the inner join is a structural assertion of that rather than a
     * silent filter. Recorded because "inner JOIN b.client" reads like the CRITICAL track-24.7
     * finding on the provider-side graph queries: it is not, and a future auditor should not chase a
     * missing walk-in here (QA GAP 4, 2026-08-20). If this projection is ever reused by a provider
     * or mixed-scope listing, the join must become {@code LEFT JOIN} in the same change.
     *
     * <p><b>Discovery locality is district-primary via the salon link</b> — the salon's
     * city/district/address wins when the master is salon-employed, else the master's own
     * user row. This mirrors {@code SearchService}'s {@code COALESCE(salon, user)} rule so
     * the booking detail and search results agree on a provider's locality. The projection
     * returns the FK ids only; {@code BookingService} resolves the {@code name_uk} labels
     * through the {@code DiscoveryLocationResolver} M2 seam (§E: batched, not per row).
     *
     * <p>{@code ids} is always the bounded (page-size, default 20) result of
     * {@code findIdsByClientIdFiltered} — never an unbounded, caller-supplied collection. This is
     * the same bounded-{@code IN} contract {@link #findAllByIdsWithGraph} already documents for
     * the provider path.
     *
     * <p><b>Ordering is derived upstream, on the ID page — this query carries no {@code ORDER
     * BY}.</b> As of Phase 26.7.1 the {@link Sort} that used to reach this method (pre-validated
     * and pre-normalized by {@code BookingService#normalizeBookingSort}: whitelisted to
     * {@code startsAt} alone since Phase 26.8 retired {@code priceAtBooking} — no repeat of that
     * property is accepted either — defaulted to {@code startsAt DESC} when unsorted, always
     * carrying a trailing {@code id ASC} tiebreaker) is instead
     * translated into Criteria {@code Order}s by
     * {@code BookingRepositoryCustomImpl.findIdPage} — the same choke point the provider
     * ID-page queries already use. This unifies both roles' sort discipline onto one code path;
     * see {@code findIdsByClientIdFiltered}'s javadoc for the full contract.
     *
     * <p><b>{@code m.user} is a {@code LEFT JOIN} and must stay one</b> (V157 / phase 294 D1 —
     * 2026-09 audit finding 6). This is an ID-then-hydrate pair: the ID page returns N ids, and an
     * INNER {@code JOIN m.user} would hydrate only N&minus;1 of them the moment ONE of the page's
     * bookings has a DETACHED master (staff {@code users} row hard-deleted), silently DESYNCING the
     * page — {@code totalElements} still says N while the content list is short, and the missing row
     * is the client's OWN past booking. The name columns therefore {@code COALESCE} onto the V157
     * {@code detached_*} snapshot, which is exactly what {@code Master#displayFirstName()} /
     * {@code displayLastName()} return on the entity path, so this projection and
     * {@code BookingDetailResponse#from(Booking, ...)} render the identical provider name for the
     * same booking. Every OTHER {@code mu.*} column resolves to {@code null} for a detached master —
     * {@code professionalTitle}, {@code avatarUrl}, {@code role} ({@code masterType}) and the
     * independent-master locality fallbacks — which is the SAME contract the entity path already
     * has ({@code masterUser != null ? masterUser.getRole() : null}); all are declared nullable on
     * {@link com.beautica.booking.dto.BookingDetailResponse}.
     */
    @Query(value = """
            SELECT new com.beautica.booking.repository.ClientBookingDetailProjection(
                b.id,
                b.client.id,
                m.id,
                ms.id,
                sd.name,
                b.status,
                b.startsAt,
                b.endsAt,
                b.priceAtBooking,
                b.durationMinutesAtBooking,
                b.createdAt,
                b.client.firstName,
                b.client.lastName,
                COALESCE(mu.firstName, m.detachedFirstName),
                COALESCE(mu.lastName, m.detachedLastName),
                mu.professionalTitle,
                b.clientComment,
                b.providerComment,
                b.clientCancellationNote,
                mu.avatarUrl,
                mu.role,
                s.name,
                CASE WHEN s.id IS NOT NULL THEN s.cityId ELSE mu.cityId END,
                CASE WHEN s.id IS NOT NULL THEN s.districtId ELSE mu.districtId END,
                CASE WHEN s.id IS NOT NULL THEN s.street ELSE mu.street END,
                CASE WHEN s.id IS NOT NULL THEN s.buildingNo ELSE mu.buildingNo END,
                CASE WHEN s.id IS NOT NULL THEN s.locationNote ELSE mu.locationNote END,
                sd.category,
                CASE WHEN r.id IS NOT NULL THEN true ELSE false END,
                b.priceMaxAtBooking,
                b.appointment.id,
                b.client.avatarUrl,
                m.avgRating,
                m.reviewCount,
                b.salon.id,
                b.client.avgRating,
                b.client.reviewCount
            )
            FROM Booking b
            JOIN b.client
            JOIN b.master m
            LEFT JOIN m.user mu
            LEFT JOIN b.salon s
            JOIN b.masterService ms
            JOIN ms.serviceDefinition sd
            LEFT JOIN Review r ON r.booking = b
            WHERE b.id IN :ids
            """)
    List<ClientBookingDetailProjection> hydrateClientBookingDetails(@Param("ids") Collection<UUID> ids);

    // ── Full-graph single lookup (Fix M6 — lazy loads on mutation response) ────

    /**
     * <b>Guest (LINK) bookings ({@code client_id IS NULL}, V89) must resolve here too</b> —
     * {@code client} is a {@code LEFT JOIN FETCH}, not an inner join. An inner join here
     * silently excludes every null-client row, which made the provider transition paths (backing
     * {@code /complete}, {@code /decline}, {@code /not-complete}) and {@code getBooking}
     * ({@code GET /bookings/{id}}) 404 for ANY guest booking — the entire provider-side guest
     * lifecycle was unreachable (CRITICAL finding, track 24.7 audit). See
     * {@link #findAllByIdsWithGraph} for the sibling batch-hydrate query with the same fix.
     *
     * <p><b>Phase 242 — {@code LEFT JOIN FETCH b.salon}, not {@code m.salon}</b>, for the reason
     * spelled out on {@link #findAllByIdsWithGraph}: {@code BookingDetailResponse#from} now reads
     * real properties off the BOOKING's salon snapshot, so that is the association this graph must
     * materialise. {@code AuthorizationService#isAuthorizedToManageBooking} /
     * {@code #hasProviderAuthorityOverBooking} still walk {@code master.getSalon()}, but only to
     * an identifier ({@code getOwner().getId()}), and for an un-rotated master the FK matches the
     * fetched {@code b.salon} row so the persistence context answers without a statement.
     *
     * <p><b>Deliberately does NOT fetch the salon's {@code owner}</b> — the third and last removal
     * of this dead fetch, after {@link #findAllByIdsWithGraph} and
     * {@code findActiveByClientIdAndIdempotencyKey}. It was dead for two independent reasons:
     * <ol>
     *   <li>Every {@code getOwner()} in {@code src/main/java} is either a null check or
     *       {@code .getId()} ({@code AuthorizationService} x7, {@code MasterService#requireOwner},
     *       {@code SalonResponse#from}). Hibernate serves an identifier off an uninitialised proxy
     *       without a statement, so nothing on these paths ever needed the row.</li>
     *   <li>{@code Salon.owner} is {@code @ManyToOne(LAZY)} on a {@code nullable = false} column
     *       ({@code Salon}), so Hibernate always hands back a proxy without a DB hit — the
     *       {@code getOwner() != null} guards never initialise it and never evaluate false.</li>
     * </ol>
     * The fetch therefore cost an extra join into {@code users} plus a full {@code User} row
     * ({@code password_hash} included) on all six callers — {@code BookingService} (getBooking and
     * the decline/complete/cancel/reschedule paths) and {@code ReviewService#createReview} —
     * and bought nothing. Pinned by
     * {@code BookingPriceRangeContractIT#should_notHydrateTheSalonOwner_when_loadingABookingDetail}:
     * a statement count cannot detect a re-added fetch join (a fetch join widens an existing join
     * rather than issuing a statement), so that gate counts HYDRATED ENTITIES instead — the same
     * split of responsibilities as {@code SALON_MASTER_PAGE_ENTITIES} guarding
     * {@link #findAllByIdsWithGraph}.
     */
    @Query("""
            SELECT b FROM Booking b
            LEFT JOIN FETCH b.client
            JOIN FETCH b.master m
            LEFT JOIN FETCH m.user
            LEFT JOIN FETCH b.salon
            JOIN FETCH b.masterService ms
            JOIN FETCH ms.serviceDefinition
            WHERE b.id = :id
            """)
    Optional<Booking> findByIdWithFullGraph(@Param("id") UUID id);

    /**
     * Only the window of one booking, by primary key — two columns, no joins, no managed entity.
     * Serves the provider-initiated {@code CLIENT_BOOKING_CONFLICT} (redacted body carries only
     * the window), so the client's booking at another salon is never hydrated.
     */
    @Query("""
            SELECT new com.beautica.booking.repository.BookingTimeRange(b.startsAt, b.endsAt)
            FROM Booking b
            WHERE b.id = :id
            """)
    Optional<BookingTimeRange> findTimeRangeById(@Param("id") UUID id);

    /**
     * Phase 401 D8 — the reviewable bookings of a VISIT-keyed review invite: the COMPLETED LINK guest bookings
     * (phase 434: or STAFF walk-in bookings) with {@code client_id IS NULL} of {@code appointmentId}, ordered by {@code startsAt}. One statement, same fetch graph
     * as {@link #findByIdWithFullGraph} (master + user, salon, service definition), because the guest review page reads
     * the master name, the salon name and the service name of every row and the review create path reads
     * {@code m.user}. Plus {@code m.salon} (phase 401 audit-fix): the provider card's master-visibility rule reads
     * {@code master.getSalon().isActive()}, which was otherwise one lazy SELECT per GET. Bounded by the visit's size (at most 10 items). Unscoped: the caller
     * ({@code GuestReviewService#resolveInviteBookings}) only ever passes an invite's own subject.
     */
    @Query("""
            SELECT b FROM Booking b
            JOIN FETCH b.master m
            LEFT JOIN FETCH m.user
            LEFT JOIN FETCH m.salon
            LEFT JOIN FETCH b.salon
            JOIN FETCH b.masterService ms
            JOIN FETCH ms.serviceDefinition
            WHERE b.appointment.id = :appointmentId
              AND b.status = com.beautica.booking.enums.BookingStatus.COMPLETED
              AND b.bookingSource IN (com.beautica.booking.enums.BookingSource.LINK,
                                      com.beautica.booking.enums.BookingSource.STAFF)
              AND b.client IS NULL
            ORDER BY b.startsAt ASC, b.id ASC
            """)
    List<Booking> findGuestReviewableByAppointmentIdWithGraph(@Param("appointmentId") UUID appointmentId);

    /**
     * Phase 401 D8 — the reviewable booking of a BOOKING-keyed review invite (V215): {@code bookingId} only when it
     * still has no visit header ({@code appointment_id IS NULL}) and is a COMPLETED LINK guest or (phase 434) STAFF
     * walk-in booking ({@code client_id IS NULL}); otherwise empty. Same fetch graph as
     * {@link #findGuestReviewableByAppointmentIdWithGraph}.
     */
    @Query("""
            SELECT b FROM Booking b
            JOIN FETCH b.master m
            LEFT JOIN FETCH m.user
            LEFT JOIN FETCH m.salon
            LEFT JOIN FETCH b.salon
            JOIN FETCH b.masterService ms
            JOIN FETCH ms.serviceDefinition
            WHERE b.id = :bookingId
              AND b.appointment IS NULL
              AND b.status = com.beautica.booking.enums.BookingStatus.COMPLETED
              AND b.bookingSource IN (com.beautica.booking.enums.BookingSource.LINK,
                                      com.beautica.booking.enums.BookingSource.STAFF)
              AND b.client IS NULL
            """)
    Optional<Booking> findGuestReviewableSingleBookingWithGraph(@Param("bookingId") UUID bookingId);

    /**
     * All chained booking rows of ONE multi-service visit (BE-3), ordered by {@code startsAt}
     * ascending. That ordering is retained unconditionally, but "back-to-back" is NOT: once any
     * item has been rescheduled individually (phase 30.1's relaxed contiguity —
     * {@code AppointmentTransitionService#rescheduleAppointmentItem}), consecutive rows may be
     * separated by a legal gap. Callers must not assume adjacency from this ordering alone.
     *
     * <p>Naturally bounded — a visit holds at most {@code SlotCalculationService.MAX_SERVICES_PER_VISIT}
     * (10) rows — so no {@code Pageable} is needed (§E-3). Rides the partial index
     * {@code idx_bookings_appointment} (V125, {@code WHERE appointment_id IS NOT NULL}). Hydrates the
     * SAME graph as {@link #findByIdWithFullGraph} ({@code master.user}, <b>{@code booking.salon}</b>,
     * {@code masterService.serviceDefinition}) so {@code AppointmentDetailResponse.from} reads the
     * master summary + per-item service name with no lazy load or N+1. Phase 242 re-pointed the
     * salon fetch from {@code m.salon} to {@code b.salon}: the visit's address block is resolved
     * from the ITEM's own salon snapshot ({@code AppointmentDetailResponse#from} reads
     * {@code first.getSalon()}), which is real-property access and would otherwise lazy-load.
     * {@code b.client} is fetched (LEFT, a guest row has none) since B589: the review wall reads the client's
     * own {@code is_review_account} flag on the per-item transitions, and a lazy proxy there cost one extra
     * statement for every real provider (the item projection itself still does not read it).
     */
    @Query("""
            SELECT b FROM Booking b
            JOIN FETCH b.master m
            LEFT JOIN FETCH m.user
            LEFT JOIN FETCH b.salon
            LEFT JOIN FETCH b.client
            JOIN FETCH b.masterService ms
            JOIN FETCH ms.serviceDefinition sd
            JOIN FETCH sd.serviceType
            WHERE b.appointment.id = :appointmentId
            ORDER BY b.startsAt ASC
            """)
    List<Booking> findByAppointmentIdWithGraph(@Param("appointmentId") UUID appointmentId);

    /**
     * The booking {@code bookingId} plus, when it belongs to a multi-service visit, every other row of that visit — in
     * ONE statement, for {@code GuestBookingDetailsText} (Telegram details after linking). Without an
     * {@code appointment_id} the subquery yields {@code NULL}, so only the booking itself matches.
     *
     * <p>The details text needs only booking columns and the visit header, whose sealed token builds the link, so only
     * {@code b.appointment} is fetched. {@code b.client} is only null-checked, which the FK answers without a
     * statement. Bounded by one visit ({@code SlotCalculationService.MAX_SERVICES_PER_VISIT} rows); no ordering — the
     * caller sorts.
     */
    @Query("""
            SELECT b FROM Booking b
            LEFT JOIN FETCH b.appointment
            WHERE b.id = :bookingId
               OR b.appointment.id = (SELECT l.appointment.id FROM Booking l WHERE l.id = :bookingId)
            """)
    List<Booking> findWithVisitForGuestDetails(@Param("bookingId") UUID bookingId);

    /**
     * Multi-header form of {@link #findByAppointmentIdWithGraph} with the SAME graph (phase 373
     * audit-fix cycle 1): the internal guest-PII erase cancels every upcoming visit of one phone and
     * needs each visit's items fully loaded for the guest-cancel seam's notifications — one statement
     * instead of one per visit. Distinct from {@link #findByAppointmentIdsWithGraph}, whose graph is
     * deliberately narrowed to sibling reads and must not be widened. Bounded by the caller: the
     * upcoming visits of a single phone.
     */
    @Query("""
            SELECT b FROM Booking b
            JOIN FETCH b.master m
            LEFT JOIN FETCH m.user
            LEFT JOIN FETCH b.salon
            JOIN FETCH b.masterService ms
            JOIN FETCH ms.serviceDefinition
            WHERE b.appointment.id IN :appointmentIds
            ORDER BY b.appointment.id ASC, b.startsAt ASC
            """)
    List<Booking> findByAppointmentIdInWithFullGraph(@Param("appointmentIds") Collection<UUID> appointmentIds);

    /**
     * The chained booking rows of SEVERAL visits at once — the notification-drain counterpart of
     * {@link #findByAppointmentIdWithGraph}, which resolves ONE visit.
     *
     * <p><b>Why a batch variant rather than a loop over the single-id query.</b>
     * {@code NotificationOutboxDrainWorker} claims up to {@code BATCH_SIZE} (50) outbox rows per
     * drain, and a single created visit contributes TWO visit-aware rows ({@code NEW_BOOKING} +
     * {@code STATUS_CHANGED}, both keyed to the same lead booking), so resolving per entry issued
     * the same visit query twice per visit and up to 50 times per batch. Worse, those queries ran
     * DURING phase 2, which is contractually connection-free (see the drain worker's class javadoc)
     * — each one checked a Hikari connection back out in between ~25 s SMTP calls. This method
     * hydrates every visit in the batch in ONE statement, inside the phase-2 pre-load block that
     * already bulk-loads the lead bookings, so phase 2 takes no connection after dispatch begins.
     *
     * <p><b>{@code JOIN FETCH b.appointment} is load-bearing, not decoration.</b> The header's
     * status is what distinguishes a WHOLE-visit transition from a PER-ITEM one (
     * {@code AppointmentTransitionService#declineAppointment} vs {@code #declineAppointmentItem}),
     * which the item rows alone cannot express. The drain runs with {@code open-in-view: false} and
     * no transaction, so an unfetched {@code Appointment} would be an uninitialised proxy on a
     * detached row and reading {@code getStatus()} would throw {@code LazyInitializationException}
     * — this fetch is the only reason it is safe.
     *
     * <p><b>The graph is scoped to exactly what a SIBLING row is read for, and no wider.</b> These
     * rows feed {@code BookingVisitResolver} → {@code BookingVisit} only, whose consumers touch
     * {@code masterService.serviceDefinition.name}, booking scalars, {@code appointment.getStatus()}
     * and the {@code master}/{@code client} IDENTIFIERS used by the resolver's tenancy filter.
     * Identifiers resolve off the uninitialised LAZY proxy without a statement (pinned by
     * {@code MultiServiceNotificationIT#should_takeNoFurtherStatement_when_theResolverReadsSiblingPartyIdsOffDetachedProxies}),
     * so {@code b.master}, {@code m.user} and {@code b.salon} are deliberately NOT fetched: they
     * bought nothing and cost three extra joins plus a full {@code users} row — {@code password_hash}
     * and client PII included — per sibling, resident in the phase-2 working set for the whole
     * dispatch loop. Same defect class as the one {@link #findAllByIdsWithGraph} documents. Do NOT
     * re-add a fetch here without a consumer that dereferences a NON-identifier property.
     *
     * <p>Bounded by construction: at most {@code BATCH_SIZE} distinct appointment ids, each holding
     * at most {@code SlotCalculationService.MAX_SERVICES_PER_VISIT} (10) rows, so no
     * {@code Pageable} is needed (§E-3). Rides the partial index {@code idx_bookings_appointment}
     * (V125, {@code WHERE appointment_id IS NOT NULL}).
     *
     * <p>The {@code ORDER BY} carries the {@code appointment.id} leg ONLY, to keep the
     * {@code groupingBy} bucket contents deterministic across runs. The former trailing
     * {@code b.startsAt} leg was dead weight: {@code BookingVisit#of} re-sorts every bucket into
     * {@code startsAt, id} order regardless (item order must survive a later per-item reschedule, so
     * that sort cannot be delegated to SQL), and nothing between the two reads positionally except
     * {@code items.get(0).getAppointment()}, whose header status is identical for every row of a
     * bucket.
     */
    @Query("""
            SELECT b FROM Booking b
            JOIN FETCH b.appointment a
            JOIN FETCH b.masterService ms
            JOIN FETCH ms.serviceDefinition
            WHERE b.appointment.id IN :appointmentIds
            ORDER BY b.appointment.id ASC
            """)
    List<Booking> findByAppointmentIdsWithGraph(@Param("appointmentIds") List<UUID> appointmentIds);

    // ── Calendar / overlap queries (kept as native SQL) ────────────────────────

    // ── Idempotency lookup — partial-index aligned (Fix M5) ───────────────────

    /**
     * Matches the partial unique index {@code uq_client_idempotency_key_active}
     * which covers only CONFIRMED rows (track 24.x — a booking is born CONFIRMED). Filtering by
     * status here allows the planner to use the partial index rather than scanning all rows.
     *
     * <p>Intentional design: idempotency keys can be reused once a booking reaches a
     * terminal state (COMPLETED, CANCELLED, etc.) — a repeat request creates a new booking.
     * This avoids permanent client-side key exhaustion for long-lived users.
     *
     * <p><b>Fetch graph is scoped to exactly what {@link com.beautica.booking.dto.BookingResponse
     * BookingResponse#from} reads</b>, and no wider. This query runs on EVERY {@code POST /bookings}
     * that carries an idempotency key — not only on a replay — so every association fetched here is
     * paid for on the create hot path. Its sole production caller is
     * {@code BookingService#createBooking}, which maps the {@code Optional} straight through
     * {@code BookingResponse::from} and returns the record; the entity never escapes that
     * expression, so nothing downstream can dereference an association this query did not fetch.
     * {@code BookingResponse#from} touches {@code getId}, {@code getClient().getId()},
     * {@code getMaster().getId()}, {@code getMasterService().getId()},
     * {@code getMasterService().getServiceDefinition().getName()} and scalar columns — hence
     * client + masterService + serviceDefinition are fetched and nothing else is.
     *
     * <p><b>Deliberately does NOT fetch {@code m.user}, {@code m.salon} or {@code s.owner}</b>
     * (all three {@code LAZY}, so the joins were never an EAGER mitigation — same defect class as
     * {@link #findAllByIdsWithGraph}). Together they cost two extra joins into {@code users} plus
     * one into {@code salons}, hydrating a full {@code User} row — {@code password_hash} included —
     * for both the master and the salon owner, on every keyed create. {@code b.master} itself stays
     * fetch-joined: {@code getMaster().getId()} alone would be served by an uninitialised proxy, so
     * dropping it is a separate behavioural question this note does not settle.
     *
     * <p><b>{@code client} is a {@code LEFT JOIN FETCH}</b> (Phase 300 §8 defensive widening — this
     * query's own {@code WHERE b.client.id = :clientId} predicate already makes a detached row
     * ({@code client_id IS NULL}) structurally unreachable here, since {@code NULL = :clientId}
     * never matches; kept an INNER join would have been equally correct today, but a bare INNER
     * {@code JOIN FETCH} on an association {@code chk_bookings_guest_fields} now allows to be null
     * is exactly the shape the Phase 300 audit sweep flags, so it is widened here too rather than
     * left as the one exception).
     */
    @Query("""
            SELECT b FROM Booking b
            LEFT JOIN FETCH b.client
            JOIN FETCH b.master
            JOIN FETCH b.masterService ms
            JOIN FETCH ms.serviceDefinition
            WHERE b.client.id = :clientId
              AND b.idempotencyKey = :idempotencyKey
              AND b.status = com.beautica.booking.enums.BookingStatus.CONFIRMED
            """)
    Optional<Booking> findActiveByClientIdAndIdempotencyKey(
            @Param("clientId") UUID clientId,
            @Param("idempotencyKey") String idempotencyKey);

    /**
     * The occupied {@code [startsAt, endsAt)} intervals of a master's CONFIRMED bookings
     * overlapping {@code [windowStart, windowEnd)}, ordered by start. <b>THE single-master booking read
     * behind the per-master availability computation</b> — the per-day slot list ({@code
     * SlotCalculationService#getAvailableSlots}, one target day), the calendar day projection ({@code
     * SlotCalculationService#getBookableWorkingDays}) and the free-slot bookability gate ({@code
     * hasBookableFutureSlot}); the range consumers load their whole window ONCE per master and slice it
     * per-day in memory ({@code SlotCalculationService#loadOccupiedByDay}) rather than issuing one query
     * per day. <b>Phase 315:</b> the salon catalogue's bookability gate
     * ({@code SlotCalculationService#filterBookableAssignmentsBatch}) no longer calls this per master —
     * it calls {@link #findActiveTimeRangesByMasterIdsInRange} ONCE for every master in the salon. This
     * method's javadoc previously called that gate "batched" while it still looped this finder once per
     * master; that was false when written and is corrected here.
     *
     * <p><b>Projection, not entities (Perf MEDIUM-1; extended to the day path 2026-08-11).</b> Returns
     * {@link BookingTimeRange} — the only two columns any consumer reads. This replaced a {@code SELECT *}
     * native sibling ({@code findOverlappingByMaster}) that hydrated full managed {@code Booking} entities
     * (20+ columns incl. guest PII and the cancel token) purely to call two getters; that sibling was
     * deleted once the day path moved here, so no non-projection variant survives for a caller to reach
     * for by accident (Anti-Bug §E-1). The overlap predicate ({@code starts_at < windowEnd AND ends_at >
     * windowStart}) is byte-identical to the one it replaced — a booking whose tail spills past a day
     * boundary is still returned — and the query still rides {@code idx_bookings_master_slot_overlap}
     * ({@code (master_id, starts_at, ends_at) WHERE status = 'CONFIRMED'}, V113:61-64).
     *
     * <p>Callers must pass a narrow window: a single target day for the slot list, or the ≤730-day booking
     * horizon for the range consumers (Anti-Bug §E-3 — not an unbounded scan).
     */
    @Query("""
            SELECT new com.beautica.booking.repository.BookingTimeRange(b.startsAt, b.endsAt)
            FROM Booking b
            WHERE b.master.id = :masterId
              AND b.status = com.beautica.booking.enums.BookingStatus.CONFIRMED
              AND b.startsAt < :windowEnd
              AND b.endsAt   > :windowStart
            ORDER BY b.startsAt ASC
            """)
    List<BookingTimeRange> findActiveTimeRangesByMasterInRange(
            @Param("masterId") UUID masterId,
            @Param("windowStart") OffsetDateTime windowStart,
            @Param("windowEnd") OffsetDateTime windowEnd
    );

    /**
     * Phase 315 (D1/D4) — the multi-master sibling of {@link #findActiveTimeRangesByMasterInRange},
     * used ONLY by the batched bookability gate ({@code SlotCalculationService#filterBookableBatch}:
     * the salon catalogue, the wish list and the strict search verdict), which resolves every master
     * in ONE statement instead of one per master.
     *
     * <p>Same predicate and same {@code [windowStart, windowEnd)} semantics as the single-master
     * finder. Which index serves it is the planner's choice and differs between custom and generic
     * plans: the phase 766 measurement saw {@code no_overlapping_bookings} and
     * {@code idx_bookings_master_past_partition_starts_at}.
     *
     * <p><b>B523 perf fix — native {@code unnest}.</b> The ids are JOINED as
     * {@code unnest(CAST(:masterIds AS uuid[]))} — one bind whatever the set size (the strict search
     * passes up to 2 000 masters), looked up per master — the
     * {@code MasterServiceRepository#findBookableAssignmentDurationsByMasterIds} pattern; it replaced
     * the JPQL {@code IN :masterIds} form, which expanded one bind parameter per id. The ids must be
     * distinct; callers MUST short-circuit an empty array.
     *
     * <p><b>One row per master (phase 766 D6).</b> The {@code LATERAL} aggregate returns each
     * master's starts and ends as two parallel arrays of whole microseconds since the epoch (the
     * precision of {@code timestamptz}, so nothing is rounded), ordered by start as the single-master
     * finder is. A projection row per booking cost half of a national period resolve. A master
     * without a booking in the window has no row. No sort across masters.
     */
    @Query(value = """
            SELECT req.master_id AS masterId,
                   occupied.starts AS starts,
                   occupied.ends   AS ends
            FROM unnest(CAST(:masterIds AS uuid[])) AS req(master_id)
            CROSS JOIN LATERAL (
                SELECT array_agg(CAST(extract(epoch FROM b.starts_at) * 1000000 AS bigint)
                                 ORDER BY b.starts_at, b.ends_at) AS starts,
                       array_agg(CAST(extract(epoch FROM b.ends_at) * 1000000 AS bigint)
                                 ORDER BY b.starts_at, b.ends_at) AS ends
                FROM bookings b
                WHERE b.master_id = req.master_id
                  AND b.status = 'CONFIRMED'
                  AND b.starts_at < :windowEnd
                  AND b.ends_at   > :windowStart
            ) AS occupied
            WHERE occupied.starts IS NOT NULL
            """, nativeQuery = true)
    List<BookingMasterTimeRanges> findActiveTimeRangesByMasterIdsInRange(
            @Param("masterIds") UUID[] masterIds,
            @Param("windowStart") OffsetDateTime windowStart,
            @Param("windowEnd") OffsetDateTime windowEnd
    );

    /**
     * Fused post-advisory-lock check for every booking-CREATE path (Phase 337 QA follow-up, LOW
     * perf) — replaces the TWO statements ({@code MasterRepository#isBookableFresh} then the former
     * {@code existsOverlap}) that used to run back-to-back, immediately after the per-master
     * advisory lock and before the insert, with ONE round trip that returns both facts as separate
     * columns. See {@link PostLockSlotCheck} for the column-to-predicate mapping and
     * {@code PostLockSlotGuard} (the sole caller, shared by all 4 create paths) for how the two
     * facts are turned into the 404-vs-409 decision.
     *
     * <p><b>{@code LEFT JOIN salons}, never an inner join.</b> An {@code INDEPENDENT_MASTER} has
     * {@code salon_id IS NULL}; an inner join would drop that row entirely and turn a bookable
     * independent master's re-check into a false "master not found" — the exact native-SQL analogue
     * of the {@code LEFT JOIN m.salon} rule {@code MasterRepository#isBookableFresh} (now deleted)
     * and {@code MasterBookability} both documented for the JPQL/Java form of this same predicate.
     *
     * <p><b>Bookability is read from the SAME row the overlap {@code EXISTS} scans against</b> — one
     * {@code masters} probe, one {@code bookings} probe, one round trip. A master row that does not
     * exist at all (hard delete rather than detach) yields an empty {@link Optional}, which the
     * caller treats identically to {@code masterBookable == false}.
     *
     * <p>Callers must already hold the per-master advisory lock (salt {@code 0}) before invoking —
     * this is the atomic post-lock re-check, not a substitute for taking it.
     */
    @Query(value = """
            SELECT
              (m.is_active AND (m.salon_id IS NULL OR s.is_active)) AS master_bookable,
              EXISTS (
                SELECT 1 FROM bookings b
                 WHERE b.master_id = :masterId
                   AND b.status = 'CONFIRMED'
                   AND b.starts_at < :requestedEndsAt
                   AND b.ends_at   > :requestedStartsAt
              )
              OR EXISTS (
                SELECT 1 FROM master_time_blocks t
                 WHERE t.master_id = :masterId
                   AND t.starts_at < :requestedEndsAt
                   AND t.ends_at   > :requestedStartsAt
              ) AS overlap_exists
            FROM masters m
            LEFT JOIN salons s ON s.id = m.salon_id
            WHERE m.id = :masterId
            """, nativeQuery = true)
    Optional<PostLockSlotCheck> findPostLockBookabilityAndOverlap(
            @Param("masterId") UUID masterId,
            @Param("requestedStartsAt") OffsetDateTime requestedStartsAt,
            @Param("requestedEndsAt") OffsetDateTime requestedEndsAt
    );

    /**
     * Post-advisory-lock re-check for the standalone / per-item reschedule paths, in ONE statement
     * (it REPLACES the former {@code existsOverlapExcluding}, so the statement count is unchanged):
     * {@code still_confirmed} re-reads the moving row's status from the database (a native scalar —
     * never the persistence-context entity, which may be a stale pre-lock snapshot) and
     * {@code overlap_exists} is the same CONFIRMED half-open overlap predicate as before, excluding
     * only the moving row ({@code id <> :bookingId}, so a CONFIRMED sibling of the same visit IS
     * caught). Closes the reschedule-vs-cascade race: a master self-delete / salon closure holding
     * the master advisory lock can DECLINE the booking while a reschedule queues on that lock.
     * Callers must hold the per-master advisory lock.
     */
    @Query(value = """
            SELECT
              EXISTS (SELECT 1 FROM bookings WHERE id = :bookingId AND status = 'CONFIRMED') AS still_confirmed,
              EXISTS (
                SELECT 1 FROM bookings
                 WHERE master_id = :masterId
                   AND id <> :bookingId
                   AND status = 'CONFIRMED'
                   AND starts_at < :requestedEndsAt
                   AND ends_at   > :requestedStartsAt
              )
              OR EXISTS (
                SELECT 1 FROM master_time_blocks t
                 WHERE t.master_id = :masterId
                   AND t.starts_at < :requestedEndsAt
                   AND t.ends_at   > :requestedStartsAt
              ) AS overlap_exists
            """, nativeQuery = true)
    PostLockRescheduleCheck findPostLockConfirmedAndOverlapExcluding(
            @Param("masterId") UUID masterId,
            @Param("requestedStartsAt") OffsetDateTime requestedStartsAt,
            @Param("requestedEndsAt") OffsetDateTime requestedEndsAt,
            @Param("bookingId") UUID bookingId
    );

    /**
     * Visit-level analogue of {@link #findPostLockConfirmedAndOverlapExcluding}: {@code still_confirmed}
     * is true iff EVERY id in {@code targetIds} (the items being moved) is still CONFIRMED in the
     * database (count of CONFIRMED rows among them equals {@code expectedCount}); the overlap half
     * excludes the whole visit's rows ({@code appointment_id IS DISTINCT FROM :appointmentId},
     * null-safe). Replaces the former {@code existsOverlapExcludingAppointment} — same single
     * statement. Callers must hold the per-master advisory lock.
     */
    @Query(value = """
            SELECT
              (SELECT COUNT(*) FROM bookings WHERE id IN (:targetIds) AND status = 'CONFIRMED')
                  = :expectedCount AS still_confirmed,
              EXISTS (
                SELECT 1 FROM bookings
                 WHERE master_id = :masterId
                   AND appointment_id IS DISTINCT FROM :appointmentId
                   AND status = 'CONFIRMED'
                   AND starts_at < :requestedEndsAt
                   AND ends_at   > :requestedStartsAt
              )
              OR EXISTS (
                SELECT 1 FROM master_time_blocks t
                 WHERE t.master_id = :masterId
                   AND t.starts_at < :requestedEndsAt
                   AND t.ends_at   > :requestedStartsAt
              ) AS overlap_exists
            """, nativeQuery = true)
    PostLockRescheduleCheck findPostLockAllConfirmedAndOverlapExcludingAppointment(
            @Param("masterId") UUID masterId,
            @Param("requestedStartsAt") OffsetDateTime requestedStartsAt,
            @Param("requestedEndsAt") OffsetDateTime requestedEndsAt,
            @Param("appointmentId") UUID appointmentId,
            @Param("targetIds") Collection<UUID> targetIds,
            @Param("expectedCount") long expectedCount
    );

    /**
     * Phase 611 (SCH-73) — the bookings that hold their slot (CONFIRMED, the same status set and half-open overlap
     * shape as {@link #findPostLockBookabilityAndOverlap}) and overlap {@code [startsAt, endsAt)} on one master; the
     * 409 {@code TIME_BLOCK_BOOKING_CONFLICT} body of a calendar-note write lists them. {@code b.client} is a
     * {@code LEFT JOIN}: a guest (LINK) booking has no client row. The caller passes an unsorted {@code Pageable}
     * purely as a row cap.
     */
    @Query("""
            SELECT new com.beautica.booking.repository.OverrideConflictCandidate(
                b.id, b.appointment.id, b.startsAt, b.endsAt,
                c.firstName, c.lastName, b.guestName, b.guestSurname, sd.name
            )
            FROM Booking b
            LEFT JOIN b.client c
            JOIN b.masterService ms
            JOIN ms.serviceDefinition sd
            WHERE b.master.id = :masterId
              AND b.status = com.beautica.booking.enums.BookingStatus.CONFIRMED
              AND b.startsAt < :endsAt
              AND b.endsAt   > :startsAt
            ORDER BY b.startsAt ASC, b.id ASC
            """)
    List<OverrideConflictCandidate> findConfirmedOverlappingForTimeBlock(
            @Param("masterId") UUID masterId,
            @Param("startsAt") OffsetDateTime startsAt,
            @Param("endsAt") OffsetDateTime endsAt,
            Pageable pageable);

    // ── Client-scoped conflict check (cross-master/salon double-booking) ─────────
    /**
     * Id of the client's earliest {@code CONFIRMED} booking — with ANY
     * master/salon — that overlaps the requested {@code [requestedStartsAt, requestedEndsAt)}
     * window. Half-open interval overlap, same predicate shape as the {@code overlap_exists} column
     * of {@link #findPostLockBookabilityAndOverlap}, but
     * scoped by {@code client_id} instead of {@code master_id} so it catches a client double-
     * booking themselves across two different masters. {@code ORDER BY starts_at ASC LIMIT 1}
     * makes the earliest conflict deterministic when a client somehow holds more than one
     * overlapping booking. Backed by the partial index {@code idx_bookings_client_slot_overlap}
     * (V112), mirroring {@code idx_bookings_master_slot_overlap} (V26).
     *
     * <p>Callers must hold the per-client advisory lock (see
     * {@link #acquireClientAdvisoryLockWithTimeout(UUID)}) before invoking, so a concurrent
     * request from the same client cannot race this check-then-insert.
     */
    @Query(value = """
            SELECT id FROM bookings
             WHERE client_id = :clientId
               AND status = 'CONFIRMED'
               AND starts_at < :requestedEndsAt
               AND ends_at   > :requestedStartsAt
             ORDER BY starts_at ASC
             LIMIT 1
            """, nativeQuery = true)
    Optional<UUID> findFirstConflictingClientBookingId(
            @Param("clientId") UUID clientId,
            @Param("requestedStartsAt") OffsetDateTime requestedStartsAt,
            @Param("requestedEndsAt") OffsetDateTime requestedEndsAt
    );

    /**
     * Same as {@link #findFirstConflictingClientBookingId} but excludes a single booking's own
     * row — used by the reschedule flow so a booking does not conflict with itself when only
     * its time changes.
     */
    @Query(value = """
            SELECT id FROM bookings
             WHERE client_id = :clientId
               AND id <> :excludeBookingId
               AND status = 'CONFIRMED'
               AND starts_at < :requestedEndsAt
               AND ends_at   > :requestedStartsAt
             ORDER BY starts_at ASC
             LIMIT 1
            """, nativeQuery = true)
    Optional<UUID> findFirstConflictingClientBookingIdExcluding(
            @Param("clientId") UUID clientId,
            @Param("requestedStartsAt") OffsetDateTime requestedStartsAt,
            @Param("requestedEndsAt") OffsetDateTime requestedEndsAt,
            @Param("excludeBookingId") UUID excludeBookingId
    );

    /**
     * Same as {@link #findFirstConflictingClientBookingIdExcluding} but excludes an ENTIRE visit's
     * own chained rows via {@code appointment_id} — the appointment-level (BE-4 reschedule)
     * analogue, used when re-planning a whole multi-service visit rather than one booking. Null-safe
     * the same way {@link #existsOverlapExcludingAppointment} is.
     */
    @Query(value = """
            SELECT id FROM bookings
             WHERE client_id = :clientId
               AND appointment_id IS DISTINCT FROM :appointmentId
               AND status = 'CONFIRMED'
               AND starts_at < :requestedEndsAt
               AND ends_at   > :requestedStartsAt
             ORDER BY starts_at ASC
             LIMIT 1
            """, nativeQuery = true)
    Optional<UUID> findFirstConflictingClientBookingIdExcludingAppointment(
            @Param("clientId") UUID clientId,
            @Param("requestedStartsAt") OffsetDateTime requestedStartsAt,
            @Param("requestedEndsAt") OffsetDateTime requestedEndsAt,
            @Param("appointmentId") UUID appointmentId
    );

    /**
     * Fused, single-round-trip form of the per-client advisory lock: sets this transaction's
     * {@code lock_timeout} to 3s via {@code set_config('lock_timeout', '3s', true)} — the
     * {@code is_local=true} third argument makes this functionally identical to
     * {@code SET LOCAL lock_timeout = '3s'} (transaction-scoped; resets automatically at
     * commit/rollback and never leaks onto the next borrower of the pooled connection) — AND
     * acquires the salt-{@code 1} advisory lock in the SAME statement. Folding the two into one
     * round trip removes a network hop from every booking write (perf finding; a network
     * round trip per statement, not a local call).
     *
     * <p>Postgres does NOT formally guarantee subexpression evaluation order (docs §4.2.14 leaves
     * it undefined), but the executor's {@code ExecProject} evaluates target-list entries in
     * order, so in every current implementation {@code set_config(...)} runs before
     * {@code pg_advisory_xact_lock(...)} on the same row — the 3s ceiling is already in force for
     * THIS lock acquisition. Were that ever to change, only this one acquisition would wait
     * unbounded (the pre-fix behaviour); the GUC would still bound the rest. Because the
     * GUC is transaction-scoped (not just statement-scoped), it also remains in force for the
     * rest of the transaction, so it still bounds the subsequent per-master
     * {@link #acquireAdvisoryLock(UUID)} wait in {@code BookingService.doCreateBooking} /
     * {@code rescheduleBooking} WITHOUT needing to be re-applied there.
     *
     * <p>Serializes concurrent create/reschedule requests from the SAME client so two
     * simultaneous requests cannot both pass the client-conflict check before either insert
     * commits (the classic check-then-act race). Without the timeout, a single authenticated
     * CLIENT firing N concurrent requests would deterministically serialize all of them on the
     * identical advisory lock — parking N-1 Hikari connections for up to the full
     * connection-timeout and starving the pool ({@code maximum-pool-size: 10})
     * for every other tenant (security fix, booking advisory-lock DoS audit).
     *
     * <p>Uses salt {@code 1} (vs. salt {@code 0} for {@link #acquireAdvisoryLock(UUID)}) so the
     * client-lock and master-lock hash spaces never collide, even in the (already vanishingly
     * unlikely) event a master id and a client's user id share the same UUID text.
     *
     * <p><b>Deadlock freedom:</b> every caller acquires the CLIENT lock (salt 1) BEFORE the
     * master lock (salt 0) — see {@code BookingService.doCreateBooking} /
     * {@code rescheduleBooking}. Because both request paths are the only writers that ever take
     * both locks, and both always acquire them in the same client-then-master order, no session
     * can hold a master lock while waiting on a client lock — the precondition for a two-lock
     * deadlock cycle never arises. {@code GuestBookingService} takes ONLY the master lock (via
     * {@link #acquireAdvisoryLockWithTimeout(UUID)} — no client id to key on), so it can never
     * participate in a two-lock cycle either.
     *
     * <p>A session that waits longer than {@code lock_timeout} aborts the lock wait with
     * Postgres {@code 55P03 lock_not_available}. Hibernate/Spring exception translation
     * surfaces this as {@link org.springframework.dao.CannotAcquireLockException} — mapped to
     * a clean 409 by {@code GlobalExceptionHandler#handlePessimisticLockingFailure} — instead of
     * parking the connection for the full Hikari connection-timeout (20 s) or surfacing a
     * bare 500.
     */
    @Query(value = """
            SELECT 1 FROM (
                SELECT set_config('lock_timeout', '3s', true),
                       pg_advisory_xact_lock(hashtextextended(CAST(:clientId AS text), 1))
            ) sub
            """, nativeQuery = true)
    Integer acquireClientAdvisoryLockWithTimeout(@Param("clientId") UUID clientId);

    // ── View-access projection — ownership-only, role from SecurityContext ───────
    /**
     * Returns booking ownership data for {@code canViewBooking} in one round-trip.
     *
     * <p>The actor join was removed (Finding 2): the cross-entity join
     * {@code JOIN com.beautica.user.User actor ON actor.id = :actorId} was producing
     * a Cartesian product in SQL and pulling {@code actorRole} from the database on
     * every access check. The actor's role is already present in the
     * {@code SecurityContextHolder} (set by {@code JwtAuthenticationFilter}) —
     * resolving it from there eliminates the cross-join and the extra DB column read.
     *
     * <p>Returns empty when the booking does not exist.
     *
     * <p><b>{@code client} is an explicit {@code LEFT JOIN}</b>, not the implicit
     * {@code b.client.id} path — implicit single-valued-association navigation in JPQL
     * compiles to an INNER join, which would silently exclude every guest (LINK) booking
     * whose {@code client_id} is {@code NULL} (V89). Same class of defect as
     * {@link #findByIdWithFullGraph}'s former inner {@code JOIN FETCH b.client} (CRITICAL
     * finding, track 24.7 audit) — fixed defensively here even though this projection is not
     * currently wired into any {@code @PreAuthorize} SpEL.
     *
     * <p><b>{@code bm.isActive} feeds one branch only</b> — {@code canViewBooking}'s
     * {@code SALON_MASTER} leg, the projection twin of the liveness conjunct
     * {@code AuthorizationService#enforceCanViewBooking} applies on the hydrated entity, so the
     * SpEL gate and the service-layer guard cannot drift apart. It must NOT be consulted from the
     * salon-owner or independent-master arms of either consumer; see {@link BookingViewAccess}.
     */
    @Query("""
            SELECT new com.beautica.booking.repository.BookingViewAccess(
                bc.id,
                bm.user.id,
                bm.isActive,
                sOwner.id
            )
            FROM Booking b
            LEFT JOIN b.client bc
            JOIN b.master bm
            JOIN bm.user
            LEFT JOIN bm.salon bs
            LEFT JOIN bs.owner sOwner
            WHERE b.id = :bookingId
            """)
    Optional<BookingViewAccess> findViewAccessById(@Param("bookingId") UUID bookingId);

    /**
     * Completion-authorization projection (Phase 18.4). Mirrors {@link #findViewAccessById}
     * but returns the booking's {@code salonId} (null for an independent-master booking) so
     * {@code AuthorizationService.canCompleteBooking} can admit a {@code SALON_ADMIN} assigned
     * to that salon — not only the owner. Returns empty when the booking does not exist.
     *
     * <p><b>{@code bm.user} is a {@code LEFT JOIN} (audit cycle-2 finding 5) and must stay one.</b>
     * It was INNER, which was fail-closed rather than a vulnerability — a DETACHED master's booking
     * vanished from the projection, {@code Optional.empty()} met each caller's {@code .orElse(false)}
     * and produced a 403 — but it denied the wrong people: the SALON OWNER lost complete / decline /
     * reschedule / review-client on a booking whose master account had been deleted, an action that
     * has nothing to do with the master's own user row. The salon arm of
     * {@code AuthorizationService#hasProviderAuthorityOverRow} reads only {@code salonId}, and a
     * detached salon master keeps a non-null {@code bs.id}, so the owner arm now fires unchanged;
     * the independent-master arm still compares a null {@code masterUserId} against a non-null actor
     * id and fails closed. All four call sites ({@code canCancelBooking}, {@code canCompleteBooking},
     * {@code canRescheduleBooking}, {@code canReviewClient}) were already null-guarded by the 2026-09
     * audit (finding 7). Pinned by {@code MasterDetachmentContractIT} case 13.
     */
    @Query("""
            SELECT new com.beautica.booking.repository.BookingCompletionAccess(
                bm.user.id,
                bs.id
            )
            FROM Booking b
            JOIN b.master bm
            LEFT JOIN bm.user
            LEFT JOIN bm.salon bs
            WHERE b.id = :bookingId
            """)
    Optional<BookingCompletionAccess> findCompletionAccessById(@Param("bookingId") UUID bookingId);

    /**
     * Review-authorization projection (Phase 355; B546 1b / B547 add master type + salon liveness) —
     * {@link #findCompletionAccessById}'s pair plus {@code masters.is_active}, for {@code AuthorizationService.canReviewClient} alone, so the
     * independent-master arm can require a live master row. Kept separate from the completion
     * projection (see {@link BookingReviewAccess}). {@code bm.user} stays a LEFT JOIN (detached masters).
     */
    @Query("""
            SELECT new com.beautica.booking.repository.BookingReviewAccess(
                bm.user.id,
                bm.isActive,
                bs.id,
                bm.masterType,
                bs.isActive
            )
            FROM Booking b
            JOIN b.master bm
            LEFT JOIN bm.user
            LEFT JOIN bm.salon bs
            WHERE b.id = :bookingId
            """)
    Optional<BookingReviewAccess> findReviewAccessById(@Param("bookingId") UUID bookingId);

    /**
     * B546 — re-read, under the per-phone attach lock, that a guest / walk-in booking is still unattached, still
     * carries {@code phone} and is not anonymised, and LOCK its row ({@code FOR UPDATE}) for the rest of the rating
     * transaction. A native scalar query: always a fresh read, never the persistence-context copy, so an attach that
     * committed after the booking was loaded is seen ({@code ClientReviewService} guest arm).
     *
     * <p>The row lock closes the GST-51 race: the retention sweep claims rows {@code FOR UPDATE SKIP LOCKED}, so it
     * skips this booking until the rating commits (and deletes the rating on its next run, REV-40); the erase-by-phone
     * UPDATE waits for it and then deletes the committed rating in a later statement. If the sweep or the erase holds
     * the row first, this waits (bounded by the advisory lock's transaction-local 3 s {@code lock_timeout}) and then
     * re-checks the predicate against the anonymised row: no match, no phone-keyed row written.
     */
    @Query(value = """
            SELECT COUNT(*) > 0 FROM (
                SELECT 1 FROM bookings b
                 WHERE b.id = :bookingId AND b.client_id IS NULL AND b.guest_phone = :phone
                   AND b.guest_pii_anonymised_at IS NULL
                   FOR UPDATE OF b
            ) locked
            """, nativeQuery = true)
    boolean existsUnattachedGuestBooking(@Param("bookingId") UUID bookingId, @Param("phone") String phone);

    /**
     * B546 — the miss arm of {@link #existsUnattachedGuestBooking}: was the booking's guest PII anonymised (GST-51
     * sweep / erase) while the rating waited on the lock? Read fresh from the row, never the loaded entity (stale).
     */
    @Query(value = """
            SELECT EXISTS (
                SELECT 1 FROM bookings b WHERE b.id = :bookingId AND b.guest_pii_anonymised_at IS NOT NULL)
            """, nativeQuery = true)
    boolean isGuestPiiAnonymised(@Param("bookingId") UUID bookingId);

    /**
     * All-rows visit-level (BE-4 reschedule) analogue of {@link #findCompletionAccessById}, backing
     * BOTH {@code AuthorizationService.canRescheduleAppointment} AND {@code
     * AuthorizationService.enforceCanManageAppointment} — the pre-lock authorization check for the
     * whole-visit decline/complete/not-complete transitions AND the per-ITEM {@code
     * declineAppointmentItem}. A visit is single-master (BE-1 locked design) BY CONSTRUCTION of the
     * only writers that create chained bookings ({@code VisitPlanner.planChainedItems} resolves
     * every item off one {@code Master}) — but that invariant has no DB constraint behind it:
     * nothing in the schema (see {@code V124__create_appointments.sql} / {@code
     * V125__add_bookings_appointment_id.sql}) enforces that a future writer cannot append a
     * different-master item. This query therefore fetches EVERY row, deterministically ordered by
     * {@code b.id}, and every caller must require provider authority over ALL of them, not just the
     * first — trusting a single arbitrary row (the previous {@code Limit.of(1)} overload, removed)
     * would silently authorize the whole visit off one item's master, an authorization bypass the
     * moment a mixed-master visit exists. Cheap regardless: a visit is capped at {@code
     * SlotCalculationService.MAX_SERVICES_PER_VISIT} (10 rows, §E-3), so this is at most a 10-row
     * projection read — no {@code JOIN FETCH}, same shape as the previous capped query. Returns
     * empty when the appointment does not exist or has no items (fail-closed at the caller).
     *
     * <p><b>{@code bm.user} is a {@code LEFT JOIN} and must NEVER be tightened to an inner one</b>
     * (V157 / phase 294 D1 — 2026-09 audit finding 2). It was an INNER join, which DEFEATED this
     * method's own all-rows contract in the one case the contract exists for: a DETACHED master's
     * item (staff {@code users} row hard-deleted, {@code masters.user_id IS NULL}) simply VANISHED
     * from the result set. {@code access.isEmpty()} then stayed false, and both callers'
     * {@code allMatch} passed over the SURVIVING SUBSET — authorizing decline / complete /
     * not-complete / reschedule across the WHOLE visit, including the item that was never checked.
     * An inner join here is not a filter, it is an authorization bypass. With the LEFT join the
     * detached item contributes {@code masterUserId == null}, which
     * {@code AuthorizationService#hasProviderAuthorityOverRow} already fails closed on for the
     * independent-master arm, while a salon item still authorizes off its (unchanged)
     * {@code bs.id} — the correct answer in both shapes.
     */
    @Query("""
            SELECT new com.beautica.booking.repository.BookingCompletionAccess(
                bm.user.id,
                bs.id
            )
            FROM Booking b
            JOIN b.master bm
            LEFT JOIN bm.user
            LEFT JOIN bm.salon bs
            WHERE b.appointment.id = :appointmentId
            ORDER BY b.id
            """)
    List<BookingCompletionAccess> findAllCompletionAccessByAppointmentId(
            @Param("appointmentId") UUID appointmentId);

    /**
     * Batched sibling of {@link #findAllCompletionAccessByAppointmentId} (perf MEDIUM, phase 337
     * cycle-2 audit) — one query for MANY appointment-visits instead of one query per visit.
     *
     * <p>Added for {@code AuthorizationService.enforceCanManageAppointments}, backing the
     * owner-initiated cascades ({@code BookingService
     * #declineFutureConfirmedBookingsForSalonClosure}/{@code #declineFutureConfirmedBookingsForMasterRemoval}),
     * which previously called the single-id overload once per distinct appointment-visit in the
     * cascade — O(V) statements for a V-visit closure/removal. Each row carries its OWN {@code
     * appointmentId} ({@link AppointmentCompletionAccess}, unlike {@link BookingCompletionAccess})
     * so the caller can regroup this one result set back into per-appointment row lists and
     * authorize each appointment against ONLY its own rows — never a sibling's.
     *
     * <p>Same join shape, same {@code LEFT JOIN bm.user} / {@code LEFT JOIN bm.salon} rationale, and
     * the same "no existence oracle" contract as the single-id overload: an id in {@code
     * appointmentIds} that is missing, itemless, or otherwise foreign simply contributes no rows to
     * the result set, and the caller must treat that absence as a 403, identical to what calling the
     * single-id overload for that one id would have thrown. Deterministically ordered by {@code
     * (b.appointment.id, b.id)} so the caller's regroup is stable across runs, though the caller
     * groups by {@code appointmentId} regardless of row order.
     */
    @Query("""
            SELECT new com.beautica.booking.repository.AppointmentCompletionAccess(
                b.appointment.id,
                bm.user.id,
                bs.id
            )
            FROM Booking b
            JOIN b.master bm
            LEFT JOIN bm.user
            LEFT JOIN bm.salon bs
            WHERE b.appointment.id IN :appointmentIds
            ORDER BY b.appointment.id, b.id
            """)
    List<AppointmentCompletionAccess> findAllCompletionAccessByAppointmentIds(
            @Param("appointmentIds") Collection<UUID> appointmentIds);

    /**
     * Scalar, entity-manager-bypassing projection of the CONFIRMED subset of an appointment's
     * chained items — the post-lock freshness re-check
     * {@code AppointmentTransitionService#rescheduleAppointment} runs immediately after acquiring
     * the header lock (cycle-5 audit finding 1, 2026-08-03) and BEFORE mutating its own target
     * items, whose entities were necessarily loaded (by {@code resolveVisitForClientReschedule}/
     * {@code resolveVisitForProviderReschedule}) BEFORE that lock existed to protect the read.
     *
     * <p><b>Why a bare {@code b.id} projection, never {@code SELECT b}.</b> The caller's target
     * items are already managed in the SAME persistence context. An entity-returning query for the
     * same ids would hand back those SAME cached Java instances from the identity map rather than
     * fresh column values — Hibernate never overwrites an already-managed entity's fields from a
     * later query's resultset — mirroring {@link #findAllCompletionAccessByAppointmentId}'s and
     * {@code AppointmentRepository#findClientIdById}'s identical non-poisoning rationale. A scalar
     * projection never touches the entity manager, so it cannot be poisoned by (or poison) an
     * earlier or later load of the same rows.
     *
     * <p>{@code Booking} now carries {@code @DynamicUpdate} (G1, cycle-7 audit 2026-08-03), so a
     * plain {@code save()} of a stale, still-{@code CONFIRMED}-in-memory item no longer risks
     * writing back a concurrently-committed terminal status — Hibernate only includes the columns
     * this call's own transaction actually dirtied. This check therefore no longer exists to
     * prevent a silent resurrection; it exists so a stale item is rejected with a clean, retryable
     * 409 INSTEAD OF proceeding to move an item whose CONFIRMED precondition already lapsed — the
     * caller compares this result against its own target ids and aborts on any mismatch rather
     * than silently completing a transition the caller no longer has authority to make (the
     * concurrent write already resolved this item to a different terminal state).
     *
     * @return the ids of {@code appointmentId}'s chained items that are, AS OF THIS CALL,
     *         genuinely still {@code CONFIRMED} — empty if the appointment has no such items
     */
    @Query("""
            SELECT b.id FROM Booking b
             WHERE b.appointment.id = :appointmentId
               AND b.status = com.beautica.booking.enums.BookingStatus.CONFIRMED
            """)
    Set<UUID> findConfirmedIdsByAppointmentId(@Param("appointmentId") UUID appointmentId);

    /**
     * Scalar, entity-manager-bypassing CONFIRMED-status probe for exactly ONE booking id — the
     * per-ITEM counterpart of {@link #findConfirmedIdsByAppointmentId}, used by the three per-item
     * write paths that mutate a single already-loaded child row after taking the appointment
     * header lock: {@code AppointmentTransitionService#rescheduleAppointmentItem},
     * {@code AppointmentTransitionService#declineAppointmentItem}, and
     * {@code BookingService#cancelBooking(UUID, Booking, CancelBookingRequest)} (F1, HIGH, cycle-6
     * audit 2026-08-03 — closes the entity-staleness/terminal-state-resurrection defect class
     * {@code rescheduleAppointment}'s own post-lock recheck already closed for the whole-visit
     * path).
     *
     * <p><b>Why a bare boolean, never {@code SELECT b}.</b> Same non-poisoning rationale as
     * {@link #findConfirmedIdsByAppointmentId}: each of the three callers' target {@code Booking}
     * is already managed in the SAME persistence context, loaded (necessarily) BEFORE the header
     * lock existed to protect that read. An entity-returning query for the same id would hand back
     * that SAME cached instance from the identity map rather than fresh column values — Hibernate
     * never overwrites an already-managed entity's fields from a later query's resultset. A scalar
     * projection never touches the entity manager, so it cannot be poisoned by, or poison, an
     * earlier or later load of the same row.
     *
     * <p>{@code Booking} now carries {@code @DynamicUpdate} (G1, cycle-7 audit 2026-08-03), so a
     * plain {@code save()}/{@code saveAndFlush()} of a stale, still-{@code CONFIRMED}-in-memory
     * target only writes the columns THIS transaction actually dirtied — e.g. a per-item cancel
     * and a per-item reschedule of the SAME leg racing each other (both observing the header stay
     * CONFIRMED because a sibling remains) can no longer clobber each other's disjoint columns
     * (status vs. starts_at/ends_at). This check's job is therefore narrower than it used to be:
     * it no longer prevents column-level corruption, it prevents a caller from completing a
     * transition whose CONFIRMED precondition already lapsed — e.g. a reschedule silently
     * "succeeding" (new time persisted) on a leg the other racer already declined, which would be
     * a confusing state even though no column was corrupted. Each caller compares this result and
     * aborts with a clean 409 on {@code false} rather than let that stale transition through.
     *
     * @return {@code true} iff {@code bookingId} exists and is, AS OF THIS CALL, still CONFIRMED
     */
    @Query("""
            SELECT CASE WHEN COUNT(b) > 0 THEN true ELSE false END
            FROM Booking b
            WHERE b.id = :bookingId AND b.status = com.beautica.booking.enums.BookingStatus.CONFIRMED
            """)
    boolean existsConfirmedById(@Param("bookingId") UUID bookingId);

    // ── Schedule-override conflict check (2026-07-26 design) ──────────────────

    /**
     * Candidates for the "schedule override over existing bookings" conflict check: every
     * {@code CONFIRMED} booking of {@code masterId} whose {@code startsAt} falls in
     * {@code [notBefore, windowEnd)} — ONE query for the caller's WHOLE requested date range
     * (Anti-Bug §E — never one query per expanded date), joined exactly enough to render an
     * {@code OverrideConflictResponse} (client/guest name, service name) and to route the eventual
     * cancellation ({@code appointmentId}, nullable — standalone vs. appointment-child decline).
     *
     * <p>{@code notBefore} folds BOTH lower bounds the design's conflict rule needs — "the date
     * range starts here" and "never a booking that already started/is past on today's date" — into
     * ONE comparison: the caller passes {@code max(rangeStart, now)}, computed once against the
     * injected {@code Clock} (never {@code Instant.now()} — Anti-Bug §G).
     *
     * <p>{@code b.client} is a {@code LEFT JOIN}, not the implicit inner-join path — a guest
     * (LINK) booking's {@code client_id} is {@code NULL} (V89), and an inner join here would
     * silently exclude every guest conflict, the same defect class {@link #findByIdWithFullGraph}'s
     * javadoc documents at length.
     *
     * <p><b>{@code pageable} (backend-perf audit finding 3, 2026-07-26 re-audit).</b> The caller
     * passes an UNSORTED {@link Pageable} purely to cap the number of rows returned (Spring Data
     * translates it to a plain SQL {@code LIMIT}/{@code OFFSET} — the query's own
     * {@code ORDER BY b.startsAt ASC} above is untouched, since the {@code Pageable} carries no
     * {@code Sort} of its own). Without this, a caller scanning a range up to 366 days wide could
     * pull every {@code CONFIRMED} booking the master has in that whole span into memory before any
     * filtering ever ran. See {@code ScheduleOverrideConflictService#MAX_CANDIDATES_SCANNED}'s
     * javadoc for the caller-side cap value and rationale.
     */
    @Query("""
            SELECT new com.beautica.booking.repository.OverrideConflictCandidate(
                b.id,
                b.appointment.id,
                b.startsAt,
                b.endsAt,
                b.client.firstName,
                b.client.lastName,
                b.guestName,
                b.guestSurname,
                sd.name
            )
            FROM Booking b
            LEFT JOIN b.client
            JOIN b.masterService ms
            JOIN ms.serviceDefinition sd
            WHERE b.master.id = :masterId
              AND b.status = com.beautica.booking.enums.BookingStatus.CONFIRMED
              AND b.startsAt >= :notBefore
              AND b.startsAt < :windowEnd
            ORDER BY b.startsAt ASC
            """)
    List<OverrideConflictCandidate> findConfirmedCandidatesForOverrideConflictCheck(
            @Param("masterId") UUID masterId,
            @Param("notBefore") OffsetDateTime notBefore,
            @Param("windowEnd") OffsetDateTime windowEnd,
            Pageable pageable);

    // ── Salon-deletion booking cascade (Phase 269/293) ────────────────────────

    /**
     * Candidates for the salon-deletion booking cascade: every {@code CONFIRMED} booking of
     * {@code salonId} whose {@code startsAt} is strictly after {@code now} (D3 — the boundary is
     * applied here, once, against a {@code now} the caller reads once and passes in; a
     * past-dated {@code CONFIRMED} row is not future work and must never appear in this result).
     *
     * <p>Deliberately the SAME narrow-projection shape as
     * {@link #findConfirmedCandidatesForOverrideConflictCheck} and for the same reason: the
     * eventual mutation reloads each targeted row itself (via
     * {@code BookingService#declineBookingForBatch} / {@code AppointmentTransitionService
     * #declineAppointmentItems}), so this scan only needs enough to GROUP by visit
     * ({@code appointmentId}), pick the deterministic per-visit representative
     * ({@code startsAt}, tied on {@code bookingId} — D12), and scope the after-commit cache
     * eviction ({@code masterId}). No {@code Pageable} cap (§E-3 note): unlike the schedule
     * override's abuse-prevention concern, a salon-deletion cascade is a one-time terminal event
     * for that salon and the per-deletion outbox row cap belongs to a later phase (300), not this
     * query.
     */
    @Query("""
            SELECT new com.beautica.booking.repository.SalonClosureBookingCandidate(
                b.id,
                b.appointment.id,
                b.master.id,
                b.startsAt,
                CASE WHEN b.client IS NULL THEN true ELSE false END
            )
            FROM Booking b
            WHERE b.salon.id = :salonId
              AND b.status = com.beautica.booking.enums.BookingStatus.CONFIRMED
              AND b.startsAt > :now
            """)
    List<SalonClosureBookingCandidate> findConfirmedFutureBySalonId(
            @Param("salonId") UUID salonId, @Param("now") OffsetDateTime now);

    // ── Master-removal booking cascade (Phase 298) ────────────────────────────

    /**
     * Master-scoped sibling of {@link #findConfirmedFutureBySalonId} for the master-removal
     * booking cascade ({@code BookingService#declineFutureConfirmedBookingsForMasterRemoval}):
     * every {@code CONFIRMED} booking of {@code masterId} whose {@code startsAt} is strictly
     * after {@code now} (D3 boundary, read once by the caller — same rationale as the salon-scoped
     * twin). Reuses {@link SalonClosureBookingCandidate} as-is rather than a duplicate
     * {@code MasterRemovalBookingCandidate} — the projection's shape (booking id, appointment id,
     * master id, {@code startsAt}) is entirely scope-agnostic; only the {@code WHERE} predicate
     * differs (Phase 298 D3). Renaming the projection to something scope-neutral is a reasonable
     * follow-up, not done here — it would touch every Phase 293 call site for cosmetic reasons
     * only.
     *
     * <p>Served by {@code idx_bookings_master_slot_overlap}
     * ({@code bookings(master_id, starts_at, ends_at) WHERE status = 'CONFIRMED'}, created in V26,
     * narrowed to the {@code CONFIRMED}-only predicate in V113) — leads with {@code master_id} and
     * is already partial on exactly this predicate, so no new index is added. ({@code
     * idx_bookings_master_active_starts_at}, V18, was dropped as redundant by V27 — the phase doc's
     * D3 citation of it is stale; do not cite it.)
     */
    @Query("""
            SELECT new com.beautica.booking.repository.SalonClosureBookingCandidate(
                b.id,
                b.appointment.id,
                b.master.id,
                b.startsAt,
                CASE WHEN b.client IS NULL THEN true ELSE false END
            )
            FROM Booking b
            WHERE b.master.id = :masterId
              AND b.status = com.beautica.booking.enums.BookingStatus.CONFIRMED
              AND b.startsAt > :now
            """)
    List<SalonClosureBookingCandidate> findConfirmedFutureByMasterId(
            @Param("masterId") UUID masterId, @Param("now") OffsetDateTime now);

    // ── Per-master-service unassign guard (Phase 307 D4) ──────────────────────

    /**
     * Assignment-scoped sibling of {@link #findConfirmedFutureByMasterId} for
     * {@code ServiceCatalogService#unassignServiceFromMaster}: a COUNT, not a candidate list,
     * because this phase does not cascade (no cancel, no notification) — it only needs to know
     * whether to refuse the unassign with {@code 409}.
     *
     * <p><b>Scoped to {@code master_service_id}, deliberately narrower than the master-wide
     * sibling.</b> Unassigning ONE service must not be blocked by a future booking for a
     * DIFFERENT service the same master performs — the count would otherwise leak across
     * assignments and over-refuse (phase doc test case 7).
     *
     * <p>{@code masterId} is redundant with {@code masterServiceId} (an assignment belongs to
     * exactly one master) and kept anyway, exactly for the reason
     * {@code findSalonBulkSetupCandidates}' equally-redundant {@code sd.ownerId IN :salonIds} term
     * is kept: it is the LEADING column of {@code idx_bookings_master_service_starts_at
     * (master_id, master_service_id, starts_at)} (Phase 26.4), so the composite index only serves
     * this as a direct index-range seek when the leading column is actually present in the
     * predicate — dropping it would leave {@code master_service_id} as a mid-index probe the
     * planner cannot seek on directly.
     */
    @Query("""
            SELECT COUNT(b)
            FROM Booking b
            WHERE b.master.id = :masterId
              AND b.masterService.id = :masterServiceId
              AND b.status = com.beautica.booking.enums.BookingStatus.CONFIRMED
              AND b.startsAt > :now
            """)
    long countConfirmedFutureByMasterServiceId(
            @Param("masterId") UUID masterId,
            @Param("masterServiceId") UUID masterServiceId,
            @Param("now") OffsetDateTime now);

    /**
     * Counts a master's ACTIVE bookings inside a half-open instant range — the «Записів місяця»
     * counter on the master hub (Qase defect #25).
     *
     * <p><b>The status set is not a choice.</b> It is copied from {@link
     * #findActiveIdsByMasterIdAndStartsAtBetween}, the query that backs the provider «Графік»
     * the counter is compared against (Qase case 36 step 3: "\u0427\u0438\u0441\u043b\u043e \u0437\u0431\u0456\u0433\u0430\u0454\u0442\u044c\u0441\u044f \u0437 \u0444\u0430\u043a\u0442\u0438\u0447\u043d\u043e\u044e
     * \u043a\u0456\u043b\u044c\u043a\u0456\u0441\u0442\u044e \u0437\u0430\u043f\u0438\u0441\u0456\u0432 \u043c\u0456\u0441\u044f\u0446\u044f"). A cancelled or no-show booking is absent from that
     * list, so counting it here would make the tile disagree with the screen it summarises —
     * which is the whole assertion the manual case makes. Change one and you must change both.
     *
     * <p>The range is half-open ({@code >= from}, {@code < to}) for the same reason as the
     * calendar query: a booking at exactly midnight on the 1st belongs to the month starting
     * then, and to exactly one month. The caller resolves both bounds against {@link
     * com.beautica.common.TimeZones#KYIV} — never {@code CURRENT_DATE}, which resolves the JDBC
     * session zone and silently drifts a month boundary by the UTC offset.
     */
    @Query("""
            SELECT COUNT(b) FROM Booking b
            WHERE b.master.id = :masterId
            AND b.startsAt >= :from
            AND b.startsAt < :to
            AND b.status IN (com.beautica.booking.enums.BookingStatus.CONFIRMED,
                             com.beautica.booking.enums.BookingStatus.COMPLETED)
            """)
    long countActiveByMasterIdAndStartsAtBetween(
            @Param("masterId") UUID masterId,
            @Param("from") OffsetDateTime from,
            @Param("to") OffsetDateTime to);

    // ── CLIENT account self-deletion booking cascade (Phase 338 — REVERSES Phase 300 D4's
    // cancel-then-hard-delete; every future CONFIRMED booking is KEPT, cancelled and detached) ──

    /**
     * Client-scoped sibling of {@link #findConfirmedFutureBySalonId} / {@link
     * #findConfirmedFutureByMasterId} for the CLIENT account self-deletion cascade
     * ({@code BookingService#findFutureConfirmedBookingCandidatesForClient}): every {@code
     * CONFIRMED} booking of {@code clientId} whose {@code startsAt} is strictly after {@code now}.
     * Reuses {@link SalonClosureBookingCandidate} as-is — same scope-agnostic shape, only the
     * {@code WHERE} predicate differs, exactly as the master-removal sibling already does.
     *
     * <p><b>Unlike the salon/master siblings, the caller does NOT reuse {@link
     * #declineConfirmedBulk} / the shared {@code declineFutureConfirmed} body.</b> A client
     * self-delete is client-INITIATED (status {@code CANCELLED} / reason {@code
     * CLIENT_CANCELLED}), not provider-initiated ({@code DECLINED} / {@code
     * PROVIDER_UNAVAILABLE}), so the caller loops {@code BookingService#cancelBooking} per booking
     * instead — see that method's Javadoc for the full rationale.
     *
     * <p>Served by {@code idx_bookings_client_status_starts_at} (V18) / {@code
     * idx_bookings_client_starts_at} (V117) / {@code idx_bookings_client_timeline_starts_at}
     * (V145) — all lead with {@code client_id}; no new index is added.
     */
    @Query("""
            SELECT new com.beautica.booking.repository.SalonClosureBookingCandidate(
                b.id,
                b.appointment.id,
                b.master.id,
                b.startsAt
            )
            FROM Booking b
            WHERE b.client.id = :clientId
              AND b.status = com.beautica.booking.enums.BookingStatus.CONFIRMED
              AND b.startsAt > :now
            """)
    List<SalonClosureBookingCandidate> findConfirmedFutureByClientId(
            @Param("clientId") UUID clientId, @Param("now") OffsetDateTime now);

    // ── Client-block booking cascade (Phase 398 user decision 2026-10-28) ─────────────────────

    /**
     * Phase 398 — the future {@code CONFIRMED} bookings of ONE registered client with ONE independent master: the
     * candidate scan of a new master-scope CLIENT block ({@code BookingService#declineFutureConfirmedForBlockedClient}).
     * Same scope-agnostic {@link SalonClosureBookingCandidate} shape as its siblings; bounded by the master's
     * own future calendar for one client. Served by {@code idx_bookings_client_slot_overlap} ({@code client_id,
     * starts_at, ends_at}, partial on {@code CONFIRMED AND client_id IS NOT NULL}) — one client's future
     * {@code CONFIRMED} rows are a handful, so {@code master_id} is a cheap residual filter; the master-leading
     * {@code idx_bookings_master_slot_overlap} would scan the master's whole future calendar instead.
     */
    @Query("""
            SELECT new com.beautica.booking.repository.SalonClosureBookingCandidate(
                b.id,
                b.appointment.id,
                b.master.id,
                b.startsAt
            )
            FROM Booking b
            WHERE b.master.id = :masterId
              AND b.client.id = :clientId
              AND b.status = com.beautica.booking.enums.BookingStatus.CONFIRMED
              AND b.startsAt > :now
            """)
    List<SalonClosureBookingCandidate> findConfirmedFutureByMasterIdAndClientId(
            @Param("masterId") UUID masterId, @Param("clientId") UUID clientId, @Param("now") OffsetDateTime now);

    /**
     * Salon-scope twin of {@link #findConfirmedFutureByMasterIdAndClientId} — every master of the salon (the
     * booking's own {@code salon_id} snapshot, which is the scope a salon block is written under). Served by the
     * same {@code client_id}-leading partial index as its master twin ({@code idx_bookings_client_slot_overlap});
     * {@code salon_id} is the residual filter.
     */
    @Query("""
            SELECT new com.beautica.booking.repository.SalonClosureBookingCandidate(
                b.id,
                b.appointment.id,
                b.master.id,
                b.startsAt
            )
            FROM Booking b
            WHERE b.salon.id = :salonId
              AND b.client.id = :clientId
              AND b.status = com.beautica.booking.enums.BookingStatus.CONFIRMED
              AND b.startsAt > :now
            """)
    List<SalonClosureBookingCandidate> findConfirmedFutureBySalonIdAndClientId(
            @Param("salonId") UUID salonId, @Param("clientId") UUID clientId, @Param("now") OffsetDateTime now);

    /**
     * Phase 398 — the future {@code CONFIRMED} LINK guest bookings of ONE OTP-verified phone with ONE independent
     * master (new master-scope GUEST block). Matched by the canonical E.164 string the OTP gate pins
     * ({@code PhoneOtpService} accepts only {@code +380XXXXXXXXX}), which is the exact pre-image of the block's
     * {@code phone_hash}. LINK rows only — a STAFF walk-in's phone was typed by staff, never verified (D8).
     *
     * <p>The {@code guestPiiAnonymisedAt IS NULL AND clientDetachedAt IS NULL} conjuncts change no result — they
     * only let the planner pick {@code idx_bookings_guest_phone_open} (V199, partial on exactly that predicate).
     * {@code chk_bookings_guest_fields} (V206) makes them redundant for every LINK row: the LINK arm requires
     * {@code client_detached_at IS NULL}, and a non-null {@code guest_phone} (implied by the equality match) is
     * only allowed in the {@code guest_pii_anonymised_at IS NULL} sub-arm.
     */
    @Query("""
            SELECT new com.beautica.booking.repository.SalonClosureBookingCandidate(
                b.id,
                b.appointment.id,
                b.master.id,
                b.startsAt,
                true
            )
            FROM Booking b
            WHERE b.master.id = :masterId
              AND b.client IS NULL
              AND b.bookingSource = com.beautica.booking.enums.BookingSource.LINK
              AND b.guestPhone = :guestPhone
              AND b.guestPiiAnonymisedAt IS NULL
              AND b.clientDetachedAt IS NULL
              AND b.status = com.beautica.booking.enums.BookingStatus.CONFIRMED
              AND b.startsAt > :now
            """)
    List<SalonClosureBookingCandidate> findConfirmedFutureLinkGuestByMasterIdAndPhone(
            @Param("masterId") UUID masterId, @Param("guestPhone") String guestPhone,
            @Param("now") OffsetDateTime now);

    /**
     * Salon-scope twin of {@link #findConfirmedFutureLinkGuestByMasterIdAndPhone} — same predicate, same
     * {@code idx_bookings_guest_phone_open} access path.
     */
    @Query("""
            SELECT new com.beautica.booking.repository.SalonClosureBookingCandidate(
                b.id,
                b.appointment.id,
                b.master.id,
                b.startsAt,
                true
            )
            FROM Booking b
            WHERE b.salon.id = :salonId
              AND b.client IS NULL
              AND b.bookingSource = com.beautica.booking.enums.BookingSource.LINK
              AND b.guestPhone = :guestPhone
              AND b.guestPiiAnonymisedAt IS NULL
              AND b.clientDetachedAt IS NULL
              AND b.status = com.beautica.booking.enums.BookingStatus.CONFIRMED
              AND b.startsAt > :now
            """)
    List<SalonClosureBookingCandidate> findConfirmedFutureLinkGuestBySalonIdAndPhone(
            @Param("salonId") UUID salonId, @Param("guestPhone") String guestPhone,
            @Param("now") OffsetDateTime now);

    /**
     * Every booking row still attached to {@code clientId} — the CLIENT account self-deletion
     * detach loop ({@code ClientAccountDeletionService}). Called AFTER the future-{@code
     * CONFIRMED} bookings have already been cancelled through the ordinary client-cancel path
     * (Phase 338 — KEPT, never physically deleted), so this now returns EVERY row the client ever
     * held: past/terminal rows unchanged since Phase 300, plus the just-cancelled future rows —
     * every one of them detached here, together, in the same uniform loop.
     *
     * <p>No {@code JOIN FETCH}: the caller only ever calls {@link
     * com.beautica.booking.entity.Booking#detachClient(String, java.time.Instant)} on each row,
     * which touches no lazy association (it nulls {@code client} without dereferencing it) — a
     * wider fetch graph would cost extra joins this method never needs.
     *
     * <p>Deliberately unbounded (no {@code Pageable}): mirrors {@link
     * #findConfirmedFutureBySalonId}'s note — a self-delete is a one-time terminal event for that
     * client, not a hot path a caller could abuse for repeated large scans.
     */
    List<Booking> findByClientId(UUID clientId);

    /**
     * Batched twin of {@link #findByIdWithFullGraph} for the salon-deletion booking cascade (perf
     * finding 1, 2026-09 audit): loads every STANDALONE candidate in {@code ids} in ONE query, with
     * the SAME entity graph, instead of {@code BookingService#declineFutureConfirmedBookingsForSalonClosure}
     * calling {@link #findByIdWithFullGraph} once per standalone visit. The per-visit loop's own
     * SELECT was forcing Hibernate's AUTO flush mode to flush the PREVIOUS visit's still-pending
     * {@code UPDATE} one row at a time — never letting {@code hibernate.jdbc.batch_size} coalesce
     * consecutive writes. Loading the whole batch up front removes every per-row SELECT from the
     * mutation loop, so N declines flush as {@code ceil(N/batch_size)} batches instead of N
     * individual round trips.
     *
     * <p>Deliberately does NOT keep a non-graph variant around (§E-1) — every field this graph
     * fetches ({@code client}, {@code master.user}, {@code salon}, {@code masterService
     * .serviceDefinition}) is exactly what {@link #findByIdWithFullGraph} fetches, for the same
     * downstream reasons (authorization off {@code master}/{@code salon}, the eventual
     * {@code BookingResponse} mapping off {@code masterService.serviceDefinition}).
     */
    @Query("""
            SELECT b FROM Booking b
            LEFT JOIN FETCH b.client
            JOIN FETCH b.master m
            LEFT JOIN FETCH m.user
            LEFT JOIN FETCH b.salon
            JOIN FETCH b.masterService ms
            JOIN FETCH ms.serviceDefinition
            WHERE b.id IN :ids
            """)
    List<Booking> findAllByIdInWithFullGraph(@Param("ids") Collection<UUID> ids);

    /**
     * Atomic bulk-conditional UPDATE for the salon-deletion booking cascade's standalone leg
     * (perf re-audit, 2026-09, Finding A — supersedes {@code declineIfConfirmed}, the per-row
     * atomic {@code UPDATE} the PRIOR security re-audit introduced). That fix closed a real
     * check-then-act race (see git history for its own Javadoc) by moving the freshness check
     * into the write itself — correct — but paid for it by calling {@code executeUpdate()} once
     * per standalone booking: a {@code @Modifying} bulk JPQL statement runs immediately and can
     * never be queued into Hibernate's {@code hibernate.jdbc.batch_size} flush the way
     * entity-manager {@code save()} calls can, so the write phase regressed from the earlier
     * perf-1 fix's {@code ⌈M/50⌉} batched flushes back to {@code M} individual round trips.
     *
     * <p>This method restores the batching WITHOUT giving up the atomicity: ONE native statement
     * declines every row in {@code ids} that is STILL {@code CONFIRMED}, and reports exactly
     * which ones via Postgres {@code RETURNING} — a single round trip regardless of {@code
     * ids.size()}. No {@code @Modifying} JPQL form can express "affected ids, not just a count",
     * which is why this is a native query executed via {@code getResultList()} (mirrors {@link
     * com.beautica.notification.repository.NotificationOutboxRepository#claimPendingBatch}, the
     * existing {@code UPDATE ... RETURNING} precedent in this codebase).
     *
     * <p><b>Atomicity is IDENTICAL to the per-row form it replaces — this is not a relaxation.</b>
     * PostgreSQL evaluates {@code WHERE status = 'CONFIRMED'} row-by-row within the single
     * statement and takes each row's lock as it acts on it; a row concurrently flipped to
     * CANCELLED by its own client between this statement's start and the instant it reaches that
     * row is excluded from the {@code RETURNING} result exactly as it would be excluded (0
     * affected) under N separate {@code UPDATE ... WHERE id = ? AND status = 'CONFIRMED'}
     * statements. There is no window between "check" and "act" for ANY row in {@code ids},
     * regardless of how many other rows the same statement is also touching.
     *
     * <p><b>{@code updated_at} is set explicitly.</b> A native/bulk statement bypasses {@code
     * AuditableEntity}'s {@code @UpdateTimestamp} Hibernate value generator entirely — that
     * generator only fires on the ORM's own entity-level flush — so omitting it would silently
     * stop bumping this column for every cascade-declined standalone booking.
     *
     * <p>Callers MUST have already run {@code authz.enforceCanCancelBooking}, {@code
     * assertNotAppointmentChild} and {@code assertTransition} against a freshly-loaded snapshot
     * of EVERY id in {@code ids} before calling this method — it performs NO authorization or
     * transition-legality check of its own, only the atomic write. See {@code
     * BookingService#declineConfirmedBookingsAtomic}, its only caller.
     *
     * <p><b>Stale-entity trap — read before adding a caller.</b> Any {@code Booking} entity for an
     * id in {@code ids} already resident in this transaction's persistence context (e.g. loaded
     * moments earlier by {@link #findAllByIdInWithFullGraph}) is left with a stale in-memory
     * {@code status = CONFIRMED} after this call returns: a native statement writes the database
     * row directly and never touches the persistence context, so Hibernate has no way to know
     * that entity is now out of date. Never assign a field on one of those entities after calling
     * this method in the same transaction — a later setter call, or an {@code
     * entityManager.find(Booking.class, id)}, silently returns the stale CONFIRMED instance, and a
     * subsequent flush of that entity could overwrite this statement's own DECLINED write.
     *
     * @param ids              standalone-booking ids to attempt, already authorization- and
     *                         transition-checked by the caller — an id NOT present in the
     *                         returned list lost the race between that check and this statement
     *                         and must not be treated as declined
     * @param reason           {@link CancellationReason#name()} — bound as plain text since this
     *                         is a native query against a {@code VARCHAR} column, not a JPQL enum
     *                         reference
     * @param providerComment  always {@code null} for this cascade (D5); accepted as a parameter
     *                         rather than hardcoded so this method stays reusable for any future
     *                         bulk-decline caller
     * @param now              the SAME {@code now} the caller resolved once at the top of its own
     *                         scan (D3) — stamped onto every affected row's {@code updated_at},
     *                         never re-read here
     * @return the ids, a subset of {@code ids} (never a superset), that were actually {@code
     *         CONFIRMED} and are now {@code DECLINED}; empty if every id had already left
     *         {@code CONFIRMED}
     */
    @Query(value = """
            UPDATE bookings
               SET status = 'DECLINED',
                   cancellation_reason = :reason,
                   provider_comment = :providerComment,
                   updated_at = :now
             WHERE id IN (:ids)
               AND status = 'CONFIRMED'
            RETURNING id
            """, nativeQuery = true)
    List<UUID> declineConfirmedBulk(
            @Param("ids") Collection<UUID> ids,
            @Param("reason") String reason,
            @Param("providerComment") String providerComment,
            @Param("now") Instant now);

    // Global lock order: client(1) → master(0) → appointment header → booking rows.
    // Hash collision risk: hashtextextended produces a 64-bit hash of the UUID text.
    // Birthday-paradox probability is negligible for current master counts (<10,000)
    // but should be revisited if the platform scales significantly.
    //
    // Ordering: BookingService.doCreateBooking / rescheduleBooking acquire this lock AFTER
    // acquireClientAdvisoryLockWithTimeout (see that method's javadoc for the full
    // deadlock-freedom argument) — the per-client conflict check runs and can fail fast
    // without ever contending this shared per-master lock, which every other client racing
    // for the same popular master is waiting on. No timeout is (re-)applied here: the fused
    // set_config('lock_timeout', ..., true) issued by acquireClientAdvisoryLockWithTimeout
    // earlier in the SAME transaction is transaction-scoped, so its 3s ceiling already covers
    // this wait too.
    @Query(value = """
            SELECT 1 FROM (SELECT pg_advisory_xact_lock(hashtextextended(CAST(:masterId AS text), 0))) sub
            """, nativeQuery = true)
    Integer acquireAdvisoryLock(@Param("masterId") UUID masterId);

    /**
     * Per-RECIPIENT-PHONE advisory lock serialising the walk-in SMS-budget check-then-insert
     * ({@code StaffBookingService#assertWalkInSmsBudgetForPhone}) — security MEDIUM, 2026-08-22.
     *
     * <p><b>Why it exists.</b> {@link #countStaffWalkInVisitsForPhoneSince} followed by the insert
     * is a read-then-write on a value no row locks: at READ COMMITTED, C concurrent creates naming
     * the SAME number all observe the identical pre-burst count, all pass, and all insert — so the
     * {@code MAX_WALK_INS_PER_PHONE_PER_WINDOW} ceiling degrades to roughly {@code cap + C}
     * Beautica-branded messages at a number that never consented. Taking this lock first makes the
     * count-and-insert atomic per phone: the second caller blocks until the first commits and then
     * counts the row the first created.
     *
     * <p><b>Salt {@code 3} — a dedicated keyspace, disjoint from every other lock.</b> Salt
     * {@code 0} is the per-master booking lock ({@link #acquireAdvisoryLock}), salt {@code 1} the
     * per-client lock ({@link #acquireClientAdvisoryLockWithTimeout}) and salt {@code 2} the bulk
     * service-setup lock — see the allocation table on
     * {@code MasterServiceRepository#acquireBulkSetupLockWithTimeout}, and grep
     * {@code hashtextextended} in {@code src/main} before claiming a new salt. This lock originally
     * (wrongly) claimed salt {@code 1}, sharing the client-UUID keyspace. That never produced a
     * wrong verdict — the lock key is not a data key, {@link #countStaffWalkInVisitsForPhoneSince}
     * filters on real columns — but {@code hashtextextended} is non-cryptographic and computable
     * offline, so a staff actor holding a client UUID from their own booking payloads could grind
     * an E.164 preimage and intermittently 409 that client's creates. A disjoint salt removes the
     * grind target outright (security LOW, 2026-08-22).
     *
     * <p><b>Lock ordering is phone → master on every path that takes both</b>, mirroring the
     * client(salt 1) → master(salt 0) order {@code BookingService} uses: no path acquires the
     * master lock before this one, so no acquisition cycle exists across the two orderings and no
     * deadlock is introduced. The one caller must therefore keep taking this lock BEFORE
     * {@code BookingSlotLockGuard.lockMasterAndAssertFree} — see
     * {@code StaffBookingService#assertWalkInSmsBudgetForPhone}'s call-site comment.
     *
     * <p><b>The 3s {@code lock_timeout} is fused here, not inherited</b> (security MEDIUM,
     * 2026-08-22). The staff create path takes no client lock, so this is the transaction's FIRST
     * advisory lock and nothing has set {@code lock_timeout} yet — Postgres defaults it to
     * {@code 0} (wait forever). The ceiling applied later by {@link #acquireAdvisoryLockWithTimeout}
     * is useless to a caller still blocked here. This lock is taken BEFORE the count by design, so
     * over-cap requests contend too: the cap bounds successful INSERTs, never lock acquisitions, and
     * a provider flooding one number serialises unbounded requests that each park one of only 10
     * Hikari connections ({@code BookingRateLimitFilter} concedes no per-actor bucket bounds an
     * attacker holding several staff accounts). Hence the fused, transaction-scoped ceiling, exactly
     * as on every other first-in-transaction advisory lock in this codebase. A wait beyond 3s aborts
     * with {@code 55P03 lock_not_available} → {@code CannotAcquireLockException} → a clean 409.
     */
    @Query(value = """
            SELECT 1 FROM (
                SELECT set_config('lock_timeout', '3s', true),
                       pg_advisory_xact_lock(hashtextextended(CAST(:phone AS text), 3))
            ) sub
            """, nativeQuery = true)
    Integer acquireWalkInPhoneLock(@Param("phone") String phone);

    /**
     * B527 (CLI-62) — retroactive attach: every guest (LINK) / walk-in (STAFF) booking carrying {@code phone} becomes
     * the booking of the CLIENT account {@code clientId}: client set, link stamped with {@code reason}, {@code
     * guest_phone} cleared (the account's verified phone is the one number — D3). Name, surname, consent columns,
     * notes stay; the cancel token (hash + sealed) is NULLed so an old SMS link cannot cancel the account's booking. Every status; anonymised (GST-51) and detached (CLI-24) rows are excluded, so a
     * detached row — whose phone is already NULL — can never re-attach. Same predicate as V261. Served by
     * {@code idx_bookings_guest_phone_open} (V199; its predicate is this WHERE minus the phone and source).
     *
     * <p>Callers hold {@link #acquireWalkInPhoneLock} first (the per-phone lock every walk-in / link create takes), so
     * a create racing the verification ends attached in every interleaving. {@code flushAutomatically} so pending
     * entity writes (the verified phone itself) are visible; no clear — callers keep their managed entities.
     *
     * @return rows attached
     */
    @org.springframework.data.jpa.repository.Modifying(flushAutomatically = true)
    @Query(value = """
            UPDATE bookings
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
               AND NOT EXISTS (SELECT 1 FROM masters rm
                                 LEFT JOIN users rmu ON rmu.id = rm.user_id
                                 LEFT JOIN salons rs ON rs.id = rm.salon_id
                                 LEFT JOIN users rso ON rso.id = rs.owner_id
                                WHERE rm.id = bookings.master_id
                                  AND (rmu.is_review_account OR rso.is_review_account))
            """, nativeQuery = true)
    int attachGuestRowsByPhone(@Param("phone") String phone, @Param("clientId") UUID clientId,
                               @Param("reason") String reason, @Param("at") Instant at);

    /**
     * Phase 772 (D25) — the SIM proof of an account's current phone: the creation time of its last {@code LINK} booking
     * (each one needs an SMS code) made no later than {@code notAfter}. Two selects: the rows still open under the phone
     * ({@code idx_bookings_guest_phone_open}) and those of this account attached since {@code phone_verified_at} (the
     * attach clears the phone). One statement, so a concurrent attach is seen on exactly one side. Empty = no proof.
     */
    @Query(value = """
            SELECT max(proof.created_at)
              FROM (SELECT b.created_at FROM bookings b
                     WHERE b.guest_phone = :phone
                       AND b.client_id IS NULL
                       AND b.guest_pii_anonymised_at IS NULL
                       AND b.client_detached_at IS NULL
                       AND b.booking_source = 'LINK'
                       AND b.created_at <= :notAfter
                    UNION ALL
                    SELECT b.created_at FROM bookings b
                      JOIN users u ON u.id = b.client_id
                     WHERE b.client_id = :clientId
                       AND b.booking_source = 'LINK'
                       AND b.client_linked_at >= u.phone_verified_at
                       AND b.created_at <= :notAfter) proof
            """, nativeQuery = true)
    Optional<Instant> findSmsProofAt(@Param("phone") String phone, @Param("clientId") UUID clientId,
                                     @Param("notAfter") Instant notAfter);

    /**
     * B527 audit cycle 3 — the retry sweep's work list: up to {@code limit} phones that are the verified phone of an active
     * CLIENT account AND still carry attachable guest / walk-in rows (same predicates as {@link #attachGuestRowsByPhone}
     * and V261). Drives from the DISTINCT open guest phones ({@code idx_bookings_guest_phone_open}, V199, partial on the
     * same open-guest predicate; booking_source is re-checked on the heap) and joins each to a verified CLIENT account through
     * {@code ux_users_verified_phone} (V244, partial on {@code phone_verified_at IS NOT NULL}), so the cost tracks the
     * number of open guest phones, never the number of verified clients. The verified phone is unique (V244), so a phone
     * joins at most one account and the result has no duplicates - the same set the per-user EXISTS form returned.
     * {@code ORDER BY random()} (applied to the already-filtered phones only) rotates the selection so phones that keep
     * failing cannot fill every run and starve the rest; the 30-minute cadence makes random fair. Phones only — the
     * caller never logs them.
     */
    @Query(value = """
            SELECT u.phone_number
              FROM (SELECT DISTINCT b.guest_phone
                      FROM bookings b
                     WHERE b.guest_phone IS NOT NULL
                       AND b.client_id IS NULL
                       AND b.guest_pii_anonymised_at IS NULL
                       AND b.client_detached_at IS NULL
                       AND b.booking_source IN ('LINK', 'STAFF')
                       AND NOT\s""" + PlaceholderPhone.SQL_B_GUEST_PHONE + """
                       AND NOT EXISTS (SELECT 1 FROM masters rm
                                         LEFT JOIN users rmu ON rmu.id = rm.user_id
                                         LEFT JOIN salons rs ON rs.id = rm.salon_id
                                         LEFT JOIN users rso ON rso.id = rs.owner_id
                                        WHERE rm.id = b.master_id
                                          AND (rmu.is_review_account OR rso.is_review_account))) open_phones
              JOIN users u ON u.phone_number = open_phones.guest_phone
                          AND u.phone_verified_at IS NOT NULL
             WHERE u.role = 'CLIENT'
               AND u.is_active
               AND NOT u.is_review_account
             ORDER BY random()
             LIMIT :limit
            """, nativeQuery = true)
    java.util.List<String> findAttachableGuestPhones(@Param("limit") int limit);

    /**
     * Fused, single-round-trip form of the per-master advisory lock for callers that take
     * ONLY the master lock (no client lock beforehand). Originally just
     * {@code GuestBookingService#persistBooking}; now also used by the no-client-lock (guest
     * visit) branch of {@code BookingService#rescheduleBooking} and
     * {@code AppointmentTransitionService#rescheduleAppointment} (a guest booking/visit has no
     * client account to lock or conflict-check against), and by
     * {@code ScheduleOverrideConflictService#applyOverrideWithConflictHandling} (the
     * schedule-override write is master-scoped only — it never takes a client lock at all,
     * regardless of whether the conflicting bookings it may decline are guest or registered-client);
     * and, as of the 2026-09 audit (security LOW), by {@code
     * BookingService#declineFutureConfirmedBookingsForMasterRemoval} and {@code
     * BookingService#disposeFutureConfirmedForMasterSelfDelete} — both provider-removal/self-delete
     * cascades that scan and dispose of a master's future bookings without ever taking a client
     * lock, and previously took no lock at all.
     * Sets this transaction's {@code lock_timeout}
     * to 3s via {@code set_config('lock_timeout', '3s', true)} (transaction-scoped, equivalent
     * to {@code SET LOCAL}) AND acquires the salt-{@code 0} advisory lock in the SAME
     * statement/round-trip — see {@link #acquireClientAdvisoryLockWithTimeout(UUID)} for the
     * full rationale (evaluation-order guarantee, DoS-closing motivation, perf round-trip
     * saving) shared by both fused methods.
     *
     * <p>The guest-booking endpoint ({@code POST /api/v1/book/{slug}/booking}) is
     * {@code permitAll}, gated only by a non-IP-bound guest JWT plus a per-IP rate limit, so an
     * unbounded lock wait there is an equally viable advisory-lock DoS vector as the
     * authenticated path — hence the timeout is fused here too, not just on the client lock.
     *
     * <p>Every OTHER caller that takes a client lock first (e.g. {@code BookingService}'s own
     * registered-client create/reschedule path) does NOT use this method for its master lock: the
     * client lock already sets the transaction-scoped timeout via
     * {@link #acquireClientAdvisoryLockWithTimeout(UUID)}, so the later master lock uses the
     * plain {@link #acquireAdvisoryLock(UUID)} — re-applying the timeout there would be a
     * redundant round trip.
     */
    @Query(value = """
            SELECT 1 FROM (
                SELECT set_config('lock_timeout', '3s', true),
                       pg_advisory_xact_lock(hashtextextended(CAST(:masterId AS text), 0))
            ) sub
            """, nativeQuery = true)
    Integer acquireAdvisoryLockWithTimeout(@Param("masterId") UUID masterId);

    // ── Guest-booking reminder sweep (Phase 13.3) ─────────────────────────────
    /**
     * Loads guest (LINK) bookings due for a 24h reminder SMS — plus, phase 413 D4 / 412, STAFF walk-ins
     * with a guest phone when {@code includeWalkIns} (the job passes the walk-in SMS gate,
     * {@code app.booking.sms.enabled}). Bounded by a narrow
     * {@code [from, to)} window supplied by {@link com.beautica.booking.job.BookingReminderJob}
     * (Anti-Bug §E-3: not unbounded), and aligned with the partial index
     * {@code idx_bookings_reminder} (V227: LINK | STAFF + guest_phone NOT NULL + reminder_sent = FALSE).
     *
     * <p>The fetched rows are mutated ({@code reminderSent = true}) by the job inside its
     * transaction and flushed by dirty checking (no explicit save — they are managed), so the
     * {@code masterService}/{@code serviceDefinition} graph is joined to render the reminder text
     * without a lazy load.
     */
    // {@code LEFT JOIN FETCH b.appointment} (BE-7): a multi-service guest visit's N item rows share one
    // appointment_id, so the reminder sweep groups by it to send ONE reminder per visit (not one per
    // item). The fetch hydrates the header eagerly so BookingReminderJob can read appointment id with no
    // lazy load / N+1; legacy single guest bookings LEFT-join to a null header and each get their own
    // reminder, unchanged.
    @Query("""
            SELECT b FROM Booking b
            JOIN FETCH b.master m
            LEFT JOIN FETCH m.user
            LEFT JOIN FETCH m.salon msal
            LEFT JOIN FETCH msal.owner
            JOIN FETCH b.masterService ms
            JOIN FETCH ms.serviceDefinition sd
            JOIN FETCH sd.serviceType
            LEFT JOIN FETCH b.appointment
            LEFT JOIN FETCH b.salon
            WHERE (b.bookingSource = com.beautica.booking.enums.BookingSource.LINK
                   OR (b.bookingSource = com.beautica.booking.enums.BookingSource.STAFF
                       AND :includeWalkIns = true))
              AND b.guestPhone IS NOT NULL
              AND b.reminderSent = false
              AND b.status = com.beautica.booking.enums.BookingStatus.CONFIRMED
              AND b.startsAt BETWEEN :from AND :to
            """)
    List<Booking> findGuestBookingsForReminder(
            @Param("from") OffsetDateTime from,
            @Param("to") OffsetDateTime to,
            @Param("includeWalkIns") boolean includeWalkIns);

    // ── Guest (LINK) visit cancel by link (BE-7) ──────────────────────────────
    /**
     * Cancels every still-{@code CONFIRMED} child booking of a guest visit in ONE conditional UPDATE:
     * flips each to {@code CANCELLED}, stamps {@code CLIENT_CANCELLED}, and nulls its per-item cancel
     * token (V91 permits a NULL token on a terminal LINK row). Called by
     * {@code GuestVisitCancellationService} right after {@code AppointmentRepository#consumeCancelTokenHash}
     * wins the header race, so the header and all N items reach {@code CANCELLED} atomically in the same
     * transaction — freeing every item's slot (the {@code no_overlapping_bookings} EXCLUDE predicate is
     * {@code status = 'CONFIRMED'} only). Rides the partial index {@code idx_bookings_appointment}.
     *
     * @return the number of item rows cancelled
     */
    @Modifying
    @Query("""
            UPDATE Booking b
               SET b.status = com.beautica.booking.enums.BookingStatus.CANCELLED,
                   b.cancellationReason = com.beautica.booking.enums.CancellationReason.CLIENT_CANCELLED,
                   b.cancelTokenHash = null,
                   b.cancelTokenSealed = null
             WHERE b.appointment.id = :appointmentId
               AND b.status = com.beautica.booking.enums.BookingStatus.CONFIRMED
            """)
    int cancelItemsByAppointmentId(@Param("appointmentId") UUID appointmentId);

    /**
     * Phase 436 — guest PARTIAL cancel by link: cancels only the named child bookings of one guest visit, in ONE
     * conditional UPDATE. Every guard is in the {@code WHERE}: the row belongs to {@code appointmentId}, is still
     * {@code CONFIRMED} and starts after {@code cutoff} ({@code now + cancel window}). The caller compares the row
     * count with the request size and rolls back with 422 on any shortfall (a racer moved one row first), so a
     * request is all-or-nothing. The caller holds the header lock ({@code AppointmentRepository#lockHeaderIfConfirmed})
     * — the appointments-before-bookings lock order.
     *
     * @return the number of item rows cancelled
     */
    @Modifying
    @Query("""
            UPDATE Booking b
               SET b.status = com.beautica.booking.enums.BookingStatus.CANCELLED,
                   b.cancellationReason = com.beautica.booking.enums.CancellationReason.CLIENT_CANCELLED,
                   b.cancelTokenHash = null,
                   b.cancelTokenSealed = null
             WHERE b.id IN :bookingIds
               AND b.appointment.id = :appointmentId
               AND b.status = com.beautica.booking.enums.BookingStatus.CONFIRMED
               AND b.startsAt > :cutoff
            """)
    int cancelGuestVisitItemsByIds(
            @Param("appointmentId") UUID appointmentId,
            @Param("bookingIds") Collection<UUID> bookingIds,
            @Param("cutoff") OffsetDateTime cutoff);

    /**
     * Atomically CLAIMS the given legacy single guest bookings for their reminder: flips
     * {@code reminder_sent} to {@code true} only where it is still {@code false} and RETURNS the ids
     * this call actually flipped. {@code BookingReminderJob} sends a reminder only for the returned ids.
     *
     * <p>Why not "select, then flag by dirty check": during a Railway rolling deploy two instances
     * overlap and both run the hourly sweep. Both SELECTs saw the same unflagged rows, so both sent
     * the SMS — a guest's only channel, read as platform spam. Under READ COMMITTED the second
     * {@code UPDATE} blocks on the first's row lock, re-evaluates {@code reminder_sent = false} against
     * the committed row and matches nothing, so exactly one instance wins each row. Chosen over
     * {@code PESSIMISTIC_WRITE + SKIP LOCKED}: it needs no extra round-trip, no lock held while the
     * reminder is rendered, and a loser simply gets an empty result.
     *
     * <p>Native (not HQL) because HQL has no {@code RETURNING}. Not {@code @Modifying}: the statement
     * yields a result set.
     */
    @Query(value = """
            UPDATE bookings
               SET reminder_sent = TRUE
             WHERE id IN (:ids)
               AND reminder_sent = FALSE
            RETURNING id
            """, nativeQuery = true)
    List<UUID> claimRemindersByIds(@Param("ids") Collection<UUID> ids);

    /**
     * Visit counterpart of {@link #claimRemindersByIds} (BE-7): atomically flips EVERY unflagged item of
     * the given guest visits, including any tail item whose own {@code starts_at} falls outside the
     * sweep's 2h window (a visit can span up to 10h), so no later sweep can re-remind the tail, and
     * RETURNS the {@code appointment_id} of every flipped item row (one entry per item). A visit is
     * reminded only when its id is returned; the whole visit is flipped by one statement, so a competing
     * instance gets all of it or none.
     */
    @Query(value = """
            UPDATE bookings
               SET reminder_sent = TRUE
             WHERE appointment_id IN (:appointmentIds)
               AND reminder_sent = FALSE
            RETURNING appointment_id
            """, nativeQuery = true)
    List<UUID> claimVisitRemindersByAppointmentIds(@Param("appointmentIds") Collection<UUID> appointmentIds);

    // ── Guest 2h-before reminder sweep (Phase 413) ────────────────────────────
    /** Phase 408/413 audit-fix — rows one 2h sweep tick selects (and therefore claims) at most. */
    int TWO_HOUR_REMINDER_BATCH_CAP = 500;

    /**
     * Phase 413 D1 — guest (LINK) bookings due for the 2h-before reminder, plus (D4, after 412) STAFF walk-ins with a
     * guest phone when {@code includeWalkIns}: the 24h finder's exact graph and source predicate (so the
     * reminder renders with no lazy load) over the half-open {@code [from, to)} window, on the partial index
     * {@code idx_bookings_reminder_2h} (V227: LINK | STAFF, guest phone, CONFIRMED, not yet reminded). Bounded twice (Anti-Bug §E-3): the
     * 30-minute window the job supplies and {@code limit} ({@link #TWO_HOUR_REMINDER_BATCH_CAP}); the overflow is
     * picked up by the next 15-minute tick. All joins are to-one, so the limit applies in SQL.
     */
    @Query("""
            SELECT b FROM Booking b
            JOIN FETCH b.master m
            LEFT JOIN FETCH m.user
            JOIN FETCH b.masterService ms
            JOIN FETCH ms.serviceDefinition sd
            JOIN FETCH sd.serviceType
            LEFT JOIN FETCH b.appointment
            LEFT JOIN FETCH b.salon
            WHERE (b.bookingSource = com.beautica.booking.enums.BookingSource.LINK
                   OR (b.bookingSource = com.beautica.booking.enums.BookingSource.STAFF
                       AND :includeWalkIns = true))
              AND b.guestPhone IS NOT NULL
              AND b.reminder2hSent = false
              AND b.status = com.beautica.booking.enums.BookingStatus.CONFIRMED
              AND b.startsAt >= :from
              AND b.startsAt < :to
            ORDER BY b.startsAt, b.id
            """)
    List<Booking> findGuestBookingsForTwoHourReminder(
            @Param("from") OffsetDateTime from,
            @Param("to") OffsetDateTime to,
            @Param("includeWalkIns") boolean includeWalkIns,
            org.springframework.data.domain.Limit limit);

    // ── Registered-client (APP) reminder sweeps (Phase 494) ───────────────────
    /**
     * Phase 494 — one APP booking due for a registered client's reminder e-mail: the id the claim flips, plus the two
     * timestamps the 2 h short-notice rule reads. A scalar projection — the e-mail is rendered by the outbox drain
     * from its own fetch-joined re-read ({@link #findAllByIdsWithGraph}), so the sweep loads no association.
     */
    interface RegisteredReminderCandidate {
        UUID getId();

        OffsetDateTime getStartsAt();

        Instant getCreatedAt();
    }

    /**
     * Phase 494 (NTF-47) — registered clients' APP bookings (and, B527, guest / walk-in bookings attached to a client
     * account) due for the 24 h reminder: {@code CONFIRMED}, not yet reminded, with a client account, starting in
     * {@code [from, to]} (the guest finder's inclusive window). Served by an Index Scan on the partial index
     * {@code idx_bookings_reminder_registered} (V262), whose predicate is this WHERE minus the window — the window is
     * the Index Cond and no Filter remains (a BitmapOr of per-arm indexes was never chosen). Bounded twice (Anti-Bug §E-3): the 2-hour window the
     * job supplies and {@code limit} ({@link #REGISTERED_DAY_BEFORE_REMINDER_BATCH_CAP}); the overflow stays
     * unclaimed and is picked up by the next hourly tick. One row per booking — never grouped per visit (NTF-D11).
     */
    @Query("""
            SELECT b.id AS id, b.startsAt AS startsAt, b.createdAt AS createdAt
              FROM Booking b
             WHERE (b.bookingSource = com.beautica.booking.enums.BookingSource.APP
                    OR b.clientLinkReason IS NOT NULL)
               AND b.status = com.beautica.booking.enums.BookingStatus.CONFIRMED
               AND b.reminderSent = false
               AND b.client IS NOT NULL
               AND b.startsAt BETWEEN :from AND :to
             ORDER BY b.startsAt, b.id
            """)
    List<RegisteredReminderCandidate> findRegisteredBookingsForReminder(
            @Param("from") OffsetDateTime from,
            @Param("to") OffsetDateTime to,
            org.springframework.data.domain.Limit limit);

    /**
     * Phase 495 audit-fix — the four values the 24 h leg's {@code BOOKING_REMINDER} feed row needs, read as a
     * projection so the claimed bookings never enter the persistence context (each following native feed INSERT
     * would otherwise flush / dirty-check every loaded entity).
     */
    interface ReminderFeedTarget {
        UUID getId();

        UUID getClientId();

        UUID getSalonId();

        OffsetDateTime getStartsAt();
    }

    /**
     * Phase 495 audit-fix — {@link ReminderFeedTarget}s for the ids the 24 h (and, phase 522, the 2 h) claim just won
     * (post-claim read, so the values are the row's current ones). Bounded by the claim batch cap
     * ({@link #REGISTERED_DAY_BEFORE_REMINDER_BATCH_CAP} / {@link #TWO_HOUR_REMINDER_BATCH_CAP}). {@code LEFT JOIN}
     * on the optional salon so an independent master's booking is not dropped. Phase 522 audit-fix cycle 2 — inner
     * {@code JOIN} on the client filtered to ACTIVE accounts: a deactivated client gets no reminder feed row (nor its
     * push). The filter lives HERE, not in the shared {@code InAppNotificationRepository#insertEventRowsBulk}, so the
     * schedule-override mass decline keeps per-event parity (NTF-40).
     */
    @Query("""
            SELECT b.id AS id, c.id AS clientId, s.id AS salonId, b.startsAt AS startsAt
              FROM Booking b
              JOIN b.client c
              LEFT JOIN b.salon s
             WHERE b.id IN :ids
               AND c.isActive = true
             ORDER BY b.startsAt, b.id
            """)
    List<ReminderFeedTarget> findReminderFeedTargetsByIds(@Param("ids") Collection<UUID> ids);

    /** Phase 494 audit-fix — rows one registered 24 h sweep tick selects (and therefore claims) at most. */
    int REGISTERED_DAY_BEFORE_REMINDER_BATCH_CAP = TWO_HOUR_REMINDER_BATCH_CAP;

    /**
     * Phase 494 audit-fix — claims the given registered (APP) bookings for the 24 h reminder: flips
     * {@code reminder_sent} only where still {@code false} and returns the ids this call won. Unlike the guest
     * {@link #claimRemindersByIds} (left unchanged), rows locked by anyone else are SKIPPED
     * ({@code FOR UPDATE SKIP LOCKED}) rather than waited on, so one held booking row never stalls the hourly sweep
     * (and with it the guest leg); a skipped row is re-selected next tick if still unclaimed. Call
     * {@link #claimRegisteredRemindersByIds} (3 s lock_timeout wrapper, kept for any non-skippable lock). Phase 522
     * audit-fix 3 — re-checks {@code status = 'CONFIRMED'} under the row lock, so a booking cancelled between the
     * finder and this claim is never claimed (no e-mail, no feed row, no push).
     */
    @Query(value = """
            WITH c AS (
                SELECT id FROM bookings
                 WHERE id IN (:ids)
                   AND reminder_sent = FALSE
                   AND status = 'CONFIRMED'
                 FOR UPDATE SKIP LOCKED)
            UPDATE bookings b
               SET reminder_sent = TRUE
              FROM c
             WHERE b.id = c.id
            RETURNING b.id
            """, nativeQuery = true)
    List<UUID> claimRegisteredRemindersByIdsNoLockTimeout(@Param("ids") Collection<UUID> ids);

    /**
     * {@link #claimRegisteredRemindersByIdsNoLockTimeout} bounded by the transaction-local 3s {@code lock_timeout},
     * scoped to THIS claim only (B494 audit-fix cycle 2): the registered leg runs first inside the guest sweep's
     * transaction, and a bare {@code SET LOCAL} would outlive it and silently cap the guest leg's
     * {@link #claimRemindersByIds} (no SKIP LOCKED, never bounded before B494) at 3s. The previous transaction value is
     * captured before and restored right after, so the guest leg runs exactly as before B494. Not restored when the
     * claim throws: the transaction is then aborted and rolls back, which resets the setting anyway.
     */
    default List<UUID> claimRegisteredRemindersByIds(Collection<UUID> ids) {
        String previous = currentTransactionLockTimeout();
        applyTransactionLockTimeout();
        List<UUID> claimed = claimRegisteredRemindersByIdsNoLockTimeout(ids);
        restoreTransactionLockTimeout(previous);
        return claimed;
    }

    /**
     * B494 audit-fix cycle 2 — the current {@code lock_timeout} of this transaction (session default when none was
     * set locally). Same never-flush query space as {@link #applyTransactionLockTimeout()}.
     */
    @org.springframework.data.jpa.repository.QueryHints(@jakarta.persistence.QueryHint(
            name = org.hibernate.jpa.HibernateHints.HINT_NATIVE_SPACES, value = "tx_lock_timeout"))
    @Query(value = "SELECT current_setting('lock_timeout')", nativeQuery = true)
    String currentTransactionLockTimeout();

    /**
     * B494 audit-fix cycle 2 — puts back a {@code lock_timeout} captured by {@link #currentTransactionLockTimeout()}
     * for the rest of the transaction ({@code is_local = true}: reset at commit/rollback like the 3s it replaces).
     */
    @org.springframework.data.jpa.repository.QueryHints(@jakarta.persistence.QueryHint(
            name = org.hibernate.jpa.HibernateHints.HINT_NATIVE_SPACES, value = "tx_lock_timeout"))
    @Query(value = "SELECT set_config('lock_timeout', :value, true)", nativeQuery = true)
    String restoreTransactionLockTimeout(@Param("value") String value);

    /**
     * Phase 494 (NTF-47) — registered clients' APP bookings due for the 2 h reminder, over the guest 2 h finder's
     * half-open {@code [from, to)} window (B527: attached guest / walk-in bookings too), via an Index Scan on the
     * partial index {@code idx_bookings_reminder_2h_registered} (V262), whose predicate is this WHERE minus the
     * window. Bounded
     * twice like the guest finder: the 30-minute window and {@code limit}
     * ({@link #TWO_HOUR_REMINDER_BATCH_CAP}); the overflow is picked up by the next tick.
     */
    @Query("""
            SELECT b.id AS id, b.startsAt AS startsAt, b.createdAt AS createdAt
              FROM Booking b
             WHERE (b.bookingSource = com.beautica.booking.enums.BookingSource.APP
                    OR b.clientLinkReason IS NOT NULL)
               AND b.status = com.beautica.booking.enums.BookingStatus.CONFIRMED
               AND b.reminder2hSent = false
               AND b.client IS NOT NULL
               AND b.startsAt >= :from
               AND b.startsAt < :to
             ORDER BY b.startsAt, b.id
            """)
    List<RegisteredReminderCandidate> findRegisteredBookingsForTwoHourReminder(
            @Param("from") OffsetDateTime from,
            @Param("to") OffsetDateTime to,
            org.springframework.data.domain.Limit limit);

    /**
     * Phase 413 — claims the given single bookings for the 2h reminder: flips {@code reminder_2h_sent} only where
     * still {@code false} and returns the ids this call won. Audit-fix: rows locked by anyone else are SKIPPED
     * ({@code FOR UPDATE SKIP LOCKED}) rather than waited on, so one held row (a concurrent cancel, the other
     * instance) never fails the whole sweep; a skipped row is re-selected next tick if still unclaimed. Call
     * {@link #claimTwoHourRemindersByIds} (3 s lock_timeout wrapper, kept for any non-skippable lock).
     */
    @Query(value = """
            WITH c AS (
                SELECT id FROM bookings
                 WHERE id IN (:ids)
                   AND reminder_2h_sent = FALSE
                 FOR UPDATE SKIP LOCKED)
            UPDATE bookings b
               SET reminder_2h_sent = TRUE
              FROM c
             WHERE b.id = c.id
            RETURNING b.id
            """, nativeQuery = true)
    List<UUID> claimTwoHourRemindersByIdsNoLockTimeout(@Param("ids") Collection<UUID> ids);

    /** {@link #claimTwoHourRemindersByIdsNoLockTimeout} bounded by the transaction-local 3s {@code lock_timeout}. */
    default List<UUID> claimTwoHourRemindersByIds(Collection<UUID> ids) {
        applyTransactionLockTimeout();
        return claimTwoHourRemindersByIdsNoLockTimeout(ids);
    }

    /**
     * B494 audit-fix cycle 2 — the registered (APP) leg's 2 h claim: {@link
     * #claimRegisteredTwoHourRemindersByIdsNoLockTimeout} (the guest statement + a CONFIRMED re-check), and its 3s
     * {@code lock_timeout} is scoped to this claim and the previous value restored, so whatever follows in the same
     * transaction runs exactly as before B494 (since phase 522 audit-fix 4 the 2 h leg is its own transaction, so this
     * is defensive there). See {@link #claimRegisteredRemindersByIds}.
     */
    default List<UUID> claimRegisteredTwoHourRemindersByIds(Collection<UUID> ids) {
        String previous = currentTransactionLockTimeout();
        applyTransactionLockTimeout();
        List<UUID> claimed = claimRegisteredTwoHourRemindersByIdsNoLockTimeout(ids);
        restoreTransactionLockTimeout(previous);
        return claimed;
    }

    /**
     * Phase 522 audit-fix 3 — the registered (APP) leg's 2 h claim statement: {@link
     * #claimTwoHourRemindersByIdsNoLockTimeout} (left unchanged for the guest leg) plus a {@code status = 'CONFIRMED'}
     * re-check under the row lock, so a booking cancelled between the finder and this claim is never claimed (no
     * e-mail, no {@code …:H2} feed row, no push). Call {@link #claimRegisteredTwoHourRemindersByIds}.
     */
    @Query(value = """
            WITH c AS (
                SELECT id FROM bookings
                 WHERE id IN (:ids)
                   AND reminder_2h_sent = FALSE
                   AND status = 'CONFIRMED'
                 FOR UPDATE SKIP LOCKED)
            UPDATE bookings b
               SET reminder_2h_sent = TRUE
              FROM c
             WHERE b.id = c.id
            RETURNING b.id
            """, nativeQuery = true)
    List<UUID> claimRegisteredTwoHourRemindersByIdsNoLockTimeout(@Param("ids") Collection<UUID> ids);

    /** Phase 493 — one booking row a 2h visit claim flipped, with its visit. */
    interface TwoHourVisitClaim {
        UUID getId();

        UUID getAppointmentId();
    }

    /**
     * Phase 413 — visit counterpart: flips EVERY unlocked, unflagged item of each visit and returns every row it
     * flipped (id + visit). Audit-fix: {@code SKIP LOCKED} as above, and a visit any of whose items is already
     * flagged is never claimed again ({@code NOT EXISTS}), so a service added to the visit later — or an item skipped
     * while locked — can never cause a second 2h reminder. Call {@link #claimTwoHourVisitRemindersByAppointmentIds}.
     *
     * <p>Phase 493 (GST-77): a row whose start was MOVED ({@code reminder_2h_rearmed}, set by
     * {@code Booking.reschedule}) bypasses that sibling guard ONLY while it is itself due ({@code :dueIds}, the rows
     * this sweep selected), so a per-item-moved visit item is reminded about its new time, in its own window; the
     * claim clears the marker. A due added-but-unmoved row keeps {@code rearmed = FALSE} and stays guarded, so it can
     * neither be reminded nor consume a not-yet-due moved row's reminder; {@code c} selects only passing rows, so
     * already-reminded siblings are never re-claimed. The caller builds the message from a CLAIMED row.
     */
    @Query(value = """
            WITH c AS (
                SELECT b.id FROM bookings b
                 WHERE b.appointment_id IN (:appointmentIds)
                   AND b.reminder_2h_sent = FALSE
                   AND ((b.reminder_2h_rearmed AND b.id IN (:dueIds))
                        OR NOT EXISTS (SELECT 1 FROM bookings o
                                        WHERE o.appointment_id = b.appointment_id
                                          AND o.reminder_2h_sent = TRUE))
                 FOR UPDATE OF b SKIP LOCKED)
            UPDATE bookings b
               SET reminder_2h_sent = TRUE,
                   reminder_2h_rearmed = FALSE
              FROM c
             WHERE b.id = c.id
            RETURNING b.id AS "id", b.appointment_id AS "appointmentId"
            """, nativeQuery = true)
    List<TwoHourVisitClaim> claimTwoHourVisitRemindersByAppointmentIdsNoLockTimeout(
            @Param("appointmentIds") Collection<UUID> appointmentIds,
            @Param("dueIds") Collection<UUID> dueIds);

    /** {@link #claimTwoHourVisitRemindersByAppointmentIdsNoLockTimeout} bounded by the tx-local 3s lock_timeout. */
    default List<TwoHourVisitClaim> claimTwoHourVisitRemindersByAppointmentIds(
            Collection<UUID> appointmentIds, Collection<UUID> dueIds) {
        applyTransactionLockTimeout();
        return claimTwoHourVisitRemindersByAppointmentIdsNoLockTimeout(appointmentIds, dueIds);
    }

    // ── Guest-cancel by link (Phase 13.4) ─────────────────────────────────────
    /**
     * Resolves a guest (LINK) booking by the hash of its one-time cancel token
     * ({@code cancel_token_hash}, see {@code CancelTokenHasher}) for the public cancel page. The lookup
     * hits the V206 partial-unique index {@code ux_bookings_cancel_token_hash} (UNIQUE over non-NULL
     * rows only).
     *
     * <p>The master + service graph is JOIN-FETCHed so the cancel-info page can render
     * {@code masterName}/{@code serviceName} without a lazy load (Anti-Bug §E-2); phase 435 adds the salon for
     * the page's {@code rebookPath}.
     *
     * <p>A consumed token's hash is {@code NULL} (set by {@link #consumeCancelTokenHash}), so a
     * replayed link returns empty → 404 (no info leak about token state).
     *
     * <p><b>BE-7 (guest visits).</b> The {@code b.appointment IS NULL} guard confines this legacy
     * single-booking path to true standalone guest bookings. A multi-service visit's child item
     * carries its own per-item {@code cancel_token_hash} (mandated by the V206 {@code chk_bookings_guest_fields}
     * CHECK) but MUST only be cancellable as a whole visit via the header token
     * ({@code GuestVisitCancellationService}). Were a per-item token accepted here it would cancel one
     * item and desync the {@code Appointment} header + siblings. Excluding {@code appointment_id IS NOT
     * NULL} makes such a token resolve to empty → the existing 404 path, identical to an unknown token
     * (no state oracle).
     */
    @Query("""
            SELECT b FROM Booking b
            JOIN FETCH b.master m
            LEFT JOIN FETCH m.user
            JOIN FETCH b.masterService ms
            JOIN FETCH ms.serviceDefinition
            LEFT JOIN FETCH b.salon
            WHERE b.cancelTokenHash = :cancelTokenHash
              AND b.appointment IS NULL
            """)
    Optional<Booking> findByCancelTokenHashWithGraph(@Param("cancelTokenHash") String cancelTokenHash);

    /**
     * Phase 407 — scalar projection of a standalone guest booking by its cancel-token hash, for the guest Telegram
     * link API: same partial-unique index and {@code appointment IS NULL} rule as {@link #findByCancelTokenHashWithGraph},
     * without the master / service graph that API never reads.
     */
    @Query("""
            SELECT new com.beautica.booking.dto.GuestCancelTokenTarget(
                       b.id, b.bookingSource, b.status, b.guestPhone, b.startsAt)
              FROM Booking b
             WHERE b.cancelTokenHash = :cancelTokenHash
               AND b.appointment IS NULL
            """)
    Optional<GuestCancelTokenTarget> findGuestTokenTargetByCancelTokenHash(
            @Param("cancelTokenHash") String cancelTokenHash);

    /**
     * Phase 407 — the visit counterpart: the header's source / status / phone with its FIRST item's id and start, in
     * one statement (header by the V206 partial-unique hash index, items by {@code idx_bookings_appointment}).
     */
    @Query("""
            SELECT new com.beautica.booking.dto.GuestCancelTokenTarget(
                       b.id, a.bookingSource, a.status, a.guestPhone, b.startsAt)
              FROM Booking b
              JOIN b.appointment a
             WHERE a.cancelTokenHash = :cancelTokenHash
             ORDER BY b.startsAt ASC, b.id ASC
             LIMIT 1
            """)
    Optional<GuestCancelTokenTarget> findGuestVisitTokenTargetByCancelTokenHash(
            @Param("cancelTokenHash") String cancelTokenHash);

    /**
     * Phase 772 — every booking of the visit behind a cancel-token hash (header hash, or a standalone booking's),
     * with client, source, own status and start, in start order. Two indexed branches, one statement.
     */
    @Query("""
            SELECT new com.beautica.booking.dto.GuestVisitItem(
                       b.id, a.bookingSource, b.status, b.startsAt, b.client.id)
              FROM Booking b
              JOIN b.appointment a
             WHERE a.cancelTokenHash = :cancelTokenHash
             ORDER BY b.startsAt ASC, b.id ASC
            """)
    List<GuestVisitItem> findVisitItemsByHeaderCancelTokenHash(@Param("cancelTokenHash") String cancelTokenHash);

    /** The standalone-booking half of {@link #findVisitItemsByHeaderCancelTokenHash}. */
    @Query("""
            SELECT new com.beautica.booking.dto.GuestVisitItem(
                       b.id, b.bookingSource, b.status, b.startsAt, b.client.id)
              FROM Booking b
             WHERE b.cancelTokenHash = :cancelTokenHash
               AND b.appointment IS NULL
            """)
    List<GuestVisitItem> findStandaloneVisitItemsByCancelTokenHash(@Param("cancelTokenHash") String cancelTokenHash);

    /**
     * Atomically consumes a cancel token: flips a still-{@code CONFIRMED} guest booking
     * to {@code CANCELLED} and nulls the token hash, in a single conditional UPDATE.
     *
     * <p><b>One-time / race-safe.</b> The {@code WHERE cancel_token_hash = :cancelTokenHash AND
     * status = CONFIRMED} predicate guarantees that of N concurrent {@code POST /cancel/{token}}
     * requests, exactly ONE UPDATE affects 1 row; every other affects 0. Only the winner
     * fires the cancellation SMS + master notification, so the side-effects run exactly
     * once. A replayed POST (hash already NULL) updates 0 rows → the service maps it to
     * 404. This mirrors the atomic check-and-set used by the Phase 13.2 OTP recorder and
     * avoids the check-then-act double-cancel race a load→mutate→save flow would leave open.
     *
     * @return the number of rows updated — {@code 1} for the winner, {@code 0} otherwise
     */
    @Modifying
    @Query("""
            UPDATE Booking b
               SET b.status = com.beautica.booking.enums.BookingStatus.CANCELLED,
                   b.cancelTokenHash = null,
                   b.cancelTokenSealed = null
             WHERE b.cancelTokenHash = :cancelTokenHash
               AND b.status = com.beautica.booking.enums.BookingStatus.CONFIRMED
            """)
    int consumeCancelTokenHash(@Param("cancelTokenHash") String cancelTokenHash);

    // ── Guest-PII retention / erase (phase 373) ───────────────────────────────
    /**
     * Retention-job claim AND anonymisation in one statement (phase 373 D6): overwrites the guest
     * PII of up to {@code batchSize} due guest/walk-in rows and returns their ids. Mirrors the
     * claim shape of {@link #claimRemindersByIds} — no read-then-write. {@code FOR UPDATE SKIP
     * LOCKED} lets two instances split a backlog without blocking or double-claiming; the
     * {@code guest_pii_anonymised_at IS NULL} predicate makes a rerun a no-op. The locking select is a
     * {@code MATERIALIZED} CTE so {@code LIMIT}/{@code SKIP LOCKED} is evaluated exactly once: the former
     * {@code WHERE b.id IN (SELECT ... LIMIT n FOR UPDATE SKIP LOCKED)} form, under a nested-loop semi-join
     * that re-scans the sublink per outer row, skipped the rows it had already updated and claimed more than
     * {@code n} (same defect as {@code InAppNotificationRepository#deleteCreatedBefore}; pinned by
     * {@code GuestPiiRetentionIT}).
     *
     * <p>Scope: {@code client_id IS NULL}, source LINK/STAFF, never a detached ex-client row
     * ({@code client_detached_at IS NOT NULL} — that row belonged to a registered user and was
     * already handled by {@code ClientAccountDeletionService}). {@code provider_comment} is kept.
     *
     * @param cutoff   rows whose {@code ends_at} is strictly before this instant are due
     * @param sentinel the fixed replacement name ({@code GuestPii.ANONYMISED_NAME})
     */
    default List<UUID> anonymiseDueGuestBookings(OffsetDateTime cutoff, String sentinel, int batchSize) {
        return anonymiseDueGuestBookingsWithPhones(cutoff, sentinel, batchSize).stream()
                .map(AnonymisedGuestBooking::getBookingId)
                .toList();
    }

    /**
     * {@link #anonymiseDueGuestBookings} returning, per anonymised row, the guest phone it held before the wipe
     * (phase 409 D1 — the batch's Telegram link cleanup). The phone comes from the {@code due} CTE, whose snapshot
     * predates the UPDATE; the statement, claim and field treatment are exactly the ones documented above.
     */
    @Modifying
    @Query(value = """
            WITH due AS MATERIALIZED (
                SELECT x.id, x.guest_phone FROM bookings x
                 WHERE x.client_id IS NULL
                   AND x.guest_pii_anonymised_at IS NULL
                   AND x.client_detached_at IS NULL
                   AND x.booking_source IN ('LINK', 'STAFF')
                   AND x.ends_at < :cutoff
                 ORDER BY x.ends_at
                 LIMIT :batchSize
                 FOR UPDATE SKIP LOCKED
            )
            UPDATE bookings b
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
             WHERE b.id = due.id
            RETURNING b.id AS bookingId, due.guest_phone AS guestPhone
            """, nativeQuery = true)
    List<AnonymisedGuestBooking> anonymiseDueGuestBookingsWithPhones(
            @Param("cutoff") OffsetDateTime cutoff,
            @Param("sentinel") String sentinel,
            @Param("batchSize") int batchSize);

    /**
     * Phase 409 D1 — which of {@code phones} still have a non-anonymised guest/walk-in booking (any age, any status):
     * a Telegram link of such a phone is kept. Same scope as the retention claim; rides the partial index
     * {@code idx_bookings_guest_phone_open} (V199), whose predicate this WHERE repeats. {@code phones} is bounded by
     * the caller's batch.
     */
    @Query(value = """
            SELECT DISTINCT b.guest_phone FROM bookings b
             WHERE b.guest_phone IN (:phones)
               AND b.client_id IS NULL
               AND b.guest_pii_anonymised_at IS NULL
               AND b.client_detached_at IS NULL
               AND b.booking_source IN ('LINK', 'STAFF')
            """, nativeQuery = true)
    List<String> findGuestPhonesWithOpenBookings(@Param("phones") Collection<String> phones);

    /**
     * Phase 409 Telegram orphan backstop — one keyset page of the distinct phones that still have a non-anonymised
     * guest/walk-in booking, in phone order after {@code after}. Ordered range read of the partial index
     * {@code idx_bookings_guest_phone_open} (V199, same predicate), bounded by {@code limit}.
     */
    @Query(value = """
            SELECT DISTINCT b.guest_phone FROM bookings b
             WHERE b.guest_phone > :after
               AND b.client_id IS NULL
               AND b.guest_pii_anonymised_at IS NULL
               AND b.client_detached_at IS NULL
               AND b.booking_source IN ('LINK', 'STAFF')
             ORDER BY b.guest_phone
             LIMIT :limit
            """, nativeQuery = true)
    List<String> findOpenGuestPhonesPage(@Param("after") String after, @Param("limit") int limit);

    /**
     * Internal erase path (phase 373 D9): anonymises EVERY not-yet-anonymised guest/walk-in row of
     * one E.164 phone, ignoring the retention cutoff. Same field treatment and scope as
     * {@link #anonymiseDueGuestBookings}. Per-phone row counts are tiny, so no batching.
     */
    @Modifying
    @Query(value = """
            UPDATE bookings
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
    List<UUID> anonymiseGuestBookingsByPhone(
            @Param("phone") String phone,
            @Param("sentinel") String sentinel);

    /**
     * Phase 402 D3 — the visit of each booking in {@code bookingIds} (primary-key lookup, bounded by the caller's
     * batch): the review-invite skip needs the visit ids of anonymised visit items and the ids of anonymised single
     * bookings.
     */
    @Query(value = """
            SELECT b.id AS bookingId, b.appointment_id AS appointmentId
              FROM bookings b
             WHERE b.id IN (:bookingIds)
            """, nativeQuery = true)
    List<GuestBookingSubject> findGuestBookingSubjects(@Param("bookingIds") Collection<UUID> bookingIds);

    /**
     * Locks (row-level {@code FOR UPDATE}, id order) the phone's upcoming single guest/walk-in
     * bookings — {@code CONFIRMED} and not yet ended, so an in-progress visit counts — and returns
     * their ids (phase 373 D12 step 2). Visit items are excluded: they are cancelled through their
     * header. The lock serialises the erase against a concurrent token cancel: whichever commits
     * first wins, and the other matches 0 rows on its conditional UPDATE. Fused transaction-local 3s
     * {@code lock_timeout}; {@code OF b} keeps the row lock off the one-row config subquery.
     */
    @Query(value = """
            SELECT b.id FROM bookings b
            CROSS JOIN (SELECT set_config('lock_timeout', '3s', true)) lock_cfg
             WHERE b.guest_phone = :phone
               AND b.client_id IS NULL
               AND b.guest_pii_anonymised_at IS NULL
               AND b.client_detached_at IS NULL
               AND b.booking_source IN ('LINK', 'STAFF')
               AND b.appointment_id IS NULL
               AND b.status = 'CONFIRMED'
               AND b.ends_at > :now
             ORDER BY b.id
             FOR UPDATE OF b
            """, nativeQuery = true)
    List<UUID> lockUpcomingGuestSingleBookingIdsByPhone(
            @Param("phone") String phone,
            @Param("now") OffsetDateTime now);

    /**
     * Tokenless counterpart of {@link #consumeCancelTokenHash} for a STAFF walk-in row (phase 373 D12):
     * the same status flip, guarded on {@code CONFIRMED} and on the row being account-less, and
     * stamps {@code updated_at} (D12). Returns 0 when a concurrent cancel already won, so the caller
     * skips the side-effects. Native so {@code updated_at} is set by the database clock, like every
     * other phase-373 statement.
     */
    @Modifying
    @Query(value = """
            UPDATE bookings
               SET status = 'CANCELLED',
                   cancel_token_hash = NULL,
                   cancel_token_sealed = NULL,
                   updated_at = now()
             WHERE id = :id
               AND status = 'CONFIRMED'
               AND client_id IS NULL
            """, nativeQuery = true)
    int cancelGuestRowById(@Param("id") UUID id);

    /**
     * Phase 395 D2 — does {@code actorUserId} see this registered client through at least one booking, as the
     * performing master or as the owner of the booking's salon? Backs the {@code CLIENT_PROFILE} /
     * {@code CLIENT_REVIEW} reportability check ({@code ReportTargetVisibilityResolver}). Mirrors the master and
     * owner arms of {@code AuthorizationService#isViewAuthorized}: a {@code SALON_MASTER} needs the master row
     * still active ({@code requireActiveMaster = true}), every other role does not. The assigned
     * {@code SALON_ADMIN} arm is {@link #existsByClientIdAndSalonId}. Bounded by one client's bookings via
     * {@code idx_bookings_client_starts_at}.
     *
     * <p>Native {@code SELECT EXISTS} (pattern of {@code SalonRepository#existsByIdAndOwnerId}) so Postgres stops at
     * the first matching booking instead of counting them all. Same predicate as the former JPQL count: the
     * {@code users} join was only ever read for its id, which is {@code masters.user_id} itself, and the salon
     * owner's id is {@code salons.owner_id}.
     */
    @Query(value = """
            SELECT EXISTS (
                SELECT 1
                  FROM bookings b
                  JOIN masters m ON m.id = b.master_id
                  LEFT JOIN salons s ON s.id = b.salon_id
                 WHERE b.client_id = :clientId
                   AND ((m.user_id = :actorUserId AND (m.is_active = true OR :requireActiveMaster = false))
                        OR s.owner_id = :actorUserId))
            """, nativeQuery = true)
    boolean existsClientBookingVisibleToProvider(
            @Param("clientId") UUID clientId,
            @Param("actorUserId") UUID actorUserId,
            @Param("requireActiveMaster") boolean requireActiveMaster);

    /**
     * Phase 395 D2 — the assigned {@code SALON_ADMIN} arm of {@link #existsClientBookingVisibleToProvider}:
     * a booking of this client at the admin's salon. Native {@code SELECT EXISTS}: stops at the first row.
     */
    @Query(value = """
            SELECT EXISTS (
                SELECT 1 FROM bookings b WHERE b.client_id = :clientId AND b.salon_id = :salonId)
            """, nativeQuery = true)
    boolean existsByClientIdAndSalonId(@Param("clientId") UUID clientId, @Param("salonId") UUID salonId);

    /**
     * B546 (REV-38) — the phone-keyed twin of {@link #existsClientBookingVisibleToProvider}, for a {@code CLIENT_REVIEW}
     * whose subject is a guest / walk-in phone: does {@code actorUserId} see a guest booking of {@code phone} (no
     * account, PII not anonymised — the guest card's anchor guard) as its performing master or salon owner? Same
     * {@code requireActiveMaster} rule. Bounded by the phone's bookings via {@code idx_bookings_guest_phone_open}
     * (V199): the {@code client_detached_at IS NULL} term changes no result ({@code chk_bookings_guest_fields} keeps a
     * phone off detached rows) but lets the planner prove the partial index's predicate.
     */
    @Query(value = GUEST_PHONE_BOOKING_VISIBLE_TO_PROVIDER_SQL, nativeQuery = true)
    boolean existsGuestPhoneBookingVisibleToProvider(
            @Param("phone") String phone,
            @Param("actorUserId") UUID actorUserId,
            @Param("requireActiveMaster") boolean requireActiveMaster);

    /**
     * B546 — the assigned {@code SALON_ADMIN} arm of {@link #existsGuestPhoneBookingVisibleToProvider}; same
     * {@code idx_bookings_guest_phone_open} predicate.
     */
    @Query(value = GUEST_PHONE_BOOKING_AT_SALON_SQL, nativeQuery = true)
    boolean existsGuestPhoneBookingAtSalon(@Param("phone") String phone, @Param("salonId") UUID salonId);

    /** SQL of {@link #existsGuestPhoneBookingVisibleToProvider}; shared with its plan-pinning test. */
    String GUEST_PHONE_BOOKING_VISIBLE_TO_PROVIDER_SQL = """
            SELECT EXISTS (
                SELECT 1
                  FROM bookings b
                  JOIN masters m ON m.id = b.master_id
                  LEFT JOIN salons s ON s.id = b.salon_id
                 WHERE b.guest_phone = :phone
                   AND b.client_id IS NULL
                   AND b.guest_pii_anonymised_at IS NULL
                   AND b.client_detached_at IS NULL
                   AND ((m.user_id = :actorUserId AND (m.is_active = true OR :requireActiveMaster = false))
                        OR s.owner_id = :actorUserId))
            """;

    /** SQL of {@link #existsGuestPhoneBookingAtSalon}; shared with its plan-pinning test. */
    String GUEST_PHONE_BOOKING_AT_SALON_SQL = """
            SELECT EXISTS (
                SELECT 1 FROM bookings b
                 WHERE b.guest_phone = :phone AND b.salon_id = :salonId
                   AND b.client_id IS NULL AND b.guest_pii_anonymised_at IS NULL
                   AND b.client_detached_at IS NULL)
            """;
}
