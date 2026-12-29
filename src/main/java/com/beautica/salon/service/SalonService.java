package com.beautica.salon.service;

import java.util.Set;
import com.beautica.auth.InviteService;
import com.beautica.auth.Role;
import com.beautica.auth.TokensValidAfterCache;
import com.beautica.auth.dto.InviteRequest;
import com.beautica.auth.dto.InviteResponse;
import com.beautica.common.exception.BusinessException;
import com.beautica.common.exception.ForbiddenException;
import com.beautica.common.exception.NotFoundException;
import com.beautica.common.exception.SalonDeletionBlockedException;
import com.beautica.common.security.AuthorizationService;
import com.beautica.favorite.entity.FavoriteTargetType;
import com.beautica.favorite.repository.FavoriteRepository;
import com.beautica.location.LocalityWriteValidator;
import com.beautica.location.KeyedSettlementDisplayNames;
import com.beautica.location.SettlementDisplayNameResolver;
import com.beautica.location.SettlementDisplayNames;
import com.beautica.location.service.LocationQueryService;
import com.beautica.master.dto.EffectiveDayResponse;
import com.beautica.master.dto.MasterSummaryResponse;
import com.beautica.master.entity.Master;
import com.beautica.master.entity.MasterType;
import com.beautica.master.repository.MasterCacheKeys;
import com.beautica.master.repository.MasterRepository;
import com.beautica.master.service.MasterScheduleService;
import com.beautica.master.service.MasterService;
import com.beautica.master.service.ScheduleDateMath;
import com.beautica.media.entity.EntityType;
import com.beautica.media.repository.MediaFileKey;
import com.beautica.media.repository.MediaRepository;
import com.beautica.media.service.AfterCommitBlobPurger;
import com.beautica.media.service.MediaService;
import com.beautica.salon.audit.AuditOutcome;
import com.beautica.salon.audit.StaffClientReferenceAuditResult;
import com.beautica.salon.audit.StaffClientReferenceViolation;
import com.beautica.salon.dto.CreateSalonRequest;
import com.beautica.salon.dto.PublicSalonResponse;
import com.beautica.salon.dto.SalonAdminResponse;
import com.beautica.salon.dto.SalonInviteHistoryResponse;
import com.beautica.salon.dto.SalonInviteResponse;
import com.beautica.salon.dto.SalonMasterEffectiveScheduleResponse;
import com.beautica.salon.dto.SalonResponse;
import com.beautica.salon.dto.SalonStaffMemberResponse;
import com.beautica.salon.dto.SiblingSalonOption;
import com.beautica.salon.dto.UpdateSalonRequest;
import com.beautica.salon.entity.Salon;
import com.beautica.salon.entity.SalonImagePointer;
import com.beautica.salon.entity.SalonImageSlot;
import com.beautica.salon.repository.SalonRepository;
import com.beautica.search.dto.SalonSearchResult;
import com.beautica.search.service.SearchCacheNames;
import com.beautica.service.entity.OwnerType;
import com.beautica.service.repository.MasterServiceCountProjection;
import com.beautica.service.repository.MasterServiceRepository;
import com.beautica.service.repository.ServiceRepository;
import com.beautica.service.service.ServicePhotoBlobPurger;
import com.beautica.user.InviteHistoryRow;
import com.beautica.user.InviteToken;
import com.beautica.user.InviteTokenRepository;
import com.beautica.user.User;
import com.beautica.user.UserRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class SalonService {

    private final SalonRepository salonRepository;
    private final UserRepository userRepository;
    private final InviteService inviteService;
    private final InviteTokenRepository inviteTokenRepository;
    private final MasterRepository masterRepository;
    private final MasterServiceRepository masterServiceRepository;
    private final LocalityWriteValidator localityWriteValidator;
    private final MasterService masterService;
    // Phase 321 — the salon roster board's effective-schedule read. MasterScheduleService is the
    // owner of the override-beats-template-beats-gap fold; this service resolves WHICH masters and
    // delegates the whole schedule verdict, never re-deriving it. ScheduleDateMath is the single
    // home for the range guards (Kyiv civil dates, past floor, future cap, span ceiling).
    private final MasterScheduleService masterScheduleService;
    private final ScheduleDateMath scheduleDateMath;
    private final SettlementDisplayNameResolver settlementDisplayNameResolver;
    private final LocationQueryService locationQueryService;
    private final CacheManager cacheManager;
    private final AuthorizationService authorizationService;
    private final Clock clock;
    // Audit-fix cycle 2 (LOW — GET /users/me caching). Three methods in this class mutate a
    // `users` row this service does not own: createSalon syncs the owner's locality columns and
    // (on first salon) creates the owner-master row that hasMasterProfile is derived from;
    // removeAdmin and rotateAdmin rewrite users.salon_id. All three stale the user-profile cache.
    private final com.beautica.common.cache.UserProfileCacheEvictor userProfileCacheEvictor;

    // ── Phase 290/295 — salon-deletion staff cascade ──────────────────────────────────────────
    // StaffClientReferenceAuditService backs both the fail-closed precondition
    // (runAuditForSalon) and staff-id resolution (resolveSalonStaffUserIds) that
    // deactivateSalon's cascade uses — see deleteSalonStaff's javadoc. TokensValidAfterCache is
    // the read-through cache JwtAuthenticationFilter checks; the filter has no is_active test and,
    // after phase 295, no users row left to read either, so an un-evicted entry would keep a
    // deleted staff member's already-issued access token working for the cache's whole TTL.
    //
    // RefreshTokenRepository / DeviceTokenRepository / PasswordResetTicketRepository were injected
    // here from phase 290 solely to purge those three tables per staff member, because the account
    // row SURVIVED the cascade. Phase 295 deletes it, and all three tables carry ON DELETE CASCADE
    // on users (V1:17, V29:3, V55:22) — so the rows cannot outlive the delete, and marking a
    // password-reset ticket "used" microseconds before destroying it was pure work. Removed rather
    // than kept as belt-and-braces: unlike a test-cleanup CASCADE (§O-7), a production FK is
    // fail-LOUD — if one of those clauses is ever dropped, DELETE FROM users raises a foreign-key
    // violation out of DELETE /salons/{id} instead of silently leaking a session.
    private final StaffClientReferenceAuditService staffClientReferenceAuditService;
    private final TokensValidAfterCache tokensValidAfterCache;

    // ── Phase 269/293 — salon-deletion booking cascade ────────────────────────────────────────
    // BookingService#declineFutureConfirmedBookingsForSalonClosure is the REUSE-FIRST seam this
    // cascade calls into — it decides which future CONFIRMED bookings need declining and routes
    // each through the existing declineBookingForBatch / AppointmentTransitionService
    // #declineAppointmentItems paths, then enqueues one SALON_CLOSED notification per visit. This
    // is a NEW bean edge (salon.service -> booking.service) but not a circular one: nothing in
    // BookingService's own dependency graph injects SalonService (verified — grep for
    // "salon.service.SalonService" under booking/, common/, master/, notification/ before adding
    // this field turned up only SalonController).
    private final com.beautica.booking.service.BookingService bookingService;

    // ── Phase 297/298 — single-master removal ─────────────────────────────────────────────────
    // Phase 297 originally injected BookingRepository here for a read-only
    // countConfirmedFutureByMasterId guard that refused removal with 409 when the master had a
    // future CONFIRMED booking. Phase 298 replaced that refusal with a cancel-and-notify cascade
    // (BookingService#declineFutureConfirmedBookingsForMasterRemoval, called from removeMaster
    // below) — the same bookingService field above now covers this path too, so the dedicated
    // BookingRepository field/guard was removed as dead code rather than left unused.

    // ── Phase 268 — salon-deletion catalogue/favourites/media cascade ────────────────────────
    // ServiceRepository/FavoriteRepository back the two pure-DB steps that run INSIDE the same
    // deletion transaction as deleteSalonStaff (deactivateAllByOwner, deleteAllByTargetTypeAndTargetId
    // — no network, so they roll back with everything else on failure). MediaRepository is read
    // directly (not through MediaService) so the salon's media_files rows are captured inside the
    // deletion transaction. Salon deletion is the ONLY remover of SALON rows (Phase 363 D5):
    // media_files.uploader_id is audit-only since V193 (ON DELETE SET NULL), so staff removal no
    // longer touches them and the explicit (SALON, salonId) pre-read below is the sole sweep input.
    // MediaService owns the actual R2 sweep
    // (D3 REUSE-FIRST — the shared sweepBlobs body) and runs strictly AFTER commit (D8):
    // its txRead/txWrite are PROPAGATION_REQUIRES_NEW TransactionTemplates, so calling it from
    // inside deactivateSalon's own @Transactional would join that transaction and hold a DB
    // connection across dozens of sequential R2 round-trips. transactionManager backs the tiny
    // standalone transaction purgeSalonMediaAfterCommit opens to null the salon's image-URL
    // columns AFTER the R2 sweep — D4's R2-first-then-DB ordering, enforced one level up from
    // MediaService's own internal R2-then-mediaRepo ordering.
    private final ServiceRepository serviceRepository;
    private final FavoriteRepository favoriteRepository;
    private final MediaRepository mediaRepository;
    private final MediaService mediaService;
    private final ServicePhotoBlobPurger servicePhotoBlobPurger;
    private final PlatformTransactionManager transactionManager;
    private final StaffAccountDisposalService staffAccountDisposalService;
    // Runs the whole after-commit salon purge body on blobPurgeExecutor (perf P-L2) so the committing
    // thread neither holds its connection across the R2 batch nor opens the follow-up REQUIRES_NEW ones.
    private final AfterCommitBlobPurger afterCommitBlobPurger;
    // Owns every native cache scan (CacheKeyScanOwnershipTest) — the logo-change search-page
    // eviction delegates its by-value scan here.
    private final com.beautica.common.cache.MasterCachePrefixEvictor cachePrefixEvictor;
    // Phase 376 — the shared name-based slug generator (masters + salons); a new salon's permanent
    // public booking slug is generated here and written with the INSERT.
    private final com.beautica.booking.service.BookingSlugService bookingSlugService;
    // Phase 377 — the public salon booking page (GET /book/s/{slug}/info) renders the salon's name, city,
    // logo, cover and active state; every write that evicts salon-detail evicts it too, after commit.
    private final com.beautica.common.cache.SalonBookingInfoCacheEvictor salonBookingInfoCacheEvictor;
    /** Phase 379 D7 — a deleted salon's link answers 410 (tombstone DELETED). */
    private final com.beautica.booking.service.DeletedBookingSlugTombstoner deletedBookingSlugTombstoner;
    /** Phase 624 D8 (CLI-123, SAL-56) — a deleted salon takes its client notes (and their private-bucket photos) with it. */
    private final com.beautica.clientnote.service.ClientNoteService clientNoteService;

    /**
     * Hard ceiling on rows returned by {@link #listSalonInvites}.
     *
     * <p>The invite-history endpoint is deliberately NOT paginated — a salon's realistic invite
     * count is single- to low-double-digit, so a page cursor would be ceremony the client has to
     * carry for no benefit. But accepted invites are never cleaned up (B520's
     * {@code InviteTokenCleanupJob} only removes unaccepted phone invites after 30 days), so the table
     * only grows; returning it unbounded would be exactly the unbounded-collection-at-a-public-
     * service-boundary defect Anti-Bug §E3 forbids. This cap is the bound.
     *
     * <p>Trade-off, stated plainly: invite number {@value #MAX_INVITE_HISTORY}+ is dropped from
     * the response. It is NOT dropped silently — {@code SalonInviteHistoryResponse.truncated} is
     * set whenever that happens, so the client can tell an incomplete audit trail from a complete
     * one. Acceptable at current scale; the fix, if a salon ever approaches the cap, is real
     * pagination, not a bigger number.
     */
    private static final int MAX_INVITE_HISTORY = 200;

    /**
     * Wall-clock ceiling on {@link #deactivateSalon}'s single transaction (phase 295 audit,
     * MEDIUM-4).
     *
     * <p>That method runs two unbounded cascades on a request thread — the phase 269/293 decline
     * of every future CONFIRMED booking at the salon, then the phase 295 staff hard-delete — while
     * holding one of {@code maximum-pool-size: 10} connections. Realistic worst case for 20-50
     * staff with a busy forward book is 5-15 s, which also trips Hikari's
     * {@code leak-detection-threshold: 10000} and logs a false leak alert. With no ceiling at all,
     * a pathological salon parks a tenth of the pool indefinitely.
     *
     * <p>30 s is deliberately well above the realistic worst case and well below "forever": the
     * point is that the request fails LOUDLY (a rolled-back transaction and a 500, with the salon
     * still active and re-deletable) rather than silently starving the pool. It is NOT a
     * performance fix — moving this cascade off the request thread is a separate, later decision
     * and explicitly out of scope for this phase.
     */
    private static final int DEACTIVATE_SALON_TIMEOUT_SECONDS = 30;

    /**
     * Wall-clock ceiling on {@link #removeMaster}'s single transaction (phase 298 audit, MEDIUM).
     *
     * <p>Phase 298 added the same risk class {@link #DEACTIVATE_SALON_TIMEOUT_SECONDS} guards
     * against, one level down: {@code removeMaster} now runs an unbounded cascade — {@link
     * com.beautica.booking.service.BookingService#declineFutureConfirmedBookingsForMasterRemoval}
     * scans, bulk-updates, and inserts one outbox notice per future {@code CONFIRMED} booking of
     * the master being removed — on the request thread, holding one of {@code
     * maximum-pool-size: 10} connections for the duration.
     *
     * <p><b>Why 15, not 30.</b> {@code deactivateSalon}'s cascade fans out over EVERY master at
     * the salon; this one is scoped to exactly ONE master, so its realistic worst case (a single
     * master's forward book, realistically low seconds) is a fraction of the salon-wide case. No
     * hard cap on future-booking count per master exists in the codebase, so N is not
     * structurally bounded — only bounded in practice by realistic slot density — which is the
     * same defence-in-depth reasoning as the salon case, just at half the ceiling: fail loudly
     * well before a pathological master could starve the pool, without being so tight that a
     * busy-but-legitimate removal trips it.
     */
    private static final int REMOVE_MASTER_TIMEOUT_SECONDS = 15;

    /**
     * Ceiling on how many ACTIVE salons one {@code SALON_OWNER} may hold (Perf LOW-3).
     *
     * <p>Nothing bounded the portfolio before, and three unbounded reads hang off it:
     * {@code GET /salons/mine}, {@code GET /{salonId}/sibling-salons}, and — worst — the
     * {@code ownerSalons} cache, whose 1000 entries each hold a whole portfolio in heap. The fix
     * belongs on the WRITE side: paginating the reads would push a picker/hub UI into
     * infinite-scroll for a list that is realistically single-digit, and would not shrink the
     * cached value at all.
     *
     * <p><b>Why 50.</b> The largest real salon chains in the Ukrainian market run on the order of
     * 20–30 branches, and this platform's owner-per-chain model means one {@code users} row per
     * chain, not per branch. 50 sits comfortably above the largest plausible legitimate
     * portfolio — roughly double it — so no real owner reaches it, while still capping the
     * sibling payload, the
     * {@code /mine} response and each cache entry at a bounded size. It is a business ceiling, not
     * a schema constraint: raising it is a one-constant change requiring no migration.
     *
     * <p>Counts ACTIVE salons only, so deactivating a salon frees its slot — a chain that closes a
     * branch can open another.
     */
    public static final int MAX_ACTIVE_SALONS_PER_OWNER = 50;

    /** Same generic 403 message as {@code AuthorizationService}'s OWNER-only gate — no salon/owner detail echoed. */
    private static final String ACCESS_DENIED = "Access denied";
    private static final String SALON_PURGE_CONTEXT = "salon-purge";
    private static final String MASTER_DETAIL_CACHE = "master-detail";

    /** Discovery caches a salon's locality change invalidates: its own and its masters'. */
    private static final List<String> SEARCH_CACHES_ON_LOCALITY_CHANGE = java.util.stream.Stream
            .concat(SearchCacheNames.SALONS_ALL.stream(), SearchCacheNames.MASTERS_ALL.stream())
            .toList();
    private static final String MASTER_DETAIL_BY_USER_CACHE = "master-detail-by-user";

    @Transactional
    public SalonResponse createSalon(UUID ownerId, CreateSalonRequest request) {
        // PESSIMISTIC_WRITE, not a plain findById (Perf LOW-A). The portfolio cap below is a
        // read-then-write check, and nothing in the schema backs it: N concurrent POST /salons for
        // the same owner each read `count < 50` and each insert, landing the owner arbitrarily far
        // above the ceiling and voiding the bound that findActiveSiblingsBySalonId's plan relies on.
        // Locking the OWNER row first serialises every create for that owner on a row this method
        // already had to load, so the count is taken under the lock and the whole check-then-insert
        // is atomic. The lock is released at commit/rollback; two DIFFERENT owners never contend.
        // See lockOwnerForCreate for why this shape (and not a DB constraint) was chosen.
        var owner = lockOwnerForCreate(ownerId)
                .orElseThrow(() -> new NotFoundException("User not found: " + ownerId));

        if (owner.getRole() != Role.SALON_OWNER) {
            throw new ForbiddenException("Only SALON_OWNER may create a salon");
        }

        // Portfolio cap (Perf LOW-3) — checked before anything is validated or persisted, so a
        // capped owner never writes a row. 409, not 400: the request is well-formed; it conflicts
        // with the owner's current state. See MAX_ACTIVE_SALONS_PER_OWNER for the limit's rationale.
        // Runs under the owner row lock taken above, so the count cannot go stale before the insert.
        long activeSalonCount = salonRepository.countByOwnerIdAndIsActiveTrue(owner.getId());
        if (activeSalonCount >= MAX_ACTIVE_SALONS_PER_OWNER) {
            throw new BusinessException(
                    HttpStatus.CONFLICT,
                    "Salon limit reached: an owner may hold at most "
                            + MAX_ACTIVE_SALONS_PER_OWNER + " active salons");
        }

        // SAL-04 "the owner is always a master of their salon". Two shapes attach the owner-as-master
        // to the new salon:
        //   - first salon = no ACTIVE salon (an owner who deleted their only salon starts over; the
        //     old existsByOwnerId check counted deleted rows and left /masters/me 404);
        //   - stranded owner-master = the row is inactive on a deleted salon while other salons are
        //     still active (owner deleted the primary salon that carried it) — re-homed here.
        // An owner whose owner-master is active on an active salon takes neither branch (unchanged).
        boolean isFirstSalon = activeSalonCount == 0;
        boolean attachOwnerMaster = isFirstSalon || masterService.isOwnerMasterStranded(owner.getId());
        // Exactly one ACTIVE primary: the new salon is primary when no active salon already is.
        boolean becomesPrimary = isFirstSalon
                || (attachOwnerMaster && !salonRepository.existsByOwnerIdAndIsActiveTrueAndIsPrimaryTrue(owner.getId()));
        if (becomesPrimary) {
            // A deleted salon keeps is_primary = true, and idx_salons_owner_primary (V56) is not
            // filtered on is_active — release the flag before the new primary row is inserted.
            // Bulk UPDATE runs immediately, so it precedes the INSERT flushed at commit.
            salonRepository.clearPrimaryOnInactiveSalons(owner.getId());
        }

        // Phase 12.1: a salon is a discoverable provider — its locality must satisfy the
        // most-specific-node rule before anything is persisted. Validate UNCONDITIONALLY
        // (mirroring updateSalon): an absent cityId is itself a violation (CITY_REQUIRED),
        // so the previous cityId != null guard let an invalid/absent locality slip through
        // at creation only to be blocked later at update. Runs before save() so nothing is
        // persisted on rejection.
        localityWriteValidator.validateProviderLocality(request.toLocalityInput());
        // Resolved once, written to BOTH the salon row and the owner sync below.
        SettlementDisplayNames settlementNames =
                settlementDisplayNameResolver.resolve(request.cityId()).orElse(null);

        var salon = Salon.builder()
                .owner(owner)
                .name(request.name())
                .description(request.description())
                .cityId(request.cityId())
                .districtId(request.districtId())
                .street(request.street())
                .buildingNo(request.buildingNo())
                .locationNote(request.locationNote())
                .phone(request.phone())
                .instagramUrl(normalizeInstagram(request.instagramUrl()))
                .isActive(true)
                .isPrimary(becomesPrimary)
                // Phase 376 D4: issued at creation, in the same INSERT (no follow-up UPDATE); legacy
                // NULL rows are issued by BookingSlugService#issueMissingSalonSlugs. Never changes.
                // 376 audit — the probe-then-INSERT cannot collide: generateSalonSlug takes the
                // candidate's advisory lock (held to THIS transaction's commit) before probing, the same
                // lock every salon-slug writer takes. Prevention, not catch-and-retry: a unique violation
                // aborts the whole Postgres transaction (no JPA savepoints — nestedTransactionAllowed is
                // off and would not restore the persistence context anyway), and the INSERT may only
                // flush at commit, outside any in-method catch. Other violations are untouched.
                // Its fused set_config('lock_timeout', '3s', true) is transaction-local, so from here
                // on the 3 s lock_timeout also bounds every later lock wait in this createSalon transaction.
                .bookingSlug(bookingSlugService.generateSalonSlug(request.name()))
                .build();
        salon.applySettlementDisplayNames(settlementNames);

        Salon savedSalon = salonRepository.save(salon);

        // Phase 10.3: sync location to owner's User row so /users/me reflects the salon
        // address. Locality validation already ran unconditionally above (Phase 12.1) —
        // this guard now only governs the User-row sync. No userRepository.save: `owner` was
        // loaded by lockOwnerForCreate (findByIdForUpdate) inside THIS transaction, so it is a
        // managed entity and dirty-checking flushes these setters on commit.
        //
        // PRIMARY salon only (isPrimary = becomesPrimary above): /users/me mirrors the primary
        // salon's address — updateSalon's syncOwnerAddressFromPrimarySalon keeps it in step
        // afterwards. A non-primary salon must not move the owner's own locality onto itself. No master-detail eviction is needed here:
        // createMasterForOwner below creates (or re-homes + reactivates) the owner-master row and
        // evicts its own keys after commit.
        if (becomesPrimary && request.cityId() != null) {
            copyPrimaryAddressOntoOwner(owner, request.cityId(), request.districtId(), settlementNames,
                    request.street(), request.buildingNo(), request.locationNote());
        }

        // Evict ownerSalons cache after commit so a concurrent reader cannot repopulate
        // with stale data inside the commit window (Anti-Bug Playbook §F rule 2).
        //
        // Keyed off the persisted ROW, not off the `ownerId` parameter (Phase 283). The two are
        // provably equal here — the SALON_OWNER role check above rejects any other caller and the
        // row is built with `.owner(owner)` — but deriving every ownerSalons eviction in this class
        // from `salon.getOwner()` means the key cannot silently diverge from the @Cacheable key if
        // this method's gate is ever widened the way updateSalon's was.
        evictOwnerSalonsCacheAfterCommit(ownerIdOf(savedSalon));

        // Auto-create the owner's SALON_OWNER-type master profile on first-salon creation, or
        // re-home a stranded one onto this salon (attachOwnerMaster above).
        // Passes already-loaded entities to avoid redundant DB round-trips (Finding 3/4).
        // Runs inside the same @Transactional boundary: if master creation fails, the
        // salon row is rolled back too (atomicity per Phase 12.2 architecture decision).
        if (attachOwnerMaster) {
            masterService.createMasterForOwner(owner, savedSalon);
        }

        // Audit-fix cycle 2 — this method writes the owner's own `users` row twice over, and
        // GET /users/me is cached as of this cycle:
        //   1. the locality sync above (cityId/districtId/street/buildingNo/locationNote — five
        //      fields carried verbatim by UserProfileResponse), and
        //   2. when attaching the owner-master, createMasterForOwner, which flips hasMasterProfile to true.
        // Unconditional rather than mirroring the `request.cityId() != null` / `attachOwnerMaster`
        // guards: an evict that fires when nothing changed costs one recompute of a 5-minute key,
        // whereas re-deriving those two guards on every future edit of this method is how the
        // eviction goes missing. (createMasterForOwner also evicts on its own path — both are
        // idempotent per-key evicts.)
        userProfileCacheEvictor.evictAfterCommit(ownerIdOf(savedSalon));

        // The owner-master was created or re-homed onto this salon — it now appears in (or moves
        // within) master discovery. Cleared after commit; registered last among the evictions.
        if (attachOwnerMaster) {
            evictSearchCachesAfterCommit(SearchCacheNames.MASTERS_ALL);
        }

        // settlementNames was resolved above for this very cityId — reused, not re-looked-up.
        return SalonResponse.from(
                savedSalon, resolveOblastId(savedSalon.getCityId()), settlementNames);
    }

    /**
     * Re-derives the legacy {@code salons.city}/{@code salons.region} labels from the settlement
     * taxonomy whenever {@code cityId} is written, via the shared
     * {@link SettlementDisplayNameResolver} ({@code UserService} uses the same one for users).
     *
     * <p>{@code SalonResponse}/{@code PublicSalonResponse} read both columns verbatim and the
     * mobile address screen seeds «Населений пункт» from {@code city}. Writing only
     * {@code cityId} left a post-Phase-10.6 salon with {@code null} labels and an older salon
     * showing its PREVIOUS free text next to the new id. V177/V178 backfill existing rows.
     * An unresolvable id clears both labels (same rule as users) — unreachable in practice,
     * since {@code validateProviderLocality} rejects an unknown city before this runs.
     */
    private SettlementDisplayNames writeSettlementLabels(Salon salon, UUID cityId) {
        SettlementDisplayNames names = settlementDisplayNameResolver.resolve(cityId).orElse(null);
        salon.applySettlementDisplayNames(names);
        return names;
    }

    /**
     * Whether an {@code updateSalon} PATCH actually changes any part of the salon's ADDRESS — the
     * fields every affiliated master's cached detail embeds (the {@code PublicSalonResponse}
     * block) and that the owner's {@code users} row mirrors for the PRIMARY salon. Per-field PATCH
     * omit semantics, identical to the salon's own writes:
     * <ul>
     *   <li>{@code cityId}/{@code districtId} — a PAIR, considered only when {@code cityId} is
     *       present (a null {@code cityId} means "locality not in this update"; a lone
     *       {@code districtId} is rejected before this runs); with {@code cityId} present a null
     *       {@code districtId} clears it, so it is compared verbatim;</li>
     *   <li>{@code street}/{@code buildingNo}/{@code locationNote} — {@code null} means omitted and
     *       never counts as a change.</li>
     * </ul>
     * Must be called BEFORE the setters run.
     */
    private static boolean addressChanges(Salon salon, UpdateSalonRequest request) {
        boolean locality = request.cityId() != null
                && (!Objects.equals(request.cityId(), salon.getCityId())
                        || !Objects.equals(request.districtId(), salon.getDistrictId()));
        return locality
                || changes(request.street(), salon.getStreet())
                || changes(request.buildingNo(), salon.getBuildingNo())
                || changes(request.locationNote(), salon.getLocationNote());
    }

    private static boolean changes(String requested, String current) {
        return requested != null && !requested.equals(current);
    }

    /**
     * Mirrors the PRIMARY salon's address onto its owner's {@code users} row, so
     * {@code GET /users/me} (and the owner-master's own locality) follow a salon address edit —
     * {@code createSalon} performs the same sync for the first salon. Writes only the fields the
     * PATCH carries (same omit semantics as {@link #addressChanges}), so an omitted
     * {@code locationNote} keeps the owner's existing note.
     *
     * <p>The target is {@code salon.getOwner()}, never the actor: {@code @authz.canManageSalon}
     * also admits the salon's SALON_ADMIN, whose own row must never be rewritten.
     *
     * <p>Evicts {@code user-profile} after commit. The owner-master's
     * {@code master-detail}/{@code master-detail-by-user} keys need nothing extra here: every
     * address change already runs {@link #evictAffiliatedMasterDetailCachesAfterCommit}, and the
     * owner-master's {@code salon_id} is this primary salon (both are fixed at first-salon
     * creation and never reassigned).
     */
    /**
     * The owner's {@code /users/me} address mirrors their PRIMARY salon. Written whenever a salon
     * BECOMES primary — {@code createSalon} (new primary) and {@code rehomeStrandedOwnerMaster}
     * (primary handed over on salon deletion). {@code owner} must be managed in the caller's
     * transaction (dirty-checking flushes it); the caller evicts {@code user-profile}.
     */
    private static void copyPrimaryAddressOntoOwner(User owner, UUID cityId, UUID districtId,
            SettlementDisplayNames settlementNames, String street, String buildingNo, String locationNote) {
        owner.setCityId(cityId);
        owner.setDistrictId(districtId);
        // Same denorm UserService applies on a profile cityId write — without it the owner's
        // /users/me kept its previous city/region text next to the salon's new cityId.
        owner.applySettlementDisplayNames(settlementNames);
        owner.setStreet(street);
        owner.setBuildingNo(buildingNo);
        owner.setLocationNote(locationNote);
    }

    /**
     * Owner lock FIRST, then the salon load — the owner → salon order {@code createSalon} and
     * {@code deactivateSalon} already use ({@link #lockOwnerForCreate}). Without it, an update's
     * flush (salons, then users for a primary-salon address sync) inverted that order and a
     * concurrent same-owner delete could deadlock (40P01).
     *
     * <p>Loading the salon AFTER the lock also means it is never a stale pre-delete snapshot: a
     * concurrent delete that moved {@code is_primary} onto this salon (re-home) or deactivated it is
     * committed before we read, so the flush cannot write back a stale {@code is_primary} or
     * {@code is_active}. If the salon was active before we waited and a delete committed meanwhile,
     * answer 404 rather than edit a salon the owner just deleted; a salon already inactive before
     * the request keeps today's path. A missing salon has no owner to lock and falls through to the
     * same 404 as before. A salon detached by its owner's account deletion (Phase 488, {@code owner_id}
     * NULL) has no owner to lock and nobody may edit it: 404, never a 500 from a null-id lock.
     */
    private Salon lockOwnerThenLoadSalon(UUID salonId) {
        var stateBeforeLock = salonRepository.findOwnerStateById(salonId);
        if (stateBeforeLock.isPresent() && stateBeforeLock.get().ownerId() == null) {
            throw new NotFoundException("Salon not found: " + salonId);
        }
        stateBeforeLock.ifPresent(state -> lockOwnerForCreate(state.ownerId()));
        var salon = salonRepository.findById(salonId)
                .orElseThrow(() -> new NotFoundException("Salon not found: " + salonId));
        if (stateBeforeLock.map(SalonRepository.SalonOwnerState::active).orElse(false) && !salon.isActive()) {
            throw new NotFoundException("Salon not found: " + salonId);
        }
        return salon;
    }

    private void syncOwnerAddressFromPrimarySalon(Salon salon, UpdateSalonRequest request,
            SettlementDisplayNames writtenSettlement) {
        User owner = salon.getOwner();
        if (request.cityId() != null) {
            owner.setCityId(request.cityId());
            owner.setDistrictId(request.districtId());
            owner.applySettlementDisplayNames(writtenSettlement);
        }
        if (request.street() != null) {
            owner.setStreet(request.street());
        }
        if (request.buildingNo() != null) {
            owner.setBuildingNo(request.buildingNo());
        }
        if (request.locationNote() != null) {
            owner.setLocationNote(request.locationNote());
        }
        userProfileCacheEvictor.evictAfterCommit(ownerIdOf(salon));
    }

    /**
     * After commit, evicts the {@code master-detail} (by masterId) and
     * {@code master-detail-by-user} (by userId) entries of every master affiliated with
     * {@code salonId}. Their DTO embeds a {@code PublicSalonResponse} carrying the salon's whole
     * address — locality ({@code cityId}/{@code districtId}, city, region,
     * {@code citySettlementType}, {@code cityHromadaNameUk}) and {@code street}/{@code buildingNo}/
     * {@code locationNote}; without this they served the old salon address for the full TTL.
     *
     * <p>Keys come from an id-only projection loaded INSIDE the transaction (no entities); the
     * sweep is per-key, never {@code cache.clear()} (§F-6), and bounded by the salon's roster.
     * Same register-after-commit shape as {@link #evictSalonDetailCacheAfterCommit}. Triggered by
     * ANY address change ({@link #addressChanges}) — street, building and note included, not only
     * the locality — on any salon, primary or not; it also covers the owner-master.
     */
    private void evictAffiliatedMasterDetailCachesAfterCommit(UUID salonId) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            return;
        }
        evictMasterDetailCachesAfterCommit(masterRepository.findCacheKeysBySalonId(salonId));
    }

    /** The after-commit per-key sweep behind {@link #evictAffiliatedMasterDetailCachesAfterCommit}. */
    private void evictMasterDetailCachesAfterCommit(List<MasterCacheKeys> keys) {
        if (keys.isEmpty() || !TransactionSynchronizationManager.isSynchronizationActive()) {
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                Cache detail = cacheManager.getCache(MASTER_DETAIL_CACHE);
                Cache detailByUser = cacheManager.getCache(MASTER_DETAIL_BY_USER_CACHE);
                for (MasterCacheKeys key : keys) {
                    if (detail != null) {
                        detail.evict(key.masterId());
                    }
                    if (detailByUser != null && key.userId() != null) {
                        detailByUser.evict(key.userId());
                    }
                }
            }
        });
    }

    /**
     * Resolves the parent oblast id of a single city by its id, for the {@code oblastId}
     * surfaced on {@link SalonResponse}. Delegates to the SHARED cached resolver
     * {@link LocationQueryService#resolveCityOblastId(UUID)} (Phase 240 perf MEDIUM finding)
     * rather than querying {@code CityRepository} directly — that method mirrors
     * {@code MasterService#resolveOblastId(UUID)}, which delegates to the exact same shared
     * resolver (REUSE-FIRST: one cached implementation, not two private per-service copies).
     * Single-row by PK — the create/update paths touch exactly one salon, so this is not the §E
     * "per-row in a collection" concern; {@link #getOwnerSalons} uses the batch
     * {@link SettlementDisplayNameResolver#resolveAll(java.util.Collection)} instead, whose one
     * join also carries each city's {@code oblastId}.
     *
     * <p>The {@code cityId == null} guard MUST stay here, in front of the call: the shared
     * resolver's {@code @Cacheable} proxy cannot accept a {@code null} Caffeine key.
     *
     * @param cityId the salon's {@code cityId}, possibly {@code null}
     * @return the resolved oblast id, or {@code null} when {@code cityId} is {@code null}
     *         or does not resolve to a known city
     */
    private UUID resolveOblastId(UUID cityId) {
        if (cityId == null) {
            return null;
        }
        return locationQueryService.resolveCityOblastId(cityId);
    }

    /**
     * The settlement label parts ({@code citySettlementType}, ambiguous-only hromada) for a
     * single-salon response, through the shared cached {@link SettlementDisplayNameResolver} —
     * the same lookup {@link #writeSettlementLabels} denormalises from. List paths use the batch
     * {@code resolveAll} instead (see {@link #toSalonResponses}).
     *
     * @return the parts, or {@code null} when {@code cityId} is {@code null} or unknown
     */
    private SettlementDisplayNames resolveSettlement(UUID cityId) {
        return settlementDisplayNameResolver.resolve(cityId).orElse(null);
    }

    // Eviction helpers are registered as post-commit callbacks rather than via @CacheEvict.
    // @CacheEvict fires before the transaction commits, allowing a concurrent reader
    // to repopulate the cache with stale data within the commit window (Anti-Bug §F rule 2).

    /**
     * The {@code ownerSalons} cache key for a salon write — <b>always the salon's OWNER</b>,
     * never the actor who performed the write (Phase 283).
     *
     * <p>{@link #getOwnerSalons} is {@code @Cacheable(value = "ownerSalons", key = "#ownerId")},
     * so an eviction keyed on anything else evicts nothing at all. {@link #createSalon} and
     * {@link #deactivateSalon} are structurally safe (both reject a non-{@code SALON_OWNER}
     * caller, so their {@code actorId} <em>is</em> the owner), but {@link #updateSalon} is gated
     * by {@code @authz.canManageSalon}, which also admits the {@code SALON_ADMIN} assigned to the
     * salon. Passing that actor's id evicted a key nobody reads, and {@code GET /salons/mine}
     * kept serving the owner the pre-edit name/address for the full 5-minute TTL.
     *
     * <p>Costs no extra statement: {@code salons.owner_id} is {@code NOT NULL REFERENCES users(id)}
     * (V3, never relaxed since), and Hibernate reads the identifier straight off the uninitialised
     * {@code @ManyToOne} proxy without a {@code users} select — the same read {@code
     * SalonResponse.from} already performs on every one of these paths. Never {@code null} for a
     * persisted row; a broken invariant fails the write loudly rather than silently under-evicting.
     */
    private static UUID ownerIdOf(Salon salon) {
        return salon.getOwner().getId();
    }

    private void evictOwnerSalonsCacheAfterCommit(UUID ownerId) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                Cache cache = cacheManager.getCache("ownerSalons");
                if (cache != null) {
                    cache.evict(ownerId);
                }
            }
        });
    }

    private void evictSalonDetailCacheAfterCommit(UUID salonId) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                Cache cache = cacheManager.getCache("salon-detail");
                if (cache != null) {
                    cache.evict(salonId);
                }
                // Phase 377 — same writers (update, logo/cover, deactivation) change the public salon
                // booking page; already inside afterCommit, so the direct evict is correctly ordered.
                salonBookingInfoCacheEvictor.evictSalon(salonId);
            }
        });
    }

    /**
     * Evicts <b>both halves</b> of the salon discovery cache after commit —
     * {@code search:salons:browse} and {@code search:salons:q}.
     *
     * <p>Iterates {@link SearchCacheNames#SALONS_ALL} rather than naming the caches
     * inline: the population split (browse vs free-text) is a caching-layer concern
     * and clearing only one half would leave the deactivated salon reachable through
     * the other, which no test on this path would notice.</p>
     *
     * <p>Blanket eviction (not per-key) is intentional: search results are a filtered subset of
     * all active salons. When a salon is deactivated the cached page may contain it, and the only
     * safe invalidation strategy without re-querying is to drop the whole cache so the next
     * request rebuilds it from the DB. The cache TTL is short and this path is write-rare,
     * so thundering-herd risk is negligible (PERF-HIGH-2).</p>
     */
    /**
     * Phase 268 D2-D4/D8 — permanently purges a deleted salon's R2 imagery and nulls its two
     * image-URL columns, strictly AFTER the deletion transaction commits.
     *
     * <p>Registered as an {@code afterCommit} synchronization, following the EXACT same shape as
     * {@link #evictSalonDetailCacheAfterCommit(UUID)} — guarded on
     * {@link TransactionSynchronizationManager#isSynchronizationActive()}, callback runs on the
     * request thread once the transaction has committed.
     *
     * <p><b>Why after commit, never inline (D8).</b> {@link MediaService#deleteBySalon} routes
     * through {@code MediaService}'s own {@code txRead}/{@code txWrite}
     * {@code TransactionTemplate}s, both {@code PROPAGATION_REQUIRES_NEW}. Calling it from inside
     * {@code deactivateSalon}'s own {@code @Transactional(timeout = 30)} would still JOIN that
     * outer transaction for every statement in between the R2 calls (REQUIRES_NEW only affects the
     * DB read/write steps, not the R2 network calls sandwiched between them), holding a HikariCP
     * connection across dozens of sequential R2 round-trips and defeating the very timeout that
     * exists to bound this method (see {@code DEACTIVATE_SALON_TIMEOUT_SECONDS}'s javadoc).
     * After-commit makes that timeout structurally safe again: the R2 sweep runs with no
     * transaction — and therefore no held connection — open at all.
     *
     * <p><b>Off the committing thread (perf P-L2).</b> The callback only SUBMITS the whole body to
     * {@code blobPurgeExecutor} via {@link AfterCommitBlobPurger#dispatchTask} — an {@code afterCommit}
     * callback still holds the committing transaction's connection, so running the R2 batch plus two
     * REQUIRES_NEW transactions inline would pin two connections across R2. A rejected submit is an accepted
     * orphan, WARN-logged with the key count only and counted on {@code beautica.blob_purge.rejected.keys}.
     *
     * <p><b>Ordering: R2 first, THEN the DB pointer (D4).</b> {@code mediaService.deleteBySalon}
     * runs first; only once it returns does this method open its OWN short-lived
     * {@code PROPAGATION_REQUIRES_NEW} transaction (via {@code transactionManager}, not this
     * class's own {@code @Transactional} — there is none active here, the outer one already
     * committed) to null {@code salons.avatar_url}/{@code cover_image_url}. The DB pointer is
     * dropped whether or not the R2 deletes succeeded — D4 accepts the resulting orphan as the
     * lesser cost against re-publishing a deleted salon's photo at a live public URL.
     *
     * <p><b>Never lets a failure surface as a 500 on an already-committed deletion.</b> The whole
     * body is wrapped in {@code try/catch (RuntimeException)} + WARN: an exception escaping
     * {@code afterCommit} propagates out of the synchronization machinery, and the owner's
     * {@code DELETE /salons/{id}} has already succeeded from their point of view by the time this
     * callback runs.
     *
     * <p><b>Registered LAST</b> (after every cache-eviction registration in {@link
     * #deactivateSalon}) so a problem in this method's own registration can never prevent the
     * cheap, purely in-memory cache evictions from being registered first.
     */
    private void purgeSalonMediaAfterCommit(
            UUID salonId, SalonImagePointer logo, SalonImagePointer cover, List<MediaFileKey> salonMediaKeys) {
        // Resolve (and own-prefix-check, S-M1) the logo/cover pointers NOW, so keyCount counts only blobs the
        // task will actually delete — a rejected pointer is WARN-logged once here and never reaches the task.
        // Phase 343 D8: the stored R2 key wins; the URL is only the fallback for a legacy (key-less) row.
        List<String> salonImageKeys = new ArrayList<>(2);
        addIfPresent(salonImageKeys, mediaService.resolveSalonImageKey(salonId, logo.key(), logo.url()));
        addIfPresent(salonImageKeys, mediaService.resolveSalonImageKey(salonId, cover.key(), cover.url()));
        int keyCount = salonMediaKeys.size() + salonImageKeys.size();
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            log.warn("Salon media purge skipped: no active transaction synchronization (salon={}, keyCount={}, "
                    + "keys=[omitted])", salonId, keyCount);
            return;
        }
        List<String> imageKeys = List.copyOf(salonImageKeys);
        List<MediaFileKey> mediaKeys = List.copyOf(salonMediaKeys);
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                afterCommitBlobPurger.dispatchTask(
                        () -> purgeSalonMedia(salonId, imageKeys, mediaKeys),
                        keyCount, SALON_PURGE_CONTEXT);
            }
        });
    }

    private static void addIfPresent(List<String> keys, String key) {
        if (key != null) {
            keys.add(key);
        }
    }

    /**
     * The after-commit salon purge body, run as ONE task on {@code blobPurgeExecutor}: R2 sweep first, THEN
     * the standalone REQUIRES_NEW pointer null (D4 order). Captures scalars only (P-L3 — no detached entity
     * crosses threads). Never throws — it runs detached.
     */
    private void purgeSalonMedia(UUID salonId, List<String> salonImageKeys, List<MediaFileKey> salonMediaKeys) {
        try {
            mediaService.deleteBySalon(salonId, salonImageKeys, salonMediaKeys);

            TransactionTemplate txTemplate = new TransactionTemplate(transactionManager);
            txTemplate.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            txTemplate.executeWithoutResult(status -> salonRepository.nullImageUrls(salonId));
        } catch (RuntimeException ex) {
            log.warn("Salon media purge failed after commit for salon {}: {}",
                    salonId, ex.getClass().getSimpleName());
        }
    }

    /**
     * After commit, clears the given discovery caches ({@link SearchCacheNames#SALONS_ALL} and/or
     * {@link SearchCacheNames#MASTERS_ALL} — the same partition lists {@code UserService} iterates
     * for {@code search:masters}). For MEMBERSHIP-changing writes (deactivate, locality) a blanket
     * {@code clear()} is the only option: discovery keys are filter tuples, not salon ids, and a page
     * that should newly include or drop the salon cannot be found by scanning for it. A row-only change
     * uses {@link #evictSalonSearchPagesAfterCommit} instead. Callers register it LAST among their
     * cache evictions.
     */
    private void evictSearchCachesAfterCommit(List<String> cacheNames) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                for (String cacheName : cacheNames) {
                    Cache cache = cacheManager.getCache(cacheName);
                    if (cache != null) {
                        cache.clear();
                    }
                }
            }
        });
    }

    /**
     * After commit, evicts from both salon discovery caches ({@link SearchCacheNames#SALONS_ALL}) only the
     * cached pages that list {@code salonId} — the narrow form for a change that alters a salon's ROW but not
     * its MEMBERSHIP in any result (a logo change: search rows carry {@code avatarUrl}). Keys are filter
     * tuples, so the entries are found by value: each is the {@code Page<SalonSearchResult>} that
     * {@code SearchService#searchSalons} returned, scanned for {@link SalonSearchResult#salonId()}. Every
     * other salon's pages survive (§F-6: no thundering herd on a single-salon write). A non-Caffeine backend
     * exposes no entry map and falls back to {@code clear()} — correct, if coarser (same shape as
     * {@code MasterCachePrefixEvictor#evictMatching}). Membership-changing writes (deactivate, locality) keep
     * {@link #evictSearchCachesAfterCommit}'s full clear: a page that should newly include/exclude the
     * salon cannot be found by scanning for it.
     */
    private void evictSalonSearchPagesAfterCommit(UUID salonId) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                cachePrefixEvictor.evictByValueNow(
                        cached -> pageListsSalon(cached, salonId), SearchCacheNames.SALONS_ALL);
            }
        });
    }

    private static boolean pageListsSalon(Object cached, UUID salonId) {
        return cached instanceof Page<?> page && page.getContent().stream()
                .anyMatch(row -> row instanceof SalonSearchResult result && salonId.equals(result.salonId()));
    }

    @Transactional
    public SalonResponse updateSalon(UUID actorId, UUID salonId, UpdateSalonRequest request) {
        var salon = lockOwnerThenLoadSalon(salonId);

        // Ownership already enforced by @PreAuthorize("... @authz.canManageSalon(...)") on
        // the controller — no redundant DB round-trip needed here.

        // Phase 10.6: a salon is a discoverable provider — its persisted
        // locality must satisfy the most-specific-node rule (city mandatory;
        // district mandatory iff the city has urban districts; district a child
        // of the city). The legacy free-text address is NO LONGER written (kept
        // nullable per Phase 10.3, no longer the source of truth). `city`/`region` are
        // re-derived from the taxonomy (never from the request's free text) whenever
        // cityId is written — see writeSettlementLabels.
        //
        // PATCH semantics: a null cityId means "locality not included in this update", NOT
        // "clear my city". Validating/writing the FK pair unconditionally against the raw
        // (possibly-omitted) request reproduced the reported bug: a PATCH that only touches
        // name/description/phone/etc. and omits cityId (the mobile client does not always
        // resend it) got a 400 BusinessException ("City is required") even though the salon
        // already has a valid city — V150/V151 guarantee every existing salon row does. Unlike
        // CLIENT (optional locality), a salon's city is mandatory, so there is always a valid
        // existing value to fall back to; only (re)validate and (re)write cityId/districtId when
        // the caller actually supplies a cityId. Mirrors the CLIENT/INDEPENDENT_MASTER fix in
        // UserService#writeLocalityFields (commit 9ed0559).
        // Same-shape PATCH-drop bug as locationNote below, but at the FK-pair level:
        // districtId without cityId can never be validated (the taxonomy lookup needs
        // both) nor safely written (writing districtId alone could orphan it against the
        // salon's EXISTING city). Silently dropping it would return a 200 while the
        // caller believes their district change applied — fail loud instead.
        if (request.cityId() == null && request.districtId() != null) {
            throw new BusinessException(
                    "Changing districtId requires supplying cityId in the same request");
        }
        // Resolved once on a cityId write and reused for the response below (as createSalon does),
        // instead of a second resolve of the same id.
        SettlementDisplayNames writtenSettlement = null;
        boolean settlementResolved = false;
        // The locality is a (cityId, districtId) PAIR: both halves feed the discovery filter
        // buckets / labels (search caches below; street/building/note never reach search). Computed
        // BEFORE the setters, and only inside the cityId != null branch — an omitted cityId means
        // "locality not in this update" (and a lone districtId was rejected above), so an omitted
        // field can never fire it. With cityId present, districtId is written verbatim (null
        // clears it), so a null-vs-set district difference IS a real change and must count.
        boolean localityChanged = false;
        // Address-change gate: computed here, BEFORE any setter, from the same per-field PATCH
        // semantics the salon's own writes use (see addressChanges). It drives the affiliated
        // masters' detail sweep (their DTO embeds street/buildingNo/locationNote as well as the
        // locality) for ANY salon, and — for the primary salon only — the owner-row sync.
        boolean addressChanged = addressChanges(salon, request);
        boolean ownerAddressChanged = salon.isPrimary() && addressChanged;
        if (request.cityId() != null) {
            localityWriteValidator.validateProviderLocality(request.toLocalityInput());
            localityChanged = !Objects.equals(request.cityId(), salon.getCityId())
                    || !Objects.equals(request.districtId(), salon.getDistrictId());
            salon.setCityId(request.cityId());
            salon.setDistrictId(request.districtId());
            writtenSettlement = writeSettlementLabels(salon, request.cityId());
            settlementResolved = true;
        }
        if (addressChanged) {
            evictAffiliatedMasterDetailCachesAfterCommit(salonId);
        }

        if (request.name() != null) {
            salon.setName(request.name());
        }
        if (request.description() != null) {
            salon.setDescription(request.description());
        }
        // street/buildingNo are @NotBlank on UpdateSalonRequest, so they can never be
        // absent from a validated request — the locationNote bug below is unreachable here,
        // no null-guard needed.
        salon.setStreet(request.street());
        salon.setBuildingNo(request.buildingNo());
        // locationNote is OPTIONAL on the DTO: null means "not included in this PATCH,
        // leave unchanged" (mirrors the cityId contract above), while "" is the explicit
        // clear signal — see UpdateSalonRequest#locationNote javadoc. An unconditional
        // write here previously destroyed a saved note on any PATCH that omitted it
        // (e.g. a name-only edit, or an address edit that only touched street/building).
        if (request.locationNote() != null) {
            salon.setLocationNote(request.locationNote());
        }
        if (ownerAddressChanged) {
            syncOwnerAddressFromPrimarySalon(salon, request, writtenSettlement);
        }
        if (request.phone() != null) {
            salon.setPhone(request.phone());
        }
        if (request.instagramUrl() != null) {
            salon.setInstagramUrl(normalizeInstagram(request.instagramUrl()));
        }

        // `salon` was loaded via findById in THIS @Transactional, so it is a managed entity —
        // Hibernate dirty-checking flushes the setter mutations on commit. The explicit save()
        // was a redundant no-op write (PERF-LOW); save() returned the same managed instance, so
        // mapping the in-memory `salon` is equivalent. The findById load is retained (existence).
        SalonResponse result = SalonResponse.from(
                salon, resolveOblastId(salon.getCityId()),
                // A flag, not a null check: an unresolvable id legitimately yields null and must
                // not trigger a second lookup of the same id.
                settlementResolved ? writtenSettlement : resolveSettlement(salon.getCityId()));

        // Evict after commit so a concurrent reader cannot repopulate stale data within the
        // commit window. Replaces the @CacheEvict annotations that fired pre-commit (PERF-MEDIUM-2).
        //
        // Keyed on the SALON'S OWNER, never on `actorId` — see ownerIdOf. This gate
        // (@authz.canManageSalon) admits the assigned SALON_ADMIN as well as the owner, so
        // `actorId` was the wrong cache key on every admin PATCH (Phase 283).
        evictOwnerSalonsCacheAfterCommit(ownerIdOf(salon));
        evictSalonDetailCacheAfterCommit(salonId);
        // A city OR district change moves the salon between discovery filter buckets and changes
        // its cityLabel/districtLabel — and every salon master's too, since master discovery
        // locates a salon master by the salon's locality (SearchService.DISCOVERY_CITY_EXPR / DISCOVERY_DISTRICT_EXPR).
        // Registered LAST, after the per-key evictions. An unchanged or omitted locality touches no
        // discovery cache.
        if (localityChanged) {
            evictSearchCachesAfterCommit(SEARCH_CACHES_ON_LOCALITY_CHANGE);
        }

        return result;
    }

    // ── Phase 343 — salon logo / cover (SALON_OWNER only) ──────────────────────────────────────
    // MediaService orchestrates the upload (storage gate, sniff, R2 upload outside any transaction,
    // after-commit purge, discard-unless-committed); these three methods are its salon-side steps.
    // They live here so the write reuses this class's cache-eviction helpers (D9) and response
    // mapping instead of a parallel copy in the media package.

    /**
     * Read-gate before the R2 upload (Phase 343 D5 step 3), ONE query: ownership first (403 — the
     * service-layer twin of the controller's OWNER-only gate, so a {@code SALON_ADMIN} never reaches R2 even
     * from a non-HTTP caller), then the salon must be active (404). Same 403-then-404 order as
     * {@link #lockOwnedActiveSalon}.
     */
    @Transactional(readOnly = true)
    public void requireOwnedActiveSalon(UUID actorId, UUID salonId) {
        boolean active = salonRepository.findIsActiveByIdAndOwnerId(salonId, actorId)
                .orElseThrow(() -> new ForbiddenException(ACCESS_DENIED));
        if (!active) {
            throw new NotFoundException("Salon not found: " + salonId);
        }
    }

    /**
     * Locked write of a logo/cover replace (D5 step 5). MUST run inside the caller's write transaction
     * ({@code MANDATORY}) — the row lock, the pointer write and the after-commit evictions all belong to it.
     * Re-checks active + ownership under the lock (a deactivate or ownership change committed since the
     * read-gate), writes the new pointers and returns the response plus the superseded pointer.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public SalonImageWrite replaceSalonImageLocked(
            UUID actorId, UUID salonId, SalonImageSlot slot, String newUrl, String newKey) {
        List<MasterCacheKeys> masterKeys = masterRepository.findCacheKeysBySalonId(salonId);
        Salon salon = lockOwnedActiveSalon(actorId, salonId);
        SalonImagePointer superseded = salon.replaceImage(slot, newUrl, newKey);
        writeImagePointers(salonId, slot, newUrl, newKey);
        evictSalonImageCachesAfterCommit(salon, slot, masterKeys);
        SalonResponse body = SalonResponse.from(
                salon, resolveOblastId(salon.getCityId()), resolveSettlement(salon.getCityId()));
        return new SalonImageWrite(body, superseded);
    }

    /**
     * Locked clear of a logo/cover (D7). {@code MANDATORY} like {@link #replaceSalonImageLocked}. An empty
     * slot is a no-op (no write, no eviction) and returns {@link SalonImagePointer#EMPTY}; otherwise both
     * pointers are nulled and the cleared pair is returned for the after-commit purge.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public SalonImagePointer clearSalonImageLocked(UUID actorId, UUID salonId, SalonImageSlot slot) {
        List<MasterCacheKeys> masterKeys = masterRepository.findCacheKeysBySalonId(salonId);
        Salon salon = lockOwnedActiveSalon(actorId, salonId);
        if (salon.imagePointer(slot).isEmpty()) {
            return SalonImagePointer.EMPTY;
        }
        SalonImagePointer cleared = salon.replaceImage(slot, null, null);
        writeImagePointers(salonId, slot, null, null);
        evictSalonImageCachesAfterCommit(salon, slot, masterKeys);
        return cleared;
    }

    /** Result of {@link #replaceSalonImageLocked}: the response body and the pointer it superseded. */
    public record SalonImageWrite(SalonResponse body, SalonImagePointer superseded) {}

    /**
     * Row-locks the salon ({@code FOR NO KEY UPDATE}, 3s {@code lock_timeout} → 409) and re-proves, under the
     * lock, what the read-gate proved before the R2 upload — in the read-gate's order: ownership (403, compared
     * in memory against the locked row's {@code owner_id}: no extra query) then active (404). A missing row is
     * "not the owner", exactly as in {@link #requireOwnedActiveSalon}.
     */
    private Salon lockOwnedActiveSalon(UUID actorId, UUID salonId) {
        Salon salon = salonRepository.findByIdForUpdate(salonId)
                .filter(locked -> ownerIdOf(locked).equals(actorId))
                .orElseThrow(() -> new ForbiddenException(ACCESS_DENIED));
        if (!salon.isActive()) {
            throw new NotFoundException("Salon not found: " + salonId);
        }
        return salon;
    }

    private void writeImagePointers(UUID salonId, SalonImageSlot slot, String url, String key) {
        switch (slot) {
            case LOGO -> salonRepository.writeLogoPointers(salonId, url, key);
            case COVER -> salonRepository.writeCoverPointers(salonId, url, key);
        }
    }

    /**
     * After-commit evictions for a logo/cover change (D9) — the same per-key helpers {@link #updateSalon}
     * uses, plus every other cache that renders the image: {@code ownerSalons} ({@code SalonResponse}),
     * {@code salon-detail} ({@code PublicSalonResponse}: logo AND cover), the affiliated masters'
     * {@code master-detail}/{@code master-detail-by-user} (their DTO embeds that {@code PublicSalonResponse}),
     * and — LOGO only — the salon discovery caches (search rows carry {@code avatar_url}, never the cover).
     * Favourites read the logo live (uncached), so they need nothing. {@code masterKeys} is read by the caller
     * BEFORE the row lock, so the lock is held for no extra round trip. Discovery is evicted per salon
     * ({@link #evictSalonSearchPagesAfterCommit}), never a blanket {@code clear()}.
     */
    private void evictSalonImageCachesAfterCommit(
            Salon salon, SalonImageSlot slot, List<MasterCacheKeys> masterKeys) {
        evictOwnerSalonsCacheAfterCommit(ownerIdOf(salon));
        evictSalonDetailCacheAfterCommit(salon.getId());
        evictMasterDetailCachesAfterCommit(masterKeys);
        if (slot == SalonImageSlot.LOGO) {
            evictSalonSearchPagesAfterCommit(salon.getId());
        }
    }

    /**
     * Plain (uncached) entity fetch — the graph query behind {@link #getPublicSalon(UUID)} and
     * a reusable load point for any future internal caller that needs the raw {@link Salon}
     * entity with its owner association initialised.
     *
     * <p><b>Deliberately NOT {@code @Cacheable} (Phase 240 CRITICAL fix).</b> It previously
     * carried {@code @Cacheable(value = "salon-detail", ...)}, but its only production caller was
     * {@link #getPublicSalon(UUID)} calling it as a plain in-class {@code this.getSalonEntity(...)}
     * — a Spring self-invocation. {@code CacheConfig} wires proxy-based {@code @EnableCaching}
     * (no AspectJ mode, see {@code CacheConfig:54}), so a self-invoked call never crosses the
     * CGLIB proxy and the cache annotation was silently inert on the one path that mattered:
     * {@code GET /salons/{salonId}} ran {@code findByIdAndIsActiveTrueWithOwner} on EVERY request,
     * and the {@code sync = true} thundering-herd guard never engaged. It stayed green because
     * {@code SalonServiceCacheTest}/{@code ReviewCacheEvictionIT} called this method directly
     * through the injected (proxied) bean reference — exactly the one call shape that still
     * worked, and exactly the shape production traffic never takes.
     *
     * <p>Fix: the {@code @Cacheable} boundary moved to {@link #getPublicSalon(UUID)} itself (see
     * its Javadoc) rather than (a) pushing DTO assembly into {@code SalonController} — every
     * controller in this codebase stays a thin HTTP-only shim with zero {@code Response.from(...)}
     * calls, and moving it here would be the first exception — or (c) self-injecting a {@code @Lazy}
     * proxy of this same bean — no self-injection precedent exists anywhere in this codebase, and
     * it was unnecessary once caching could just live on the method that is actually called
     * externally. Eviction is untouched: {@link #evictSalonDetailCacheAfterCommit(UUID)},
     * {@code ReviewEventListener}, and {@code SalonStaffRatingListener} all evict the
     * {@code "salon-detail"} cache by name + {@code salonId} key, agnostic of whether the cached
     * value is a {@link Salon} entity or a {@link PublicSalonResponse} DTO.
     */
    @Transactional(readOnly = true)
    public Salon getSalonEntity(UUID salonId) {
        return salonRepository.findByIdAndIsActiveTrueWithOwner(salonId)
                .orElseThrow(() -> new NotFoundException("Salon not found: " + salonId));
    }

    /**
     * Builds the unauthenticated public view of a salon for {@code GET /salons/{salonId}} — the
     * highest-traffic {@code permitAll} endpoint in this set.
     *
     * <p>DTO assembly is kept in the service (not the controller) precisely because it needs a
     * second collaborator call ({@link #resolveOblastId}) beyond the entity fetch — mirrors
     * {@link #createSalon}/{@link #updateSalon}, which likewise resolve {@code oblastId} before
     * handing back the response. Single-row: this endpoint returns exactly one salon, so the
     * per-row {@link #resolveOblastId(UUID)} is correct here — {@link #getOwnerSalons} is the
     * only caller that needs the batch {@link SettlementDisplayNameResolver#resolveAll} sibling.
     *
     * <p>{@code @Cacheable} lives HERE, not on {@link #getSalonEntity(UUID)} (Phase 240 CRITICAL
     * fix — see that method's Javadoc for the self-invocation bug this replaces). This is the
     * method the controller actually calls through the Spring proxy, so caching the whole DTO here
     * — rather than the entity one level down — needs no self-injection and introduces no new
     * pattern: it is just an ordinary {@code @Cacheable} on the method an external caller invokes.
     * {@code sync = true} (unchanged from the prior placement) collapses the thundering herd on a
     * popular salon when {@code ReviewEventListener#onReviewCreated} evicts this entry by key
     * (Anti-Bug §F-7); {@code unless}/{@code condition} are absent, which {@code sync = true}
     * requires.
     */
    @Transactional(readOnly = true)
    @Cacheable(value = "salon-detail", key = "#salonId", sync = true)
    public PublicSalonResponse getPublicSalon(UUID salonId) {
        Salon salon = getSalonEntity(salonId);
        return PublicSalonResponse.from(
                salon, resolveOblastId(salon.getCityId()), resolveSettlement(salon.getCityId()));
    }

    @Transactional
    public InviteResponse inviteMaster(UUID actorId, UUID salonId, String phone, Role role) {
        // Ownership already enforced by @PreAuthorize("... @authz.canManageSalon(...)") on
        // the controller — no redundant DB round-trip needed here.
        salonRepository.findById(salonId)
                .orElseThrow(() -> new NotFoundException("Salon not found: " + salonId));

        var inviteRequest = new InviteRequest(phone, salonId, role);
        return inviteService.sendInvite(inviteRequest, actorId);
    }

    /**
     * Public salon roster for {@code GET /salons/{salonId}/masters}. Delegates to
     * {@link MasterService#getMastersByPage} — the ONE bookability-gated roster implementation (and
     * its sort whitelist), shared with {@code GET /masters/by-salon/{salonId}} so the two public
     * endpoints cannot drift. Only client-visible masters (≥1 active service AND working hours
     * within the booking horizon (730 days by default) — the cheap rule search applies) are listed; the management roster
     * {@link #getSalonStaff} stays deliberately unfiltered.
     */
    @Transactional(readOnly = true)
    public Page<MasterSummaryResponse> getMastersBySalon(UUID salonId, Pageable pageable) {
        return masterService.getMastersByPage(salonId, pageable);
    }

    /**
     * Management-scoped staff roster for {@code GET /{salonId}/staff} (Phase 21.5) — masters
     * (any type bound to the salon) AND {@code SALON_ADMIN}s in one read, so the mobile Персонал
     * tab and staff-detail screen never need two round trips or two response shapes.
     *
     * <p>REUSE, not a parallel read path: masters are sourced via the SAME
     * {@link MasterRepository#findBySalonIdAndIsActiveTrueWithUser} query the public roster
     * ({@link #getMastersBySalon}) narrows by bookability — this management roster is deliberately
     * NOT bookability-gated (called with {@link Pageable#unpaged()} — a salon's
     * staff roster is bounded by the salon's actual headcount, never the unbounded-collection
     * concern §E-3 guards against; this is the same reasoning that already lets
     * {@link #listSalonInvites} returns a capped {@code List} for one salon). Admins are
     * sourced via {@link UserRepository#findBySalonIdAndRoleAndIsActiveTrue}. {@code serviceCount} per master
     * comes from {@link MasterServiceRepository#countActiveByMasterIdIn} — one batch
     * {@code GROUP BY} query for the whole roster, never a per-master count (Anti-Bug §E-3).
     */
    @Transactional(readOnly = true)
    public List<SalonStaffMemberResponse> getSalonStaff(UUID salonId) {
        List<Master> masters = masterRepository
                .findBySalonIdAndIsActiveTrueWithUser(salonId, Pageable.unpaged())
                .getContent();

        Map<UUID, Long> serviceCountByMasterId = resolveServiceCounts(masters);

        List<SalonStaffMemberResponse> staff = masters.stream()
                .map(master -> SalonStaffMemberResponse.fromMaster(
                        master, serviceCountByMasterId.getOrDefault(master.getId(), 0L)))
                .collect(Collectors.toCollection(ArrayList::new));

        userRepository.findBySalonIdAndRoleAndIsActiveTrue(salonId, Role.SALON_ADMIN).stream()
                .map(SalonStaffMemberResponse::fromAdmin)
                .forEach(staff::add);

        return staff;
    }

    /**
     * Batch-resolves {@link #getSalonStaff}'s per-master {@code serviceCount} in ONE query
     * (Anti-Bug §E-3) — never a per-master {@code COUNT} call inside the mapping loop above.
     */
    private Map<UUID, Long> resolveServiceCounts(List<Master> masters) {
        if (masters.isEmpty()) {
            return Map.of();
        }
        List<UUID> masterIds = masters.stream().map(Master::getId).toList();
        return masterServiceRepository.countActiveByMasterIdIn(masterIds).stream()
                .collect(Collectors.toMap(
                        MasterServiceCountProjection::getMasterId,
                        MasterServiceCountProjection::getServiceCount));
    }

    /**
     * Widest date range {@code getSalonMastersEffectiveSchedule} will resolve, expressed — like every
     * other span bound in this codebase — as days BETWEEN two inclusive endpoints. 61 between means 62
     * inclusive days, i.e. two months of board scrolling in one read.
     *
     * <p><b>Why this is tighter than the 366-day default, and why phase 319's sibling needs no cap at
     * all.</b> {@code GET /bookings/salon/{salonId}} has no per-date loop — it is one indexed scan with
     * {@code LIMIT} pushdown, which is exactly the architect's 2026-09-16 ruling that a span cap there
     * "guards loops, not scans". This endpoint is the counter-example that ruling implies: its cost is a
     * PRODUCT, {@code |roster| × |days|} folded {@code EffectiveDayResponse} objects, every one of them
     * materialised into the response body. A 30-master salon over 366 days is ~11 000 day objects
     * serialised per request. 62 days is generous for a board whose day rail shows one day at a time and
     * whose widest realistic prefetch is the visible month plus its neighbours.
     */
    private static final long MAX_ROSTER_SCHEDULE_SPAN_DAYS = 61L;

    /**
     * Phase 321 — {@code GET /salons/{salonId}/masters/effective-schedule}: every ACTIVE roster
     * master's effective availability over {@code [from, to]} (inclusive, Europe/Kyiv civil days), in
     * ONE read. Backs the mobile salon «Записи» board, whose shared timeline must span the UNION of
     * every master's working hours and which greys out the masters who are off.
     *
     * <p><b>Why an endpoint exists at all.</b> The alternative is the mobile client calling the
     * per-master {@code GET /masters/{masterId}/effective-schedule} once per roster member — precisely
     * the N-request fan-out {@code backend-perf} keeps flagging, and additionally wrong on the screen:
     * N replies land at N different moments, so the union-derived timeline reflows as they arrive.
     *
     * <p><b>Cost: {@code 3 + ceil(S/50) + ceil(O/50)} statements — three fixed, two CHUNKED, none
     * per-master.</b> An earlier revision of this javadoc claimed "1 roster query + 2 schedule queries,
     * flat in roster size". That was false, and it is spelled out here because a false cost claim in
     * load-bearing javadoc is how the next reader justifies the next regression:
     * <ul>
     *   <li><b>3 fixed</b> — the roster query ({@code masters}, via
     *       {@link MasterRepository#findIdsBySalonIdAndIsActiveTrue}: an id-only projection over the
     *       same active-roster predicate {@link #getSalonStaff} reads
     *       through the graph finder. One statement, and — since the roster id-projection fix
     *       (backend-perf 2026-09-20) — no roster
     *       {@code Master}/{@code User} entities in the persistence context for a list of ids),
     *       plus the two {@code IN (:masterIds)} loads
     *       {@link MasterScheduleService#resolveEffectiveRangeBatch} issues for every master's
     *       templates and overrides at once ({@code weekly_schedules}, {@code schedule_exceptions} —
     *       Phase 315 D1/D4). Nothing here loops a query.</li>
     *   <li><b>{@code ceil(S/50)}</b> — Hibernate's lazy batch-fetch of
     *       {@code WeeklySchedule.discreteTimes} ({@code working_interval_times}), S = weekly-schedule
     *       rows loaded. {@code default_batch_fetch_size: 50} chunks it, so it is {@code ceil(S/50)},
     *       never S.</li>
     *   <li><b>{@code ceil(O/50)}</b> — the SAME chunking of {@code ScheduleException.discreteTimes}
     *       ({@code schedule_exception_times}), O = non-{@code DAY_OFF} override rows INSIDE the
     *       window. {@code ScheduleMapper#toOverrideDiscreteTimes} touches that lazy set for every
     *       such override, so this term scales with the salon's override density, not with its
     *       headcount — the dimension the old "flat in roster size" wording silently denied.</li>
     * </ul>
     * Measured by SQL capture in {@code SalonMasterEffectiveScheduleIT} at N = 60 over the full 62-day
     * span, deliberately across the chunk boundary (a count taken below 50 is flat for the wrong reason
     * and proves nothing): 9 statements at one override per master, 19 at ten — the entire growth being
     * {@code schedule_exception_times} going 2 → 12. Both dimensions have their own differential case
     * (10 pins S, 11 pins O); neither asserts a magic total. Two further statements precede all of
     * these on every request — the {@code salons} + {@code users} pair {@code canManageSalon} issues at
     * the gate — which is why the measured totals are 9/19 rather than 7/17.
     *
     * <p>A third chunked term, {@code ceil(S/50)} over {@code weekly_schedule_day_windows}, is absent
     * ONLY because this path uses the window-free resolver; switching it to
     * {@code resolveEffectiveRangeForDisplay} would add it (and break the board — see
     * {@code SalonMasterEffectiveScheduleIT} case 12).
     *
     * <p><b>Unbounded {@code List} return is deliberate and bounded in fact</b> (Anti-Bug §E-3): the
     * result is one entry per master of ONE salon — the salon's own headcount — exactly the reasoning
     * that already lets {@link #getSalonStaff} and {@link #listSalonInvites} return capped {@code
     * List}s for one salon. The unbounded dimension that DOES need a ceiling is the date range, capped
     * at {@link #MAX_ROSTER_SCHEDULE_SPAN_DAYS} + 1 days below.
     *
     * <p><b>ROSTER-COMPLETENESS IS LOAD-BEARING — never optimise the all-{@code NO_SCHEDULE} masters
     * away.</b> Every active roster master gets an entry even when every one of their days is {@link
     * com.beautica.master.dto.EffectiveDaySource#NO_SCHEDULE}. That is what lets the board tell three
     * states apart that must never collapse into two:
     * <ul>
     *   <li>master id <b>absent</b> from the response — unknown / still loading, rendered as today;</li>
     *   <li>{@code OVERRIDE_DAY_OFF} — greyed column, «Вихідний»;</li>
     *   <li>{@code NO_SCHEDULE} — greyed column, «Графік не задано».</li>
     * </ul>
     * Dropping a master with no schedule rows would make "off today" indistinguishable from "not
     * loaded", and a slow fetch would render as a wall of grey instead of a wall of empty columns.
     * Pinned directly by {@code SalonMasterEffectiveScheduleIT}. The guarantee is inherited, not
     * re-implemented: {@code resolveEffectiveRangeBatch} iterates the REQUESTED ids rather than the
     * keys its queries returned (Phase 315 D3), so a master with zero rows still receives a full
     * {@code days.size()}-entry list. The {@link Objects#requireNonNull} below makes that inherited
     * contract fail LOUDLY here rather than silently emitting a shortened roster, because the failure
     * mode this method is guarding against is precisely a missing entry.
     *
     * <p><b>Authorization lives ENTIRELY at the controller boundary</b> — {@code
     * hasAnyRole('SALON_OWNER','SALON_ADMIN') and @authz.canManageSalon(authentication, #salonId)},
     * the identical expression {@link #getSalonStaff} carries and the one phase 319's {@code
     * booked-days} carries (Anti-Bug §D — one layer, not two). No {@code actorUserId} parameter: the
     * scope IS the already-authorized {@code salonId}, so a principal-derived argument would be an
     * unused input that merely looked like a second check. The role gate alone is not sufficient — it
     * would admit any owner for ANY salon id, and a salon's roster schedule is its staffing plan.
     *
     * <p><b>Range guards run BEFORE the roster query, on purpose.</b> An empty roster returns early,
     * so validating afterwards would let a salon with no masters accept a 10-year range with a 200.
     * {@link ScheduleDateMath#assertExpandable} supplies the null / ordering / past-floor /
     * future-cap checks verbatim (the same guard the per-master endpoint applies), then the board's
     * own tighter span ceiling narrows it.
     *
     * <p>Not cached: schedule edits are frequent on this screen's own workflows and an un-evicted
     * board is a wrong board (Anti-Bug §F-1). A handful of chunked statements with no per-master
     * fan-out is not the cost that would justify a cache plus every write path that must evict it.
     */
    @Transactional(readOnly = true)
    public List<SalonMasterEffectiveScheduleResponse> getSalonMastersEffectiveSchedule(
            UUID salonId, LocalDate from, LocalDate to) {
        scheduleDateMath.assertExpandable(from, to);
        scheduleDateMath.assertSpanWithinMax(from, to, MAX_ROSTER_SCHEDULE_SPAN_DAYS);

        // The roster id-projection finding, backend-perf 2026-09-20: an id PROJECTION, not the
        // graph finder. This used to
        // call findBySalonIdAndIsActiveTrueWithUser(salonId, Pageable.unpaged()) and immediately
        // .map(Master::getId) — hydrating every roster Master AND its JOIN FETCHed User into the
        // persistence context, per request, to produce a list of UUIDs it then used for nothing
        // else. Same single statement; the saving is row width, entity instantiation and the
        // dirty-checking snapshot, on a read-only path that reads no non-id field.
        List<UUID> masterIds = masterRepository.findIdsBySalonIdAndIsActiveTrue(salonId);
        if (masterIds.isEmpty()) {
            return List.of();
        }

        Map<UUID, List<EffectiveDayResponse>> daysByMaster =
                masterScheduleService.resolveEffectiveRangeBatch(masterIds, from, to);

        return masterIds.stream()
                .map(masterId -> new SalonMasterEffectiveScheduleResponse(
                        masterId,
                        Objects.requireNonNull(daysByMaster.get(masterId),
                                "resolveEffectiveRangeBatch dropped a requested master; its D3"
                                        + " absent-is-not-empty contract is what this board's"
                                        + " three-state rendering depends on")))
                .toList();
    }

    @Transactional(readOnly = true)
    @Cacheable(value = "ownerSalons", key = "#ownerId")
    public List<SalonResponse> getOwnerSalons(UUID ownerId) {
        return toSalonResponses(salonRepository.findAllByOwnerIdAndIsActiveTrue(ownerId));
    }

    /**
     * Active salons sharing {@code salonId}'s owner, <b>excluding {@code salonId} itself</b>
     * (Phase 21.3b — {@code GET /salons/{salonId}/sibling-salons}). Backs the mobile
     * "rotate an admin to another salon" destination picker (mobile Phase 21.6): without it the
     * client has no way to enumerate the legal destinations of
     * {@code PATCH /salons/{salonId}/admins/{userId}/salon} — {@code GET /salons/mine} is
     * {@code SALON_OWNER}-only (403 for the admin who may legitimately perform the rotation) and
     * is scoped to the <em>caller's</em> portfolio, not to a particular salon's owner.
     *
     * <p><b>Self is EXCLUDED, by design.</b> The picker chooses a rotation <em>destination</em>,
     * and {@link #rotateAdmin} rejects {@code destinationSalonId.equals(salonId)} with a 400
     * ("Already assigned to this salon"). Returning the source salon would render an option that
     * is guaranteed to fail. The exclusion lives in the query predicate
     * ({@link SalonRepository#findActiveSiblingsBySalonId}), not in a caller-side filter,
     * so it cannot be skipped by a future second caller.
     *
     * <p><b>Authorization is the controller's, not this method's.</b> The identical
     * {@code hasAnyRole('SALON_OWNER','SALON_ADMIN') and canManageSalon(authentication, #salonId)}
     * {@code @PreAuthorize} gate that guards
     * {@code GET /{salonId}/staff} is reused verbatim, so a denied caller never reaches here
     * (§E-4 — this method is deliberately unscoped and must never be called from an ungated path).
     * That gate places the caller inside exactly the trust boundary {@link #rotateAdmin} already
     * operates in: an actor able to move an admin into a sibling salon can already learn that
     * salon's identity by attempting the mutation.
     *
     * <p><b>The read is coupled to self-rotation staying legal.</b> The paragraph above justifies
     * the disclosure by "the caller could learn this by attempting the mutation" — and for the
     * {@code SALON_ADMIN} half of the gate that argument rests on ONE specific shipped behaviour:
     * {@link #rotateAdmin} has <b>no self-guard</b>, unlike its sibling {@link #removeAdmin} (which
     * bans {@code actorId.equals(userId)} outright), so an admin may move their <em>own</em>
     * assignment into a sibling salon. That is intentional and pinned by
     * {@code SalonAdminRotationIntegrationTest#should_return200_when_adminRotatesOwnSalonToAnotherSalonOfSameOwner};
     * it is also the invariant {@code ActorSalonAssignmentMemo} (see its class Javadoc, "No
     * authorization decision is taken after the value could change within a request") documents.
     * <b>If self-rotation is ever restricted</b> — a self-guard added to {@code rotateAdmin}, or
     * the admin arm dropped from its {@code @PreAuthorize} — this endpoint stops being a view onto
     * something the caller could already reach and becomes a real portfolio-enumeration leak for an
     * admin assigned to a single salon. Revisit the admin arm of this endpoint's gate in the same
     * change; nothing else points at that dependency.
     *
     * <p><b>Deliberately NOT {@code @Cacheable}</b>, unlike {@link #getOwnerSalons}. Its natural key
     * is {@code salonId}, but the result changes on a write to <em>any</em> sibling
     * (create/update/deactivate), so a correct {@code @CacheEvict} would have to fan out across the
     * whole portfolio on every salon write (§F-1). One index-served query per picker open is
     * cheaper than that eviction surface.
     *
     * <p><b>Nor is it served off the {@code ownerSalons} cache</b> (re-assessed and rejected a
     * second time, Phase 283). {@link #getOwnerSalons}'s cached value IS a strict superset of this
     * result, and resolving the owner from {@code salonId} is sound for the admin caller too (the
     * owner is a column on the salon row the caller has already been authorized against).
     *
     * <p>Staleness — the original objection — is no longer the blocker. It used to be:
     * {@link #updateSalon} evicted {@code ownerSalons} under the <b>actor's</b> id, and the actor
     * may be a {@code SALON_ADMIN} whose id is not the cache key, so an admin renaming a salon left
     * the owner's entry stale for the full 5-minute TTL. Phase 283 fixed that at the source — every
     * {@code salons} write in this class now evicts under {@code ownerIdOf(salon)} — and those three
     * methods ({@link #createSalon}, {@link #updateSalon}, {@link #deactivateSalon}) are the ONLY
     * writers of the table: no {@code delete} path exists, and no other service holds a
     * {@code Salon} setter call. Every field {@code SiblingSalonOption} carries
     * ({@code name}/{@code street}/{@code buildingNo}) plus row membership ({@code isActive}) is
     * therefore fully covered. {@code avatarUrl} is the one field written elsewhere — by this
     * class's logo replace/clear path ({@code Salon#replaceImage}), which evicts through
     * {@code evictSalonImageCachesAfterCommit}; a cache-backed rewrite must confirm that eviction
     * covers {@code ownerSalons} before relying on it.
     *
     * <p><b>What blocks it now is that it is not actually cheaper for THIS endpoint's caller.</b>
     * The reuse shape is "resolve owner ({@link SalonRepository#findOwnerIdById}), then read the
     * cached portfolio" — one statement on a cache HIT, three on a MISS
     * ({@code findOwnerIdById} + {@code findAllByOwnerIdAndIsActiveTrue} + the batch oblast
     * resolution inside {@link #toSalonResponses}). Today's shape is unconditionally ONE statement.
     * The hit rate decides it, and it is structurally poor here: {@code ownerSalons} is populated
     * almost exclusively by {@code GET /salons/mine}, which is {@code SALON_OWNER}-only — while the
     * caller this picker exists for is the {@code SALON_ADMIN} (see the gate paragraph above), for
     * whom the owner's entry is cold unless that owner happened to open their own hub inside the
     * last 5 minutes. So the primary caller would trade one query for three. It would also move the
     * {@code s.id <> :salonId} exclusion out of the query predicate into a caller-side filter — the
     * exact coupling {@link SalonRepository#findActiveSiblingsBySalonId} and
     * {@code SalonSiblingRotationParityIT} exist to keep tight — and require an {@code @Lazy self}
     * reference to cross the caching proxy, the self-invocation hazard that already produced one
     * CRITICAL cache bug on this class (see {@link #getSalonEntity}).
     */
    @Transactional(readOnly = true)
    public List<SiblingSalonOption> getSiblingSalons(UUID salonId) {
        // No mapping step: the repository query is a JPQL constructor projection that builds
        // SiblingSalonOption in the database round trip itself (Perf LOW-B), so there is no Salon
        // entity here to map from — and therefore no association a future edit could dereference.
        return salonRepository.findActiveSiblingsBySalonId(salonId);
    }

    /**
     * {@code Salon -> SalonResponse} mapping for {@link #getOwnerSalons} ({@code GET /salons/mine}).
     *
     * <p>Batch-resolves {@code oblastId} AND the settlement label parts for the whole list in ONE
     * query ({@link SettlementDisplayNameResolver#resolveAll}) rather than one lookup per salon
     * (§E — never a per-element repository call in a loop), and rather than two batches (an
     * oblast-only one and a label one) joining the same ids twice.
     *
     * <p>Kept as a named method rather than inlined back into its single caller: it also documents
     * the batch-vs-per-row contract in one place. {@link #getSiblingSalons} no longer routes
     * through it — its response narrowed to {@link SiblingSalonOption}, which carries no
     * {@code oblastId}, so that path now issues NO oblast query at all (one statement per picker
     * open instead of two).
     */
    private List<SalonResponse> toSalonResponses(List<Salon> salons) {
        Set<UUID> cityIds = salons.stream()
                .map(Salon::getCityId)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
        // ONE join resolves both the oblastId and the settlement label parts for every distinct
        // city — never a per-salon resolve() (§E), and no second oblast-only batch over the same ids.
        Map<UUID, KeyedSettlementDisplayNames> settlementByCityId =
                settlementDisplayNameResolver.resolveAll(cityIds);

        return salons.stream()
                .map(salon -> {
                    KeyedSettlementDisplayNames row = settlementByCityId.get(salon.getCityId());
                    return row == null
                            ? SalonResponse.from(salon, null, null)
                            : SalonResponse.from(salon, row.oblastId(), row.names());
                })
                .toList();
    }

    /**
     * Deactivates a salon and destroys its staff, catalogue, favourites and imagery (Phase 290,
     * reversed by Phase 295; catalogue/favourites/media closed by Phase 268). Beyond the
     * {@code salons} row itself this performs four cascades, in this order and no other:
     * <ol>
     *   <li>every future {@code CONFIRMED} booking at the salon is declined and the affected
     *       clients are notified, one {@code SALON_CLOSED} notice per visit — see
     *       {@link com.beautica.booking.service.BookingService
     *       #declineFutureConfirmedBookingsForSalonClosure} (Phase 269/293, D1-D12);</li>
     *   <li>the salon's own staff accounts are HARD-DELETED — see
     *       {@link #deleteSalonStaff(UUID, UUID)} for the full scope, including why the ordering
     *       between the two is load-bearing (Phase 295 D6);</li>
     *   <li>the salon's own {@code service_definitions} catalogue is deactivated (never deleted —
     *       historical bookings and {@code master_service_assignments} still reference these rows)
     *       and every client's {@code favorites} row pointing at this salon is hard-deleted (Phase
     *       268 D1/D5) — both pure DB work, inside this same transaction;</li>
     *   <li>AFTER commit, the salon's R2 imagery (portfolio photos, avatar, cover) is permanently
     *       swept and the two image-URL columns are nulled — see
     *       {@link #purgeSalonMediaAfterCommit(UUID, SalonImagePointer, SalonImagePointer, List)} for why this step runs
     *       outside the transaction (Phase 268 D2-D4/D8).</li>
     * </ol>
     * The salon row itself is only deactivated, never deleted: {@code reviews.salon_id} is
     * {@code NOT NULL … NO ACTION} (V41:3) and the 2026-09-04 reversal named <i>staff</i>.
     *
     * <p><b>The only remover of SALON portfolio rows (Phase 363 D5).</b> This method reads the
     * salon's {@code media_files} rows by {@code (SALON, salonId)} (see the local variable block
     * below {@code salon.setActive(false)}) and threads that pre-read list all the way into
     * {@link #purgeSalonMediaAfterCommit(UUID, SalonImagePointer, SalonImagePointer, List)}.
     *
     * @throws NotFoundException             if {@code ownerId} does not resolve to a user, or if
     *                                        {@code salonId} does not resolve to a salon owned by
     *                                        {@code ownerId}
     * @throws ForbiddenException             if the caller is not a {@code SALON_OWNER}
     * @throws SalonDeletionBlockedException if Phase 289's salon-scoped staff-as-client safety
     *                                        audit finds a violation for this salon — the whole
     *                                        deletion aborts before any mutation runs
     */
    @Transactional(timeout = DEACTIVATE_SALON_TIMEOUT_SECONDS)
    public void deactivateSalon(UUID ownerId, UUID salonId) {
        // PESSIMISTIC_WRITE on the OWNER row, the same lock createSalon takes (lockOwnerForCreate).
        // SAL-04: the owner-master re-home below is a read-then-write over the owner's whole
        // portfolio (isOwnerMasterStranded + the active-salon pick). Two concurrent deletes of
        // salons A and B by the same owner would otherwise each read a pre-commit snapshot — one
        // re-homes the row onto the salon the other is deleting, leaving it ACTIVE on a deleted
        // salon and every later createSalon a 409. Taken FIRST, before any salon row is read, so
        // every delete/create of one owner serialises and each sees the previous one's commit.
        var caller = lockOwnerForCreate(ownerId)
                .orElseThrow(() -> new NotFoundException("User not found: " + ownerId));

        if (caller.getRole() != Role.SALON_OWNER) {
            throw new ForbiddenException("Only SALON_OWNER may deactivate a salon");
        }

        var salon = salonRepository.findByIdAndOwnerId(salonId, ownerId)
                .orElseThrow(() -> new NotFoundException("Salon not found or access denied"));

        // Idempotency guard (Phase 290, pulled forward from the future Phase 298 transaction
        // contract because double-scrubbing becomes POSSIBLE the moment this phase ships a
        // second mutation beyond the salon flag). A second DELETE on an already-inactive salon
        // must be a no-op: without this guard, every repeat call would re-run the staff cascade
        // below against already-deactivated masters/users — re-purging refresh/device tokens and
        // re-stamping tokensValidAfter for no behavioural change, plus a wasted audit query.
        if (!salon.isActive()) {
            return;
        }

        // Fail-closed precondition (Phase 290) — Phase 289's SALON-SCOPED audit only, never the
        // platform-wide sweep (StaffClientReferenceAuditRepository's class javadoc: the
        // platform-wide shape Seq Scans `bookings` and must never run on a request path). A
        // VIOLATIONS_FOUND outcome aborts the ENTIRE deletion before any mutation below runs.
        StaffClientReferenceAuditResult audit = staffClientReferenceAuditService.runAuditForSalon(salonId);
        if (audit.outcome() == AuditOutcome.VIOLATIONS_FOUND) {
            // Correlated, not independent (phase 289 finding): reviews/client_reviews FK back to
            // the same booking, so one bad row can trip more than one reference-type check for
            // the SAME staff member. Report distinct staff members implicated, not violation rows.
            long affectedStaffCount = audit.violations().stream()
                    .map(StaffClientReferenceViolation::userId)
                    .distinct()
                    .count();
            throw new SalonDeletionBlockedException((int) affectedStaffCount);
        }

        // `salon` was loaded via findByIdAndOwnerId in THIS @Transactional, so it is a managed
        // entity — Hibernate dirty-checking flushes the isActive mutation on commit. The explicit
        // save() was a redundant no-op write (PERF-LOW). The findByIdAndOwnerId load is retained:
        // it enforces existence + ownership scoping and cannot be dropped.
        salon.setActive(false);
        // Phase 379 D7 — deletion is final (no reactivation path), so the salon's shared link answers 410
        // «Посилання більше не дійсне» instead of 404. Same transaction; the page cache is evicted after
        // commit below (evictSalonDetailCacheAfterCommit → SalonBookingInfoCacheEvictor#evictSalon).
        deletedBookingSlugTombstoner.tombstoneSalon(salon.getId(), salon.getBookingSlug());

        // Phase 268 — capture the salon's image URLs and pre-read its media_files rows NOW, while
        // `salon` is still managed. Both are needed by the R2 sweep this method registers after commit
        // (purgeSalonMediaAfterCommit), which deletes exactly these (SALON, salonId) rows and their blobs —
        // the only path that removes salon photos (Phase 363 D5; staff disposal never touches SALON rows).
        // Phase 343 D8: the logo/cover pointers are read from the FOR UPDATE-locked row (lockImagePointers),
        // never from the unlocked `salon` snapshot above — a logo/cover upload that committed after that load
        // would otherwise have its new blob orphaned. The lock is then held until this deletion commits, so a
        // later upload re-checks is_active under the same lock and answers 404 (discarding its blob). An empty
        // result means no row to lock (findByIdAndOwnerId above already rules that out) — nothing to purge.
        var lockedImages = salonRepository.lockImagePointers(salonId);
        final SalonImagePointer logoAtDeletion = lockedImages
                .map(p -> new SalonImagePointer(p.getAvatarUrl(), p.getAvatarR2Key()))
                .orElse(SalonImagePointer.EMPTY);
        final SalonImagePointer coverAtDeletion = lockedImages
                .map(p -> new SalonImagePointer(p.getCoverImageUrl(), p.getCoverR2Key()))
                .orElse(SalonImagePointer.EMPTY);
        final List<MediaFileKey> salonMediaKeys =
                mediaRepository.findMediaKeysByEntityTypeAndEntityId(EntityType.SALON, salonId);

        // Phase 342 D6 — row-lock the salon's service catalogue (id order, single-row-lock-compatible with
        // the photo upload path) and read the uploaded-photo keys from the LOCKED rows, so a concurrent
        // upload cannot slip a new pointer in between the read and the clear below (orphaned blob).
        // LOCK ORDER (service_definitions BEFORE masters): ServiceCatalogService#deactivateServiceDefinition
        // locks the definition row and then bulk-UPDATEs masters (refreshMinEffectivePriceForAll). The staff
        // cascade below (deleteSalonStaff) deletes/detaches masters rows, so taking the definition locks
        // only AFTER it would be the opposite order and could deadlock against a concurrent service delete.
        // Hence the lock is taken here, before any masters write.
        List<ServicePhotoBlobPurger.ServicePhotoBlob> servicePhotoKeys = serviceRepository
                .lockAllByOwnerOrderById(OwnerType.SALON, salonId).stream()
                .filter(sd -> sd.getPhotoR2Key() != null)
                .map(sd -> new ServicePhotoBlobPurger.ServicePhotoBlob(sd.getId(), sd.getPhotoR2Key()))
                .toList();

        // Phase 269/293 — decline every future CONFIRMED booking at this salon and notify the
        // affected clients (one SALON_CLOSED entry per VISIT, D12). Runs inside THIS transaction,
        // after the idempotency guard and the fail-closed Phase 289 audit precondition above — a
        // second DELETE on an already-inactive salon never reaches this line, and neither does a
        // salon a VIOLATIONS_FOUND audit blocked.
        //
        // !! ORDERING (phase 295 D6) — THIS RUNS BEFORE deleteSalonStaff. !!
        // It was the other way round through phase 293, when the staff cascade only flipped
        // is_active. The rule is: the closure cascade reads the salon's bookings and their
        // masters, so it runs while those rows are still whole. Nothing here may depend on a
        // masters row that deleteSalonStaff may have just DELETED or DETACHED.
        //
        // Honest scope, measured 2026-09-04 (see SalonStaffHardDeleteIT case 11): reversing this
        // order is currently OBSERVATIONALLY BENIGN, because the SALON_CLOSED notice never reads
        // the master (it names the client and the visit's services) and phase 294 already made
        // every read path on this cascade detach-safe. D6's phase doc claims the notice would be
        // built "from a null master"; it would not. This ordering is therefore DEFENSIVE — the
        // direction that stays correct without depending on a whole subsystem remaining
        // detach-safe — not a bug fix. Keep it anyway; the cost is zero and the alternative
        // couples this method to that invariant forever.
        //
        // Phase 293's own contract is otherwise untouched by phase 295: same transition, same
        // one-notice-per-visit shape, same recipients.
        bookingService.declineFutureConfirmedBookingsForSalonClosure(ownerId, salonId);

        deleteSalonStaff(ownerId, salonId);

        // Phase 268 D1/D5 — close the two remaining polymorphic-reference tables that carry no FK
        // to `salons` and therefore never clean themselves up on any hard delete: the salon's own
        // service catalogue (deactivated, never deleted — historical bookings and
        // master_service_assignments still reference these rows, see D1) and every client's
        // favourite pointing at this salon (hard-deleted — D5, a favourite is a preference, not a
        // record of anything that happened). Both are pure DB work, no network, so they run INSIDE
        // this transaction and roll back with everything else on failure — unlike the R2 sweep
        // below, which is deliberately outside it (D8).
        // Phase 342 D6 — the catalogue was row-locked and its photo keys read ABOVE (before the decline /
        // staff cascade, for lock-order reasons). Null the pointers in THIS transaction (rolls back with it);
        // the blobs are deleted after commit via the shared purger (best-effort).
        serviceRepository.clearPhotosByOwner(OwnerType.SALON, salonId);
        serviceRepository.deactivateAllByOwner(OwnerType.SALON, salonId);
        favoriteRepository.deleteAllByTargetTypeAndTargetId(FavoriteTargetType.SALON, salonId);

        // Phase 624 D8 (SAL-56) — the salon's client notes die with it. The salons row is only deactivated, so the
        // client_notes.salon_id ON DELETE CASCADE never fires: delete them explicitly, in THIS transaction, AFTER the
        // booking cascade above (lock order: booking rows -> note rows). The photo keys go to the after-commit private-bucket
        // purger inside deleteForSalon. A salon master's own account deletion (deleteSalonStaff) keeps notes via
        // author_user_id ON DELETE SET NULL, but they are deleted here anyway because the salon_id matches.
        clientNoteService.deleteForSalon(salonId);

        // SAL-04 — runs AFTER deleteSalonStaff, which deactivated the owner-master row if it lived here.
        // Keyed off the salon's OWNER, never the actor (equal today via findByIdAndOwnerId).
        boolean ownerMasterRehomed = rehomeStrandedOwnerMaster(salon.getOwner(), salon);

        // Evict after commit — replaces pre-commit @CacheEvict annotations (PERF-MEDIUM-2).
        // Also evicts search:salons because a deactivated salon must not appear in discovery
        // results for the remaining TTL window (PERF-HIGH-2).
        //
        // Keyed off the loaded ROW, not off the `ownerId` parameter (Phase 283) — equal here by
        // construction (findByIdAndOwnerId scopes the load, and only a SALON_OWNER reaches this
        // line), but uniform with createSalon/updateSalon so no eviction in this class is ever
        // keyed on an actor again.
        evictOwnerSalonsCacheAfterCommit(ownerIdOf(salon));
        evictSalonDetailCacheAfterCommit(salonId);
        // A re-home moves the owner-master onto another salon (salon name/locality on its search
        // row) — master discovery pages are cleared too, after commit, same as the salon pages.
        evictSearchCachesAfterCommit(ownerMasterRehomed
                ? SEARCH_CACHES_ON_LOCALITY_CHANGE
                : SearchCacheNames.SALONS_ALL);

        // Phase 268 D2-D4/D8 — registered LAST, after the cache evictions, so a synchronization
        // ordering hiccup among the cheap in-memory evictions above can never prevent the R2 sweep
        // from being registered. Runs the actual R2 deletes + DB pointer null AFTER commit, on the
        // request thread but outside this transaction — see the field-block comment above and this
        // method's own javadoc.
        purgeSalonMediaAfterCommit(salonId, logoAtDeletion, coverAtDeletion, salonMediaKeys);
        servicePhotoBlobPurger.purgeAfterCommit(servicePhotoKeys);
    }

    /**
     * SAL-04 "the owner is always a master of their salon", at salon-deletion time. When the deleted
     * salon carried the owner-master row ({@link MasterService#isOwnerMasterStranded} — inactive on an
     * inactive salon) and the owner still has an ACTIVE salon, the row is re-homed onto the owner's
     * active primary salon, or — none being primary — onto the oldest active salon, which becomes
     * primary first. The re-home + reactivation + after-commit cache evictions are
     * {@link MasterService#createMasterForOwner}'s stranded-row branch, the same one createSalon uses.
     * No active salon left → no-op: the row stays inactive and createSalon re-homes it later.
     * A primary hand-over also copies the new primary's address onto the owner (same helper as createSalon).
     *
     * <p>Primary hand-over order: the deleted salon's {@code is_primary} is cleared in memory, then
     * {@code clearPrimaryOnInactiveSalons} auto-flushes it and clears any other inactive holder in
     * the DB, BEFORE the target's flag is set — {@code idx_salons_owner_primary} (V56) also covers
     * inactive rows, and {@code order_updates} sorts the commit-time UPDATEs by id, not by intent.
     *
     * @return {@code true} iff the owner-master row was re-homed (the caller evicts master search)
     */
    private boolean rehomeStrandedOwnerMaster(User owner, Salon deletedSalon) {
        if (!masterService.isOwnerMasterStranded(owner.getId())) {
            return false;
        }
        Optional<Salon> target = salonRepository
                .findFirstByOwnerIdAndIsActiveTrueOrderByIsPrimaryDescCreatedAtAscIdAsc(owner.getId());
        if (target.isEmpty()) {
            return false;
        }
        Salon home = target.get();
        if (!home.isPrimary()) {
            deletedSalon.setPrimary(false);
            salonRepository.clearPrimaryOnInactiveSalons(owner.getId());
            home.setPrimary(true);
            evictSalonDetailCacheAfterCommit(home.getId());
            // The owner's address follows the new primary, exactly as createSalon's new-primary path.
            copyPrimaryAddressOntoOwner(owner, home.getCityId(), home.getDistrictId(),
                    settlementDisplayNameResolver.resolve(home.getCityId()).orElse(null),
                    home.getStreet(), home.getBuildingNo(), home.getLocationNote());
            userProfileCacheEvictor.evictAfterCommit(owner.getId());
        }
        masterService.createMasterForOwner(owner, home);
        return true;
    }

    /**
     * HARD-DELETES {@code salonId}'s own staff — every currently-active master row for the salon
     * is deactivated, then every {@code SALON_MASTER}/{@code SALON_ADMIN} account of the salon is
     * disposed of via {@link #disposeStaffAccounts(UUID, UUID, List, StaffDisposalReason)} (Phase 297 D1 extraction —
     * see that method's javadoc for the disposal itself, the binding statement order, and every
     * invariant it protects). This method is only the salon-wide resolve-then-delegate shell:
     * {@link MasterService#deactivateMasters} MUST run first (it dereferences
     * {@code master.getUser().getId()} to key its cache evictions, only possible while the row is
     * still ATTACHED), and {@link StaffClientReferenceAuditService#resolveSalonStaffUserIds}
     * resolves the exact staff id list the seam then disposes of.
     */
    private void deleteSalonStaff(UUID ownerId, UUID salonId) {
        // Phase 290 perf pass (findings #2/#3), unchanged by phase 295: the masters here are
        // already JOIN-FETCHed with `user` by findBySalonIdAndIsActiveTrueWithUser — passed
        // straight to the batch overload rather than re-fetched one-by-one, and that overload
        // fires exactly ONE SalonStaffChangedEvent for the whole list instead of one per master.
        //
        // This MUST stay ahead of the detach/delete below: deactivateMasterInternal dereferences
        // master.getUser().getId() to key the master-by-user / master-detail-by-user / user-profile
        // evictions, and a detached row has no user to read that from.
        List<Master> salonMasters = masterRepository
                .findBySalonIdAndIsActiveTrueWithUser(salonId, Pageable.unpaged())
                .getContent();
        masterService.deactivateMasters(ownerId, salonMasters, salonId);

        List<UUID> staffUserIds = staffClientReferenceAuditService.resolveSalonStaffUserIds(salonId);
        disposeStaffAccounts(ownerId, salonId, staffUserIds, StaffDisposalReason.SALON_DELETION);
    }

    /**
     * Delegates to {@link StaffAccountDisposalService#dispose} — the promoted staff-account
     * hard-delete seam (Phase 301 — REUSE-FIRST: this private method was MOVED and de-privatised
     * into its own class, never copied). Kept as a one-line shell so {@link
     * #deleteSalonStaff(UUID, UUID)}, {@link #removeMaster(UUID, UUID, UUID)} and {@link
     * #removeAdmin(UUID, UUID, UUID)} each pass only their own {@link StaffDisposalReason}; the
     * disposal itself, its binding statement order, the
     * {@code chk_masters_detachment_coherent} interaction, the invite-token cleanup and both cache
     * evictions live on {@link StaffAccountDisposalService#dispose} — see that method's javadoc
     * for the full contract, and {@link StaffDisposalReason}'s javadoc for why the disposal audit
     * log needs to know which of the three callers this is.
     */
    private void disposeStaffAccounts(
            UUID actorId, UUID salonId, List<UUID> staffUserIds, StaffDisposalReason reason) {
        staffAccountDisposalService.dispose(actorId, salonId, staffUserIds, reason);
    }

    /**
     * Removes ONE invited master from {@code salonId} (Phase 297) — the SALON_OWNER's way to
     * dispose of a single master exactly the way {@link #deleteSalonStaff(UUID, UUID)} disposes
     * of every master when the WHOLE salon is deleted, via the shared {@link
     * #disposeStaffAccounts(UUID, UUID, List, StaffDisposalReason)} seam (D1). Not the same operation as {@code DELETE
     * /masters/{masterId}} ({@link MasterService#deactivateMaster}) — that flips
     * {@code is_active = false} globally and leaves the account and the row intact; this
     * hard-deletes the account and deletes-or-detaches the {@code masters} row behind it,
     * identically to a salon deletion.
     *
     * <p><b>Checks run in this exact order</b> — a caller-supplied {@code masterId} needs its own
     * guards where the salon-wide deletion path had structural invariants to lean on instead:
     * <ol>
     *   <li>{@code masterId} resolves to a master row at all → {@link NotFoundException}</li>
     *   <li>{@code salonId} re-check against the loaded row's own salon — defense-in-depth
     *       re-check of {@code @authz.masterBelongsToSalon} on the controller, mirroring {@link
     *       #removeAdmin(UUID, UUID, UUID)}'s re-check of {@code adminBelongsToSalon}. Runs BEFORE
     *       the type check so another salon's row yields 403, never a type-revealing 409</li>
     *   <li>the row IS a {@code SALON_MASTER}-type master (D6) — a positive assertion, not merely
     *       an exclusion of {@code SALON_OWNER}. Phase 295's owner exemption is structural for the
     *       salon-wide deletion path — {@code resolveSalonStaffUserIds} can never select an
     *       owner's row — but that guarantee does not survive a caller-supplied id:
     *       {@code masterBelongsToSalon} is true for the owner's own row too, so left unguarded
     *       this endpoint could hard-delete the salon's owner. A positive assertion also closes
     *       {@code INDEPENDENT_MASTER}: today that type never carries a non-null {@code salon}, so
     *       the D5 belongs-to-salon check above happens to catch it too, but that is a DB-unenforced
     *       cross-file invariant (no CHECK constraint ties {@code master_type} to {@code salon_id}
     *       nullability) — {@link MasterService#deactivateMaster(UUID, Master)}, which this method
     *       calls, skips its own {@code assertCanManageMaster} (whose {@code INDEPENDENT_MASTER}
     *       branch requires {@code master.getUser().getId().equals(actorId)}) entirely, so this
     *       method must not rely on D5 alone to keep an independent master's account safe from an
     *       unrelated salon owner</li>
     *   <li>the row is not already {@link Master#isDetached() detached} — a detached row has no
     *       account left to delete, and re-detaching it would overwrite the name snapshot with
     *       {@code null} and trip {@code chk_masters_detachment_coherent}</li>
     *   <li>self-removal — {@code actorId} cannot remove their own master row, mirroring {@link
     *       #removeAdmin(UUID, UUID, UUID)}'s self-removal guard</li>
     *   <li>{@link StaffClientReferenceAuditService#runAuditForStaffUserIds(List)} against the
     *       ONE master's user id (D4) — fail-closed: a hard-delete of a user who is also
     *       referenced as a client elsewhere (a booking, a review, an appointment) is refused,
     *       never silently degraded to a false CLEAN result</li>
     *   <li>{@link com.beautica.booking.service.BookingService
     *       #declineFutureConfirmedBookingsForMasterRemoval} (Phase 298 — supersedes Phase 297
     *       D3's {@code 409} refusal) — every future {@code CONFIRMED} booking of this master is
     *       declined and its client notified, one {@code MASTER_REMOVED} notice per visit, instead
     *       of blocking the removal. MUST run before the two steps below — that cascade's own
     *       ownership/scope self-assertions ({@code salonRepository.existsByIdAndOwnerId},
     *       {@code masterRepository.existsByIdAndSalonId}) require the {@code masters} row to
     *       still exist and still belong to {@code salonId}; a master with NO booking/review
     *       history at all takes {@link #disposeStaffAccounts}'s {@code DELETE FROM masters}
     *       branch (a master WITH a booking — regardless of its status — always takes the DETACH
     *       branch instead, per {@code MasterRepository#findIdsWithHistoricalReferences}'
     *       status-agnostic {@code EXISTS}), so running the cascade after disposal would 403 on
     *       its own self-assertion for exactly that bookingless-master case, not merely fail to
     *       find anything to decline. Mutation-checked, 2026-09-05: reordering trips 7 existing
     *       cases (every bookingless-master fixture) — a not-yet-declined future booking never
     *       reaches the {@code DELETE} branch by construction, so it is NOT the FK-violation
     *       scenario a first reading of Phase 295 D6's salon-closure rationale might suggest</li>
     * </ol>
     * Only once every check passes does anything write. {@link MasterService#deactivateMaster}
     * MUST run BEFORE {@link #disposeStaffAccounts(UUID, UUID, List, StaffDisposalReason)} — it dereferences {@code
     * master.getUser().getId()} to key its cache evictions ({@code MasterService:790-868}), and a
     * detached row has no user left to read that from.
     *
     * @throws NotFoundException  if {@code masterId} does not resolve to a master row
     * @throws BusinessException  ({@code 409}) if the row is not a {@code SALON_MASTER} (the
     *                            salon's own owner-master or, defense-in-depth, an
     *                            {@code INDEPENDENT_MASTER}), is already detached, or the master's
     *                            user is referenced as a client elsewhere
     * @throws ForbiddenException ({@code 403}) if the loaded row does not actually belong to
     *                            {@code salonId}, or if the actor targets their own master row
     */
    @Transactional(timeout = REMOVE_MASTER_TIMEOUT_SECONDS)
    public void removeMaster(UUID actorId, UUID salonId, UUID masterId) {
        Master master = masterRepository.findByIdWithUserAndSalon(masterId)
                .orElseThrow(() -> new NotFoundException("Master not found: " + masterId));

        // Membership BEFORE type: a foreign row must never yield a type-revealing 409.
        if (master.getSalon() == null || !salonId.equals(master.getSalon().getId())) {
            throw new ForbiddenException("Master does not belong to this salon");
        }

        if (master.getMasterType() != MasterType.SALON_MASTER) {
            throw new BusinessException(
                    HttpStatus.CONFLICT,
                    master.getMasterType() == MasterType.SALON_OWNER
                            ? MasterService.OWNER_MASTER_NOT_REMOVABLE
                            : "Only an invited SALON_MASTER may be removed here");
        }

        if (master.isDetached()) {
            throw new BusinessException(HttpStatus.CONFLICT, "Master is already detached");
        }

        UUID masterUserId = master.getUser().getId();
        if (actorId.equals(masterUserId)) {
            throw new ForbiddenException("Cannot remove yourself");
        }

        // Fail-closed precondition (D4), scoped to the ONE user being hard-deleted — never the
        // whole-salon resolution runAuditForSalon(salonId) uses, which would abort a legitimate
        // single removal over some OTHER master's stray client row.
        StaffClientReferenceAuditResult audit =
                staffClientReferenceAuditService.runAuditForStaffUserIds(List.of(masterUserId));
        if (audit.outcome() == AuditOutcome.VIOLATIONS_FOUND) {
            throw new BusinessException(
                    HttpStatus.CONFLICT,
                    "This master is also referenced as a client and cannot be removed");
        }

        // Phase 298 — supersedes Phase 297 D3's 409 refusal. MUST run before deactivateMaster /
        // disposeStaffAccounts below (D5 — load-bearing, not a habit; see the ordered-checklist
        // javadoc above for the mutation-checked mechanism): this cascade's own self-assertions
        // require the masters row to still exist and still belong to salonId, which the disposal's
        // DELETE branch (a bookingless master) would otherwise have already undone.
        bookingService.declineFutureConfirmedBookingsForMasterRemoval(actorId, salonId, masterId);

        // MUST precede disposeStaffAccounts (see javadoc above): deactivateMaster dereferences
        // master.getUser().getId() to key its cache evictions, and a detached row has no user to
        // read that from. Also fires the single-master rating-recalculation / SalonStaffChangedEvent
        // path this master's removal must trigger, exactly as deleteSalonStaff's batch does.
        //
        // Perf (Phase 297 audit, MEDIUM): calls the already-loaded-row overload
        // MasterService#deactivateMaster(UUID, Master) — reusing `master` fetched above via
        // findByIdWithUserAndSalon — instead of MasterService#deactivateMaster(UUID, UUID), which
        // would re-run that same LEFT JOIN FETCH query plus MasterService's own defense-in-depth
        // assertCanManageMaster (2 more queries for a SALON_MASTER target). The D5/D6 checks above
        // in this method, together with the controller's @PreAuthorize(canManageSalon +
        // masterBelongsToSalon), already prove the identical actor/salon/master triple that
        // assertCanManageMaster would otherwise re-derive.
        masterService.deactivateMaster(actorId, master);

        disposeStaffAccounts(actorId, salonId, List.of(masterUserId), StaffDisposalReason.MASTER_REMOVAL);

        log.info("Master removal: master {} (user {}) removed from salon {} by actor {}",
                masterId, masterUserId, salonId, actorId);
    }

    // evictTokensValidAfterCacheAfterCommit was promoted to TokensValidAfterCache#invalidateAfterCommit
    // in Phase 300 (REUSE-FIRST: a private helper is promoted, never copied) so the CLIENT
    // account self-deletion cascade (ClientAccountDeletionService, a different package) can share
    // the identical afterCommit-registration shape. Every call site below now calls
    // tokensValidAfterCache.invalidateAfterCommit(userId) directly.

    /**
     * HARD-DELETES a {@code SALON_ADMIN} from a salon (Phase 21.2; hard-delete behaviour added by
     * Phase 299). {@code actorId} is a SALON_OWNER acting on a salon they own (D7 — admin callers
     * were removed when this became a hard delete) — already enforced by {@code @PreAuthorize} on
     * the controller ({@code hasRole('SALON_OWNER')}, {@code canManageSalon} for salon scoping,
     * {@code adminBelongsToSalon} for confirming {@code userId} is actually an admin of
     * {@code salonId}).
     *
     * <p><b>Phase 299 — reuses the Phase 297 D1 disposal seam, does not re-implement it.</b> The
     * previous behaviour (documented here until now) only cleared {@code salon_id} and left the
     * account intact — {@code role} stayed {@code SALON_ADMIN}, {@code isActive} stayed
     * {@code true}, and a live access/refresh token kept working. That was meant to make the
     * removed admin re-invitable, but {@code InviteService#acceptInvite}'s {@code existsByEmail}
     * check means a live row is exactly what makes re-invite impossible (Phase 299 background).
     * This method now disposes of the account via {@link #disposeStaffAccounts(UUID, UUID, List, StaffDisposalReason)}
     * — the same seam {@link #deleteSalonStaff(UUID, UUID)} and {@code removeMaster} use — so the
     * {@code users} row, its refresh tokens, device tokens and password-reset tickets are gone,
     * {@link com.beautica.auth.TokensValidAfterCache} answers {@code ABSENT} on the next request,
     * and the same email can be re-invited afterward.
     *
     * <p><b>The {@code masters}-row fork does not fire for a plain admin.</b> An admin created
     * through any current code path (self-registration, invite acceptance, owner creation) never
     * has a {@code masters} row: {@code User.role} is never mutated after creation (no
     * {@code setRole} call exists in this codebase) and every {@code masters}-row factory —
     * {@code createMasterForIndependentUser}, {@code createMasterFromInvite},
     * {@code createMasterForOwner} — is gated on the user already holding the matching role at
     * creation time. {@code disposeStaffAccounts}'s {@code findAllByUserIdInWithUser} query is
     * nonetheless keyed by {@code user_id}, not by role, so a dual-role account (a
     * {@code SALON_ADMIN} who also somehow owns a live {@code masters} row) would still be
     * disposed of correctly by the existing fork rather than crash or orphan the row — verified,
     * not merely assumed, and pinned by the same {@code SalonStaffHardDeleteIT} case 5 / 5b this
     * endpoint now shares. No Phase 298 booking-decline cascade runs here even in that
     * hypothetical: an admin has no calendar of their own (D3), and today's role-immutability
     * invariant makes a booked dual-role admin unreachable — if a future feature ever makes
     * {@code role} mutable, this note is the tripwire to revisit that decision, not a silent gap.
     *
     * <p>Removing the last admin from a salon is intentionally unguarded: owner access is
     * ownership-based, never admin-count-based, so a salon is never left "unmanageable."
     *
     * <p>No {@code @Transactional} timeout is set, unlike {@code removeMaster}'s
     * {@code REMOVE_MASTER_TIMEOUT_SECONDS}: that timeout exists solely to bound Phase 298's
     * unbounded future-booking decline loop, which this method never runs (D3) — the remaining
     * work is a single-user {@link #disposeStaffAccounts(UUID, UUID, List, StaffDisposalReason)} call, the same bounded
     * shape {@code rotateAdmin} already runs without a timeout.
     *
     * @throws NotFoundException  if {@code userId} does not resolve to a user
     * @throws ForbiddenException if the reloaded user is not a SALON_ADMIN assigned to
     *                            {@code salonId} (defense-in-depth re-check of the
     *                            {@code @PreAuthorize} gate — see {@link
     *                            com.beautica.common.security.AuthorizationService#adminBelongsToSalon}),
     *                            or if the actor attempts to remove themselves
     * @throws BusinessException  ({@code 409}) if the admin's user is also referenced as a client
     *                            elsewhere (a booking, a review, an appointment) — Phase 299 D2,
     *                            mirrors {@code removeMaster}'s fail-closed audit precondition
     */
    @Transactional
    public void removeAdmin(UUID actorId, UUID salonId, UUID userId) {
        if (actorId.equals(userId)) {
            throw new ForbiddenException("Cannot remove yourself — ask another admin or the owner");
        }

        var admin = userRepository.findById(userId)
                .orElseThrow(() -> new NotFoundException("User not found: " + userId));

        // Defense-in-depth: redundant with @authz.adminBelongsToSalon on the controller,
        // but matches the existing pattern of service-layer re-validation (e.g.
        // enforceCanManageMaster) rather than trusting the SpEL gate alone. This role check is
        // also what structurally keeps this endpoint away from a SALON_OWNER or SALON_MASTER row
        // — admin.getRole() can only be SALON_ADMIN past this line.
        if (admin.getRole() != Role.SALON_ADMIN || !salonId.equals(admin.getSalonId())) {
            throw new ForbiddenException("User is not an admin of this salon");
        }

        // Fail-closed precondition (Phase 299 D2), scoped to the ONE user being hard-deleted —
        // mirrors removeMaster's identical guard and the identical reasoning: never the
        // whole-salon runAuditForSalon(salonId), which would abort this removal over some OTHER
        // staff member's stray client row.
        StaffClientReferenceAuditResult audit =
                staffClientReferenceAuditService.runAuditForStaffUserIds(List.of(userId));
        if (audit.outcome() == AuditOutcome.VIOLATIONS_FOUND) {
            throw new BusinessException(
                    HttpStatus.CONFLICT,
                    "This admin is also referenced as a client and cannot be removed");
        }

        disposeStaffAccounts(actorId, salonId, List.of(userId), StaffDisposalReason.ADMIN_REMOVAL);

        log.info("Admin removal: user {} removed from salon {} by actor {}", userId, salonId, actorId);
    }

    /**
     * Rotates (reassigns) a {@code SALON_ADMIN} from {@code salonId} to
     * {@code destinationSalonId} (Phase 21.3). {@code actorId} is a SALON_OWNER acting on any
     * salon they own, or a SALON_ADMIN acting on their own salon — both halves already enforced
     * by {@code @PreAuthorize} on the controller ({@code canManageSalon} for source-salon
     * scoping, {@code adminBelongsToSalon} for confirming {@code userId} is actually an admin of
     * {@code salonId}).
     *
     * <p>The destination salon MUST belong to the SAME owner as the source salon — an admin has
     * no visibility into other owners' salons, and this must never allow a cross-owner transfer.
     * That check is NOT expressible in the controller's {@code @PreAuthorize} SpEL (it depends
     * on the request body, not a path variable), so it is enforced here via
     * {@link AuthorizationService#salonsShareOwner}.
     *
     * <p>Destination validation (Perf MEDIUM-4 / Sec LOW-1): the destination's active-flag is
     * checked via the lightweight {@link SalonRepository#existsByIdAndIsActiveTrue} projection —
     * no full {@code Salon} entity is ever loaded here, since only the raw
     * {@code destinationSalonId} UUID is written onto {@code User.salonId}. All three destination
     * denial reasons — cross-owner, inactive, and not-found — collapse to the SAME
     * {@link ForbiddenException} (403). Distinguishing them via status code would let an actor
     * with legitimate authority over the source salon probe an arbitrary owner's full salon
     * portfolio (including inactive salons a public endpoint would 404 on) by observing
     * 404 vs 403 vs 400 responses. The same-salon no-op check stays a distinct 400 — the actor
     * already knows the source salon's identity, so it carries no oracle risk.
     *
     * @throws NotFoundException  if {@code userId} does not resolve to a user
     * @throws ForbiddenException if the reloaded user is not a SALON_ADMIN assigned to
     *                            {@code salonId} (defense-in-depth re-check of the
     *                            {@code @PreAuthorize} gate), or if the destination salon does not
     *                            exist, is not owned by the same owner as the source salon, or is
     *                            inactive (soft-deleted)
     * @throws BusinessException  (400) if {@code destinationSalonId} equals {@code salonId}
     *                            (no-op rotation)
     */
    @Transactional
    public SalonAdminResponse rotateAdmin(UUID actorId, UUID salonId, UUID userId, UUID destinationSalonId) {
        var admin = userRepository.findById(userId)
                .orElseThrow(() -> new NotFoundException("User not found: " + userId));

        // Defense-in-depth: redundant with @authz.adminBelongsToSalon on the controller,
        // but matches the existing pattern of service-layer re-validation (mirrors removeAdmin).
        if (admin.getRole() != Role.SALON_ADMIN || !salonId.equals(admin.getSalonId())) {
            throw new ForbiddenException("User is not an admin of this salon");
        }

        if (destinationSalonId.equals(salonId)) {
            throw new BusinessException(HttpStatus.BAD_REQUEST, "Already assigned to this salon");
        }

        // Same-owner requirement (product decision 2026-07-06): an admin/owner may only rotate
        // staff within a single owner's portfolio of salons — never across owners. salonsShareOwner
        // also returns false when destinationSalonId does not resolve to a salon at all, so
        // "not found" collapses into this same 403 (Sec LOW-1 status-code oracle fix).
        //
        // Both checks below are evaluated unconditionally (not short-circuited) — Sec LOW-2:
        // without this, the "same-owner but inactive" branch would run one extra DB round-trip
        // (the active-check query) beyond what "cross-owner" and "not-found" execute, since those
        // already deny inside salonsShareOwner. That asymmetry is itself a timing oracle letting an
        // actor distinguish "in my owner's portfolio but soft-deleted" from "not in my portfolio at
        // all" by sampling latency. Assigning to locals before the branch forces identical query
        // shape/count across all three denial reasons.
        boolean sameOwner = authorizationService.salonsShareOwner(salonId, destinationSalonId);
        // Lightweight existence+active check (Perf MEDIUM-4) — no full Salon entity load. Inactive
        // destinations also deny with 403, not 400 (Sec LOW-1): distinguishing "inactive" from
        // "cross-owner" via status code would leak which salons an owner's portfolio contains.
        boolean destinationActive = salonRepository.existsByIdAndIsActiveTrue(destinationSalonId);
        if (!sameOwner || !destinationActive) {
            throw new ForbiddenException("Destination salon is not available for rotation");
        }

        // `admin` was loaded via findById in THIS @Transactional, so it is a managed entity —
        // Hibernate dirty-checking flushes the salonId mutation on commit (mirrors removeAdmin —
        // no redundant explicit save()).
        admin.setSalonId(destinationSalonId);
        // Audit-fix cycle 2 — same field, same reasoning as removeAdmin: the rotated admin's
        // cached GET /users/me would keep reporting the SOURCE salon. Keyed on the admin.
        userProfileCacheEvictor.evictAfterCommit(userId);

        // Audit trail (LOW-fix): no dedicated audit-log subsystem exists in this codebase yet —
        // a structured INFO log line is the established minimal pattern for sensitive mutations
        // (mirrors the debug-level trail in InviteService). UUIDs only, no PII.
        log.info("Salon rotation: admin {} moved from salon {} to {} by actor {}",
                userId, salonId, destinationSalonId, actorId);

        return SalonAdminResponse.from(admin);
    }

    /**
     * Lists the salon's FULL invite history — pending, accepted, expired and cancelled alike —
     * newest-first ({@code GET /salons/{salonId}/invites}). Replaces the earlier pending-only
     * listing: an owner needs to see that an invite was accepted or that they cancelled it, not
     * just what is still outstanding.
     *
     * <p>Salon-scoping — the caller must be the SALON_OWNER of {@code salonId} or a SALON_ADMIN
     * assigned to it — is already enforced by
     * {@code @PreAuthorize("... and @authz.canManageSalon(authentication, #salonId)")} on the
     * controller (mirrors {@link #updateSalon}/{@link #inviteMaster}); a denied caller never
     * reaches this method, and {@code AuthorizationDeniedException} is logged at WARN by
     * {@code GlobalExceptionHandler#handleAuthorizationDenied} (method + path + authorities +
     * non-PII subject — no redundant WARN needed here).
     *
     * <p>Never exposes the token value or its hash — {@link SalonInviteResponse} carries only the
     * recipient email, role, derived status and timestamps (Anti-Bug §I).
     *
     * <p><strong>Truncation is OBSERVABLE, not silent.</strong> The listing is capped at
     * {@link #MAX_INVITE_HISTORY} rows — the cap is what keeps this a bounded collection return
     * (Anti-Bug §E3) rather than an unbounded {@code List} that grows forever, since
     * {@code invite_tokens} has no cleanup job. A bare {@code List} made a truncated history
     * indistinguishable from a complete one, which is unacceptable on an endpoint that IS the
     * audit trail, so the response carries
     * {@link SalonInviteHistoryResponse#truncated()}.
     *
     * <p>The flag is derived by asking for {@code MAX_INVITE_HISTORY + 1} rows and checking
     * whether the extra one came back — a probe, not a second {@code COUNT(*)} round trip. The
     * surplus row is dropped before mapping, so the caller still never sees more than the cap.
     *
     * <p>{@code clock.instant()} is hoisted to a local so every row in one response is classified
     * against ONE instant. Reading the clock inside the map would let a page straddle an
     * {@code expiresAt} boundary and return two rows whose PENDING/EXPIRED split disagrees.
     */
    @Transactional(readOnly = true)
    public SalonInviteHistoryResponse listSalonInvites(UUID salonId) {
        Instant now = clock.instant();
        List<InviteHistoryRow> rows = inviteTokenRepository
                .findSalonInviteHistory(salonId, now, PageRequest.of(0, MAX_INVITE_HISTORY + 1));

        List<SalonInviteResponse> invites = rows.stream()
                .limit(MAX_INVITE_HISTORY)
                .map(row -> SalonInviteResponse.from(row, now))
                .toList();

        return new SalonInviteHistoryResponse(invites, rows.size() > MAX_INVITE_HISTORY);
    }

    /**
     * Cancels (revokes) a pending invite (Phase 23.1 {@code DELETE
     * /salons/{salonId}/invites/{inviteId}}). Salon-scoping is enforced by {@code @PreAuthorize}
     * on the controller exactly as in {@link #listSalonInvites} — a caller without management
     * access to {@code salonId} never reaches this method.
     *
     * <p>Marks the token revoked via {@link InviteToken#markCancelled(Instant)} rather than
     * deleting the row (avoids FK-cascade surprises and leaves an audit trail of a cancelled,
     * never-accepted invite) — mirrors {@link #removeAdmin}/{@link #rotateAdmin}, which likewise
     * mutate a managed entity loaded in this transaction and rely on Hibernate dirty-checking to
     * flush on commit rather than an explicit {@code save()}.
     *
     * <p>{@code markCancelled} keeps {@code isUsed = true} — exactly what the previous
     * {@code markUsed()} wrote — so the {@code isUsed()} guard below, {@code acceptInvite} and
     * {@code previewInvite} all behave identically. What it ADDS is
     * {@code revokedReason = CANCELLED}, without which {@link #listSalonInvites} could not tell a
     * cancelled invite from an accepted one: both paths set the same single flag. The status
     * ladder in {@link SalonInviteResponse#from} therefore tests CANCELLED before {@code isUsed}.
     *
     * <p><strong>Only a PENDING invite is cancellable</strong> — the guard rejects all four
     * non-pending shapes, which is exactly what the endpoint's OpenAPI description promises. This
     * matters more since the row became history rather than a transient: {@code markCancelled}
     * OVERWRITES {@code revoked_at} and {@code revoked_reason}, so without the
     * {@code getRevokedAt() != null} rung a SUPERSEDED row — which keeps {@code is_used = false}
     * and therefore sailed past the original {@code isUsed()}-only guard — could be rewritten
     * SUPERSEDED &rarr; CANCELLED, retroactively falsifying the audit trail this endpoint exists
     * to serve. The expiry rung closes the same hole for a row that simply lapsed
     * ({@code revoked_at} null, {@code expires_at} past): cancelling a dead invite is a no-op that
     * would nonetheless stamp it CANCELLED and hide the fact it was never acted on. Both use
     * {@link InviteToken#isExpiredAt(Instant)} / the shared predicate rather than an open-coded
     * comparison, so the cancel boundary can never drift from the accept and display boundaries.
     *
     * <p>Defense-in-depth cross-salon check: re-verifies {@code token.getSalonId().equals
     * (salonId)} even though the controller's {@code @PreAuthorize} already scopes the salon —
     * a caller with management access to salon A must never cancel a token that happens to
     * belong to salon B just because it knows the token's id. A token belonging to a different
     * salon, already used, or simply missing all collapse to the same {@link NotFoundException}
     * (404) — distinguishing "belongs to another salon" from "does not exist" via a different
     * status would let an authorized caller probe arbitrary invite ids and learn which ones exist
     * at OTHER salons (IDOR oracle — same rationale as {@code AuthorizationService
     * #salonsShareOwner}'s collapsed denial reasons).
     *
     * <p>QA audit Phase 23.1 (Security MEDIUM): the token is loaded via {@link #lockInviteForCancel}
     * — a {@code PESSIMISTIC_WRITE} row lock, the SAME lock {@code InviteService#acceptInvite}
     * takes via {@code findByTokenForUpdate} — rather than a plain {@code findById}. A cancel racing
     * an accept now serialises against it: whichever side's lock is granted first wins, and the
     * loser's grant always returns the freshly-committed row, so this method's {@code isUsed()}
     * check below can never act on a stale, pre-accept snapshot. See
     * {@code PendingInviteCancelAcceptRaceIT}.
     *
     * @throws NotFoundException if {@code inviteId} does not resolve to a PENDING invite for
     *                            {@code salonId} — accepted, cancelled, superseded, lapsed,
     *                            cross-salon and missing all collapse to the same 404
     */
    @Transactional
    public void cancelInvite(UUID actorId, UUID salonId, UUID inviteId) {
        Instant now = clock.instant();
        InviteToken token = lockInviteForCancel(inviteId)
                .orElseThrow(() -> new NotFoundException("Invite not found: " + inviteId));

        if (token.isUsed()
                || token.getRevokedAt() != null
                || token.isExpiredAt(now)
                || !salonId.equals(token.getSalonId())) {
            throw new NotFoundException("Invite not found: " + inviteId);
        }

        token.markCancelled(now);

        // Audit trail (mirrors rotateAdmin/removeAdmin's INFO line) — UUIDs only, never the
        // recipient email or any token material (Anti-Bug §I).
        log.info("Invite {} for salon {} cancelled by actor {}", inviteId, salonId, actorId);
    }

    /**
     * Seam for {@link #cancelInvite} — isolated into its own method (public, not {@code private})
     * so a concurrency test can {@code @MockitoSpyBean} + spy on it and pause the calling thread here,
     * immediately after the row lock is acquired but before the transaction commits (mirrors the
     * lock-seam pattern {@code AppointmentTransitionService} uses, e.g.
     * {@code lockAppointmentHeaderBeforeClientItemCancel}). Delegates to {@link
     * InviteTokenRepository#findByIdForUpdate}, which takes a {@code PESSIMISTIC_WRITE} row lock —
     * see that method's Javadoc for why this replaced a plain {@code findById} (Phase 23.1 QA audit
     * Security MEDIUM).
     */
    public Optional<InviteToken> lockInviteForCancel(UUID inviteId) {
        return inviteTokenRepository.findByIdForUpdate(inviteId);
    }

    /**
     * Owner-row lock seam for {@link #createSalon} — takes a {@code PESSIMISTIC_WRITE}
     * ({@code SELECT ... FOR UPDATE}) lock on the {@code users} row of the prospective owner, so
     * that the {@link #MAX_ACTIVE_SALONS_PER_OWNER} check-then-insert runs atomically per owner
     * (Perf LOW-A).
     *
     * <p><b>The race it closes.</b> {@code createSalon} counts the owner's active salons and then
     * inserts one. With a plain {@code findById} the two statements are unserialised: an owner
     * firing N concurrent {@code POST /salons} has every request read {@code count < 50} and every
     * one insert, so the portfolio lands arbitrarily above the ceiling. The cap is not decoration —
     * {@code SalonRepository#findActiveSiblingsBySalonId}, {@code GET /salons/mine} and the
     * {@code ownerSalons} cache entry are all sized by it.
     *
     * <p><b>Why a row lock and not a DB constraint.</b> "At most N rows per {@code owner_id}" is
     * not expressible as a Postgres {@code CHECK}, {@code UNIQUE} or {@code EXCLUDE} constraint:
     * all three are per-row (or per-key) predicates and none can count sibling rows. Making it a
     * constraint would mean introducing a denormalised counter column plus a backfill migration and
     * a second source of truth that can drift from the {@code salons} table. A per-owner row lock
     * needs no migration at all, and is the shape this codebase already uses for exactly this
     * problem: {@code PasswordResetService} ({@code UserRepository#findByEmailForUpdate} /
     * {@link UserRepository#findByIdForUpdate}) and {@link #lockInviteForCancel}
     * ({@code InviteTokenRepository#findByIdForUpdate}) both close a check-then-write TOCTOU this
     * way. Reusing it keeps one pattern rather than inventing a third.
     *
     * <p><b>Cost.</b> None on the happy path: {@code createSalon} had to load the owner row
     * regardless, so this replaces that read rather than adding a statement. Contention is
     * per-owner and salon creation is a rare, human-paced write.
     *
     * <p>Also taken first by {@link #deactivateSalon} (SAL-04): deletes and creates by one owner
     * serialise on the same row, so the owner-master re-home never acts on a stale portfolio.
     * And by {@link #updateSalon} (every update, before the salon is even loaded), so all
     * three paths lock owner → salon in one order (no 40P01 between update and delete).
     *
     * <p>Isolated into its own (public, not {@code private}) method so a concurrency test can
     * {@code @MockitoSpyBean} it and pause the calling thread here — after the lock is granted, before the
     * transaction commits — the lock-seam pattern already proven by {@link #lockInviteForCancel}
     * and {@code AppointmentTransitionService}. See
     * {@code SalonCreateCapConcurrencyIT#should_rejectBeyondCap_when_createsIssuedConcurrently}.
     */
    public Optional<User> lockOwnerForCreate(UUID ownerId) {
        return userRepository.findByIdForUpdate(ownerId);
    }

    /**
     * Phase 488 (SAL-47 / SUP-67) — the salon side of a {@code SALON_OWNER} self-delete. Every salon the
     * owner holds is already deactivated (the caller refused 409 {@code OWNER_HAS_ACTIVE_SALONS} otherwise),
     * so this only detaches: the salons' invite history is deleted (nobody may accept or inherit it — AC5),
     * then {@code owner_id} is cleared and the contact columns and owner-written free text are blanked in one
     * statement. The caller discards the invites' still-queued outbox rows first. Name, address,
     * bookings, reviews and client_reviews stay on the row (SAL-D05/SAL-D12), so clients keep their history.
     * The owner-salons and per-salon detail caches are evicted after commit, never on rollback.
     *
     * <p>{@code MANDATORY}: the caller must already hold the owner row lock ({@link #lockOwnerForCreate},
     * taken FIRST — the same owner → salon order as create/update/deactivate), so no salon of this owner can
     * be created or reactivated between the caller's precondition check and this detach.
     *
     * @return the detached salon ids (possibly empty)
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public List<UUID> detachDeactivatedSalonsForOwnerDeletion(UUID ownerId) {
        List<UUID> salonIds = salonRepository.findAllIdsByOwnerId(ownerId);
        if (salonIds.isEmpty()) {
            return salonIds;
        }
        inviteTokenRepository.deleteBySalonIdIn(salonIds);
        int detached = salonRepository.detachOwnerFromInactiveSalons(ownerId, clock.instant());
        if (detached != salonIds.size()) {
            // An active salon cannot be detached (predicate + CHECK); the caller's precondition makes this
            // unreachable. Fail the whole deletion rather than leave an owner_id pointing at a deleted user.
            throw new IllegalStateException("Owner " + ownerId + " still holds " + (salonIds.size() - detached)
                    + " active salon(s) at detach time");
        }
        evictOwnerSalonsCacheAfterCommit(ownerId);
        salonIds.forEach(this::evictSalonDetailCacheAfterCommit);
        return salonIds;
    }

    /**
     * Normalises a raw Instagram value before persistence: trims surrounding
     * whitespace and strips a single leading {@code @} so the stored form is the
     * bare handle (or full URL) — mirroring {@code UserService.normalizeInstagram},
     * which does the same for the independent-master {@code users.instagram} column.
     * A blank or {@code @}-only value normalises to {@code null}. The DTO
     * {@code @Pattern} has already constrained the shape at the boundary; this
     * method only canonicalises an already-valid value.
     *
     * <p>Unlike {@code UserService.normalizeInstagram}, {@code raw} may be
     * {@code null} here: {@code instagramUrl} is an optional field on
     * {@code CreateSalonRequest}, so the create path calls this unconditionally.
     *
     * @param raw the validated request value, possibly {@code null}
     * @return the canonical handle/URL, or {@code null} when the value is
     *         {@code null} or blank
     */
    private String normalizeInstagram(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.strip();
        if (trimmed.startsWith("@")) {
            trimmed = trimmed.substring(1).strip();
        }
        return trimmed.isBlank() ? null : trimmed;
    }
}
