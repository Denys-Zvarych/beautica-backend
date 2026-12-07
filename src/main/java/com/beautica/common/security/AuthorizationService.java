package com.beautica.common.security;

import com.beautica.auth.Role;
import com.beautica.booking.domain.MasterBookability;
import com.beautica.booking.entity.Booking;
import com.beautica.booking.repository.AppointmentCompletionAccess;
import com.beautica.booking.repository.BookingCompletionAccess;
import com.beautica.booking.repository.BookingRepository;
import com.beautica.booking.repository.BookingReviewAccess;
import com.beautica.booking.repository.BookingViewAccess;
import com.beautica.common.exception.ForbiddenException;
import com.beautica.common.exception.NotFoundException;
import com.beautica.master.entity.Master;
import com.beautica.master.entity.MasterType;
import com.beautica.master.repository.MasterRepository;
import com.beautica.salon.entity.Salon;
import com.beautica.salon.repository.SalonRepository;
import com.beautica.service.repository.MasterServiceRepository;
import com.beautica.service.repository.ServiceRepository;
import com.beautica.user.User;
import com.beautica.user.UserRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.lang.Nullable;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import java.util.stream.Collectors;

@Component("authz")
@RequiredArgsConstructor
public class AuthorizationService {

    private final SalonRepository salonRepository;
    private final MasterRepository masterRepository;
    private final UserRepository userRepository;
    private final ServiceRepository serviceRepository;
    private final BookingRepository bookingRepository;
    /**
     * Read only by {@link #adminBlockedByOwnerAssignment} (Phase 345 catalogue gate) — one
     * {@code EXISTS} on {@code master_services}, issued solely for a {@code SALON_ADMIN} actor on a
     * SALON-owned definition the admin can otherwise manage.
     */
    private final MasterServiceRepository masterServiceRepository;
    /**
     * Request-lifetime memo of {@code users.salon_id} for the calling actor — shared with
     * {@code StaffBookingScopeResolver} so a {@code SALON_ADMIN} staff-booking request issues that
     * projection once, not once per consumer (perf MEDIUM, 2026-08-18). See
     * {@link ActorSalonAssignmentMemo} for why this value is safe to memo and the target
     * {@code Master} is not.
     */
    private final ActorSalonAssignmentMemo actorSalonAssignmentMemo;

    /**
     * Request-lifetime memo of the two boolean facts (salon ownership, master-in-salon) that a
     * SpEL gate and its service-layer enforce twin both read (perf LOW, 2026-09-13 cycle-2 audit,
     * B5). Used ONLY by {@link #canManageSalon}, {@link #masterBelongsToSalonForBandEdit},
     * {@link #enforceCanEditMasterServiceBand}, {@link #enforceCanManageSalon(UUID, UUID)} and
     * {@link #enforceOwnerMasterRowWritableByOwnerOnly} — see {@link SalonScopeFactMemo} for why
     * it memoises the repository FACTS and never the grant, and for the call sites it must never
     * be extended to.
     */
    private final SalonScopeFactMemo salonScopeFactMemo;

    /**
     * Phase 345 catalogue gate denial text — for logs and the exception only. The client still
     * receives the generic {@code "Access denied"} body from {@code GlobalExceptionHandler}; the
     * reason is deliberately not exposed.
     */
    static final String OWNER_PERFORMED_SERVICE_MESSAGE =
            "Service is performed by the salon owner; only the owner can change it";

    /**
     * Returns true when actorId has management access to the given salon.
     * Grants access to SALON_OWNER (by ownership) and SALON_ADMIN (by salon assignment).
     *
     * Use for: update, invite, schedule management operations.
     * Do NOT use for: delete/deactivate or admin-invite operations — those must also
     * check hasRole('SALON_OWNER') at the call site (e.g., @PreAuthorize annotation).
     *
     * <p>Deliberate, user-approved exception (Phase 306 D5, 2026-09-08): {@code DELETE
     * /services/{id}} uses this method — via {@link #enforceCanManageServiceDefinition} — as the
     * SOLE scoping guard, admitting SALON_ADMIN to deactivate a ServiceDefinition without an
     * additional {@code hasRole('SALON_OWNER')} check at the call site. Every other delete/
     * deactivate call site still needs that extra role check; do not generalize this one carve-out.
     */
    public boolean hasManagementAccess(UUID salonId, UUID actorId) {
        if (salonId == null) return false;
        // Read the role from the SecurityContext (already resolved by JwtAuthenticationFilter)
        // instead of issuing a userRepository.findById round-trip. For SALON_OWNER actors this
        // eliminates a wasted DB call — the ownership check goes straight to the repository query.
        // SALON_ADMIN still calls userRepository.findById inside the 3-arg overload because the
        // admin's assigned salonId is stored on the User record and cannot be derived from the JWT.
        Role actorRole = roleFromCurrentAuthentication();
        return hasManagementAccess(salonId, actorId, actorRole);
    }

    /**
     * OWNERSHIP only — never admits a {@code SALON_ADMIN} (unlike {@link #hasManagementAccess} /
     * {@link #canManageSalon}). The single predicate behind every OWNER-only salon gate (Phase 343: salon
     * logo/cover). The service layer re-proves it against the locked salon row itself
     * ({@code SalonService#lockOwnedActiveSalon}), so no query-issuing {@code enforce*} twin exists.
     */
    public boolean isOwnerOf(UUID salonId, UUID actorId) {
        if (salonId == null || actorId == null) return false;
        return salonRepository.existsByIdAndOwnerId(salonId, actorId);
    }

    /**
     * SpEL form of {@link #isOwnerOf(UUID, UUID)} for {@code @PreAuthorize("hasRole('SALON_OWNER') and
     * @authz.isOwnerOf(authentication, #salonId)")} (Phase 343 D2). A missing or non-UUID principal is
     * simply "not the owner" (false → 403), never an exception thrown out of the SpEL evaluation.
     */
    public boolean isOwnerOf(Authentication auth, UUID salonId) {
        return isOwnerOf(salonId, AuthenticationUtils.userIdOrNull(auth));
    }

    /**
     * Role-aware fast path: if the JWT-derived role cannot possibly grant salon management
     * access (i.e. it is not SALON_OWNER or SALON_ADMIN), return false immediately without
     * any DB round-trip. Only SALON_OWNER and SALON_ADMIN proceed to the ownership query.
     *
     * <p><b>The owner read is memoised per request (2026-09-13 cycle-3 audit, A4).</b> This is the
     * SpEL gate half of the deduplication: the service-layer twin
     * {@link #enforceCanManageSalon(UUID, UUID)} re-proves the same grant on the same request, and
     * memoising only the twin achieves nothing — nothing would have populated the memo. Routing
     * this gate through {@link #hasManagementAccessMemoised} makes the FIRST read the cached one,
     * so the second is free.
     *
     * <p>Safe by {@link SalonScopeFactMemo}'s own contract: what is memoised is the repository
     * FACT "does {@code salonId} have owner {@code actorId}", never the grant, and this gate always
     * runs at the very START of a request — before any write the request goes on to perform. The
     * memo's "must not be used after a write that could move a salon's owner" warning is
     * structurally satisfied here, and no production path writes {@code salons.owner_id} after
     * salon creation in any case (there is no ownership-transfer endpoint). The {@code SALON_ADMIN}
     * arm is untouched — {@link ActorSalonAssignmentMemo} already deduplicates it one level down.
     */
    public boolean canManageSalon(Authentication auth, UUID salonId) {
        if (salonId == null) return false;
        boolean mayManage = auth.getAuthorities().stream().anyMatch(a ->
                a.getAuthority().equals("ROLE_SALON_OWNER")
                        || a.getAuthority().equals("ROLE_SALON_ADMIN"));
        if (!mayManage) return false;
        UUID actorId = principalId(auth);
        Role actorRole = roleFromAuthentication(auth);
        return hasManagementAccessMemoised(salonId, actorId, actorRole);
    }

    /**
     * Role-aware fast path (symmetry with {@link #canManageMasterSchedule}): the
     * {@code SALON_MASTER} (read-only) and {@code CLIENT} roles can never manage a master,
     * so they are rejected immediately without the {@code findByIdWithUserAndSalon}
     * DB round-trip (the role is read from the JWT-derived authorities, not the database).
     *
     * <p>{@code INDEPENDENT_MASTER} is intentionally NOT short-circuited: an independent
     * master manages their OWN master row (e.g. self-deactivation via
     * {@code DELETE /masters/{masterId}}), which the {@code INDEPENDENT_MASTER} branch below
     * authorizes by matching {@code m.getUser().getId()} to the actor. Early-rejecting it
     * would break that legitimate self-management path.
     */
    public boolean canManageMaster(Authentication auth, UUID masterId) {
        boolean cannotManage = auth.getAuthorities().stream().anyMatch(a ->
                a.getAuthority().equals("ROLE_SALON_MASTER")
                        || a.getAuthority().equals("ROLE_CLIENT"));
        if (cannotManage) {
            return false;
        }
        UUID actorId = principalId(auth);
        Role actorRole = roleFromAuthentication(auth);
        return masterRepository.findByIdWithUserAndSalon(masterId).map(m -> {
            if (m.getMasterType() == MasterType.INDEPENDENT_MASTER) {
                // V157 / phase 294 D1 — masters.user_id is nullable, and
                // findByIdWithUserAndSalon is a LEFT JOIN FETCH, so it DOES return a detached row.
                // Identical guard to enforceCanManageMaster/enforceCanManageMasterSchedule, whose
                // phase-294 fix skipped these two SpEL twins (2026-09 audit finding 3): unguarded,
                // a detached master id NPEs INSIDE @PreAuthorize and surfaces as 500 rather than
                // 403. A detached master belongs to nobody: fail CLOSED.
                return m.getUser() != null && m.getUser().getId().equals(actorId);
            }
            // SALON_OWNER-type master: authorized via primary salon ownership.
            // Non-INDEPENDENT branch covers BOTH SALON_MASTER (invited) and SALON_OWNER
            // (owner-operated) masters: authority derives from salon management access.
            // Explicit SALON_OWNER case prevents silent fallthrough if new MasterType values are added.
            if (m.getMasterType() == MasterType.SALON_OWNER) {
                return isOwnerOfSalonOwnerRow(m, actorId);
            }
            // Remaining types (SALON_MASTER): authorize via salon management access.
            return m.getSalon() != null && hasManagementAccess(m.getSalon().getId(), actorId, actorRole);
        }).orElse(false);
    }

    /**
     * Role-aware fast path: CLIENT and SALON_MASTER roles can never manage a schedule,
     * so return false immediately without any DB round-trip. Only SALON_OWNER, SALON_ADMIN,
     * and INDEPENDENT_MASTER proceed to the master ownership query.
     */
    public boolean canManageMasterSchedule(Authentication auth, UUID masterId) {
        boolean cannotManage = auth.getAuthorities().stream().anyMatch(a ->
                a.getAuthority().equals("ROLE_SALON_MASTER")
                        || a.getAuthority().equals("ROLE_CLIENT"));
        if (cannotManage) return false;
        UUID actorId = principalId(auth);
        Role actorRole = roleFromAuthentication(auth);
        return masterRepository.findByIdWithUserAndSalon(masterId).map(m -> {
            if (m.getMasterType() == MasterType.INDEPENDENT_MASTER) {
                // V157 / phase 294 D1 — masters.user_id is nullable, and
                // findByIdWithUserAndSalon is a LEFT JOIN FETCH, so it DOES return a detached row.
                // Identical guard to enforceCanManageMaster/enforceCanManageMasterSchedule, whose
                // phase-294 fix skipped these two SpEL twins (2026-09 audit finding 3): unguarded,
                // a detached master id NPEs INSIDE @PreAuthorize and surfaces as 500 rather than
                // 403. A detached master belongs to nobody: fail CLOSED.
                return m.getUser() != null && m.getUser().getId().equals(actorId);
            }
            // Non-INDEPENDENT branch covers BOTH SALON_MASTER (invited) and SALON_OWNER
            // (owner-operated) masters: authority derives from salon management access.
            // Explicit SALON_OWNER case prevents silent fallthrough if new MasterType values are added.
            if (m.getMasterType() == MasterType.SALON_OWNER) {
                return isOwnerOfSalonOwnerRow(m, actorId);
            }
            // Remaining types (SALON_MASTER): authorize via salon management access.
            return m.getSalon() != null && hasManagementAccess(m.getSalon().getId(), actorId, actorRole);
        }).orElse(false);
    }

    /**
     * Read predicate for the master-schedule endpoints (Phase 15.5 / OQ-2 — RESOLVED).
     *
     * <p>Returns true for the <b>owning master</b> — including a {@code SALON_MASTER} reading
     * <b>his own</b> schedule (read-only role) — and for the master's {@code SALON_OWNER} /
     * {@code SALON_ADMIN}. Returns false for {@code CLIENT} (no schedule-read path; clients see
     * bookable slots only via the public {@code /slots} endpoint) and for any foreign master.
     *
     * <p>Role fast path: {@code CLIENT} can never read a schedule, so it is rejected immediately
     * without a DB round-trip. All other roles proceed to the single master ownership lookup
     * (one read-side DB hit is acceptable for a SpEL read predicate — Anti-Bug §D).
     */
    public boolean canReadMasterSchedule(Authentication auth, UUID masterId) {
        boolean isClient = auth.getAuthorities().stream()
                .anyMatch(a -> a.getAuthority().equals("ROLE_CLIENT"));
        if (isClient) return false;
        UUID actorId = principalId(auth);
        Role actorRole = roleFromAuthentication(auth);
        return masterRepository.findByIdWithUserAndSalon(masterId).map(m -> {
            // The owning master (INDEPENDENT_MASTER or any salon-bound master, incl. SALON_MASTER
            // reading his own id) is always granted read access to his own schedule.
            if (m.getUser() != null && m.getUser().getId().equals(actorId)) {
                return true;
            }
            // Otherwise the actor must be the master's SALON_OWNER / SALON_ADMIN.
            return m.getSalon() != null && hasManagementAccess(m.getSalon().getId(), actorId, actorRole);
        }).orElse(false);
    }

    /**
     * Read predicate for {@code GET /salons/{salonId}/masters/{masterId}/services} (Phase 310
     * D2). Widens Phase 309's owner/admin-only gate to also admit a {@code SALON_MASTER} reading
     * <b>their own</b> row.
     *
     * <p>Grants, checked in this order:
     * <ol>
     *   <li><b>Management access to the PATH's {@code salonId}</b> — {@link
     *       #hasManagementAccess(UUID, UUID, Role)}, i.e. exactly the {@code canManageSalon}
     *       check this gate replaced. Deliberately does NOT touch {@code masterRepository} at
     *       all: whether {@code masterId} exists, or belongs to a different salon, is resolved
     *       INSIDE {@code ServiceCatalogService#getSalonMasterServices} and denied with a plain
     *       404 (D3) — the uniform 404-not-403 semantics {@code unassignServiceFromMaster}'s
     *       sibling DELETE deliberately diverges from. Checking against the master's OWN salon
     *       (e.g. {@code m.getSalon().getId()}) instead of the path's {@code salonId} would be
     *       wrong here: for a cross-salon {@code masterId} that resolves to a real master, it
     *       would 403 the caller at the gate instead of letting the service 404 it — changing an
     *       observable status code Phase 309 fixed on purpose. Regression-tested by {@code
     *       SalonMasterServicesReadIT} Cases 3/4.</li>
     *   <li>Otherwise, the owning master — a {@code SALON_MASTER} whose {@code masters.user_id}
     *       is the actor — <b>provided the path's {@code salonId} actually owns that master row</b>
     *       ({@link #masterBelongsToSalon}, D2.4). Without this second check a {@code
     *       SALON_MASTER} could read their own services through an arbitrary foreign {@code
     *       salonId} path segment; this closes that IDOR the same way {@code masterBelongsToSalon}
     *       already closes it on {@code assignServiceToMaster}. This branch DOES need the
     *       {@code masterRepository} lookup — unlike branch 1, there is no service-layer 404 to
     *       fall back on for a non-management actor, since {@link #hasManagementAccess} already
     *       said no.</li>
     * </ol>
     *
     * <p>Role fast path: {@code CLIENT} can never read a master's service list here, so it is
     * rejected immediately without a DB round-trip — mirrors {@link #canReadMasterSchedule}.
     *
     * <p><b>Defense-in-depth.</b> {@code ServiceCatalogService#getSalonMasterServices} re-derives
     * the identical own-row grant from {@code actorId} before falling back to its own {@code
     * hasManagementAccess} check, so a future non-HTTP caller of that service method cannot
     * bypass this SpEL gate (Phase 310) — the same defense-in-depth intent as
     * {@link #enforceCanManageServiceDefinition}, which is the sole service-definition write gate.
     */
    public boolean canReadSalonMasterServices(Authentication auth, UUID salonId, UUID masterId) {
        return isOwnerAdminOrSelfMaster(auth, salonId, masterId);
    }

    /**
     * {@link #hasManagementAccess(UUID, UUID, Role)} with the {@code SALON_OWNER} arm's
     * {@code existsByIdAndOwnerId} read at most once per request (perf LOW, cycle-2 audit B5).
     *
     * <p>Callers: the SpEL {@link #canManageSalon} and its service-layer twins
     * {@link #enforceCanEditMasterServiceBand} and {@link #enforceCanManageSalon(UUID, UUID)}
     * (via {@link #enforceCanManageSalonMemoised}) — every one of them authorizes a write to
     * {@code master_services} / {@code service_definitions} only, never {@code salons.owner_id}.
     * The {@code SALON_ADMIN} arm is left alone because {@link ActorSalonAssignmentMemo} already
     * deduplicates it one level down, and the public {@code hasManagementAccess} overloads stay
     * unmemoised because many of their callers authorize a write that can itself move
     * {@code salons.owner_id} — see {@link SalonScopeFactMemo}'s "any future call site" warning.
     */
    private boolean hasManagementAccessMemoised(UUID salonId, UUID actorId, Role actorRole) {
        if (actorRole != Role.SALON_OWNER) {
            return hasManagementAccess(salonId, actorId, actorRole);
        }
        return salonScopeFactMemo.ownsSalon(salonId, actorId,
                () -> salonRepository.existsByIdAndOwnerId(salonId, actorId));
    }

    /**
     * {@link #masterBelongsToSalon} with its {@code existsByIdAndSalonId} read at most once per
     * request. Callers: {@link #masterBelongsToSalonForBandEdit} (SpEL gate) and
     * {@link #enforceCanEditMasterServiceBand} (service twin) — the band PATCH only.
     */
    private boolean masterBelongsToSalonMemoised(UUID masterId, UUID salonId) {
        if (masterId == null || salonId == null) return false;
        return salonScopeFactMemo.masterInSalon(masterId, salonId,
                () -> masterRepository.existsByIdAndSalonId(masterId, salonId));
    }

    /**
     * Read-only predicate behind {@link #canReadSalonMasterServices} (Phase 311 D5) — its sole
     * caller. Admits the salon's owner/admin, or a {@code SALON_MASTER} reading their OWN row.
     * It authorizes no write: since Phase 463 a {@code SALON_MASTER} cannot edit their band, so
     * never reuse it for a mutation gate.
     */
    private boolean isOwnerAdminOrSelfMaster(Authentication auth, UUID salonId, UUID masterId) {
        if (isClientCaller(auth)) return false;
        UUID actorId = principalId(auth);
        Role actorRole = roleFromAuthentication(auth);
        if (hasManagementAccess(salonId, actorId, actorRole)) {
            return true;
        }
        return ownsMasterRowInSalon(actorId, salonId, masterId);
    }

    /** CLIENT fast-reject for the Phase 311 read gate — no DB round trip for a client JWT. */
    private static boolean isClientCaller(Authentication auth) {
        return auth.getAuthorities().stream()
                .anyMatch(a -> a.getAuthority().equals("ROLE_CLIENT"));
    }

    /**
     * "{@code actorId} is the user behind the {@code masters} row {@code masterId}, AND that row
     * belongs to {@code salonId}" — in ONE query.
     *
     * <p><b>Why not {@code ... && masterBelongsToSalon(masterId, salonId)} (2026-09-13 audit,
     * MEDIUM perf + security).</b> {@link MasterRepository#findByIdWithUserAndSalon} already
     * {@code LEFT JOIN FETCH}es the salon, so the membership predicate is answerable in memory at
     * zero additional statements. The old spelling issued
     * {@code existsByIdAndSalonId} as a second round trip.
     *
     * <p><b>An {@code INDEPENDENT_MASTER} is denied here by an explicit rule, not by accident.</b>
     * Their {@code masters} row carries {@code salon_id IS NULL}, so {@code m.getSalon() == null}
     * rejects them outright: a solo master has no salon-scoped catalogue to read or price, and
     * this gate is salon-scoped by definition (Phase 311 D5). This used to fall out
     * incidentally of {@code existsByIdAndSalonId} never matching a NULL {@code salon_id}; it is
     * now stated directly so the denial cannot be lost to a refactor of that finder.
     */
    private boolean ownsMasterRowInSalon(UUID actorId, UUID salonId, UUID masterId) {
        if (actorId == null || salonId == null || masterId == null) return false;
        return masterRepository.findByIdWithUserAndSalon(masterId)
                .map(m -> m.getUser() != null
                        && m.getUser().getId().equals(actorId)
                        && m.getSalon() != null
                        && m.getSalon().getId().equals(salonId))
                .orElse(false);
    }

    /**
     * Service-layer (defense-in-depth) twin of the band PATCH's {@code @PreAuthorize}
     * ({@code canManageSalon AND masterBelongsToSalon}) — re-proves that grant using the
     * caller-supplied {@code actorId} so a non-HTTP caller of
     * {@code ServiceCatalogService#updateMasterServiceBand} cannot bypass it.
     *
     * <p><b>Phase 463 — owner/admin only.</b> A {@code SALON_MASTER} never edits their own
     * durations or prices (locked decision); the former own-row branch (Phase 311 D5) is gone.
     *
     * <p><b>The actor must BE the current principal (2026-09-13 cycle-3 audit, A2).</b> The actor's
     * ROLE is resolved from {@code SecurityContextHolder}; without the assertion below a non-HTTP
     * caller under principal A could pass {@code actorId} = B and have A's role checked against
     * B's ownership. {@link #principalId} throws {@link ForbiddenException} on a missing or
     * non-UUID principal, so an unauthenticated caller is denied first.
     *
     * @throws ForbiddenException if {@code actorId} is not the authenticated principal, if the
     *                             actor does not own or administer {@code salonId}, or if
     *                             {@code masterId} does not belong to {@code salonId}
     */
    public void enforceCanEditMasterServiceBand(UUID actorId, UUID salonId, UUID masterId) {
        UUID principalId = principalId(SecurityContextHolder.getContext().getAuthentication());
        if (!principalId.equals(actorId)) {
            throw new ForbiddenException("Access denied");
        }
        Role actorRole = roleFromCurrentAuthentication();
        // The memo holds repository facts, never a grant: the owner read shared with the SpEL
        // canManageSalon is served once; the DECISION is re-derived here from scratch.
        if (!hasManagementAccessMemoised(salonId, actorId, actorRole)
                || !masterBelongsToSalonMemoised(masterId, salonId)) {
            throw new ForbiddenException("Access denied");
        }
    }

    public void enforceCanManageSalon(UUID actorId, Salon salon) {
        enforceCanManageSalon(actorId, salon.getId());
    }

    /**
     * Id-only overload of {@link #enforceCanManageSalon(UUID, Salon)} — same predicate
     * ({@link #hasManagementAccess}, reached through {@link #enforceCanManageSalonMemoised} so the
     * SpEL gate's identical owner read is not repeated), for call sites that hold the salon id but no {@link Salon}
     * entity and must not load one just to authorize (2026-09-13 audit, S1: the service-layer
     * defense-in-depth twin of {@code @PreAuthorize("@authz.canManageSalon(...)")} on
     * {@code DELETE /salons/&#123;salonId&#125;/masters/&#123;masterId&#125;/services/&#123;serviceDefId&#125;}
     * and {@code POST .../services/bulk}).
     *
     * <p><b>The actor must BE the current principal (2026-09-13 cycle-2 audit, B6).</b> This method
     * takes {@code actorId} as a parameter but resolves the actor's ROLE from
     * {@code SecurityContextHolder} (through the 2-arg {@link #hasManagementAccess}). Without the
     * identity assertion below, a non-HTTP call path running under principal A's context could
     * supply a different {@code actorId} B, and the gate would then check <em>A's role</em> against
     * <em>B's ownership</em> — a split-identity check. It was never reachable over HTTP (every
     * controller passes {@code AuthenticationUtils.userId(authentication)} read from the same
     * context) and it fails closed with no context at all, but cycle 1 extended the idiom to two
     * more call sites, so the mismatch is now refused outright rather than left as a latent
     * mis-authorization. {@link #principalId} itself throws {@link ForbiddenException} on a
     * missing or non-UUID principal, so an unauthenticated caller is still denied first.
     *
     * @throws ForbiddenException if {@code actorId} is not the authenticated principal, or neither
     *                            owns nor administers {@code salonId}
     */
    public void enforceCanManageSalon(UUID actorId, UUID salonId) {
        UUID principalId = principalId(SecurityContextHolder.getContext().getAuthentication());
        if (!principalId.equals(actorId)) {
            throw new ForbiddenException("Access denied");
        }
        if (!enforceCanManageSalonMemoised(salonId, actorId)) {
            throw new ForbiddenException("Access denied");
        }
    }

    /**
     * {@link #hasManagementAccess(UUID, UUID)} with the {@code SALON_OWNER} arm's
     * {@code existsByIdAndOwnerId} read at most once per request — the id-only
     * {@link #enforceCanManageSalon(UUID, UUID)}'s half of the cycle-2 B5 deduplication
     * (perf LOW, 2026-09-13 cycle-3 audit, A4).
     *
     * <h4>The duplication it removes</h4>
     * {@code DELETE /salons/&#123;salonId&#125;/masters/&#123;masterId&#125;/services/&#123;serviceDefId&#125;}
     * and {@code POST .../services/bulk} authorize twice by design: the controller's
     * {@code @PreAuthorize("@authz.canManageSalon(...)")} and then the service's
     * {@code enforceCanManageSalon} defense-in-depth twin. For a {@code SALON_OWNER} both issue the
     * SAME {@code existsByIdAndOwnerId(salonId, actorId)} in the SAME request — one wasted
     * statement per request on each endpoint. This is exactly the duplication cycle 2 removed on
     * the band path via {@link #hasManagementAccessMemoised}; it was re-introduced on these two
     * endpoints when cycle 1 extended the {@code enforceCanManageSalon} idiom to them.
     *
     * <p>The {@code SALON_ADMIN} arm is deliberately untouched: {@link ActorSalonAssignmentMemo}
     * already deduplicates it one level down.</p>
     *
     * <h4>Why this is safe by {@link SalonScopeFactMemo}'s own contract</h4>
     * The memo holds repository FACTS, never grants — this method still evaluates the whole
     * predicate itself, so the defense-in-depth property is unchanged. And the memo's "any future
     * call site that reads this AFTER a write that could move a salon's owner must not use it"
     * warning is honoured: the only callers are
     * {@code ServiceCatalogService#assignServiceToMaster} (Phase 345 audit re-check),
     * {@code #unassignServiceFromMaster} and
     * {@code #bulkCreateSalonMasterServices}, which write {@code master_services} rows (and, in the
     * bulk case, {@code service_definitions}) and touch neither {@code salons.owner_id} nor
     * {@code masters.salon_id}. The entity overload {@link #enforceCanManageSalon(UUID, Salon)}
     * routes here too and has no production caller at all.
     */
    private boolean enforceCanManageSalonMemoised(UUID salonId, UUID actorId) {
        if (salonId == null) return false;
        Role actorRole = roleFromCurrentAuthentication();
        return hasManagementAccessMemoised(salonId, actorId, actorRole);
    }

    /**
     * Service-layer (defense-in-depth) ownership guard for a {@link ServiceDefinition}
     * mutation — the ONLY ownership gate for it (Phase 345 removed the dead SpEL twin
     * {@code canManageServiceDefinition}; every write endpoint uses a role-only
     * {@code @PreAuthorize} and calls this after the role gate, anti-bug §D).
     *
     * <p>Uses the narrow {@code findOwnerUserId} projection, so no entity is loaded. A missing
     * definition is treated as access-denied (403), never a 404 (anti-bug §B/§D — never leak
     * existence via a distinct status).
     *
     * <p>Phase 306 D3 — predicate shape: SALON-owned
     * (non-null {@code salonId}) resolves through salon-management access (admitting the salon's
     * SALON_OWNER and SALON_ADMIN — see {@link #canManageServiceOwnerAccess}), INDEPENDENT_MASTER-
     * owned (null {@code salonId}) still resolves by identity. D5's SALON_ADMIN widening at the
     * controller's role gate is meaningless unless this predicate agrees.
     *
     * <p>Per-role query cost (Phase 306 audit fix #1, backend-perf MEDIUM — restored, not traded
     * away): INDEPENDENT_MASTER-owned → 1 query ({@code findOwnerUserId} only). SALON-owned +
     * SALON_OWNER actor → 1 query (in-memory {@code salonOwnerId} compare, no
     * {@code hasManagementAccess} round-trip). SALON-owned + SALON_ADMIN actor → 2 queries
     * ({@code findOwnerUserId} then {@code hasManagementAccess}'s {@code findSalonIdById} — the
     * admin's salon assignment is not in the JWT, so this second round-trip is unavoidable).
     * {@code roleFromCurrentAuthentication()} is still only invoked on the SALON-owned branch,
     * though since the cycle-3 principal assertion below BOTH branches read
     * {@code SecurityContextHolder} once (a ThreadLocal read, never a query).
     *
     * <p><b>The actor must BE the current principal (2026-09-13 cycle-3 audit, A2).</b> The same
     * split-identity hole cycle 2 closed on {@link #enforceCanManageSalon(UUID, UUID)} (B6) and
     * cycle 3 closed on {@link #enforceCanEditMasterServiceBand}: {@code actorId} arrives as a
     * parameter while the SALON-owned branch resolves the actor's ROLE from
     * {@code SecurityContextHolder}, so a non-HTTP caller under principal A could supply B and have
     * A's role decide B's access. The assertion below costs one ThreadLocal read and makes the
     * INDEPENDENT_MASTER-owned branch touch {@code SecurityContextHolder} too — deliberate: a
     * guard that only fires on one branch is the drift this closes. Still zero extra queries.
     *
     * <p><b>Phase 345 catalogue gate.</b> After the grant above, a {@code SALON_ADMIN} is still
     * refused a definition the salon owner performs — see {@link #adminBlockedByOwnerAssignment}.
     *
     * @throws ForbiddenException if {@code actorId} is not the authenticated principal, the
     *                            actor cannot manage the definition's parent, or the actor is a
     *                            {@code SALON_ADMIN} and the definition is assigned to the owner's row
     */
    public void enforceCanManageServiceDefinition(UUID actorId, UUID serviceDefId) {
        UUID principalId = principalId(SecurityContextHolder.getContext().getAuthentication());
        if (!principalId.equals(actorId)) {
            throw new ForbiddenException("Access denied");
        }
        ServiceRepository.ServiceOwnerAccess access =
                serviceRepository.findOwnerUserId(serviceDefId).orElse(null);
        if (access == null) {
            throw new ForbiddenException("Access denied");
        }
        Role actorRole = access.getSalonId() != null ? roleFromCurrentAuthentication() : null;
        if (!canManageServiceOwnerAccess(access, actorId, actorRole)) {
            throw new ForbiddenException("Access denied");
        }
        if (adminBlockedByOwnerAssignment(serviceDefId, actorRole)) {
            throw new ForbiddenException(OWNER_PERFORMED_SERVICE_MESSAGE);
        }
    }

    /**
     * Phase 345 catalogue gate (architect decision 2026-10-06). A {@code SALON_ADMIN} cannot write
     * a SALON definition that has an ACTIVE assignment on the salon owner's own
     * ({@code SALON_OWNER}-typed) master row — whether the definition is owner-only or shared with
     * other masters, because a catalogue-level edit (price, duration, photo, deactivation) changes
     * what the owner performs. Without it, the row-level gate
     * ({@link #enforceOwnerMasterRowWritableByOwnerOnly}) is bypassed through
     * {@code PATCH/DELETE /services/&#123;id&#125;} and the photo endpoints.
     *
     * <p>Admits: the owner (always), an admin on a definition not assigned to the owner (or whose
     * owner assignment is deactivated). INDEPENDENT_MASTER definitions are unaffected: callers pass
     * a {@code null} role for a non-salon-scoped definition, so the {@code EXISTS} is issued only
     * for a {@code SALON_ADMIN} on a SALON-owned definition — never for an owner or an independent
     * master.
     *
     * @param actorRole the actor's role, or {@code null} when the definition is not salon-scoped
     */
    private boolean adminBlockedByOwnerAssignment(UUID serviceDefId, @Nullable Role actorRole) {
        return actorRole == Role.SALON_ADMIN
                && masterServiceRepository.existsActiveOwnerRowAssignment(serviceDefId);
    }

    /**
     * Phase 345 (user decision 2026-10-05) — the salon owner's OWN master row is writable by the
     * owner only. Applied by every {@code master_services} write on a salon master row (single
     * assign, band edit, unassign, bulk/setup create) AFTER the caller's existing salon-management
     * gate and AFTER the row has been loaded and proven to belong to the path's salon, so it adds
     * no query of its own: it narrows that gate for exactly one row and leaves every other master
     * (and the owner's access to their own row) untouched.
     *
     * <p>Mirrors the schedule gate ({@link #canManageMasterSchedule} /
     * {@link #enforceCanManageMasterSchedule}), which already admits only the salon owner on a
     * {@code SALON_OWNER} row — both now share {@link #isOwnerOfSalonOwnerRow}, and both identify
     * the owner's row by {@code master_type = SALON_OWNER} alone (the type the owner-master
     * enrolment writes; a salon owner never holds a {@code SALON_MASTER}-typed row).
     *
     * <p><b>Zero statements on a non-owner row.</b> The type is a column of the already-loaded
     * master, so a regular {@code SALON_MASTER} write never touches {@code master.getSalon()} — a
     * {@code user == salon.owner} comparison would lazy-load the salon on EVERY write and break the
     * statement budgets {@code MasterServiceBandEditIT} Cases 31/32 pin. A write on the owner's own
     * row proves the actor is that owner through the memoised ownership fact (below).
     *
     * <p>Reads are not affected: this is never called on a read path.
     *
     * <p><b>The actor must BE the current principal</b> (Phase 345 audit, same split-identity
     * guard as {@link #enforceCanManageServiceDefinition}); asserted first, before the type check,
     * so it fires on every row — one ThreadLocal read, never a query.
     *
     * <p><b>Owner-row proof is memoised</b> (Phase 345 audit, perf LOW): the salon id is read off
     * the master's FK (a lazy proxy's id never initialises it) and ownership is answered by
     * {@link SalonScopeFactMemo#ownsSalon} — the SAME fact the caller's preceding salon-management
     * gate ({@link #enforceCanManageSalon(UUID, UUID)} / {@link #enforceCanEditMasterServiceBand})
     * already memoised for a {@code SALON_OWNER} actor, so the owner's own-row write costs zero
     * extra statements instead of a salon {@code SELECT}. Memo-safe per its contract: every caller
     * writes {@code master_services} / {@code service_definitions} only, never
     * {@code salons.owner_id} or {@code masters.salon_id}.
     *
     * @throws ForbiddenException if {@code actorId} is not the authenticated principal, or
     *                            {@code master} is the salon owner's own row and {@code actorId}
     *                            is not that owner (e.g. a {@code SALON_ADMIN})
     */
    public void enforceOwnerMasterRowWritableByOwnerOnly(UUID actorId, Master master) {
        UUID principalId = principalId(SecurityContextHolder.getContext().getAuthentication());
        if (!principalId.equals(actorId)) {
            throw new ForbiddenException("Access denied");
        }
        if (master.getMasterType() == MasterType.SALON_OWNER && !ownsSalonOfMasterMemoised(master, actorId)) {
            throw new ForbiddenException("Access denied");
        }
    }

    /**
     * {@code actorId} owns the salon {@code master} belongs to, via the request memo — no salon
     * entity load. Fails CLOSED on a salon-less row.
     */
    private boolean ownsSalonOfMasterMemoised(Master master, UUID actorId) {
        Salon salon = master.getSalon();
        if (salon == null) {
            return false;
        }
        UUID salonId = salon.getId();
        return salonScopeFactMemo.ownsSalon(salonId, actorId,
                () -> salonRepository.existsByIdAndOwnerId(salonId, actorId));
    }

    /**
     * The owner-row grant shared by the schedule/master gates, whose callers already hold the
     * salon (fetched by {@code findByIdWithUserAndSalon} or the service's graph load):
     * {@code actorId} owns the salon the row belongs to. Fails CLOSED on a salon-less or
     * owner-less row. {@link #enforceOwnerMasterRowWritableByOwnerOnly} deliberately uses
     * {@link #ownsSalonOfMasterMemoised} instead — its master is loaded without the salon.
     */
    private static boolean isOwnerOfSalonOwnerRow(Master master, UUID actorId) {
        return master.getSalon() != null
                && master.getSalon().getOwner() != null
                && master.getSalon().getOwner().getId().equals(actorId);
    }

    public void enforceCanManageMaster(UUID actorId, Master master) {
        boolean allowed;
        if (master.getMasterType() == MasterType.INDEPENDENT_MASTER) {
            // V157 / phase 294 D1 — masters.user_id is nullable. A DETACHED master (staff account
            // hard-deleted) belongs to nobody: fail CLOSED, never NPE into a 500 that a caller
            // could read as "something exists here".
            allowed = master.getUser() != null && master.getUser().getId().equals(actorId);
        } else if (master.getMasterType() == MasterType.SALON_OWNER) {
            // Non-INDEPENDENT branch covers BOTH SALON_MASTER (invited) and SALON_OWNER
            // (owner-operated) masters: authority derives from salon management access.
            // Explicit SALON_OWNER case prevents silent fallthrough if new MasterType values are added.
            allowed = isOwnerOfSalonOwnerRow(master, actorId);
        } else {
            // Remaining types (SALON_MASTER): authorize via salon management access.
            allowed = master.getSalon() != null && hasManagementAccess(master.getSalon().getId(), actorId);
        }
        if (!allowed) {
            throw new ForbiddenException("Access denied");
        }
    }

    /**
     * Service-layer twin of {@link #canReadMasterSchedule}: the owning master (incl. a SALON_MASTER reading his own
     * schedule) or the master's salon owner/admin. Everyone else, including a CLIENT, gets 403.
     */
    public void enforceCanReadMasterSchedule(UUID actorId, Master master) {
        boolean owner = master.getUser() != null && master.getUser().getId().equals(actorId);
        boolean allowed = owner
                || (master.getSalon() != null && hasManagementAccess(master.getSalon().getId(), actorId));
        if (!allowed) {
            throw new ForbiddenException("Access denied");
        }
    }

    public void enforceCanManageMasterSchedule(UUID actorId, Master master) {
        boolean allowed;
        if (master.getMasterType() == MasterType.INDEPENDENT_MASTER) {
            // V157 / phase 294 D1 — masters.user_id is nullable. A DETACHED master (staff account
            // hard-deleted) belongs to nobody: fail CLOSED, never NPE into a 500 that a caller
            // could read as "something exists here".
            allowed = master.getUser() != null && master.getUser().getId().equals(actorId);
        } else if (master.getMasterType() == MasterType.SALON_OWNER) {
            // Non-INDEPENDENT branch covers BOTH SALON_MASTER (invited) and SALON_OWNER
            // (owner-operated) masters: authority derives from salon management access.
            // Explicit SALON_OWNER case prevents silent fallthrough if new MasterType values are added.
            allowed = isOwnerOfSalonOwnerRow(master, actorId);
        } else {
            // Remaining types (SALON_MASTER): authorize via salon management access.
            allowed = master.getSalon() != null && hasManagementAccess(master.getSalon().getId(), actorId);
        }
        if (!allowed) {
            throw new ForbiddenException("Access denied");
        }
    }

    /**
     * SCH-71 note-write gate (master calendar notes). Unlike {@link #enforceCanManageMasterSchedule}, the
     * SALON_OWNER's own master row is ALSO manageable by the salon's admin: management access on the row's salon
     * covers every salon-bound row. INDEPENDENT_MASTER rows stay self-only; a SALON_MASTER never has management
     * access. Deliberately separate so the schedule-edit owner-row rule is unchanged.
     */
    public void enforceCanManageMasterTimeBlocks(UUID actorId, Master master) {
        boolean allowed;
        if (master.getMasterType() == MasterType.INDEPENDENT_MASTER) {
            allowed = master.getUser() != null && master.getUser().getId().equals(actorId);
        } else if (master.getMasterType() == MasterType.SALON_OWNER && isOwnerOfSalonOwnerRow(master, actorId)) {
            // Owner writing on their own row: answered from the already-loaded salon, zero queries
            // (same cost as enforceCanManageMasterSchedule). Anyone else falls through to the admin path.
            allowed = true;
        } else {
            allowed = master.getSalon() != null && hasManagementAccess(master.getSalon().getId(), actorId);
        }
        if (!allowed) {
            throw new ForbiddenException("Access denied");
        }
    }

    /**
     * SpEL {@code @PreAuthorize} predicate for {@code POST /masters/&#123;masterId&#125;/bookings} —
     * the staff walk-in create (Phase 22.4, amendment A3). ONE predicate replaces the pair the
     * original phase body proposed, because amendment A2 removed {@code &#123;salonId&#125;} from the
     * route and with it the salonId/masterId mismatch state {@link #masterBelongsToSalon} was added
     * to police. That method stays — other call sites use it — it is simply not part of this
     * expression.
     *
     * <p><b>Splits on the TARGET's {@code masterType}, not on the caller's role</b>, and that is
     * load-bearing:
     * <ul>
     *   <li>{@code INDEPENDENT_MASTER} target &rarr; self-booking ONLY
     *       ({@code target.user.id == callerId}). No salon scoping — they have none. A
     *       {@code SALON_OWNER} who also holds an independent profile cannot reach an independent
     *       master through the salon branch.</li>
     *   <li>any salon-bound target ({@code SALON_MASTER}- or {@code SALON_OWNER}-type) &rarr; the
     *       caller must manage THAT master's salon, which {@link #hasManagementAccess} answers for
     *       the owner (by ownership) and the assigned admin (by {@code users.salon_id}) alike —
     *       admin parity, product-confirmed 2026-07-08.</li>
     * </ul>
     *
     * <p><b>Unknown, inactive, or closed-salon master &rarr; {@code false}, i.e. 403 and never
     * 404</b>, deliberately: probing {@code masterId} values must not distinguish "no such master"
     * from "not yours". This is also why the predicate applies {@link MasterBookability} rather than
     * a bare {@code isActive()} — it is the single canonical bookability rule
     * ({@code active master AND (no salon OR salon open)}), so this gate cannot drift from the 404
     * {@code StaffBookingService} raises for the same condition. Ordering matters: method security
     * runs FIRST, so for a caller with no authority that service-layer 404 is unreachable over HTTP
     * and every negative answer is a uniform 403.
     *
     * <p>Role fast path mirrors {@link #canCompleteBooking}: {@code SALON_MASTER} (read-only
     * calendar) and {@code CLIENT} can never create a staff booking, so they are rejected with no DB
     * round-trip — including a {@code SALON_MASTER} naming their OWN master profile.
     *
     * <h2>Accepted costs and residuals — audited 2026-08-18, do not "optimise" these away</h2>
     * Three separate findings landed on this method and all three were accepted <em>with reasons</em>.
     * They are recorded here because each has a cheap-looking fix that is wrong.
     *
     * <p><b>1. The target {@code Master} is read here AND again in
     * {@code StaffBookingService#createStaffBooking} (LOW, security + perf). Intentional. Do not
     * deduplicate.</b>
     * <ul>
     *   <li><b>Passing it down would not save a query.</b> {@code open-in-view: false} and
     *       {@code StaffBookingController} is not {@code @Transactional}, so the instance this method
     *       loads is <b>detached</b> before the service opens its persistence context. Handing it on
     *       as a {@code preloaded} argument would force a {@code merge()} inside the transaction,
     *       which reissues the identical {@code SELECT} — net zero queries saved, plus a merge. This
     *       is NOT the {@code VisitPlanner}/{@code preloaded} pattern
     *       ({@code StaffBookingService#createStaffBooking}'s {@code item} hand-off): that pattern
     *       passes entities <em>within one transaction</em>, where they stay managed.</li>
     *   <li><b>The service's re-read is a TOCTOU narrowing, not waste.</b> It re-evaluates
     *       {@link MasterBookability} and {@code master.getSalon()} against committed state
     *       <em>inside</em> the inserting transaction. Reusing this method's snapshot would widen the
     *       race to span the whole authorization step, so a master deactivated (or a salon closed) in
     *       between would still get a booking written.</li>
     *   <li><b>Moving this gate into the service is likewise forbidden</b>: it would forfeit the
     *       before-handler ordering that makes 22.2's indistinct 404 unreachable over HTTP, which is
     *       Phase 22.4's core security property (see the paragraph above).</li>
     * </ul>
     * A multi-salon owner pays a third read, in
     * {@code StaffBookingScopeResolver#ownedSalonId} — a different, owner-scoped projection, kept
     * for the same reason.
     *
     * <p><b>2. Residual latency oracle (LOW, security). Accepted; do not restructure.</b> An unknown
     * {@code masterId} costs ONE query (the {@code Optional} misses and short-circuits to
     * {@code orElse(false)}); an existing-but-foreign salon-bound master costs TWO (the load, then
     * {@link #hasManagementAccess}). "Does not exist" and "exists, but not yours" therefore differ by
     * one round trip — the very distinction the uniform 403 exists to erase, leaking through timing
     * rather than through the response. It is accepted because {@code masterId} is a <b>v4 UUID</b>:
     * there is no sequence to enumerate, and an existence oracle on a 122-bit unguessable identifier
     * yields nothing an attacker can act on. A constant-work rewrite (always running both queries, or
     * padding the miss) buys no real confidentiality and makes the predicate materially harder to
     * read. Re-open this only if {@code masterId} ever becomes guessable — a slug, a sequence, or
     * anything enumerable from a public listing.
     *
     * <p><b>3. Entity hydration to read five scalars (LOW, perf). Accepted; keep the shared
     * predicate.</b> {@code findByIdWithUserAndSalon} materialises managed {@code Master} +
     * {@code User} + {@code Salon} (the {@code User} row including {@code passwordHash}) so that five
     * fields can be read — {@code master.isActive()} and {@code master.getSalon().isActive()} (both
     * inside {@link MasterBookability#isBookable}), {@code master.getMasterType()},
     * {@code salon.getId()} and {@code user.getId()} — after which the persistence context is
     * discarded. A DTO projection
     * would cut that, but only by forking {@link MasterBookability} into a second JPQL mirror of the
     * canonical {@code active master AND (no salon OR salon open)} predicate, which could then drift
     * from the version the service's 404 applies — trading a measurable-but-small cost for a
     * silent-divergence class of bug this phase deliberately closed. Note the {@code user} fetch is
     * genuinely load-bearing, not surplus: the {@code INDEPENDENT_MASTER} arm below reads
     * {@code target.getUser().getId()}.
     */
    public boolean canBookForMaster(Authentication auth, UUID masterId) {
        boolean cannotBook = auth.getAuthorities().stream().anyMatch(a ->
                a.getAuthority().equals("ROLE_SALON_MASTER")
                        || a.getAuthority().equals("ROLE_CLIENT"));
        if (cannotBook) return false;
        UUID actorId = principalId(auth);
        Role actorRole = roleFromAuthentication(auth);
        return masterRepository.findByIdWithUserAndSalon(masterId)
                .filter(MasterBookability::isBookable)
                .map(target -> {
                    if (target.getMasterType() == MasterType.INDEPENDENT_MASTER) {
                        return target.getUser() != null
                                && target.getUser().getId().equals(actorId);
                    }
                    Salon salon = target.getSalon();
                    // For a SALON_OWNER this resolves to salonRepository.existsByIdAndOwnerId, which
                    // StaffBookingScopeResolver#ownedSalonId then STRICTLY SUBSUMES a moment later:
                    // its findIdsByOwnerIdAndIsActiveTrue returns the owner's active salon ids, and
                    // `salonId ∈ ownedActiveIds` implies `existsByIdAndOwnerId`.
                    //
                    // THAT SUBSUMPTION HAS A PRECONDITION, and it is the isBookable filter three
                    // lines above — not anything either query says on its own.
                    // findIdsByOwnerIdAndIsActiveTrue carries `s.isActive = true`
                    // (SalonRepository:70); existsByIdAndOwnerId carries no activity predicate at
                    // all. Compared in isolation the containment runs the OTHER way: an owner's
                    // DEACTIVATED salon satisfies existsByIdAndOwnerId but is missing from
                    // ownedActiveIds, so the resolver's set would be a strict SUBSET and swapping
                    // it in here would silently flip this owner's verdict from allow to deny on
                    // their closed salons. It is a superset only because
                    // MasterBookability#isBookable (MasterBookability:106) has already rejected
                    // every master whose salon is inactive BEFORE this lambda runs, so
                    // salon.isActive() is known true at this point and the two sets coincide on
                    // every reachable input. Move or weaken that filter and this comment is wrong.
                    //
                    // Collapsing the two
                    // (perf LOW, 2026-08-18) would mean running the resolver BEFORE this gate and
                    // deciding authorization from its result — which is exactly the ordering this
                    // phase forbids: method security must run first so an unknown master is a uniform
                    // 403 and never reaches a handler that can distinguish it. The redundant existence
                    // check is the price of the no-oracle ordering, and it is the cheaper half.
                    return salon != null && hasManagementAccess(salon.getId(), actorId, actorRole);
                })
                .orElse(false);
    }

    /**
     * Returns true iff the given master is a member of the given salon.
     * Used in @PreAuthorize on assignServiceToMaster to prevent a timing-oracle
     * IDOR where a caller with a valid token for Salon B could probe whether a
     * master UUID belongs to Salon A by observing 403 vs 404 responses.
     *
     * Returns false immediately when either argument is null.
     */
    public boolean masterBelongsToSalon(UUID masterId, UUID salonId) {
        if (masterId == null || salonId == null) return false;
        return masterRepository.existsByIdAndSalonId(masterId, salonId);
    }

    /**
     * {@link #masterBelongsToSalon} for the band PATCH {@code @PreAuthorize} ONLY — reads
     * {@code existsByIdAndSalonId} through the request memo so the service-layer twin
     * {@link #enforceCanEditMasterServiceBand} does not repeat it (perf LOW, Phase 463 audit).
     * Memo-safe: that endpoint writes {@code master_services} only, never {@code masters.salon_id}.
     * Every other caller keeps the unmemoised {@link #masterBelongsToSalon}; do not reuse this
     * on any path whose write can move a master between salons.
     */
    public boolean masterBelongsToSalonForBandEdit(UUID masterId, UUID salonId) {
        return masterBelongsToSalonMemoised(masterId, salonId);
    }

    /**
     * Returns true iff the given user is a {@code SALON_ADMIN} currently assigned to the
     * given salon. Mirrors {@link #masterBelongsToSalon} — used in {@code @PreAuthorize} on
     * {@code DELETE /salons/{salonId}/admins/{userId}} to prevent a timing-oracle IDOR where a
     * caller with management access to Salon A could probe whether a user UUID is a
     * SALON_ADMIN of Salon B by observing 403 vs 404/204 responses.
     *
     * <p>Returns false immediately when either argument is null.
     */
    public boolean adminBelongsToSalon(UUID userId, UUID salonId) {
        if (userId == null || salonId == null) return false;
        return userRepository.existsByIdAndSalonIdAndRole(userId, salonId, Role.SALON_ADMIN);
    }

    /**
     * Returns {@code true} iff {@code sourceSalonId} and {@code destSalonId} are both salons
     * owned by the same {@code SALON_OWNER}. Used by the Phase 21.3 rotate-admin/rotate-master
     * flows as a service-layer (not {@code @PreAuthorize} SpEL) guard: rotation is legal only
     * within a single owner's portfolio of salons — an admin or owner acting on Salon A must
     * never be able to move staff into a salon they have no visibility into.
     *
     * <p>Uses {@link SalonRepository#findOwnerIdById} — a single-column owner-id projection —
     * instead of hydrating the full {@code Salon} entity (~20 columns) just to read
     * {@code owner.getId()} (Perf MEDIUM-3). Combined with {@link SalonRepository#existsByIdAndOwnerId}
     * this resolves the same-owner check in two narrow queries with no full entity load.
     * Returns {@code false} immediately when either argument is {@code null}, when
     * {@code sourceSalonId} does not resolve to a salon, or when that salon has no owner
     * (should not happen in practice — {@code Salon.owner} is {@code nullable = false} —
     * but treated as a safe deny rather than an NPE).
     */
    public boolean salonsShareOwner(UUID sourceSalonId, UUID destSalonId) {
        if (sourceSalonId == null || destSalonId == null) return false;
        return salonRepository.findOwnerIdById(sourceSalonId)
                .map(ownerId -> salonRepository.existsByIdAndOwnerId(destSalonId, ownerId))
                .orElse(false);
    }

    /**
     * Ownership predicate behind {@link #enforceCanManageServiceDefinition} (its SpEL twin
     * {@code canManageServiceDefinition} was removed in Phase 345 as dead code).
     *
     * <p>{@code actorRole} may be {@code null} when {@code access.getSalonId() == null}
     * (INDEPENDENT_MASTER-owned branch never needs a role, so callers without an
     * {@code Authentication} — {@link #enforceCanManageServiceDefinition} — are not forced to
     * resolve {@code roleFromCurrentAuthentication()} and risk an unrelated "Not authenticated"
     * failure on a request that never touches {@code SecurityContextHolder}).
     *
     * <p>Fix #2 (backend-security LOW): both branches compare with {@link Objects#equals}, never
     * a bare {@code .equals(...)} — a SALON-owned {@link ServiceDefinition} whose salon row was
     * deleted (deactivated, not deleted — {@code SalonService.java:1026}; {@code owner_id} carries
     * no FK) projects {@code salonId == null AND ownerUserId == null}. That orphan now falls
     * through to the null-safe identity compare below and is denied (403), never NPEs (500).
     */
    private boolean canManageServiceOwnerAccess(
            ServiceRepository.ServiceOwnerAccess access, UUID actorId, Role actorRole) {
        if (access.getSalonId() == null) {
            // INDEPENDENT_MASTER-owned, or an orphaned definition (salonId AND ownerUserId both
            // null) — fail closed rather than NPE.
            return Objects.equals(access.getOwnerUserId(), actorId);
        }
        if (actorRole == Role.SALON_OWNER) {
            return Objects.equals(access.getSalonOwnerId(), actorId);
        }
        // SALON_ADMIN (or any other role reaching this branch): admin's salon assignment isn't in
        // the JWT, so the 2nd query inside hasManagementAccess is unavoidable.
        return hasManagementAccess(access.getSalonId(), actorId, actorRole);
    }

    /**
     * Returns true iff the actor has management authority over the given booking.
     *
     * <p>Uses the lightweight {@code findViewAccessById} projection (3 UUID columns,
     * no entity graph) instead of {@code findByIdWithFullGraph} (6-join entity load),
     * eliminating the redundant full-graph fetch that would otherwise occur on every
     * {@code @PreAuthorize} SpEL evaluation before the service method loads the same
     * booking again.
     *
     * <p>Authorization rule (mirrors {@link #isAuthorizedToManageBooking}):
     * <ul>
     *   <li>{@code salonOwnerUserId != null} — salon booking: actor must be the salon owner.</li>
     *   <li>{@code salonOwnerUserId == null} — independent master booking: actor must be the master's user.</li>
     * </ul>
     * {@code ROLE_SALON_MASTER} is rejected immediately (no DB round-trip).
     */
    public boolean canManageBooking(Authentication auth, UUID bookingId) {
        boolean isSalonMaster = auth.getAuthorities().stream()
                .anyMatch(a -> a.getAuthority().equals("ROLE_SALON_MASTER"));
        if (isSalonMaster) return false;
        UUID actorId = principalId(auth);
        return bookingRepository.findViewAccessById(bookingId).map(v -> {
            if (v.salonOwnerUserId() != null) {
                return v.salonOwnerUserId().equals(actorId);
            }
            // V157 / phase 294 D1 — masterUserId is null for a DETACHED master. Latent today only
            // because findViewAccessById still INNER-joins bm.user (so such a row never reaches
            // here), and that join is documented as the next thing to relax — guard now, so the
            // relaxation is a one-line repository edit rather than three fresh NPEs (2026-09 audit
            // finding 7). A booking whose provider account no longer exists confers authority on
            // nobody: fail CLOSED.
            return v.masterUserId() != null && v.masterUserId().equals(actorId);
        }).orElse(false);
    }

    public boolean canViewBooking(Authentication auth, UUID bookingId) {
        UUID actorId = principalId(auth);
        // Finding 2: role is derived from the SecurityContext (set by JwtAuthenticationFilter)
        // instead of from a cross-entity DB join, eliminating the Cartesian product.
        Role actorRole = roleFromAuthentication(auth);
        return bookingRepository.findViewAccessById(bookingId)
                .map(v -> isViewAuthorized(actorRole, actorId, v.clientUserId(), v.masterUserId(),
                        v.masterIsActive(), v.salonOwnerUserId()))
                .orElse(false);
    }

    /**
     * The pure booking-view decision {@link #canViewBooking} evaluates over a
     * {@link com.beautica.booking.repository.BookingViewAccess} projection — extracted (audit-fix
     * cycle 1, phase 334 finding 2) so {@code NotificationViewAssembler} can reuse the IDENTICAL
     * rule over its own already-batch-loaded {@code Booking} entity graph instead of maintaining a
     * hand-written copy that can silently drift from this one. No DB access — every fact the
     * decision needs is a parameter.
     *
     * <p><b>Decision table (verbatim from {@code canViewBooking}, unchanged by this extraction):</b>
     * <ul>
     *   <li>{@code salonOwnerUserId == actorId} → admitted, any role (in practice only reachable by
     *       {@code SALON_OWNER} — see {@code isAuthorizedToManageBooking}'s ID-based reasoning for
     *       why no other role can satisfy this compare). Salon activity and the performing master's
     *       {@code isActive} are NOT consulted — a salon owner keeps view over a booking whose
     *       master has since been deactivated.</li>
     *   <li>{@code masterUserId == actorId && actorRole != SALON_MASTER} → admitted (the
     *       {@code INDEPENDENT_MASTER} arm, and the {@code SALON_OWNER}-type master's own booking,
     *       already caught by the branch above). {@code masterIsActive} is NOT consulted here.</li>
     *   <li>{@code actorRole == CLIENT} → {@code clientUserId == actorId} (null-safe: a guest/LINK
     *       booking has no client).</li>
     *   <li>{@code actorRole == SALON_MASTER} → {@code masterIsActive && masterUserId == actorId} —
     *       the ONLY branch that reads {@code masterIsActive}, so a deactivated stylist loses view
     *       of bookings they used to perform.</li>
     *   <li>{@code SALON_ADMIN} → excluded from THIS predicate; no branch above admits it
     *       ({@link #enforceCanViewBooking} admits an assigned admin via {@code hasManagementAccess},
     *       phase 356). Do NOT widen this method to admit {@code SALON_ADMIN} — {@code NotificationViewAssembler} grants
     *       admin visibility itself, via a live "still assigned to this salon" check that has no
     *       equivalent here (see that class's {@code isVisible}/{@code managesSalon}), exactly the
     *       divergence {@link #isAuthorizedToManageBooking}'s javadoc already documents between
     *       "view" and "provider-action" authority.</li>
     * </ul>
     *
     * <p><b>{@code NotificationViewAssembler} applies EXTRA, feed-specific liveness conditions on
     * TOP of this predicate's result</b> (never by narrowing the predicate itself, which would
     * change {@code canViewBooking}'s existing behaviour for every other caller): the feed also
     * requires an {@code INDEPENDENT_MASTER}/{@code SALON_MASTER} recipient's master to be
     * currently active, and a {@code SALON_OWNER} recipient's salon to be currently active —
     * neither of which this method checks on those arms. See that class's {@code isVisible}.
     */
    public boolean isViewAuthorized(
            Role actorRole, UUID actorId, UUID clientUserId, UUID masterUserId,
            boolean masterIsActive, UUID salonOwnerUserId) {
        if (salonOwnerUserId != null && salonOwnerUserId.equals(actorId)) {
            return true;
        }
        if (masterUserId != null && masterUserId.equals(actorId) && actorRole != Role.SALON_MASTER) {
            return true;
        }
        if (actorRole == Role.CLIENT) {
            return clientUserId != null && clientUserId.equals(actorId);
        }
        if (actorRole == Role.SALON_MASTER) {
            return masterIsActive && masterUserId != null && masterUserId.equals(actorId);
        }
        return false;
    }

    /**
     * Shared provider-authority predicate underlying booking completion, no-show, and
     * provider-initiated cancellation (Phase 18.4 completion; Phase 24.2 decline/not-complete).
     * An {@code INDEPENDENT_MASTER}-type booking is authorized by the master's own user; a
     * salon-type booking (SALON_OWNER-type or SALON_MASTER-type master) resolves via
     * {@link #hasManagementAccess}, which admits BOTH the salon owner (by ownership) AND the
     * assigned {@code SALON_ADMIN} (by salon assignment).
     *
     * <p><strong>Intentional divergence from {@link #isAuthorizedToManageBooking}</strong> (used
     * only by {@link #enforceCanViewBooking} now): that predicate deliberately excludes
     * {@code SALON_ADMIN}. Do NOT broaden {@code isAuthorizedToManageBooking} to match this one.
     */
    private boolean hasProviderAuthorityOverBooking(
            boolean independentMasterBooking, UUID masterUserId, UUID salonId, UUID actorId, Role actorRole) {
        return hasProviderAuthorityOverRow(independentMasterBooking, masterUserId, salonId, actorId,
                sid -> hasManagementAccess(sid, actorId, actorRole));
    }

    /**
     * The single kernel of every provider-authority predicate in this class — every shape funnels
     * through it, so no two of them can drift apart.
     *
     * <p>The only thing callers vary is HOW salon management access is answered: the ordinary form
     * issues {@link #hasManagementAccess} (a statement per call), the cascade form
     * ({@link #enforceCanManageAppointment(UUID, UUID, Map)}) answers it from a call-scoped memo.
     * Everything that decides the result — the independent-master arm, the {@code salonId != null}
     * guard, the conjunct order — lives here and is shared verbatim.
     *
     * <p><b>Phase 355</b> — the page-scoped batched form
     * ({@link #filterBookingIdsWithProviderAuthority(Role, UUID, List)}) also funnels through here
     * again, for the {@code providerCanReviewClient} listing flag. This kernel is untouched and gates
     * complete / not-complete / decline / reschedule / review for owner and admin alike.
     *
     * <p>Named distinctly rather than overloading {@code hasProviderAuthorityOverBooking}: with a
     * {@code Predicate} and a {@link Role} in the same trailing position, a {@code null} literal at
     * a call site would be an ambiguous reference.
     *
     * <p><b>The {@code salonId != null} conjunct below is UNREACHABLE as the code stands, and is
     * kept deliberately (the unreachable-conjunct comment-accuracy finding, PR #129 audit
     * 2026-09-20 — the comment that used to sit here claimed it was
     * "pinned by the per-row cases above", which was never true; no test covers it, and none is
     * owed).</b> Verified over every live entry point:
     * <ul>
     *   <li>Six call sites derive the flag as {@code v.salonId() == null} —
     *       {@link #enforceCanManageAppointment} (twice, once via {@link AppointmentAuthorityKey}
     *       and once via the memoized cascade), the three {@code findCompletionAccessById}
     *       predicates, and {@link #filterBookingIdsWithProviderAuthority}. For all six,
     *       {@code independentMasterBooking == false} IMPLIES {@code salonId != null}, so the
     *       first arm has already returned by the time a null could reach here.</li>
     *   <li>The entity overload {@link #hasProviderAuthorityOverBooking(UUID, Booking)} passes
     *       {@code (true, …, null, …)} for an {@code INDEPENDENT_MASTER} and otherwise returns
     *       {@code false} on {@code salon == null} BEFORE calling in at all.</li>
     * </ul>
     * Do NOT delete it. A fail-closed null check in the one kernel every provider-authority
     * predicate funnels through costs a pointer comparison and is the difference between a future
     * seventh caller getting {@code false} and getting an NPE inside a {@code @PreAuthorize} SpEL
     * evaluation — which surfaces as a 500, not a 403. Do NOT write a test for it either: the only
     * way to reach it is to construct an argument combination no caller can produce, which would
     * pin the test's own fixture rather than any production behaviour.
     */
    private boolean hasProviderAuthorityOverRow(
            boolean independentMasterBooking, UUID masterUserId, UUID salonId, UUID actorId,
            Predicate<UUID> managementAccess) {
        if (independentMasterBooking) {
            return masterUserId != null && masterUserId.equals(actorId);
        }
        // Defensive, and provably unreachable today — see this method's javadoc for the
        // caller-by-caller proof and for why it stays anyway.
        return salonId != null && managementAccess.test(salonId);
    }

    /**
     * Identifier-only read of the account behind a master, or {@code null} when the master is
     * DETACHED (V157 / phase 294 D1 — the staff {@code users} row was hard-deleted and only the
     * historical name stub survives).
     *
     * <p>Every caller compares the result against a non-null {@code actorId}, so {@code null} is
     * inherently fail-closed: a booking whose provider account no longer exists confers provider
     * authority on nobody. Identifier-only discipline — the
     * {@code getId()} hop is served off the uninitialised proxy without a statement.
     */
    @Nullable
    private static UUID masterUserId(Master master) {
        User masterUser = master.getUser();
        return masterUser == null ? null : masterUser.getId();
    }

    /**
     * Entity-based wrapper of {@link #hasProviderAuthorityOverBooking} for the {@code enforce*}
     * guards.
     *
     * <p><b>Perf finding 5 (track 24.7 audit), CORRECTED by the phase-242 audit.</b> The original
     * text claimed every caller loads the booking via
     * {@code BookingRepository#findByIdWithFullGraph}, "which {@code LEFT JOIN FETCH}es
     * {@code m.salon s} — so a {@code SALON_OWNER} actor can be authorized purely in memory, with
     * zero extra round trip". <b>That is no longer true.</b> Phase 242 re-pointed that fetch join
     * to {@code b.salon} (the booking's own salon snapshot, which is what the detail response
     * renders), so {@code m.salon} — the association {@code master.getSalon()} below resolves — is
     * NOT fetched by any caller's graph.
     *
     * <p>What actually holds now: the in-memory shortcut survives only while
     * {@code bookings.salon_id == masters.salon_id}, the production-normal shape. There the FKs
     * coincide, so {@code master.getSalon()} resolves to the {@code Salon} the graph already
     * materialised from {@code b.salon} in the persistence context and costs nothing. The moment
     * they diverge — the master has rotated to another salon since the booking, or has gone
     * independent — {@code master.getSalon()} is an uninitialised proxy and the {@code getOwner()}
     * PROPERTY read below initialises it with a standalone {@code SELECT ... FROM salons}. That is
     * a real load on an authorization path, measured at 3 &rarr; 4 statements
     * ({@code BookingPriceRangeContractIT#OWNER_DETAIL_STATEMENTS_ROTATED}). Do NOT read the
     * paragraph below as licence to "optimise away" a load that is genuinely being paid.
     * The {@code SALON_ADMIN} case falls back to {@link #hasManagementAccess}, a further DB query,
     * because the admin's assigned-salon id genuinely is not present in any loaded graph.
     *
     * <p><b>{@code s.owner} is deliberately NOT fetched</b>, and this check does not need it to be.
     * Note precisely what is free and what is not: {@code getSalon().getOwner()} is a property read
     * that INITIALISES the {@code Salon} proxy; only the trailing {@code .getId()} on the resulting
     * {@code User} proxy is the identifier read Hibernate serves without a statement. Since
     * {@code Salon.owner} is a {@code nullable = false} {@code @ManyToOne(LAZY)} that proxy always
     * exists. So fetching {@code s.owner} would hydrate a full {@code User} row
     * ({@code password_hash} included) to answer a question already answered by the FK sitting in
     * the {@code salons} row that has to be materialised anyway. Do not "restore" the fetch join
     * for this method's benefit — see {@code BookingRepository#findByIdWithFullGraph}.
     *
     * <p>Evaluation is branch-local: the in-memory owner comparison runs first and short-circuits
     * on a match; {@link #hasManagementAccess} is invoked only when it does not, so this never
     * unconditionally pays for both checks (the eager-evaluation bug this replaces).
     *
     * <p><b>Public since the {@code providerCanReviewClient} viewer-aware DTO field</b> (extends
     * Phase 27.5): {@code BookingService#getBooking} calls this directly, non-throwing, to
     * pre-compute whether the CURRENT viewer has provider review-authority over the booking being
     * fetched — the exact same predicate {@link #enforceCanReviewClient} throws on, reused rather
     * than re-derived so the two can never diverge. The booking is already loaded once by that
     * caller (via {@code findByIdWithFullGraph}), so this remains a zero-extra-query call on the
     * SALON_OWNER branch, same as every other caller of this overload.
     */
    public boolean hasProviderAuthorityOverBooking(UUID actorId, Booking booking) {
        Master master = booking.getMaster();
        if (master.getMasterType() == MasterType.INDEPENDENT_MASTER) {
            // V157 / phase 294 D1 — null on a detached master; compared against a non-null actorId
            // downstream, so it can never match. Fail closed.
            return hasProviderAuthorityOverBooking(true, masterUserId(master), null, actorId, null);
        }
        Salon salon = master.getSalon();
        if (salon == null) {
            return false;
        }
        if (salon.getOwner() != null && salon.getOwner().getId().equals(actorId)) {
            return true;
        }
        // Not the (in-memory) owner — fall back to the DB-backed check, which also covers the
        // assigned SALON_ADMIN case the loaded graph cannot answer.
        return hasManagementAccess(salon.getId(), actorId, roleFromCurrentAuthentication());
    }

    /**
     * Service-layer provider-authority guard for the per-service visit transitions
     * ({@code AppointmentTransitionService#declineAppointmentItem} / {@code #completeAppointmentItem} /
     * {@code #rescheduleAppointmentItem}; the whole-visit ones were removed in phase 475), evaluated via the lightweight {@link BookingCompletionAccess}
     * projection — the same projection {@link #canRescheduleAppointment} uses — instead of a full
     * {@code Booking} entity load.
     *
     * <p><b>Cycle-3 audit finding 1.</b> The pre-lock authorization check in those three methods must
     * run BEFORE {@code AppointmentTransitionService#lockHeaderForWholeVisitTransition} without
     * loading a {@code Booking} entity into the persistence context — an entity loaded here would
     * make the SUBSEQUENT post-lock item reload return the SAME stale cached instance instead of a
     * fresh read (Hibernate's identity-map reconciliation never overwrites an already-managed
     * entity's fields from a later query's resultset), silently defeating the "fresh snapshot after
     * the lock" invariant {@code AppointmentCrossPathTransitionConcurrencyIT} depends on. A projection
     * query never touches the entity manager, so it cannot poison that later, genuinely-fresh load.
     *
     * <p>No existence oracle: a missing appointment id and an itemless/foreign one both resolve to an
     * empty projection list, mapped to the same 403 as a genuine authorization failure — mirroring
     * {@link #canRescheduleAppointment}'s missing-visit handling.
     *
     * <p><b>Does not trust the single-master invariant.</b> A visit is single-master only by
     * construction of today's writers ({@code VisitPlanner.planChainedItems} resolves every chained
     * item off one {@code Master}) — there is no DB constraint behind it (see
     * {@link BookingRepository#findAllCompletionAccessByAppointmentId}'s Javadoc). This method
     * therefore fetches EVERY item's {@code (masterUserId, salonId)} pair via
     * {@link BookingRepository#findAllCompletionAccessByAppointmentId} and requires provider
     * authority over ALL of them; a single disagreeing row denies the whole call, with no
     * distinguishable error from any other authorization failure. Cheap regardless of the row
     * count: a visit is capped at {@code SlotCalculationService.MAX_SERVICES_PER_VISIT} (10 rows,
     * §E-3). {@link #canRescheduleAppointment} applies the exact same all-rows guard.
     *
     * @throws ForbiddenException the appointment does not exist, has no items, or the actor lacks
     *                            provider authority over any one of its items' masters (403)
     */
    public void enforceCanManageAppointment(UUID actorUserId, UUID appointmentId) {
        List<BookingCompletionAccess> access =
                bookingRepository.findAllCompletionAccessByAppointmentId(appointmentId);
        if (access.isEmpty()) {
            throw new ForbiddenException("Access denied");
        }
        Role actorRole = roleFromCurrentAuthentication();
        if (!allRowsAuthorized(access, actorUserId,
                sid -> hasManagementAccess(sid, actorUserId, actorRole))) {
            throw new ForbiddenException("Access denied");
        }
    }

    /**
     * The shared per-visit authorization kernel behind every {@code enforceCanManageAppointment*}
     * overload (2-arg, memo-carrying 3-arg, and the batched {@link #enforceCanManageAppointments})
     * — extracted (perf MEDIUM, phase 337 cycle-2 audit) so the batched form can reuse the EXACT
     * same decision logic rather than re-implementing it, and so the three overloads can never
     * silently drift apart on what "authorized for a visit" means.
     *
     * <p>Perf finding 2 (2026-09 audit), preserved verbatim by this extraction: a visit's items
     * share the same {@code (masterUserId, salonId)} by construction — {@code
     * VisitPlanner.planChainedItems} resolves every chained item off one {@code Master} — so K items
     * previously issued K identical management-access statements for the SAME salon/actor. Deduping
     * the {@code (independent-master flag, masterUserId, salonId)} triple before the per-row check
     * collapses that to one statement per DISTINCT combination — normally 1, never fewer than the
     * "no DB constraint, don't trust single-master" guarantee requires: a mixed-master visit still
     * gets its own authority check per distinct master/salon, so {@code allMatch}'s result is
     * bit-for-bit identical to the undeduped form, just cheaper to compute.
     *
     * @param access         one visit's own {@link BookingCompletionAccess} rows — NEVER a mix of
     *                        rows from more than one appointment; the caller is responsible for that
     *                        grouping (see {@link #enforceCanManageAppointments}'s Javadoc)
     * @param managementAccess how the salon arm resolves {@code hasManagementAccess} for this
     *                        call — a direct statement for the 2-arg overload, a call-scoped memo
     *                        lookup for the memo-carrying overloads
     */
    private boolean allRowsAuthorized(
            List<BookingCompletionAccess> access, UUID actorUserId, Predicate<UUID> managementAccess) {
        return access.stream()
                .map(v -> new AppointmentAuthorityKey(v.salonId() == null, v.masterUserId(), v.salonId()))
                .distinct()
                .allMatch(k -> hasProviderAuthorityOverRow(
                        k.independentMasterBooking(), k.masterUserId(), k.salonId(), actorUserId, managementAccess));
    }

    /**
     * Cascade-scoped overload of {@link #enforceCanManageAppointment(UUID, UUID)} (perf finding 2,
     * 2026-09 re-audit) — used by {@code AppointmentTransitionService#declineAppointmentItems}'s
     * memo-carrying sibling, called from {@code BookingService
     * #declineFutureConfirmedBookingsForSalonClosure}'s appointment-visit loop.
     *
     * <p><b>The bug this closes.</b> {@link #enforceCanManageAppointment(UUID, UUID)}'s own
     * {@link AppointmentAuthorityKey} dedup only collapses duplicate authority checks WITHIN one
     * appointment's items — a salon-wide closure cascade calls this method once per appointment-
     * visit, and every visit shares the same {@code (actorId, salonId)} SALON_OWNER pair (one
     * salon is being deleted, one owner is deleting it), so the {@code
     * salonRepository.existsByIdAndOwnerId} statement {@link #hasManagementAccess(UUID, UUID, Role)}
     * issues for that pair was being repeated once per visit — O(distinct appointment-visits)
     * identical EXISTS checks for an answer that cannot change mid-cascade (the whole cascade runs
     * inside ONE transaction).
     *
     * <p>Identical authorization DECISION to the 2-arg overload — same projection, same per-visit
     * {@link AppointmentAuthorityKey} dedup, same {@link #hasProviderAuthorityOverRow} kernel. The
     * only difference is that the SALON_OWNER branch routes through {@code managementAccessMemo}
     * instead of calling {@code salonRepository.existsByIdAndOwnerId} directly, so a caller sharing
     * ONE map instance across multiple calls to this overload pays that statement at most once per
     * distinct {@code salonId} for the whole cascade, not once per visit.
     *
     * <p><b>Deliberately NOT a shared core with the 2-arg overload.</b> That overload's own per-call
     * dedup is keyed on {@link AppointmentAuthorityKey}, which also varies on {@code masterUserId} —
     * a mixed-master, same-salon visit calls {@code existsByIdAndOwnerId} once per distinct master
     * under THAT overload today, and this fix must not silently change that overload's own,
     * already-audited query count for every other caller. Keeping the two implementations separate
     * (rather than threading an optional memo through one shared method) guarantees the untouched
     * overload's behaviour — including its statement count — is bit-for-bit unchanged by this fix.
     *
     * @param managementAccessMemo call-scoped memo of the SALON_OWNER ownership answer, keyed by
     *                              {@link MemoKey} (security finding, 2026-09 re-audit — Finding
     *                              B: keyed on {@code (actorId, salonId)} together, never on bare
     *                              {@code salonId}, so a memo instance can never be shared across
     *                              two different actors and answer the SECOND actor's ownership
     *                              question with the FIRST actor's cached result — see
     *                              {@link MemoKey}'s own Javadoc) — the caller MUST create one
     *                              fresh, mutable map per top-level cascade call and MUST NEVER
     *                              retain or reuse it beyond that call. A memo that outlived its
     *                              call would be a genuine authorization bug: it could serve a
     *                              stale ownership answer to a later, unrelated decision for the
     *                              same actor (e.g. after a salon ownership transfer committed in
     *                              a LATER transaction). This is deliberately narrower than — and
     *                              never reuses — {@link ActorSalonAssignmentMemo}'s
     *                              request-lifetime scope: that class also degrades to a plain
     *                              read when no HTTP request is bound to the thread, which is
     *                              exactly the shape of every direct-service-call test/IT for this
     *                              cascade, so it would silently fail to memoize anything in
     *                              exactly the case this fix targets.
     */
    public void enforceCanManageAppointment(
            UUID actorUserId, UUID appointmentId, Map<MemoKey, Boolean> managementAccessMemo) {
        List<BookingCompletionAccess> access =
                bookingRepository.findAllCompletionAccessByAppointmentId(appointmentId);
        if (access.isEmpty()) {
            throw new ForbiddenException("Access denied");
        }
        Role actorRole = roleFromCurrentAuthentication();
        if (!allRowsAuthorized(access, actorUserId,
                sid -> memoizedManagementAccess(sid, actorUserId, actorRole, managementAccessMemo))) {
            throw new ForbiddenException("Access denied");
        }
    }

    /**
     * Batched sibling of {@link #enforceCanManageAppointment(UUID, UUID, Map)} (perf MEDIUM, phase
     * 337 cycle-2 audit) — authorizes MANY appointment-visits with O(1) statements instead of the
     * memo-carrying overload's O(V) (one {@code findAllCompletionAccessByAppointmentId} statement
     * per distinct appointment-visit).
     *
     * <p>Used by {@code BookingService#declineFutureConfirmed}'s owner-initiated cascades ({@code
     * declineFutureConfirmedBookingsForSalonClosure}/{@code
     * declineFutureConfirmedBookingsForMasterRemoval}), which previously called the single-id
     * memo-carrying overload once per appointment-visit in a
     * {@code for (List<SalonClosureBookingCandidate> visit : byVisit.values())} loop. {@link
     * BookingRepository#findAllCompletionAccessByAppointmentId}'s own per-visit dedup (perf finding
     * 2 above) already collapsed the management-access statement count to one per distinct salon —
     * this fix collapses the REMAINING per-visit projection query itself, via {@link
     * BookingRepository#findAllCompletionAccessByAppointmentIds}'s single {@code IN (...)} query.
     *
     * <p><b>Security-critical — semantics are IDENTICAL to calling the single-id overload once per
     * {@code appointmentIds} entry.</b> The batched projection carries each row's OWN {@code
     * appointmentId} ({@link AppointmentCompletionAccess}), so the very first step here is to
     * regroup the flat result set back into one row list PER appointment — an appointment's
     * authority is derived from ONLY its own rows, never a sibling's, exactly as the single-id
     * overload derives it from only the rows a single {@code appointmentId} query would have
     * returned. Each per-appointment row list is then handed to the exact same {@link
     * #allRowsAuthorized} kernel the single-id overloads use — not a re-implementation of the rule,
     * the SAME method. An {@code appointmentId} that is missing, itemless, or otherwise foreign
     * contributes no rows to the batched result set and is treated identically to the single-id
     * overload's {@code access.isEmpty()} branch: a {@link ForbiddenException}, never a silently
     * skipped id. Validation is fail-fast, not exhaustive: this method throws on the FIRST
     * unauthorized or missing {@code appointmentId} it hits, in {@code appointmentIds}' iteration
     * order, and does not check the remaining ids in the set. That is still safe for the caller —
     * this method either returns normally (every id authorized) or throws before returning, and the
     * caller only proceeds to {@code AppointmentTransitionService#declineAppointmentItemsBulk} after
     * a normal return, so a failure on any one id — first or last — always precedes the bulk write.
     *
     * @param managementAccessMemo same call-scoped memo contract as the single-id overload — see
     *                              its Javadoc; the caller passes the SAME map instance it already
     *                              seeds/reuses across the whole cascade
     * @throws ForbiddenException any one of {@code appointmentIds} is not manageable by the actor,
     *                             including an id that returns no rows at all (403)
     */
    public void enforceCanManageAppointments(
            UUID actorUserId, Collection<UUID> appointmentIds, Map<MemoKey, Boolean> managementAccessMemo) {
        if (appointmentIds.isEmpty()) {
            return;
        }
        List<AppointmentCompletionAccess> access =
                bookingRepository.findAllCompletionAccessByAppointmentIds(appointmentIds);
        Map<UUID, List<BookingCompletionAccess>> rowsByAppointmentId = access.stream()
                .collect(Collectors.groupingBy(
                        AppointmentCompletionAccess::appointmentId,
                        Collectors.mapping(
                                v -> new BookingCompletionAccess(v.masterUserId(), v.salonId()),
                                Collectors.toList())));
        Role actorRole = roleFromCurrentAuthentication();
        for (UUID appointmentId : appointmentIds) {
            List<BookingCompletionAccess> visitRows = rowsByAppointmentId.get(appointmentId);
            if (visitRows == null || visitRows.isEmpty()) {
                throw new ForbiddenException("Access denied");
            }
            if (!allRowsAuthorized(visitRows, actorUserId,
                    sid -> memoizedManagementAccess(sid, actorUserId, actorRole, managementAccessMemo))) {
                throw new ForbiddenException("Access denied");
            }
        }
    }

    /**
     * Dedup/memo key for {@link #enforceCanManageAppointment(UUID, UUID, Map)}'s call-scoped
     * SALON_OWNER ownership memo (security finding, 2026-09 re-audit — Finding B). Keyed on BOTH
     * {@code actorId} and {@code salonId}, deliberately: the ownership answer this memo caches
     * ({@code salonRepository.existsByIdAndOwnerId(salonId, actorId)}) depends on both, so a map
     * keyed on {@code salonId} alone would let a caller who shares ONE memo instance across two
     * different actors silently inherit the FIRST actor's cached answer for the SECOND actor's
     * identical-{@code salonId} question — a real authorization bypass, not merely a cache-key
     * cosmetic. Not reachable today (the only caller, {@code
     * BookingService#declineFutureConfirmedBookingsForSalonClosure}, creates one fresh map per
     * call and never shares it across actors), but the type itself should make that bug
     * unrepresentable rather than merely unreached by today's one caller.
     */
    public record MemoKey(UUID actorId, UUID salonId) {}

    /**
     * The SALON_OWNER branch of {@link #hasManagementAccess(UUID, UUID, Role)}, routed through a
     * caller-owned memo (perf finding 2, 2026-09 re-audit) — see
     * {@link #enforceCanManageAppointment(UUID, UUID, Map)}'s Javadoc for the memo's contract.
     * Every other role is unaffected by this memo: {@code SALON_ADMIN} already has its own
     * request-scoped memo ({@link ActorSalonAssignmentMemo}), and any other role short-circuits to
     * {@code false} with no query at all, exactly as {@link #hasManagementAccess(UUID, UUID, Role)}
     * does today.
     */
    private boolean memoizedManagementAccess(
            UUID salonId, UUID actorId, Role actorRole, Map<MemoKey, Boolean> managementAccessMemo) {
        if (actorRole != Role.SALON_OWNER) {
            return hasManagementAccess(salonId, actorId, actorRole);
        }
        MemoKey key = new MemoKey(actorId, salonId);
        return managementAccessMemo.computeIfAbsent(
                key, k -> salonRepository.existsByIdAndOwnerId(k.salonId(), k.actorId()));
    }

    /**
     * Dedup key for {@link #enforceCanManageAppointment}'s batched authority check (perf finding 2,
     * 2026-09 audit) — two {@link BookingCompletionAccess} rows collapse to one authority check iff
     * they agree on all three fields, i.e. would have produced the exact same
     * {@link #hasProviderAuthorityOverBooking(boolean, UUID, UUID, UUID, Role)} call.
     */
    private record AppointmentAuthorityKey(boolean independentMasterBooking, UUID masterUserId, UUID salonId) {}

    /**
     * Service-layer completion guard (Phase 18.4) — the entity-based twin of
     * {@link #canCompleteBooking}. See {@link #hasProviderAuthorityOverBooking(UUID, Booking)}
     * for the shared predicate.
     */
    public void enforceCanCompleteBooking(UUID actorUserId, Booking booking) {
        if (!hasProviderAuthorityOverBooking(actorUserId, booking)) {
            throw new ForbiddenException("Access denied");
        }
    }

    /**
     * Service-layer provider-cancellation guard (Phase 24.2) — the entity-based twin of
     * {@link #canCancelBooking}, backing {@code declineBooking} and the cascades' batched declines
     * ({@code BookingService#assertBatchDeclinePreconditions}).
     * Same predicate as {@link #enforceCanCompleteBooking}: an actor trusted to mark a visit
     * completed is trusted to cancel one or mark a no-show (decisions D1/D2).
     */
    public void enforceCanCancelBooking(UUID actorUserId, Booking booking) {
        if (!hasProviderAuthorityOverBooking(actorUserId, booking)) {
            throw new ForbiddenException("Access denied");
        }
    }

    /**
     * SpEL {@code @PreAuthorize} completion predicate (Phase 18.4), mirroring
     * {@link #canManageBooking} but on the lightweight {@link BookingCompletionAccess} projection
     * (which carries the booking's {@code salonId}) so a {@code SALON_ADMIN} assigned to the
     * booking's salon is admitted — see {@link #enforceCanCompleteBooking} for the intentional
     * divergence from the manage predicate.
     *
     * <p>Role fast path: {@code SALON_MASTER} (read-only) and {@code CLIENT} can never complete a
     * booking, so they are rejected immediately with no DB round-trip (timing-oracle hygiene).
     * A missing booking maps to {@code false} (403, no existence oracle).
     */
    public boolean canCompleteBooking(Authentication auth, UUID bookingId) {
        boolean cannotComplete = auth.getAuthorities().stream().anyMatch(a ->
                a.getAuthority().equals("ROLE_SALON_MASTER")
                        || a.getAuthority().equals("ROLE_CLIENT"));
        if (cannotComplete) return false;
        UUID actorId = principalId(auth);
        Role actorRole = roleFromAuthentication(auth);
        return bookingRepository.findCompletionAccessById(bookingId)
                .map(v -> hasProviderAuthorityOverBooking(
                        v.salonId() == null, v.masterUserId(), v.salonId(), actorId, actorRole))
                .orElse(false);
    }

    /**
     * SpEL {@code @PreAuthorize} provider-cancellation predicate (Phase 24.2), backing
     * {@code PATCH /bookings/{id}/decline} and {@code PATCH /bookings/{id}/not-complete}.
     * Reuses the same {@link BookingCompletionAccess} projection and predicate as
     * {@link #canCompleteBooking} — see {@link #enforceCanCancelBooking} for why the two
     * actions share one authority shape.
     *
     * <p>Role fast path + missing-booking handling mirror {@link #canCompleteBooking} exactly.
     */
    public boolean canCancelBooking(Authentication auth, UUID bookingId) {
        boolean cannotCancel = auth.getAuthorities().stream().anyMatch(a ->
                a.getAuthority().equals("ROLE_SALON_MASTER")
                        || a.getAuthority().equals("ROLE_CLIENT"));
        if (cannotCancel) return false;
        UUID actorId = principalId(auth);
        Role actorRole = roleFromAuthentication(auth);
        return bookingRepository.findCompletionAccessById(bookingId)
                .map(v -> hasProviderAuthorityOverBooking(
                        v.salonId() == null, v.masterUserId(), v.salonId(), actorId, actorRole))
                .orElse(false);
    }

    /**
     * SpEL {@code @PreAuthorize} provider-reschedule predicate (Phase 27.2), backing the provider
     * arm of {@code PATCH /bookings/{id}/reschedule}'s union role check:
     * {@code hasRole('CLIENT') or (hasAnyRole(providers) and @authz.canRescheduleBooking(...))}.
     *
     * <p>Reuses the exact same {@link BookingCompletionAccess} projection and
     * {@link #hasProviderAuthorityOverBooking} predicate as {@link #canCancelBooking}/
     * {@link #canCompleteBooking} — mirrors them verbatim, including the role fast path and the
     * missing-booking handling.
     *
     * <p><b>Why this method never needs to special-case {@code ROLE_CLIENT}:</b> Spring SpEL
     * evaluates {@code hasRole('CLIENT') or (hasAnyRole(...) and @authz.canRescheduleBooking(...))}
     * left-to-right with short-circuiting {@code or} — for a CLIENT principal the left operand is
     * already {@code true}, so the right operand (and therefore this method) is never evaluated at
     * all. This method is only ever reached once {@code hasAnyRole('SALON_OWNER','SALON_ADMIN',
     * 'INDEPENDENT_MASTER')} has already narrowed the caller to a provider role, so rejecting
     * {@code ROLE_SALON_MASTER}/{@code ROLE_CLIENT} here (mirroring {@link #canCancelBooking}) is
     * purely defensive — the client path structurally never reaches this method.
     */
    public boolean canRescheduleBooking(Authentication auth, UUID bookingId) {
        boolean cannotReschedule = auth.getAuthorities().stream().anyMatch(a ->
                a.getAuthority().equals("ROLE_SALON_MASTER")
                        || a.getAuthority().equals("ROLE_CLIENT"));
        if (cannotReschedule) return false;
        UUID actorId = principalId(auth);
        Role actorRole = roleFromAuthentication(auth);
        return bookingRepository.findCompletionAccessById(bookingId)
                .map(v -> hasProviderAuthorityOverBooking(
                        v.salonId() == null, v.masterUserId(), v.salonId(), actorId, actorRole))
                .orElse(false);
    }

    /**
     * Service-layer provider-reschedule guard (Phase 27.2) — the entity-based twin of
     * {@link #canRescheduleBooking}, for {@code BookingService.rescheduleBooking}'s provider
     * branch to call after its own single load (mirrors {@link #enforceCanCancelBooking}/
     * {@link #enforceCanCompleteBooking}).
     */
    public void enforceCanRescheduleBooking(UUID actorUserId, Booking booking) {
        if (!hasProviderAuthorityOverBooking(actorUserId, booking)) {
            throw new ForbiddenException("Access denied");
        }
    }

    /**
     * SpEL {@code @PreAuthorize} provider-reschedule predicate for the VISIT-level analogue of
     * {@link #canRescheduleBooking}, backing the provider arm of
     * {@code PATCH /appointments/{id}/reschedule}'s union role check: {@code hasRole('CLIENT') or
     * (hasAnyRole(providers) and @authz.canRescheduleAppointment(...))}.
     *
     * <p><b>Does not trust the single-master invariant.</b> A visit is single-master only by
     * construction of today's writers ({@code VisitPlanner.planChainedItems} resolves every
     * chained item off one {@code Master}) — there is no DB constraint behind it (see {@link
     * BookingRepository#findAllCompletionAccessByAppointmentId}'s Javadoc). This method previously
     * read a single arbitrary row via a now-deleted {@code Limit.of(1)} overload and authorized
     * the whole visit off that one item's master — the exact bypass {@link
     * #enforceCanManageAppointment} was fixed against. It now fetches EVERY item's {@code
     * (masterUserId, salonId)} pair via {@link BookingRepository#findAllCompletionAccessByAppointmentId}
     * and requires provider authority over ALL of them; a single disagreeing row returns {@code
     * false}, indistinguishable from any other authorization failure (no existence oracle — a
     * missing/foreign/itemless appointment id also answers {@code false}). Cheap regardless of the
     * row count: a visit is capped at {@code SlotCalculationService.MAX_SERVICES_PER_VISIT} (10
     * rows, §E-3). Role fast path mirrors {@link #canRescheduleBooking} exactly.
     */
    public boolean canRescheduleAppointment(Authentication auth, UUID appointmentId) {
        boolean cannotReschedule = auth.getAuthorities().stream().anyMatch(a ->
                a.getAuthority().equals("ROLE_SALON_MASTER")
                        || a.getAuthority().equals("ROLE_CLIENT"));
        if (cannotReschedule) return false;
        UUID actorId = principalId(auth);
        Role actorRole = roleFromAuthentication(auth);
        List<BookingCompletionAccess> access =
                bookingRepository.findAllCompletionAccessByAppointmentId(appointmentId);
        if (access.isEmpty()) return false;
        return access.stream().allMatch(v ->
                hasProviderAuthorityOverBooking(v.salonId() == null, v.masterUserId(), v.salonId(), actorId, actorRole));
    }

    /**
     * SpEL {@code @PreAuthorize} predicate for {@code POST /client-reviews}.
     *
     * <p><b>B547 (REV-11, REV-D06)</b> — the INDEPENDENT_MASTER on their own booking, the salon's OWNER / assigned
     * ADMIN, or the SALON_MASTER who performed the booking may rate the client; one salon-side rating per booking is
     * enforced by {@code uq_client_reviews_booking} (REV-42). The decision is {@link #canRateClient}, the one helper
     * the entity form ({@link #canProviderReviewClient}) and the page-scoped form
     * ({@link #filterBookingIdsWithProviderAuthority}) also call, so the flag and the write cannot drift.
     *
     * <p><b>B546 1b</b> — the independent arm is derived from {@code masters.master_type} (as the entity form always
     * did), never from {@code salonId == null}: an INDEPENDENT_MASTER-typed master that still carries a salon id used
     * to see the CTA and get a 403 here, while the owner of that salon passed here and was denied by the service.
     *
     * <p>{@code ROLE_CLIENT} is rejected up front with no DB round trip. A missing booking maps to {@code false}
     * (403, no existence oracle).
     */
    public boolean canReviewClient(Authentication auth, UUID bookingId) {
        boolean isClient = auth.getAuthorities().stream().anyMatch(a -> a.getAuthority().equals("ROLE_CLIENT"));
        if (isClient) return false;
        UUID actorId = principalId(auth);
        Role actorRole = roleFromAuthentication(auth);
        return bookingRepository.findReviewAccessById(bookingId)
                .map(v -> canRateClient(actorRole, actorId,
                        v.masterType() == MasterType.INDEPENDENT_MASTER, v.masterUserId(), v.masterIsActive(),
                        v.salonId(), () -> Boolean.TRUE.equals(v.salonIsActive()),
                        sid -> hasManagementAccess(sid, actorId, actorRole)))
                .orElse(false);
    }

    /**
     * The ONE provider-to-client rating authority decision (B547 scope 1; B546 1b). Every form funnels through it:
     * <ul>
     *   <li>INDEPENDENT_MASTER-typed master: the master's own (live) account only;</li>
     *   <li>SALON_MASTER actor: only the performing master — {@code booking.master.user == actor}, the master row
     *       live and its salon live ({@code salons.is_active}); other salon masters get nothing (B547 D2);</li>
     *   <li>any other provider actor: owner / assigned admin of the master's salon, via the shared kernel
     *       {@link #hasProviderAuthorityOverRow} (completion's rule, BOOK-D08 unchanged).</li>
     * </ul>
     * {@code CLIENT} (and a missing role) is always {@code false}. {@code salonActive} is a supplier so the owner /
     * admin forms never pay for it.
     */
    private boolean canRateClient(
            @Nullable Role actorRole, UUID actorId, boolean independentMaster, @Nullable UUID masterUserId,
            boolean masterActive, @Nullable UUID liveSalonId, BooleanSupplier salonActive,
            Predicate<UUID> managementAccess) {
        if (actorRole == null || actorRole == Role.CLIENT || actorId == null) {
            return false;
        }
        if (actorRole == Role.SALON_MASTER) {
            return isLivePerformingSalonMaster(actorId, independentMaster, masterUserId, masterActive, liveSalonId,
                    salonActive);
        }
        return (!independentMaster || masterActive)
                && hasProviderAuthorityOverRow(independentMaster, masterUserId, liveSalonId, actorId, managementAccess);
    }

    /**
     * The {@code SALON_MASTER} arm of {@link #canRateClient}: the actor is the master's own account, the master row is
     * live, not independent-typed, and its salon is live. B570 also gates a salon master's client-rating delete on it
     * ({@code ClientReviewOwnership}), so rate and delete can never drift. Static and statement-free.
     */
    public static boolean isLivePerformingSalonMaster(UUID actorId, Master master) {
        Salon salon = master.getSalon();
        return isLivePerformingSalonMaster(actorId, master.getMasterType() == MasterType.INDEPENDENT_MASTER,
                masterUserId(master), master.isActive(), salon == null ? null : salon.getId(),
                () -> salon != null && salon.isActive());
    }

    private static boolean isLivePerformingSalonMaster(
            UUID actorId, boolean independentMaster, @Nullable UUID masterUserId, boolean masterActive,
            @Nullable UUID liveSalonId, BooleanSupplier salonActive) {
        return !independentMaster && liveSalonId != null && masterActive
                && actorId.equals(masterUserId) && salonActive.getAsBoolean();
    }

    /**
     * Entity form of {@link #canRateClient} (B547). Called by {@link #enforceCanReviewClient} (the 403) and by
     * {@code BookingService}'s detail-view {@code providerCanReviewClient} flag, so the flag and the permission can
     * never drift. The role comes from the {@code SecurityContext}; with no authenticated principal it fails closed.
     * The owner / admin arm is {@link #hasProviderAuthorityOverBooking(UUID, Booking)} (in-memory owner check first).
     */
    public boolean canProviderReviewClient(UUID actorUserId, Booking booking) {
        Role actorRole = currentRoleOrNull();
        if (actorRole == null || actorRole == Role.CLIENT) {
            return false;
        }
        Master master = booking.getMaster();
        Salon salon = master.getSalon();
        return canRateClient(actorRole, actorUserId,
                master.getMasterType() == MasterType.INDEPENDENT_MASTER, masterUserId(master), master.isActive(),
                salon == null ? null : salon.getId(), () -> salon != null && salon.isActive(),
                sid -> hasProviderAuthorityOverBooking(actorUserId, booking));
    }

    /**
     * Service-layer defense-in-depth guard — the entity-based twin of {@link #canReviewClient},
     * for {@code ClientReviewService.create} to call after its own single load. Throws on exactly
     * what {@link #canProviderReviewClient} answers {@code false} to. (Phase 355; reverses 320.)
     */
    public void enforceCanReviewClient(UUID actorUserId, Booking booking) {
        if (!canProviderReviewClient(actorUserId, booking)) {
            throw new ForbiddenException("Access denied");
        }
    }

    /**
     * Page-scoped batched form of {@link #canProviderReviewClient} for the {@code GET
     * /bookings/me} listing: of the supplied bookings (hydrated with {@code b.master} and {@code
     * m.user}), the ids the actor may rate the client of. At most ONE statement for the whole page
     * (owner: {@link SalonRepository#findIdsByIdInAndOwnerId} over the page's live salon ids;
     * admin: the memoised assigned-salon lookup) — never one per row (anti-bug §E).
     *
     * <p>Same decision as the per-row twin: the independent-master arm, plus the master's LIVE
     * salon being one the actor owns/administers; B547 — a {@code SALON_MASTER} gets the bookings they performed in a
     * live salon (no statement). {@code CLIENT} (and any other role) short-circuits to an empty set with no statement. Takes the role explicitly and
     * reads no {@code SecurityContext}, so it can be driven directly without one.
     */
    public Set<UUID> filterBookingIdsWithProviderAuthority(
            Role actorRole, UUID actorId, List<Booking> bookings) {
        if (actorRole != Role.SALON_OWNER && actorRole != Role.SALON_ADMIN
                && actorRole != Role.INDEPENDENT_MASTER && actorRole != Role.SALON_MASTER) {
            return Set.of();
        }
        Set<UUID> liveSalonIds = bookings.stream()
                .map(Booking::getMaster)
                .filter(m -> m.getMasterType() != MasterType.INDEPENDENT_MASTER)
                .map(AuthorizationService::liveSalonId)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
        Set<UUID> managedSalonIds = Set.of();
        if (!liveSalonIds.isEmpty()) {
            if (actorRole == Role.SALON_OWNER) {
                managedSalonIds = Set.copyOf(salonRepository.findIdsByIdInAndOwnerId(liveSalonIds, actorId));
            } else if (actorRole == Role.SALON_ADMIN) {
                managedSalonIds = actorSalonAssignmentMemo
                        .salonIdOf(actorId, () -> userRepository.findSalonIdById(actorId))
                        .filter(liveSalonIds::contains)
                        .map(Set::of)
                        .orElse(Set.of());
            }
        }
        Set<UUID> managed = managedSalonIds;
        return bookings.stream()
                .filter(b -> canRateClient(actorRole, actorId,
                        b.getMaster().getMasterType() == MasterType.INDEPENDENT_MASTER,
                        masterUserId(b.getMaster()),
                        b.getMaster().isActive(),
                        liveSalonId(b.getMaster()),
                        () -> b.getMaster().getSalon() != null && b.getMaster().getSalon().isActive(),
                        managed::contains))
                .map(Booking::getId)
                .collect(Collectors.toSet());
    }

    /**
     * As {@link #filterBookingIdsWithProviderAuthority(Role, UUID, List)}, role read from the
     * SecurityContext; fails closed (empty set, no statement) with no authenticated principal.
     */
    public Set<UUID> filterBookingIdsWithProviderAuthority(UUID actorId, List<Booking> bookings) {
        Role role = currentRoleOrNull();
        if (role == null) {
            return Set.of();
        }
        return filterBookingIdsWithProviderAuthority(role, actorId, bookings);
    }

    /** Identifier-only read of a master's LIVE salon id — never initialises the proxy. */
    @Nullable
    private static UUID liveSalonId(Master master) {
        Salon salon = master.getSalon();
        return salon == null ? null : salon.getId();
    }

    @Nullable
    private Role currentRoleOrNull() {
        try {
            return roleFromCurrentAuthentication();
        } catch (ForbiddenException e) {
            return null;
        }
    }

    /**
     * View-authorization guard for {@code GET /bookings/{id}} and {@code GET /appointments/{id}}.
     * Admits the union of three predicates: the booking's own CLIENT, the assigned
     * {@code SALON_MASTER}, and {@link #isAuthorizedToManageBooking} (the booking's
     * {@code INDEPENDENT_MASTER} or the owner of its master's salon).
     *
     * <p><b>Phase 242 audit, finding 1 (MEDIUM) — the client fast path runs FIRST, and that
     * ordering is load-bearing for cost, not for the decision.</b>
     * {@link #isAuthorizedToManageBooking} walks {@code master.getSalon().getOwner()} on every
     * non-{@code INDEPENDENT_MASTER} booking. {@code getOwner()} is a PROPERTY read, so it
     * INITIALISES the {@code Salon} proxy (only the subsequent {@code getId()} on the resulting
     * {@code User} proxy is the free identifier read). Phase 242 re-pointed
     * {@code BookingRepository#findByIdWithFullGraph} /
     * {@code #findByAppointmentIdWithGraph} to fetch {@code b.salon} instead of {@code m.salon},
     * so on a booking whose master has since rotated salons that walk now issues a standalone
     * {@code SELECT ... FROM salons WHERE id = ?}. Calling it unconditionally therefore charged the
     * OWNING CLIENT — the highest-volume viewer class of both endpoints — for hydrating the
     * master's LIVE salon, a row a client response never renders. The phase-242 commit message
     * described this as an owner-only cost; that was wrong.
     *
     * <p><b>Why reordering cannot change any authorization decision.</b> The admitted set is a
     * plain OR of three side-effect-free predicates over an already-loaded entity, so it is
     * order-independent by construction — no role gains or loses access, whatever the DB says
     * about it. The check that survives the reorder is the ROLE gate: a viewer who happens to sit
     * in {@code bookings.client_id} but does not carry {@code ROLE_CLIENT} is still not admitted
     * by this branch, exactly as before, and must earn access through
     * {@link #isAuthorizedToManageBooking} below. That probe now lives in
     * {@link #isOwningClientViewer} — extracted verbatim, same conjunct order, so
     * {@code BookingService} can reuse the identical classification instead of re-deriving it.
     *
     * <p><b>Why the {@code SALON_MASTER} branch deliberately stays BELOW the manage check.</b>
     * Its identity probe ({@code master.getUser().getId() == actorUserId}) is the same probe
     * {@link #isAuthorizedToManageBooking}'s {@code INDEPENDENT_MASTER} arm makes, so hoisting it
     * would force {@link #roleFromCurrentAuthentication} to run for an actor that today returns
     * from the manage arm without ever touching the {@code SecurityContext} — turning the direct
     * (non-HTTP) service calls in {@code BookingPriceRangeContractIT} into a
     * {@code ForbiddenException("Not authenticated")}. A {@code SALON_MASTER} viewer is orders of
     * magnitude rarer than a client, and their booking is salon-bound anyway, so the hoist would
     * buy little and widen the contract. The client probe carries no such overlap: it reads
     * {@code bookings.client_id}, which no manage predicate consults.
     *
     * <p><b>The {@code SALON_MASTER} branch LAPSES when that master is deactivated</b> — {@code
     * masters.is_active} is a conjunct here for the same reason it is one in {@link
     * #isPerformingMasterOfRow}, and it is FIRST for the same reason: a deactivated performer
     * short-circuits before the {@code SecurityContext} role read and before the identity compare.
     * {@code MasterService#deactivateMasterInternal} (reached by {@code DELETE
     * /masters/&#123;masterId&#125;}) flips that flag and NOTHING else — the staff {@code users}
     * row, its {@code SALON_MASTER} role and its login all survive, because {@code AuthService}
     * gates on {@code user.isActive()}, never on the master row. Without this conjunct a fired
     * stylist logging in on unexpired credentials kept READ access to every booking they ever
     * performed: {@link com.beautica.booking.dto.BookingDetailResponse} carries the client's name,
     * phone, price and service, so this is a standing PII export, not a stale CTA. The write leg
     * got its liveness conjunct in phase 316; this read leg was the asymmetric half left behind,
     * and it became HTTP-prominent the moment the mobile app gave {@code SALON_MASTER} a bookings
     * surface of its own.
     *
     * <p><b>Deliberately inlined rather than delegated to {@link #isPerformingMasterOfBooking}.</b>
     * The two predicates coincide today but answer different questions, and that method's javadoc
     * pins an invariant this call would break: {@code grep isPerformingMasterOfBooking} must stay
     * the complete answer to "where may a {@code SALON_MASTER} WRITE against a booking?". A read
     * gate calling it would put a read site in that grep's output. The conjunct order and the null
     * guard are copied verbatim from {@link #isPerformingMasterOfRow} so the two cannot disagree
     * about who the performing master is.
     *
     * <p><b>Phase 356 — assigned SALON_ADMIN.</b> {@link #isAuthorizedToManageBooking} excludes
     * {@code SALON_ADMIN}; this method admits an assigned, active admin through its own final leg
     * via {@link #hasManagementAccess(UUID, UUID)} (live assignment + {@code users.is_active}),
     * for an active performing master whose live salon equals the booking's own salon snapshot
     * (the salon board's filter), so a rotated master's old-salon history stays invisible to the
     * new salon's admin.
     *
     * <p><b>OWNER is unaffected.</b> The owner is admitted by {@link
     * #isAuthorizedToManageBooking} above, which never reaches this branch and carries no liveness
     * term — a salon owner keeps full view of a booking whose master has since been deactivated,
     * exactly as they keep complete/decline/reschedule over it (see {@link BookingReviewAccess}'s
     * javadoc for why that asymmetry is deliberate).
     */
    public void enforceCanViewBooking(UUID actorUserId, Booking booking) {
        if (isOwningClientViewer(actorUserId, booking)) {
            return;
        }
        if (isAuthorizedToManageBooking(actorUserId, booking)) {
            return;
        }
        // Fix M1: SALON_MASTER may only view their own bookings, not all bookings at the salon —
        // the previous salon-scoped check leaked other masters' client names and prices to every
        // master at the same salon.
        // V157 / phase 294 D1 — a detached master's booking is viewable by nobody through this leg.
        Master performer = booking.getMaster();
        if (performer.isActive()
                && roleFromCurrentAuthentication() == Role.SALON_MASTER
                && masterUserId(performer) != null
                && masterUserId(performer).equals(actorUserId)) {
            return;
        }
        // Phase 356 — an ASSIGNED, ACTIVE SALON_ADMIN may view a booking performed at their salon.
        // Liveness (still assigned + users.is_active) comes from hasManagementAccess; the performer
        // must be active and the salon is the master's LIVE one, so a detached/rotated master never
        // matches. Independent masters have no salon and can never match. The booking's own salon
        // snapshot must ALSO equal the master's live salon (the board filters on b.salon_id), so after
        // a rotation the new salon's admin cannot read the old salon's history.
        if (roleFromCurrentAuthentication() == Role.SALON_ADMIN
                && performer.isActive()
                && performer.getSalon() != null
                && booking.getSalon() != null
                && booking.getSalon().getId().equals(performer.getSalon().getId())
                && hasManagementAccess(performer.getSalon().getId(), actorUserId)) {
            return;
        }
        throw new ForbiddenException("Access denied");
    }

    /**
     * Phase 386 (user rule, 2026-10-22) - the audience for a GUEST booking's phone, decided EXPLICITLY by the acting
     * role of the current authentication, never by "passed {@link #enforceCanViewBooking}":
     * <ul>
     *   <li>{@code INDEPENDENT_MASTER} - yes (they are the performing master of their own link's bookings);</li>
     *   <li>{@code SALON_OWNER} and {@code SALON_ADMIN} - yes (the assigned, active admin is established by the view
     *       gate the caller has already passed);</li>
     *   <li>{@code SALON_MASTER} - NEVER, even as the performing master of that very booking;</li>
     *   <li>{@code CLIENT} and anything else - never.</li>
     * </ul>
     * Only the role half of the decision lives here; since GST-80 / CLI-D08 (2026-11-21) its one consumer is the
     * provider client card ({@code ClientPhonePolicy}) - booking detail carries no phone for any role.
     */
    public boolean isGuestPhoneAudience() {
        Role actorRole = roleFromCurrentAuthentication();
        return actorRole == Role.INDEPENDENT_MASTER
                || actorRole == Role.SALON_OWNER
                || actorRole == Role.SALON_ADMIN;
    }

    /**
     * Viewer classification: {@code true} iff the actor is the booking's OWN registered client,
     * reading it as a {@code CLIENT}. This is the exact probe {@link #enforceCanViewBooking}
     * hoisted to its first branch — extracted, not duplicated, so the two can never drift.
     *
     * <p><b>Free.</b> {@code getId()} on an unfetched {@code b.client} proxy is an identifier read
     * that issues no statement, so this costs nothing even where the caller's graph does not fetch
     * the client ({@code findByAppointmentIdWithGraph}). The role comes from the SecurityContext
     * (already resolved by {@code JwtAuthenticationFilter}), never a {@code userRepository}
     * round-trip.
     *
     * <p><b>Guest (LINK) bookings have a null client</b> (V89 {@code chk_bookings_guest_fields}) —
     * a CLIENT can never own one, so the null guard comes first rather than dereferencing
     * {@code getId()} on null (regression: that NPE'd into a 500 instead of the correct 403).
     *
     * <p><b>Conjunct order is load-bearing for the authentication contract, not for the result.</b>
     * {@link #roleFromCurrentAuthentication} throws {@code ForbiddenException("Not authenticated")}
     * when there is no {@code SecurityContext}, and it is evaluated LAST — only once the actor has
     * already been shown to sit in {@code bookings.client_id}. Any caller for whom this method
     * could throw is therefore a caller for whom {@link #enforceCanViewBooking} — which every
     * consumer runs first, on the same booking, with the same actor — has already thrown. Direct
     * (non-HTTP) service calls made by a provider actor with no {@code SecurityContext} (see
     * {@code BookingPriceRangeContractIT}) short-circuit on the id comparison and never reach the
     * role read, exactly as they do today.
     *
     * <p><b>Second consumer (phase-242 audit follow-up):</b>
     * {@code BookingService#computeProviderCanReviewClient} uses it as a negative gate, so an
     * owning-CLIENT viewer of {@code GET /bookings/{id}} no longer enters
     * {@link #hasProviderAuthorityOverBooking(UUID, Booking)} and no longer pays its
     * {@code master.getSalon().getOwner()} proxy-initialising walk. That gate cannot change the
     * flag's value: when this method is {@code true} the actor is {@code bookings.client_id}, a
     * row {@code BookingService}/{@code AppointmentService} assert to be a {@code Role.CLIENT} user
     * at insert time and {@code User} exposes no {@code setRole} to change afterwards, so the actor
     * is neither {@code masters.user_id} (INDEPENDENT_MASTER/SALON_MASTER/SALON_OWNER only) nor
     * {@code salons.owner_id} (SALON_OWNER only) — both in-memory identity arms of that predicate
     * are structurally false — and its remaining arm,
     * {@link #hasManagementAccess(UUID, UUID, Role)} with {@code Role.CLIENT}, returns false
     * unconditionally. {@code SALON_MASTER} is deliberately NOT gated here for the same reason
     * {@link #enforceCanViewBooking} does not hoist its branch: doing so would force the role read
     * for actors that today never touch the {@code SecurityContext}.
     */
    public boolean isOwningClientViewer(UUID actorUserId, Booking booking) {
        var client = booking.getClient();
        return client != null
                && client.getId().equals(actorUserId)
                && roleFromCurrentAuthentication() == Role.CLIENT;
    }

    /**
     * Owner-only booking-management predicate. As of Phase 24.2 this backs ONLY
     * {@link #canViewBooking} / {@link #enforceCanViewBooking} — the completion, decline, and
     * not-complete actions moved to {@link #hasProviderAuthorityOverBooking(UUID, Booking)},
     * which additionally admits the assigned {@code SALON_ADMIN}. Do NOT broaden this predicate
     * to match that one; the divergence (owner-only view-authorization vs. owner+admin
     * provider-action authorization) is intentional.
     */
    private boolean isAuthorizedToManageBooking(UUID actorId, Booking booking) {
        // SALON_MASTER exclusion: callers are responsible for short-circuiting before reaching here.
        // canManageBooking() does so explicitly; other callers (canViewBooking) rely on the
        // ID-ownership checks below, which a SALON_MASTER cannot satisfy because their userId is
        // never equal to the salon owner's userId.
        //
        // SALON_ADMIN exclusion (from THIS predicate; enforceCanViewBooking admits an assigned admin via
        // hasManagementAccess — phase 356): implicit via ownership semantics — SALON_ADMIN has a distinct userId
        // from the salon owner, so the owner-ID equality check below always returns false for them.
        Master master = booking.getMaster();
        if (master.getMasterType() == MasterType.INDEPENDENT_MASTER) {
            // V157 / phase 294 D1 — fail closed on a detached master (user_id nulled).
            return master.getUser() != null && master.getUser().getId().equals(actorId);
        }
        // SALON_OWNER-type master booking: master.salon.owner.id == actorId grants the owner
        // view authority over their own bookings. SALON_ADMIN still excluded (distinct userId).
        // Non-INDEPENDENT branch covers BOTH SALON_MASTER (invited) and SALON_OWNER
        // (owner-operated) masters: authority derives from salon management access.
        // Explicit SALON_OWNER case prevents silent fallthrough if new MasterType values are added.
        if (master.getMasterType() == MasterType.SALON_OWNER) {
            return master.getSalon() != null
                    && master.getSalon().getOwner() != null
                    && master.getSalon().getOwner().getId().equals(actorId);
        }
        // Remaining types (SALON_MASTER): owner of the master's salon has manage authority.
        if (master.getSalon() != null) {
            return master.getSalon().getOwner() != null
                    && master.getSalon().getOwner().getId().equals(actorId);
        }
        return false;
    }

    /**
     * Role-aware fast path for callers that have already resolved {@code actorRole}
     * from the JWT. Avoids the {@code userRepository.findById} round-trip for
     * {@code SALON_OWNER} actors — the ownership check goes directly to the
     * repository query that verifies the owner relationship.
     *
     * <p>The {@code SALON_ADMIN} branch still calls {@code userRepository.findById}
     * because the admin's assigned {@code salonId} is stored on the {@code User}
     * record and cannot be derived from the JWT alone.
     */
    private boolean hasManagementAccess(UUID salonId, UUID actorId, Role actorRole) {
        if (actorRole == Role.SALON_OWNER) {
            return salonRepository.existsByIdAndOwnerId(salonId, actorId);
        }
        if (actorRole == Role.SALON_ADMIN) {
            // Fix MEDIUM-7 PERF: the previous findById loaded the full User entity
            // (including passwordHash) just to read salonId. findSalonIdById uses a
            // SELECT projection that fetches only the salonId column — one column vs all.
            //
            // Routed through the request-scoped memo (perf MEDIUM, 2026-08-18): on the staff
            // walk-in create this exact projection is ALSO needed by
            // StaffBookingScopeResolver#administeredSalonId in the handler, so the gate and the
            // resolver would otherwise issue it twice per request for the same actor. The loader is
            // passed rather than owned by the memo so this call site keeps naming the repository.
            return actorSalonAssignmentMemo
                    .salonIdOf(actorId, () -> userRepository.findSalonIdById(actorId))
                    .map(salonId::equals)
                    .orElse(false);
        }
        return false;
    }

    /**
     * Resolves the {@link Role} of the supplied {@code Authentication}.
     *
     * <p>Delegates to {@link AuthenticationUtils#role(Authentication)} — the single
     * canonical reader of the {@code Authentication} authorities (B14 dedup). This is the
     * last {@code AuthorizationService}-local copy of role extraction being routed through
     * that reader, so there is now exactly one implementation. Fails closed with
     * {@link ForbiddenException} (403) on a missing/unrecognised/ambiguous role.
     */
    private Role roleFromAuthentication(Authentication auth) {
        return AuthenticationUtils.role(auth);
    }

    /**
     * Convenience variant of {@link #roleFromAuthentication} that reads from
     * {@code SecurityContextHolder} directly. Used in non-{@code Authentication}-
     * accepting methods such as {@code enforceCanViewBooking}.
     */
    private Role roleFromCurrentAuthentication() {
        return roleFromAuthentication(SecurityContextHolder.getContext().getAuthentication());
    }

    /**
     * Resolves the authenticated principal's UUID from the supplied {@code Authentication}.
     *
     * <p>Delegates to {@link AuthenticationUtils#userId(Authentication)} — the single
     * canonical reader of the token principal/details (B14 dedup). Fails closed with
     * {@link ForbiddenException} (403) on a missing/non-UUID principal (Anti-Bug §B2),
     * rather than the previous raw {@link IllegalStateException} that surfaced as a 500.
     * Not exploitable today — {@code JwtAuthenticationFilter} always sets a UUID — so the
     * happy path is behaviour-identical; only the malformed-principal error type changes.
     */
    private UUID principalId(Authentication auth) {
        return AuthenticationUtils.userId(auth);
    }
}
