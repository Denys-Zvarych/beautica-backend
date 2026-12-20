package com.beautica.user;

import com.beautica.auth.AuthService;
import com.beautica.auth.Role;
import com.beautica.booking.repository.SalonClosureBookingCandidate;
import com.beautica.booking.service.BookingService;
import com.beautica.clientnote.service.ClientNoteService;
import com.beautica.common.exception.BusinessException;
import com.beautica.common.exception.ForbiddenException;
import com.beautica.master.entity.Master;
import com.beautica.master.repository.MasterRepository;
import com.beautica.media.repository.MediaFileKey;
import com.beautica.media.repository.MediaRepository;
import com.beautica.salon.repository.SalonRepository;
import com.beautica.salon.service.StaffAccountDisposalService;
import com.beautica.salon.audit.AuditOutcome;
import com.beautica.salon.audit.StaffClientReferenceAuditResult;
import com.beautica.salon.service.StaffClientReferenceAuditService;
import com.beautica.salon.service.StaffDisposalReason;
import com.beautica.service.entity.OwnerType;
import com.beautica.service.repository.ServiceRepository;
import com.beautica.service.service.ServicePhotoBlobPurger;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Orchestrates {@code SALON_ADMIN}/{@code SALON_MASTER}/{@code INDEPENDENT_MASTER} account
 * self-deletion (Phase 301): {@code DELETE /api/v1/users/me}, widened from {@code CLIENT}-only.
 * {@code SALON_OWNER} is refused before reaching any service — the controller's {@code
 * @PreAuthorize} SpEL gate does not admit that role at all.
 *
 * <p><b>Not a fork of {@link ClientAccountDeletionService}</b> (REUSE-FIRST). The two services
 * share every seam that is actually shareable — the pessimistic account lock ({@code
 * userRepository.findByIdForUpdate}), the 422 cap-exception shape, the outbox-then-booking delete
 * ordering, the after-commit token/profile-cache evictions, the token denylist, and the R2 sweep
 * registration (via the promoted {@link AccountBlobPurgeRegistrar}) — but the DISPOSAL itself is
 * different by design: a CLIENT's future bookings are cancelled one at a time through the
 * ordinary client-cancel path, while a departing PROVIDER's are bulk-declined through {@link
 * BookingService#disposeFutureConfirmedForMasterSelfDelete}, and the account/{@code masters}-row
 * hard delete itself is delegated to {@link StaffAccountDisposalService#dispose} — the SAME
 * promoted seam the owner-initiated {@code SalonService#removeAdmin}/{@code #removeMaster}/{@code
 * #deleteSalonStaff} paths already use, never a re-implementation.
 *
 * <p><b>The structural surprise driving the booking-disposal design</b> (see the phase 301 plan
 * §1): a {@code SALON_MASTER} is a read-only role and can authorize NO existing booking mutation
 * whatsoever ({@link com.beautica.common.security.AuthorizationService#canCancelBooking} rejects
 * {@code ROLE_SALON_MASTER} at its fast path; every provider-cancellation seam does the same).
 * {@link BookingService#disposeFutureConfirmedForMasterSelfDelete} therefore authorizes on
 * ownership of the {@code masters} row rather than on role authority — see that method's own
 * javadoc for the full mechanism.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class StaffAccountSelfDeletionService {

    private static final int DELETE_ACCOUNT_TIMEOUT_SECONDS = 30;

    /**
     * Deliberately its OWN constant, distinct from {@code
     * ClientAccountDeletionService#MAX_FUTURE_BOOKINGS_PER_SELF_DELETE} (50, unchanged). A working
     * master is the COUNTERPARTY to every client's booking and can legitimately hold hundreds
     * across a booked-out month; 50 would refuse ordinary accounts. 500 rows of bulk {@code
     * DECLINE} + {@code DELETE} is comfortably inside the same 30s transaction timeout below —
     * the cap exists to bound one transaction, not to express a policy (Phase 301 Q6).
     */
    static final int MAX_FUTURE_BOOKINGS_PER_STAFF_SELF_DELETE = 500;

    private final UserRepository userRepository;
    private final MasterRepository masterRepository;
    private final SalonRepository salonRepository;
    private final MediaRepository mediaRepository;
    private final BookingService bookingService;
    private final StaffAccountDisposalService staffAccountDisposalService;
    private final StaffClientReferenceAuditService staffClientReferenceAuditService;
    private final AuthService authService;
    private final AccountBlobPurgeRegistrar accountBlobPurgeRegistrar;
    private final ServiceRepository serviceRepository;
    private final ServicePhotoBlobPurger servicePhotoBlobPurger;
    private final ClientNoteService clientNoteService;
    private final AccountIdentityCleanup accountIdentityCleanup;

    private static final Set<Role> SELF_DELETABLE_ROLES =
            Set.of(Role.SALON_ADMIN, Role.SALON_MASTER, Role.INDEPENDENT_MASTER);

    /**
     * Deletes the calling {@code SALON_ADMIN}/{@code SALON_MASTER}/{@code INDEPENDENT_MASTER}'s
     * own account. See the class javadoc and the phase doc's {@code ## Decisions} block for the
     * full design; this method's body is the numbered disposal order those documents describe.
     *
     * @param userId      the deleting caller's own id (from the JWT — never a path/body value)
     * @param accessToken the caller's raw bearer token, for denylisting — may be {@code null} if
     *                    it could not be extracted (defensive only, mirroring {@code
     *                    AuthService#logout}'s contract)
     * @throws ForbiddenException the user row does not exist (should be unreachable — the caller
     *                            just authenticated as this id), or the reloaded user is not one
     *                            of the three self-deletable roles (defence in depth — the
     *                            controller's {@code @PreAuthorize} is the primary guard)
     * @throws BusinessException  ({@code 409}) the caller owns a salon ({@code
     *                            salons.owner_id} is {@code NOT NULL NO ACTION} — Phase 301 R9,
     *                            structurally unreachable today but enforced rather than assumed),
     *                            or ({@code 409}) the caller's user id is also referenced as a
     *                            CLIENT elsewhere (Phase 301 Q7 — the fail-closed audit), or
     *                            ({@code 422}) the caller holds too many future {@code CONFIRMED}
     *                            bookings to dispose of in one transaction
     */
    @Transactional(timeout = DELETE_ACCOUNT_TIMEOUT_SECONDS)
    public void deleteOwnAccount(UUID userId, String accessToken) {
        // Step 1 — load and guard, mirroring ClientAccountDeletionService#deleteOwnAccount's
        // identical PESSIMISTIC_WRITE row lock rationale: the actor deletes their OWN account, so
        // the lock closes a concurrent-request race on the same account (e.g. a double-submit).
        User user = userRepository.findByIdForUpdate(userId)
                .orElseThrow(() -> new ForbiddenException("Access denied"));
        if (!SELF_DELETABLE_ROLES.contains(user.getRole())) {
            // Defence in depth only — the controller's @PreAuthorize("hasAnyRole(...)") is the
            // primary guard and already excludes CLIENT (routed to ClientAccountDeletionService
            // instead) and SALON_OWNER (refused before reaching any service).
            throw new ForbiddenException("Access denied");
        }

        // Step 2 — R9 precondition. salons.owner_id is NOT NULL / NO ACTION (V3:3): if this
        // account somehow also owned a salon, a bare hard delete below would surface as a raw
        // DataIntegrityViolationException (500), not a clean refusal. Structurally unreachable
        // today (only hasRole('SALON_OWNER') may create a salon), enforced anyway (Phase 301 R9)
        // — placed before any write, immediately after the role guard.
        if (salonRepository.existsByOwnerId(userId)) {
            throw new BusinessException(HttpStatus.CONFLICT,
                    "Власник салону не може видалити акаунт через цей запит");
        }

        // Step 3 — fail-closed client-residue precondition (Phase 301 Q7), scoped to the ONE user
        // being hard-deleted — mirrors SalonService#removeMaster/#removeAdmin's identical guard.
        // Structurally unreachable (roles are immutable — InviteService never upgrades an existing
        // CLIENT in place), enforced anyway rather than assumed.
        StaffClientReferenceAuditResult audit =
                staffClientReferenceAuditService.runAuditForStaffUserIds(List.of(userId));
        if (audit.outcome() == AuditOutcome.VIOLATIONS_FOUND) {
            throw new BusinessException(HttpStatus.CONFLICT,
                    "This account is also referenced as a client and cannot be deleted");
        }

        UUID salonId = user.getSalonId();

        // Step 5 — resolve the caller's OWN masters rows with the SAME query the disposal deletes by
        // (StaffAccountDisposalService: findAllByUserIdInWithUser), for EVERY role (Phase 363 audit G5). The
        // blob purge set and the delete set therefore come from one predicate: were a SALON_ADMIN ever to own
        // a masters row, its MASTER portfolio blobs are still pre-read here instead of orphaned in R2.
        // SALON_ADMIN normally has none (D3 — no calendar of their own); SALON_MASTER/INDEPENDENT_MASTER
        // always have exactly one live, ATTACHED row while the account itself is still live (the only path
        // that detaches a masters row also hard-deletes the account in the SAME statement — see
        // Master#detach's javadoc), so absence here for either of those two roles is refused defensively.
        List<Master> ownMasters = masterRepository.findAllByUserIdInWithUser(List.of(userId));
        List<UUID> ownMasterIds = ownMasters.stream().map(Master::getId).toList();
        Master master = null;
        if (user.getRole() == Role.SALON_MASTER || user.getRole() == Role.INDEPENDENT_MASTER) {
            master = ownMasters.stream().findFirst()
                    .orElseThrow(() -> new ForbiddenException("Access denied"));
        }

        // Step 4 (moved after step 5, Phase 363) — pre-read the account's OWN media pointers BEFORE the
        // disposal deletes them: its USER rows and its masters' MASTER portfolio, entity-keyed. Never a SALON
        // row — an admin's/master's uploads to the salon portfolio belong to the salon and survive this.
        // Scalar projection (P-L1) — no MediaFile entities loaded into the persistence context.
        List<MediaFileKey> mediaRows = mediaRepository.findAccountMediaKeys(List.of(userId), ownMasterIds);

        // Step 5b — Phase 342 D6: an independent master's own service catalogue keeps uploaded photos in R2
        // (service_definitions has no FK to the master, so nothing cascades). Row-lock the catalogue (id order)
        // and read the keys from the LOCKED rows, null the pointers, and DEACTIVATE the definitions (never
        // delete: historical bookings reference them — same semantics as SalonService#deactivateSalon). The
        // deactivation is what makes a photo upload that takes the row lock after this commit answer 404 on
        // its in-lock active re-check, so it can never write a pointer nobody will purge.
        // LOCK ORDER (service_definitions BEFORE masters): ServiceCatalogService#deactivateServiceDefinition
        // locks the definition then UPDATEs masters; the disposal below deletes the masters row, so the
        // locks must be taken here, ahead of every masters write, to avoid a deadlock with a concurrent
        // service delete.
        List<ServicePhotoBlobPurger.ServicePhotoBlob> servicePhotoKeys = List.of();
        if (master != null && user.getRole() == Role.INDEPENDENT_MASTER) {
            servicePhotoKeys = serviceRepository
                    .lockAllByOwnerOrderById(OwnerType.INDEPENDENT_MASTER, master.getId()).stream()
                    .filter(sd -> sd.getPhotoR2Key() != null)
                    .map(sd -> new ServicePhotoBlobPurger.ServicePhotoBlob(sd.getId(), sd.getPhotoR2Key()))
                    .toList();
            serviceRepository.clearPhotosByOwner(OwnerType.INDEPENDENT_MASTER, master.getId());
            serviceRepository.deactivateAllByOwner(OwnerType.INDEPENDENT_MASTER, master.getId());
        }

        // Step 6 — the master-role booking cascade (Q3). SALON_ADMIN skips this entirely — no
        // masters row, no provider bookings (Q3/Q6).
        //
        // Residual-race fix (2026-09 re-audit): the per-master advisory lock is acquired FIRST,
        // via BookingService#acquireMasterLockForSelfDelete, BEFORE the read below builds the
        // fixed futureBookingCandidates list — not merely before the write at the bottom of this
        // block. A booking that committed for this master between an unlocked read and a
        // later-acquired lock would never appear in futureBookingCandidates; the write seam no
        // longer re-scans at all (perf re-audit, 2026-09, Finding 2 — the candidate list read here
        // is threaded straight through, never re-queried), so that booking would survive the
        // cascade. Holding the lock across the read, the cap check below, and the eventual
        // decline+delete call closes that gap. See BookingService#acquireMasterLockForSelfDelete's
        // javadoc for the full mechanism.
        List<SalonClosureBookingCandidate> futureBookingCandidates = List.of();
        if (master != null) {
            UUID masterId = master.getId();
            bookingService.acquireMasterLockForSelfDelete(masterId);
            futureBookingCandidates = bookingService.findFutureConfirmedBookingCandidatesForMaster(masterId);
            if (futureBookingCandidates.size() > MAX_FUTURE_BOOKINGS_PER_STAFF_SELF_DELETE) {
                // Fails BEFORE any write — mirrors ClientAccountDeletionService's identical
                // ordering. Two distinct messages (D5, Phase 301 Q3f/R4): a SALON_MASTER cannot
                // cancel their own bookings (every existing decline seam 403s them), so they are
                // directed to the salon owner; an INDEPENDENT_MASTER CAN, so they are directed to
                // self-remedy first.
                String message = user.getRole() == Role.SALON_MASTER
                        ? ("Забагато майбутніх записів (%d). Зверніться до власника салону, щоб він "
                                + "видалив вас у розділі «Команда».").formatted(futureBookingCandidates.size())
                        : ("Забагато майбутніх записів (%d). Спочатку скасуйте або завершіть майбутні "
                                + "записи (максимум %d) і спробуйте ще раз.")
                                .formatted(futureBookingCandidates.size(), MAX_FUTURE_BOOKINGS_PER_STAFF_SELF_DELETE);
                throw new BusinessException(HttpStatus.UNPROCESSABLE_ENTITY, message);
            }

            // Bulk-declines then hard-deletes every future CONFIRMED booking, collapses childless
            // appointment headers, and evicts the slot/calendar caches — see that method's own
            // javadoc for why this cannot reuse the shared salon/master-removal decline cascade.
            bookingService.disposeFutureConfirmedForMasterSelfDelete(
                    userId, masterId, salonId, futureBookingCandidates);

            // Step 6b — Phase 622 (CLI-110, D11): an independent master's private client notes on EVERY booking of theirs
            // die with the account (no salon keeps them, nobody else could read them). Runs AFTER the booking cascade
            // so the lock order matches client erase / eraseByPhone: master advisory -> header -> booking rows -> note
            // rows (a client + master deleting at the same moment can no longer deadlock, 40P01). Still inside the master
            // advisory lock and its 3 s lock_timeout, which also fence a concurrent first-note create. Safe after the
            // cascade: it only DECLINES + keeps the future bookings (Phase 337, never deletes them) and a note cannot be
            // created on a not-yet-started booking (ClientNoteAccessPolicy#canCreate, D4), so the note rows and their
            // photo keys are untouched by it; the keys are read under the note lock and purged after commit only (the
            // FK cascade would drop rows, never the private-bucket photos). A SALON_MASTER's notes belong to the salon
            // stage (624).
            if (user.getRole() == Role.INDEPENDENT_MASTER) {
                clientNoteService.deleteForMaster(masterId);
            }
        }

        // Step 7 — the account + masters-row hard delete itself (D1/D2), delegated to the SAME
        // promoted seam SalonService#removeAdmin/#removeMaster/#deleteSalonStaff use. Handles the
        // masters detach-or-delete branch, the invite-token cleanup (skipped for salonId == null —
        // an INDEPENDENT_MASTER was never invited), the users row delete, and the after-commit
        // tokensValidAfter/user-profile cache evictions for this one user.
        // Phase 363 audit H2: hands over the masters rows step 5 already resolved with the SAME
        // findAllByUserIdInWithUser predicate, so the disposal does not run that query a second time.
        // B673 (D6, SUP-79): the identity-cleanup hook, in this transaction and BEFORE the users delete (a throwing hook
        // rolls the whole deletion back); the user row lock of step 1 is the D11 lock.
        accountIdentityCleanup.beforeUserDelete(userId);
        staffAccountDisposalService.dispose(
                userId, salonId, List.of(userId), StaffDisposalReason.SELF_DELETE, ownMasters);

        // Step 8 — denylist the caller's OWN access token, exactly as AuthService#logout and
        // ClientAccountDeletionService#deleteOwnAccount do. Refresh-token cleanup needs no
        // separate call: every refresh_tokens row for this user cascades on the users delete above.
        authService.denylistAccessToken(accessToken);

        // Step 9 — R2 blob sweep, registered to run strictly after commit (Anti-Bug §O8), via the
        // promoted AccountBlobPurgeRegistrar (Phase 301 — shared with ClientAccountDeletionService,
        // never re-typed). staffAccountDisposalService.dispose sweeps for the owner-initiated callers
        // but skips StaffDisposalReason.SELF_DELETE, so this path is the only sweeper here (no double purge).
        accountBlobPurgeRegistrar.registerAfterCommit(user, mediaRows);

        // Step 9b — Phase 342 D6: delete the independent master's service-photo blobs after commit. The keys
        // were read from the row-locked catalogue in Step 5b (before any masters write).
        servicePhotoBlobPurger.purgeAfterCommit(servicePhotoKeys);

        // Step 10 — audit trail. Ids and counts only, never an email or any other PII.
        log.info("Staff/independent-master account self-delete: user {} (role {}) deleted, "
                        + "{} future booking(s) disposed of",
                userId, user.getRole(), futureBookingCandidates.size());
    }
}
