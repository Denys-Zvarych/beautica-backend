package com.beautica.salon;

import com.beautica.media.entity.EntityType;
import com.beautica.media.repository.MediaFileKey;
import com.beautica.media.service.AccountBlobPointers;
import com.beautica.user.UserAvatarPointers;
import com.beautica.auth.Role;
import com.beautica.auth.TokensValidAfterCache;
import com.beautica.common.cache.UserProfileCacheEvictor;
import com.beautica.master.entity.Master;
import com.beautica.master.entity.MasterType;
import com.beautica.master.repository.MasterRepository;
import com.beautica.salon.service.StaffAccountDisposalService;
import com.beautica.salon.service.StaffDisposalReason;
import com.beautica.user.InviteTokenRepository;
import com.beautica.user.User;
import com.beautica.user.UserRepository;
import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.LoggerFactory;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/**
 * Closes the unit-pin gap the phase-301 build-verifier flagged: two rewritten tests
 * ({@code SalonServiceRemoveAdminTest}, {@code ClientAccountDeletionServiceTest}) carry comments
 * claiming the promoted {@code SalonService#disposeStaffAccounts} body is "pinned by
 * StaffAccountDisposalServiceTest" — this class is that pin, written for the first time here.
 *
 * <p>Mirrors {@link StaffAccountDisposalService#dispose}'s own javadoc "The order is not a
 * preference — it is the only representable one" section: Postgres cannot defer
 * {@code chk_masters_detachment_coherent} (only UNIQUE/PK/FK/EXCLUDE are deferrable), so the
 * {@code masterRepository.flush()} BEFORE {@code userRepository.deleteAllByIdInBatch} ordering is a
 * production-correctness requirement, not a style preference — a reorder is a live 500 in
 * production, caught here at the unit level rather than only by the (real-Postgres)
 * {@code StaffDetachCoherenceIT}.
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("StaffAccountDisposalService.dispose — unit")
class StaffAccountDisposalServiceTest {

    @Mock
    private UserRepository userRepository;

    @Mock
    private InviteTokenRepository inviteTokenRepository;

    @Mock
    private MasterRepository masterRepository;

    @Mock
    private Clock clock;

    @Mock
    private TokensValidAfterCache tokensValidAfterCache;

    @Mock
    private UserProfileCacheEvictor userProfileCacheEvictor;

    @Mock
    private com.beautica.media.repository.MediaRepository mediaRepository;

    @Mock
    private com.beautica.user.AccountBlobPurgeRegistrar accountBlobPurgeRegistrar;

    @Mock
    private com.beautica.common.cache.MasterProfileCacheEvictor masterProfileCacheEvictor;

    @Mock
    private com.beautica.booking.service.DeletedBookingSlugTombstoner deletedBookingSlugTombstoner;

    @Mock
    private com.beautica.user.AccountIdentityCleanup accountIdentityCleanup;

    private StaffAccountDisposalService service;

    /** Bound to dispose()'s own logger: the audit line's wording is part of its contract. */
    private final ListAppender<ILoggingEvent> appender = new ListAppender<>();
    private final Logger disposalLogger =
            (Logger) LoggerFactory.getLogger(StaffAccountDisposalService.class);

    @BeforeEach
    void attachAppender() {
        appender.start();
        disposalLogger.addAppender(appender);
    }

    @AfterEach
    void detachAppender() {
        disposalLogger.detachAppender(appender);
        appender.stop();
    }

    private StaffAccountDisposalService newService() {
        return new StaffAccountDisposalService(
                userRepository, inviteTokenRepository, masterRepository, clock,
                tokensValidAfterCache, userProfileCacheEvictor, mediaRepository, accountBlobPurgeRegistrar,
                accountIdentityCleanup, masterProfileCacheEvictor, deletedBookingSlugTombstoner);
    }

    private static Master masterWithUser(UUID masterId, UUID userId, String firstName, String lastName) {
        User user = new User("staff@beautica.test", "hash", Role.SALON_MASTER, firstName, lastName, null);
        ReflectionTestUtils.setField(user, "id", userId);
        return Master.builder()
                .id(masterId)
                .user(user)
                .masterType(MasterType.SALON_MASTER)
                .isActive(true)
                .build();
    }

    @Test
    @DisplayName("an empty staffUserIds list writes nothing — no repository is touched at all "
            + "(idempotent by construction, D4)")
    void should_writeNothing_when_staffUserIdsIsEmpty() {
        service = newService();

        service.dispose(UUID.randomUUID(), UUID.randomUUID(), List.of(), StaffDisposalReason.SALON_DELETION);

        verifyNoInteractions(userRepository, inviteTokenRepository, masterRepository,
                tokensValidAfterCache, userProfileCacheEvictor, mediaRepository, accountBlobPurgeRegistrar);
    }

    @Test
    @DisplayName("salonId != null runs the invite-token cleanup, scoped to the given salon and "
            + "staff ids")
    void should_deleteInviteTokens_when_salonIdIsNotNull() {
        UUID actorId = UUID.randomUUID();
        UUID salonId = UUID.randomUUID();
        UUID staffUserId = UUID.randomUUID();
        when(masterRepository.findAllByUserIdInWithUser(List.of(staffUserId))).thenReturn(List.of());
        service = newService();

        service.dispose(actorId, salonId, List.of(staffUserId), StaffDisposalReason.SALON_DELETION);

        verify(inviteTokenRepository).deleteBySalonIdAndStaffUserIds(salonId, List.of(staffUserId));
    }

    @Test
    @DisplayName("Phase 301 §3a — salonId == null (an INDEPENDENT_MASTER self-delete) skips the "
            + "invite-token cleanup ENTIRELY and touches nothing else differently")
    void should_skipInviteTokenCleanup_when_salonIdIsNull() {
        UUID actorId = UUID.randomUUID();
        UUID staffUserId = UUID.randomUUID();
        when(masterRepository.findAllByUserIdInWithUser(List.of(staffUserId))).thenReturn(List.of());
        service = newService();

        service.dispose(actorId, null, List.of(staffUserId), StaffDisposalReason.SALON_DELETION);

        verify(inviteTokenRepository, never()).deleteBySalonIdAndStaffUserIds(any(), any(List.class));
        // Every other statement in the body is keyed on user/master ids, never on salonId — this
        // caller still reaches the flush + hard-delete below, exactly as a salon-scoped caller would.
        verify(masterRepository).flush();
        verify(userRepository).deleteAllByIdInBatch(List.of(staffUserId));
    }

    @Test
    @DisplayName("phase 380 audit: every disposed master's public booking page is evicted by its already-loaded slug "
            + "(a slug-less legacy master passes null, which the evictor ignores)")
    void should_evictBookingSlugInfo_when_mastersDisposed() {
        UUID staffUserId = UUID.randomUUID();
        UUID otherUserId = UUID.randomUUID();
        Master withSlug = masterWithUser(UUID.randomUUID(), staffUserId, "Тест", "Майстер");
        ReflectionTestUtils.setField(withSlug, "bookingSlug", "test-maister-ab12");   // no setter since phase 378 D12
        Master legacy = masterWithUser(UUID.randomUUID(), otherUserId, "Стара", "Майстриня");
        when(masterRepository.findAllByUserIdInWithUser(List.of(staffUserId, otherUserId)))
                .thenReturn(List.of(withSlug, legacy));
        when(masterRepository.findIdsWithHistoricalReferences(any())).thenReturn(List.of());
        service = newService();

        service.dispose(UUID.randomUUID(), UUID.randomUUID(), List.of(staffUserId, otherUserId),
                StaffDisposalReason.SALON_DELETION);

        verify(masterProfileCacheEvictor).evictBookingSlugInfoBySlugAfterCommit("test-maister-ab12");
        verify(masterProfileCacheEvictor).evictBookingSlugInfoBySlugAfterCommit(null);
    }

    @Test
    @DisplayName("phase 379 D7: every disposed master is handed to the slug tombstoner BEFORE the masters rows are "
            + "deleted (the insert needs the master_id FK target)")
    void should_tombstoneDisposedMasterSlugsBeforeDelete_when_mastersDisposed() {
        UUID staffUserId = UUID.randomUUID();
        UUID masterId = UUID.randomUUID();
        Master master = masterWithUser(masterId, staffUserId, "Тест", "Майстер");
        ReflectionTestUtils.setField(master, "bookingSlug", "test-maister-ab12");
        when(masterRepository.findAllByUserIdInWithUser(List.of(staffUserId))).thenReturn(List.of(master));
        when(masterRepository.findIdsWithHistoricalReferences(List.of(masterId))).thenReturn(List.of());
        service = newService();

        service.dispose(UUID.randomUUID(), UUID.randomUUID(), List.of(staffUserId), StaffDisposalReason.SALON_DELETION);

        var order = org.mockito.Mockito.inOrder(deletedBookingSlugTombstoner, masterRepository);
        order.verify(deletedBookingSlugTombstoner).tombstoneMasters(List.of(master));
        order.verify(masterRepository).delete(master);
    }

    @Test
    @DisplayName("a masters row with NO historical reference is DELETEd outright, never detached")
    void should_deleteMasterRow_when_noHistoricalReferenceExists() {
        UUID actorId = UUID.randomUUID();
        UUID salonId = UUID.randomUUID();
        UUID staffUserId = UUID.randomUUID();
        UUID masterId = UUID.randomUUID();
        Master master = masterWithUser(masterId, staffUserId, "Тест", "Майстер");
        when(masterRepository.findAllByUserIdInWithUser(List.of(staffUserId))).thenReturn(List.of(master));
        when(masterRepository.findIdsWithHistoricalReferences(List.of(masterId))).thenReturn(List.of());
        service = newService();

        service.dispose(actorId, salonId, List.of(staffUserId), StaffDisposalReason.SALON_DELETION);

        verify(masterRepository).delete(master);
        assertThat(master.isDetached())
                .as("the delete branch must not also detach the row")
                .isFalse();
    }

    @Test
    @DisplayName("Phase 363 audit H2 — the resolved-masters overload uses the caller's list and never re-runs "
            + "findAllByUserIdInWithUser, yet still deletes/detaches exactly those rows")
    void should_useResolvedMasters_withoutRequerying_when_overloadCalled() {
        UUID actorId = UUID.randomUUID();
        UUID staffUserId = UUID.randomUUID();
        UUID masterId = UUID.randomUUID();
        Master master = masterWithUser(masterId, staffUserId, "Тест", "Майстер");
        when(masterRepository.findIdsWithHistoricalReferences(List.of(masterId))).thenReturn(List.of());
        service = newService();

        service.dispose(actorId, null, List.of(staffUserId), StaffDisposalReason.SELF_DELETE, List.of(master));

        verify(masterRepository, never()).findAllByUserIdInWithUser(anyCollection());
        verify(masterRepository).delete(master);
        verify(mediaRepository).deleteAccountMedia(List.of(staffUserId), List.of(masterId));
        verify(userRepository).deleteAllByIdInBatch(List.of(staffUserId));
    }

    @Test
    @DisplayName("Phase 363 security LOW — the resolved-masters overload fails closed when a supplied masters "
            + "row belongs to an account outside staffUserIds, before any write")
    void should_throw_when_resolvedMastersContainForeignUser() {
        UUID actorId = UUID.randomUUID();
        UUID staffUserId = UUID.randomUUID();
        UUID foreignUserId = UUID.randomUUID();
        UUID foreignMasterId = UUID.randomUUID();
        Master ownMaster = masterWithUser(UUID.randomUUID(), staffUserId, "Тест", "Майстер");
        Master foreignMaster = masterWithUser(foreignMasterId, foreignUserId, "Чужий", "Майстер");
        service = newService();

        Throwable caught = catchThrowable(() -> service.dispose(
                actorId, null, List.of(staffUserId), StaffDisposalReason.SELF_DELETE,
                List.of(ownMaster, foreignMaster)));

        assertThat(caught)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(foreignMasterId.toString())
                .hasMessageNotContaining("Чужий");
        verifyNoInteractions(userRepository, inviteTokenRepository, masterRepository,
                tokensValidAfterCache, userProfileCacheEvictor, mediaRepository, accountBlobPurgeRegistrar);
        assertThat(foreignMaster.isDetached()).isFalse();
    }

    @Test
    @DisplayName("Phase 363 audit H2 — the four-argument overload is unchanged: it resolves the masters rows "
            + "itself, exactly once")
    void should_resolveMastersOnce_when_fourArgOverloadCalled() {
        UUID actorId = UUID.randomUUID();
        UUID salonId = UUID.randomUUID();
        UUID staffUserId = UUID.randomUUID();
        when(masterRepository.findAllByUserIdInWithUser(List.of(staffUserId))).thenReturn(List.of());
        service = newService();

        service.dispose(actorId, salonId, List.of(staffUserId), StaffDisposalReason.MASTER_REMOVAL);

        verify(masterRepository, times(1)).findAllByUserIdInWithUser(List.of(staffUserId));
    }

    @Test
    @DisplayName("a masters row WITH a historical reference is DETACHed — name snapshot, "
            + "user_id nulled, is_active=false — never physically deleted")
    void should_detachMasterRow_when_historicalReferenceExists() {
        UUID actorId = UUID.randomUUID();
        UUID salonId = UUID.randomUUID();
        UUID staffUserId = UUID.randomUUID();
        UUID masterId = UUID.randomUUID();
        Master master = masterWithUser(masterId, staffUserId, "Тест", "Майстер");
        Instant now = Instant.parse("2026-09-08T10:00:00Z");
        when(masterRepository.findAllByUserIdInWithUser(List.of(staffUserId))).thenReturn(List.of(master));
        when(masterRepository.findIdsWithHistoricalReferences(List.of(masterId)))
                .thenReturn(List.of(masterId));
        when(clock.instant()).thenReturn(now);
        service = newService();

        service.dispose(actorId, salonId, List.of(staffUserId), StaffDisposalReason.SALON_DELETION);

        verify(masterRepository, never()).delete(any(Master.class));
        assertThat(master.getDetachedFirstName()).isEqualTo("Тест");
        assertThat(master.getDetachedLastName()).isEqualTo("Майстер");
        assertThat(master.getDetachedAt()).isEqualTo(now);
        assertThat(master.getUser()).isNull();
        assertThat(master.isActive()).isFalse();
    }

    @Test
    @DisplayName("mixed batch: masters with history are detached, masters without are deleted — the "
            + "history predicate is resolved ONCE for the whole batch, never per master")
    void should_branchPerMaster_when_batchIsMixed() {
        UUID actorId = UUID.randomUUID();
        UUID salonId = UUID.randomUUID();
        UUID userWithHistory = UUID.randomUUID();
        UUID userWithoutHistory = UUID.randomUUID();
        UUID masterWithHistoryId = UUID.randomUUID();
        UUID masterWithoutHistoryId = UUID.randomUUID();
        Master withHistory = masterWithUser(masterWithHistoryId, userWithHistory, "Оля", "Ковальчук");
        Master withoutHistory = masterWithUser(masterWithoutHistoryId, userWithoutHistory, "Іван", "Бондар");
        when(masterRepository.findAllByUserIdInWithUser(List.of(userWithHistory, userWithoutHistory)))
                .thenReturn(List.of(withHistory, withoutHistory));
        when(masterRepository.findIdsWithHistoricalReferences(
                List.of(masterWithHistoryId, masterWithoutHistoryId)))
                .thenReturn(List.of(masterWithHistoryId));
        when(clock.instant()).thenReturn(Instant.EPOCH);
        service = newService();

        service.dispose(actorId, salonId, List.of(userWithHistory, userWithoutHistory), StaffDisposalReason.SALON_DELETION);

        assertThat(withHistory.isDetached()).isTrue();
        verify(masterRepository).delete(withoutHistory);
        verify(masterRepository, never()).delete(withHistory);
    }

    @Test
    @DisplayName("a staffUserIds list resolving to ZERO masters rows (e.g. all SALON_ADMINs) skips "
            + "the historical-reference probe entirely — no query issued for an empty list")
    void should_skipHistoricalReferenceProbe_when_noMastersRowsExist() {
        UUID actorId = UUID.randomUUID();
        UUID salonId = UUID.randomUUID();
        UUID adminUserId = UUID.randomUUID();
        when(masterRepository.findAllByUserIdInWithUser(List.of(adminUserId))).thenReturn(List.of());
        service = newService();

        service.dispose(actorId, salonId, List.of(adminUserId), StaffDisposalReason.SALON_DELETION);

        verify(masterRepository, never()).findIdsWithHistoricalReferences(anyCollection());
        verify(masterRepository).flush();
        verify(userRepository).deleteAllByIdInBatch(List.of(adminUserId));
    }

    @Test
    @DisplayName("LOAD-BEARING ORDER: masterRepository.flush() runs BEFORE "
            + "userRepository.deleteAllByIdInBatch — Postgres cannot defer "
            + "chk_masters_detachment_coherent, so a reorder is a production CHECK-violation, not "
            + "a style regression")
    void should_flushMastersBeforeDeletingUsers_inThatOrder() {
        UUID actorId = UUID.randomUUID();
        UUID salonId = UUID.randomUUID();
        UUID staffUserId = UUID.randomUUID();
        UUID masterId = UUID.randomUUID();
        Master master = masterWithUser(masterId, staffUserId, "Тест", "Майстер");
        when(masterRepository.findAllByUserIdInWithUser(List.of(staffUserId))).thenReturn(List.of(master));
        when(masterRepository.findIdsWithHistoricalReferences(List.of(masterId)))
                .thenReturn(List.of(masterId));
        when(clock.instant()).thenReturn(Instant.EPOCH);
        service = newService();

        service.dispose(actorId, salonId, List.of(staffUserId), StaffDisposalReason.SALON_DELETION);

        InOrder order = inOrder(masterRepository, userRepository);
        order.verify(masterRepository).flush();
        order.verify(userRepository).deleteAllByIdInBatch(List.of(staffUserId));
    }

    @Test
    @DisplayName("cache eviction fires per staff user id — TokensValidAfterCache invalidation AND "
            + "UserProfileCacheEvictor eviction, both after-commit, for every id in the batch")
    void should_evictBothCachesPerStaffUserId() {
        UUID actorId = UUID.randomUUID();
        UUID salonId = UUID.randomUUID();
        UUID userA = UUID.randomUUID();
        UUID userB = UUID.randomUUID();
        when(masterRepository.findAllByUserIdInWithUser(List.of(userA, userB))).thenReturn(List.of());
        service = newService();

        service.dispose(actorId, salonId, List.of(userA, userB), StaffDisposalReason.SALON_DELETION);

        verify(tokensValidAfterCache).invalidateAfterCommit(userA);
        verify(tokensValidAfterCache).invalidateAfterCommit(userB);
        verify(userProfileCacheEvictor).evictAfterCommit(userA);
        verify(userProfileCacheEvictor).evictAfterCommit(userB);
    }

    @Test
    @DisplayName("the users hard-delete targets exactly the caller-supplied staffUserIds batch — "
            + "never a master-derived id list")
    void should_deleteExactlyTheSuppliedStaffUserIds() {
        UUID actorId = UUID.randomUUID();
        UUID salonId = UUID.randomUUID();
        UUID staffUserId = UUID.randomUUID();
        lenient().when(masterRepository.findAllByUserIdInWithUser(List.of(staffUserId)))
                .thenReturn(List.of());
        service = newService();

        service.dispose(actorId, salonId, List.of(staffUserId), StaffDisposalReason.SALON_DELETION);

        verify(userRepository).lockAvatarPointersByIdIn(List.of(staffUserId));
        verify(userRepository).deleteAllByIdInBatch(eq(List.of(staffUserId)));
        verifyNoMoreInteractions(userRepository);
    }

    @Test
    @DisplayName("H1/S-L2: avatar pointers are row-locked, then own media keys read by entity, then ONE purge "
            + "registered, then the own media rows deleted — all BEFORE the users delete")
    void should_lockPointersThenRegisterPurge_beforeUsersDelete_when_reasonIsNotSelfDelete() {
        UUID salonId = UUID.randomUUID();
        UUID staffUserId = UUID.randomUUID();
        UUID masterId = UUID.randomUUID();
        MediaFileKey media = new MediaFileKey(UUID.randomUUID(), "portfolio/x.jpg", EntityType.MASTER, masterId);
        when(userRepository.lockAvatarPointersByIdIn(List.of(staffUserId)))
                .thenReturn(List.of(avatarPointers(staffUserId, "avatars/" + staffUserId + "/a.jpg", null)));
        when(masterRepository.findAllByUserIdInWithUser(List.of(staffUserId)))
                .thenReturn(List.of(masterWithUser(masterId, staffUserId, "Olena", "K")));
        when(mediaRepository.findAccountMediaKeys(List.of(staffUserId), List.of(masterId))).thenReturn(List.of(media));
        lenient().when(masterRepository.findIdsWithHistoricalReferences(List.of(masterId))).thenReturn(List.of());
        service = newService();

        service.dispose(UUID.randomUUID(), salonId, List.of(staffUserId), StaffDisposalReason.MASTER_REMOVAL);

        var order = inOrder(userRepository, mediaRepository, accountBlobPurgeRegistrar);
        order.verify(userRepository).lockAvatarPointersByIdIn(List.of(staffUserId));
        order.verify(mediaRepository).findAccountMediaKeys(List.of(staffUserId), List.of(masterId));
        order.verify(accountBlobPurgeRegistrar).registerAfterCommit(List.of(new AccountBlobPointers(
                staffUserId, "avatars/" + staffUserId + "/a.jpg", null, List.of(media))));
        order.verify(mediaRepository).deleteAccountMedia(List.of(staffUserId), List.of(masterId));
        order.verify(userRepository).deleteAllByIdInBatch(List.of(staffUserId));
    }

    @Test
    @DisplayName("P-M1: a multi-user disposal registers exactly ONE purge carrying every user's pointers")
    void should_registerSinglePurgeForAllUsers_when_batchDisposed() {
        UUID salonId = UUID.randomUUID();
        UUID userA = UUID.randomUUID();
        UUID userB = UUID.randomUUID();
        UUID masterB = UUID.randomUUID();
        MediaFileKey mediaB = new MediaFileKey(UUID.randomUUID(), "portfolio/b.jpg", EntityType.MASTER, masterB);
        when(userRepository.lockAvatarPointersByIdIn(List.of(userA, userB))).thenReturn(List.of(
                avatarPointers(userA, "avatars/" + userA + "/a.jpg", null), avatarPointers(userB, null, null)));
        when(masterRepository.findAllByUserIdInWithUser(List.of(userA, userB)))
                .thenReturn(List.of(masterWithUser(masterB, userB, "B", "B")));
        when(mediaRepository.findAccountMediaKeys(List.of(userA, userB), List.of(masterB))).thenReturn(List.of(mediaB));
        lenient().when(masterRepository.findIdsWithHistoricalReferences(List.of(masterB))).thenReturn(List.of());
        service = newService();

        service.dispose(UUID.randomUUID(), salonId, List.of(userA, userB), StaffDisposalReason.SALON_DELETION);

        verify(accountBlobPurgeRegistrar, times(1)).registerAfterCommit(List.of(
                new AccountBlobPointers(userA, "avatars/" + userA + "/a.jpg", null, List.of()),
                new AccountBlobPointers(userB, null, null, List.of(mediaB))));
    }

    @Test
    @DisplayName("Phase 363: disposal is entity-keyed — it never reads or deletes by uploader, so an admin "
            + "(no masters row) only loses their own USER rows, never the salon's photos")
    void should_keyMediaOnlyOnOwnEntities_when_adminRemoved() {
        UUID salonId = UUID.randomUUID();
        UUID adminUserId = UUID.randomUUID();
        when(userRepository.lockAvatarPointersByIdIn(List.of(adminUserId)))
                .thenReturn(List.of(avatarPointers(adminUserId, null, null)));
        when(masterRepository.findAllByUserIdInWithUser(List.of(adminUserId))).thenReturn(List.of());
        when(mediaRepository.findAccountMediaKeys(List.of(adminUserId), List.of())).thenReturn(List.of());
        service = newService();

        service.dispose(UUID.randomUUID(), salonId, List.of(adminUserId), StaffDisposalReason.ADMIN_REMOVAL);

        verify(mediaRepository).findAccountMediaKeys(List.of(adminUserId), List.of());
        verify(mediaRepository).deleteAccountMedia(List.of(adminUserId), List.of());
        verifyNoMoreInteractions(mediaRepository);
        verify(accountBlobPurgeRegistrar).registerAfterCommit(
                List.of(new AccountBlobPointers(adminUserId, null, null, List.of())));
    }

    private static UserAvatarPointers avatarPointers(UUID id, String key, String url) {
        return new UserAvatarPointers() {
            @Override public UUID getId() { return id; }
            @Override public String getAvatarR2Key() { return key; }
            @Override public String getAvatarUrl() { return url; }
        };
    }

    @Test
    @DisplayName("H1: SELF_DELETE never registers a purge here — the self-delete service owns its own sweep — "
            + "but still deletes the account's own media rows (Phase 363 D4: no cascade does it any more)")
    void should_notRegisterBlobPurge_when_reasonIsSelfDelete() {
        UUID staffUserId = UUID.randomUUID();
        lenient().when(masterRepository.findAllByUserIdInWithUser(List.of(staffUserId))).thenReturn(List.of());
        service = newService();

        service.dispose(staffUserId, UUID.randomUUID(), List.of(staffUserId), StaffDisposalReason.SELF_DELETE);

        verifyNoInteractions(accountBlobPurgeRegistrar);
        verify(mediaRepository).deleteAccountMedia(List.of(staffUserId), List.of());
        verifyNoMoreInteractions(mediaRepository);
    }

    @Test
    @DisplayName("the audit log names the CALLER'S operation and the actor, for every reason except "
            + "SELF_DELETE — a MASTER_REMOVAL disposal must not render \"Salon deletion\"")
    void should_renderReasonLabelAndActor_when_reasonIsNotSelfDelete() {
        UUID actorId = UUID.randomUUID();
        UUID salonId = UUID.randomUUID();
        UUID staffUserId = UUID.randomUUID();
        when(masterRepository.findAllByUserIdInWithUser(List.of(staffUserId))).thenReturn(List.of());
        service = newService();

        service.dispose(actorId, salonId, List.of(staffUserId), StaffDisposalReason.MASTER_REMOVAL);

        assertThat(appender.list).hasSize(1);
        ILoggingEvent event = appender.list.get(0);
        assertThat(event.getLevel()).isEqualTo(Level.INFO);
        String rendered = event.getFormattedMessage();
        assertThat(rendered)
                .startsWith("Master removal staff hard-delete:")
                .contains("by actor " + actorId)
                .doesNotContain("Salon deletion");
    }

    @Test
    @DisplayName("Phase 301 audit-log fix — SELF_DELETE omits the \"by actor\" clause entirely, "
            + "since the deleted account IS the actor and naming it reads as a third party having "
            + "ordered the deletion — the account's id still appears via the (always-rendered) "
            + "staff-ids clause, so this is 'no actor clause', never 'no id anywhere'")
    void should_omitActorClause_when_reasonIsSelfDelete() {
        UUID actorId = UUID.randomUUID();
        UUID salonId = UUID.randomUUID();
        when(masterRepository.findAllByUserIdInWithUser(List.of(actorId))).thenReturn(List.of());
        service = newService();

        service.dispose(actorId, salonId, List.of(actorId), StaffDisposalReason.SELF_DELETE);

        assertThat(appender.list).hasSize(1);
        String rendered = appender.list.get(0).getFormattedMessage();
        // Correction (backend-security HIGH follow-up): this used to also assert
        // .doesNotContain(actorId.toString()) — but for a self-delete actorId == staffUserIds
        // .get(0), and the fix for the finding renders staffUserIds unconditionally, so that
        // assertion is now false BY DESIGN. The real intent was always "no `by actor` clause",
        // not "no id anywhere" — asserting the latter is what let the anonymous-line defect land
        // in the first place. Reconciled to assert the literal clause text is absent while
        // allowing (and confirming) the id surfaces through the staff-ids clause instead.
        assertThat(rendered)
                .startsWith("Self-delete staff hard-delete:")
                .doesNotContain("by actor")
                .contains(actorId.toString());
    }

    @Test
    @DisplayName("Phase 301 audit-log fix (part 2) — salonId == null (an INDEPENDENT_MASTER "
            + "self-delete) omits the \"for salon\" clause entirely instead of rendering the "
            + "literal word \"null\", and STILL renders the disposed account's own id")
    void should_omitSalonClause_when_salonIdIsNull() {
        UUID actorId = UUID.randomUUID();
        when(masterRepository.findAllByUserIdInWithUser(List.of(actorId))).thenReturn(List.of());
        service = newService();

        service.dispose(actorId, null, List.of(actorId), StaffDisposalReason.SELF_DELETE);

        assertThat(appender.list).hasSize(1);
        String rendered = appender.list.get(0).getFormattedMessage();
        // Correction (backend-security HIGH follow-up): this test originally asserted only the
        // absence of "for salon" and "null" — it was written to catch the literal word "null"
        // leaking in for an unset salonId, but it inadvertently PINNED the anonymous-line defect:
        // for an INDEPENDENT_MASTER self-delete this is the exact combination (salonId == null,
        // reason == SELF_DELETE) that rendered ZERO identifying data. The line must be anonymous
        // of *salon*, but never of *account* — added the id-presence assertion to say so.
        assertThat(rendered)
                .startsWith("Self-delete staff hard-delete:")
                .doesNotContain("for salon")
                .doesNotContain("null")
                .contains(actorId.toString());
    }

    @Test
    @DisplayName("backend-security HIGH — an INDEPENDENT_MASTER self-delete (salonId == null AND "
            + "reason == SELF_DELETE, so BOTH the salon clause and the actor clause are empty) "
            + "still renders the disposed account's id; accountability must never depend on which "
            + "of the other two clauses happens to be non-empty")
    void should_renderStaffAccountId_when_independentMasterSelfDeletes() {
        UUID actorId = UUID.randomUUID();
        when(masterRepository.findAllByUserIdInWithUser(List.of(actorId))).thenReturn(List.of());
        service = newService();

        service.dispose(actorId, null, List.of(actorId), StaffDisposalReason.SELF_DELETE);

        assertThat(appender.list).hasSize(1);
        String rendered = appender.list.get(0).getFormattedMessage();
        assertThat(rendered)
                .as("before the fix, this exact combination rendered zero identifying data")
                .startsWith("Self-delete staff hard-delete:")
                .doesNotContain("for salon")
                .doesNotContain("by actor")
                .contains(actorId.toString());
    }

    @Test
    @DisplayName("backend-security HIGH follow-up — a salon-staff self-delete (salonId != null, "
            + "reason == SELF_DELETE) identifies the salon AND the individual, not just the salon")
    void should_renderStaffAccountId_when_salonStaffSelfDeletes() {
        UUID actorId = UUID.randomUUID();
        UUID salonId = UUID.randomUUID();
        when(masterRepository.findAllByUserIdInWithUser(List.of(actorId))).thenReturn(List.of());
        service = newService();

        service.dispose(actorId, salonId, List.of(actorId), StaffDisposalReason.SELF_DELETE);

        assertThat(appender.list).hasSize(1);
        String rendered = appender.list.get(0).getFormattedMessage();
        assertThat(rendered)
                .startsWith("Self-delete staff hard-delete:")
                .contains("for salon " + salonId)
                .doesNotContain("by actor")
                .contains(actorId.toString());
    }

    /**
     * backend-qa follow-up (2026-09-08): {@code StaffDisposalReason} has FOUR values, but the
     * three tests above only ever rendered MASTER_REMOVAL and SELF_DELETE — SALON_DELETION and
     * ADMIN_REMOVAL were exercised only as constructor arguments (in the other tests in this
     * class, and in {@code SalonServiceRemoveAdminTest}'s {@code verify(...).dispose(...)} against
     * a MOCKED disposal service), never against the actual rendered log line. A caller-side test
     * that only asserts "removeAdmin passed StaffDisposalReason.ADMIN_REMOVAL to the mock" proves
     * nothing about what {@link StaffAccountDisposalService#dispose} does with that enum value —
     * {@code reason.label()} could silently return the wrong string for ADMIN_REMOVAL specifically
     * (e.g. a copy-paste of MASTER_REMOVAL's "Master removal") and every existing test would still
     * pass. This closes that gap for the two previously-unasserted labels.
     */
    @ParameterizedTest(name = "{0} renders \"{1} staff hard-delete:\"")
    @DisplayName("every StaffDisposalReason renders its OWN label, not a neighbour's — "
            + "SALON_DELETION and ADMIN_REMOVAL were previously asserted only as constructor "
            + "arguments, never against the rendered log line")
    @CsvSource({
            "SALON_DELETION, Salon deletion",
            "ADMIN_REMOVAL, Admin removal"
    })
    void should_renderOwnLabel_when_reasonIsSalonDeletionOrAdminRemoval(
            StaffDisposalReason reason, String expectedLabel) {
        UUID actorId = UUID.randomUUID();
        UUID salonId = UUID.randomUUID();
        UUID staffUserId = UUID.randomUUID();
        when(masterRepository.findAllByUserIdInWithUser(List.of(staffUserId))).thenReturn(List.of());
        service = newService();

        service.dispose(actorId, salonId, List.of(staffUserId), reason);

        assertThat(appender.list).hasSize(1);
        String rendered = appender.list.get(0).getFormattedMessage();
        assertThat(rendered)
                .as("rendered line for reason=%s", reason)
                .startsWith(expectedLabel + " staff hard-delete:")
                .contains("by actor " + actorId)
                .contains("for salon " + salonId);
    }
}
