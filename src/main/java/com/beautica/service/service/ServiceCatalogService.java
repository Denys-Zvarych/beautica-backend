package com.beautica.service.service;

import com.beautica.booking.dto.SalonServiceMasterRef;
import com.beautica.booking.repository.BookingRepository;
import com.beautica.common.exception.BusinessException;
import com.beautica.common.exception.ServiceUnavailableMessages;
import com.beautica.common.exception.DuplicateServiceException;
import com.beautica.common.exception.ForbiddenException;
import com.beautica.common.exception.NotFoundException;
import com.beautica.master.entity.Master;
import com.beautica.master.entity.MasterType;
import com.beautica.master.repository.MasterRepository;
import com.beautica.master.service.MasterSearchVisibilityGuard;
import com.beautica.salon.repository.SalonRepository;
import com.beautica.service.dto.AssignServiceToMasterRequest;
import com.beautica.service.dto.BulkCreateServicesRequest;
import com.beautica.service.dto.BulkServiceItemRequest;
import com.beautica.service.dto.CatalogCategoryResponse;
import com.beautica.service.dto.CreateServiceDefinitionRequest;
import com.beautica.service.dto.MasterServiceBand;
import com.beautica.service.dto.MasterServiceResponse;
import com.beautica.service.dto.SalonCatalogSnapshot;
import com.beautica.service.dto.SalonServiceCatalogResponse;
import com.beautica.service.dto.SalonServiceCategoryGroup;
import com.beautica.service.dto.ServiceDefinitionResponse;
import com.beautica.service.dto.ServiceNameConstraints;
import com.beautica.service.dto.ServicePricing;
import com.beautica.service.dto.PlatformServiceTypeResponse;
import com.beautica.service.dto.ServiceTypeResponse;
import com.beautica.service.dto.SuggestServiceTypeRequest;
import com.beautica.service.dto.UpdateMasterServiceBandRequest;
import com.beautica.service.dto.UpdateServiceDefinitionRequest;
import com.beautica.service.entity.MasterServiceAssignment;
import com.beautica.service.entity.OwnerType;
import com.beautica.service.entity.PlatformCategory;
import com.beautica.service.entity.PriceType;
import com.beautica.service.entity.ServiceDefinition;
import com.beautica.service.entity.ServiceType;
import com.beautica.service.repository.ActiveDuplicateProjection;
import com.beautica.service.repository.MasterServiceRepository;
import com.beautica.service.repository.PlatformCategoryRepository;
import com.beautica.service.repository.SalonBulkSetupCandidate;
import com.beautica.service.repository.ServiceRepository;
import com.beautica.service.repository.ServiceTypeRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cache.CacheManager;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;


import java.math.BigDecimal;
import java.text.Normalizer;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.StringJoiner;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

@Service
@Slf4j
@RequiredArgsConstructor
public class ServiceCatalogService {

    /**
     * Phase 391 audit — cache backing {@link #getSalonCatalogSnapshot}, keyed {@code salonId}; registered in
     * {@code CacheConfig} and evicted together with {@code salon-service-catalog} by {@link SalonCatalogCacheEvictor}.
     */
    public static final String SALON_CATALOG_SNAPSHOT_CACHE = "salon-catalog-snapshot";

    /**
     * Name of the partial unique index added in V233 (phase 464, replacing V121's) that enforces one
     * ACTIVE copy per {@code (owner_type, owner_id, service_type_id, base_duration_minutes,
     * lower(btrim(name)))}. Matched against the DB's constraint-violation report to translate it
     * into a {@link DuplicateServiceException}.
     */
    private static final String DUPLICATE_SERVICE_INDEX = "ux_service_def_owner_type_duration_name_active";
    /** {@code service_definitions.name} column length ({@code @Column(length = 100)}). */
    private static final int MAX_SERVICE_NAME_LENGTH = 100;
    /** {@code service_type_suggestions.suggested_name} column cap (= the DTO's {@code @Size(max = 255)}). */
    private static final int MAX_SUGGESTED_NAME_LENGTH = 255;
    private static final Pattern ALLOWED_NAME_PATTERN =
            Pattern.compile(ServiceNameConstraints.ALLOWED_NAME_REGEX);
    private static final Pattern SPACE_RUN = Pattern.compile(" {2,}");
    /** U+2116 — kept through NFKC by {@link #nfkcKeepingNumeroSign}. */
    private static final String NUMERO_SIGN = "\u2116";

    private final ServiceRepository serviceRepository;
    private final MasterServiceRepository masterServiceRepository;
    private final SalonRepository salonRepository;
    private final MasterRepository masterRepository;
    private final CatalogCategoryLookup catalogCategoryLookup;
    private final PlatformCategoryRepository platformCategoryRepository;
    private final PlatformCategoryOrderLookup platformCategoryOrderLookup;
    private final ServiceTypeSuggestionService serviceTypeSuggestionService;
    private final ServiceTypeLookup serviceTypeLookup;
    private final ServiceTypeSearchService serviceTypeSearchService;
    private final ServiceTypeRepository serviceTypeRepository;
    private final CacheManager cacheManager;
    // NOTE (2026-09-13 audit, Q18/Q19): the MasterCachePrefixEvictor collaborator that used to sit
    // here is GONE. Phase 307 MEDIUM-3 retired this class's only synchronous, direct-call use of it
    // (evictAvailableSlotsCache / doEvictAvailableSlots) — the off-thread sweep behind
    // evictBookableFutureSlotsCache already covers "available-slots" as a superset
    // (SlotCalculationService#BOOKING_WRITE_CACHES) — after which the field was a never-read
    // @RequiredArgsConstructor parameter kept only to avoid touching construction sites. It was
    // also the ONE dead test mock that genuinely could not be deleted on its own (removing it under
    // @InjectMocks injects null for the parameter), so deleting the parameter itself is what
    // actually resolves it. Do not re-add it: an eviction this class needs goes through
    // evictBookableFutureSlotsCache, not a second synchronous keyset scan on the committing thread.
    private final com.beautica.common.security.AuthorizationService authz;
    private final com.beautica.booking.service.SlotCalculationService slotCalculationService;
    private final SalonCatalogCacheEvictor salonCatalogCacheEvictor;
    // Phase 380 D6: the public master booking page lists services and `bookable`.
    private final com.beautica.common.cache.MasterProfileCacheEvictor masterProfileCacheEvictor;
    // Clears discovery search only when an assignment write flips a master's search membership
    // (audit 2026-10-05, finding 1) — never on band, photo or definition-content edits.
    private final MasterSearchVisibilityGuard searchVisibilityGuard;
    private final ServicePhotoBlobPurger servicePhotoBlobPurger;
    // Phase 307 D4 — the per-assignment future-CONFIRMED-booking guard on unassignServiceFromMaster.
    // Direct cross-feature repository injection, matching this class's existing MasterRepository/
    // SalonRepository fields above rather than a new booking-service seam (REUSE-FIRST — no new
    // booking-service method exists or is needed for a single COUNT read).
    private final BookingRepository bookingRepository;
    // Phase 307 D4 (anti-bug §G) — never Instant.now()/OffsetDateTime.now() directly; the "now"
    // boundary for the future-booking scan must be pinned through the injected Clock so tests can
    // control it.
    private final Clock clock;
    // Fills the flush-time DUPLICATE_SERVICE 409 (name + existingServiceDefId) from the committed
    // winner, in its own REQUIRES_NEW transaction when a pooled connection is idle — see
    // flushTranslatingDuplicateViolation.
    private final DuplicateServiceCopyLookup duplicateServiceCopyLookup;

    @Transactional
    public ServiceDefinitionResponse addServiceToSalon(
            UUID salonId,
            CreateServiceDefinitionRequest request) {

        if (!salonRepository.existsById(salonId)) {
            throw new NotFoundException("Salon not found");
        }

        validateCategoryActive(request.category());

        ServiceType serviceType = resolveRequiredServiceType(request.serviceTypeId(), request.category());
        String name = resolveCreateName(request.name(), serviceType);

        // One extra SELECT on the success path, accepted deliberately so the conflict can carry
        // existingServiceDefId — the lazy "look it up in the catch" alternative needs
        // REQUIRES_NEW (the violation aborts the tx). Rationale in full on the method.
        assertNoActiveDuplicate(OwnerType.SALON, salonId, serviceType,
                request.baseDurationMinutes(), name, null);

        ServiceDefinition definition = ServiceDefinition.builder()
                .ownerType(OwnerType.SALON)
                .ownerId(salonId)
                .name(name)
                .description(request.description())
                .category(request.category())
                .baseDurationMinutes(request.baseDurationMinutes())
                .bufferMinutesAfter(request.bufferMinutesAfter())
                .isActive(true)
                .build();

        applyPriceMode(definition, request.priceType(), request.price(), request.priceMin(), request.priceMax());
        definition.setServiceType(serviceType);

        ServiceDefinition saved = persistDefinition(definition);
        // A new SALON-owned definition has no assignment yet (not bookable), but evict the salon
        // catalogue for consistency with the other mutation sites (perf/security #2) — cheap per-key.
        evictSalonCatalogAfterCommit(salonId);
        return ServiceDefinitionResponse.from(saved);
    }

    @Transactional
    public MasterServiceResponse assignServiceToMaster(
            UUID actorId,
            UUID salonId,
            UUID masterId,
            AssignServiceToMasterRequest request) {

        // Defense-in-depth (Phase 345 audit) — re-prove the controller's
        // @PreAuthorize("@authz.canManageSalon(...)") gate from the caller-supplied actorId before
        // loading anything, exactly as unassignServiceFromMaster / bulkCreateSalonMasterServices do.
        // Memoised: the SpEL gate's owner read is not repeated.
        authz.enforceCanManageSalon(actorId, salonId);

        // Type-agnostic: accepts SALON_MASTER, SALON_OWNER, and INDEPENDENT_MASTER rows equally.
        // A SALON_OWNER-type master row has salon_id = the owner's salon, so the salon-membership
        // check at line ~92 resolves true for owner-as-master without any special-casing.
        Master master = masterRepository.findById(masterId)
                .orElseThrow(() -> new NotFoundException("Master not found: " + masterId));

        if (master.getSalon() == null || !master.getSalon().getId().equals(salonId)) {
            throw new ForbiddenException("Access denied");
        }
        // Phase 345 — the salon owner's own row is the owner's alone (a SALON_ADMIN is 403 here).
        authz.enforceOwnerMasterRowWritableByOwnerOnly(actorId, master);

        ServiceDefinition serviceDef = serviceRepository.findByIdWithServiceType(request.serviceDefId())
                .orElseThrow(() -> new NotFoundException("Service definition not found: " + request.serviceDefId()));

        if (serviceDef.getOwnerType() != OwnerType.SALON || !serviceDef.getOwnerId().equals(salonId)) {
            throw new ForbiddenException("Service definition does not belong to this salon");
        }

        // Phase 313 D1 — a deactivated definition is 404, indistinguishable from a nonexistent
        // one. MUST run after the ownership check above so a caller probing another salon's ids
        // still gets 403, not a 404 that would confirm the id exists. This checks
        // service_definitions.is_active — a different column, on a different table, from the
        // master_services.is_active read a few lines below (Phase 307 D6's reactivation branch);
        // conflating the two breaks MasterServiceUnassignIT case 8.
        if (!serviceDef.isActive()) {
            throw new NotFoundException("Service definition not found: " + request.serviceDefId());
        }

        MasterSearchVisibilityGuard.Snapshot searchBefore = searchVisibilityGuard.capture(List.of(masterId));

        // Phase 307 D6 — ACTIVE-agnostic lookup, not existsByMasterIdAndServiceDefinitionId:
        // master_services' UNIQUE (master_id, service_def_id) is NOT partial, so an existing
        // INACTIVE row (the master previously unassigned this exact service via
        // unassignServiceFromMaster) must be REACTIVATED here, not treated as "already assigned"
        // (wrong — the caller can plainly see it is not) nor left for a plain INSERT to hit at
        // flush (a 500-flavoured opaque 409, not this endpoint's clean one).
        Optional<MasterServiceAssignment> existingAssignment = masterServiceRepository
                .findByMasterIdAndServiceDefinitionId(masterId, request.serviceDefId());

        MasterServiceAssignment saved;
        if (existingAssignment.isPresent() && existingAssignment.get().isActive()) {
            // Phase 313 D2 — typed, matching the bulk and independent-master paths: same
            // constructor, same GlobalExceptionHandler arm, same 409 DuplicateServiceErrorResponse
            // body, same data.code == DUPLICATE_SERVICE. No parallel mechanism.
            throw new DuplicateServiceException(serviceDef.getName(), serviceDef.getId());
        } else if (existingAssignment.isPresent()) {
            // Phase 312 D1/D2 — the request's own @AssertTrue (MasterServiceBand.isLegal) has
            // already refused a partial or incoherent band before this method runs; write the
            // complete triple together so a reactivated row can never carry a bare
            // price_override, which V165's chk_master_service_price_mode would refuse at flush
            // (the 311/312 merge-unit hazard).
            MasterServiceAssignment existing = existingAssignment.get();
            existing.setActive(true);
            existing.setPriceTypeOverride(request.priceType());
            existing.setPriceOverride(request.priceOverride());
            existing.setPriceMaxOverride(request.priceMax());
            existing.setDurationOverrideMinutes(request.durationOverrideMinutes());
            saved = existing;
        } else {
            MasterServiceAssignment assignment = MasterServiceAssignment.builder()
                    .master(master)
                    .serviceDefinition(serviceDef)
                    .priceTypeOverride(request.priceType())
                    .priceOverride(request.priceOverride())
                    .priceMaxOverride(request.priceMax())
                    .durationOverrideMinutes(request.durationOverrideMinutes())
                    .isActive(true)
                    .build();

            saved = masterServiceRepository.save(assignment);
        }

        // PERF-M2: keep the pre-computed min_effective_price in sync so the
        // search index reflects the new assignment immediately on next cache miss.
        masterRepository.refreshMinEffectivePrice(masterId);
        // A master's first bookable service can make them (or their salon) discoverable.
        searchVisibilityGuard.clearSearchCachesIfFlipped(searchBefore);

        // Evict after commit so a parallel reader cannot repopulate the cache with
        // the pre-insert DB snapshot between eviction and commit (anti-bug §F).
        evictMasterServicesCache(masterId, master.getBookingSlug());
        // A new assignment can make a previously-unbookable SALON service appear in the catalogue
        // (perf/security #2): evict this salon's catalogue.
        evictSalonCatalogAfterCommit(salonId);

        return MasterServiceResponse.from(saved);
    }

    /**
     * Edits ONE master's OWN price band and/or duration override on ONE assignment (Phase 311) —
     * the only {@code PATCH}/{@code PUT} anywhere on {@code master_services}. Mirrors the
     * assign/unassign pair's URL and lookup: same natural key {@code (masterId, serviceDefId)},
     * same {@link MasterServiceRepository#findByMasterIdAndServiceDefinitionId} finder, same
     * ownership re-checks as {@link #assignServiceToMaster} (D1 — no new repository method).
     *
     * <p><b>D2 — all-or-nothing.</b> {@code request}'s bean validation (its {@code @AssertTrue}
     * methods, calling {@link MasterServiceBand#isLegal}) has already refused a partial or
     * incoherent band before this method runs; this method only decides WHICH of the three
     * mutually-exclusive shapes the request represents:
     * <ul>
     *   <li>{@code clearBand = true} — reverts to Inherited: all three band columns NULL.</li>
     *   <li>Any of {@code priceType}/{@code price}/{@code priceMax} present — the master's own,
     *       already-validated band; all three columns are written together.</li>
     *   <li>Neither — the band is left byte-for-byte untouched (D4's "null means unchanged").</li>
     * </ul>
     * {@code durationOverrideMinutes}/{@code clearDurationOverride} are resolved independently
     * (D2 — duration carries no shape and no ceiling).
     *
     * <p><b>D5 — service-layer defense-in-depth.</b> {@link AuthorizationService
     * #enforceCanEditMasterServiceBand} re-proves the controller's {@code @PreAuthorize} grant
     * before anything is loaded, exactly as {@link #assignServiceToMaster}'s own
     * {@code masterBelongsToSalon} re-check and {@link #deactivateServiceDefinition}'s
     * {@code enforceCanManageServiceDefinition} never trust the SpEL gate alone.
     *
     * <p><b>D10 — bookings are never touched, and never block.</b> Unlike
     * {@link #unassignServiceFromMaster}, there is no future-{@code CONFIRMED}-booking guard: a
     * booking's frozen {@code priceAtBooking}/{@code priceMaxAtBooking} are snapshots the locked
     * product decision forbids re-deriving, so an existing booking is simply irrelevant to this
     * write.
     *
     * <p><b>D11 — eviction is conditional, not blanket.</b> {@code masterServices} and
     * {@code salon-service-catalog} evict unconditionally (any band or duration change can move
     * what those caches serve); {@code available-slots}/bookable-verdict evicts ONLY when the
     * duration actually changed (a band-only edit does not feed slot maths); and
     * {@code masters.min_effective_price} refreshes ONLY when the resolved floor actually changed
     * (a RANGE ceiling moving alone does not). Both conditionals compare the RESOLVED value
     * before/after, not merely "was a field present in the request" — a request that happens to
     * restate the current value must not trigger a needless sweep.
     *
     * @throws NotFoundException  if no ACTIVE assignment exists for {@code (masterId, serviceDefId)}
     * @throws ForbiddenException if the actor cannot manage {@code salonId} or {@code masterId}
     *                            is not in it — a {@code SALON_MASTER} is always denied (Phase 463)
     */
    @Transactional
    public MasterServiceResponse updateMasterServiceBand(
            UUID actorId,
            UUID salonId,
            UUID masterId,
            UUID serviceDefId,
            UpdateMasterServiceBandRequest request) {

        // D5 defense-in-depth — re-prove the SpEL gate before loading anything (mirrors
        // deactivateServiceDefinition's enforceCanManageServiceDefinition idiom; actorId is
        // resolved by the controller via AuthenticationUtils.userId, same as that method).
        authz.enforceCanEditMasterServiceBand(actorId, salonId, masterId);

        MasterServiceAssignment assignment = masterServiceRepository
                .findByMasterIdAndServiceDefinitionId(masterId, serviceDefId)
                .filter(MasterServiceAssignment::isActive)
                .orElseThrow(() -> new NotFoundException(
                        "No active assignment for master " + masterId + " and service " + serviceDefId));

        Master master = assignment.getMaster();
        if (master.getSalon() == null || !master.getSalon().getId().equals(salonId)) {
            throw new ForbiddenException("Access denied");
        }
        // Phase 345 — the salon owner's own row is the owner's alone (a SALON_ADMIN is 403 here).
        authz.enforceOwnerMasterRowWritableByOwnerOnly(actorId, master);
        ServiceDefinition serviceDef = assignment.getServiceDefinition();
        if (serviceDef.getOwnerType() != OwnerType.SALON || !serviceDef.getOwnerId().equals(salonId)) {
            throw new ForbiddenException("Service definition does not belong to this salon");
        }

        // D11 — capture the RESOLVED floor/duration before mutating, so the eviction/refresh
        // conditionals below compare actual values, not merely "was a field present".
        BigDecimal floorBefore = ServicePricing.effectivePriceOf(assignment);
        Integer durationBefore = assignment.getDurationOverrideMinutes();

        boolean bandFieldsPresent = request.priceType() != null
                || request.price() != null
                || request.priceMax() != null;
        if (Boolean.TRUE.equals(request.clearBand())) {
            // D2 — revert to Inherited: all three columns NULL, tracking the definition again.
            assignment.setPriceTypeOverride(null);
            assignment.setPriceOverride(null);
            assignment.setPriceMaxOverride(null);
        } else if (bandFieldsPresent) {
            // Already proven legal by the request's own bean validation (MasterServiceBand
            // .isLegal, via its @AssertTrue methods) — write the complete, own band atomically.
            assignment.setPriceTypeOverride(request.priceType());
            assignment.setPriceOverride(request.price());
            assignment.setPriceMaxOverride(request.priceMax());
        }
        // else: band untouched (D4 — null means "leave unchanged").

        if (Boolean.TRUE.equals(request.clearDurationOverride())) {
            assignment.setDurationOverrideMinutes(null);
        } else if (request.durationOverrideMinutes() != null) {
            assignment.setDurationOverrideMinutes(request.durationOverrideMinutes());
        }
        // else: duration untouched.

        BigDecimal floorAfter = ServicePricing.effectivePriceOf(assignment);
        Integer durationAfter = assignment.getDurationOverrideMinutes();

        // S4 (2026-09-13 audit) — only the salon owner or a SALON_ADMIN of the salon may write this
        // row (Phase 463 reversed Phase 311 D5: a SALON_MASTER never edits their own band), and
        // the write immediately moves PUBLIC state: the salon-catalogue price hull and, when the
        // floor moves, masters.min_effective_price (the search band). Without this line there is no
        // record of WHICH actor moved a salon's advertised price. IDs and numbers only — this
        // endpoint carries no free text and no PII, and none may be added here (§I).
        log.info("master service band changed actor={} salon={} master={} serviceDef={} "
                        + "floor {}->{} duration {}->{}",
                actorId, salonId, masterId, serviceDefId,
                floorBefore, floorAfter, durationBefore, durationAfter);

        // D11 — always: the band or duration may have changed what these caches serve.
        evictMasterServicesCache(masterId, master.getBookingSlug());
        evictSalonCatalogAfterCommit(salonId);
        // D11 — conditional: duration feeds slot maths, a band-only change does not.
        if (!Objects.equals(durationBefore, durationAfter)) {
            evictBookableFutureSlotsCache(List.of(masterId));
        }
        // D11 — conditional: min_effective_price is keyed off the floor alone; a RANGE ceiling
        // moving without the floor moving does not require a refresh.
        if (bigDecimalChanged(floorBefore, floorAfter)) {
            masterRepository.refreshMinEffectivePrice(masterId);
        }

        return MasterServiceResponse.from(assignment);
    }

    /** Null-safe, scale-insensitive BigDecimal inequality — {@code compareTo}, never {@code equals}. */
    private static boolean bigDecimalChanged(BigDecimal before, BigDecimal after) {
        if (before == null || after == null) {
            return !Objects.equals(before, after);
        }
        return before.compareTo(after) != 0;
    }

    /**
     * Unassigns ONE master from ONE service — the surgical, per-master counterpart of
     * {@link #deactivateServiceDefinition}, which removes a service from the WHOLE salon (every
     * master performing it, at once). Different row, different blast radius; neither replaces the
     * other (Phase 307).
     *
     * <p><b>Soft unassign only (D1).</b> {@code UPDATE master_services SET is_active = false},
     * never a row delete: {@code bookings.master_service_id} has no {@code ON DELETE} clause, so a
     * hard delete of a row carrying any booking — past or future — would abort with a foreign-key
     * violation instead of silently losing booking history. Every past booking keeps resolving its
     * service, provider and {@code price_at_booking} through the row exactly as before.
     *
     * <p><b>The shared {@link ServiceDefinition} is NEVER touched (D2).</b> Unassigning the last
     * master leaves it active and salon-owned with zero active assignments; it falls out of the
     * public catalogue on its own, by condition 3 of the Phase 305 D2 rule. Deactivating it here
     * would be a hidden salon-wide mutation triggered by a per-master action — rejected.
     *
     * <p><b>Refuses with {@code 409} when a future {@code CONFIRMED} booking still runs through
     * this exact assignment (D4) — nothing is written.</b> This is the shipping contract, not a
     * placeholder: Phase 308, which would replace the refusal with a cancel-and-notify cascade,
     * was deferred by the user on 2026-09-08. The count is scoped to THIS {@code master_services}
     * row, never to the master as a whole — a future booking for a DIFFERENT service the same
     * master performs must not block.
     *
     * <p>A second unassign of an already-inactive pair is a plain {@code 404} — idempotent by row
     * state, no write (D7).
     *
     * <p>{@code masterId} is the {@code masters} row primary key, NOT a {@code userId}, resolved
     * the same way {@link #assignServiceToMaster} resolves it. The manual
     * {@code masterBelongsToSalon} re-check below mirrors that method's own defense-in-depth
     * idiom: the controller's {@code @PreAuthorize} SpEL gate is never trusted alone.
     *
     * <p>The resolved assignment's {@link ServiceDefinition} is also re-checked against
     * {@code salonId} (same {@code ownerType}/{@code ownerId} check {@link #assignServiceToMaster}
     * already performs). The write-path invariant means a {@code master_services} row can only ever
     * link a master to a same-salon definition, so this branch is unreachable today — it exists so
     * this method is not the one place in the class relying on that invariant with no check of its
     * own.
     *
     * @throws NotFoundException  if the master does not exist, or no ACTIVE assignment exists for
     *                             this (master, serviceDef) pair
     * @throws ForbiddenException if the master does not belong to {@code salonId}
     * @throws BusinessException  (409) if a future CONFIRMED booking exists for this assignment
     */
    @Transactional
    public void unassignServiceFromMaster(UUID actorId, UUID salonId, UUID masterId, UUID serviceDefId) {

        // Defense-in-depth (2026-09-13 audit, S1) — re-prove the controller's
        // @PreAuthorize("@authz.canManageSalon(...)") gate from the caller-supplied actorId before
        // loading anything, exactly as updateMasterServiceBand / deactivateServiceDefinition /
        // getSalonMasterServices already do. The tenant re-checks below (master -> salon,
        // definition -> salon) validate the OBJECT; this validates the ACTOR, and only the SpEL
        // gate did that until now.
        authz.enforceCanManageSalon(actorId, salonId);

        // MEDIUM-1/2 (Phase-307 perf audit) — one JOIN-FETCH query resolves the assignment AND its
        // master AND its service definition together, so the happy path costs ONE round trip
        // instead of three (a separate masterRepository.findById, this finder, and the lazy-proxy
        // init the ownership re-check below used to force on assignment.getServiceDefinition()).
        // The 404 discriminator below only queries again on the cold not-found branch — see
        // notFoundForUnassign — so the two distinct messages are preserved without the happy path
        // ever paying for them.
        MasterServiceAssignment assignment = masterServiceRepository
                .findByMasterIdAndServiceDefinitionId(masterId, serviceDefId)
                .filter(MasterServiceAssignment::isActive)
                .orElseThrow(() -> notFoundForUnassign(masterId, serviceDefId));

        Master master = assignment.getMaster();
        if (master.getSalon() == null || !master.getSalon().getId().equals(salonId)) {
            throw new ForbiddenException("Access denied");
        }
        // Phase 345 — the salon owner's own row is the owner's alone (a SALON_ADMIN is 403 here).
        authz.enforceOwnerMasterRowWritableByOwnerOnly(actorId, master);

        ServiceDefinition serviceDef = assignment.getServiceDefinition();
        if (serviceDef.getOwnerType() != OwnerType.SALON || !serviceDef.getOwnerId().equals(salonId)) {
            throw new ForbiddenException("Service definition does not belong to this salon");
        }

        // D4 — refuse outright rather than write anything when a future CONFIRMED booking still
        // runs through THIS assignment. Scoped to assignment.getId() (master_service_id), never to
        // masterId alone, so a future booking for a different service this master performs does
        // not block (case 7).
        long futureConfirmedCount = bookingRepository.countConfirmedFutureByMasterServiceId(
                masterId, assignment.getId(), OffsetDateTime.now(clock));
        if (futureConfirmedCount > 0) {
            throw new BusinessException(HttpStatus.CONFLICT,
                    "Master has " + futureConfirmedCount + " future confirmed booking(s) for this "
                            + "service; cancel or decline them first");
        }

        // Register every eviction BEFORE the write (mirrors deactivateServiceDefinition): each
        // evictXAfterCommit call only REGISTERS an afterCommit synchronization, so a throw earlier
        // in this method leaves them un-registered and a throw after this point still runs them
        // only once the transaction actually commits (anti-bug §F rule 2).
        //
        // MEDIUM-3 (Phase-307 perf audit) — no direct evictAvailableSlotsCache call here. It scans
        // the SAME "available-slots" cache, for the SAME masterId, SYNCHRONOUSLY on the committing
        // thread — exactly what MasterCachePrefixEvictor's own javadoc says must not sit on the
        // critical path. evictBookableFutureSlotsCache's off-thread sweep
        // (SlotCalculationService#evictMasterAvailabilityCaches, BOOKING_WRITE_CACHES) already
        // covers "available-slots" as a superset, so the synchronous call was pure duplicate work.
        evictMasterServicesCache(masterId, master.getBookingSlug());
        evictBookableFutureSlotsCache(List.of(masterId));
        evictSalonCatalogAfterCommit(salonId);

        MasterSearchVisibilityGuard.Snapshot searchBefore = searchVisibilityGuard.capture(List.of(masterId));
        // D1 — soft unassign: flip is_active, never delete the row.
        assignment.setActive(false);

        masterRepository.refreshMinEffectivePrice(masterId);
        // Losing the last active service drops the master (and maybe the salon) from search.
        searchVisibilityGuard.clearSearchCachesIfFlipped(searchBefore);
    }

    /**
     * Cold-path 404 discriminator for {@link #unassignServiceFromMaster} — only reached when the
     * combined JOIN-FETCH finder above found no active assignment for {@code (masterId,
     * serviceDefId)}. One extra {@code existsById} distinguishes "the master row itself does not
     * exist" from "the master exists but has no active assignment for this service", so the happy
     * path never pays for the two distinct 404 messages.
     */
    private NotFoundException notFoundForUnassign(UUID masterId, UUID serviceDefId) {
        if (!masterRepository.existsById(masterId)) {
            return new NotFoundException("Master not found: " + masterId);
        }
        return new NotFoundException(
                "No active assignment for master " + masterId + " and service " + serviceDefId);
    }

    @Transactional
    public MasterServiceResponse addIndependentMasterService(
            UUID userId,
            CreateServiceDefinitionRequest request) {

        Master master = masterRepository.findByUserId(userId)
                .orElseThrow(() -> new NotFoundException("Master not found for user: " + userId));

        if (master.getMasterType() != MasterType.INDEPENDENT_MASTER) {
            throw new ForbiddenException("Only independent masters can add their own services");
        }

        validateCategoryActive(request.category());

        ServiceType serviceType = resolveRequiredServiceType(request.serviceTypeId(), request.category());
        String name = resolveCreateName(request.name(), serviceType);

        // Same accepted trade-off as addServiceToSalon: one SELECT on the success path buys the
        // client a deep-linkable existingServiceDefId on the rare conflict. See the method javadoc.
        assertNoActiveDuplicate(OwnerType.INDEPENDENT_MASTER, master.getId(), serviceType,
                request.baseDurationMinutes(), name, null);

        MasterSearchVisibilityGuard.Snapshot searchBefore = searchVisibilityGuard.capture(List.of(master.getId()));
        ServiceDefinition definition = ServiceDefinition.builder()
                .ownerType(OwnerType.INDEPENDENT_MASTER)
                .ownerId(master.getId())
                .name(name)
                .description(request.description())
                .category(request.category())
                .baseDurationMinutes(request.baseDurationMinutes())
                .bufferMinutesAfter(request.bufferMinutesAfter())
                .isActive(true)
                .build();

        applyPriceMode(definition, request.priceType(), request.price(), request.priceMin(), request.priceMax());
        definition.setServiceType(serviceType);

        // PERF: plain save, then ONE flush after the assignment save below — deliberately NOT
        // persistDefinition's saveAndFlush. This path emits two INSERTs (definition, then the
        // assignment that FKs to it), and be precise about what deferring actually saves:
        // Hibernate batches PER TABLE, so `service_definitions` and `master_services` are two
        // separate PreparedStatement batches — two executeBatch round-trips EITHER WAY. What the
        // single flush eliminates is one FLUSH CYCLE (a dirty-check + auto-flush pass over the
        // whole persistence context), not a round trip. Neutral-to-marginally-positive, and it
        // costs nothing: nothing between the two statements reads the DB, the id is available
        // without a flush (GenerationType.UUID is assigned in-memory at persist time) so the
        // assignment can reference savedDef immediately, and order_inserts=true emits the
        // definition before the assignment. Same reasoning as bulkCreateForMaster's save +
        // flushBulkBatch — where the win IS round trips, because that path queues N rows of the
        // SAME table into one batch. addServiceToSalon keeps persistDefinition because it has no
        // second statement to defer for.
        ServiceDefinition savedDef = serviceRepository.save(definition);

        MasterServiceAssignment assignment = MasterServiceAssignment.builder()
                .master(master)
                .serviceDefinition(savedDef)
                .isActive(true)
                .build();

        MasterServiceAssignment savedAssignment = masterServiceRepository.save(assignment);

        // The DUPLICATE_SERVICE classification is preserved because it is the FLUSH that must sit
        // inside the try/catch, never the save: save on a new entity only assigns the id in
        // memory, so the unique-index violation can only surface when the INSERT actually reaches
        // the DB. Flushing here rather than at commit is what keeps that violation catchable —
        // at commit it would land outside any catch and degrade to the generic 409.
        flushTranslatingDuplicateViolation(OwnerType.INDEPENDENT_MASTER, master.getId(),
                List.of(new PendingCopy(serviceType, request.baseDurationMinutes(), name, definition.getName())));

        // PERF-M2: keep the pre-computed min_effective_price in sync for the
        // independent master's own search entry.
        masterRepository.refreshMinEffectivePrice(master.getId());
        searchVisibilityGuard.clearSearchCachesIfFlipped(searchBefore);

        // Evict only this master's cache entry after commit — replacing allEntries=true
        // to avoid cold-miss DB round-trips for all other masters (anti-bug §F).
        evictMasterServicesCache(master.getId(), master.getBookingSlug());

        return MasterServiceResponse.from(savedAssignment);
    }

    /**
     * Additive bulk service creation for an INDEPENDENT_MASTER acting on their own behalf.
     *
     * <p>The acting master is resolved from the authenticated principal's {@code userId}
     * (never a client-supplied id), mirroring {@link #addIndependentMasterService}. The
     * batch is created all-or-nothing in this single transaction.
     *
     * <p>Usable whether or not the master already has services — it backs both the initial
     * catalogue-setup screen and later "add more services" passes.
     *
     * @throws ForbiddenException        if the user is not an INDEPENDENT_MASTER
     * @throws DuplicateServiceException (409) if a batch item's service type is already offered
     */
    @Transactional
    public List<MasterServiceResponse> bulkCreateIndependentMasterServices(
            UUID userId,
            BulkCreateServicesRequest request) {

        Master master = masterRepository.findByUserId(userId)
                .orElseThrow(() -> new NotFoundException("Master not found for user: " + userId));

        if (master.getMasterType() != MasterType.INDEPENDENT_MASTER) {
            throw new ForbiddenException("Only independent masters can add their own services");
        }

        return bulkCreateForMaster(master, OwnerType.INDEPENDENT_MASTER, master.getId(), request);
    }

    /**
     * Additive bulk service creation performed by a SALON_OWNER/SALON_ADMIN on behalf of a
     * master in their salon (including the owner-operated master row).
     *
     * <p>Salon-membership of the target master is verified here as the second half of the
     * controller's {@code @PreAuthorize} role gate (anti-bug §D split), mirroring
     * {@link #assignServiceToMaster}.
     *
     * <p><b>Phase 302 D1 — the definitions are SALON-owned.</b> A salon-bound master's services
     * persist as {@code ownerType = SALON, ownerId = salonId}, not as master-owned rows. That is
     * the ownership the salon catalogue query
     * ({@code MasterServiceRepository#findBookableAssignmentsBySalon}) requires, so a service
     * created here is actually visible in {@code GET /salons/&#123;salonId&#125;/services};
     * master-owned rows never were. The per-master {@link MasterServiceAssignment} remains the
     * thing that says <em>this master performs this service</em>.
     *
     * <p><b>{@code masterId} is the {@code masters} row primary key, NOT a {@code userId}</b> — it
     * is resolved by {@code masterRepository.findById} below. Passing a user id yields
     * {@code 404 Master not found}, not {@code 403}.
     *
     * <p>Usable whether or not the master already has services — it backs both the initial
     * catalogue-setup screen and later "add more services" passes.
     *
     * @throws ForbiddenException        if the master does not belong to the given salon
     * @throws DuplicateServiceException (409) if <em>this master</em> already offers the copy a
     *                                   batch item resolves to (Phase 302 D4 / 465 D1 — the salon
     *                                   already offering it is the reuse path, not a conflict)
     */
    @Transactional
    public List<MasterServiceResponse> bulkCreateSalonMasterServices(
            UUID actorId,
            UUID salonId,
            UUID masterId,
            BulkCreateServicesRequest request) {

        // Defense-in-depth (2026-09-13 audit, S1) — see unassignServiceFromMaster for the rationale.
        authz.enforceCanManageSalon(actorId, salonId);

        Master master = masterRepository.findById(masterId)
                .orElseThrow(() -> new NotFoundException("Master not found: " + masterId));

        if (master.getSalon() == null || !master.getSalon().getId().equals(salonId)) {
            throw new ForbiddenException("Access denied");
        }
        // Phase 345 — the salon owner's own row is the owner's alone (a SALON_ADMIN is 403 here).
        authz.enforceOwnerMasterRowWritableByOwnerOnly(actorId, master);

        return bulkCreateForMaster(master, OwnerType.SALON, salonId, request);
    }

    /**
     * Shared additive bulk-create core for a resolved master.
     *
     * <p><b>Ownership is per entry point, not universal (Phase 302 D1).</b> The two callers pass
     * different owners and that difference is load-bearing:
     * <ul>
     *   <li>{@link #bulkCreateIndependentMasterServices} — {@code (INDEPENDENT_MASTER, master.id)}.
     *       Its master rows have {@code salon_id IS NULL}; there is no salon to own anything.</li>
     *   <li>{@link #bulkCreateSalonMasterServices} — {@code (SALON, salonId)}. The salon catalogue
     *       query admits only SALON-owned definitions, so anything else is created invisible.</li>
     * </ul>
     * An earlier revision of this javadoc claimed a single universal "owned by the master row"
     * rule; that claim was false against the catalogue query and is retired.
     *
     * <p><b>Find-or-create on the SALON branch (D2, per copy since phase 465).</b> A salon owner is
     * shared by every master in the salon, and V233's partial unique index
     * {@code ux_service_def_owner_type_duration_name_active} makes one ACTIVE definition per
     * {@code (owner_type, owner_id, service_type_id, base_duration_minutes, lower(btrim(name)))} —
     * one salon COPY — a hard database rule. Two masters in one salon who both perform the same
     * copy of «Манікюр» therefore cannot each mint it — the second insert would be refused. So the
     * SALON branch resolves each item to a salon copy (phase 465 D1, see
     * {@link #resolveSalonBulkCandidates}): it REUSES an existing copy and creates one only when no
     * copy fits, then inserts this master's assignment either way. A salon with one copy of a type
     * behaves exactly as before 465. The reuse lookup and the per-master conflict check are ONE salon-scoped query
     * ({@link ServiceRepository#findSalonBulkSetupCandidates}) — the same collision projection
     * shape the owner-level guard uses, with its outcome split into <em>reuse</em> (the salon's
     * own definition) and <em>throw</em> (this master already performs it); no parallel lookup is
     * written (REUSE-FIRST).
     *
     * <p><b>Reuse never mutates the shared definition (D3).</b> Name, base price, duration and
     * category on a reused definition are salon-level facts shared by every master performing it;
     * rewriting them from one master's batch item would silently change what the whole salon
     * offers. Per-master divergence goes where it already belongs — the {@code master_services}
     * band ({@code price_type_override} / {@code price_override} / {@code price_max_override},
     * Phase 311) and {@code duration_override_minutes} — and is left {@code NULL} (Inherited)
     * when the item's full band matches the definition's.
     *
     * <p><b>Shape divergence is STORED, not rejected (Phase 312 — supersedes the re-audit
     * MEDIUM-1 guard this javadoc used to describe).</b> Before V165, {@code master_services} had
     * only a floor and a duration — no per-master price TYPE and no per-master ceiling — so a
     * batch item whose price type or RANGE ceiling disagreed with the reused definition had
     * nowhere faithful to land and was rejected with {@code 400 SERVICE_PRICE_SHAPE_MISMATCH}.
     * Phase 311's {@code price_type_override}/{@code price_max_override} columns make every
     * shape representable, so Phase 312 retires that guard: see
     * {@link #resolveBulkReuseBand}, which now stores the item's own band instead.
     *
     * <p><b>The conflict is per-MASTER and per COPY on the SALON branch (D4, phase 465).</b> "The
     * salon already offers this copy" is the reuse path, not a conflict; {@code 409
     * DUPLICATE_SERVICE} fires only when <em>this master</em> already has an active assignment for
     * the exact copy the item resolves to (same type, duration and name). The INDEPENDENT_MASTER
     * branch keeps the owner-level definition guard verbatim — for it, owner and master are the
     * same row, and the guard additionally catches an active definition carrying no assignment,
     * which the assignment-level check cannot see.
     *
     * <p>Rejects an exact duplicate copy (type + duration + effective name) within the batch
     * (phase 464 D5 — two items of one type that differ in duration are allowed), derives each service name +
     * category from the chosen {@link ServiceType}, reuses {@link #applyPriceMode} for the
     * validated price mode, and persists the whole batch transactionally (all-or-nothing).
     */
    private List<MasterServiceResponse> bulkCreateForMaster(
            Master master,
            OwnerType ownerType,
            UUID ownerId,
            BulkCreateServicesRequest request) {

        // PERF: resolve all service types in ONE query (resolveBulkServiceTypes de-duplicates the
        // ids itself — since phase 464 several items may share one type) instead of N serialized
        // findById calls, then validate every DISTINCT derived category in ONE query instead of a
        // SELECT EXISTS per item. Both walks share this resolved-types map.
        //
        // These three steps run OUTSIDE the advisory lock (backend-perf finding 2): they are
        // pure in-memory validation plus reads of GLOBAL reference data (service_types,
        // platform_categories) — no owner-scoped state, so serializing them buys nothing while
        // extending the lock hold by ~2 DB round-trips on every call. Hoisting them also means a
        // request that 400s/404s on a bad service type never takes the lock at all.
        // Phase 464 D5 / 465 D1a — one in-request rule for BOTH branches, before the type lookup
        // so duplicate + unknown type stays a 400: supplied names compare as given, blank names
        // compare equal within one type. The salon branch then resolves each surviving item to a
        // salon copy per item (resolveSalonBulkCandidates).
        rejectDuplicateCopiesInRequest(request.items(), Map.of());

        // PERF: see above — one query for every distinct type.
        Map<UUID, ServiceType> typesById = resolveBulkServiceTypes(request.items());
        // Second pass with the resolved types: an unnamed item's effective name is the type's
        // nameUk, so «no name» and a name equal to nameUk (any case/spacing) are the same copy.
        rejectDuplicateCopiesInRequest(request.items(), typesById);
        validateBulkCategoriesActive(typesById.values());

        // TOCTOU guard: serialize concurrent additive bulk adds against the same DEFINITION key
        // space. The guard below is a read-then-write check — it reads which of the batch's
        // copies are already taken, then inserts. Two concurrent bulk POSTs could
        // therefore both read "copy X is free" and both proceed. The V233 unique index is the
        // correctness backstop (the loser 500s at flush and is translated to a 409), but taking a
        // transaction-scoped advisory lock makes the second caller wait for the first to commit,
        // so its guard sees the committed rows and either REUSES them or produces the clean,
        // item-naming 409 instead of a raced constraint violation. Mirrors the booking
        // overlap-guard advisory lock (anti-bug pattern).
        //
        // THE KEY IS THE OWNER, NOT THE MASTER (phase-302 audit HIGH-2). V233 keys on (owner_type,
        // owner_id, service_type_id, base_duration_minutes, lower(btrim(name))), so on the SALON branch the contended resource
        // is the SALON's definition set, shared by every master in it. Keying on masterId let two
        // DIFFERENT masters of one salon take two DIFFERENT locks, both miss
        // findSalonBulkSetupCandidates' reuse arm, and both INSERT (SALON, salonId, typeId) — the
        // loser then tripping the index at flush, where flushBulkBatch can only translate a constraint
        // NAME, so the client got a DUPLICATE_SERVICE 409 with serviceName AND existingServiceDefId
        // both null. Locking the owner is strictly stronger than locking the master (two batches
        // for one master are also two batches for its salon), and exactly ONE key is taken per
        // transaction, so no lock-ordering discipline is needed.
        //
        // The serialized window is deliberately NARROW — it opens here and closes at commit,
        // covering exactly the read-then-write span: the duplicate guard, the inserts, the flush,
        // and the min_effective_price refresh that must not be observed out of order. Everything
        // above needs no serialization.
        //
        // The cache eviction below is NOT inside this window and must not be: evictMasterServicesCache
        // only REGISTERS an afterCommit synchronization, so the actual evict runs after the
        // transaction commits and therefore after this lock is released (anti-bug §F rule 2 — an
        // inline evict would let a concurrent reader repopulate the cache from a pre-commit snapshot).
        acquireBulkSetupLockWithTimeout(ownerId);

        // PERF: and the duplicate guard for the WHOLE batch in ONE query, rather than one
        // per item. Which guard applies depends on who owns the definitions (D4):
        //
        //   SALON  — the owner is shared by every master in the salon, so an owner-level
        //            definition guard would reject the salon's SECOND master from ever offering
        //            a copy the first already offers. The conflict is per-MASTER per copy, the
        //            salon-level hit is the reuse path (phase 465 D1), and resolveSalonBulkCandidates answers BOTH from one
        //            query (audit LOW-3 — three round-trips inside a now salon-wide serialized
        //            window multiplied across every concurrent master setup in the salon).
        //   INDEPENDENT_MASTER — owner and master are the same row, so the pre-existing
        //            owner-level definition guard is kept verbatim. It is strictly stronger here:
        //            it also catches an active definition carrying no active assignment, which
        //            would still violate V233 at INSERT but is invisible to an assignment check.
        //
        // Both guards run INSIDE the advisory lock, exactly as before: each is a read-then-write
        // check whose only race-proof backstop is the V233 index / the master_services unique key.
        // Phase 465 — one target PER ITEM (index-aligned with request.items()), not per type: a
        // salon may hold several copies of one type, and one request may carry several items of
        // one type. Each target names the salon copy to reuse (or none = create) and, Phase 307
        // D6, the master's own INACTIVE master_services row for that exact copy, which must be
        // REACTIVATED instead of inserting a second one (master_services' UNIQUE (master_id,
        // service_def_id) is NOT partial). All CREATE on the INDEPENDENT_MASTER branch, which
        // never reuses a definition.
        List<BulkItemTarget> targets;
        if (ownerType == OwnerType.SALON) {
            targets = resolveSalonBulkCandidates(master.getId(), ownerId, request.items(), typesById);
        } else {
            assertNoActiveDuplicatesInBatch(ownerType, ownerId, request.items(), typesById);
            targets = Collections.nCopies(request.items().size(), BulkItemTarget.CREATE);
        }

        // PERF (2026-09-13 audit, P1/P4): resolve EVERY reactivation target in ONE findAllById
        // before the per-item walk. createSingleFromBulkItem used to call
        // masterServiceRepository.findById(reactivateAssignmentId) per item — up to 100 serialized
        // SELECTs, all of them inside the salon-keyed advisory lock, for rows the caller already
        // knew the ids of. The per-item walk is back to O(0) queries, which is what
        // createSingleFromBulkItem's own javadoc has always claimed.
        Map<UUID, MasterServiceAssignment> reactivateAssignmentById = loadReactivationTargets(targets);
        MasterSearchVisibilityGuard.Snapshot searchBefore = searchVisibilityGuard.capture(List.of(master.getId()));

        List<MasterServiceResponse> created = new ArrayList<>(request.items().size());
        for (int i = 0; i < request.items().size(); i++) {
            BulkServiceItemRequest item = request.items().get(i);
            BulkItemTarget target = targets.get(i);
            created.add(createSingleFromBulkItem(
                    master, ownerType, ownerId, item, typesById.get(item.serviceTypeId()),
                    target.reusable(),
                    target.reactivateAssignmentId() == null
                            ? null : reactivateAssignmentById.get(target.reactivateAssignmentId())));
        }

        // Push the whole batch to the DB in one go, translating a V233 violation exactly as the
        // single-item persistDefinition does. Must happen BEFORE refreshMinEffectivePrice below:
        // that is a JPQL @Modifying query, so Hibernate's AUTO flush would emit the inserts from
        // inside it — outside any catch — and the race would degrade to a generic 409.
        flushBulkBatch(ownerType, ownerId, pendingCopiesOf(request.items(), targets, typesById));

        // Keep the pre-computed min_effective_price in sync for the master's search entry
        // (PERF-M2) and evict the master's services cache after commit (anti-bug §F).
        masterRepository.refreshMinEffectivePrice(master.getId());
        searchVisibilityGuard.clearSearchCachesIfFlipped(searchBefore);
        evictMasterServicesCache(master.getId(), master.getBookingSlug());
        // Phase 304 D1: a SALON-branch batch persists SALON-owned definitions/assignments, which
        // can change what GET /salons/{salonId}/services returns — evict that salon's catalogue
        // after commit (REUSE-FIRST: the existing helper, called from one more place). The
        // INDEPENDENT_MASTER branch's ownerId is the master's own row, not a salon id, so it stays
        // a no-op here rather than mis-evicting a "salon" keyed by a master id.
        if (ownerType == OwnerType.SALON) {
            evictSalonCatalogAfterCommit(ownerId);
        }

        return created;
    }

    /**
     * Takes the transaction-scoped advisory lock that serializes the additive bulk-create critical
     * section, bounding the wait at the 3s {@code lock_timeout} the repository query fuses into
     * the same round-trip. The lock lives in its own salt-{@code 2} key space, so it contends only
     * with other bulk setups for the same key — never with the booking master/client locks (salts
     * {@code 0}/{@code 1}); see
     * {@link MasterServiceRepository#acquireBulkSetupLockWithTimeout(UUID)}.
     *
     * <p><b>{@code ownerId} — the V233 key space, not the master (audit HIGH-2).</b> The contended
     * resource is one ACTIVE definition per copy of {@code (owner_type, owner_id, service_type_id)}: the
     * SALON on the salon branch, the master row on the independent branch (where owner and master
     * are the same row). Keying on the master in a salon let two masters of one salon insert the
     * same {@code (SALON, salonId, typeId)} copy and the loser trip the index at flush, producing a 409 with
     * a null {@code serviceName} AND a null {@code existingServiceDefId}.
     *
     * <p><b>Why a bounded wait rather than {@code pg_try_advisory_xact_lock}.</b> Under a
     * try-lock the loser of ORDINARY contention fails instantly, before it can re-check
     * duplicates against the winner's committed rows — so it would return a bare "already in
     * progress" instead of the 409 {@code DUPLICATE_SERVICE} carrying a populated
     * {@code existingServiceDefId} that the mobile screen deep-links on. A bounded wait keeps
     * normal contention behaving exactly as before (wait → acquire → re-check → clean 409) and
     * aborts only pathological contention, which is the pool-saturation case worth bounding.
     *
     * @throws BusinessException 503 when the wait exceeds {@code lock_timeout} (Postgres
     *                           {@code 55P03 lock_not_available}, surfaced by Spring/Hibernate
     *                           exception translation as
     *                           {@link PessimisticLockingFailureException}) — a transient
     *                           "setup is busy, retry" condition, deliberately distinct from the
     *                           semantically loaded 409 this endpoint reserves for
     *                           {@code DUPLICATE_SERVICE}; 500 when the lock query returns no row
     */
    private void acquireBulkSetupLockWithTimeout(UUID ownerId) {
        Integer lockResult;
        try {
            lockResult = masterServiceRepository.acquireBulkSetupLockWithTimeout(ownerId);
        } catch (PessimisticLockingFailureException ex) {
            // Never echo SQL state, the timeout value or the driver cause to the caller (§I/§N);
            // only the exception's simple class name, at DEBUG, for server-side triage.
            log.debug("Bulk-setup lock wait exceeded lock_timeout: {}", ex.getClass().getSimpleName());
            throw new BusinessException(HttpStatus.SERVICE_UNAVAILABLE,
                    ServiceUnavailableMessages.SERVICE_SETUP_BUSY);
        }
        if (lockResult == null) {
            throw new BusinessException(HttpStatus.INTERNAL_SERVER_ERROR,
                    "Bulk-setup lock acquisition failed");
        }
    }

    /**
     * Batch-resolves every {@link ServiceType} referenced by the bulk items in ONE
     * {@code findAllById} query over the DISTINCT ids (since phase 464 several items may carry one
     * type — see {@link #rejectDuplicateCopiesInRequest}). Each requested id must exist and be
     * active, otherwise the same errors the per-item path raised are thrown: a missing
     * id is a 404 {@link NotFoundException}, an inactive type is a 400.
     *
     * @return a map keyed by service-type id, covering every requested id
     */
    private Map<UUID, ServiceType> resolveBulkServiceTypes(List<BulkServiceItemRequest> items) {
        List<UUID> ids = items.stream()
                .map(BulkServiceItemRequest::serviceTypeId)
                .distinct()
                .toList();

        Map<UUID, ServiceType> typesById = serviceTypeRepository.findAllById(ids).stream()
                .collect(Collectors.toMap(ServiceType::getId, Function.identity()));

        for (UUID id : ids) {
            ServiceType type = typesById.get(id);
            if (type == null) {
                throw new NotFoundException("ServiceType not found: " + id);
            }
            if (!type.isActive()) {
                throw new BusinessException(HttpStatus.BAD_REQUEST, "Service type is not active");
            }
        }
        return typesById;
    }

    /**
     * Validates every DISTINCT category derived from the resolved service types in a
     * SINGLE query (PERF: collapses up to N {@code SELECT EXISTS} into one
     * {@code ... WHERE name IN (:names)}). The derived categories are highly duplicated
     * across items, so the distinct set is typically tiny. Any requested category not
     * returned as APPROVED + active triggers the same 400 as
     * {@link #validateCategoryActive(String)}.
     */
    private void validateBulkCategoriesActive(Collection<ServiceType> types) {
        Set<String> requested = types.stream()
                .map(ServiceType::getPlatformCategoryName)
                .filter(Objects::nonNull)
                .collect(Collectors.toCollection(LinkedHashSet::new));

        if (requested.isEmpty()) {
            return;
        }

        Set<String> selectable = Set.copyOf(platformCategoryRepository.findSelectableNamesIn(requested));
        for (String category : requested) {
            if (!selectable.contains(category)) {
                throw BusinessException.withUserInput(HttpStatus.BAD_REQUEST, "Unknown category: " + category);
            }
        }
    }

    /**
     * Creates one {@link ServiceDefinition} + {@link MasterServiceAssignment} from a bulk
     * item, using the pre-resolved {@link ServiceType} (type existence, active-check,
     * category validation, and the per-copy duplicate guard are all already done in batch by the
     * caller). The service-type's name + parent category are the source of truth for the
     * persisted name and category (no free-text name accepted).
     *
     * <p><b>Deliberately does no I/O beyond the two {@code save} calls.</b> Every check that
     * would need a query lives in {@link #bulkCreateForMaster} so the per-item cost stays
     * O(0) queries — see {@link #assertNoActiveDuplicatesInBatch}. Nothing is flushed here;
     * the caller flushes the batch once.
     *
     * <p><b>Reuse branch (Phase 302 D2/D3, band resolution Phase 312 D3/D9).</b> When
     * {@code reusable} is non-null {@link #resolveSalonBulkCandidates} resolved this item to an
     * existing ACTIVE salon copy (phase 465 D1 rules 2–3), so ONLY the assignment is inserted —
     * the item names that copy, not a new one. The reused definition is left
     * byte-identical; {@link #resolveBulkReuseBand} decides whether the item's band matches the
     * reused definition's (Inherited — all three {@code master_services} band columns
     * {@code NULL}) or must be stored as the master's own, fully-specified band. Duration follows
     * its own, independent "override when it differs" rule via {@link #overrideDurationFor}
     * (Phase 311 D2 — duration carries no shape and no ceiling).
     *
     * <p>Since V165 (Phase 311) every shape the item can express is representable on the
     * assignment — the superseded Phase 302 guard that used to reject a differing shape
     * ({@code assertReusableShapesAreRepresentable} / {@code isShapeRepresentableOnAssignment})
     * is retired (Phase 312 D3); this branch now STORES a differing shape instead of 400ing it.
     *
     * <p><b>Reactivation sub-branch (Phase 307 D6).</b> When {@code reactivateAssignmentId} is
     * ALSO non-null, the master holds an {@code is_active = false} row for the reused definition —
     * a service unassigned earlier via {@code ServiceCatalogService#unassignServiceFromMaster}.
     * {@code master_services}' {@code UNIQUE (master_id, service_def_id)} is NOT partial, so an
     * INSERT here would trip it at flush; the existing row is reactivated and its overrides
     * refreshed from this item instead.
     *
     * @param reusable               the salon's existing active copy this item resolved to,
     *                               or {@code null} to create one (always {@code null} on the
     *                               INDEPENDENT_MASTER branch)
     * @param reactivateAssignment   the master's own INACTIVE {@code master_services} row for
     *                               {@code reusable}, or {@code null} to insert a fresh assignment
     *                               (always {@code null} when {@code reusable} is {@code null}).
     *                               Pre-loaded in ONE batch by {@link #loadReactivationTargets};
     *                               this method must do no I/O of its own (2026-09-13 audit, P1)
     */
    private MasterServiceResponse createSingleFromBulkItem(
            Master master,
            OwnerType ownerType,
            UUID ownerId,
            BulkServiceItemRequest item,
            ServiceType serviceType,
            @Nullable ServiceDefinition reusable,
            @Nullable MasterServiceAssignment reactivateAssignment) {

        if (reusable != null) {
            if (reactivateAssignment != null) {
                MasterServiceAssignment existing = reactivateAssignment;
                // Avoid a lazy load of existing.serviceDefinition: reusable is the same row,
                // already hydrated by findSalonBulkSetupCandidates in this transaction.
                existing.setServiceDefinition(reusable);
                existing.setActive(true);
                ResolvedBand band = resolveBulkReuseBand(item, reusable);
                existing.setPriceTypeOverride(band.priceType());
                existing.setPriceOverride(band.price());
                existing.setPriceMaxOverride(band.priceMax());
                existing.setDurationOverrideMinutes(overrideDurationFor(item, reusable));
                return MasterServiceResponse.from(existing);
            }

            ResolvedBand band = resolveBulkReuseBand(item, reusable);
            MasterServiceAssignment reuseAssignment = MasterServiceAssignment.builder()
                    .master(master)
                    .serviceDefinition(reusable)
                    .priceTypeOverride(band.priceType())
                    .priceOverride(band.price())
                    .priceMaxOverride(band.priceMax())
                    .durationOverrideMinutes(overrideDurationFor(item, reusable))
                    .isActive(true)
                    .build();

            return MasterServiceResponse.from(masterServiceRepository.save(reuseAssignment));
        }

        String category = serviceType.getPlatformCategoryName();

        ServiceDefinition definition = ServiceDefinition.builder()
                .ownerType(ownerType)
                .ownerId(ownerId)
                .name(resolveCreateName(item.name(), serviceType))
                .category(category)
                .baseDurationMinutes(item.durationMinutes())
                .bufferMinutesAfter(0)
                .isActive(true)
                .build();

        applyPriceMode(definition, item.priceType(), item.price(), item.priceMin(), item.priceMax());
        definition.setServiceType(serviceType);

        // PERF: plain save, NOT persistDefinition's saveAndFlush. Flushing per item turns the
        // batch's ~4 batched round-trips (hibernate.jdbc.batch_size=50 + order_inserts=true)
        // into ~2N. The caller flushes the whole batch once via flushBulkBatch, inside the same
        // DataIntegrityViolationException translation, so the DUPLICATE_SERVICE 409 is preserved.
        // The id is available without a flush — GenerationType.UUID is assigned in-memory at
        // persist time — so the assignment below can reference savedDef immediately, and
        // order_inserts emits every definition before any assignment that FKs to it.
        ServiceDefinition savedDef = serviceRepository.save(definition);

        MasterServiceAssignment assignment = MasterServiceAssignment.builder()
                .master(master)
                .serviceDefinition(savedDef)
                .isActive(true)
                .build();

        return MasterServiceResponse.from(masterServiceRepository.save(assignment));
    }

    /**
     * Phase 464 D5 — rejects a batch carrying the SAME copy twice: two items with the same
     * {@code serviceTypeId}, the same {@code durationMinutes} and the same effective name. Two
     * items of one type that differ in duration (or name) are legitimate copies and pass; each is
     * then checked against existing copies by {@link #assertNoActiveDuplicatesInBatch} and inserted
     * in item order.
     *
     * <p><b>Effective name.</b> The item's own non-blank {@code name}, else the type's {@code nameUk}
     * — the name {@link #createSingleFromBulkItem} stores ({@link #effectiveBulkName}). Runs twice:
     * before the type lookup (unnamed items of one type compare equal, so a duplicate next to an
     * unknown type is still a 400) and after it (an unnamed item equals one named like the type).
     * Used on both branches (phase 465 lifted the SALON branch's pre-464 per-type 400). It is normalised by
     * {@link #normaliseCopyName} (NFKC + {@link String#strip()}, then {@code toLowerCase(Locale.ROOT)}),
     * which agrees with the V233 index's {@code lower(btrim(name))} because stored names are already
     * canonical; the index stays the source of truth and the backstop.
     *
     * <p><b>Deliberately a 400, NOT the {@code DUPLICATE_SERVICE} 409</b> (decision first made
     * alongside the per-type index V233 replaced, kept by 464 D5). The two failures are different kinds:
     * <ul>
     *   <li>409 {@code DUPLICATE_SERVICE} = the request conflicts with <em>server state</em> —
     *       the owner already has this copy. The client's remedy is to look at the existing row
     *       (hence the {@code existingServiceDefId} in the payload).</li>
     *   <li>400 here = the <em>payload itself</em> is self-inconsistent; nothing exists yet and
     *       no server state is involved. Returning a 409 with a null {@code existingServiceDefId}
     *       would give the mobile screen a code it cannot act on.</li>
     * </ul>
     *
     * <p>Known gap (unchanged): {@code handleBusiness} genericises every {@code BAD_REQUEST} body to
     * {@code "Invalid request"} with no {@code errors} map, so this 400 carries no field path.
     */
    private void rejectDuplicateCopiesInRequest(List<BulkServiceItemRequest> items,
            Map<UUID, ServiceType> typesById) {
        Set<BulkCopyKey> seen = new HashSet<>();
        for (BulkServiceItemRequest item : items) {
            BulkCopyKey key = new BulkCopyKey(item.serviceTypeId(), item.durationMinutes(),
                    normaliseCopyName(effectiveBulkName(item, typesById.get(item.serviceTypeId()))));
            if (!seen.add(key)) {
                throw new BusinessException(HttpStatus.BAD_REQUEST,
                        "Duplicate service in bulk request");
            }
        }
    }

    /**
     * The name a bulk item will be stored under: its own non-blank {@code name}, else the type's
     * {@code nameUk}; {@code null} when the item is unnamed and its type is not resolved yet (the
     * pre-lookup pass, where unnamed items of one type therefore compare equal).
     */
    @Nullable
    private static String effectiveBulkName(BulkServiceItemRequest item, @Nullable ServiceType type) {
        String canonical = canonicalName(item.name());
        if (canonical != null && !canonical.isEmpty()) {
            return canonical;
        }
        return type != null ? type.getNameUk() : null;
    }

    /**
     * In-request comparison key: {@link #normaliseNameForm} then {@code toLowerCase(Locale.ROOT)}.
     * Because every stored name is already canonical (no leading/trailing whitespace), this agrees
     * with the V233 index expression {@code lower(btrim(name))}; {@code null} stays {@code null}.
     *
     * <p>Normalise-ONLY, never the allow-list: the input is either a request name that
     * {@link #canonicalName} already validated, or a catalogue {@code nameUk} default — and a
     * catalogue name is never re-validated, so a non-conforming one can never 400 a bulk item.
     */
    @Nullable
    private static String normaliseCopyName(@Nullable String name) {
        String normalised = normaliseNameForm(name);
        return normalised == null ? null : normalised.toLowerCase(Locale.ROOT);
    }

    /**
     * The canonical FORM of a name with no validation: NFKC (keeping {@code №}), internal U+0020
     * runs collapsed to one, then {@link String#strip()}. {@link #canonicalName} = this + the
     * length re-check + the allow-list.
     */
    @Nullable
    private static String normaliseNameForm(@Nullable String name) {
        if (name == null) {
            return null;
        }
        return SPACE_RUN.matcher(nfkcKeepingNumeroSign(name)).replaceAll(" ").strip();
    }

    /**
     * Canonical stored form of a user-supplied service name (phase 464): Unicode NFKC (keeping
     * {@code №}, see {@link #nfkcKeepingNumeroSign}), internal
     * runs of U+0020 collapsed to one, then {@link String#strip()}. NFKC first folds compatibility
     * spaces (U+00A0, U+2007, U+202F) to U+0020, so collapse and strip cover them too; the stored
     * name therefore never carries edge or doubled spaces and {@code btrim} in the V233 index is a
     * no-op on it. Re-checks the 100-char column cap because NFKC can lengthen a string (ligatures)
     * after Bean Validation ran, then applies the allow-list
     * ({@link ServiceNameConstraints#ALLOWED_NAME_REGEX}) to any non-blank result. Only ever called
     * on a name the request supplies — a stored name or a catalogue {@code nameUk} default is never
     * re-validated (comparisons on those go through {@link #normaliseNameForm} only). Blank stays
     * {@code ""} so callers can default it to the type name.
     */
    @Nullable
    // Package-private (B502): CategoryRequestService.editPendingName reuses it for a request's display name.
    // B504: PlatformCatalogEditService reuses it for a live category display name and a type nameUk / nameEn.
    static String canonicalName(@Nullable String name) {
        String canonical = normaliseNameForm(name);
        if (canonical == null) {
            return null;
        }
        if (canonical.length() > MAX_SERVICE_NAME_LENGTH) {
            throw new BusinessException(HttpStatus.BAD_REQUEST, "Name must be at most 100 characters");
        }
        if (!canonical.isEmpty() && !ALLOWED_NAME_PATTERN.matcher(canonical).matches()) {
            throw new BusinessException(HttpStatus.BAD_REQUEST, ServiceNameConstraints.NAME_REGEX_MESSAGE);
        }
        return canonical;
    }

    /**
     * NFKC everywhere except the numero sign: NFKC folds {@code №} (U+2116, the only allow-listed
     * punctuation it changes) to {@code "No"}, which is wrong for Ukrainian names — so each
     * {@code №}-free segment is normalised on its own and the sign is re-inserted verbatim.
     */
    private static String nfkcKeepingNumeroSign(String name) {
        String[] segments = name.split(NUMERO_SIGN, -1);
        StringJoiner joined = new StringJoiner(NUMERO_SIGN);
        for (String segment : segments) {
            joined.add(Normalizer.normalize(segment, Normalizer.Form.NFKC));
        }
        return joined.toString();
    }

    /** In-request identity of one bulk copy — see {@link #rejectDuplicateCopiesInRequest}. */
    private record BulkCopyKey(UUID serviceTypeId, Integer durationMinutes, @Nullable String name) {
    }

    @Transactional(readOnly = true)
    // sync = true collapses the thundering herd: when a popular master's entry expires
    // (10-min TTL) only ONE thread runs the JOIN-FETCH graph query while concurrent callers
    // wait for it, instead of N identical queries firing on this public read (Anti-Bug §F-7).
    @Cacheable(value = "masterServices", key = "#masterId", sync = true)
    public List<MasterServiceResponse> getMasterServices(UUID masterId) {
        // An unknown masterId produces an empty list — the existsById check was a
        // redundant DB round-trip because the JOIN FETCH graph query already returns
        // nothing for a non-existent master.
        //
        // No masking (2026-09-13 audit, S5). This method backs ONLY the permitAll browse route
        // (ServiceController#getMasterServices) and used to run MasterServiceResponse.fromPublic to
        // null priceOverride for an anonymous caller. That mask was ineffective and has been
        // retired: the same row still carries effectivePrice = COALESCE(priceOverride, base_price)
        // and the nested definition's priceMin = base_price, so the "hidden" value was recoverable
        // by subtraction — see MasterServiceResponse's retirement note for why the resolution is to
        // drop the claim rather than the fields the client consumes. Catalogue prices on this route
        // are public by product design.
        return masterServiceRepository
                .findByMasterIdAndIsActiveTrueWithGraph(masterId, PageRequest.of(0, 200))
                .stream()
                .map(MasterServiceResponse::from)
                .map(withCategoryLabels(categoryDisplayNames()))
                .toList();
    }

    /**
     * Returns the authenticated master's OWN active services.
     *
     * <p><strong>Owner-scoping:</strong> the master is resolved from the principal's
     * {@code userId} (the same {@link MasterRepository#findByUserId} resolution the create
     * path uses) — never from a client-supplied id. A caller can therefore only read their
     * own services, never another master's.
     *
     * <p>Returns the same active, owner-scoped list as {@link #getMasterServices(UUID)}
     * (the public browse), just resolved via the authenticated principal instead of a path
     * parameter. The result is intentionally NOT cached: owner reads are low-volume and
     * authenticated, so a dedicated cache surface would add eviction wiring on every
     * service mutation path for little benefit.
     */
    @Transactional(readOnly = true)
    public List<MasterServiceResponse> getMyServices(UUID userId) {
        Master master = masterRepository.findByUserId(userId)
                .orElseThrow(() -> new NotFoundException("Master not found for user: " + userId));

        return masterServiceRepository
                .findByMasterIdAndIsActiveTrueWithGraph(master.getId(), PageRequest.of(0, 200))
                .stream()
                .map(MasterServiceResponse::from)
                .map(withCategoryLabels(categoryDisplayNames()))
                .toList();
    }

    /**
     * Returns the FULL service list of one master in {@code salonId}, {@code priceOverride}
     * unmasked — the salon OWNER/ADMIN management read this class did not previously expose
     * (Phase 309 D1). Same query and shape as {@link #getMyServices}, just resolved from a
     * caller-supplied {@code (salonId, masterId)} pair behind an ownership gate instead of the
     * principal's own {@code userId}.
     *
     * <p><b>Defense-in-depth (Phase 309 D2), same shape as {@link #unassignServiceFromMaster}'s
     * precedent, DIFFERENT failure code on the master-ownership half.</b> The controller's
     * {@code @PreAuthorize} already checks {@code @authz.canReadSalonMasterServices}; {@code
     * actorId} re-proves the identical salon-management predicate here via {@link
     * com.beautica.common.security.AuthorizationService#hasManagementAccess(UUID, UUID)} so a
     * future non-HTTP caller cannot bypass the SpEL gate — mirrors {@code
     * deactivateServiceDefinition}'s idiom. The master-belongs-to-salon half intentionally does
     * NOT go through {@code @authz.masterBelongsToSalon} — that predicate is wired into {@code
     * unassignServiceFromMaster}'s {@code @PreAuthorize} SpEL, where a cross-salon {@code
     * masterId} 403s. Phase 309 D2 requires the OPPOSITE here: a cross-salon {@code masterId}
     * must 404, indistinguishable from "no such master". So this method calls {@link
     * MasterRepository#existsByIdAndSalonId} directly — the exact predicate {@code
     * masterBelongsToSalon} itself delegates to — and denies with {@link NotFoundException}
     * instead of {@link ForbiddenException}.
     *
     * <p><b>Own-row branch (Phase 310 D2/D2.4).</b> A {@code SALON_MASTER} reading their own row
     * always fails {@code hasManagementAccess} — they are neither {@code SALON_OWNER} nor {@code
     * SALON_ADMIN} — so it alone would wrongly 403 the exact caller Phase 310 widened the SpEL
     * gate to admit. Before refusing, this method re-derives the identical own-row grant the SpEL
     * predicate already proved: the resolved {@code masters} row's {@code user_id} must be the
     * actor, AND {@code salonId} must actually own that row ({@code masterBelongsToSalon}, D2.4)
     * — never compare against the {@code masters} row id itself, only {@code masters.user_id}
     * (user id vs. row id is the confusion this defense-in-depth check exists to catch). The
     * {@code SALON_OWNER}/{@code SALON_ADMIN} fast path above is unchanged — this branch only
     * runs when {@code hasManagementAccess} has already failed, so it costs no extra query on the
     * owner/admin path.
     *
     * <p><b>D3 query reuse (perf MEDIUM, 2026-09-11).</b> The own-row branch's {@code
     * masterBelongsToSalon} call and the D3 check below both resolve {@code
     * existsByIdAndSalonId(masterId, salonId)} — same predicate, same arguments. On the accepted
     * own-row path this method captures that result and reuses it for D3 instead of issuing the
     * identical query twice. The owner/admin fast path is untouched: {@code masterBelongsToSalon}
     * is never computed there, so D3 still issues its own query, preserving that path's existing
     * query count.
     *
     * <p>{@code masterId} is the {@code masters} row primary key, NOT a {@code userId} (D3) — a
     * user id never satisfies {@code existsByIdAndSalonId} and so also 404s.
     *
     * <p><b>NOT cached (D4).</b> Mirrors {@link #getMyServices}: a low-volume, authenticated
     * management read. The public {@code masterServices} cache — populated ONLY by {@link
     * #getMasterServices(UUID)} with the masked shape — is never read, populated or evicted
     * here.
     *
     * <p>{@code isActive = true} only (D5) — same visibility as both sibling reads.
     *
     * @throws ForbiddenException if the actor cannot manage {@code salonId} and does not own
     *                            {@code masterId} themselves
     * @throws NotFoundException  if {@code masterId} does not exist, or exists in a different salon
     */
    @Transactional(readOnly = true)
    public List<MasterServiceResponse> getSalonMasterServices(
            UUID actorId, UUID salonId, UUID masterId, Pageable pageable) {
        // Perf MEDIUM (2026-09-11): masterBelongsToSalon(masterId, salonId) and the D3 check below
        // are the SAME existsByIdAndSalonId predicate. On the own-row branch we already prove it
        // here — capture the result and reuse it for D3 instead of re-querying. Stays null (and D3
        // falls back to its own query) on the owner/admin fast path, where this branch never runs —
        // that path's query count (3 for owner, 2 for admin) is unchanged. Only assigned when
        // ownsMasterRow is true: `||` short-circuits masterBelongsToSalon() away otherwise, so a
        // non-owning SALON_MASTER still costs exactly the one findByIdWithUserAndSalon query before
        // its 403, same as before.
        Boolean masterBelongsToSalon = null;
        if (!authz.hasManagementAccess(salonId, actorId)) {
            boolean ownsMasterRow = masterRepository.findByIdWithUserAndSalon(masterId)
                    .map(m -> m.getUser() != null && m.getUser().getId().equals(actorId))
                    .orElse(false);
            if (ownsMasterRow) {
                masterBelongsToSalon = authz.masterBelongsToSalon(masterId, salonId);
            }
            if (!ownsMasterRow || !masterBelongsToSalon) {
                throw new ForbiddenException("Access denied");
            }
        }
        boolean masterExistsInSalon = masterBelongsToSalon != null
                ? masterBelongsToSalon
                : masterRepository.existsByIdAndSalonId(masterId, salonId);
        if (!masterExistsInSalon) {
            throw new NotFoundException("Master not found: " + masterId);
        }

        // ADDITIVE pagination (2026-09-13 audit, P7). This used to hard-code
        // PageRequest.of(0, SALON_MASTER_SERVICES_PAGE_CAP) and log.warn on exact-cap — truncation
        // was DETECTED but never ESCAPABLE. The controller now supplies a Pageable defaulting to
        // that same size, so every existing caller is byte-identical while a caller who does hit
        // the cap can page past it. The warn is kept and — since the cycle-2 audit (B10) — genuinely
        // narrowed to the first page by a `pageNumber == 0` gate: it flags the boundary for a
        // client that is not paging, and stays silent for one that is. Until B10 the comment
        // claimed that narrowing and the code had no gate at all, so a legitimate client paging
        // with ?size=50 logged a warning on every full page.
        List<MasterServiceResponse> services = masterServiceRepository
                .findByMasterIdAndIsActiveTrueWithGraph(masterId, pageable)
                .stream()
                .map(MasterServiceResponse::from)
                .map(withCategoryLabels(categoryDisplayNames()))
                .toList();

        if (pageable.getPageNumber() == 0 && services.size() == pageable.getPageSize()) {
            log.warn(
                    "getSalonMasterServices returned exactly the {} row page size for salonId={} "
                            + "masterId={} page={} — a non-paging client may be truncated",
                    pageable.getPageSize(), salonId, masterId, pageable.getPageNumber());
        }

        return services;
    }

    @Transactional
    // Controller applies the role-only fast gate (hasAnyRole SALON_OWNER/INDEPENDENT_MASTER);
    // ownership is enforced here (anti-bug §D/§B14 defense-in-depth) so a future non-HTTP caller
    // cannot bypass the SpEL @PreAuthorize. Reuses the same findOwnerUserId projection the SpEL
    // gate uses — no extra entity load.
    public void deactivateServiceDefinition(UUID actorId, UUID serviceDefId) {
        authz.enforceCanManageServiceDefinition(actorId, serviceDefId);

        // Step 1: identify only the masters that actually use this service definition
        // so the afterCommit eviction targets their cache entries instead of flushing
        // every master (replacing allEntries=true, anti-bug §F).
        List<UUID> affectedMasterIds =
                masterServiceRepository.findMasterIdsByServiceDefinitionId(serviceDefId);
        // Deactivation CAN flip search membership (a master's last active service) — bracket it.
        MasterSearchVisibilityGuard.Snapshot searchBefore = searchVisibilityGuard.capture(affectedMasterIds);

        // Step 2: register the targeted eviction to run after commit so a parallel
        // reader cannot repopulate stale entries between eviction and commit.
        evictMasterServicesCache(affectedMasterIds);
        masterProfileCacheEvictor.evictBookingSlugInfoAfterCommit(affectedMasterIds);

        // Fix MEDIUM-9 PERF: deactivating a service definition also invalidates
        // available-slots cache entries for affected masters. Clients may otherwise see
        // stale slot data for the inactive service until the cache TTL expires.
        // Date-specific eviction is not feasible here (no date context at deactivation
        // time), so eviction is by the Caffeine prefix scan pattern (anti-bug §F rule 6) — but see
        // MEDIUM-3 (Phase-307 perf audit) just below: the direct synchronous call this comment used
        // to describe is gone, because evictBookableFutureSlotsCache's off-thread sweep already
        // covers "available-slots" as a superset (SlotCalculationService#BOOKING_WRITE_CACHES).
        // Duplicating it here scanned the same cache, for the same masters, twice — once
        // synchronously on the committing thread, which is exactly what
        // MasterCachePrefixEvictor's javadoc says must not happen.

        // Fix #6 PERF: deactivation removes this definition from every performing master's bookable set,
        // so the shared master-service-bookable free-slot verdict (gating the booking master-list) is now
        // stale for each affected master — evict it by master prefix, alongside masterServices/available-slots.
        evictBookableFutureSlotsCache(affectedMasterIds);

        // Fix #2/#6 PERF: a SALON-owned definition leaving the bookable set changes the salon catalogue.
        // findSalonOwnerId returns the salon id only for a SALON-owned def (empty → master-owned, which
        // post-Phase-302 means an INDEPENDENT master with no salon catalogue entry to evict — a salon
        // master's definitions are SALON-owned, so this branch already resolves their salon id).
        // Resolved before the UPDATE (deactivation flips is_active, not ownerType).
        evictSalonCatalogAfterCommit(serviceRepository.findSalonOwnerId(serviceDefId).orElse(null));

        // Step 3: execute the update; check after registration so the callback is a
        // no-op when the method throws (transaction rolls back, afterCommit never fires).
        // Phase 342 D6: row-lock the definition FIRST (the same single-row FOR UPDATE the photo upload/delete
        // use), read the photo's R2 key from the LOCKED row, then deactivate (the UPDATE nulls the pointers
        // itself — Phase 342 F) and delete the blob after commit (best-effort). A pre-lock read left a window
        // where an upload committing between the read and the UPDATE had its NEW pointer nulled while only
        // the stale key was purged — an orphaned blob. Now such an upload either commits before the lock
        // (its key is the one read) or blocks until this commit and then answers 404 on its in-lock
        // active re-check.
        ServiceDefinition locked = serviceRepository.findByIdForUpdate(serviceDefId)
                .orElseThrow(() -> new NotFoundException("Service definition not found: " + serviceDefId));
        String photoKey = locked.getPhotoR2Key();

        int updated = serviceRepository.deactivateById(serviceDefId);
        if (updated == 0) {
            throw new NotFoundException("Service definition not found: " + serviceDefId);
        }

        if (photoKey != null) {
            servicePhotoBlobPurger.purgeAfterCommit(serviceDefId, photoKey);
        }

        // Fix MEDIUM-6 PERF: replace N individual UPDATE round-trips with a single bulk
        // statement — 50 masters = 1 query instead of 50.
        if (!affectedMasterIds.isEmpty()) {
            masterRepository.refreshMinEffectivePriceForAll(affectedMasterIds);
        }
        searchVisibilityGuard.clearSearchCachesIfFlipped(searchBefore);
    }

    /**
     * Applies a partial update to a {@link ServiceDefinition}.
     *
     * <p>Only non-null fields in the request are written; null fields are treated as
     * "no change". The controller applies the role-only fast gate; ownership (plus the Phase 345
     * owner-performed catalogue gate for {@code SALON_ADMIN}) is enforced here first via
     * {@code enforceCanManageServiceDefinition} — same split as {@link #deactivateServiceDefinition}.
     *
     * <p>After the update commits, the {@code masterServices} cache entries for all
     * masters using this definition are evicted (anti-bug §F afterCommit pattern)
     * so that the next read reflects the new data.
     */
    @Transactional
    public ServiceDefinitionResponse updateServiceDefinition(UUID actorId, UUID serviceDefId,
            UpdateServiceDefinitionRequest request) {
        authz.enforceCanManageServiceDefinition(actorId, serviceDefId);

        ServiceDefinition definition = serviceRepository.findByIdWithServiceType(serviceDefId)
                .orElseThrow(() -> new NotFoundException("Service definition not found: " + serviceDefId));

        // The duplicate guard lives INSIDE applyPatchFields, in its query-only first phase before
        // any setter fires — see the comment there. It cannot run after this call: by then the
        // entity is dirty and its own query would trigger the flush that violates the index.
        applyPatchFields(definition, request);

        // saveAndFlush + translation as the race backstop, mirroring the create paths: if a
        // concurrent transaction commits the same (owner, type) between the guard and this
        // write, the violation surfaces HERE (inside the catch) rather than at commit-time
        // flush outside any handler, so the caller still gets DUPLICATE_SERVICE.
        ServiceDefinition saved = persistDefinition(definition);

        List<UUID> affectedMasterIds =
                masterServiceRepository.findMasterIdsByServiceDefinitionId(serviceDefId);
        evictMasterServicesCache(affectedMasterIds);
        masterProfileCacheEvictor.evictBookingSlugInfoAfterCommit(affectedMasterIds);
        // Name/price/duration/category changes alter the catalogue's rendered content (perf/security #2).
        evictSalonCatalogAfterCommit(salonCatalogIdOf(saved));

        return ServiceDefinitionResponse.from(saved);
    }

    /**
     * Evicts the caches a service-photo change invalidates (Phase 342; the exact set the removed
     * {@code updateServicePhoto} evicted): {@code masterServices} for every master using the definition
     * and the owning salon's catalogue entry. Called by {@code MediaService} AFTER its write transaction
     * has committed, so both evictors take their no-transaction (immediate) branch.
     */
    public void evictServicePhotoCaches(UUID serviceDefId, OwnerType ownerType, UUID ownerId) {
        List<UUID> definitionMasterIds = masterServiceRepository.findMasterIdsByServiceDefinitionId(serviceDefId);
        evictMasterServicesCache(definitionMasterIds);
        masterProfileCacheEvictor.evictBookingSlugInfoAfterCommit(definitionMasterIds);
        evictSalonCatalogAfterCommit(ownerType == OwnerType.SALON ? ownerId : null);
    }

    /**
     * Applies PATCH-semantics: only non-null fields in {@code request} are written
     * to {@code definition}. Null fields are ignored — the entity retains its
     * existing value for those attributes.
     *
     * <p>Price block: if ALL four price fields are null the block is treated as absent
     * and the existing pricing is preserved. When any price field is non-null the full
     * mode payload has already been validated by {@code @ServicePriceValid}; this method
     * applies all three price columns atomically.
     *
     * <p><b>Two strictly ordered phases.</b> Every query this PATCH needs runs first
     * ({@link #resolvePatchServiceType}) while the managed entity is still CLEAN; only then
     * does any setter fire. Interleaving them cost a second UPDATE: a PATCH carrying BOTH
     * {@code category} and {@code serviceTypeId} used to set the category, then run the
     * duplicate guard's JPQL over {@code ServiceDefinition} — an overlapping query space, so
     * Hibernate's AUTO flush mode pushed the category-only UPDATE mid-method, the remaining
     * setters re-dirtied the entity, and {@code persistDefinition}'s {@code saveAndFlush}
     * emitted a second UPDATE. That early flush also took the row's write lock sooner than
     * necessary. Keeping the entity clean until the mutate phase collapses it back to one
     * flush and one lock acquisition at the end of the transaction.
     */
    private void applyPatchFields(ServiceDefinition definition,
            UpdateServiceDefinitionRequest request) {

        // ---- Phase 1: resolve + validate. Queries only; the entity stays clean. ----
        ServiceType resolvedServiceType = resolvePatchServiceType(definition, request);

        // ---- Phase 2: mutate. The entity goes dirty here; no query may run past this line. ----
        if (request.category() != null) {
            definition.setCategory(request.category());
        }
        if (resolvedServiceType != null) {
            definition.setServiceType(resolvedServiceType);
        }

        applyNamePatch(definition, request);

        if (request.description() != null) {
            definition.setDescription(request.description());
        }
        if (request.baseDurationMinutes() != null) {
            definition.setBaseDurationMinutes(request.baseDurationMinutes());
        }
        if (request.bufferMinutesAfter() != null) {
            definition.setBufferMinutesAfter(request.bufferMinutesAfter());
        }

        // Price block — treat as atomic: all four null = absent (no change).
        // @ServicePriceValid already guarantees consistency when any field is non-null.
        boolean priceBlockPresent = request.priceType() != null
                || request.price() != null
                || request.priceMin() != null
                || request.priceMax() != null;

        if (priceBlockPresent) {
            applyPriceMode(definition, request.priceType(), request.price(), request.priceMin(), request.priceMax());
        }
    }

    /**
     * Phase 1 of {@link #applyPatchFields}: runs every query the PATCH needs and returns the
     * resolved {@link ServiceType} to assign, or {@code null} to leave the existing type alone.
     *
     * <p>Writes NOTHING to {@code definition} — that is the whole point. Both checks below issue
     * SQL, and Hibernate's AUTO flush mode pushes pending changes whose query space overlaps
     * before executing a query. Two consequences, both load-bearing:
     * <ul>
     *   <li>The duplicate guard MUST see a clean entity. If the colliding copy key (type,
     *       duration, name) were already assigned, the flush would emit the UPDATE and the V233
     *       index ({@code ux_service_def_owner_type_duration_name_active}) would fire
     *       INSIDE the finder call — the check could never win, and the caller would get the
     *       generic {@code DataIntegrityViolationException} 409 with no {@code data.code} instead
     *       of {@code DUPLICATE_SERVICE}.</li>
     *   <li>A category-only dirty is harmless to the index (category is not part of the key) but
     *       still forces its own UPDATE + row lock, which is the perf half of the same fix.</li>
     * </ul>
     *
     * <p>Validation ordering is preserved from the interleaved version: the category is validated
     * first, then the type is resolved + active-checked + category-matched, so an invalid request
     * still gets its 400 rather than a 409.
     *
     * <p>The effective category — the request's new one, or the entity's existing one when the
     * PATCH does not change it — is computed into a local precisely because the setter has not
     * run yet.
     *
     * @return the type to assign, or {@code null} when the request does not change it
     * @throws BusinessException          (400) unknown/inactive category, or a type that does not
     *                                    belong to the effective category
     * @throws DuplicateServiceException  (409) the owner already offers an active copy with the
     *                                    effective (type, duration, name) of this row
     */
    @Nullable
    private ServiceType resolvePatchServiceType(ServiceDefinition definition,
            UpdateServiceDefinitionRequest request) {

        // B504 (SVC-56, track D4): re-sending the service's CURRENT category is not new use, so a category the
        // operator has since hidden does not block editing an existing service (the mobile edit form re-sends it).
        if (request.category() != null && !request.category().equals(definition.getCategory())) {
            validateCategoryActive(request.category());
        }
        String effectiveCategory =
                request.category() != null ? request.category() : definition.getCategory();

        // Service type (PATCH): null = leave unchanged (never clears).
        ServiceType serviceType = null;
        if (request.serviceTypeId() == null) {
            // Category-only PATCH: the existing service type is not re-resolved, so re-check that
            // it still belongs to the incoming category. Without this guard a category change
            // silently orphans the existing service type (effective pair inconsistent:
            // definition.category != serviceType.platformCategoryName).
            ServiceType existing = definition.getServiceType();
            if (request.category() != null && existing != null
                    && !Objects.equals(existing.getPlatformCategoryName(), effectiveCategory)) {
                throw new BusinessException(HttpStatus.BAD_REQUEST,
                        "service type does not belong to the selected category");
            }
        } else {
            // B504 (D4): the service's CURRENT type may be re-sent even when hidden; any other type must be active.
            ServiceType existing = definition.getServiceType();
            boolean keepsCurrentType = existing != null && request.serviceTypeId().equals(existing.getId());
            serviceType = resolveServiceType(request.serviceTypeId(), effectiveCategory, !keepsCurrentType);
        }

        assertPatchKeepsCopyUnique(definition, request, serviceType);
        return serviceType;
    }

    /**
     * Phase 464 — runs the duplicate guard whenever the PATCH touches any part of the V233 key
     * (type, base duration or name), against the row's EFFECTIVE post-PATCH values: the request's
     * value where present, the stored one otherwise. The effective name follows
     * {@link #applyNamePatch} exactly (blank → the effective type's {@code nameUk}). excludeId = this
     * row, so re-submitting the row's own current values is a no-op rather than a self-collision.
     * Called while the entity is still CLEAN (see {@link #resolvePatchServiceType}).
     */
    private void assertPatchKeepsCopyUnique(ServiceDefinition definition,
            UpdateServiceDefinitionRequest request, @Nullable ServiceType newServiceType) {
        if (request.serviceTypeId() == null && request.baseDurationMinutes() == null
                && request.name() == null) {
            return;
        }
        ServiceType effectiveType = newServiceType != null ? newServiceType : definition.getServiceType();
        int effectiveDuration = request.baseDurationMinutes() != null
                ? request.baseDurationMinutes() : definition.getBaseDurationMinutes();
        String effectiveName = definition.getName();
        if (request.name() != null) {
            String canonical = canonicalName(request.name());
            effectiveName = !canonical.isEmpty() || effectiveType == null
                    ? canonical : effectiveType.getNameUk();
        }
        assertNoActiveDuplicate(definition.getOwnerType(), definition.getOwnerId(),
                effectiveType, effectiveDuration, effectiveName, definition.getId());
    }

    /**
     * Applies PATCH name semantics:
     * <ul>
     *   <li>{@code name} absent ({@code null}) — leave the existing name unchanged.</li>
     *   <li>{@code name} present and non-blank — overwrite with the supplied value.</li>
     *   <li>{@code name} present but blank (whitespace) — default to the (now effective)
     *       service type's Ukrainian display name. If no service type is set on the entity
     *       after this PATCH, reject with a clear validation error rather than persisting blank.</li>
     * </ul>
     *
     * <p>Called after the service-type patch so {@code definition.getServiceType()} already
     * reflects any type change made by this same request.
     */
    private void applyNamePatch(ServiceDefinition definition, UpdateServiceDefinitionRequest request) {
        if (request.name() == null) {
            return;
        }
        String canonical = canonicalName(request.name());
        if (!canonical.isEmpty()) {
            definition.setName(canonical);
            return;
        }
        // Explicitly blank name — default to the effective service type's Ukrainian name.
        ServiceType effectiveType = definition.getServiceType();
        if (effectiveType == null) {
            throw new BusinessException(HttpStatus.BAD_REQUEST, "Name or service type is required");
        }
        definition.setName(effectiveType.getNameUk());
    }

    /**
     * Sets the three price columns on the entity from the validated mode payload.
     *
     * <p>Invariant (enforced upstream by {@code @ServicePriceValid}):
     * <ul>
     *   <li>FIXED: {@code price} non-null, stored in {@code basePrice}; {@code priceMax} = null.</li>
     *   <li>RANGE: {@code priceMin} stored in {@code basePrice}, {@code priceMax} non-null.
     *       {@code base_price} = floor, so {@code masters.min_effective_price} (V58) remains correct.</li>
     * </ul>
     */
    private void applyPriceMode(ServiceDefinition definition, PriceType priceType,
                                 BigDecimal price, BigDecimal priceMin,
                                 BigDecimal priceMax) {
        definition.setPriceType(priceType);
        if (priceType == PriceType.FIXED) {
            definition.setBasePrice(price);
            definition.setPriceMax(null);
        } else {
            // RANGE: base_price = minimum (floor), price_max = ceiling.
            // min_effective_price = MIN(COALESCE(price_override, base_price)) — still correct.
            definition.setBasePrice(priceMin);
            definition.setPriceMax(priceMax);
        }
    }

    @Transactional(readOnly = true)
    public List<CatalogCategoryResponse> getCategories() {
        return catalogCategoryLookup.getAll();
    }

    /**
     * A salon's public, bookable service catalog grouped by category (Phase 13.6,
     * {@code GET /salons/{salonId}/services}).
     *
     * <p><b>Free-slot bookability gate (Phase 23.x — CRITICAL fix).</b> A service appears here
     * only if at least one performing master is actually BOOKABLE — active, in this salon, actively
     * assigned, and with ≥1 free future slot after existing bookings are subtracted. This is the same
     * verdict the booking master-list uses ({@code BookingMasterService#getBookableMasters}), so the
     * catalogue and the master picker can never disagree. Candidate assignments are loaded once
     * ({@code findBookableAssignmentsBySalon}), grouped by master, and EVERY master's schedule + booking
     * window is resolved in ONE statement each — total, not per master — by
     * {@code SlotCalculationService#filterBookableAssignmentsBatch} (Phase 315: O(1) heavy loads for
     * the whole salon, not O(distinct masters); see that method's javadoc and
     * {@code SalonCatalogueBatchLoadIT} for the statement-count gate).
     *
     * <p><b>Caching (perf/security #2).</b> Cached in {@code salon-service-catalog} keyed on
     * {@code salonId} (60-sec TTL, {@code sync=true}) — this is a {@code permitAll} endpoint whose body
     * runs a free-slot compute per hit (one batched schedule resolve + one batched booking load for the
     * whole salon, Phase 315), a DB-amplification / stampede surface without a result cache. {@code
     * sync=true} collapses the
     * thundering herd when a popular salon's entry expires (§F-7). Explicit eviction runs afterCommit via
     * {@link SalonCatalogCacheEvictor} from every write that can flip the bookable-service set: a
     * booking / cancellation / schedule change on any master in the salon (evicted at those write sites
     * by the master's salon id) and this service's own definition mutations (create / assign / update /
     * photo / deactivate). The 60-sec TTL is only a backstop.
     *
     * <p>The result is the WHOLE catalog (not paginated) so the mobile client can group it by
     * category client-side; the candidate query is bounded by salon scope, not a caller-supplied size.
     *
     * <p><b>Pricing (Phase 314).</b> Each row's {@code priceType}/{@code priceMin}/{@code priceMax}/
     * {@code priceDisplay} is the union hull of its bookable masters' RESOLVED bands — see
     * {@link #priceForSalonCatalogue} — never the shared {@link ServiceDefinition}'s own band. This
     * costs no extra query: the same {@code candidates} loaded above carry every value the
     * aggregation needs (D5).
     */
    @Transactional(readOnly = true)
    @Cacheable(value = "salon-service-catalog", key = "#salonId", sync = true)
    public SalonServiceCatalogResponse getSalonServiceCatalog(UUID salonId) {
        return buildSalonCatalogSnapshot(salonId).catalog();
    }

    /**
     * Phase 391 audit (perf MEDIUM-1) — {@link #getSalonServiceCatalog}'s catalogue PLUS, per catalogue service,
     * its bookable performers as {@code (masterId, masterServiceId)}, both from ONE candidate load and ONE
     * {@code filterBookableAssignmentsBatch} run. For the public salon booking page ({@code GET /book/s/{slug}/info}),
     * whose {@code serviceCoverage} previously re-ran the candidate query and the batch gate a second time.
     *
     * <p><b>Same verdict as the app.</b> {@code catalog} is built by the very code path behind
     * {@link #getSalonServiceCatalog} (same private builder), and {@code coverage} is the per-definition grouping of
     * the same bookable assignments that price each catalogue row — the batched form of the app's per-service
     * {@code BookingMasterService#getBookableMasters} verdict (pinned by {@code SalonCatalogueBatchLoadIT}'s
     * batch-vs-singleton differential and {@code PublicSalonBookingInfoIT}'s per-service parity case).
     *
     * <p><b>Cached</b> in {@value #SALON_CATALOG_SNAPSHOT_CACHE} keyed {@code salonId} ({@code sync = true}, §F-7),
     * evicted by every {@link SalonCatalogCacheEvictor} call together with {@code salon-service-catalog}, so the two
     * caches share one freshness bound. A separate entry from {@code salon-service-catalog} (no self-invocation
     * through the proxy): a cold app read and a cold booking-page read each cost one batch, never two.
     */
    @Transactional(readOnly = true)
    @Cacheable(value = SALON_CATALOG_SNAPSHOT_CACHE, key = "#salonId", sync = true)
    public SalonCatalogSnapshot getSalonCatalogSnapshot(UUID salonId) {
        return buildSalonCatalogSnapshot(salonId);
    }

    /** The shared, uncached body of {@link #getSalonServiceCatalog} and {@link #getSalonCatalogSnapshot}. */
    private SalonCatalogSnapshot buildSalonCatalogSnapshot(UUID salonId) {
        List<MasterServiceAssignment> candidates =
                masterServiceRepository.findBookableAssignmentsBySalon(salonId);
        if (candidates.isEmpty()) {
            return SalonCatalogSnapshot.EMPTY;
        }
        Map<UUID, List<MasterServiceAssignment>> bookableByDefinition = bookableDefinitions(candidates);
        if (bookableByDefinition.isEmpty()) {
            return SalonCatalogSnapshot.EMPTY;
        }
        return new SalonCatalogSnapshot(toSalonCatalog(bookableByDefinition), coverageOf(bookableByDefinition));
    }

    /** Definition id → its bookable {@code (masterId, masterServiceId, durationMinutes)} refs — pure in-memory, zero statements. */
    private static Map<UUID, List<SalonServiceMasterRef>> coverageOf(
            Map<UUID, List<MasterServiceAssignment>> bookableByDefinition) {
        Map<UUID, List<SalonServiceMasterRef>> coverage = new LinkedHashMap<>();
        bookableByDefinition.forEach((definitionId, assignments) -> coverage.put(definitionId, assignments.stream()
                .map(msa -> new SalonServiceMasterRef(msa.getMaster().getId(), msa.getId(),
                        msa.effectiveDurationMinutes()))
                .toList()));
        return coverage;
    }

    /** Groups, orders and prices the bookable definitions — the unchanged pre-391-audit catalogue body. */
    private SalonServiceCatalogResponse toSalonCatalog(
            Map<UUID, List<MasterServiceAssignment>> bookableByDefinition) {
        CategoryOrderAndNames orderAndNames = buildCategoryOrderAndNames();
        Map<String, Integer> categoryOrder = orderAndNames.order();
        Map<String, String> categoryDisplayNames = orderAndNames.displayNames();

        // Phase 314 D2 — one representative ServiceDefinition per surviving group, sorted
        // (category, name) exactly as the pre-314 `bookableDefinitions` did; the assignment list
        // behind each definition is what D1's aggregation reads, never the definition alone.
        List<ServiceDefinition> definitions = bookableByDefinition.values().stream()
                .map(assignments -> assignments.get(0).getServiceDefinition())
                .sorted(Comparator
                        .comparing((ServiceDefinition sd) -> Objects.requireNonNullElse(sd.getCategory(), ""))
                        .thenComparing(ServiceDefinition::getName))
                .toList();

        Map<String, List<ServiceDefinition>> byCategory = definitions.stream()
                .collect(Collectors.groupingBy(
                        sd -> Objects.requireNonNullElse(sd.getCategory(), ""),
                        LinkedHashMap::new,
                        Collectors.toList()));

        List<SalonServiceCategoryGroup> categories = byCategory.entrySet().stream()
                .sorted(Comparator
                        .<Map.Entry<String, List<ServiceDefinition>>>comparingInt(
                                e -> categoryOrder.getOrDefault(e.getKey(), Integer.MAX_VALUE))
                        .thenComparing(Map.Entry::getKey))
                .map(e -> new SalonServiceCategoryGroup(
                        e.getKey(),
                        categoryDisplayNames.getOrDefault(e.getKey(), e.getKey()),
                        e.getValue().size(),
                        e.getValue().stream()
                                .map(sd -> priceForSalonCatalogue(sd, bookableByDefinition.get(sd.getId()))
                                        .withCategoryDisplayName(categoryDisplayNames.get(e.getKey())))
                                .toList()))
                .toList();

        return new SalonServiceCatalogResponse(categories);
    }

    /**
     * The salon-catalogue price hull for each of {@code serviceDefIds} — keyed by
     * {@code service_definitions.id}, spanning arbitrarily many salons in ONE pass.
     *
     * <p><b>Why it exists.</b> The BEAUTY WISH LIST's SALON arm
     * ({@code FavoriteService#listServiceFavorites}) advertises a saved salon service at the price
     * the client will actually be offered, which is the catalogue's cross-master hull — the
     * definition's own band is NOT that number once a master carries an own band (Phase 311 D9).
     * This method is the shared seam: it runs the same candidate predicate, the same free-slot
     * bookability gate and the same {@link ServicePricing#hullOfAssignments} fold that
     * {@link #getSalonServiceCatalog} runs, so a wish-list row and the catalogue tile it was saved
     * from cannot print different numbers.
     *
     * <p><b>Statement count is O(1) in the number of rows, not O(rows) or O(salons).</b> One
     * candidate load ({@code MasterServiceRepository#findBookableAssignmentsForSalonServices}) for
     * the WHOLE id set, then {@link #bookableDefinitions}' single
     * {@code SlotCalculationService#filterBookableAssignmentsBatch} — one schedule-resolve and one
     * booking-load statement for every master across every salon COMBINED (Phase 315). Three
     * statements for a full page; three for a single row. Deliberately NOT a loop over
     * {@link #getSalonServiceCatalog} per distinct salon, which would be one candidate load plus
     * two batched loads PER SALON and would additionally build (and cache) the whole catalogue of
     * each salon to read one row out of it.
     *
     * <p><b>Not cached, deliberately — and NOT a gap beside the cached catalogue (2026-09-15 perf
     * audit MEDIUM-4, rejected).</b> The obvious-looking objection is that {@code getSalonServiceCatalog}
     * has a {@code salon-service-catalog} entry while its twin here has none. They are not twins.
     * That cache holds a WHOLE catalogue keyed by {@code salonId}; this call asks for a handful of
     * arbitrary {@code service_definitions} ids chosen by one client's wish list. Neither can serve
     * the other: a salon-keyed entry cannot answer a subset query without being built in full (which
     * is the cost this method exists to avoid — see the paragraph above), and a
     * {@code serviceDefId → Hull} cache would be a 38th cache whose only sharing is one wish list
     * hitting another wish list that saved the very same service, at a 60-second TTL. The eviction
     * surface it would add (every schedule write, every booking write, every band edit, for every
     * master who performs the id) buys a hit rate close to zero. The heavy loads underneath this
     * method are the ones Phase 315 batched and the 2026-09-15 fold bound
     * ({@code MasterScheduleService#reduceEffectiveRangeBatch}) shortened; that is where the cost
     * was, and it is paid there.
     *
     * <p><b>Precondition — this method performs NO authorization (2026-09-15 security LOW).</b> It
     * trusts {@code serviceDefIds} completely: it neither knows nor asks who is calling, and it
     * happily prices any live SALON-owned definition whose id is handed to it. <b>Every caller must
     * pass only ids the caller is already entitled to see.</b> The sole caller satisfies that by
     * construction — {@code FavoriteService#listServiceFavorites} derives the ids from a page already
     * filtered by the authenticated {@code client_id}, so a client can only ever ask about rows they
     * saved. The disclosure is bounded anyway (the same hull is served anonymously by the
     * {@code permitAll} {@code GET /salons/&#123;salonId&#125;/services}), which is why this stays a
     * documented contract rather than an ownership check — but a future caller that derives ids from
     * client-supplied input MUST authorize them first, here or above.
     *
     * <p><b>An absent key means "no bookable master priced it"</b> — the id was not a live
     * SALON-owned definition, nobody bookable performs it, or every contributor resolved to a null
     * floor. The map is never populated with a half-formed band, and the CALLER decides what to
     * render for a missing key (the wish list falls back to the definition's own band; the
     * catalogue omits such a row entirely). An empty {@code serviceDefIds} short-circuits before
     * any query — an empty {@code IN} list never reaches the database.
     */
    @Transactional(readOnly = true)
    public Map<UUID, ServicePricing.Hull> hullsForSalonServices(Collection<UUID> serviceDefIds) {
        if (serviceDefIds.isEmpty()) {
            return Map.of();
        }

        List<MasterServiceAssignment> candidates =
                masterServiceRepository.findBookableAssignmentsForSalonServices(serviceDefIds);
        if (candidates.isEmpty()) {
            return Map.of();
        }

        Map<UUID, ServicePricing.Hull> hulls = new LinkedHashMap<>();
        bookableDefinitions(candidates).forEach((serviceDefId, assignments) ->
                ServicePricing.hullOfAssignments(assignments)
                        .ifPresent(hull -> hulls.put(serviceDefId, hull)));
        return hulls;
    }

    /**
     * Groups the candidate assignments by master, runs the batched free-slot gate ONCE for the WHOLE
     * candidate set ({@code SlotCalculationService#filterBookableAssignmentsBatch} — Phase 315: one
     * schedule resolve statement and one booking-load statement for every master COMBINED, not one
     * of each per master), and returns the surviving assignments grouped by {@code serviceDefinition.id}
     * (Phase 314 D2). Nothing here is salon-scoped, which is why {@link #hullsForSalonServices} can
     * reuse it verbatim for a candidate set spanning many salons — the gate is per MASTER. Earlier this collapsed straight to distinct {@link ServiceDefinition}s and threw
     * the assignments away; that made it impossible to tell WHICH masters' bands should price the row,
     * so this reshaping is required before {@link #priceForSalonCatalogue} can aggregate correctly —
     * aggregating over the raw, un-filtered {@code candidates} would let a filtered-out master's band
     * still set the salon's displayed floor or ceiling.
     *
     * <p><b>Phase 315 — batching changed WHEN rows load, never WHAT this method returns.</b> The
     * pre-315 body called {@code filterBookableAssignments} once per master in a loop; this calls
     * {@code filterBookableAssignmentsBatch} exactly once with every master's candidates pre-grouped.
     * The per-master gate logic, the per-master {@code verdictByDuration} memo and the free-slot walk
     * are byte-for-byte the same code, reached through one call instead of N — the union this method
     * assembles from the batch result is identical, master for master and assignment for assignment, to
     * the union the old per-master loop assembled (pinned by {@code SalonCatalogueBatchLoadIT} case 11,
     * the non-vacuous batch-vs-N-singleton-calls differential).
     *
     * <p><b>Phase 305 D1 — the free-slot gate applied here is DELIBERATE contract, not a bug.</b> A
     * candidate assignment is kept only when the batched gate finds its master a free future slot for
     * the service's effective duration; a master with NO working hours configured resolves zero
     * effective schedule days and is therefore filtered out entirely, so NONE of their services reach
     * the salon catalogue — even though Phases 302/303 make those definitions genuinely
     * {@code SALON}-owned. {@code GET /salons/{salonId}/services} answers "what can a client book here
     * right now?", not "what does this salon's staff list on paper?", and this is the call frame where
     * that answer is enforced.
     *
     * <p><b>Do not "fix" this.</b> Any future finding titled "a master's services are missing from
     * the salon catalogue" must first check whether that master has working hours configured — see
     * {@code SalonCatalogueVisibilityIT#should_notBeVisible_when_masterHasNoWorkingHours_pinningD1AsDeliberate}
     * (Phase 305 D1/D2 condition 5), which pins exactly this behaviour as deliberate.
     */
    private Map<UUID, List<MasterServiceAssignment>> bookableDefinitions(
            List<MasterServiceAssignment> candidates) {
        Map<UUID, List<MasterServiceAssignment>> byMaster = candidates.stream()
                .collect(Collectors.groupingBy(a -> a.getMaster().getId()));

        Map<UUID, List<MasterServiceAssignment>> bookableByMaster =
                slotCalculationService.filterBookableAssignmentsBatch(byMaster);

        Map<UUID, List<MasterServiceAssignment>> bookableByDefinition = new LinkedHashMap<>();
        for (List<MasterServiceAssignment> bookable : bookableByMaster.values()) {
            for (MasterServiceAssignment msa : bookable) {
                bookableByDefinition
                        .computeIfAbsent(msa.getServiceDefinition().getId(), key -> new ArrayList<>())
                        .add(msa);
            }
        }

        return bookableByDefinition;
    }

    /**
     * Phase 314 D1/D3 — prices one salon-catalogue row as the union hull of {@code assignments}'
     * RESOLVED bands, never {@code sd}'s own band. The fold itself lives in
     * {@link ServicePricing#hullOfAssignments} — the ONE implementation, shared with the wish
     * list's SALON arm ({@code FavoriteService.listServiceFavorites} via
     * {@link #hullsForSalonServices}) so a saved salon service and the catalogue tile it was
     * saved from cannot print different numbers. Pure in-memory work over the already-loaded,
     * already-bookable-filtered assignment list — no repository call happens here (D5): the
     * statement count for this method is zero.
     *
     * <p>{@code assignments} is guaranteed non-empty and non-null by construction — it is exactly
     * the value {@link #bookableDefinitions} stored under {@code sd.getId()}, which is only ever
     * populated by an {@code add}, never a put of an empty list. An EMPTY hull is therefore only
     * reachable when every contributor resolves to a null floor (D1, case 14); it falls back to
     * the definition's own band rather than emitting a half-formed one.
     */
    private ServiceDefinitionResponse priceForSalonCatalogue(
            ServiceDefinition sd, List<MasterServiceAssignment> assignments) {
        return ServicePricing.hullOfAssignments(assignments)
                .map(hull -> ServiceDefinitionResponse.fromSalonAggregate(sd, hull))
                .orElseGet(() -> ServiceDefinitionResponse.from(sd));
    }

    /**
     * {@code buildCategoryOrderAndNames()}'s return shape — the ordinal-position map used to
     * sort {@link #getSalonServiceCatalog} groups, and the sibling {@code name -> displayName}
     * map used to resolve the human-readable category header. Both are derived from a single
     * pass over the same {@link PlatformCategoryOrderLookup#getApprovedIncludingHidden()} list so the
     * cached lookup is not queried twice per request.
     */
    private record CategoryOrderAndNames(Map<String, Integer> order, Map<String, String> displayNames) {
    }

    /**
     * Builds a {@code category name -> ordinal position} map, and a sibling {@code category
     * name -> displayName} map, from the approved+active {@link PlatformCategory} rows, in the
     * same display order the category picker already uses ({@link
     * PlatformCategoryRepository#findApprovedActive}, {@code ORDER BY displayName} —
     * {@link PlatformCategory} carries no explicit {@code sortOrder} column). A {@code
     * ServiceDefinition.category} value with no entry in these maps (inactive/legacy/unknown
     * category) sorts alphabetically AFTER every known category, and falls back to the raw
     * category slug itself as its display name, in {@link #getSalonServiceCatalog}.
     *
     * <p>Deliberately NOT {@link #getCategories()} / {@link CatalogCategoryLookup}: that
     * returns the separate, orphaned "System A" {@code service_categories} table keyed by
     * {@code nameUk}/{@code nameEn} display strings (e.g. {@code "Nails"}) — those never
     * match {@code ServiceDefinition.category}, which stores the live {@link PlatformCategory
     * #getName()} canonical code (e.g. {@code "MANICURE"}). Using {@code getCategories()}
     * here would silently never match anything, degrading every group to alphabetical order
     * and its raw slug as the display name.
     *
     * <p>Delegates the {@code findApprovedActive()} query through {@link
     * PlatformCategoryOrderLookup} (a separate {@code @Cacheable} bean, 60-min TTL) instead of
     * calling {@link #platformCategoryRepository} directly: this data is static,
     * admin-approval-gated reference data identical across every request, so re-querying it on
     * every public {@link #getSalonServiceCatalog} hit was pure waste. A same-class
     * {@code @Cacheable} method would not intercept via the AOP proxy on this self-invocation
     * (same caveat documented on {@link #searchServiceTypes}), hence the separate bean.
     */
    /**
     * B504 (track D18) — {@code category -> displayName} for every APPROVED category, hidden ones included; one cached
     * list read per call, so a read path calls it ONCE and applies the map to every row.
     */
    private Map<String, String> categoryDisplayNames() {
        return buildCategoryOrderAndNames().displayNames();
    }

    private static java.util.function.UnaryOperator<MasterServiceResponse> withCategoryLabels(
            Map<String, String> displayNames) {
        return response -> response.withCategoryDisplayName(displayNames);
    }

    private CategoryOrderAndNames buildCategoryOrderAndNames() {
        // B504 (D18): hidden categories included, so existing services under one keep their display name and
        // sort by it (D4); every active category keeps its relative order. Rejected / unknown codes still fall back.
        List<PlatformCategory> approved = platformCategoryOrderLookup.getApprovedIncludingHidden();
        Map<String, Integer> order = new LinkedHashMap<>();
        Map<String, String> displayNames = new LinkedHashMap<>();
        for (int i = 0; i < approved.size(); i++) {
            PlatformCategory category = approved.get(i);
            order.put(category.getName(), i);
            displayNames.put(category.getName(), category.getDisplayName());
        }
        return new CategoryOrderAndNames(order, displayNames);
    }

    @Transactional(readOnly = true)
    public List<ServiceTypeResponse> searchServiceTypes(@Nullable UUID categoryId, @Nullable String q) {
        if (categoryId != null) {
            boolean exists = catalogCategoryLookup.getAll().stream()
                    .anyMatch(c -> c.id().equals(categoryId));
            if (!exists) throw new NotFoundException("Category not found");
        }
        // Intentional duplication of the controller's @Size(min=3) constraint: this guard
        // defends non-HTTP callers (internal services, tests, future programmatic callers)
        // where the Bean Validation boundary is not active. Removing it would silently allow
        // short queries to exhaust cache slots via direct service invocation.
        boolean useSearch = q != null && q.strip().length() >= 3;

        if (useSearch) {
            // Delegate through serviceTypeSearchService (a separate Spring bean) so that
            // the @Cacheable proxy intercept is active. A direct this.method() call would
            // bypass the AOP proxy and make caching inert.
            return serviceTypeSearchService.searchByName(q.strip().toLowerCase(Locale.ROOT), categoryId);
        }
        return serviceTypeLookup.getByCategory(categoryId).stream()
                .map(ServiceTypeResponse::from)
                .toList();
    }

    /**
     * Returns active service types belonging to the given platform-category name slug,
     * ordered by Ukrainian name ascending.
     *
     * <p>An unknown or inactive {@code categoryName} value returns an empty list (not 404)
     * — the mobile picker treats it as "no types available for this category".
     *
     * <p>No caching: the {@code service_types} catalog is small and static, and a
     * dedicated per-{@code categoryName} cache entry would need eviction on every
     * {@code platform_categories} or {@code service_types} mutation. The query is
     * cheap (partial B-tree index from V73) and the call rate low enough that the
     * cache overhead would exceed the benefit.
     *
     * @param categoryName canonical uppercase platform-category name slug
     *                     (e.g. {@code EYELASH}, {@code HAIR})
     */
    @Transactional(readOnly = true)
    public List<PlatformServiceTypeResponse> findServiceTypesByPlatformCategory(String categoryName) {
        // Intentional duplication of the controller's @NotBlank/@Size constraint: this guard
        // defends non-HTTP callers (internal services, tests, future programmatic callers)
        // where the Bean Validation boundary is not active.
        if (categoryName == null || categoryName.strip().isEmpty()) {
            return List.of();
        }
        return serviceTypeRepository.findActiveByPlatformCategoryName(categoryName)
                .stream()
                .map(PlatformServiceTypeResponse::from)
                .toList();
    }

    public void suggestServiceType(SuggestServiceTypeRequest request, UUID requestedByUserId) {
        String suggestedName = canonicalSuggestedName(request.name());
        // Resolve/validate the System-B category-name slug against platform_categories
        // (active + APPROVED) BEFORE persisting — an unknown or inactive slug yields a
        // clean 400 instead of persisting + emailing the admin a bogus suggestion
        // (Phase 16.7 guard, preserved).
        validateCategoryActive(request.categoryName());

        // Phase 16.8: no longer fire-and-forget. Delegate to the suggestion service,
        // which persists a PENDING service_type_suggestion row carrying a hashed
        // single-use token and emails the admin a token-authenticated review link.
        // Field escaping is handled by the suggestion's Thymeleaf email template
        // (auto-escaped), so no manual sanitize is needed here.
        serviceTypeSuggestionService.submitSuggestion(
                request.categoryName(), suggestedName, request.description(), requestedByUserId);
    }

    /**
     * Canonical form of a suggested type name: the same NFKC + space-collapse + strip as
     * {@link #normaliseNameForm}. {@code @NotBlank} and the raw {@code NAME_REGEX} both admit a
     * name made only of {@code \p{Zs}} separators (NBSP, U+2007, …) — NFKC folds those to U+0020
     * and the strip empties it, so the blank check re-runs here (400, never a blank row). Re-checks
     * the 255-char column cap (NFKC can lengthen) and the post-normalisation allow-list.
     */
    // Package-private (B502): the SAME validator for the portal's suggested-name edit
    // (ServiceTypeSuggestionService.editPendingName) and a category request's initial service name.
    static String canonicalSuggestedName(@Nullable String name) {
        String canonical = normaliseNameForm(name);
        if (canonical == null || canonical.isEmpty()) {
            throw new BusinessException(HttpStatus.BAD_REQUEST, "Name is required");
        }
        if (canonical.length() > MAX_SUGGESTED_NAME_LENGTH) {
            throw new BusinessException(HttpStatus.BAD_REQUEST, "Name must be at most 255 characters");
        }
        if (!ALLOWED_NAME_PATTERN.matcher(canonical).matches()) {
            throw new BusinessException(HttpStatus.BAD_REQUEST, ServiceNameConstraints.NAME_REGEX_MESSAGE);
        }
        return canonical;
    }

    /**
     * Evicts the given master IDs from the "masterServices" cache, from
     * {@code master-bookable-assignments-window} (async, by master prefix) and from
     * {@code master-bookable-assignments} (the strict per-master verdict behind the public services
     * tab, keyed {@code [masterId]}) — an assignment
     * write can add or remove a bookable service.
     *
     * <p>When a Spring transaction is active (the normal production path), the eviction is
     * deferred to {@code afterCommit} so a concurrent reader cannot repopulate the cache
     * with a pre-commit DB snapshot. When no transaction is active (e.g., in unit tests or
     * programmatic non-transactional callers), the eviction runs immediately — same net
     * effect as the former {@code @CacheEvict} annotation.
     *
     * <p>Discovery search is NOT cleared here: most callers (band, photo, definition-content edits)
     * cannot change search membership. The writes that can bracket their mutation with
     * {@link MasterSearchVisibilityGuard}, which clears only on an actual verdict flip.
     */
    /**
     * Single-master form for writers that already hold the master's slug: drops its {@code masterServices} /
     * bookable entries AND its public booking page (phase 380) — the slug is on the loaded row, so the page
     * eviction costs NO extra query (the band-editor / bulk-create query budgets stay unchanged).
     */
    private void evictMasterServicesCache(UUID masterId, String bookingSlug) {
        evictMasterServicesCache(List.of(masterId));
        masterProfileCacheEvictor.evictBookingSlugInfoBySlugAfterCommit(bookingSlug);
    }

    private void evictMasterServicesCache(List<UUID> masterIds) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(
                    new TransactionSynchronization() {
                        @Override
                        public void afterCommit() {
                            evictMasterServicesNow(masterIds);
                        }
                    }
            );
        } else {
            evictMasterServicesNow(masterIds);
        }
    }

    private void evictMasterServicesNow(List<UUID> masterIds) {
        var cache = cacheManager.getCache("masterServices");
        if (cache != null) masterIds.forEach(cache::evict);
        var bookable = cacheManager.getCache(
                com.beautica.booking.service.BookingMasterService.BOOKABLE_ASSIGNMENTS_CACHE);
        if (bookable != null) masterIds.forEach(id -> bookable.evict(List.of(id)));
        // Period verdicts are keyed [masterId, from, to], so they need a key scan: off this thread.
        slotCalculationService.evictMasterPeriodVerdicts(masterIds);
    }

    /**
     * Evicts the {@code salon-service-catalog} entry for the given salon after commit (perf/security #2).
     * A {@code null} salonId (a master-owned, salon-less definition) is a no-op — an independent master
     * owns no salon catalogue entry. Deferred to {@code afterCommit} so a parallel reader cannot
     * repopulate the public cache with a pre-commit snapshot (§F rule 2).
     */
    /**
     * The salon-catalogue key for a definition: its {@code ownerId} when SALON-owned (the ownerId IS the
     * salon id), else {@code null} (a master-owned definition owns no salon catalogue entry).
     */
    private static UUID salonCatalogIdOf(ServiceDefinition definition) {
        return definition.getOwnerType() == OwnerType.SALON ? definition.getOwnerId() : null;
    }

    private void evictSalonCatalogAfterCommit(UUID salonId) {
        if (salonId == null) {
            return;
        }
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(
                    new TransactionSynchronization() {
                        @Override
                        public void afterCommit() {
                            salonCatalogCacheEvictor.evict(salonId);
                        }
                    });
        } else {
            salonCatalogCacheEvictor.evict(salonId);
        }
    }

    /**
     * Evicts the {@code master-service-bookable} verdict for each affected master after commit
     * (perf #6). Deactivating a definition removes it from every performing master's bookable set, so
     * the shared free-slot verdict that gates the booking master-list must be invalidated (by master
     * prefix — {@link com.beautica.booking.service.SlotCalculationService#evictMasterAvailabilityCaches}),
     * alongside {@code masterServices} and {@code available-slots}.
     */
    private void evictBookableFutureSlotsCache(List<UUID> masterIds) {
        if (masterIds.isEmpty()) {
            return;
        }
        Runnable task = () -> masterIds.forEach(slotCalculationService::evictMasterAvailabilityCaches);
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(
                    new TransactionSynchronization() {
                        @Override
                        public void afterCommit() {
                            task.run();
                        }
                    });
        } else {
            task.run();
        }
    }

    /**
     * Rejects a write that would leave {@code (ownerType, ownerId)} with two ACTIVE copies of
     * the same {@link ServiceType} with the same base duration and the same name (trimmed,
     * case-insensitive) — the phase-464 rule (track D2): copies of one type must differ in
     * duration OR name; price never participates.
     *
     * <p>This is the friendly path only. The real guarantee is the partial unique index
     * {@code ux_service_def_owner_type_duration_name_active} (V233); this pre-check exists so the
     * common case yields a branchable {@code DUPLICATE_SERVICE} 409 naming the existing service
     * instead of a bare constraint violation. Being a read-then-write check it is TOCTOU-prone,
     * which {@link #persistDefinition} closes on every write path.
     *
     * <p>The index is partial on {@code is_active = true} because deletion is soft
     * ({@link ServiceRepository#deactivateById}) — a previously deleted service must stay
     * re-creatable, and the query mirrors that with its own {@code isActive = true} predicate.
     *
     * <p><b>Accepted cost: one unconditional SELECT on the success path.</b> Re-examined and
     * KEPT by the Phase 26.8/26.9 audit (backend-perf, "Accept"): the pre-check stays because the
     * catch-side alternative trades one indexed equality lookup on an infrequent write for a
     * second pooled connection on the failing one. Single creates and any PATCH carrying
     * {@code serviceTypeId} pay this query every time purely so the rare conflict can carry
     * {@code existingServiceDefId} for the client's deep-link. The obvious lazy alternative —
     * skip the pre-check, let the index fire, look the id up in the catch — does NOT work: a
     * constraint violation aborts the Postgres transaction, so no further statement can run in
     * that catch without a {@code REQUIRES_NEW} sub-transaction (an extra connection from the
     * pool, plus its own commit, on a path that is meant to be the cheap one). A single indexed
     * equality lookup on an infrequent write path is the cheaper trade, so it stays; do not
     * re-open without a measurement showing this SELECT on a hot path. The bulk path is different —
     * there the per-item cost multiplied by 100 and by forced flushes, hence
     * {@link #assertNoActiveDuplicatesInBatch}.
     *
     * @param excludeId the row being updated (so a PATCH cannot collide with itself), or
     *                  {@code null} on a create path
     * @param durationMinutes the copy's base duration (phase 464 key part)
     * @param name            the copy's effective (stored) name, raw — the repository compares it
     *                        {@code lower(trim(...))} like the V233 index; Java never normalises it
     * @throws DuplicateServiceException (409) when an active copy with the same type, duration and
     *                                   name already exists; {@code existingServiceDefId} names it
     */
    private void assertNoActiveDuplicate(OwnerType ownerType, UUID ownerId,
            @Nullable ServiceType serviceType, int durationMinutes, @Nullable String name,
            @Nullable UUID excludeId) {

        // Null-safe: service_type_id is NOT NULL since V111 and every create path resolves a
        // non-null type, so this is unreachable in practice — but a null here must never become
        // an NPE 500. The DB index remains the backstop.
        if (serviceType == null || serviceType.getId() == null || name == null) {
            return;
        }

        serviceRepository
                .findActiveDuplicateId(ownerType, ownerId, serviceType.getId(), durationMinutes,
                        name, excludeId)
                .ifPresent(existingId -> {
                    throw new DuplicateServiceException(serviceType.getNameUk(), existingId);
                });
    }

    /**
     * Batch form of {@link #assertNoActiveDuplicate} for the additive bulk-create path: ONE
     * query covering every item, instead of one per item.
     *
     * <p><b>Why batched.</b> The request accepts up to 100 items, and the per-item form issued
     * 100 serialized SELECTs — regressing the explicit one-query batching the neighbouring steps
     * ({@link #resolveBulkServiceTypes}, {@link #validateBulkCategoriesActive}) already establish.
     * It also cost more than the SELECTs themselves: each JPQL query triggers a Hibernate AUTO
     * flush of the pending inserts, so the per-item guard is what forced the per-item flush that
     * defeated JDBC insert batching. Batching the guard and batching the flush only pay off
     * together.
     *
     * <p><b>This is the only cross-request conflict guard the bulk path has.</b> Bulk create is
     * additive — there is no "master must have zero services" precondition to lean on — so every
     * collision with what the owner already offers is caught here. The guard is definition-level,
     * exactly like the V233 unique index it front-runs (phase 464: keyed per copy — type,
     * duration and name — not per type), which means it also covers the awkward
     * case of an active definition carrying no active assignment: invisible in the master's menu,
     * still a collision at INSERT. Catching it here turns that into a clean 409 naming the
     * offending item instead of a 500 at flush. {@link #flushBulkBatch} still translates a raced
     * V233 violation as the last line of defence. Two new copies of one type in one request (allowed
     * by {@link #rejectDuplicateCopiesInRequest}) both pass this guard and are inserted in item order.
     *
     * <p>Reported collision is the FIRST in <em>request order</em>, not in result order: the
     * query's row order is unspecified, and blaming a later item for an earlier item's conflict
     * would make the error non-deterministic across identical requests.
     *
     * <p>Each collision row carries the stored copy's duration and name, so with several items of
     * one type the item that ACTUALLY collides is blamed (type + duration + canonical name, see
     * {@link #collidingCopyOf}) and the payload's {@code existingServiceDefId} is that item's copy.
     * Should Java's case fold ever disagree with Postgres {@code lower()} on an exotic code point,
     * the first item of a colliding type is blamed instead — the pre-464 per-type rule.
     *
     * @throws DuplicateServiceException (409) naming the first item whose copy is already taken
     */
    private void assertNoActiveDuplicatesInBatch(OwnerType ownerType, UUID ownerId,
            List<BulkServiceItemRequest> items, Map<UUID, ServiceType> typesById) {

        if (typesById.isEmpty()) {
            return;
        }

        // Phase 464 — one zipped (type, duration, effective name) triple per item; the effective
        // name is the item's name or the type's nameUk, exactly what createSingleFromBulkItem stores. Names go to the
        // query raw: the SQL normalises them with the index's own lower(btrim(...)).
        int size = items.size();
        UUID[] typeIds = new UUID[size];
        Integer[] durations = new Integer[size];
        String[] names = new String[size];
        for (int i = 0; i < size; i++) {
            BulkServiceItemRequest item = items.get(i);
            ServiceType type = typesById.get(item.serviceTypeId());
            typeIds[i] = item.serviceTypeId();
            durations[i] = item.durationMinutes();
            names[i] = effectiveBulkName(item, type);
        }

        List<ActiveDuplicateProjection> collisions = serviceRepository
                .findActiveDuplicateCopies(ownerType.name(), ownerId, typeIds, durations, names);

        if (collisions.isEmpty()) {
            return;
        }

        for (int i = 0; i < size; i++) {
            ActiveDuplicateProjection hit = collidingCopyOf(typeIds[i], durations[i], names[i], collisions);
            if (hit != null) {
                throw duplicateOfItem(typesById, typeIds[i], hit.serviceDefinitionId());
            }
        }
        // Fold mismatch fallback (see javadoc): blame the first item of a colliding type.
        for (UUID typeId : typeIds) {
            for (ActiveDuplicateProjection collision : collisions) {
                if (collision.serviceTypeId().equals(typeId)) {
                    throw duplicateOfItem(typesById, typeId, collision.serviceDefinitionId());
                }
            }
        }
    }

    private static DuplicateServiceException duplicateOfItem(Map<UUID, ServiceType> typesById, UUID typeId,
            UUID existingId) {
        ServiceType type = typesById.get(typeId);
        return new DuplicateServiceException(type != null ? type.getNameUk() : null, existingId);
    }

    /**
     * The collision row for ONE requested copy — same type, same duration and the same name compared
     * the way the V233 index does ({@link #normaliseCopyName} vs {@link #sameCopyName}) — or
     * {@code null}.
     */
    @Nullable
    private static ActiveDuplicateProjection collidingCopyOf(UUID typeId, @Nullable Integer durationMinutes,
            @Nullable String effectiveName, List<ActiveDuplicateProjection> collisions) {
        String itemKey = normaliseCopyName(effectiveName);
        for (ActiveDuplicateProjection collision : collisions) {
            if (collision.serviceTypeId().equals(typeId)
                    && Objects.equals(collision.durationMinutes(), durationMinutes)
                    && sameCopyName(itemKey, collision.name())) {
                return collision;
            }
        }
        return null;
    }

    /**
     * Phase 302 D2/D4, per COPY since phase 465 — the SALON branch's whole read-then-write critical
     * section, in ONE query for the whole batch: it rejects a genuine per-master conflict (409) and
     * resolves, for EVERY item, which salon copy it reuses (or that it creates one).
     *
     * <p><b>Why the SALON branch cannot use the owner-level guard.</b> Under D1 the owner is the
     * salon, shared by every master in it. Asking "does the OWNER already offer this copy" would
     * reject the salon's second master from ever offering «Манікюр» — the exact opposite of the
     * phase's goal. The salon already offering a copy is the REUSE path; the only genuine
     * conflict left is <em>this master</em> already performing that copy, whose backing invariant
     * is {@code master_services}' {@code UNIQUE (master_id, service_def_id)}.
     *
     * <p><b>Phase 465 D1 — which salon copy an item means</b> (resolved in ITEM ORDER, D1a: an
     * earlier item of the same type counts as "the master already offers this type" for the later
     * ones). The item's copy key is its type, its {@code durationMinutes} and its effective name
     * ({@link #effectiveBulkName}: item {@code name}, else the type {@code nameUk}), compared to a
     * stored copy the way the V233 index does ({@link #sameCopyName}):
     * <ol>
     *   <li>0 active salon copies → create one (rule 1, unchanged).</li>
     *   <li>An active salon copy matches the key exactly → reuse it (rule 3); 409 when this master
     *       already holds it ACTIVELY, reactivation when it holds it INACTIVE (D3 — by definition
     *       id, never another copy of the type).</li>
     *   <li>Exactly 1 salon copy, the master offers no copy of the type (neither stored nor earlier
     *       in this request), no other item of the request matches that copy exactly, and the item
     *       is unnamed or named like the copy → reuse it with today's duration override (rule 2,
     *       byte-identical to pre-465 for every salon that exists today).</li>
     *   <li>Anything else → create a new salon copy with the item's duration and effective name
     *       (rule 4). It cannot be an exact twin of a stored copy (rule 3 would have matched) nor of
     *       another created item ({@link #rejectDuplicateCopiesInRequest} 400s exact in-request
     *       pairs), so the V233 index never fires on the ordinary path.</li>
     * </ol>
     * The "no other item matches that copy exactly" clause of rule 2 makes the outcome independent
     * of item order: {@code 90 + 60} against a single {@code 60} copy assigns the {@code 60} copy to
     * the {@code 60} item and creates a {@code 90} copy, exactly like {@code 60 + 90}.
     *
     * <p><b>One round-trip, not three (audit LOW-3).</b> This previously ran a per-master
     * assignment query, then an owner-level definition query, then a {@code findAllById} that
     * merely re-fetched definitions the second query had already joined. Once the advisory lock
     * became salon-keyed (audit HIGH-2) that serialized window is salon-wide, so three round-trips
     * inside it multiply across every concurrent master setup in the salon.
     * {@link ServiceRepository#findSalonBulkSetupCandidates} answers every question in one
     * batched (never per-item) statement; the per-item walk below is pure in-memory.
     *
     * <p><b>Salon-scoped (audit HIGH-1).</b> The deleted per-master finder matched on
     * {@code master_id} alone, so a master ROTATED between salons — rotation moves
     * {@code masters.salon_id} and never touches {@code master_services} — kept ACTIVE assignments
     * to the SOURCE salon's definitions and was refused in the destination with a 409 disclosing a
     * source-salon {@code existingServiceDefId}. Scoping lives in the query's owner predicate; its
     * {@code INDEPENDENT_MASTER} arm keeps the legacy master-owned rows firing as a per-TYPE
     * conflict, exactly as before 465 ({@link #legacyConflictDefIdByTypeId}).
     *
     * @return one target per item, index-aligned with {@code items}
     * @throws DuplicateServiceException (409) naming the first item, in request order, whose copy
     *                                   this master already offers
     */
    private List<BulkItemTarget> resolveSalonBulkCandidates(
            UUID masterId, UUID salonId,
            List<BulkServiceItemRequest> items, Map<UUID, ServiceType> typesById) {

        if (typesById.isEmpty()) {
            return Collections.nCopies(items.size(), BulkItemTarget.CREATE);
        }

        List<SalonBulkSetupCandidate> candidates = serviceRepository
                .findSalonBulkSetupCandidates(salonId, masterId, typesById.keySet());

        Map<UUID, UUID> legacyConflictByTypeId = legacyConflictDefIdByTypeId(candidates);
        // Precomputed ONCE per type (not per item): the "master holds a copy" flag and the
        // (duration, stored-name key) → copy index, so the per-item walk is O(1) lookups.
        Map<UUID, SalonTypeCopies> copiesByTypeId = salonCopiesByTypeId(candidates);

        List<SalonBulkSetupCandidate> exactMatches = new ArrayList<>(items.size());
        Set<UUID> exactlyRequestedCopyIds = new HashSet<>();
        for (BulkServiceItemRequest item : items) {
            SalonBulkSetupCandidate exact = copiesOf(copiesByTypeId, item.serviceTypeId())
                    .exactCopy(item.durationMinutes(),
                            normaliseCopyName(effectiveBulkName(item, typesById.get(item.serviceTypeId()))));
            exactMatches.add(exact);
            if (exact != null) {
                exactlyRequestedCopyIds.add(exact.definition().getId());
            }
        }

        Set<UUID> typesTakenInRequest = new HashSet<>();
        List<BulkItemTarget> targets = new ArrayList<>(items.size());
        for (int i = 0; i < items.size(); i++) {
            BulkServiceItemRequest item = items.get(i);
            ServiceType type = typesById.get(item.serviceTypeId());
            UUID legacyConflictId = legacyConflictByTypeId.get(item.serviceTypeId());
            if (legacyConflictId != null) {
                throw new DuplicateServiceException(type.getNameUk(), legacyConflictId);
            }
            targets.add(resolveSalonItemTarget(item, type,
                    copiesOf(copiesByTypeId, item.serviceTypeId()),
                    exactMatches.get(i), exactlyRequestedCopyIds,
                    typesTakenInRequest.contains(item.serviceTypeId())));
            // D1a — whatever this item resolved to, the master now offers a copy of the type.
            typesTakenInRequest.add(item.serviceTypeId());
        }
        return targets;
    }

    /**
     * Phase 465 D1 rules 2–4 for ONE item — see {@link #resolveSalonBulkCandidates} for the table.
     *
     * @param typeCopies              the salon's ACTIVE copies of the item's type (query order),
     *                                with the per-type flag/index precomputed once
     * @param exact                   the copy matching the item's key exactly, or {@code null}
     * @param exactlyRequestedCopyIds every copy some item of the request matches exactly
     * @param typeTakenInRequest      an earlier item of the request has the same type (D1a)
     * @throws DuplicateServiceException (409) when this master already holds {@code exact} actively
     */
    private static BulkItemTarget resolveSalonItemTarget(BulkServiceItemRequest item, ServiceType type,
            SalonTypeCopies typeCopies, @Nullable SalonBulkSetupCandidate exact,
            Set<UUID> exactlyRequestedCopyIds, boolean typeTakenInRequest) {

        if (exact != null) {
            if (exact.assignedToMaster()) {
                throw new DuplicateServiceException(type.getNameUk(), exact.definition().getId());
            }
            return BulkItemTarget.reuse(exact);
        }
        List<SalonBulkSetupCandidate> copies = typeCopies.copies();
        boolean masterOffersType = typeTakenInRequest || typeCopies.assignedToMaster();
        if (!masterOffersType && copies.size() == 1
                && isSingleCopyReusable(item, copies.get(0), exactlyRequestedCopyIds)) {
            return BulkItemTarget.reuse(copies.get(0));
        }
        return BulkItemTarget.CREATE;
    }

    /**
     * D1 rule 2's name/request half: the salon's only copy is reusable by an item of another
     * duration when no other item claims that copy exactly, and the item is either unnamed (the
     * pre-465 request shape — byte-identical reuse, whatever the copy is called) or carries the
     * copy's own name. A NAMED item for another name is a different copy (rule 4), never silently
     * folded into the existing one.
     */
    private static boolean isSingleCopyReusable(BulkServiceItemRequest item,
            SalonBulkSetupCandidate copy, Set<UUID> exactlyRequestedCopyIds) {
        if (exactlyRequestedCopyIds.contains(copy.definition().getId())) {
            return false;
        }
        String supplied = canonicalName(item.name());
        return supplied == null || supplied.isEmpty()
                || sameCopyName(normaliseCopyName(supplied), copy.definition().getName());
    }

    /**
     * The salon's ACTIVE copies of ONE type, with everything the per-item walk asks of them
     * precomputed once: whether this master holds any of them, and the copy per exact key.
     *
     * @param copies           query order ({@code findSalonBulkSetupCandidates} is ordered)
     * @param assignedToMaster this master ACTIVELY holds at least one copy of the type
     * @param byKey            (duration, stored-name key) → the first copy in query order with that
     *                         key; the V233 index admits at most one ACTIVE copy per key anyway
     */
    private record SalonTypeCopies(List<SalonBulkSetupCandidate> copies, boolean assignedToMaster,
            Map<SalonCopyKey, SalonBulkSetupCandidate> byKey) {

        private static final SalonTypeCopies NONE = new SalonTypeCopies(List.of(), false, Map.of());

        static SalonTypeCopies of(List<SalonBulkSetupCandidate> copies) {
            boolean assigned = false;
            Map<SalonCopyKey, SalonBulkSetupCandidate> byKey = new HashMap<>();
            for (SalonBulkSetupCandidate copy : copies) {
                assigned |= copy.assignedToMaster();
                String storedKey = storedCopyKey(copy.definition().getName());
                if (storedKey != null) {
                    byKey.putIfAbsent(new SalonCopyKey(copy.definition().getBaseDurationMinutes(), storedKey), copy);
                }
            }
            return new SalonTypeCopies(List.copyOf(copies), assigned, byKey);
        }

        /**
         * The salon copy whose (duration, name) equals the item's copy key ({@link #normaliseCopyName}
         * of its effective name), or {@code null}.
         */
        @Nullable
        SalonBulkSetupCandidate exactCopy(@Nullable Integer durationMinutes, @Nullable String itemKey) {
            if (durationMinutes == null || itemKey == null) {
                return null;
            }
            return byKey.get(new SalonCopyKey(durationMinutes, itemKey));
        }
    }

    /** A stored copy's V233 key within one type: base duration + {@code lower(btrim(name))}. */
    private record SalonCopyKey(int durationMinutes, String nameKey) {
    }

    private static SalonTypeCopies copiesOf(Map<UUID, SalonTypeCopies> copiesByTypeId, UUID typeId) {
        return copiesByTypeId.getOrDefault(typeId, SalonTypeCopies.NONE);
    }

    /**
     * Compares an item's normalised copy key ({@link #normaliseCopyName}) with a STORED copy name
     * the way the V233 index does: {@code lower(btrim(name))} — spaces-only trim, then lower case.
     * The stored name is never re-canonicalised (a legacy name need not pass today's allow-list).
     */
    private static boolean sameCopyName(@Nullable String itemKey, @Nullable String storedName) {
        String storedKey = storedCopyKey(storedName);
        return itemKey != null && itemKey.equals(storedKey);
    }

    /** A stored name as the V233 index sees it: {@code lower(btrim(name))}; {@code null} stays null. */
    @Nullable
    private static String storedCopyKey(@Nullable String storedName) {
        return storedName == null ? null : btrimSpaces(storedName).toLowerCase(Locale.ROOT);
    }

    /** Postgres {@code btrim(text)}: strips leading/trailing U+0020 only. */
    private static String btrimSpaces(String value) {
        int start = 0;
        int end = value.length();
        while (start < end && value.charAt(start) == ' ') {
            start++;
        }
        while (end > start && value.charAt(end - 1) == ' ') {
            end--;
        }
        return value.substring(start, end);
    }

    /**
     * The salon's own ACTIVE copies per type, in query order. Only {@code ownerType = SALON} rows
     * qualify — a legacy {@code INDEPENDENT_MASTER}-owned definition is a conflict signal only
     * ({@link #legacyConflictDefIdByTypeId}); reusing it would leave the salon's catalogue without
     * the row the catalogue query requires. The definitions arrive hydrated from the candidate
     * query, and their {@code serviceType} resolves from the persistence context
     * ({@code resolveBulkServiceTypes} loaded exactly these types), so no N+1 follows.
     */
    private static Map<UUID, SalonTypeCopies> salonCopiesByTypeId(
            List<SalonBulkSetupCandidate> candidates) {
        Map<UUID, List<SalonBulkSetupCandidate>> byTypeId = new LinkedHashMap<>();
        for (SalonBulkSetupCandidate candidate : candidates) {
            if (candidate.definition().getOwnerType() == OwnerType.SALON) {
                byTypeId.computeIfAbsent(candidate.serviceTypeId(), k -> new ArrayList<>()).add(candidate);
            }
        }
        Map<UUID, SalonTypeCopies> copiesByTypeId = new LinkedHashMap<>();
        byTypeId.forEach((typeId, copies) -> copiesByTypeId.put(typeId, SalonTypeCopies.of(copies)));
        return copiesByTypeId;
    }

    /**
     * Phase 302 D4, kept per TYPE for legacy rows — type id → the {@code existingServiceDefId} to
     * report, for every type the master still performs through a legacy
     * {@code INDEPENDENT_MASTER}-owned definition (phase 303 backfilled them; any left keep their
     * pre-465 409). The reported id prefers a SALON copy the master holds for the type: that is
     * the row the caller is authorised for and can deep-link to.
     */
    private static Map<UUID, UUID> legacyConflictDefIdByTypeId(List<SalonBulkSetupCandidate> candidates) {
        Map<UUID, UUID> legacyByTypeId = new LinkedHashMap<>();
        Map<UUID, UUID> heldSalonCopyByTypeId = new LinkedHashMap<>();
        for (SalonBulkSetupCandidate candidate : candidates) {
            if (!candidate.assignedToMaster()) {
                continue;
            }
            Map<UUID, UUID> target = candidate.definition().getOwnerType() == OwnerType.SALON
                    ? heldSalonCopyByTypeId : legacyByTypeId;
            target.putIfAbsent(candidate.serviceTypeId(), candidate.definition().getId());
        }
        legacyByTypeId.replaceAll((typeId, legacyId) -> heldSalonCopyByTypeId.getOrDefault(typeId, legacyId));
        return legacyByTypeId;
    }

    /**
     * Phase 307 D6 + 2026-09-13 audit P1 — resolves every reactivation target in ONE
     * {@code findAllById}, keyed by assignment id for the per-item walk.
     *
     * <p>{@link #createSingleFromBulkItem} previously issued {@code findById} per item, inside the
     * salon-keyed advisory lock, for ids the caller had already projected. A 100-item batch where
     * every item is a reactivation therefore held that salon-wide lock across 100 serialized
     * round-trips. One batched read replaces them.
     *
     * <p>A missing row is the same {@link IllegalStateException} the per-item lookup raised: the
     * ids come from {@code findSalonBulkSetupCandidates} inside this very transaction, so a gap
     * means the row vanished mid-transaction and the batch must not silently insert a duplicate
     * against {@code master_services}' non-partial {@code UNIQUE (master_id, service_def_id)}.
     */
    private Map<UUID, MasterServiceAssignment> loadReactivationTargets(List<BulkItemTarget> targets) {
        Set<UUID> ids = targets.stream()
                .map(BulkItemTarget::reactivateAssignmentId)
                .filter(Objects::nonNull)
                .collect(Collectors.toCollection(LinkedHashSet::new));
        if (ids.isEmpty()) {
            return Map.of();
        }

        Map<UUID, MasterServiceAssignment> byId = masterServiceRepository
                .findAllById(ids).stream()
                .collect(Collectors.toMap(MasterServiceAssignment::getId, Function.identity()));

        for (UUID id : ids) {
            if (!byId.containsKey(id)) {
                throw new IllegalStateException("Reactivation candidate vanished mid-transaction: " + id);
            }
        }
        return byId;
    }

    /**
     * What one bulk item writes (phase 465 — per item, not per type): the salon copy it reuses
     * ({@code null} = create a definition) and, Phase 307 D6, the master's own INACTIVE
     * {@code master_services} row for that exact copy, to reactivate instead of re-inserting
     * ({@code null} = insert a fresh assignment). D3: matched by definition id, so reactivation
     * never revives a different copy of the same type.
     */
    private record BulkItemTarget(@Nullable ServiceDefinition reusable, @Nullable UUID reactivateAssignmentId) {
        private static final BulkItemTarget CREATE = new BulkItemTarget(null, null);

        private static BulkItemTarget reuse(SalonBulkSetupCandidate copy) {
            return new BulkItemTarget(copy.definition(),
                    copy.hasInactiveAssignment() ? copy.masterAssignmentId() : null);
        }
    }
    /**
     * Phase 312 D3/D9 — resolves the FULL per-master band a reused item writes onto
     * {@code master_services}, superseding the Phase 302 guard that used to REJECT a shape
     * differing from the reused definition's ({@code assertReusableShapesAreRepresentable} /
     * {@code isShapeRepresentableOnAssignment}, retired). V165 (Phase 311) gives
     * {@code master_services} its own shape and ceiling, so every shape the item can express is
     * now representable — the reuse branch stores it instead of discarding it:
     * <ul>
     *   <li>{@code FIXED 500} definition + {@code RANGE 400–900} item → the master's OWN
     *       {@code RANGE 400–900} band is stored (previously flattened to {@code FIXED 400}).</li>
     *   <li>{@code RANGE 400–900} definition + {@code FIXED 600} item → the master's OWN
     *       {@code FIXED 600} is stored (previously rendered {@code 600–900}, a ceiling nobody
     *       set).</li>
     *   <li>{@code RANGE 400–900} definition + {@code RANGE 500–800} item → the master's OWN
     *       ceiling {@code 800} is stored (previously discarded in favour of the salon's 900).</li>
     * </ul>
     *
     * <p><b>Inherited when the item's band matches the reused definition's, own band otherwise
     * (Phase 311 D2 — all-or-nothing).</b> An item whose type, floor AND (for RANGE) ceiling all
     * equal the reused definition's needs no override at all: leaving the three columns
     * {@code NULL} means this assignment keeps tracking the shared definition, exactly as a plain
     * FIXED-against-FIXED reuse always has. Any other item is stored as a complete, independent
     * band — never a partial one, which {@link MasterServiceBand#isLegal} guards as
     * defense-in-depth (D2's one-truth-table property, Phase 312's whole point: this is the SAME
     * validator {@code updateMasterServiceBand} and {@link #assignServiceToMaster} defer to, not
     * a second copy of the comparisons).
     *
     * <p>The floor/ceiling comparison uses {@code compareTo}, never {@code equals}: {@code 900}
     * and {@code 900.00} are the same money and must not be read as a diverging band.
     *
     * <p>Pure in-memory — {@code reused} was already loaded by
     * {@link ServiceRepository#findSalonBulkSetupCandidates} in this transaction, so this adds no
     * round-trip inside the salon-wide serialized window.
     *
     * @param item   the batch item being written; already internally coherent — {@code @Valid}'s
     *               {@code @ServicePriceValid} on {@link BulkServiceItemRequest} guarantees a
     *               FIXED item carries only {@code price} and a RANGE item carries a STRICTLY
     *               increasing {@code priceMin < priceMax} pair — {@code ServicePriceValidator}
     *               rejects {@code priceMax == priceMin} — before this method ever runs
     * @param reused the salon's existing active definition this item reuses
     * @return the triple to write onto the new/reactivated {@link MasterServiceAssignment}; all
     *         three {@code null} for Inherited, or all three populated for an own band
     */
    private static ResolvedBand resolveBulkReuseBand(BulkServiceItemRequest item, ServiceDefinition reused) {
        if (bulkItemBandMatchesDefinition(item, reused)) {
            return ResolvedBand.INHERITED;
        }

        BigDecimal floor = item.priceType() == PriceType.FIXED ? item.price() : item.priceMin();
        BigDecimal ceiling = item.priceType() == PriceType.RANGE ? item.priceMax() : null;

        // Assertion, not a guard — and no longer a vacuous one. @ServicePriceValid on
        // BulkServiceItemRequest and MasterServiceBand.isLegal now agree on the strict (>)
        // floor/ceiling comparison (Phase 312 D8), so this fires only if the two truth tables
        // genuinely drift, or if the field translation above (definition-shaped priceMin/priceMax
        // → band-shaped price/priceMax) stops being faithful. Either is a bug, not a bad request,
        // hence IllegalStateException rather than a 400.
        if (!MasterServiceBand.isLegal(item.priceType(), floor, ceiling)) {
            throw new IllegalStateException(
                    "Bulk item band failed the MasterServiceBand invariant after passing "
                            + "@ServicePriceValid — validator drift: " + item);
        }
        return new ResolvedBand(item.priceType(), floor, ceiling);
    }

    /**
     * True iff {@code item}'s full band (shape, floor, and — for RANGE — ceiling) is
     * byte-for-byte what {@code reused} already offers, i.e. the assignment needs no override at
     * all and can stay Inherited (Phase 311 D2).
     */
    private static boolean bulkItemBandMatchesDefinition(BulkServiceItemRequest item, ServiceDefinition reused) {
        if (item.priceType() != reused.getPriceType()) {
            return false;
        }
        BigDecimal itemFloor = item.priceType() == PriceType.FIXED ? item.price() : item.priceMin();
        BigDecimal reusedFloor = reused.getBasePrice();
        if (itemFloor == null || reusedFloor == null || itemFloor.compareTo(reusedFloor) != 0) {
            return false;
        }
        if (item.priceType() != PriceType.RANGE) {
            return true;
        }
        BigDecimal itemCeiling = item.priceMax();
        BigDecimal reusedCeiling = reused.getPriceMax();
        return itemCeiling != null && reusedCeiling != null
                && itemCeiling.compareTo(reusedCeiling) == 0;
    }

    /**
     * The band {@link #resolveBulkReuseBand} decides to write onto a reused-definition
     * assignment: either {@link #INHERITED} (all three {@code master_services} band columns
     * {@code NULL}) or a fully-specified own band — never partial (Phase 311 D2).
     */
    private record ResolvedBand(PriceType priceType, BigDecimal price, BigDecimal priceMax) {
        private static final ResolvedBand INHERITED = new ResolvedBand(null, null, null);
    }

    /**
     * Phase 302 D3 — the {@code master_services.duration_override_minutes} for a reused
     * definition: the batch item's duration when it differs from the salon definition's
     * {@code base_duration_minutes}, else {@code null}.
     */
    @Nullable
    private static Integer overrideDurationFor(BulkServiceItemRequest item, ServiceDefinition reused) {
        Integer itemDuration = item.durationMinutes();
        if (itemDuration == null || itemDuration == reused.getBaseDurationMinutes()) {
            return null;
        }
        return itemDuration;
    }

    /**
     * Flushes a bulk batch's pending inserts in a single round-trip, translating a V233 violation
     * into {@link DuplicateServiceException} exactly as {@link #persistDefinition} does for the
     * paths that flush through {@code saveAndFlush}.
     *
     * <p>This is the batch counterpart of {@code saveAndFlush}: the inserts must reach the DB
     * inside this try block, otherwise a violation would surface at commit-time flush — outside
     * any catch — and degrade to the generic {@code DataIntegrityViolationException} 409 with no
     * {@code data.code} for the client to branch on. With {@code hibernate.jdbc.batch_size=50}
     * and {@code order_inserts=true} the whole batch leaves as a handful of round-trips.
     *
     * <p><b>Names the colliding copy like every other {@code DUPLICATE_SERVICE} site.</b> Reaching
     * here means the pre-check passed and a concurrent transaction won the race in between; the
     * flush reports only the constraint, so {@link #flushTranslatingDuplicateViolation} looks the
     * committed winner up afterwards (see there) and blames the first queued copy it matches.
     */
    private void flushBulkBatch(OwnerType ownerType, UUID ownerId, List<PendingCopy> pendingCopies) {
        flushTranslatingDuplicateViolation(ownerType, ownerId, pendingCopies);
    }

    /**
     * The definitions a bulk batch INSERTS (items whose target creates a copy — a reuse inserts only
     * an assignment), in request order, each reported under its type's {@code nameUk} exactly like
     * the {@link #assertNoActiveDuplicatesInBatch} pre-check names it.
     */
    private static List<PendingCopy> pendingCopiesOf(List<BulkServiceItemRequest> items,
            List<BulkItemTarget> targets, Map<UUID, ServiceType> typesById) {
        List<PendingCopy> pending = new ArrayList<>(items.size());
        for (int i = 0; i < items.size(); i++) {
            if (targets.get(i).reusable() != null) {
                continue;
            }
            BulkServiceItemRequest item = items.get(i);
            ServiceType type = typesById.get(item.serviceTypeId());
            pending.add(new PendingCopy(type, item.durationMinutes(), effectiveBulkName(item, type),
                    type.getNameUk()));
        }
        return pending;
    }

    /**
     * One definition INSERT queued for the next flush: its V233 key (type, duration, effective name)
     * and the {@code serviceName} the {@code DUPLICATE_SERVICE} 409 reports when it loses a race.
     */
    private record PendingCopy(ServiceType type, Integer durationMinutes, @Nullable String name,
            @Nullable String reportedName) {
    }

    /**
     * The one place a deferred flush is turned into a branchable {@code DUPLICATE_SERVICE} 409 —
     * shared by {@link #flushBulkBatch} and by {@code addIndependentMasterService}, which defers
     * its flush until after the assignment insert so both statements leave in one flush cycle.
     *
     * <p>{@code EntityManager#flush} is persistence-context-wide, not repository-scoped, so
     * flushing through {@code serviceRepository} also emits the pending
     * {@link MasterServiceAssignment} insert — which is precisely the point on the create path.
     *
     * <p>Any violation that is not this migration's unique index is rethrown untouched so
     * {@code GlobalExceptionHandler#handleDataIntegrityViolation} keeps its deliberately opaque,
     * anti-enumeration response.
     *
     * <p><b>Filling {@code serviceName} + {@code existingServiceDefId}.</b> The index reports the
     * constraint, not the surviving row, and the violation aborts this Postgres transaction, so the
     * winner is looked up through {@link DuplicateServiceCopyLookup} in its own
     * {@code REQUIRES_NEW} read-only transaction (owner + type + duration + canonical name, the V233
     * key). Only this rare failing path pays for that second connection, and only when the pool has
     * one idle — it never waits on the pool while holding this aborted one (plain 409 instead).
     *
     * @param pendingCopies the definition INSERTs this flush emits, in request order
     */
    private void flushTranslatingDuplicateViolation(OwnerType ownerType, UUID ownerId,
            List<PendingCopy> pendingCopies) {
        try {
            serviceRepository.flush();
        } catch (DataIntegrityViolationException ex) {
            if (!isDuplicateServiceViolation(ex)) {
                throw ex;
            }
            throw duplicateOfCommittedCopy(ownerType, ownerId, pendingCopies, null);
        }
    }

    /**
     * Builds the race-loser 409 naming the committed copy the first queued INSERT collided with.
     * Falls back to the pre-lookup payload — the single queued copy's name (or {@code null} for a
     * batch) and a {@code null} id — when the lookup finds no match or itself fails: the stable
     * {@code DUPLICATE_SERVICE} code must survive either way, never degrade to a 500.
     *
     * @param excludeId the row being UPDATED (never its own collision), or {@code null} on a create
     */
    private DuplicateServiceException duplicateOfCommittedCopy(OwnerType ownerType, UUID ownerId,
            List<PendingCopy> pendingCopies, @Nullable UUID excludeId) {
        String fallbackName = pendingCopies.size() == 1 ? pendingCopies.get(0).reportedName() : null;
        if (pendingCopies.isEmpty()) {
            return new DuplicateServiceException(fallbackName, null);
        }
        int size = pendingCopies.size();
        UUID[] typeIds = new UUID[size];
        Integer[] durations = new Integer[size];
        String[] names = new String[size];
        for (int i = 0; i < size; i++) {
            PendingCopy copy = pendingCopies.get(i);
            typeIds[i] = copy.type().getId();
            durations[i] = copy.durationMinutes();
            names[i] = copy.name();
        }
        List<ActiveDuplicateProjection> committed;
        try {
            committed = duplicateServiceCopyLookup.findCommittedCopies(ownerType, ownerId, typeIds, durations, names)
                    .stream()
                    .filter(row -> excludeId == null || !excludeId.equals(row.serviceDefinitionId()))
                    .toList();
        } catch (DataAccessException | TransactionException lookupFailure) {
            // DataAccessException: the query failed or hit its timeout. TransactionException: the
            // REQUIRES_NEW transaction could not even begin (e.g. CannotCreateTransactionException on
            // an exhausted pool). Never echo SQL/driver detail (§I/§N); the 409 still carries the code.
            log.debug("Duplicate-copy lookup after V233 race failed: {}", lookupFailure.getClass().getSimpleName());
            return new DuplicateServiceException(fallbackName, null);
        }
        for (PendingCopy copy : pendingCopies) {
            ActiveDuplicateProjection hit = collidingCopyOf(copy.type().getId(), copy.durationMinutes(),
                    copy.name(), committed);
            if (hit != null) {
                return new DuplicateServiceException(copy.reportedName(), hit.serviceDefinitionId());
            }
        }
        return new DuplicateServiceException(fallbackName, null);
    }

    /**
     * Persists a {@link ServiceDefinition} — new (INSERT) or patched (UPDATE) — translating a
     * violation of the duplicate-service index into the same {@link DuplicateServiceException}
     * the pre-check raises.
     *
     * <p><b>Scope: the paths with nothing to batch the definition write with</b> —
     * {@code addServiceToSalon} (a SALON definition has no assignment yet) and
     * {@code updateServiceDefinition} (a single UPDATE). {@code addIndependentMasterService}
     * deliberately does NOT use this method: it has a second insert to emit, so it saves plainly
     * and calls {@link #flushTranslatingDuplicateViolation} once afterwards, keeping both
     * statements in one flush cycle without weakening the classification below.
     *
     * <p>{@code saveAndFlush} (not {@code save}) is what makes this work: the statement must
     * reach the DB inside this try block, otherwise the violation would surface at commit-time
     * flush — outside any catch — and degrade to the generic
     * {@code DataIntegrityViolationException} 409 with no {@code data.code} for the client to
     * branch on. This closes the TOCTOU window that {@link #assertNoActiveDuplicate} alone
     * leaves open. It matters doubly on the UPDATE path, where {@code save} on an already-managed
     * entity is a no-op that would defer the write to commit.
     *
     * <p>Flush ordering is deliberately unchanged in substance: every subsequent statement on
     * these paths ({@code masterRepository.refreshMinEffectivePrice}, the assignment insert, the
     * affected-master lookup) is JPQL, and Hibernate's AUTO flush mode already flushed the
     * pending write before executing them. {@code saveAndFlush} only makes that flush explicit
     * and earlier. Cache evictions are unaffected — they are all {@code afterCommit} callbacks,
     * not flush-ordered.
     *
     * <p>Any other integrity violation is rethrown untouched so the generic handler keeps its
     * deliberately opaque, anti-enumeration response.
     */
    private ServiceDefinition persistDefinition(ServiceDefinition definition) {
        try {
            return serviceRepository.saveAndFlush(definition);
        } catch (DataIntegrityViolationException ex) {
            if (!isDuplicateServiceViolation(ex)) {
                throw ex;
            }
            // The index reports the constraint, not the surviving row: look the committed winner up
            // (REQUIRES_NEW, same as the flush paths). Fallback = the submitted name + null id. The
            // row's own id is excluded so an UPDATE can never be reported as colliding with itself.
            if (definition.getServiceType() == null) {
                throw new DuplicateServiceException(definition.getName(), null);
            }
            throw duplicateOfCommittedCopy(definition.getOwnerType(), definition.getOwnerId(),
                    List.of(new PendingCopy(definition.getServiceType(), definition.getBaseDurationMinutes(),
                            definition.getName(), definition.getName())),
                    definition.getId());
        }
    }

    /**
     * True when the violation came from {@link #DUPLICATE_SERVICE_INDEX}
     * ({@code ux_service_def_owner_type_duration_name_active}, V233).
     *
     * <p>Matches ONLY on Hibernate's structured {@code getConstraintName()}. Be precise about what
     * that is: in Hibernate 6 {@code PostgreSQLDialect}'s {@code ViolatedConstraintNameExtractor}
     * calls {@code extractUsingTemplate("violates unique constraint \"", "\"", sqle.getMessage())}
     * — it IS message parsing, just anchored to a fixed server-emitted template rather than a free
     * substring scan. The security conclusion holds regardless: Postgres emits that anchor in the
     * primary message BEFORE the {@code Detail: Failing row contains (…)} line, and
     * {@code extractUsingTemplate} returns the FIRST match, so caller-supplied {@code name} /
     * {@code description} text rendered into the detail cannot steer the extracted name. The
     * value is trustworthy because of where the anchor sits, not because it bypassed the message.
     * {@code ServiceDefinitionUniqueActiveCopyTest} asserts the extraction against real Postgres,
     * since a dialect that returned null or an unqualified name here would silently degrade every
     * genuine duplicate race to a generic 409 with no {@code data.code}.
     *
     * <p><b>Deliberately no message-substring fallback.</b> Scanning {@code cause.getMessage()}
     * for the index name was attacker-steerable: PgJDBC renders {@code Detail: Failing row
     * contains (…)} into the exception message, echoing the caller's own {@code name} /
     * {@code description}. A request carrying
     * {@code description = "ux_service_def_owner_type_duration_name_active"} that tripped a
     * <em>different</em> constraint would then be misclassified as {@code DUPLICATE_SERVICE},
     * turning an opaque 409 into a wrong, caller-chosen error code. A
     * {@code org.postgresql.util.PSQLException#getServerErrorMessage().getConstraint()} fallback
     * would also be structurally safe, but the driver is {@code runtimeOnly} (not on the compile
     * classpath) and the Hibernate extractor already reads exactly that signal.
     *
     * <p>Any non-match returns false so the exception is rethrown unchanged and the generic
     * handler keeps its anti-enumeration response.
     */
    private static boolean isDuplicateServiceViolation(DataIntegrityViolationException ex) {
        for (Throwable cause = ex; cause != null; cause = cause.getCause()) {
            if (cause instanceof org.hibernate.exception.ConstraintViolationException hce
                    && DUPLICATE_SERVICE_INDEX.equals(hce.getConstraintName())) {
                return true;
            }
        }
        return false;
    }

    /**
     * Validates that the given category name exists in {@code platform_categories}
     * with {@code active = true}.
     *
     * <p>The check is intentionally a plain {@code SELECT EXISTS} via the repository —
     * no JOIN FETCH needed as we only validate presence. The result is not cached here
     * because the write path is infrequent and caching an existence check would require
     * a corresponding eviction on every {@code platform_categories} mutation.
     *
     * @throws BusinessException (400) if the category is unknown or inactive
     */
    private void validateCategoryActive(String category) {
        if (category == null) return;
        // A category is selectable only when it is APPROVED *and* active. PENDING
        // self-service requests and REJECTED rows must never pass this gate.
        if (!platformCategoryRepository.existsByNameAndActiveTrueAndStatus(
                category, com.beautica.service.entity.PlatformCategoryStatus.APPROVED)) {
            throw BusinessException.withUserInput(HttpStatus.BAD_REQUEST, "Unknown category: " + category);
        }
    }

    /**
     * Resolves and validates an optional {@code serviceTypeId} against a target category.
     *
     * <p>Returns {@code null} when {@code serviceTypeId} is null (the caller leaves the
     * service type untouched). When non-null, the type is loaded, asserted active, and
     * checked for cross-category consistency (Phase 16.3): the type's
     * {@code platform_category_name} must equal {@code targetCategory}.
     *
     * <p>Used by both create (target = request category) and update (target = the effective
     * category after the PATCH — the new category if the request changes it, otherwise the
     * existing one).
     *
     * @param serviceTypeId  optional service-type id (may be {@code null})
     * @param targetCategory the platform-category slug the type must belong to
     * @return the validated {@link ServiceType}, or {@code null} when {@code serviceTypeId} is null
     * @throws BusinessException (400) when the type is inactive or belongs to another category
     */
    @Nullable
    private ServiceType resolveServiceType(@Nullable UUID serviceTypeId, String targetCategory) {
        return resolveServiceType(serviceTypeId, targetCategory, true);
    }

    /**
     * {@link #resolveServiceType(UUID, String)} with the active check optional: {@code requireActive = false} only for
     * a PATCH that re-sends the service's own current type (B504, D4 — a hidden type keeps existing services editable).
     * The cross-category guard always runs.
     */
    @Nullable
    private ServiceType resolveServiceType(@Nullable UUID serviceTypeId, String targetCategory, boolean requireActive) {
        if (serviceTypeId == null) {
            return null;
        }
        ServiceType type = serviceTypeLookup.getById(serviceTypeId);
        if (requireActive && !type.isActive()) {
            throw new BusinessException(HttpStatus.BAD_REQUEST, "Service type is not active");
        }
        // Phase 16.3 cross-field guard: a present serviceTypeId must belong to the same
        // platform category the request selected. The parent slug is the plain
        // platform_category_name column re-parented in Phase 16.1 (no FK traversal needed),
        // matched case-sensitively against the target category slug. This requires a DB
        // lookup of the type, so it lives in the service layer rather than bean validation.
        // Null-safe: a null type category yields a clean 400, never a 500 NPE. Post-V73 the
        // platform_category_name column is NOT NULL + FK, so null is unreachable in prod.
        if (!Objects.equals(type.getPlatformCategoryName(), targetCategory)) {
            throw new BusinessException(HttpStatus.BAD_REQUEST,
                    "service type does not belong to the selected category");
        }
        return type;
    }

    /**
     * Create-path variant of {@link #resolveServiceType(UUID, String)} that mandates a
     * non-null service type. Every service-creation path must persist a
     * {@code service_type_id} (the finer taxonomy the SEARCH filters on); an untyped
     * service is silently dropped by service-type search. The DTO carries {@code @NotNull},
     * but this guard is defense-in-depth so no code path can persist a null type even if
     * validation is bypassed. The returned type is always non-null.
     *
     * @throws BusinessException (400) when {@code serviceTypeId} is null, inactive, or in
     *                           another category
     */
    private ServiceType resolveRequiredServiceType(@Nullable UUID serviceTypeId, String targetCategory) {
        if (serviceTypeId == null) {
            throw new BusinessException(HttpStatus.BAD_REQUEST, "Service type is required");
        }
        return resolveServiceType(serviceTypeId, targetCategory);
    }

    /**
     * Resolves the persisted name for a create request.
     *
     * <p>When the request supplies a non-blank name it is stored in canonical form
     * ({@link #canonicalName}: NFKC + Unicode-whitespace strip). When the name is
     * null or blank, the persisted name defaults to the selected service type's Ukrainian
     * display name ({@link ServiceType#getNameUk()}). When neither a name nor a service type
     * is available, the request is rejected with a clear validation error — never persist a
     * blank name.
     *
     * @param requestName the (optional) custom name from the request
     * @param serviceType the resolved service type, or {@code null} when none was selected
     * @return the non-blank name to persist
     * @throws BusinessException (400) when neither a name nor a service type is available
     */
    private String resolveCreateName(@Nullable String requestName, @Nullable ServiceType serviceType) {
        String canonical = canonicalName(requestName);
        if (canonical != null && !canonical.isEmpty()) {
            return canonical;
        }
        if (serviceType == null) {
            throw new BusinessException(HttpStatus.BAD_REQUEST, "Name or service type is required");
        }
        return serviceType.getNameUk();
    }
}
