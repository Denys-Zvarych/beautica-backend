package com.beautica.salon;

import com.beautica.TestConstants;
import com.beautica.auth.InviteService;
import com.beautica.auth.Role;
import com.beautica.auth.dto.InviteResponse;
import com.beautica.common.exception.ForbiddenException;
import com.beautica.master.repository.MasterRepository;
import com.beautica.salon.dto.SalonResponse;
import com.beautica.salon.dto.UpdateSalonRequest;
import com.beautica.salon.entity.Salon;
import com.beautica.salon.repository.SalonRepository;
import com.beautica.salon.service.SalonService;
import com.beautica.user.User;
import com.beautica.user.UserRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Unit tests for SalonService permission boundaries around SALON_ADMIN (Phase 2.9).
 *
 * Covers:
 * - SALON_ADMIN may update salon details (management access gate)
 * - SALON_ADMIN may not deactivate a salon (owner-only destructive operation)
 * - SALON_ADMIN may send an invite to a new master (management access gate)
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("SalonService — SALON_ADMIN permission boundaries")
class SalonServiceAdminTest {

    @Mock
    private SalonRepository salonRepository;

    @Mock
    private UserRepository userRepository;

    @Mock
    private InviteService inviteService;

    @Mock
    private MasterRepository masterRepository;

    @Mock
    private com.beautica.location.LocalityWriteValidator localityWriteValidator;

    // CRITICAL: must be declared so @InjectMocks can satisfy the CityRepository constructor
    // parameter — without it the field receives null and resolveOblastId throws NPE whenever
    // getCityId() returns a non-null value (mirrors MasterServiceTest). CityRepository backs
    // ONLY the batch resolveOblastIdsByCityIds sibling now (getOwnerSalons) — the single-row
    // resolveOblastId delegates to the shared LocationQueryService below (Phase 240 perf fix).
    @Mock
    private com.beautica.location.repository.CityRepository cityRepository;

    // Shared city/region label lookup (salon + owner denorm). Declared so @InjectMocks does not
    // pass null; the default Optional.empty() stub is a no-op resolution.
    @Mock
    private com.beautica.location.SettlementDisplayNameResolver settlementDisplayNameResolver;

    @Mock
    private com.beautica.location.service.LocationQueryService locationQueryService;

    // Audit-fix cycle 2: SalonService evicts the affected user's cached profile after commit
    // (createSalon, removeAdmin, rotateAdmin all mutate a `users` row). @InjectMocks passes null
    // for an UNDECLARED collaborator silently, so compileTestJava stays green and the omission
    // only surfaces as an NPE at runtime — this field must exist even when no test here reaches
    // an evict call.
    @Mock
    private com.beautica.common.cache.UserProfileCacheEvictor userProfileCacheEvictor;

    // QA audit (2026-09-03): Phase 290/291 added five more constructor collaborators to
    // SalonService (the salon-deletion staff cascade). None of this file's 3 tests reach
    // deactivateSalon's happy path today — should_denyDeletion_when_actorIsSalonAdmin throws on
    // the SALON_OWNER role check before any of these are touched — so @InjectMocks silently
    // passing null for all five stayed harmless. But that is exactly the landmine shape flagged
    // elsewhere in this class (see the CityRepository/UserProfileCacheEvictor comments above):
    // the next author who adds a SALON_OWNER-actor deactivateSalon test here gets a bare NPE with
    // no indication which of eighteen constructor parameters is the culprit. Declared defensively.
    @Mock
    private com.beautica.salon.service.StaffClientReferenceAuditService staffClientReferenceAuditService;

    @Mock
    private com.beautica.auth.TokensValidAfterCache tokensValidAfterCache;

    // Phase 301: SalonService now constructor-depends on the promoted staff-account
    // hard-delete seam. None of these tests exercise a path that dereferences it, so a plain
    // mock satisfies the constructor without any stubbing.
    @Mock
    private com.beautica.salon.service.StaffAccountDisposalService staffAccountDisposalService;

    // Phase 379 D7 — deactivateSalon tombstones the salon slug; @InjectMocks would pass null.
    @Mock private com.beautica.booking.service.DeletedBookingSlugTombstoner deletedBookingSlugTombstoner;
    // Phase 624 D8 — deactivateSalon deletes the salon's client notes; @InjectMocks would pass null.
    @Mock private com.beautica.clientnote.service.ClientNoteService clientNoteService;

    @InjectMocks
    private SalonService salonService;

    // ── updateSalon ───────────────────────────────────────────────────────────

    @Test
    @DisplayName("updateSalon — succeeds when actor is SALON_ADMIN with management access to the salon")
    void should_allowSalonAdminToUpdateSalonDetails() {
        UUID adminId = UUID.randomUUID();
        UUID salonId = UUID.randomUUID();
        User owner = buildOwner(UUID.randomUUID(), salonId);
        Salon salon = buildSalon(salonId, owner, "Original Name");

        var request = new UpdateSalonRequest("Updated Name", null, null, null, null,
                null, null, null, null, null, null, null);

        when(salonRepository.findById(salonId)).thenReturn(Optional.of(salon));
        // No save() stub: managed entity flushes via dirty-checking (PERF-LOW redundant-write drop).
        // Authorization is exclusively enforced by @PreAuthorize on SalonController — not re-checked in service.

        SalonResponse response = salonService.updateSalon(adminId, salonId, request);

        assertThat(response.name()).isEqualTo("Updated Name");
    }

    // ── deactivateSalon ───────────────────────────────────────────────────────

    @Test
    @DisplayName("deactivateSalon — throws ForbiddenException when actor is SALON_ADMIN")
    void should_denyDeletion_when_actorIsSalonAdmin() {
        UUID adminId = UUID.randomUUID();
        UUID salonId = UUID.randomUUID();
        User admin = buildSalonAdmin(adminId, salonId);

        when(userRepository.findByIdForUpdate(adminId)).thenReturn(Optional.of(admin));

        assertThatThrownBy(() -> salonService.deactivateSalon(adminId, salonId))
                .isInstanceOf(ForbiddenException.class)
                .hasMessage("Only SALON_OWNER may deactivate a salon");

        verify(salonRepository, never()).save(any());
    }

    // ── inviteMaster ──────────────────────────────────────────────────────────

    @Test
    @DisplayName("inviteMaster — succeeds when actor is SALON_ADMIN with management access to the salon")
    void should_allowSalonAdminToInviteMaster() {
        UUID adminId = UUID.randomUUID();
        UUID salonId = UUID.randomUUID();
        User owner = buildOwner(UUID.randomUUID(), salonId);
        Salon salon = buildSalon(salonId, owner, "Glamour Studio");
        var expectedResponse = new InviteResponse("+380501234567",
                Instant.now().plusSeconds(259200));

        when(salonRepository.findById(salonId)).thenReturn(Optional.of(salon));
        when(inviteService.sendInvite(any(), any())).thenReturn(expectedResponse);
        // authorizationService.enforceCanManageSalon does nothing — access granted for SALON_ADMIN

        assertThatCode(() -> salonService.inviteMaster(adminId, salonId, "+380501234567", Role.SALON_MASTER))
                .doesNotThrowAnyException();

        verify(inviteService).sendInvite(any(), any());
    }

    // ── helpers ───────────────────────────────────────────────────────────────

    private User buildOwner(UUID id, UUID salonId) {
        var user = new User("owner@beautica.test", "hash", Role.SALON_OWNER, null, null, null, salonId);
        ReflectionTestUtils.setField(user, "id", id);
        return user;
    }

    private User buildSalonAdmin(UUID id, UUID salonId) {
        var user = new User("admin@beautica.test", "hash", Role.SALON_ADMIN, null, null, null, salonId);
        ReflectionTestUtils.setField(user, "id", id);
        return user;
    }

    private Salon buildSalon(UUID id, User owner, String name) {
        var salon = Salon.builder()
                .cityId(TestConstants.DEFAULT_TEST_CITY_ID)
                .owner(owner)
                .name(name)
                .isActive(true)
                .build();
        ReflectionTestUtils.setField(salon, "id", id);
        ReflectionTestUtils.setField(salon, "createdAt", Instant.now());
        return salon;
    }
}
