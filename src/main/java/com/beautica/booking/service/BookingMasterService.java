package com.beautica.booking.service;

import com.beautica.config.BookingSmsProperties;
import com.beautica.booking.dto.BookableMasterResponse;
import com.beautica.common.BookingWindow;
import com.beautica.common.DateRange;
import com.beautica.common.TimeZones;
import com.beautica.common.exception.NotFoundException;
import com.beautica.salon.repository.SalonRepository;
import com.beautica.service.entity.MasterServiceAssignment;
import com.beautica.service.entity.OwnerType;
import com.beautica.service.entity.ServiceDefinition;
import com.beautica.service.repository.BookableAssignmentDurationRow;
import com.beautica.service.repository.MasterServiceRepository;
import com.beautica.service.repository.ServiceRepository;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.LocalDate;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;

/**
 * Resolves which of a salon's masters are actually bookable for a given service (Phase 23.x —
 * {@code GET /salons/{salonId}/services/{serviceDefId}/masters}).
 *
 * <p><b>Why this exists.</b> {@code ServiceCatalogService} (the service/assignment CRUD) stops at
 * "{@code is_active} + active assignment" — it never checks whether the master can actually be
 * booked. That gap let a master with no usable schedule, or one whose calendar is fully booked out
 * across the entire horizon, appear as a selectable booking target whose slot picker then shows
 * nothing free. This service closes that gap for the booking-selection flow and for the client view
 * of a master's services ({@link #getBookableAssignmentIds}). The public salon roster is NOT gated
 * here: it lists masters by the cheap structural rule ({@code MasterBookabilitySql}, via
 * {@code MasterService#getMastersByPage}), so a fully booked master stays listed.
 *
 * <p><b>Bookability gate: the single shared free-slot verdict.</b> A candidate is "bookable" only
 * if {@link SlotCalculationService#hasBookableFutureSlot} — active assignment, active master, a
 * usable schedule in the booking window, AND ≥1 FREE FUTURE slot (existing CONFIRMED
 * bookings subtracted; slot start ≥ now + {@link BookingWindow#MIN_MINUTES_AHEAD}). This
 * is the exact same verdict the salon catalogue uses
 * ({@code ServiceCatalogService#getSalonServiceCatalog} via
 * {@link SlotCalculationService#filterBookableAssignmentsBatch}), computed from the exact same
 * effective-day resolver and {@code TimeSlotCalculator} subtraction that
 * {@link SlotCalculationService#getAvailableSlots} exposes — so the master list, the catalogue, and
 * the slot picker can never disagree on whether a master is bookable. Salon master rosters are small
 * (a handful of candidates per salon, not caller-controlled), so resolving each candidate is
 * acceptable — {@link SlotCalculationService#hasBookableFutureSlot} short-circuits the day-walk at
 * the first free slot AND is cached ({@code master-service-bookable}, 60s TTL, {@code sync=true}),
 * evicted by master prefix on every schedule write and every booking write.
 *
 * <p><b>DoS posture (security follow-up).</b> This endpoint is {@code permitAll} (unauthenticated
 * browsing before a client commits to signing up — see {@code SecurityConfig}). It does not create a
 * disproportionate amplification surface: (1) the candidate roster size per request is bounded by how
 * many masters a single salon assigns to a single service (small, not attacker-supplied); (2) the
 * salon and service ids needed are already discoverable through other {@code permitAll} catalog
 * reads, so this grants no new enumeration capability; (3) the short-circuit means the common case
 * (a master with near-term free slots) resolves in a handful of date-folds rather than the full
 * horizon walk; and (4) the {@code master-service-bookable} cache gives repeated probing of the same
 * master within the 60s TTL a cache hit, not a repeated DB resolution. No additional rate limiting
 * was added — Bucket4j is reserved for {@code /auth/*}.
 *
 * <p>The horizon mirrors {@code app.booking.max-days-ahead} (default 730 days) — the maximum
 * lead time a booking can ever be created for, so checking bookability further out would find slots a
 * client could never actually book against.
 */
@Service
public class BookingMasterService {

    /**
     * Cache backing {@link #getBookableAssignmentIds}; registered in {@code CacheConfig}, evicted by
     * master-prefix sweep ({@code SlotCalculationService}, {@code MasterScheduleService}) and by
     * {@code ServiceCatalogService} on assignment writes.
     */
    public static final String BOOKABLE_ASSIGNMENTS_CACHE = "master-bookable-assignments";

    /**
     * The {@link #BOOKABLE_ASSIGNMENTS_CACHE} verdict limited to a period of days (phase 766), keyed
     * {@code [masterId, from, to]}. Its own cache so that dated verdicts never push out the normal
     * ones; the master id comes first, so the same by-master sweeps evict it.
     */
    public static final String BOOKABLE_ASSIGNMENTS_WINDOW_CACHE = "master-bookable-assignments-window";

    private final SalonRepository salonRepository;
    private final ServiceRepository serviceRepository;
    private final MasterServiceRepository masterServiceRepository;
    private final SlotCalculationService slotCalculationService;
    private final Clock kyivClock;
    private final BookingSmsProperties bookingProperties;

    public BookingMasterService(
            SalonRepository salonRepository,
            ServiceRepository serviceRepository,
            MasterServiceRepository masterServiceRepository,
            SlotCalculationService slotCalculationService,
            Clock clock,
            BookingSmsProperties bookingProperties) {
        this.bookingProperties = bookingProperties;
        this.salonRepository = salonRepository;
        this.serviceRepository = serviceRepository;
        this.masterServiceRepository = masterServiceRepository;
        this.slotCalculationService = slotCalculationService;
        this.kyivClock = clock.withZone(TimeZones.KYIV);
    }

    /**
     * Ids of {@code masterId}'s {@code master_services} rows that pass the strict free-slot verdict —
     * the client view of {@code GET /masters/{id}/services} ({@code MasterServiceBookabilityFilter}).
     * Candidates from {@link MasterServiceRepository#findBookableAssignmentDurationsByMasterIds} (the
     * master-scoped sibling of the salon catalogue finder, same ownership rule) through the single
     * {@link SlotCalculationService#filterBookableDurationsBatch} call — the catalogue's verdict
     * (the duration-row overload of the same gate).
     *
     * <p><b>Cached (perf + security audit 2026-10-05, finding 2).</b> The caller backs a
     * {@code permitAll} read, and the batch walks up to the booking horizon (730 days by default) for a master with no
     * free day — uncached, a crawler sweeping master ids drove that walk once per request. Cached in
     * {@value #BOOKABLE_ASSIGNMENTS_CACHE} keyed {@code [masterId]} (60-sec TTL, {@code sync=true} —
     * §F-7). The key is a one-element SpEL list on purpose: every per-master slot cache is keyed by a
     * list whose FIRST element is the master id, so this cache rides the SAME afterCommit by-master
     * sweeps — {@code SlotCalculationService#evictMasterAvailabilityCaches} (every booking
     * create/cancel/transition, unassign, definition deactivation, master (de)activation) and
     * {@code MasterScheduleService}'s schedule-write sweep — with no parallel eviction wiring; the
     * assignment writes that add a bookable row evict the key directly with
     * {@code masterServices} ({@code ServiceCatalogService#evictMasterServicesCache}).
     */
    @Transactional(readOnly = true)
    @Cacheable(value = BOOKABLE_ASSIGNMENTS_CACHE, key = "{#masterId}", sync = true)
    public Set<UUID> getBookableAssignmentIds(UUID masterId) {
        return computeBookableAssignmentIds(List.of(masterId)).get(masterId);
    }

    /**
     * The {@value #BOOKABLE_ASSIGNMENTS_CACHE} key for {@code masterId} — equal (by the
     * {@link List} contract) to the one-element list the {@code {#masterId}} SpEL key of
     * {@link #getBookableAssignmentIds} produces. Exposed so the bulk reader
     * ({@code StrictBookableResolver}, search SRCH-30/31) reads and fills the SAME entries this
     * method caches and the by-master sweeps evict; the key format stays owned here.
     */
    public static Object bookableAssignmentsCacheKey(UUID masterId) {
        return List.of(masterId);
    }

    /** The {@value #BOOKABLE_ASSIGNMENTS_WINDOW_CACHE} key; {@code period} must be closed. */
    public static Object bookableAssignmentsWindowCacheKey(UUID masterId, DateRange period) {
        return List.of(masterId, period.from(), period.to());
    }

    /**
     * Uncached multi-master form of {@link #getBookableAssignmentIds}: every requested master
     * maps to its strict bookable assignment ids (an empty set when none pass) — ONE candidate
     * load plus ONE {@link SlotCalculationService#filterBookableDurationsBatch} call for the
     * whole set, the same verdict by construction (the single-master method delegates here).
     * Callers own caching; see {@link #bookableAssignmentsCacheKey}.
     *
     * <p>Candidates are the narrow {@link BookableAssignmentDurationRow} projection, bound as ONE
     * {@code uuid[]} (B523 perf fix): a cold search resolve sends up to 2 000 masters here, and the
     * former managed-entity graph dominated its cost. The gate reads only the duration columns.
     */
    @Transactional(readOnly = true)
    public Map<UUID, Set<UUID>> computeBookableAssignmentIds(Collection<UUID> masterIds) {
        return computeAssignmentIds(masterIds, slotCalculationService::filterBookableDurationsBatch);
    }

    /**
     * {@link #computeBookableAssignmentIds(Collection)} limited to the days of {@code period} (both
     * inclusive, {@code to} required): an assignment passes when it has a free time on one of them.
     * Same candidates, same verdict, same statements.
     */
    @Transactional(readOnly = true)
    public Map<UUID, Set<UUID>> computeBookableAssignmentIds(Collection<UUID> masterIds, DateRange period) {
        Objects.requireNonNull(period.to(), "period must be closed");
        return computeAssignmentIds(masterIds,
                rows -> slotCalculationService.filterBookableDurationsBatch(rows, period.from(), period.to()));
    }

    private Map<UUID, Set<UUID>> computeAssignmentIds(
            Collection<UUID> masterIds,
            UnaryOperator<Map<UUID, List<BookableAssignmentDurationRow>>> gate) {
        Map<UUID, Set<UUID>> result = new LinkedHashMap<>();
        if (masterIds.isEmpty()) {
            return result;
        }
        Map<UUID, List<BookableAssignmentDurationRow>> candidatesByMaster = masterServiceRepository
                .findBookableAssignmentDurationsByMasterIds(masterIds.toArray(UUID[]::new)).stream()
                .collect(Collectors.groupingBy(BookableAssignmentDurationRow::getMasterId));
        Map<UUID, List<BookableAssignmentDurationRow>> gated = candidatesByMaster.isEmpty()
                ? Map.of()
                : gate.apply(candidatesByMaster);
        for (UUID masterId : masterIds) {
            result.put(masterId, gated.getOrDefault(masterId, List.of()).stream()
                    .map(BookableAssignmentDurationRow::getAssignmentId)
                    .collect(Collectors.toUnmodifiableSet()));
        }
        return result;
    }

    /**
     * Returns the masters bookable for {@code serviceDefId} within {@code salonId}: active,
     * actively assigned to the service, and schedule-usable (see class Javadoc). An empty result
     * is a valid outcome (200 with {@code []}) — it is NOT a 404; only a missing/inactive salon
     * or a service definition that does not resolve to an active SALON-owned service within
     * {@code salonId} are 404s.
     *
     * @throws NotFoundException if {@code salonId} does not resolve to an active salon, or if
     *                           {@code serviceDefId} does not resolve to an active service
     *                           definition owned by that salon
     */
    @Transactional(readOnly = true)
    public List<BookableMasterResponse> getBookableMasters(UUID salonId, UUID serviceDefId) {
        if (!salonRepository.existsByIdAndIsActiveTrue(salonId)) {
            throw new NotFoundException("Salon not found: " + salonId);
        }

        ServiceDefinition serviceDef = serviceRepository.findById(serviceDefId)
                .orElseThrow(() -> new NotFoundException("Service not found: " + serviceDefId));
        // A wrong-salon or deactivated service resolves to the same 404 as "not found" —
        // distinguishing them would let a caller probe which service ids exist elsewhere
        // (mirrors the existence-oracle avoidance pattern used throughout this codebase).
        if (serviceDef.getOwnerType() != OwnerType.SALON
                || !serviceDef.getOwnerId().equals(salonId)
                || !serviceDef.isActive()) {
            throw new NotFoundException("Service not found: " + serviceDefId);
        }

        List<MasterServiceAssignment> candidates =
                masterServiceRepository.findBookableAssignmentsBySalonAndServiceDef(salonId, serviceDefId);
        if (candidates.isEmpty()) {
            return List.of();
        }

        LocalDate from = LocalDate.now(kyivClock);
        LocalDate to = from.plusDays(bookingProperties.getMaxDaysAhead());

        return candidates.stream()
                // Pass the already JOIN-FETCHed assignment as `preloaded` so a cache MISS reuses it
                // instead of re-issuing findByMasterIdAndIdWithGraph (Perf #4). It is not part of the
                // cache key, so the cached verdict is shared with entity-less callers.
                .filter(assignment -> slotCalculationService.hasBookableFutureSlot(
                        assignment.getMaster().getId(), assignment.getId(), assignment, from, to))
                .map(BookableMasterResponse::from)
                .toList();
    }
}
