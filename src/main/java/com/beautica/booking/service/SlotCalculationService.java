package com.beautica.booking.service;

import com.beautica.booking.domain.MasterBookability;
import com.beautica.booking.domain.ServiceBookability;
import com.beautica.booking.dto.AvailableSlotResponse;
import com.beautica.common.BookingWindow;
import com.beautica.common.TimeZones;
import com.beautica.common.cache.MasterCachePrefixEvictor;
import com.beautica.common.exception.BusinessException;
import com.beautica.common.exception.NotFoundException;
import com.beautica.common.util.TimeSlotCalculator;
import com.beautica.common.util.TimeSlotCalculator.TimeRange;
import com.beautica.config.BookingSmsProperties;
import com.beautica.booking.repository.BookingRepository;
import com.beautica.booking.repository.BookingMasterTimeRanges;
import com.beautica.booking.repository.BookingTimeRange;
import com.beautica.master.dto.EffectiveDayResponse;
import com.beautica.master.dto.MasterWorkingDayResponse;
import com.beautica.master.dto.WorkIntervalDto;
import com.beautica.master.service.MasterScheduleService;
import com.beautica.master.service.SpanBoundedDays;
import com.beautica.master.service.ScheduleDateMath;
import com.beautica.master.timeblock.TimeBlockDayClipper;
import com.beautica.master.timeblock.repository.MasterTimeBlockRepository;
import com.beautica.master.timeblock.repository.TimeBlockMasterRange;
import com.beautica.master.timeblock.repository.TimeBlockRange;
import com.beautica.service.entity.MasterServiceAssignment;
import com.beautica.service.repository.BookableAssignmentDurationRow;
import com.beautica.service.repository.MasterServiceRepository;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.Collectors;

@Service
public class SlotCalculationService {

    /** Longest period, in days (both ends included), the period gate accepts (phase 766 D7). */
    public static final int MAX_PERIOD_DAYS = 31;

    private static final Duration SLOT_STEP = Duration.ofMinutes(30);
    private static final String SLOTS_CACHE = "available-slots";
    private static final String BOOKABLE_CACHE = "master-service-bookable";
    private static final String BOOKABLE_DAYS_CACHE = "master-bookable-days";

    /**
     * The per-master availability caches a BOOKING write invalidates, all evicted together by
     * master prefix — see {@link #evictMasterAvailabilityCaches}.
     *
     * <p>Deliberately the same set, and the same technique, that a SCHEDULE write already sweeps via
     * {@code MasterScheduleService#SCHEDULE_WRITE_CACHES}; that array additionally carries
     * {@code master-working-days} / {@code master-usable-schedule}, which are pure functions of the
     * schedule shape and so cannot be moved by a booking.
     */
    private static final String[] BOOKING_WRITE_CACHES = {
            SLOTS_CACHE,
            BOOKABLE_CACHE,
            BOOKABLE_DAYS_CACHE,
            // The per-master strict verdict (BookingMasterService#getBookableAssignmentIds, keyed
            // [masterId]): a booking taking a master's last free slot flips it, and with it the
            // GET /masters/{id} bookable flag and the public services tab (audit 2026-10-05, finding 2).
            BookingMasterService.BOOKABLE_ASSIGNMENTS_CACHE,
            // The same verdict for a period of days (phase 766), keyed [masterId, from, to].
            BookingMasterService.BOOKABLE_ASSIGNMENTS_WINDOW_CACHE,
    };

    /**
     * durationOverride max (480 min) + bufferMinutesAfter max (120 min) — see the DTO validation matrix.
     *
     * <p><b>Public since BE-3:</b> the appointment (multi-service single-visit) create path
     * ({@code AppointmentService}) enforces the identical Σ-duration ceiling on the chained block it
     * persists, so it references THIS constant rather than re-declaring the literal — the create cap
     * and the availability cap can never drift apart. Visibility only; the value/semantics are
     * unchanged from BE-2.
     */
    public static final int MAX_TOTAL_DURATION_MINUTES = 600;

    /**
     * Upper bound on the number of services chained into ONE single-visit slot/day request (BE-2). The
     * {@value #MAX_TOTAL_DURATION_MINUTES}-min total-duration ceiling already caps a realistic chain far
     * below this, so this is the belt-and-braces size guard against an oversized {@code serviceId} list
     * (each id costs a master-service lookup). Mirrored by {@code @Size(max = …)} at the controller boundary.
     */
    public static final int MAX_SERVICES_PER_VISIT = 10;

    /**
     * Maximum span (in days BETWEEN the endpoints, so 63 inclusive dates) of the {@code serviceId}-PRESENT
     * mode of {@code GET /masters/{masterId}/working-days} — see {@link #getBookableWorkingDays}.
     * Deliberately far tighter than {@code ScheduleDateMath}'s 366-day read window, which still governs the
     * {@code serviceId}-ABSENT (schedule-shape) mode — that contract is unchanged.
     */
    private static final long MAX_BOOKABLE_SPAN_DAYS = 62L;

    /** First booking-load window of the single-master horizon walk; each further chunk doubles. */
    private static final long FIRST_BOOKING_CHUNK_DAYS = 31;

    private final BookingRepository bookingRepository;
    private final MasterServiceRepository masterServiceRepository;
    private final MasterScheduleService masterScheduleService;
    private final ScheduleDateMath dateMath;
    private final TimeSlotCalculator timeSlotCalculator;
    private final MasterCachePrefixEvictor cacheEvictor;
    private final Clock kyivClock;
    /** Source of THE booking horizon ({@code app.booking.max-days-ahead}). */
    private final BookingSmsProperties bookingProperties;
    private final MasterTimeBlockRepository timeBlockRepository;

    public SlotCalculationService(
            BookingRepository bookingRepository,
            MasterServiceRepository masterServiceRepository,
            MasterScheduleService masterScheduleService,
            ScheduleDateMath dateMath,
            TimeSlotCalculator timeSlotCalculator,
            MasterCachePrefixEvictor cacheEvictor,
            Clock clock,
            BookingSmsProperties bookingProperties,
            MasterTimeBlockRepository timeBlockRepository) {
        this.bookingProperties = bookingProperties;
        this.timeBlockRepository = timeBlockRepository;
        this.bookingRepository = bookingRepository;
        this.masterServiceRepository = masterServiceRepository;
        this.masterScheduleService = masterScheduleService;
        this.dateMath = dateMath;
        this.timeSlotCalculator = timeSlotCalculator;
        this.cacheEvictor = cacheEvictor;
        this.kyivClock = clock.withZone(TimeZones.KYIV);
    }

    /**
     * <b>Legacy single-service slot list</b> — behind {@code GET /masters/{id}/slots?serviceId=…} for a
     * one-service request, and called directly by {@code GuestBookingService#availableSlots} and
     * {@code BookingService}'s on-schedule create check. Left byte-for-byte UNCHANGED: the same cache
     * ({@code available-slots}, key {@code {masterId, date, masterServiceId}}, {@code sync=true}) and the
     * same eviction (the by-master {@link #evictMasterAvailabilityCaches} sweep) it always had.
     *
     * <p>Delegates to the N-service core {@link #computeAvailableSlots} with a 1-element list; the summed
     * duration of a 1-element list is exactly that service's effective duration, so the output is identical
     * to the pre-BE-2 implementation.
     */
    @Transactional(readOnly = true)
    @Cacheable(value = SLOTS_CACHE, key = "{#masterId, #date, #masterServiceId}", sync = true)
    public List<AvailableSlotResponse> getAvailableSlots(UUID masterId, LocalDate date, UUID masterServiceId) {
        return computeAvailableSlots(masterId, date, List.of(masterServiceId), null);
    }

    /**
     * <b>Preloaded-assignment single-service slot list (Perf MEDIUM, 2026-08-11)</b> — same contract, same
     * cache and the SAME cache key as the three-arg overload above, plus the assignment the caller already
     * holds.
     *
     * <p><b>Why.</b> The two single-service CREATE paths — {@code BookingService#doCreateBooking} and
     * {@code GuestBookingService#createSingleServiceBooking} — resolve the assignment with
     * {@code findByMasterIdAndIdWithGraph} before they reach the schedule-fit gate, and the gate's
     * availability read then issued the IDENTICAL finder a second time through
     * {@link #loadBookableAssignments}. Same persistence context, same instance — a pure SQL round trip for
     * nothing, paid on every create that misses the {@code available-slots} cache.
     *
     * <p><b>Exactly the {@code hasBookableFutureSlot(…, preloaded, …)} pattern</b>
     * ({@link #hasBookableFutureSlot(UUID, UUID, MasterServiceAssignment, LocalDate, LocalDate)}):
     * {@code preloaded} is deliberately NOT part of the cache key, so this overload and the three-arg one
     * share one cache entry per {@code (masterId, date, masterServiceId)} and a create can be served from
     * (and can populate) the very entry {@code GET /masters/{id}/slots} produced.
     *
     * <p><b>Caller contract: a MANAGED instance loaded in THIS transaction.</b> {@link #matchesRequest}
     * verifies IDENTITY only — assignment id, owning master, {@code isActive}. It does NOT compare
     * {@code durationOverrideMinutes}, {@code serviceDefinition.baseDurationMinutes} or
     * {@code serviceDefinition.bufferMinutesAfter} — precisely the three fields {@link #effectiveDuration}
     * reads to size every slot. A verified {@code preloaded} is therefore trusted for its DURATION, not
     * merely for its identity: passing "any assignment with the right id" is NOT safe.
     *
     * <p><b>Why it is nonetheless safe today.</b> All four producers load through
     * {@code MasterServiceRepository#findByMasterIdAndIdWithGraph} inside the SAME {@code @Transactional} as
     * the guard that calls this — {@code BookingService#doCreateBooking} ({@code BookingService}:1827 →
     * :1896) and {@code GuestBookingService#createSingleServiceBooking} ({@code GuestBookingService}:214 →
     * :228) for this overload; {@code AppointmentService#doCreateAppointment} and
     * {@code GuestBookingService#createGuestVisit} through the shared {@code VisitPlanner#planChainedItems}
     * ({@code VisitPlanner}:73) for the list overload below. No caller mutates duration or buffer, and the
     * {@link #loadBookableAssignments} fallback re-queries the SAME persistence context, so Hibernate returns
     * the identical managed instance — the fallback is not one bit fresher. In-transaction divergence is
     * impossible, so nothing wrong can be computed and nothing wrong can be cached.
     *
     * <p><b>The sharp edge, for whoever adds the fifth caller.</b> {@code preloaded} is NOT part of the cache
     * key (deliberately — see above). A caller handing in a DETACHED or SYNTHETIC assignment that merely
     * carries the right id, master and active flag would satisfy {@link #matchesRequest}, size the slot list
     * from ITS stale duration, and have that list CACHED and served to every other caller under a key that
     * never mentions it. Pass a managed instance loaded in this transaction, or pass {@code null}. Two
     * bounding notes so this reads precisely rather than alarmingly: the multi-service {@code preloaded}
     * overload is NOT {@code @Cacheable}, so this cache exposure is single-service only; and the key's
     * silence about duration is pre-existing on the three-arg overload above, which has always keyed on
     * {@code masterServiceId} alone.
     */
    @Transactional(readOnly = true)
    @Cacheable(value = SLOTS_CACHE, key = "{#masterId, #date, #masterServiceId}", sync = true)
    public List<AvailableSlotResponse> getAvailableSlots(
            UUID masterId, LocalDate date, UUID masterServiceId, MasterServiceAssignment preloaded) {
        return computeAvailableSlots(masterId, date, List.of(masterServiceId),
                preloaded != null ? List.of(preloaded) : null);
    }

    /**
     * <b>Multi-service single-visit slot list (BE-2).</b> Sizes each candidate slot to the SUM of the
     * ordered {@code masterServiceIds}' effective durations — one contiguous back-to-back block performed
     * by a single master — and otherwise reuses the exact free-range subtraction the single-service path
     * uses (only the duration handed to {@link TimeSlotCalculator} changes).
     *
     * <p><b>D4 buffer policy.</b> Each service's own {@code bufferMinutesAfter} is applied after it —
     * between chained services and at the tail — because {@link #effectiveDuration} already folds a
     * service's buffer into its effective length, so summing the effective durations yields exactly
     * {@code Σ (duration_i + buffer_i)}. The server always sums server-side from the resolved assignments;
     * a client-supplied duration is never trusted.
     *
     * <p><b>Cap.</b> The summed duration is bounded by the same {@value #MAX_TOTAL_DURATION_MINUTES}-min
     * ceiling the single-service path enforces (via {@link #validatedTotalDuration}); an over-long chain
     * fails with the same {@link BusinessException}, never a silent truncation.
     *
     * <p><b>Not cached.</b> For {@code N=1} the controller routes to the cached single-arg overload above
     * (identical legacy key). The {@code N&gt;1} slot list stays uncached; its original reason (booking
     * writes evicted {@code available-slots} only per single-UUID key) is OBSOLETE — every booking and
     * schedule write now sweeps {@code available-slots} by master prefix
     * ({@link #evictMasterAvailabilityCaches}), which would cover a {@code {#masterId, #date, #ids}} key too.
     * It is simply not needed yet: this route is per-date (one day's walk per call), unlike the calendar
     * projection {@link #getBookableWorkingDays(UUID, LocalDate, LocalDate, List)}, which IS cached
     * (phase 387 audit) because each miss walks a whole window.
     */
    @Transactional(readOnly = true)
    public List<AvailableSlotResponse> getAvailableSlots(
            UUID masterId, LocalDate date, List<UUID> masterServiceIds) {
        assertServiceIds(masterServiceIds);
        return computeAvailableSlots(masterId, date, masterServiceIds, null);
    }

    /**
     * <b>Preloaded-assignment multi-service slot list (Perf MEDIUM, 2026-08-11)</b> — the N-service twin of
     * {@link #getAvailableSlots(UUID, LocalDate, UUID, MasterServiceAssignment)}, for the two visit CREATE
     * paths ({@code AppointmentService#doCreateAppointment} and {@code GuestBookingService#createGuestVisit})
     * whose shared {@code VisitPlanner#planChainedItems} has already run {@code findByMasterIdAndIdWithGraph}
     * once per chained service. Without this the gate re-ran that finder N more times, so a 4-service
     * {@code POST /appointments} issued 8 assignment queries where 4 suffice (bounded by
     * {@value #MAX_SERVICES_PER_VISIT}, so never an unbounded N+1 — just avoidable on every create).
     *
     * <p>{@code preloaded} must be PARALLEL to {@code masterServiceIds} (same size, same order) and — like
     * its single-service twin — must be MANAGED instances loaded in THIS transaction. {@link #matchesRequest}
     * verifies id / master / active element-wise and NOT the duration or buffer fields
     * {@link #effectiveDuration} sums, so a verified list is trusted for its Σ duration; see the
     * single-service overload's Javadoc for the full invariant and why it holds. The only producer is
     * {@code VisitPlanner#planChainedItems} ({@code VisitPlanner}:73), on behalf of
     * {@code AppointmentService#doCreateAppointment} and {@code GuestBookingService#createGuestVisit}, both
     * inside the create transaction. This overload is UNCACHED (same reason the three-arg list overload is —
     * see its Javadoc), so a bad {@code preloaded} here could only corrupt the one response, never a cache
     * entry other callers are served from.
     */
    @Transactional(readOnly = true)
    public List<AvailableSlotResponse> getAvailableSlots(
            UUID masterId, LocalDate date, List<UUID> masterServiceIds,
            List<MasterServiceAssignment> preloaded) {
        assertServiceIds(masterServiceIds);
        return computeAvailableSlots(masterId, date, masterServiceIds, preloaded);
    }

    /**
     * <b>STAFF create-path slot list (Phase 22.2)</b> — the same single-service list as
     * {@link #getAvailableSlots(UUID, LocalDate, UUID, MasterServiceAssignment)} with ONE difference:
     * the lead-time floor is {@link Duration#ZERO} instead of {@link BookingWindow#minLead()}, so a
     * slot starting at or after "now" is offered rather than one starting at or after "now + 15 min".
     *
     * <p><b>Why it must exist.</b> The staff create path proves schedule-fit exactly the way every
     * other create path does — by requiring {@code startsAt} to MATCH a slot this service generates
     * ({@link BookingSlotAvailabilityGuard}). The STAFF lead-time rule is "now is allowed, the past
     * is not" ({@code BookingStartsAtValidator#validateStaff}), so with the 15-minute floor still
     * baked into the generator a walk-in happening now would pass the lead-time check and then be
     * rejected by the schedule-fit check for a reason that has nothing to do with the schedule.
     * The two floors move together or the path contradicts itself — the exact class of bug
     * {@link BookingWindow} was created to prevent.
     *
     * <p><b>Deliberately NOT {@code @Cacheable}.</b> A different floor is a different answer, and the
     * {@code available-slots} key ({@code masterId, date, masterServiceId}) does not mention the
     * floor. Sharing that key would let one staff read populate the entry every client-facing
     * {@code GET /masters/{id}/slots} is served from, offering self-service clients slots inside the
     * 15-minute window they are then rejected for booking. Staff creates are rare (a human typing a
     * form) so the uncached read costs nothing worth the risk. Same reasoning as the multi-service
     * overloads above, for a different reason.
     *
     * <p>{@code preloaded} carries the caller's already-JOIN-FETCHed assignment exactly as the cached
     * overload does; the same "managed instance loaded in THIS transaction" contract applies, and
     * since this method caches nothing, a bad one could only corrupt its own response.
     *
     * <h2>CONTRACT — <b>never wire this into a client-facing controller</b> (security LOW, 2026-08-18)</h2>
     * This is a {@code public} method on an injectable {@code @Service} (it must be public for the
     * {@code @Transactional} proxy to apply — package-private would silently disable it), so nothing
     * in the type system stops a future {@code @RestController} from {@code @Autowired}-ing
     * {@code SlotCalculationService} and returning this list. Doing so would offer <b>self-service
     * clients slots inside the 15-minute lead-time window they are then 400'd for booking</b> — the
     * exact "the API offers what it will not accept" defect {@link BookingWindow} exists to prevent.
     *
     * <p>Permitted callers: the STAFF create path's schedule-fit gate
     * ({@link #isStaffSlotAvailable}, which is what {@link BookingSlotAvailabilityGuard} actually
     * uses), the equivalence assertions that prove the two agree, and — when Phase 22.4/22.5 ships
     * one — a staff-only endpoint behind
     * {@code hasAnyRole('SALON_OWNER','SALON_ADMIN','INDEPENDENT_MASTER')} plus
     * {@code @authz.canBookForMaster}. Never {@code permitAll}, never a CLIENT-reachable route.
     * {@code SlotCalculationServiceTest#should_haveNoControllerCaller_when_scanningForGetStaffAvailableSlots}
     * enforces the negative half of that by scanning the source tree.
     */
    @Transactional(readOnly = true)
    public List<AvailableSlotResponse> getStaffAvailableSlots(
            UUID masterId, LocalDate date, UUID masterServiceId, MasterServiceAssignment preloaded) {
        return computeAvailableSlots(masterId, date, List.of(masterServiceId),
                preloaded != null ? List.of(preloaded) : null, Duration.ZERO);
    }

    /**
     * <b>STAFF chained-visit slot list (Phase 22.10)</b> — the N-service twin of
     * {@link #getStaffAvailableSlots(UUID, LocalDate, UUID, MasterServiceAssignment)}, sized to the Σ of
     * the ordered assignments' effective durations exactly as {@link #getAvailableSlots(UUID, LocalDate,
     * List, List)} is for the client floor. Delegates to the SAME {@link #computeAvailableSlots(UUID,
     * LocalDate, List, List, Duration)} core at {@link Duration#ZERO}, so it can never disagree with the
     * single-service staff list about anything but list size.
     *
     * <p><b>Not the create-path gate.</b> The create path's schedule-fit check is
     * {@link #isStaffVisitSlotAvailable}, which answers the same question as a boolean without
     * materialising this list — see that method's Javadoc for why. This method's only current caller is
     * {@code BookingAvailabilityAgreementIT} case 20 (the equivalence pin the single-service list is
     * exempted for in the same way — see the CONTRACT note below), and, like the single-service overload
     * it mirrors, it is deliberately shaped to also serve a future staff-only chained-slots endpoint.
     *
     * <h2>CONTRACT — <b>never wire this into a client-facing controller</b> (security LOW, 2026-08-18)</h2>
     * Same reasoning and same enforcement as {@link #getStaffAvailableSlots(UUID, LocalDate, UUID,
     * MasterServiceAssignment)}: a {@code Duration.ZERO} floor offered on a client-reachable route would
     * let self-service clients see slots inside the 15-minute window they are then 409'd for booking.
     * {@code SlotCalculationServiceTest#should_haveNoControllerCaller_when_scanningForGetStaffAvailableSlots}
     * also scans for this method's name.
     */
    @Transactional(readOnly = true)
    public List<AvailableSlotResponse> getStaffAvailableSlots(
            UUID masterId, LocalDate date, List<UUID> masterServiceIds,
            List<MasterServiceAssignment> preloaded) {
        assertServiceIds(masterServiceIds);
        return computeAvailableSlots(masterId, date, masterServiceIds, preloaded, Duration.ZERO);
    }

    /**
     * <b>STAFF schedule-fit EXISTENCE check (perf LOW, 2026-08-18)</b> — "is {@code startsAt} one of
     * the slots {@link #getStaffAvailableSlots} would offer for this master + service on this date?",
     * answered without materialising that list.
     *
     * <p><b>Identical verdict, by construction.</b> It runs the same prologue
     * ({@link #resolveDayAvailability}: date-range guards, assignment resolution and its 404s,
     * {@link MasterBookability} gate, summed duration, effective-day resolution, occupancy load) and
     * the same {@link TimeSlotCalculator} walk at the same {@link Duration#ZERO} floor; the only
     * difference is that the start-instant comparison happens INSIDE the per-interval loop
     * ({@link #dayFreeRangesContainStart}) instead of over a fully-built list, so it returns as soon
     * as a work interval contains the start and never allocates an {@link AvailableSlotResponse} at
     * all. The comparison is on the {@link java.time.Instant}, exactly as
     * {@code BookingSlotAvailabilityGuard}'s {@link OffsetDateTime#isEqual} membership test was — the
     * caller's offset/zone representation is irrelevant to both.
     *
     * <p><b>The exit is BETWEEN intervals, never within one.</b> Each interval is still handed to
     * {@link TimeSlotCalculator#calculateAvailableSlots}, which walks that interval's whole grid and
     * materialises every accepted {@code TimeRange} before this method scans it — so what is saved is
     * the {@link AvailableSlotResponse} mapping plus the intervals after the matching one, not the
     * per-interval candidate walk. A genuine within-interval exit would need a target-start variant of
     * {@code TimeSlotCalculator}'s walk, and leaving that class untouched is the deliberate
     * correctness-first trade: it is the single grid oracle the CLIENT paths are proved against, and
     * forking its walk to shave allocations on the staff create path would put the two at risk of
     * disagreeing about which starts exist.
     *
     * <p><b>Why it is worth having.</b> The client create path amortises its whole-day slot list
     * through the {@code available-slots} cache, so building it once serves many requests. The staff
     * list is deliberately uncached (a different lead-time floor under the same key would poison the
     * client-facing entry — see {@link #getStaffAvailableSlots}), so the staff create path paid for a
     * whole day's {@code AvailableSlotResponse} objects plus two {@code ZonedDateTime}s each, on
     * every single create, purely to answer a boolean, with zero reuse. ({@link #SLOT_STEP} is 30
     * minutes and a day's work intervals are disjoint, so a Kyiv day holds at most 48 grid positions
     * in total; a realistic 9-12h working day yields 17-24.)
     *
     * <p>{@code preloaded} follows the same "managed instance loaded in THIS transaction" contract as
     * every other {@code preloaded} overload. This method caches nothing.
     *
     * @return {@code true} iff a generated staff slot starts at exactly {@code startsAt}
     */
    @Transactional(readOnly = true)
    public boolean isStaffSlotAvailable(
            UUID masterId, LocalDate date, UUID masterServiceId, MasterServiceAssignment preloaded,
            OffsetDateTime startsAt) {
        return containsStaffStart(masterId, date, List.of(masterServiceId),
                preloaded != null ? List.of(preloaded) : null, startsAt);
    }

    /**
     * <b>STAFF chained-visit schedule-fit EXISTENCE check (Phase 22.10)</b> — the whole-chain twin of
     * {@link #isStaffSlotAvailable}, asking whether {@code startsAt} matches a slot of the ordered
     * {@code masterServiceIds}' chained block (Σ of their effective durations), evaluated at the STAFF
     * lead-time floor, without materialising {@link #getStaffAvailableSlots(UUID, LocalDate, List,
     * List)}'s list.
     *
     * <p><b>Whole-chain, never N per-item checks — this is load-bearing, not a style preference.</b>
     * {@code VisitPlanner} chains item <i>i</i> to begin where item <i>i-1</i> ends, so items 2..N sit at
     * arbitrary, generally off-grid offsets by construction. Asking this method (or
     * {@link #isStaffSlotAvailable}) about item 2's own start would return {@code false} for a
     * perfectly legal visit. The correct — and only — question is whether the visit's FIRST start
     * matches a slot of the chain's whole block, exactly as {@link #getAvailableSlots(UUID, LocalDate,
     * List, List)} already asks at the client floor. Pinning the first start pins the whole block
     * because the items are contiguous by construction at create time. A per-item check would also
     * wrongly ACCEPT a chain whose first service fits alone but whose Σ duration overruns the master's
     * working window — the exact case {@code BookingSlotAvailabilityGuardTest} and
     * {@code BookingAvailabilityAgreementIT} case 20 pin RED against.
     *
     * <p><b>Shares the identical boolean core as {@link #isStaffSlotAvailable}</b>
     * ({@link #containsStaffStart}) — the single-service method wraps its one id/assignment in a
     * singleton list and calls the same private core this method calls directly, mirroring exactly how
     * {@link #getAvailableSlots(UUID, LocalDate, UUID, MasterServiceAssignment)} and
     * {@link #getAvailableSlots(UUID, LocalDate, List, List)} both delegate to the shared
     * {@link #computeAvailableSlots(UUID, LocalDate, List, List, Duration)} core. So the two staff
     * existence checks can never disagree on anything but list size, exactly as the materialising pair
     * cannot — pinned by {@code BookingAvailabilityAgreementIT} case 20 (chained counterpart of case 19).
     *
     * @param preloaded the PARALLEL assignment list {@code VisitPlanner#planChainedItems} already
     *                  resolved (same size, same order as {@code masterServiceIds}) — same "managed
     *                  instance loaded in THIS transaction" contract as every other {@code preloaded}
     *                  parameter in this class
     * @return {@code true} iff a generated staff slot for the whole chain starts at exactly
     *         {@code startsAt}
     */
    @Transactional(readOnly = true)
    public boolean isStaffVisitSlotAvailable(
            UUID masterId, LocalDate date, List<UUID> masterServiceIds,
            List<MasterServiceAssignment> preloaded, OffsetDateTime startsAt) {
        assertServiceIds(masterServiceIds);
        return containsStaffStart(masterId, date, masterServiceIds, preloaded, startsAt);
    }

    /**
     * Shared boolean core behind both STAFF existence checks — {@link #isStaffSlotAvailable} (single
     * service, wraps its id/assignment in a singleton list) and {@link #isStaffVisitSlotAvailable}
     * (whole chain, calls this directly). Mirrors exactly how {@link #computeAvailableSlots(UUID,
     * LocalDate, List, List, Duration)} is the one materialising core both list-arity entry points of
     * {@link #getAvailableSlots(UUID, LocalDate, List, List)} delegate to.
     */
    private boolean containsStaffStart(
            UUID masterId, LocalDate date, List<UUID> masterServiceIds,
            List<MasterServiceAssignment> preloaded, OffsetDateTime startsAt) {
        return resolveDayAvailability(masterId, date, masterServiceIds, preloaded)
                .map(day -> dayFreeRangesContainStart(
                        date, day.effective(), day.totalDuration(), day.occupied(),
                        // STAFF floor: minimum lead 0, so the cutoff IS the request's single `now`.
                        day.now(), startsAt.toInstant()))
                .orElse(false);
    }

    /**
     * Shared slot-list core for both the single-service and multi-service entry points, at the
     * standard {@link BookingWindow#minLead()} lead-time floor — every read path and every create
     * path except STAFF.
     *
     * <p>{@code preloaded} is the caller's already-resolved assignment list ({@code null} on every read
     * path) — see {@link #resolveAssignments}.
     */
    private List<AvailableSlotResponse> computeAvailableSlots(
            UUID masterId, LocalDate date, List<UUID> masterServiceIds,
            List<MasterServiceAssignment> preloaded) {
        return computeAvailableSlots(masterId, date, masterServiceIds, preloaded, BookingWindow.minLead());
    }

    /**
     * Shared slot-list core. Identical to the pre-BE-2 single-service body except that the block
     * length is the SUM of the ordered assignments' effective durations
     * ({@link #validatedTotalDuration}) rather than one service's.
     *
     * <p>{@code minLead} is the lead-time floor applied to every generated candidate:
     * {@link BookingWindow#minLead()} for every caller except the STAFF create path, which passes
     * {@link Duration#ZERO} (see {@link #getStaffAvailableSlots}). It is the ONLY parameter that can
     * change the verdict between those two entry points — the effective-day resolution, the master
     * bookability gate, the duration arithmetic and the occupancy subtraction are all shared
     * verbatim, so the staff list can never disagree with the client list about anything other than
     * the floor.
     */
    private List<AvailableSlotResponse> computeAvailableSlots(
            UUID masterId, LocalDate date, List<UUID> masterServiceIds,
            List<MasterServiceAssignment> preloaded, Duration minLead) {
        return resolveDayAvailability(masterId, date, masterServiceIds, preloaded)
                .map(day -> computeDayFreeRanges(
                        date, day.effective(), day.totalDuration(), day.occupied(),
                        day.now().plus(minLead))
                        .stream()
                        .map(r -> new AvailableSlotResponse(
                                r.start().atZone(TimeZones.KYIV),
                                r.end().atZone(TimeZones.KYIV)))
                        .toList())
                .orElseGet(List::of);
    }

    /**
     * Everything a day's slot answer needs before the {@link TimeSlotCalculator} walk itself: the
     * request's single {@code now}, the summed effective duration, the resolved effective day and
     * that day's CONFIRMED occupancy.
     *
     * <p><b>Extracted, not rewritten (perf LOW, 2026-08-18).</b> This is the former prologue of
     * {@link #computeAvailableSlots}, moved verbatim so that the materialising slot list
     * ({@link #computeAvailableSlots}) and the STAFF existence check
     * ({@link #isStaffSlotAvailable}) share ONE implementation of every guard, every 404 and every
     * load. The two therefore cannot drift on WHICH requests are valid, only on what they do with the
     * free ranges afterwards.
     *
     * @return empty when the day yields no slots for a non-error reason — an unbookable master or a
     *         day with no work intervals. Genuine input errors still throw from here exactly as they
     *         did before (past/too-far date → 400; unknown, foreign or inactive assignment → 404).
     */
    private Optional<DayAvailability> resolveDayAvailability(
            UUID masterId, LocalDate date, List<UUID> masterServiceIds,
            List<MasterServiceAssignment> preloaded) {
        // Step 1: date range validation — cheapest guard, no DB.
        // ONE clock read for the whole request (Perf LOW-2): `today`, the horizon and the bookable cutoff
        // are all derived from the same Instant, so no two checks can straddle a clock tick.
        Instant now = kyivClock.instant();
        LocalDate today = LocalDate.ofInstant(now, TimeZones.KYIV);
        if (date.isBefore(today)) {
            throw new BusinessException("date is in the past");
        }
        if (date.isAfter(today.plusDays(bookingProperties.getMaxDaysAhead()))) {
            throw new BusinessException("date too far ahead");
        }

        // Step 2: load each master service in order — validated first to close the working-hours oracle.
        // Shared with getBookableWorkingDays, so an unknown / foreign / inactive service answers identically
        // on the slot endpoint and on the availability-aware working-days endpoint.
        //
        // A CREATE path hands its already-JOIN-FETCHed assignments in via `preloaded` (Perf MEDIUM,
        // 2026-08-11) and skips the reload entirely — see #resolveAssignments.
        List<MasterServiceAssignment> assignments =
                resolveAssignments(masterId, masterServiceIds, preloaded);

        // Guard: master must be BOOKABLE to expose any slots. All chained assignments share the same
        // master (they are loaded master-scoped), so the first one's master carries the liveness flag.
        // MasterService#deactivateMaster sets masters.is_active = false
        // but leaves master_services rows intact — check the master entity itself here.
        //
        // The salon term (MasterBookability, 2026-08 re-audit LOW) stops a closed salon's master from
        // listing slots the create path would then reject: an empty list beats a live CTA that 404s on
        // tap.
        //
        // For the CREATE paths this guard is only that dead-CTA fix — they re-check MasterBookability
        // themselves. For the two RESCHEDULE routes it IS the security boundary, and the only one:
        // BookingService#rescheduleBooking and AppointmentTransitionService#rescheduleAppointmentItem
        // both authorize a start time by requiring it to MATCH a slot this
        // method returns, and never call MasterBookability directly. Returning an empty list here is
        // what stops a client moving a live booking onto a master whose salon has since closed —
        // so do NOT weaken or relocate this check without giving those three their own guard
        // (MasterBookability's javadoc, "Derivative enforcers").
        //
        // Free: findByMasterIdAndIdWithGraph LEFT JOIN FETCHes salon.
        if (!MasterBookability.isBookable(assignments.get(0).getMaster())) {
            return Optional.empty();
        }

        // Steps 3+4: summed effective duration (override beats base, plus each service's own buffer) with
        // the upper-bound guard.
        Duration totalDuration = validatedTotalDuration(assignments);

        // Slot calculation is master-type agnostic: the effective-availability resolver
        // (weekly templates + per-date overrides) and bookings are keyed by master_id alone.
        // A SALON_OWNER master with a weekly template and an active master_services row is
        // bookable identically to any other master type. Master liveness (masters.is_active)
        // is checked above before reaching this point — do not remove that guard.

        // Step 5: resolve the effective availability for this date via the Phase 15.4 resolver.
        // This replaces the legacy single-WorkingHours window + schedule-exception closure check with
        // the unified model: multi-interval days, validity windows, custom-hours overrides, and
        // day-offs. NO_SCHEDULE (gap) or OVERRIDE_DAY_OFF resolve to empty intervals — no slots.
        //
        // Phase 15.8/15.9 EXPLICIT_TIMES days are answered from their DECLARED times, never from the
        // derived [min..max] window the resolver also projects — see #declaredTimesOf / the
        // TimeSlotCalculator#calculateDeclaredSlots Javadoc for the bug that motivated this.
        //
        // Phase 562: the day read here is the MERGED one (base ∪ extra hours, SCH-46) — a date with only extra
        // hours yields slots, and a mixed day (windows + declared times) offers both parts' starts.
        EffectiveDayResponse effective = masterScheduleService.resolveEffectiveDay(masterId, date);
        List<WorkIntervalDto> intervals = windowsOf(effective);
        if (!hasAvailability(effective)) {
            return Optional.empty();
        }

        // Step 6: compute the booking-query window in OffsetDateTime.
        // The lower bound is the date's start of day; the upper bound normally is date+1 00:00.
        // crossesMidnight is ALWAYS false for persisted intervals: the model enforces endTime > startTime
        // at four layers (WorkIntervalDto.isOrdered, MasterScheduleService validation, chk_interval_order,
        // chk_exc_interval_order), so a resolved interval can never satisfy endTime <= startTime. A night
        // shift is two single-calendar-day rows on two adjacent ISO weekdays, each subtracted on its own
        // date query — never one wrapping interval. This widen GUARDS AN UNREACHABLE MODEL STATE: were a
        // cross-midnight interval ever to slip through, its post-midnight slots (and the bookings on them)
        // would run into the next calendar day, and a flat [date 00:00, date+1 00:00) window would never
        // load a post-midnight booking (the native finder filters starts_at < windowEnd) → double-book.
        // It stays defensive and cheap (one extra day only on a state that cannot occur); the normal path
        // keeps the tight single-day window (Anti-Bug §E narrow window).
        //
        // NOT evaluated for an EXPLICIT_TIMES day: its single projected "interval" is the DERIVED
        // display window, which is legitimately degenerate (start == end) when the day declares exactly
        // one time — that would trip the ordering probe below and widen the booking query by a whole
        // extra day for nothing. Declared candidates are day-bounded (they must end by this date's Kyiv
        // midnight — see TimeSlotCalculator#calculateDeclaredSlots), so the tight single-day window is
        // always sufficient for them.
        OffsetDateTime dayStart = date.atStartOfDay(TimeZones.KYIV).toOffsetDateTime();
        boolean crossesMidnight = intervals.stream()
                .anyMatch(iv -> !iv.endTime().isAfter(iv.startTime()));
        LocalDate windowEndDate = crossesMidnight ? date.plusDays(2) : date.plusDays(1);
        OffsetDateTime dayEnd = windowEndDate.atStartOfDay(TimeZones.KYIV).toOffsetDateTime();

        // Step 7: load existing bookings that overlap the day window (CONFIRMED only).
        // Loaded once for the whole day and subtracted from every interval below.
        //
        // Two-column projection, never managed entities (Perf MEDIUM, 2026-08-11) — the same
        // findActiveTimeRangesByMasterInRange the whole-window loader (#loadOccupiedByDay) already uses,
        // with a byte-identical predicate and the same idx_bookings_master_slot_overlap index. This body
        // used to call findOverlappingByMaster (SELECT *), which was harmless while it ran only inside
        // read-only slot reads — but since the schedule-fit gate put this read on all four CREATE paths,
        // every one of those 20+-column managed Bookings (guest PII and cancel tokens included) joined the
        // create transaction's persistence context and got dirty-checked at flush. A master with 15
        // bookings that day added 15 managed entities to every create's flush for two getters.
        List<TimeRange> occupied = new ArrayList<>(bookingRepository
                .findActiveTimeRangesByMasterInRange(masterId, dayStart, dayEnd)
                .stream()
                .map(b -> new TimeRange(b.startsAt().toInstant(), b.endsAt().toInstant()))
                .toList());
        // Phase 611 (SCH-70): a master calendar note is a second source of busy intervals — merged here, where the
        // bookings are gathered, so every caller (public/guest/salon link, free hours, staff walk-in, reschedule)
        // picks it up with no second slot path. Unclipped, like the bookings above: the calculator does instant math.
        timeBlockRepository.findRangesOverlapping(masterId, dayStart.toInstant(), dayEnd.toInstant())
                .forEach(t -> occupied.add(new TimeRange(t.startsAt(), t.endsAt())));

        // Step 8 belongs to the CALLER: it generates candidate slots per resolved interval and unions
        // the results (shared with the free-slot bookability gate — see computeDayFreeRanges). Calling
        // TimeSlotCalculator once per interval is the multi-interval generalization of the legacy
        // single-window call — gaps between intervals (lunch breaks) naturally yield no slots. The
        // cutoff is derived from the SAME `now` the range guard above used (Perf LOW-2), never re-read
        // per interval — which is why `now` is carried out of here rather than re-sampled downstream.
        //
        // The caller's `minLead` is BookingWindow.minLead() for every path but the STAFF create path,
        // which uses Duration.ZERO — so `now.plus(minLead)` is byte-for-byte
        // BookingWindow.bookableCutoff(now) on every pre-22.2 path. See #getStaffAvailableSlots.
        return Optional.of(new DayAvailability(effective, totalDuration, occupied, now));
    }

    /**
     * The resolved, pre-walk state of ONE master-day-service(s) availability request — see
     * {@link #resolveDayAvailability}. {@code now} is the request's single clock read (Perf LOW-2),
     * carried so the caller derives its cutoff from the same instant the range guards used.
     */
    private record DayAvailability(
            EffectiveDayResponse effective, Duration totalDuration, List<TimeRange> occupied,
            Instant now) {
    }

    // ── Availability-aware calendar day-gating (booking-contract fix) ────────────────────────

    /**
     * Per-date <b>bookability</b> projection for {@code [from, to]} — the {@code serviceId}-aware mode of
     * {@code GET /masters/{masterId}/working-days}. A date is {@code working = true} iff the client could
     * actually complete a booking on it: the master's resolved schedule for that date leaves a free range
     * (after CONFIRMED bookings are subtracted) long enough for the service's effective duration,
     * starting at or after {@link #bookableCutoff()} and within the booking horizon.
     *
     * <p><b>Why this exists.</b> {@code MasterScheduleService#getClientWorkingDays} — the no-{@code
     * serviceId} mode of the same endpoint — answers a pure SCHEDULE-SHAPE question
     * ({@link EffectiveDayResponse#isWorkingDay()}: does the date carry template/override content?). It
     * never sees the service duration, never subtracts bookings, and applies no lead-time cutoff. The
     * mobile calendar gated day selection on it, so TODAY (already past the cutoff) and fully-booked
     * future days rendered as selectable, and the slot screen then showed "no free time". This method is
     * the availability-aware answer the client calendar needs; the master's own schedule UI keeps calling
     * the schedule-shape mode, unchanged.
     *
     * <p><b>One code path, one cutoff (the whole point).</b> This does NOT re-implement any rule. It walks
     * the very same {@link MasterScheduleService#resolveEffectiveRange} projection, and asks
     * {@link #isDayBookable} — the exact per-day predicate {@link #hasFreeFutureSlot} uses — which in turn
     * calls {@link #computeDayFreeRanges} (the same {@link TimeSlotCalculator} subtraction
     * {@link #getAvailableSlots} materializes) and compares against the same {@link #bookableCutoff()}
     * (itself {@link BookingWindow#bookableCutoff(Clock)}, the floor
     * {@code BookingStartsAtValidator} enforces on create). So {@code working == true} for a date iff
     * {@code getAvailableSlots(masterId, date, masterServiceId)} is non-empty — the two cannot disagree.
     *
     * <p><b>N+1.</b> Bookings for the WHOLE window are loaded in ONE query and bucketed by Kyiv-civil date
     * ({@link #loadOccupiedByDay}), so a 31-day calendar month costs one booking query, not 31.
     *
     * <p><b>Horizon &amp; past dates.</b> Dates past {@code today + }{@code app.booking.max-days-ahead}
     * and dates before today report {@code working = false} rather than throwing: the caller may
     * legitimately request a window that straddles either edge (the mobile calendar renders whole months),
     * and a booking there would be rejected on create anyway. Both are answered by pure date comparison
     * BEFORE {@link #isDayBookable} runs (Perf HIGH-2) — a past date used to fall through to full slot
     * generation only to discover every candidate sits below the cutoff. TODAY itself is NOT short-circuited:
     * it can still be bookable later in the day.
     *
     * <p><b>Window cap (Perf HIGH-1 / security).</b> The span is capped at
     * {@value #MAX_BOOKABLE_SPAN_DAYS} days (a 400 beyond that) — see {@link #assertBookableSpan}. This is
     * the {@code serviceId}-PRESENT mode only; the {@code serviceId}-ABSENT schedule-shape mode keeps its
     * 366-day allowance untouched.
     *
     * <p><b>Errors.</b> Mirrors {@link #getAvailableSlots} exactly (shared
     * {@link #loadBookableAssignment}): an unknown, foreign OR inactive {@code masterServiceId} → 404,
     * indistinguishably (security LOW-1). An inactive MASTER is not an error — every day simply reports
     * {@code working = false}, mirroring the empty slot list.
     *
     * <p><b>Caching.</b> {@code master-bookable-days}, key {@code {#masterId, #from, #to,
     * #masterServiceId}} — {@code masterServiceId} is part of the key because two services with different
     * durations legitimately yield different day sets. 60 sec TTL, {@code sync = true} (hot client-calendar
     * key). Evicted by master prefix on every schedule write
     * ({@code MasterScheduleService#evictSlotsAfterCommit}) AND every booking write
     * ({@link #evictMasterAvailabilityCaches}) — a booking anywhere in the window can flip a day.
     */
    @Transactional(readOnly = true)
    @Cacheable(value = BOOKABLE_DAYS_CACHE,
            key = "{#masterId, #from, #to, #masterServiceId}", sync = true)
    public List<MasterWorkingDayResponse> getBookableWorkingDays(
            UUID masterId, LocalDate from, LocalDate to, UUID masterServiceId) {
        // Legacy single-service calendar day-gate — UNCHANGED cache key/eviction. Delegates to the
        // N-service core with a 1-element list (its summed duration is exactly this service's), so a
        // single-service request is byte-for-byte identical to before.
        return computeBookableWorkingDays(masterId, from, to, List.of(masterServiceId));
    }

    /**
     * <b>Multi-service single-visit calendar day-gate (BE-2).</b> The N-service counterpart of the
     * single-service {@link #getBookableWorkingDays(UUID, LocalDate, LocalDate, UUID)} — a date is bookable
     * iff the master's schedule leaves a free range fitting the SUM of the ordered services' effective
     * durations (D4 buffer policy, see {@link #getAvailableSlots(UUID, LocalDate, List)}), so the calendar
     * day-gate agrees with the multi-service slot list. Callers route {@code N=1} to the single-arg overload
     * above.
     *
     * <p><b>Cached (phase 387 audit, perf MEDIUM)</b> — {@code master-bookable-days}, key
     * {@code {#masterId, #from, #to, #masterServiceIds}}, {@code sync = true}: the public
     * {@code GET /book/{slug}/bookable-days} serves it to unauthenticated callers, and every miss walks up
     * to 61 dates. The reason it used to stay uncached (the multi-service SLOT list's note, "booking writes
     * evict only per single-UUID key") no longer holds: since the by-master sweep every booking write
     * ({@link #evictMasterAvailabilityCaches}) and every schedule write
     * ({@code MasterScheduleService#SCHEDULE_WRITE_CACHES}) drops EVERY {@code master-bookable-days} key
     * whose first element is the masterId ({@code MasterCachePrefixEvictor} matches
     * {@code keyParts.get(0)}), whatever follows it. {@code masterId} is first here for exactly that
     * reason. The ordered id list is part of the key (a {@link List} equals by elements in order), so it
     * can never collide with the single-service key, whose 4th element is a bare {@link UUID}. Key space
     * is bounded by the 2 000-entry cache cap; the public route also confines {@code from}/{@code to} to the
     * guest window and is per-IP throttled with a span-weighted charge.
     *
     * <p>The key holds a PRIVATE unmodifiable copy of {@code masterServiceIds} (phase 387 audit cycle 2,
     * perf INFO), never the caller's list: a stored key that aliased a mutable caller list could change its
     * {@code equals}/{@code hashCode} after insertion and become unreachable (or match the wrong request).
     * {@code ArrayList}+{@code unmodifiableList} rather than {@code List.copyOf} so a null element is
     * tolerated exactly as before (no new NPE at key generation); equality is still element-wise in order,
     * so hits/misses are unchanged.
     */
    @Transactional(readOnly = true)
    @Cacheable(value = BOOKABLE_DAYS_CACHE,
            key = "{#masterId, #from, #to, #masterServiceIds == null ? null"
                    + " : T(java.util.Collections).unmodifiableList(new java.util.ArrayList(#masterServiceIds))}",
            sync = true)
    public List<MasterWorkingDayResponse> getBookableWorkingDays(
            UUID masterId, LocalDate from, LocalDate to, List<UUID> masterServiceIds) {
        assertServiceIds(masterServiceIds);
        return computeBookableWorkingDays(masterId, from, to, masterServiceIds);
    }

    /**
     * Shared calendar day-gate core for both entry points. Identical to the pre-BE-2 single-service body
     * except the fitted block length is the summed effective duration of the ordered assignments.
     */
    private List<MasterWorkingDayResponse> computeBookableWorkingDays(
            UUID masterId, LocalDate from, LocalDate to, List<UUID> masterServiceIds) {

        // Range guards FIRST — pure in-memory arithmetic, zero DB (Perf LOW-1). A malformed or oversized
        // range now 400s without a round-trip, where it previously paid for loadBookableAssignment first.
        //
        // This does NOT reopen the working-hours oracle the original ordering guarded: assertExpandable /
        // assertBookableSpan look only at the two caller-supplied dates and the clock — they read nothing
        // about the master, the service, or the schedule, so their verdict is identical for a master that
        // exists and one that does not. The property that matters is preserved verbatim: the assignment is
        // still resolved BEFORE any SCHEDULE read (resolveEffectiveRange) or booking load, so an
        // unauthorized probe still learns nothing about a master's availability without a valid,
        // master-scoped masterServiceId.
        dateMath.assertExpandable(from, to);
        assertBookableSpan(from, to);

        List<MasterServiceAssignment> assignments = loadBookableAssignments(masterId, masterServiceIds);

        List<EffectiveDayResponse> days = masterScheduleService.resolveEffectiveRange(masterId, from, to);

        // Same MasterBookability gate as getAvailableSlots (2026-08 re-audit LOW) — a closed salon's
        // master reports every day non-working rather than advertising days whose slots cannot be booked.
        if (!MasterBookability.isBookable(assignments.get(0).getMaster())) {
            return days.stream()
                    .map(day -> new MasterWorkingDayResponse(day.date(), false))
                    .toList();
        }

        Duration totalDuration = validatedTotalDuration(assignments);
        Map<LocalDate, List<TimeRange>> occupiedByDay = loadOccupiedByDay(masterId, from, to);
        // ONE clock read for the whole projection (Perf LOW-2): today, the horizon and the cutoff all
        // derive from the same Instant, and that same cutoff is threaded down into TimeSlotCalculator so
        // the day verdict and the slot list cannot key off two different "now"s.
        Instant now = kyivClock.instant();
        Instant cutoff = BookingWindow.bookableCutoff(now);
        LocalDate today = LocalDate.ofInstant(now, TimeZones.KYIV);
        LocalDate horizonEnd = today.plusDays(bookingProperties.getMaxDaysAhead());

        return days.stream()
                .map(day -> new MasterWorkingDayResponse(
                        day.date(),
                        // Past-date fast path (Perf HIGH-2), evaluated before the slot walk: every
                        // candidate on a past date is below the cutoff by definition, so generating them
                        // was pure waste. TODAY is deliberately NOT excluded (isBefore, not isAfter-today).
                        !day.date().isBefore(today)
                                && !day.date().isAfter(horizonEnd)
                                && isDayBookable(day, totalDuration, occupiedByDay, cutoff)))
                .toList();
    }

    /**
     * Caps the {@code serviceId}-PRESENT calendar window at {@value #MAX_BOOKABLE_SPAN_DAYS} days between
     * endpoints (Perf HIGH-1 + security MEDIUM-1).
     *
     * <p>The {@code master-bookable-days} cache is keyed on the RAW client {@code from}/{@code to}. Under
     * the inherited 366-day allowance the valid key space was ~400 000 {@code (from, to)} pairs <em>per
     * (master, service)</em> against a 2 000-entry cache, and every forced miss costs 4 DB queries plus a
     * slot walk over the whole window — so an authenticated client rotating {@code from} by one day per
     * request could evict every legitimate entry and turn a cached read into a sustained DB amplifier.
     * Capping the span attacks the same root cause from the other side: it bounds the COST of a miss and
     * the SIZE of an entry (≤63 records instead of ≤366), which also bounds the cache's retained heap
     * (see {@code CacheConfig}). The per-IP throttle on this route ({@code AuthRateLimitFilter}) bounds the
     * RATE of misses; together the churn a single caller can force stays far below the cache's 60-second
     * TTL, so a hot legitimate entry survives.
     *
     * <p>62 days = two full calendar months. The mobile booking calendar pages month-by-month and never
     * needs more; a wider window is not a legitimate client shape.
     */
    private void assertBookableSpan(LocalDate from, LocalDate to) {
        if (ChronoUnit.DAYS.between(from, to) > MAX_BOOKABLE_SPAN_DAYS) {
            throw new BusinessException(
                    "Date range exceeds the maximum of " + (MAX_BOOKABLE_SPAN_DAYS + 1)
                            + " days when serviceId is supplied");
        }
    }

    // ── Free-slot bookability gate (Phase 23.x — CRITICAL catalogue/master-list fix) ─────────
    //
    // A performing master is "bookable" for a service iff there is ≥1 FREE FUTURE slot: an active
    // assignment on an active master, a usable schedule in the booking window, and a generated slot
    // whose start is ≥ now + MIN_MINUTES_AHEAD after existing CONFIRMED bookings are
    // subtracted. This is the SINGLE verdict shared by the salon catalogue
    // (ServiceCatalogService#getSalonServiceCatalog) and the booking master-list
    // (BookingMasterService#getBookableMasters), so the two can never diverge. The free-slot check
    // reuses the exact same effective-day resolver (MasterScheduleService) and TimeSlotCalculator
    // subtraction that getAvailableSlots uses, differing only in that it stops at the first free
    // future slot instead of materializing every slot.

    /**
     * True iff the {@code (masterId, masterServiceId)} assignment has at least one free future slot in
     * {@code [from, to]} — the per-master, per-service bookability verdict for the booking master-list.
     *
     * <p><b>Thin cached wrapper (Perf #4).</b> On a cache HIT the cached verdict is returned and the
     * method body never runs — the hot master-list path pays nothing. On a cache MISS the assignment is
     * resolved from {@code preloaded} when the caller already holds the JOIN-FETCHed entity
     * ({@code BookingMasterService#getBookableMasters}), avoiding a redundant
     * {@code findByMasterIdAndIdWithGraph} reload; only a caller with no entity (pass {@code null})
     * triggers the reload. {@code preloaded} is deliberately NOT part of the cache key
     * ({@code {#masterId, #masterServiceId, #from, #to}}), so two callers — one with, one without the
     * entity — share the same cached verdict.
     *
     * <p>An inactive/missing assignment or inactive master is not bookable → {@code false} (never an
     * exception): callers treat this as a pure eligibility predicate.
     *
     * <p>Cached in {@code master-service-bookable} (60s TTL, {@code sync=true}) mirroring
     * {@code master-usable-schedule}; evicted by master prefix from every schedule write
     * ({@code MasterScheduleService#evictSlotsAfterCommit}) and every booking write
     * ({@code BookingService}/{@code GuestBookingService}/{@code BookingCancellationService}) via
     * {@link #evictMasterAvailabilityCaches}.
     */
    @Transactional(readOnly = true)
    @Cacheable(value = BOOKABLE_CACHE, key = "{#masterId, #masterServiceId, #from, #to}", sync = true)
    public boolean hasBookableFutureSlot(UUID masterId, UUID masterServiceId,
                                         MasterServiceAssignment preloaded, LocalDate from, LocalDate to) {
        MasterServiceAssignment msa = preloaded != null
                ? preloaded
                : masterServiceRepository.findByMasterIdAndIdWithGraph(masterId, masterServiceId).orElse(null);
        return hasBookableFutureSlot(msa, from, to);
    }

    /**
     * Entity-taking core of the free-slot bookability verdict (Perf #4) — no cache, no reload. Shared by
     * the cached {@link #hasBookableFutureSlot(UUID, UUID, MasterServiceAssignment, LocalDate, LocalDate)}
     * wrapper (on a cache miss) and any caller that already holds the assignment. Guards active assignment
     * + active master, resolves the schedule range once and the window's CONFIRMED bookings once
     * (bucketed per day — Perf #3), then short-circuits on the first free slot starting ≥ now +
     * {@code MIN_MINUTES_AHEAD}.
     */
    boolean hasBookableFutureSlot(MasterServiceAssignment msa, LocalDate from, LocalDate to) {
        // MasterBookability folds in the salon term (2026-08 re-audit LOW): a closed salon's master is
        // not bookable, so the catalogue/master-list gate must not advertise it. Both finders that
        // produce an `msa` for this method initialise the salon, so the deref costs no lazy load on
        // either path: findByMasterIdAndIdWithGraph LEFT JOIN FETCHes it (master-scoped — it must
        // keep salon-less independent masters), while findBookableAssignmentsBySalonAndServiceDef,
        // the `preloaded` caller BookingMasterService's finder, uses an INNER JOIN FETCH — that one
        // is salon-scoped (WHERE s.id = :salonId), so a non-null salon was already required and the
        // inner join drops nothing.
        if (!ServiceBookability.isBookable(msa) || !MasterBookability.isBookable(msa.getMaster())) {
            return false;
        }
        UUID masterId = msa.getMaster().getId();
        Duration duration = effectiveDuration(msa);
        Instant cutoff = bookableCutoff();
        // Horizon-wide walk, but LAZY and early-stopping: the day view folds on access (the same
        // reduceEffectiveRangeBatch fold the batched gate uses, singleton batch) and the master's CONFIRMED
        // bookings are loaded in doubling chunks only as far as the walk reaches, so a master bookable near
        // today costs a few folded days and one small booking load, not 731 days and two years of bookings.
        return masterScheduleService.reduceEffectiveRangeBatch(List.of(masterId), from, to,
                        bookingProperties.getMaxDaysAhead(),
                        (id, days) -> hasFreeFutureSlotChunked(id, days, duration, to, cutoff))
                .getOrDefault(masterId, false);
    }

    /**
     * Same verdict as {@link #hasFreeFutureSlot} over the same per-day predicate, but the master's CONFIRMED
     * bookings are loaded per window chunk (first {@link #FIRST_BOOKING_CHUNK_DAYS} days, doubling) the first
     * time the ascending walk reaches a day outside the loaded window — never for days the walk does not reach.
     * A booking overlapping a chunk is returned whole ({@code startsAt < windowEnd AND endsAt > windowStart}),
     * so every day inside the chunk sees exactly the bookings the whole-window load would give it.
     */
    private boolean hasFreeFutureSlotChunked(
            UUID masterId, List<EffectiveDayResponse> days, Duration totalDuration, LocalDate to, Instant cutoff) {
        if (exceedsEveryWindow(List.of(totalDuration), days)) {
            return false;
        }
        Map<LocalDate, List<TimeRange>> occupiedByDay = Map.of();
        // Bookings AND calendar notes are loaded per chunk window (same window), so a walk that stops early also
        // stops loading early — no horizon-wide notes load on the first chunk.
        LocalDate loadedThrough = null;
        long chunkDays = FIRST_BOOKING_CHUNK_DAYS;
        for (int i = firstScheduledIndex(days); i < days.size(); i++) {
            EffectiveDayResponse day = days.get(i);
            if (loadedThrough == null || day.date().isAfter(loadedThrough)) {
                LocalDate chunkEnd = day.date().plusDays(chunkDays - 1);
                loadedThrough = chunkEnd.isAfter(to) ? to : chunkEnd;
                occupiedByDay = loadOccupiedByDay(masterId, day.date(), loadedThrough);
                chunkDays *= 2;
            }
            if (isDayBookable(day, totalDuration, occupiedByDay, cutoff)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Batched catalogue gate (Phase 315): given a WHOLE salon's candidates pre-grouped by master (each
     * assignment with {@code serviceDefinition} initialised), returns each master's bookable subset
     * within the standard booking horizon (today … today + {@code app.booking.max-days-ahead}, computed internally
     * so the horizon lives in the booking package). Resolves EVERY master's schedule range in ONE
     * statement and EVERY master's window bookings in ONE statement — total, not per master — then
     * tests each assignment's effective duration against the shared in-memory free-slot walk. This
     * REPLACES the pre-315 {@code filterBookableAssignments(UUID, List)}, which paid one schedule
     * resolve + one booking load PER DISTINCT MASTER (the N+1 this phase kills; see
     * {@code SalonCatalogueBatchLoadIT}'s D6 ledger for the exact per-master statement enumeration).
     * Not cached (the per-service {@link #hasBookableFutureSlot} cache backs the hot master-list path;
     * the catalogue is the batched path). The verdict for each master is identical to
     * {@link #hasBookableFutureSlot} for the same window — batching is a LOADING STRATEGY, the returned
     * set never changes (D7).
     *
     * <p><b>Bounded fold (2026-09-15 perf MEDIUM-3 / security MEDIUM).</b> This gate answers a
     * BOOLEAN per (master, duration), and {@link #hasFreeFutureSlot} has always returned at the first
     * bookable day — but it used to be handed a fully materialised whole-horizon projection per master
     * first, so a page of the wish list spanning 100 salons (≈2 000 candidate masters) built one
     * {@code EffectiveDayResponse} per day per master (≈1.46 M at the 731-date horizon) to produce a page of
     * booleans, on an unthrottled route. The
     * schedule rows are still loaded in the same two batched statements; only the FOLD is now
     * deferred per day ({@code MasterScheduleService#reduceEffectiveRangeBatch}), so a master
     * bookable on day 0 folds one day, not 731. A master with NO schedule row, override or extra hours
     * in the horizon is skipped before any day is folded (its span bound is zero, see
     * {@link #exceedsEveryWindow}). A master with a schedule who is bookable on no day still folds all
     * 731 — that case has no shorter proof — which is why the bound is on the common path, not the
     * worst case (the per-user favourites bucket bounds how often it can be asked for). The verdict is
     * untouched in every case: the same fold, the same per-day predicate,
     * the same order, merely stopped as soon as the answer is known.
     *
     * <p><b>Statement order.</b> The window's bookings are now loaded BEFORE the schedule rows (they
     * must exist before the reducer runs), where they used to follow them. Same three statements,
     * same bind values; only the sequence differs, and no caller or ledger depends on it.
     *
     * <p><b>D3.3 — the empty-assignment short-circuit survives PER MASTER, at zero cost.</b> A master
     * whose assignment list is empty contributes {@code List.of()} without being included in either
     * batched load's {@code IN (:masterIds)} set — mirroring the pre-315 method's
     * {@code assignments.isEmpty() → List.of()} guard, now applied per entry instead of gating the
     * whole call.
     *
     * <p><b>D3 — every requested master gets an entry; absent ≠ empty.</b> The result carries one entry
     * per key of {@code assignmentsByMaster}, in its iteration order — including a master whose
     * assignments loaded but whose gate evaluated every duration to {@code false} (a genuine empty
     * {@code List.of()}, distinct from "never asked"). A master with zero CONFIRMED bookings in the window
     * has no row and reads as fully free, never a {@code NullPointerException} (the #1 bug
     * this phase's fold identified — see {@link BatchOccupancy}). Schedule days are read via
     * {@code daysByMaster.getOrDefault(masterId, List.of())}, though {@code
     * MasterScheduleService#resolveEffectiveRangeBatch} already guarantees an entry (a full
     * {@code NO_SCHEDULE} list) for every master it was asked about — the default here is defensive,
     * not load-bearing.
     *
     * <p><b>Evaluated by effective DURATION, per master (phase-302 audit LOW-4; kept per master by
     * Phase 315; monotone search since B523).</b> {@code days}, {@code occupiedByDay} and
     * {@code cutoff} are loop-invariant WITHIN one master's evaluation, so {@link #hasFreeFutureSlot}'s
     * verdict is a pure, monotone function of {@link #effectiveDuration} for that master — each
     * master's DISTINCT durations are searched for the longest that fits
     * ({@link #longestFittingDuration}). The search is FRESH per master — sharing verdicts across the
     * whole batch would let master A's duration-600 verdict answer for master B's identical duration,
     * which is wrong whenever the two masters' schedules or bookings differ (case 7 pins this).
     *
     * <p>Bind-parameter ceiling / no chunking (D11): documented on
     * {@code MasterScheduleService#resolveEffectiveRangeBatch} and
     * {@code BookingRepository#findActiveTimeRangesByMasterIdsInRange}, which this method calls.
     */
    @Transactional(readOnly = true)
    public Map<UUID, List<MasterServiceAssignment>> filterBookableAssignmentsBatch(
            Map<UUID, List<MasterServiceAssignment>> assignmentsByMaster) {
        LocalDate today = LocalDate.now(kyivClock);
        return filterBookableBatch(assignmentsByMaster, this::effectiveDuration, today, horizonEnd(today));
    }

    /**
     * Duration-row overload of {@link #filterBookableAssignmentsBatch} (B523 perf fix): the same gate
     * — same horizon, same three batched loads, same per-master duration memo, same
     * {@link #hasFreeFutureSlot} — fed the narrow
     * {@link BookableAssignmentDurationRow} projection instead of managed assignment entities, so a
     * cold search resolve over thousands of masters hydrates no entity graph. The effective duration
     * is the ONE formula ({@link #effectiveDuration(Integer, int, int)}) the entity form also uses,
     * so the two overloads cannot disagree for the same assignment.
     */
    @Transactional(readOnly = true)
    public Map<UUID, List<BookableAssignmentDurationRow>> filterBookableDurationsBatch(
            Map<UUID, List<BookableAssignmentDurationRow>> rowsByMaster) {
        LocalDate today = LocalDate.now(kyivClock);
        return filterBookableBatch(rowsByMaster, this::effectiveDuration, today, horizonEnd(today));
    }

    /**
     * The same gate over the days {@code from} … {@code to} (both inclusive, phase 766) instead of the
     * whole horizon: same occupancy (a booking or note that began before {@code from} is loaded and
     * clipped into the window), buffer, lead-time cutoff and early stop at the first free day.
     *
     * <p>A {@code from} before today is accepted: a request resolved just before midnight may be
     * computed just after it, and a past day is never free anyway.
     *
     * @throws IllegalArgumentException before any query, when the period is longer than
     *         {@link #MAX_PERIOD_DAYS} or ends after the booking horizon
     */
    @Transactional(readOnly = true)
    public Map<UUID, List<BookableAssignmentDurationRow>> filterBookableDurationsBatch(
            Map<UUID, List<BookableAssignmentDurationRow>> rowsByMaster, LocalDate from, LocalDate to) {
        assertPeriodWithinBounds(from, to);
        return filterBookableBatch(rowsByMaster, this::effectiveDuration, from, to);
    }

    private void assertPeriodWithinBounds(LocalDate from, LocalDate to) {
        if (ChronoUnit.DAYS.between(from, to) >= MAX_PERIOD_DAYS) {
            throw new IllegalArgumentException("Period is longer than " + MAX_PERIOD_DAYS + " days");
        }
        if (to.isAfter(horizonEnd(LocalDate.now(kyivClock)))) {
            throw new IllegalArgumentException("Period ends after the booking horizon");
        }
    }

    private Duration effectiveDuration(BookableAssignmentDurationRow row) {
        return effectiveDuration(
                row.getDurationOverrideMinutes(), row.getBaseDurationMinutes(), row.getBufferMinutesAfter());
    }

    private LocalDate horizonEnd(LocalDate today) {
        return today.plusDays(bookingProperties.getMaxDaysAhead());
    }

    /**
     * The body the public overloads share — the pre-B523 {@code filterBookableAssignmentsBatch}
     * verbatim, generic only over how a candidate yields its effective duration and the days walked.
     */
    private <T> Map<UUID, List<T>> filterBookableBatch(
            Map<UUID, List<T>> candidatesByMaster, Function<T, Duration> durationOf,
            LocalDate from, LocalDate to) {
        List<UUID> loadedMasterIds = candidatesByMaster.entrySet().stream()
                .filter(e -> !e.getValue().isEmpty())
                .map(Map.Entry::getKey)
                .toList();

        Instant cutoff = bookableCutoff();
        Map<UUID, List<T>> gated;
        if (loadedMasterIds.isEmpty()) {
            gated = Map.of();
        } else {
            BatchOccupancy occupancy = new BatchOccupancy(loadedMasterIds, from, to);
            // The reducer runs INSIDE MasterScheduleService's transaction, once per loaded master,
            // against a day list that folds on access — so `days` costs only the prefix the gate
            // actually walks. Nothing about the gate's rule moved: the body below is the pre-existing
            // per-master loop verbatim, only relocated into the callback.
            gated = masterScheduleService.reduceEffectiveRangeBatch(loadedMasterIds, from, to,
                    ChronoUnit.DAYS.between(from, to),
                    (masterId, days) -> gateByDuration(
                            candidatesByMaster.get(masterId), durationOf, days,
                            occupancy.viewFor(masterId), cutoff));
        }

        Map<UUID, List<T>> result = new LinkedHashMap<>();
        for (Map.Entry<UUID, List<T>> entry : candidatesByMaster.entrySet()) {
            // A master excluded from loadedMasterIds (empty assignment list) keeps its D3.3
            // zero-cost List.of(); every loaded master is a key of `gated` by construction, the
            // getOrDefault being defensive rather than load-bearing.
            result.put(entry.getKey(), entry.getValue().isEmpty()
                    ? List.of()
                    : gated.getOrDefault(entry.getKey(), List.of()));
        }
        return result;
    }

    /**
     * One master's bookable subset: the candidates whose effective duration fits somewhere in
     * {@code days} — every candidate up to the longest fitting DISTINCT duration
     * ({@link #longestFittingDuration}; per master, see {@link #filterBookableAssignmentsBatch}).
     *
     * <p>{@code days} may be a lazily folding view
     * ({@code MasterScheduleService#reduceEffectiveRangeBatch}): walking each distinct duration at
     * most once, and only O(log k) of them, stops same- or redundant-duration assignments from
     * re-walking — and therefore re-folding — the same prefix. The view memoises folded days itself,
     * so even the distinct-duration walks share every day either of them reaches.
     */
    private <T> List<T> gateByDuration(
            List<T> candidates, Function<T, Duration> durationOf, List<EffectiveDayResponse> days,
            Map<LocalDate, List<TimeRange>> occupiedByDay, Instant cutoff) {
        List<Duration> ascending = candidates.stream().map(durationOf).distinct().sorted().toList();
        if (exceedsEveryWindow(ascending, days)) {
            return new ArrayList<>();
        }
        Duration longestFitting = longestFittingDuration(ascending,
                duration -> hasFreeFutureSlot(days, duration, occupiedByDay, cutoff));
        List<T> bookable = new ArrayList<>();
        if (longestFitting == null) {
            return bookable;
        }
        for (T candidate : candidates) {
            if (durationOf.apply(candidate).compareTo(longestFitting) <= 0) {
                bookable.add(candidate);
            }
        }
        return bookable;
    }

    /**
     * Exact early exit (B523 perf fix): true when even the master's SHORTEST duration is longer than
     * the longest span any day of the range can offer ({@link SpanBoundedDays#longestPossibleSpan()},
     * read off the loaded schedule rows without folding a day). {@link #hasFreeFutureSlot} would then
     * walk every day of the horizon and return false for every duration — the costliest shape of the
     * gate — so the verdict is the same empty list, minus the walk. The bound carries an hour of DST
     * slack and counts any unread override shape as a whole day, so it can never skip a master that
     * fits. A day list without the capability (a plain list) is always walked.
     */
    private static boolean exceedsEveryWindow(List<Duration> ascending, List<EffectiveDayResponse> days) {
        return !ascending.isEmpty()
                && days instanceof SpanBoundedDays bounded
                && ascending.get(0).compareTo(bounded.longestPossibleSpan()) > 0;
    }

    /**
     * The longest of {@code ascending} (distinct, sorted) durations that {@code fits}, or {@code null}
     * when none does — found with O(log k) walks instead of one walk per distinct duration (B523 perf
     * fix: a master with no free day used to walk the whole 731-date horizon once PER service).
     *
     * <p><b>Why this is the same verdict, not an approximation.</b> {@link #hasFreeFutureSlot} is
     * monotone in the duration: a start {@code t} that fits {@code d} — {@code t + d} inside the
     * interval / the Kyiv day, at or after the cutoff, overlapping no booking — also fits every
     * shorter {@code d'} (a sub-range of a free range is free; the 30-minute grid and the declared
     * times do not depend on the duration). So {@code fits(d) ⇒ fits(d' < d)}: the fitting durations
     * are exactly a prefix of {@code ascending}, and keeping every candidate up to the longest
     * fitting one returns the set the per-duration loop returned. The shortest is tried first (no
     * free slot for it ⇒ none for any), then the longest (fits ⇒ all fit) — one or two walks in
     * the two common shapes — then a binary search between them.
     */
    static Duration longestFittingDuration(List<Duration> ascending, Predicate<Duration> fits) {
        if (ascending.isEmpty() || !fits.test(ascending.get(0))) {
            return null;
        }
        int last = ascending.size() - 1;
        if (last == 0 || fits.test(ascending.get(last))) {
            return ascending.get(last);
        }
        int lo = 0;          // fits
        int hi = last - 1;   // last does not fit
        while (lo < hi) {
            int mid = (lo + hi + 1) >>> 1;
            if (fits.test(ascending.get(mid))) {
                lo = mid;
            } else {
                hi = mid - 1;
            }
        }
        return ascending.get(lo);
    }

    // ── shared internals ────────────────────────────────────────────────────────────────────

    /**
     * Loads the {@code (masterId, masterServiceId)} assignment with its {@code serviceDefinition} graph and
     * asserts it is active. Shared by {@link #getAvailableSlots} (behind {@code GET /masters/{id}/slots})
     * and {@link #getBookableWorkingDays} (behind {@code GET /masters/{id}/working-days?serviceId=…}).
     *
     * <p><b>ONE status for all three failure modes: 404 (security LOW-1).</b> Unknown, foreign and inactive
     * all answer {@code masterService not found}. The finder is already master-scoped, so a foreign service
     * is indistinguishable from a missing one — but the inactive case used to answer 400 ("master service is
     * inactive"), which handed a caller holding a stale id a two-valued oracle: 400 meant "this service is
     * soft-deleted but still attached to THIS master", 404 meant "removed or never existed". A deactivated
     * assignment is, from a booking client's perspective, exactly as absent as one that never existed —
     * so it reports as such, and the three cases become indistinguishable.
     */
    private MasterServiceAssignment loadBookableAssignment(UUID masterId, UUID masterServiceId) {
        MasterServiceAssignment msa = masterServiceRepository
                .findByMasterIdAndIdWithGraph(masterId, masterServiceId)
                .orElseThrow(() -> new NotFoundException("masterService not found"));
        if (!ServiceBookability.isBookable(msa)) {
            throw new NotFoundException("masterService not found");
        }
        return msa;
    }

    /**
     * Resolves each {@code masterServiceId}, preserving the caller-supplied ordering (the D4 buffer policy
     * chains the services in that order) and duplicates (a locked-legal input: the same service booked
     * twice). Every id is validated with the same unknown/foreign/inactive → 404 semantics as the
     * single-service path, so a chain containing one bad id fails identically to a single bad id.
     *
     * <p><b>Query shape (phase 387 audit, perf MEDIUM).</b> {@code N=1} keeps the single-row
     * {@link #loadBookableAssignment}. {@code N>1} issues ONE {@code findByMasterIdAndIdInWithGraph} over
     * the DISTINCT ids (same master scoping, same fetch graph) instead of one statement per id, then maps
     * the rows back in request order — the same technique as {@code VisitPlanner#resolveAssignments}. Any
     * id the batch does not return as an ACTIVE row of this master (unknown, foreign, inactive, or a
     * {@code null} element) → the same {@code masterService not found} 404 as before. Bounded by
     * {@link #assertServiceIds} on every public entry point.
     */
    private List<MasterServiceAssignment> loadBookableAssignments(UUID masterId, List<UUID> masterServiceIds) {
        if (masterServiceIds.size() == 1) {
            return List.of(loadBookableAssignment(masterId, masterServiceIds.get(0)));
        }
        Set<UUID> distinctIds = new LinkedHashSet<>(masterServiceIds);
        if (distinctIds.remove(null)) {
            throw new NotFoundException("masterService not found");
        }
        Map<UUID, MasterServiceAssignment> byId = masterServiceRepository
                .findByMasterIdAndIdInWithGraph(masterId, distinctIds)
                .stream()
                .filter(ServiceBookability::isBookable)
                .collect(Collectors.toMap(MasterServiceAssignment::getId, Function.identity()));
        if (byId.size() != distinctIds.size()) {
            throw new NotFoundException("masterService not found");
        }
        return masterServiceIds.stream().map(byId::get).toList();
    }

    /**
     * The assignments backing this request: the caller's {@code preloaded} list when it verifies against
     * the request, otherwise a fresh {@link #loadBookableAssignments} load (Perf MEDIUM, 2026-08-11).
     *
     * <p><b>Fall back, never throw.</b> A mismatch is a caller bug, not a client input, and this is a pure
     * perf shortcut — so an unverifiable {@code preloaded} degrades to the DB load rather than inventing a
     * new failure mode. The unknown / foreign / inactive → 404 semantics stay exactly where they were, in
     * {@link #loadBookableAssignment}, and are still what an inactive assignment hits (a non-active entity
     * fails {@link #matchesRequest}, falls through to the load, and 404s there as before).
     */
    private List<MasterServiceAssignment> resolveAssignments(
            UUID masterId, List<UUID> masterServiceIds, List<MasterServiceAssignment> preloaded) {
        return matchesRequest(masterId, masterServiceIds, preloaded)
                ? preloaded
                : loadBookableAssignments(masterId, masterServiceIds);
    }

    /**
     * True iff {@code preloaded} is IDENTITY-compatible with what {@link #loadBookableAssignments} would have
     * returned for {@code (masterId, masterServiceIds)}: parallel to the id list, each element non-null,
     * ACTIVE, carrying the requested assignment id and belonging to the requested master. Every check is
     * in-memory — the master's id is served off the {@code @ManyToOne} proxy without a statement — so
     * verifying costs nothing next to the query it replaces.
     *
     * <p><b>Identity ONLY — never the duration fields.</b> This deliberately does not compare
     * {@code durationOverrideMinutes}, {@code serviceDefinition.baseDurationMinutes} or
     * {@code serviceDefinition.bufferMinutesAfter}, the three values {@link #effectiveDuration} reads to size
     * every slot — it has nothing fresh to compare them against without re-issuing the very query
     * {@code preloaded} exists to avoid. So a "match" means "the right ROW", NOT "the same field values the
     * DB holds right now": the duration is taken on trust from the caller. What makes that sound is the
     * caller contract documented on the {@code preloaded} overloads — a managed instance loaded in the same
     * transaction, where the fallback load would hand back that identical instance anyway. Read together
     * with the cache-key note there before relaxing either side.
     */
    private boolean matchesRequest(
            UUID masterId, List<UUID> masterServiceIds, List<MasterServiceAssignment> preloaded) {
        if (preloaded == null || preloaded.size() != masterServiceIds.size()) {
            return false;
        }
        for (int i = 0; i < masterServiceIds.size(); i++) {
            MasterServiceAssignment msa = preloaded.get(i);
            if (!ServiceBookability.isBookable(msa)
                    || !masterServiceIds.get(i).equals(msa.getId())
                    || msa.getMaster() == null
                    || !masterId.equals(msa.getMaster().getId())) {
                return false;
            }
        }
        return true;
    }

    /**
     * Sum of the ordered assignments' effective durations ({@link #effectiveDuration}, which already folds
     * each service's own {@code bufferMinutesAfter} — the D4 policy: buffer applied between chained services
     * and at the tail), guarded by the {@value #MAX_TOTAL_DURATION_MINUTES}-min ceiling. For a 1-element
     * list this equals the single service's effective duration, so the single-service path is unchanged.
     * The duration is always summed server-side from the resolved assignments — a client-supplied duration
     * is never trusted.
     */
    private Duration validatedTotalDuration(List<MasterServiceAssignment> assignments) {
        long totalMinutes = assignments.stream()
                .mapToLong(msa -> effectiveDuration(msa).toMinutes())
                .sum();
        if (totalMinutes > MAX_TOTAL_DURATION_MINUTES) {
            throw new BusinessException("total service duration exceeds maximum allowed");
        }
        return Duration.ofMinutes(totalMinutes);
    }

    /**
     * Boundary guard for the ordered service-id list shared by the multi-service slot list and calendar
     * day-gate: non-empty and within {@value #MAX_SERVICES_PER_VISIT}. Defensive second line behind the
     * controller's {@code @NotEmpty}/{@code @Size} — the service must never trust an empty or unbounded
     * list (an empty list would NPE on {@code assignments.get(0)}; an unbounded one is a slot-calculator
     * amplifier).
     */
    private void assertServiceIds(List<UUID> masterServiceIds) {
        if (masterServiceIds == null || masterServiceIds.isEmpty()) {
            throw new BusinessException("at least one serviceId is required");
        }
        if (masterServiceIds.size() > MAX_SERVICES_PER_VISIT) {
            throw new BusinessException(
                    "at most " + MAX_SERVICES_PER_VISIT + " services can be booked in a single visit");
        }
    }

    /** Effective service duration + buffer (override beats base). Shared by the slot list and the gate. */
    private Duration effectiveDuration(MasterServiceAssignment msa) {
        return effectiveDuration(msa.getDurationOverrideMinutes(),
                msa.getServiceDefinition().getBaseDurationMinutes(),
                msa.getServiceDefinition().getBufferMinutesAfter());
    }

    /** THE effective-duration formula — override beats base, plus the buffer — for both gate inputs. */
    private static Duration effectiveDuration(Integer durationOverrideMinutes, int baseDurationMinutes,
                                              int bufferMinutesAfter) {
        int durationMinutes = durationOverrideMinutes != null ? durationOverrideMinutes : baseDurationMinutes;
        return Duration.ofMinutes(durationMinutes + bufferMinutesAfter);
    }

    /**
     * <b>THE per-day slot-shape accessors</b> (Phase 562 replaces the former either/or {@code isExplicitTimes}
     * switch). A resolved day's MERGED availability (base ∪ extra hours, SCH-46) has up to two independent
     * parts: real INTERVAL windows ({@link EffectiveDayResponse#availableWindows()} — the 30-minute grid is
     * generated from these, never from the derived {@code [min..max]} display window) and DECLARED start times
     * ({@link EffectiveDayResponse#availableTimes()} — offered exactly as declared, see
     * {@link TimeSlotCalculator#calculateDeclaredSlots}). A pure INTERVAL or pure EXPLICIT_TIMES day has just
     * one part and is answered byte-for-byte as before; a mixed day (only after a later base change under
     * existing extras) runs each part's own calculator and unions the starts — no mode is converted.
     *
     * <p>Read by the materialised slot list ({@link #computeDayFreeRanges}), the membership check
     * ({@link #dayFreeRangesContainStart}) and the day-gate predicate ({@link #isDayBookable}), so
     * {@code working-days} and {@code /slots} cannot diverge on the shape of a day (pinned by
     * {@code BookingAvailabilityAgreementIT}).
     */
    private static List<WorkIntervalDto> windowsOf(EffectiveDayResponse day) {
        return day.availableWindows() == null ? List.of() : day.availableWindows();
    }

    private static List<LocalTime> declaredTimesOf(EffectiveDayResponse day) {
        return day.availableTimes() == null ? List.of() : day.availableTimes();
    }

    private static boolean hasAvailability(EffectiveDayResponse day) {
        return !windowsOf(day).isEmpty() || !declaredTimesOf(day).isEmpty();
    }

    /**
     * Free slots for one resolved day — the union across its work intervals for an INTERVAL day
     * (extracted from getAvailableSlots Step 8), or the day's DECLARED times for an
     * {@code EXPLICIT_TIMES} day. {@code occupied} must already be narrowed to the target date's window;
     * {@code cutoff} is the request's single lead-time floor (Perf LOW-2 — never re-derived per interval).
     *
     * <p><b>Interval days are byte-for-byte unchanged</b>, including the fixed {@link #SLOT_STEP} grid
     * anchored at each interval's start and the stranded tail it can leave (a 13:30–15:15 window offering
     * no 14:15 start for a 60-min service) — reviewed and deliberately KEPT (2026-08-11 product decision).
     *
     * <p>An {@code EXPLICIT_TIMES} day emits exactly the times the master declared, subject to the same
     * lead-time cutoff and the same strict-overlap test, plus a same-Kyiv-day end bound — see
     * {@link TimeSlotCalculator#calculateDeclaredSlots}. It must NOT be strided on {@link #SLOT_STEP}
     * across the derived {@code [min..max]} window: that fabricated undeclared starts AND made the last
     * declared time unbookable.
     */
    private List<TimeRange> computeDayFreeRanges(
            LocalDate date, EffectiveDayResponse day, Duration totalDuration,
            List<TimeRange> occupied, Instant cutoff) {
        List<WorkIntervalDto> windows = windowsOf(day);
        List<LocalTime> declared = declaredTimesOf(day);
        if (windows.isEmpty() && !declared.isEmpty()) {
            return timeSlotCalculator.calculateDeclaredSlots(date, declared, totalDuration, occupied, cutoff);
        }
        List<TimeRange> result = new ArrayList<>();
        for (WorkIntervalDto interval : windows) {
            result.addAll(timeSlotCalculator.calculateAvailableSlots(
                    date, interval.startTime(), interval.endTime(), totalDuration, SLOT_STEP, occupied,
                    cutoff));
        }
        if (declared.isEmpty()) {
            return result;
        }
        // Mixed day (SCH-46): the sorted, de-duplicated union of the window grid starts and the declared times.
        result.addAll(timeSlotCalculator.calculateDeclaredSlots(date, declared, totalDuration, occupied, cutoff));
        return uniqueByStart(result);
    }

    /** Ranges sorted by start, one per start instant (a declared time on a grid start is offered once). */
    private static List<TimeRange> uniqueByStart(List<TimeRange> ranges) {
        Map<Instant, TimeRange> byStart = new TreeMap<>();
        for (TimeRange range : ranges) {
            byStart.putIfAbsent(range.start(), range);
        }
        return new ArrayList<>(byStart.values());
    }

    /**
     * <b>Membership counterpart of {@link #computeDayFreeRanges}</b> (perf LOW, 2026-08-18): true iff
     * one of the free ranges that method would return starts at exactly {@code startsAt}.
     *
     * <p>Deliberately a mirror of that method line for line — the same {@link #windowsOf}/{@link #declaredTimesOf} shape
     * accessors, the same {@link TimeSlotCalculator} calls with the same arguments, the same per-interval
     * iteration order — differing only in that the test is applied per interval and returns at the
     * first matching INTERVAL, instead of accumulating every range for the caller to scan. It is
     * {@link #isDayBookable}'s loop shape with an equality predicate in place of "any" — and, like
     * that method, it inherits {@link TimeSlotCalculator}'s allocation behaviour unchanged: each
     * interval's candidate list is still built in full before being scanned, so the exit is between
     * intervals, not within one. That is deliberate; see {@link #isStaffSlotAvailable}.
     *
     * <p><b>No availability semantics live here.</b> Which candidates exist, and at which grid
     * positions, is entirely {@link TimeSlotCalculator}'s (untouched) answer; this only asks whether
     * {@code startsAt} is among them. So the verdict is identical to the list-membership test
     * {@code BookingSlotAvailabilityGuard} previously ran over {@link #getStaffAvailableSlots} —
     * pinned by {@code BookingAvailabilityAgreementIT} case 19.
     *
     * @param startsAt the requested start as an {@link Instant}; {@link TimeRange#start()} is an
     *                 instant too, so the caller's offset/zone representation cannot affect the match
     *                 — the same property {@link OffsetDateTime#isEqual} gave the list comparison
     */
    private boolean dayFreeRangesContainStart(
            LocalDate date, EffectiveDayResponse day, Duration totalDuration,
            List<TimeRange> occupied, Instant cutoff, Instant startsAt) {
        List<LocalTime> declared = declaredTimesOf(day);
        if (!declared.isEmpty() && startsOneOf(timeSlotCalculator.calculateDeclaredSlots(
                date, declared, totalDuration, occupied, cutoff), startsAt)) {
            return true;
        }
        for (WorkIntervalDto interval : windowsOf(day)) {
            if (startsOneOf(timeSlotCalculator.calculateAvailableSlots(
                    date, interval.startTime(), interval.endTime(), totalDuration, SLOT_STEP, occupied,
                    cutoff), startsAt)) {
                return true;
            }
        }
        return false;
    }

    /** True iff any range in {@code ranges} begins at exactly {@code startsAt}. */
    private static boolean startsOneOf(List<TimeRange> ranges, Instant startsAt) {
        for (TimeRange range : ranges) {
            if (range.start().equals(startsAt)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Walks {@code days} ascending and returns {@code true} at the first free slot starting at/after
     * {@code cutoff}. Reuses {@link #computeDayFreeRanges} (the same subtraction getAvailableSlots uses),
     * so the gate's verdict cannot drift from the slot list beyond the {@code cutoff} lead-time floor.
     *
     * <p><b>The early return is now load-bearing, not merely tidy.</b> {@code days} may be the lazily
     * folding view {@code MasterScheduleService#reduceEffectiveRangeBatch} hands the batched gate, in
     * which case the loop below folds exactly the prefix it walks. Keep the loop element-at-a-time
     * and ascending: a rewrite to {@code days.stream().anyMatch(...)} stays correct, but anything that
     * materialises or reorders the list first (a {@code copyOf}, a sort, a {@code parallelStream})
     * silently reinstates the full whole-horizon fold this shape exists to avoid.
     *
     * <p><b>Perf #3.</b> {@code occupiedByDay} is the master's window bookings pre-bucketed by Kyiv-civil
     * date ({@link #loadOccupiedByDay}) so each walked day indexes its slice in O(1) instead of re-scanning
     * the whole horizon's booking list per day (the previous O(days × bookings), worst for a fully-booked
     * master's whole-horizon walk and repeated per assignment in the catalogue).
     */
    private boolean hasFreeFutureSlot(
            List<EffectiveDayResponse> days, Duration totalDuration,
            Map<LocalDate, List<TimeRange>> occupiedByDay, Instant cutoff) {
        for (int i = firstScheduledIndex(days); i < days.size(); i++) {
            if (isDayBookable(days.get(i), totalDuration, occupiedByDay, cutoff)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Where the ascending walk may start: a day view that knows (the lazy batch view) skips the leading dates
     * that provably resolve to NO_SCHEDULE — a schedule starting a year out costs one jump, not ~365 folds. Any
     * other list is walked from its first element.
     */
    private static int firstScheduledIndex(List<EffectiveDayResponse> days) {
        return days instanceof SpanBoundedDays bounded ? bounded.firstScheduledIndex() : 0;
    }

    /**
     * <b>THE single per-day bookability predicate.</b> True iff {@code day}'s resolved schedule leaves at
     * least one free range that fits {@code totalDuration} and starts at/after {@code cutoff}, once the
     * day's CONFIRMED bookings are subtracted.
     *
     * <p>Three consumers share it and therefore cannot disagree: the calendar day projection
     * ({@link #getBookableWorkingDays}, one call per date), the short-circuiting bookability gate
     * ({@link #hasFreeFutureSlot} → catalogue + booking master-list), and — through the same
     * {@link TimeSlotCalculator} walk with the same {@code cutoff} — the slot list itself
     * ({@link #getAvailableSlots}, which differs only in materialising every slot rather than stopping at
     * the first).
     *
     * <p><b>Existence, not materialisation (Perf MEDIUM-4).</b> This asks
     * {@link TimeSlotCalculator#hasAvailableSlot}, which returns at the FIRST bookable candidate, and stops
     * walking intervals as soon as one day-interval answers true. It previously built every free slot for
     * the day (up to 6 intervals × ~48 candidates), scanned for the first at/after {@code cutoff}, and
     * discarded the rest — ~48× the allocations for a boolean. The cutoff is now applied INSIDE the walk
     * (one floor, the caller's), so the post-filter loop that re-asserted it is gone.
     */
    private boolean isDayBookable(
            EffectiveDayResponse day, Duration totalDuration,
            Map<LocalDate, List<TimeRange>> occupiedByDay, Instant cutoff) {
        List<TimeRange> occupied = occupiedByDay.getOrDefault(day.date(), List.of());
        // Declared times: same shape accessors (#declaredTimesOf) and same declared-times predicate the slot
        // list uses, only short-circuiting — so a day whose declared times ALL fail the filters (past the
        // cutoff, occupied, or unable to finish inside the Kyiv day) reports working = false, exactly
        // matching the empty slot list. The derived [min..max] display window is deliberately NOT consulted
        // here either (Phase 562: it is not even part of availableWindows).
        List<LocalTime> declared = declaredTimesOf(day);
        if (!declared.isEmpty() && timeSlotCalculator.hasDeclaredSlot(
                day.date(), declared, totalDuration, occupied, cutoff)) {
            return true;
        }
        for (WorkIntervalDto interval : windowsOf(day)) {
            if (timeSlotCalculator.hasAvailableSlot(
                    day.date(), interval.startTime(), interval.endTime(), totalDuration, SLOT_STEP,
                    occupied, cutoff)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Loads the master's CONFIRMED bookings across {@code [from, to]} in ONE query and buckets
     * them by Kyiv-civil date (Perf #3) so the day-walk indexes each day's slice directly. Window bounded
     * by the caller's booking horizon ({@code app.booking.max-days-ahead}, §E-3; the single-master gate passes chunks). A booking is added to every civil day it overlaps
     * ({@code [dateOf(start) .. dateOf(end − ε)]}), reproducing the previous per-day overlap test
     * ({@code o.start < dayEnd && o.end > dayStart}) exactly — {@code end} is exclusive, so a booking that
     * ends precisely at midnight does not occupy the next day.
     */
    private Map<LocalDate, List<TimeRange>> loadOccupiedByDay(UUID masterId, LocalDate from, LocalDate to) {
        Map<LocalDate, List<TimeRange>> byDay = loadBookingsByDay(masterId, from, to);
        mergeInto(byDay, loadNotesByDay(masterId, from, to), from, to);
        return byDay;
    }

    /** Bookings only — the per-chunk half of {@link #hasFreeFutureSlotChunked}. */
    private Map<LocalDate, List<TimeRange>> loadBookingsByDay(UUID masterId, LocalDate from, LocalDate to) {
        OffsetDateTime windowStart = from.atStartOfDay(TimeZones.KYIV).toOffsetDateTime();
        OffsetDateTime windowEnd = to.plusDays(1).atStartOfDay(TimeZones.KYIV).toOffsetDateTime();
        Map<LocalDate, List<TimeRange>> byDay = new HashMap<>();
        // Two-column projection, not managed entities (Perf MEDIUM-1) — see BookingTimeRange.
        for (BookingTimeRange b : bookingRepository
                .findActiveTimeRangesByMasterInRange(masterId, windowStart, windowEnd)) {
            TimeRange range = new TimeRange(b.startsAt().toInstant(), b.endsAt().toInstant());
            LocalDate firstDay = LocalDate.ofInstant(range.start(), TimeZones.KYIV);
            // end is exclusive: a booking ending exactly at 00:00 does not occupy the day it touches.
            LocalDate lastDay = LocalDate.ofInstant(range.end().minusNanos(1), TimeZones.KYIV);
            for (LocalDate d = firstDay; !d.isAfter(lastDay); d = d.plusDays(1)) {
                byDay.computeIfAbsent(d, k -> new ArrayList<>()).add(range);
            }
        }
        return byDay;
    }

    /**
     * Phase 611 (SCH-70): the master's calendar notes over {@code [from, to]}, one statement, clipped per Kyiv day
     * (a multi-day note = one range per covered day, bounded to the window).
     */
    private Map<LocalDate, List<TimeRange>> loadNotesByDay(UUID masterId, LocalDate from, LocalDate to) {
        Instant windowStart = from.atStartOfDay(TimeZones.KYIV).toInstant();
        Instant windowEnd = to.plusDays(1).atStartOfDay(TimeZones.KYIV).toInstant();
        Map<LocalDate, List<TimeRange>> notes = new HashMap<>();
        for (TimeBlockRange t : timeBlockRepository.findRangesOverlapping(masterId, windowStart, windowEnd)) {
            addClippedBlock(notes, new TimeRange(t.startsAt(), t.endsAt()), from, to);
        }
        return notes;
    }

    private static void mergeInto(Map<LocalDate, List<TimeRange>> target, Map<LocalDate, List<TimeRange>> notes,
                                  LocalDate from, LocalDate to) {
        notes.forEach((day, ranges) -> {
            if (!day.isBefore(from) && !day.isAfter(to)) {
                target.computeIfAbsent(day, k -> new ArrayList<>()).addAll(ranges);
            }
        });
    }

    /**
     * Adds {@code block} to every Kyiv civil day it covers, clipped to that day ({@link TimeBlockDayClipper}) and
     * bounded to the read window {@code [windowFrom, windowTo]} — a note years long allocates nothing outside it.
     */
    private static void addClippedBlock(Map<LocalDate, List<TimeRange>> byDay, TimeRange block,
                                        LocalDate windowFrom, LocalDate windowTo) {
        LocalDate noteFirst = LocalDate.ofInstant(block.start(), TimeZones.KYIV);
        LocalDate noteLast = LocalDate.ofInstant(block.end().minusNanos(1), TimeZones.KYIV);
        LocalDate firstDay = noteFirst.isBefore(windowFrom) ? windowFrom : noteFirst;
        LocalDate lastDay = noteLast.isAfter(windowTo) ? windowTo : noteLast;
        for (LocalDate d = firstDay; !d.isAfter(lastDay); d = d.plusDays(1)) {
            LocalDate day = d;
            TimeBlockDayClipper.clip(block, day, TimeZones.KYIV)
                    .ifPresent(r -> byDay.computeIfAbsent(day, k -> new ArrayList<>()).add(r));
        }
    }

    /**
     * Phase 315 (D1/D3.1) — the multi-master sibling of {@link #loadOccupiedByDay}: loads EVERY
     * requested master's CONFIRMED bookings across the SAME {@code [from, to]} window in ONE query
     * (one {@link BookingMasterTimeRanges} row per master, phase 766 D6), keeps them as one
     * {@code long[]} per master and, only for the master whose view is being read, buckets them by
     * Kyiv-civil date exactly as the single-master method does. Used ONLY by {@link #filterBookableAssignmentsBatch}.
     *
     * <p><b>D3.1 — the #1 bug this phase's fold identified.</b> A master with zero CONFIRMED bookings
     * in the window has no row and no array. Every read of a per-master map therefore goes through
     * {@code get}-and-null-check or {@code getOrDefault}; a fully free master in a batch must never
     * NPE.
     */
    private final class BatchOccupancy {
        private final UUID[] ids;
        /** Fixed windows over {@code [from, to]}: {@link #FIRST_BOOKING_CHUNK_DAYS} days, doubling; each {@code {start, end}}. */
        private final List<LocalDate[]> windows = new ArrayList<>();
        /** Per window, {@code null} until loaded. */
        private final WindowOccupancy[] loaded;

        BatchOccupancy(Collection<UUID> masterIds, LocalDate from, LocalDate to) {
            this.ids = masterIds.stream().distinct().toArray(UUID[]::new);
            long chunkDays = FIRST_BOOKING_CHUNK_DAYS;
            for (LocalDate start = from; !start.isAfter(to); start = start.plusDays(chunkDays), chunkDays *= 2) {
                LocalDate end = start.plusDays(chunkDays - 1);
                windows.add(new LocalDate[] {start, end.isAfter(to) ? to : end});
            }
            this.loaded = new WindowOccupancy[windows.size()];
            // First window is loaded eagerly (before the schedule reducer runs), as the one-shot load was.
            if (!windows.isEmpty()) {
                load(0);
            }
        }

        /**
         * Day view for one master; reading a day in a not-yet-loaded window loads exactly that window.
         * The day map belongs to the view and goes away with it, so only one master's is alive.
         */
        Map<LocalDate, List<TimeRange>> viewFor(UUID masterId) {
            return new AbstractMap<>() {
                private final Map<LocalDate, List<TimeRange>> byDay = new HashMap<>();
                private final boolean[] bucketed = new boolean[windows.size()];

                @Override
                public List<TimeRange> get(Object key) {
                    return getOrDefault(key, null);
                }

                @Override
                public List<TimeRange> getOrDefault(Object key, List<TimeRange> defaultValue) {
                    int index = windowOf((LocalDate) key);
                    if (index >= 0 && !bucketed[index]) {
                        bucketed[index] = true;
                        bucketInto(byDay, masterId, index);
                    }
                    return byDay.getOrDefault(key, defaultValue);
                }

                @Override
                public Set<Map.Entry<LocalDate, List<TimeRange>>> entrySet() {
                    throw new UnsupportedOperationException("point lookups only");
                }
            };
        }

        private int windowOf(LocalDate day) {
            for (int i = 0; i < windows.size(); i++) {
                LocalDate[] w = windows.get(i);
                if (!day.isBefore(w[0]) && !day.isAfter(w[1])) {
                    return i;
                }
            }
            return -1;
        }

        /** Loads only the asked window; windows a walk jumps over are never read. */
        private void bucketInto(Map<LocalDate, List<TimeRange>> byDay, UUID masterId, int index) {
            if (loaded[index] == null) {
                load(index);
            }
            LocalDate chunkFrom = windows.get(index)[0];
            LocalDate chunkTo = windows.get(index)[1];
            long[] bookings = loaded[index].bookings().getOrDefault(masterId, NO_BOOKINGS);
            for (int i = 0; i < bookings.length; i += 2) {
                addBooking(byDay, new TimeRange(fromMicros(bookings[i]), fromMicros(bookings[i + 1])),
                        chunkFrom, chunkTo);
            }
            for (TimeRange note : loaded[index].notes().getOrDefault(masterId, List.of())) {
                addClippedBlock(byDay, note, chunkFrom, chunkTo);
            }
        }

        private void addBooking(Map<LocalDate, List<TimeRange>> byDay, TimeRange range,
                                LocalDate chunkFrom, LocalDate chunkTo) {
            LocalDate firstDay = LocalDate.ofInstant(range.start(), TimeZones.KYIV);
            LocalDate lastDay = LocalDate.ofInstant(range.end().minusNanos(1), TimeZones.KYIV);
            if (firstDay.isBefore(chunkFrom)) {
                firstDay = chunkFrom;
            }
            if (lastDay.isAfter(chunkTo)) {
                lastDay = chunkTo;
            }
            for (LocalDate d = firstDay; !d.isAfter(lastDay); d = d.plusDays(1)) {
                byDay.computeIfAbsent(d, k -> new ArrayList<>()).add(range);
            }
        }

        /**
         * Loads every requested master's CONFIRMED bookings and calendar notes for one window in one statement each. A booking overlapping
         * two windows is returned by both loads but bucketed only into days inside its own window, so no
         * day sees a duplicate and every day sees exactly what the whole-horizon load gave it.
         */
        private void load(int index) {
            LocalDate chunkFrom = windows.get(index)[0];
            LocalDate chunkTo = windows.get(index)[1];
            OffsetDateTime windowStart = chunkFrom.atStartOfDay(TimeZones.KYIV).toOffsetDateTime();
            OffsetDateTime windowEnd = chunkTo.plusDays(1).atStartOfDay(TimeZones.KYIV).toOffsetDateTime();
            Map<UUID, long[]> bookings = new HashMap<>();
            for (BookingMasterTimeRanges row : bookingRepository
                    .findActiveTimeRangesByMasterIdsInRange(ids, windowStart, windowEnd)) {
                bookings.put(row.getMasterId(), interleave(row.getStarts(), row.getEnds()));
            }
            // Phase 611 (SCH-70): calendar notes for the same masters and window, one statement, clipped per Kyiv day.
            Map<UUID, List<TimeRange>> notes = new HashMap<>();
            if (ids.length > 0) {
                for (TimeBlockMasterRange t : timeBlockRepository
                        .findRangesOverlappingForMasters(ids, windowStart.toInstant(), windowEnd.toInstant())) {
                    notes.computeIfAbsent(t.getMasterId(), k -> new ArrayList<>())
                            .add(new TimeRange(t.getStartsAt(), t.getEndsAt()));
                }
            }
            loaded[index] = new WindowOccupancy(bookings, notes);
        }
    }

    /** One loaded window: each master's bookings as {@code start, end} microsecond pairs, and notes. */
    private record WindowOccupancy(Map<UUID, long[]> bookings, Map<UUID, List<TimeRange>> notes) {
    }

    private static final long[] NO_BOOKINGS = new long[0];

    private static long[] interleave(Long[] starts, Long[] ends) {
        long[] pairs = new long[starts.length * 2];
        for (int i = 0; i < starts.length; i++) {
            pairs[2 * i] = starts[i];
            pairs[2 * i + 1] = ends[i];
        }
        return pairs;
    }

    private static Instant fromMicros(long epochMicros) {
        return Instant.EPOCH.plus(epochMicros, ChronoUnit.MICROS);
    }

    /**
     * Earliest instant a slot may start to be genuinely bookable. Delegates to
     * {@link BookingWindow#bookableCutoff(Clock)} — the SAME floor {@code BookingStartsAtValidator}
     * enforces on booking create and {@link TimeSlotCalculator#calculateAvailableSlots} applies when
     * generating the slot list, so what the API offers is exactly what it accepts.
     */
    private Instant bookableCutoff() {
        return BookingWindow.bookableCutoff(kyivClock);
    }

    // ── cache eviction ──────────────────────────────────────────────────────────────────────

    /**
     * Evicts one master's booking-availability caches by master prefix, after commit — the per-date slot
     * lists ({@code available-slots}, {@link #getAvailableSlots}), the {@code master-service-bookable}
     * verdict ({@link #hasBookableFutureSlot}) and the {@code master-bookable-days} calendar projection
     * ({@link #getBookableWorkingDays}). All three are keyed by a SpEL inline-list whose FIRST element is
     * the masterId ({@code {#masterId, #date, #masterServiceId}}, {@code {#masterId, #masterServiceId,
     * #from, #to}}, {@code {#masterId, #from, #to, #masterServiceId}} — a {@link List} at runtime), so
     * every key for this master is dropped, bounded to one master and never a blanket {@code clear()}
     * (Anti-Bug §F-6). Mirrors {@code MasterScheduleService#evictSlotsAfterCommit}.
     *
     * <p><b>Why {@code available-slots} is swept by MASTER and not by {@code (master, date, service)}.</b>
     * A master performs one service at a time, so a booking of service A consumes wall-clock time that
     * bounds the slots offered for EVERY other service B the same master performs — the A-shaped booking
     * shortens or deletes B's candidate slots on that date. Evicting only the booked service's key left
     * every OTHER service's cached list advertising a time that was already taken, for the full 60-second
     * TTL. Creation was still refused (the {@code existsOverlap} check plus the {@code bookings} GIST
     * exclusion on {@code (master_id, tstzrange(starts_at, ends_at))} — {@code V18__create_bookings.sql} —
     * return 409), so the defect was display-only and self-healing; it nonetheless offered a slot that
     * could not be booked, which is what this sweep removes.
     *
     * <p><b>Why the whole master and not just the written date.</b> Caffeine behind Spring's cache
     * abstraction supports no prefix/wildcard eviction, so the only mechanism available is the keyset scan
     * in {@link MasterCachePrefixEvictor} — and its predicate matches on a key PREFIX. Matching two
     * elements ({@code masterId} + {@code date}) would preserve the master's other dates, but it would also
     * make correctness depend on the caller deriving the same Kyiv-civil date the READ path keys on; the
     * booking-write call sites derived it with a bare {@code startsAt.toLocalDate()} (the date in whatever
     * offset the row came back in, not Kyiv), so a near-midnight booking evicted a key that never existed.
     * Dropping the date from the eviction predicate removes that failure mode by construction. The cost is
     * the master's other cached dates, which is bounded: {@code available-slots} is weight-bounded (80 000 units, ~2 500 realistic entries) across
     * ALL masters × dates × services, so one master's share is small, the booking write rate per master is
     * far below one per 60-second TTL, and the same write already sweeps the larger
     * {@code master-bookable-days} (2 000 entries) by master prefix for exactly this reason.
     *
     * <p>Called from every booking-write {@code afterCommit} hook — {@code BookingService} (create,
     * decline, complete, cancel, reschedule; {@code declineBookingForBatch} deliberately
     * does NOT, because its caller {@code ScheduleOverrideConflictService} issues ONE combined sweep for
     * the whole batch), {@code AppointmentService} and {@code AppointmentTransitionService}
     * (multi-service visits), {@code GuestBookingService} and {@code GuestVisitCancellationService} (LINK),
     * {@code BookingCancellationService} — from {@code MasterService} on master (de)activation, and from
     * {@code ServiceCatalogService} on service-definition mutations.
     *
     * <p>The keyset scan runs on the {@code cacheEvictionExecutor}, off the committing request thread
     * (Perf MEDIUM-3) — see {@link MasterCachePrefixEvictor}. Callers still invoke this from
     * {@code afterCommit}, so eviction can only ever happen AFTER the write is visible; the async hop can
     * delay it past commit, never move it before (Anti-Bug §F-2).
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public void evictMasterAvailabilityCaches(UUID masterId) {
        cacheEvictor.evictByMasterPrefix(masterId, BOOKING_WRITE_CACHES);
    }

    /**
     * Drops the period verdicts (phase 766) of several masters in one sweep, for a writer that evicts
     * the single-key verdict itself on the request thread: the key scan goes to the
     * {@code cacheEvictionExecutor}. Call after commit.
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public void evictMasterPeriodVerdicts(Collection<UUID> masterIds) {
        cacheEvictor.evictByMasterPrefixes(
                Set.copyOf(masterIds), BookingMasterService.BOOKABLE_ASSIGNMENTS_WINDOW_CACHE);
    }
}
