package com.beautica.booking.service;

import com.beautica.booking.domain.GuestCancelToken;
import com.beautica.notification.channel.GuestMessageRouters;
import com.beautica.booking.crypto.GuestCancelTokenCipherFixtures;
import com.beautica.booking.domain.CancelTokenHasher;
import com.beautica.auth.phoneotp.GuestTokenProvider;
import com.beautica.booking.dto.GuestBookingRequest;
import com.beautica.booking.dto.GuestBookingResponse;
import com.beautica.booking.entity.Booking;
import com.beautica.booking.enums.BookingSource;
import com.beautica.booking.enums.BookingStatus;
import com.beautica.booking.repository.BookingRepository;
import com.beautica.booking.repository.TestPostLockSlotCheck;
import com.beautica.config.BookingSmsProperties;
import com.beautica.common.exception.BusinessException;
import com.beautica.common.exception.NotFoundException;
import com.beautica.master.entity.Master;
import com.beautica.notification.inapp.service.InAppNotificationService;
import com.beautica.notification.service.NotificationOutboxService;
import com.beautica.notification.sms.SmsService;
import com.beautica.service.entity.MasterServiceAssignment;
import com.beautica.service.entity.ServiceDefinition;
import com.beautica.user.User;
import io.jsonwebtoken.JwtException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.core.task.SyncTaskExecutor;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("GuestBookingService — guest booking creation & auto-confirm")
class GuestBookingServiceTest {

    private static final String SLUG = "marija-l-cd34";
    private static final String GUEST_PHONE = "+380501234567";
    private static final GuestTokenProvider.GuestTokenClaims GUEST_CLAIMS =
            new GuestTokenProvider.GuestTokenClaims(GUEST_PHONE, "guest-jti-1");
    private static final String FRONTEND = "https://app.beautica.test";

    @Mock private GuestTokenProvider guestTokenProvider;
    @Mock private com.beautica.client.service.ClientPhoneAttachService clientPhoneAttachService;
    @Mock private com.beautica.master.repository.MasterRepository masterRepository;
    @Mock private com.beautica.service.repository.MasterServiceRepository masterServiceRepository;
    @Mock private BookingRepository bookingRepository;
    @Mock private com.beautica.booking.repository.AppointmentRepository appointmentRepository;
    @Mock private SlotCalculationService slotCalculationService;
    @Mock private NotificationOutboxService outboxService;
    @Mock private SmsService smsService;
    @Mock private com.beautica.service.service.SalonCatalogCacheEvictor salonCatalogCacheEvictor;
    @Mock private InAppNotificationService inAppNotificationService;
    @Mock private RetiredBookingSlugGuard retiredBookingSlugGuard;
    @Mock private SalonGuestMasterResolver salonGuestMasterResolver;
    @Mock private GuestTokenBookingCap guestTokenBookingCap;
    @Mock private com.beautica.moderation.service.BookingBlockGuard bookingBlockGuard;
    @Mock private com.beautica.notification.telegram.link.GuestTelegramLinkService guestTelegramLinkService;
    @Mock private org.springframework.transaction.PlatformTransactionManager transactionManager;

    private GuestBookingService service;

    private final UUID masterId = UUID.randomUUID();
    private final UUID serviceId = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        service = new GuestBookingService(
                guestTokenProvider, masterRepository, masterServiceRepository, bookingRepository,
                appointmentRepository, slotCalculationService, outboxService, smsDispatcher(),
                new BookingSmsProperties(), salonCatalogCacheEvictor,
                new VisitPlanner(masterServiceRepository), new GuestCancelUrlBuilder(FRONTEND),
                GuestCancelTokenCipherFixtures.testCipher(),
                java.time.Clock.fixed(OffsetDateTime.parse("2026-06-01T10:00:00Z").toInstant(), ZoneOffset.UTC),
                inAppNotificationService, retiredBookingSlugGuard, salonGuestMasterResolver, guestTokenBookingCap,
                bookingBlockGuard, guestTelegramLinkService, clientPhoneAttachService, transactionManager, org.mockito.Mockito.mock(com.beautica.common.security.ReviewAccountWall.class));

        // Phase 337 fix: BookingSlotLockGuard.lockMasterAndAssertFree now re-checks bookability
        // AFTER the advisory lock (PostLockSlotGuard, closing the self-delete-race CRITICAL), fused
        // since the Phase 337 follow-up with the overlap re-check into one statement. Defaulting to
        // "still bookable, no overlap" here (lenient — only the create-path tests reach this call)
        // keeps every pre-existing create-path test's intent unchanged.
        // Phase 435 audit-fix — the cancel token is sealed AFTER persist (AES-GCM AAD = the row id), so the mocked
        // persist must assign ids the way Hibernate's UUID generator does.
        lenient().when(appointmentRepository.save(any())).thenAnswer(inv -> {
            org.springframework.test.util.ReflectionTestUtils.setField((Object) inv.getArgument(0), "id", UUID.randomUUID());
            return inv.getArgument(0);
        });
        lenient().when(bookingRepository.findPostLockBookabilityAndOverlap(any(), any(), any()))
                .thenReturn(Optional.of(new TestPostLockSlotCheck(true, false)));
    }

    /**
     * The REAL {@link BookingSmsDispatcher} over the mocked {@link SmsService} seam, driven by a
     * {@link SyncTaskExecutor} — the same shape {@code StaffBookingServiceTest} uses, and the same
     * shape the {@code test} profile wires in production code ({@code AsyncConfig#syncSmsSendExecutor}).
     *
     * <p>A mocked dispatcher would have been less work and strictly worse: every {@code
     * verify(smsService)} row below would then assert only that a hand-off was requested, and a
     * dispatcher that silently stopped sending would keep them all green. Running the real one inline
     * keeps those rows meaning "the message was sent", exactly as before the hand-off was introduced,
     * while still proving the service holds no {@code SmsService} of its own.
     */
    private BookingSmsDispatcher smsDispatcher() {
        return new BookingSmsDispatcher(GuestMessageRouters.smsOnly(smsService), new SyncTaskExecutor(), org.mockito.Mockito.mock(com.beautica.common.security.ReviewAccountWall.class));
    }

    @Test
    @DisplayName("should stamp the single booking with the injected clock's instant and the request's policy version (phase 381)")
    void should_persistConsentFromClockAndRequest_when_singleServiceBooked() {
        OffsetDateTime startsAt = OffsetDateTime.parse("2026-06-10T12:00:00+03:00");
        stubHappyPath(startsAt);
        when(bookingRepository.saveAll(any())).thenAnswer(GuestBookingServiceTest::persistedWithIds);

        service.createGuestBooking("Bearer guest.jwt.token", SLUG,
                new GuestBookingRequest(serviceId, null, startsAt, "Олена", "Коваль", true, "2026-10-20.2"));

        ArgumentCaptor<List<Booking>> savedCaptor = ArgumentCaptor.forClass(List.class);
        verify(bookingRepository).saveAll(savedCaptor.capture());
        Booking saved = savedCaptor.getValue().get(0);
        assertThat(saved.getGuestPrivacyAcceptedAt()).isEqualTo(java.time.Instant.parse("2026-06-01T10:00:00Z"));
        assertThat(saved.getGuestPrivacyPolicyVersion()).isEqualTo("2026-10-20.2");
    }

    @Test
    @DisplayName("should attach the telegram block for the OTP-verified phone and never issue a link token (phase 407 D6)")
    void should_attachTelegramAvailability_when_bookingCreated() {
        OffsetDateTime startsAt = OffsetDateTime.parse("2026-06-10T12:00:00+03:00");
        stubHappyPath(startsAt);
        when(bookingRepository.saveAll(any())).thenAnswer(GuestBookingServiceTest::persistedWithIds);
        var availability = new com.beautica.notification.telegram.link.dto.TelegramAvailability(true, true);
        when(guestTelegramLinkService.availabilityForPhone(GUEST_PHONE)).thenReturn(availability);

        GuestBookingResponse response = service.createGuestBooking("Bearer guest.jwt.token", SLUG,
                new GuestBookingRequest(serviceId, null, startsAt, "Олена", "Коваль", true, "2026-10-20"));

        assertThat(response.telegram()).isSameAs(availability);
        verify(guestTelegramLinkService).availabilityForPhone(GUEST_PHONE);
        org.mockito.Mockito.verifyNoMoreInteractions(guestTelegramLinkService);
    }

    @Test
    @DisplayName("should read the telegram link state only AFTER the booking transaction committed (phase 407 audit)")
    void should_readTelegramStateAfterCommit_when_bookingCreated() {
        OffsetDateTime startsAt = OffsetDateTime.parse("2026-06-10T12:00:00+03:00");
        stubHappyPath(startsAt);
        when(bookingRepository.saveAll(any())).thenAnswer(GuestBookingServiceTest::persistedWithIds);

        service.createGuestBooking("Bearer guest.jwt.token", SLUG,
                new GuestBookingRequest(serviceId, null, startsAt, "Олена", "Коваль", true, "2026-10-20"));

        var order = org.mockito.Mockito.inOrder(transactionManager, bookingRepository, guestTelegramLinkService);
        order.verify(transactionManager).getTransaction(any());
        order.verify(bookingRepository).saveAll(any());
        order.verify(transactionManager).commit(any());
        order.verify(guestTelegramLinkService).availabilityForPhone(GUEST_PHONE);
    }

    @Test
    @DisplayName("salon route attaches the telegram block too, once, read after the commit (phase 407 D6)")
    void should_attachTelegramAfterCommit_when_salonRouteBookingCreated() {
        OffsetDateTime startsAt = OffsetDateTime.parse("2026-06-10T12:00:00+03:00");
        when(guestTokenProvider.validateClaims(anyString())).thenReturn(GUEST_CLAIMS);
        when(salonGuestMasterResolver.resolveBookableMaster(SALON_SLUG, masterId)).thenReturn(master());
        when(masterServiceRepository.findByMasterIdAndIdWithGraph(masterId, serviceId))
                .thenReturn(Optional.of(masterService()));
        when(bookingRepository.acquireAdvisoryLockWithTimeout(masterId)).thenReturn(1);
        stubSlotAvailable(startsAt);
        when(bookingRepository.saveAll(any())).thenAnswer(GuestBookingServiceTest::persistedWithIds);
        var availability = new com.beautica.notification.telegram.link.dto.TelegramAvailability(true, false);
        when(guestTelegramLinkService.availabilityForPhone(GUEST_PHONE)).thenReturn(availability);

        GuestBookingResponse response = service.createSalonGuestBooking("Bearer guest.jwt", SALON_SLUG, masterId,
                new GuestBookingRequest(serviceId, null, startsAt, "Олена", "Коваль", true, "2026-10-20"));

        assertThat(response.telegram()).isSameAs(availability);
        var order = org.mockito.Mockito.inOrder(transactionManager, guestTelegramLinkService);
        order.verify(transactionManager).commit(any());
        order.verify(guestTelegramLinkService).availabilityForPhone(GUEST_PHONE);
        org.mockito.Mockito.verifyNoMoreInteractions(guestTelegramLinkService);
    }

    @Test
    @DisplayName("a rolled-back create (slot taken) never reads the telegram link state (phase 407 D6)")
    void should_notReadTelegramState_when_createRolledBack() {
        OffsetDateTime startsAt = OffsetDateTime.parse("2026-06-10T12:00:00+03:00");
        when(guestTokenProvider.validateClaims(anyString())).thenReturn(GUEST_CLAIMS);
        when(masterRepository.findByBookingSlugWithUser(SLUG)).thenReturn(Optional.of(master()));
        when(masterServiceRepository.findByMasterIdAndIdWithGraph(masterId, serviceId))
                .thenReturn(Optional.of(masterService()));
        when(bookingRepository.acquireAdvisoryLockWithTimeout(masterId)).thenReturn(1);
        when(bookingRepository.findPostLockBookabilityAndOverlap(eq(masterId), any(), any()))
                .thenReturn(Optional.of(new TestPostLockSlotCheck(true, true)));
        stubSlotAvailable(startsAt);

        assertThatThrownBy(() -> service.createGuestBooking("Bearer guest.jwt.token", SLUG,
                new GuestBookingRequest(serviceId, null, startsAt, "Олена", "Коваль", true, "2026-10-20")))
                .isInstanceOf(BusinessException.class)
                .extracting("status").isEqualTo(org.springframework.http.HttpStatus.CONFLICT);

        verify(transactionManager).rollback(any());
        verify(transactionManager, never()).commit(any());
        verifyNoInteractions(guestTelegramLinkService);
    }

    @Test
    @DisplayName("should still return the committed booking with telegram UNAVAILABLE when the link read throws")
    void should_returnBookingWithUnavailableTelegram_when_linkReadThrows() {
        OffsetDateTime startsAt = OffsetDateTime.parse("2026-06-10T12:00:00+03:00");
        stubHappyPath(startsAt);
        when(bookingRepository.saveAll(any())).thenAnswer(GuestBookingServiceTest::persistedWithIds);
        var linkService = org.mockito.Mockito.mock(com.beautica.notification.telegram.link.TelegramLinkService.class);
        when(linkService.statusForPhone(GUEST_PHONE))
                .thenThrow(new org.springframework.dao.QueryTimeoutException("statement timeout"));
        var realTelegram = new com.beautica.notification.telegram.link.GuestTelegramLinkService(
                org.mockito.Mockito.mock(GuestCancelTokenResolver.class), linkService,
                new com.beautica.config.TelegramProperties(true, com.beautica.config.TelegramMode.CAPTURE, "",
                        "beautica_test_bot", "", "https://api.telegram.org", java.time.Duration.ofMinutes(30),
                        List.of()),
                com.github.benmanes.caffeine.cache.Caffeine.newBuilder()
                        .build(key -> io.github.bucket4j.Bucket.builder()
                                .addLimit(io.github.bucket4j.BandwidthBuilder.builder().capacity(3)
                                        .refillIntervally(3, java.time.Duration.ofMinutes(10)).build())
                                .build()),
                transactionManager, java.time.Clock.systemUTC());
        GuestBookingService withRealTelegram = new GuestBookingService(
                guestTokenProvider, masterRepository, masterServiceRepository, bookingRepository,
                appointmentRepository, slotCalculationService, outboxService, smsDispatcher(),
                new BookingSmsProperties(), salonCatalogCacheEvictor,
                new VisitPlanner(masterServiceRepository), new GuestCancelUrlBuilder(FRONTEND),
                GuestCancelTokenCipherFixtures.testCipher(),
                java.time.Clock.fixed(OffsetDateTime.parse("2026-06-01T10:00:00Z").toInstant(), ZoneOffset.UTC),
                inAppNotificationService, retiredBookingSlugGuard, salonGuestMasterResolver, guestTokenBookingCap,
                bookingBlockGuard, realTelegram, clientPhoneAttachService, transactionManager, org.mockito.Mockito.mock(com.beautica.common.security.ReviewAccountWall.class));

        GuestBookingResponse response = withRealTelegram.createGuestBooking("Bearer guest.jwt.token", SLUG,
                new GuestBookingRequest(serviceId, null, startsAt, "Олена", "Коваль", true, "2026-10-20"));

        assertThat(response.cancelUrl()).startsWith(FRONTEND + "/c/");
        assertThat(response.telegram())
                .isEqualTo(com.beautica.notification.telegram.link.dto.TelegramAvailability.UNAVAILABLE);
        verify(bookingRepository).saveAll(any());
        verify(transactionManager).commit(any());
        verify(transactionManager, never()).rollback(any());
    }

    @Test
    @DisplayName("should persist a CONFIRMED LINK booking, send Ukrainian SMS with cancelUrl, and notify master")
    void should_createConfirmedGuestBooking_when_slotIsFree() {
        OffsetDateTime startsAt = OffsetDateTime.parse("2026-06-10T12:00:00+03:00");
        stubHappyPath(startsAt);
        when(bookingRepository.saveAll(any())).thenAnswer(GuestBookingServiceTest::persistedWithIds);

        GuestBookingResponse response = service.createGuestBooking(
                "Bearer guest.jwt.token", SLUG,
                new GuestBookingRequest(serviceId, null, startsAt, "Олена", "Коваль", true, "2026-10-20"));

        // Phase 22.12: BookingSlotLockGuard#saveOrConflict(repo, Booking) now delegates to the
        // list overload (saveAll + flush) so the constraint-violation → 409 mapping cannot drift
        // between the single-service and visit create paths — see that class's Javadoc.
        ArgumentCaptor<List<Booking>> savedCaptor = ArgumentCaptor.forClass(List.class);
        verify(bookingRepository).saveAll(savedCaptor.capture());
        Booking saved = savedCaptor.getValue().get(0);
        assertThat(saved.getStatus()).isEqualTo(BookingStatus.CONFIRMED);
        assertThat(saved.getBookingSource()).isEqualTo(BookingSource.LINK);
        assertThat(saved.getGuestName()).isEqualTo("Олена");
        assertThat(saved.getGuestPhone()).isEqualTo(GUEST_PHONE);
        assertThat(saved.getCancelToken()).isNotNull();
        assertThat(response.cancelUrl()).startsWith(FRONTEND + "/c/");
        // V206: the persisted column is the SHA-256 of the raw token the guest's link carries.
        GuestCancelToken linkToken = GuestCancelToken.valueOf(response.cancelUrl().substring((FRONTEND + "/c/").length()));
        assertThat(linkToken).isEqualTo(saved.getCancelToken());
        // Phase 435 follow-up: a NEW token is the short form — 16 base62 chars, never a UUID.
        assertThat(linkToken.value()).matches("[0-9A-Za-z]{16}");
        assertThat(linkToken.isLegacy()).isFalse();
        assertThat(saved.getCancelTokenHash()).isEqualTo(CancelTokenHasher.hash(linkToken));
        // Phase 435 (V230): the reversible copy opens to the very token the guest's link carries.
        assertThat(GuestCancelTokenCipherFixtures.testCipher().open(saved.getCancelTokenSealed(),
                com.beautica.booking.crypto.GuestCancelTokenCipher.Row.booking(saved.getId()))).isEqualTo(linkToken);

        verify(outboxService).enqueueNewBooking(any());
        ArgumentCaptor<String> textCaptor = ArgumentCaptor.forClass(String.class);
        verify(smsService).send(eq(GUEST_PHONE), textCaptor.capture());
        assertThat(textCaptor.getValue())
                .contains("Ваш запис підтверджено")
                .contains(response.cancelUrl());
        // Advisory-lock DoS fix regression: the fused acquireAdvisoryLockWithTimeout() query
        // (perf fix — sets the transaction-scoped lock_timeout AND takes the master lock in one
        // round trip) must be the query actually used to acquire the master lock (see
        // BookingRepository.acquireAdvisoryLockWithTimeout / GuestBookingService.persistBooking
        // Javadoc). Its presence here in place of the old two-step
        // setBookingLockTimeout()+acquireAdvisoryLock() pair IS the regression guard that the
        // timeout ceiling is still applied before the lock wait.
        verify(bookingRepository).acquireAdvisoryLockWithTimeout(masterId);
    }

    // ── B527 — attach at create (CLI-62, GST-82) ─────────────────────────────

    @Test
    @DisplayName("B527: a phone that is a client account's verified phone creates an ATTACHED booking — no SMS, "
            + "no Telegram, attachedToAccount true")
    void should_createAttachedBooking_when_phoneBelongsToAClientAccount() {
        OffsetDateTime startsAt = OffsetDateTime.parse("2026-06-10T12:00:00+03:00");
        stubHappyPath(startsAt);
        when(bookingRepository.saveAll(any())).thenAnswer(GuestBookingServiceTest::persistedWithIds);
        com.beautica.user.User account = org.mockito.Mockito.mock(com.beautica.user.User.class);
        when(clientPhoneAttachService.lockAndFindAccount(GUEST_PHONE)).thenReturn(Optional.of(account));

        GuestBookingResponse response = service.createGuestBooking(
                "Bearer guest.jwt.token", SLUG,
                new GuestBookingRequest(serviceId, null, startsAt, "Олена", "Коваль", true, "2026-10-20"));

        ArgumentCaptor<List<Booking>> savedCaptor = ArgumentCaptor.forClass(List.class);
        verify(bookingRepository).saveAll(savedCaptor.capture());
        verify(clientPhoneAttachService).attachNew(account, savedCaptor.getValue().get(0));
        verify(bookingBlockGuard).requireClientMayBook(any(), eq(account));
        verify(bookingBlockGuard).requireGuestMayBook(any(), eq(GUEST_PHONE));
        verifyNoInteractions(smsService);
        assertThat(response.attachedToAccount()).isTrue();
        assertThat(response.telegram())
                .isEqualTo(com.beautica.notification.telegram.link.dto.TelegramAvailability.UNAVAILABLE);
        assertThat(response.cancelUrl()).as("the cancel link keeps working").startsWith(FRONTEND + "/c/");
        verify(outboxService).enqueueNewBooking(any());
    }

    @Test
    @DisplayName("B527 (NTF-67): an attached booking whose account has a confirmed email enqueues ONE client receipt "
            + "row (STATUS_CHANGED, keyed to the first item) next to the provider's NEW_BOOKING")
    void should_enqueueOneClientReceipt_when_attachedAccountHasConfirmedEmail() {
        OffsetDateTime startsAt = OffsetDateTime.parse("2026-06-10T12:00:00+03:00");
        stubHappyPath(startsAt);
        when(bookingRepository.saveAll(any())).thenAnswer(GuestBookingServiceTest::persistedWithIds);
        com.beautica.user.User account = org.mockito.Mockito.mock(com.beautica.user.User.class);
        when(account.hasConfirmedEmail()).thenReturn(true);
        when(clientPhoneAttachService.lockAndFindAccount(GUEST_PHONE)).thenReturn(Optional.of(account));

        service.createGuestBooking("Bearer guest.jwt.token", SLUG,
                new GuestBookingRequest(serviceId, null, startsAt, "Олена", "Коваль", true, "2026-10-20"));

        ArgumentCaptor<List<Booking>> savedCaptor = ArgumentCaptor.forClass(List.class);
        verify(bookingRepository).saveAll(savedCaptor.capture());
        verify(outboxService).enqueueStatusChanged(savedCaptor.getValue().get(0).getId());
        verify(outboxService).enqueueNewBooking(savedCaptor.getValue().get(0).getId());
    }

    @Test
    @DisplayName("B527 (NTF-D15): an attached booking whose account has no confirmed email enqueues no client receipt")
    void should_enqueueNoClientReceipt_when_attachedAccountHasNoConfirmedEmail() {
        OffsetDateTime startsAt = OffsetDateTime.parse("2026-06-10T12:00:00+03:00");
        stubHappyPath(startsAt);
        when(bookingRepository.saveAll(any())).thenAnswer(GuestBookingServiceTest::persistedWithIds);
        com.beautica.user.User account = org.mockito.Mockito.mock(com.beautica.user.User.class);
        when(account.hasConfirmedEmail()).thenReturn(false);
        when(clientPhoneAttachService.lockAndFindAccount(GUEST_PHONE)).thenReturn(Optional.of(account));

        service.createGuestBooking("Bearer guest.jwt.token", SLUG,
                new GuestBookingRequest(serviceId, null, startsAt, "Олена", "Коваль", true, "2026-10-20"));

        verify(outboxService, org.mockito.Mockito.never()).enqueueStatusChanged(any());
    }

    @Test
    @DisplayName("B527: no account owns the phone — a plain guest booking, attachedToAccount false, SMS as before")
    void should_createGuestBooking_when_noAccountOwnsThePhone() {
        OffsetDateTime startsAt = OffsetDateTime.parse("2026-06-10T12:00:00+03:00");
        stubHappyPath(startsAt);
        when(bookingRepository.saveAll(any())).thenAnswer(GuestBookingServiceTest::persistedWithIds);

        GuestBookingResponse response = service.createGuestBooking(
                "Bearer guest.jwt.token", SLUG,
                new GuestBookingRequest(serviceId, null, startsAt, "Олена", "Коваль", true, "2026-10-20"));

        verify(clientPhoneAttachService, org.mockito.Mockito.never()).attachNew(any(com.beautica.user.User.class),
                any(Booking.class));
        verify(bookingBlockGuard, org.mockito.Mockito.never()).requireClientMayBook(any(), any());
        verify(smsService).send(eq(GUEST_PHONE), anyString());
        assertThat(response.attachedToAccount()).isFalse();
        verify(outboxService, org.mockito.Mockito.never()).enqueueStatusChanged(any());
    }

    @Test
    @DisplayName("B527 (MOD-29): a blocked account refuses the booking made with its verified phone, before any save")
    void should_refuseAndPersistNothing_when_theAttachedAccountIsBlocked() {
        OffsetDateTime startsAt = OffsetDateTime.parse("2026-06-10T12:00:00+03:00");
        when(guestTokenProvider.validateClaims(anyString())).thenReturn(GUEST_CLAIMS);
        when(masterRepository.findByBookingSlugWithUser(SLUG)).thenReturn(Optional.of(master()));
        com.beautica.user.User account = org.mockito.Mockito.mock(com.beautica.user.User.class);
        when(clientPhoneAttachService.lockAndFindAccount(GUEST_PHONE)).thenReturn(Optional.of(account));
        org.mockito.Mockito.doThrow(com.beautica.common.exception.BookingUnavailableException.forMaster())
                .when(bookingBlockGuard).requireClientMayBook(any(), eq(account));

        assertThatThrownBy(() -> service.createGuestBooking("Bearer guest.jwt.token", SLUG,
                new GuestBookingRequest(serviceId, null, startsAt, "Олена", "Коваль", true, "2026-10-20")))
                .isInstanceOf(com.beautica.common.exception.BookingUnavailableException.class);

        verify(bookingRepository, org.mockito.Mockito.never()).saveAll(any());
        verifyNoInteractions(smsService);
    }

    /**
     * <b>The availability evict must run BEFORE the SMS, not after</b> (perf MEDIUM, 2026-08-18).
     *
     * <p>Both side-effects share ONE after-commit runnable, and the send was its first statement.
     * A Turbosms brown-out therefore delayed a correctness-critical eviction by up to the full
     * 3 s connect + 5 s read budget, and for that whole time parallel readers could repopulate — and
     * then keep serving for the 60 s cache TTL — a slot this very booking had just consumed. That is
     * precisely the double-book window {@code BookingAfterCommit} exists to close, reopened from the
     * inside by an unrelated network call. The evict is in-memory and cannot block; the send can.
     *
     * <p>Ordering, not mere presence, is the property — so this is an {@link InOrder} assertion.
     * Every other row in this suite verifies both collaborators independently and would stay green
     * with the statements swapped back, which is how the defect survived to be found by review.
     */
    @Test
    @DisplayName("should evict the availability caches BEFORE the confirmation SMS is attempted")
    void should_evictAvailabilityCachesBeforeSendingTheConfirmation_when_bookingCreated() {
        OffsetDateTime startsAt = OffsetDateTime.parse("2026-06-10T12:00:00+03:00");
        stubHappyPath(startsAt);
        when(bookingRepository.saveAll(any())).thenAnswer(GuestBookingServiceTest::persistedWithIds);

        service.createGuestBooking("Bearer guest.jwt.token", SLUG,
                new GuestBookingRequest(serviceId, null, startsAt, "Олена", "Коваль", true, "2026-10-20"));

        InOrder inOrder = org.mockito.Mockito.inOrder(slotCalculationService, smsService);
        inOrder.verify(slotCalculationService).evictMasterAvailabilityCaches(masterId);
        inOrder.verify(smsService).send(eq(GUEST_PHONE), anyString());
    }

    @Test
    @DisplayName("should throw 409 when the requested slot is already taken")
    void should_throw409_when_slotTaken() {
        OffsetDateTime startsAt = OffsetDateTime.parse("2026-06-10T12:00:00+03:00");
        when(guestTokenProvider.validateClaims(anyString())).thenReturn(GUEST_CLAIMS);
        when(masterRepository.findByBookingSlugWithUser(SLUG)).thenReturn(Optional.of(master()));
        when(masterServiceRepository.findByMasterIdAndIdWithGraph(masterId, serviceId))
                .thenReturn(Optional.of(masterService()));
        when(bookingRepository.acquireAdvisoryLockWithTimeout(masterId)).thenReturn(1);
        when(bookingRepository.findPostLockBookabilityAndOverlap(eq(masterId), any(), any()))
                .thenReturn(Optional.of(new TestPostLockSlotCheck(true, true)));
        // On schedule on purpose: the 409 this test asserts must come from the OVERLAP check, not
        // from the create-path schedule-fit gate (which would return the same status for the wrong
        // reason and defang the assertion).
        stubSlotAvailable(startsAt);

        assertThatThrownBy(() -> service.createGuestBooking(
                "Bearer t", SLUG, new GuestBookingRequest(serviceId, null, startsAt, "Олена", "Коваль", true, "2026-10-20")))
                .isInstanceOf(BusinessException.class)
                .extracting("status").isEqualTo(org.springframework.http.HttpStatus.CONFLICT);

        verify(bookingRepository, never()).saveAll(any());
        verifyNoInteractions(smsService);
        // Lock timeout must still be set even when the slot turns out to be taken — it is
        // fused into the same statement as the lock acquisition attempt, which is the first
        // lock-related statement in the transaction.
        verify(bookingRepository).acquireAdvisoryLockWithTimeout(masterId);
    }

    @Test
    @DisplayName("should throw 404 when the service does not belong to the resolved master")
    void should_throw404_when_serviceNotOwnedByMaster() {
        OffsetDateTime startsAt = OffsetDateTime.parse("2026-06-10T12:00:00+03:00");
        when(guestTokenProvider.validateClaims(anyString())).thenReturn(GUEST_CLAIMS);
        when(masterRepository.findByBookingSlugWithUser(SLUG)).thenReturn(Optional.of(master()));
        // empty = the WHERE ms.master.id = :masterId AND ms.id = :id matched nothing
        when(masterServiceRepository.findByMasterIdAndIdWithGraph(masterId, serviceId))
                .thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.createGuestBooking(
                "Bearer t", SLUG, new GuestBookingRequest(serviceId, null, startsAt, "Олена", "Коваль", true, "2026-10-20")))
                .isInstanceOf(NotFoundException.class);

        // Neither the fused (with-timeout) nor the plain master-lock query ran — persistBooking
        // was never reached, so no lock-acquisition attempt (and therefore no timeout) happened.
        verify(bookingRepository, never()).acquireAdvisoryLockWithTimeout(any());
        verify(bookingRepository, never()).acquireAdvisoryLock(any());
    }

    @Test
    @DisplayName("guest single serviceId — an ACTIVE assignment whose service DEFINITION was deactivated is refused with this path's uniform 404, nothing locked or saved")
    void should_throw404_when_singleServiceDefinitionDeactivatedButAssignmentActive() {
        OffsetDateTime startsAt = OffsetDateTime.parse("2026-06-10T12:00:00+03:00");
        MasterServiceAssignment retired = masterService();
        retired.getServiceDefinition().setActive(false);
        when(guestTokenProvider.validateClaims(anyString())).thenReturn(GUEST_CLAIMS);
        when(masterRepository.findByBookingSlugWithUser(SLUG)).thenReturn(Optional.of(master()));
        when(masterServiceRepository.findByMasterIdAndIdWithGraph(masterId, serviceId))
                .thenReturn(Optional.of(retired));

        assertThatThrownBy(() -> service.createGuestBooking(
                "Bearer t", SLUG, new GuestBookingRequest(serviceId, null, startsAt, "Олена", "Коваль", true, "2026-10-20")))
                .isInstanceOf(NotFoundException.class)
                .as("same message as an unknown/foreign/inactive assignment on this path — no oracle")
                .hasMessage("Service not available for this master");

        verify(bookingRepository, never()).acquireAdvisoryLockWithTimeout(any());
        verify(bookingRepository, never()).saveAll(any());
        verifyNoInteractions(smsService);
    }

    @Test
    @DisplayName("guest visit — an ACTIVE assignment whose service DEFINITION was deactivated is refused with the uniform 404, nothing locked or saved")
    void should_throw404_when_visitItemDefinitionDeactivatedButAssignmentActive() {
        OffsetDateTime startsAt = OffsetDateTime.parse("2026-06-10T12:00:00+03:00");
        UUID secondServiceId = UUID.randomUUID();
        MasterServiceAssignment retired = masterService(secondServiceId, "Педикюр");
        retired.getServiceDefinition().setActive(false);
        when(guestTokenProvider.validateClaims(anyString())).thenReturn(GUEST_CLAIMS);
        when(masterRepository.findByBookingSlugWithUser(SLUG)).thenReturn(Optional.of(master()));
        when(masterServiceRepository.findByMasterIdAndIdInWithGraph(masterId, Set.of(serviceId, secondServiceId)))
                .thenReturn(List.of(masterService(), retired));

        assertThatThrownBy(() -> service.createGuestBooking("Bearer guest.jwt.token", SLUG,
                new GuestBookingRequest(null, List.of(serviceId, secondServiceId), startsAt, "Олена", "Коваль",
                        true, "2026-10-20", null)))
                .isInstanceOf(NotFoundException.class)
                .as("a retired copy must be indistinguishable from an unknown service")
                .hasMessage("Master service not found");

        verify(bookingRepository, never()).acquireAdvisoryLockWithTimeout(any());
        verify(bookingRepository, never()).saveAll(any());
    }

    @Test
    @DisplayName("phase 398 — a blocked verified phone: the guard gets the TARGET master + token phone, and the "
            + "refusal stops before any service lookup, lock or SMS")
    void should_reject409BeforeLock_when_guestPhoneBlocked() {
        OffsetDateTime startsAt = OffsetDateTime.parse("2026-06-10T12:00:00+03:00");
        when(guestTokenProvider.validateClaims(anyString())).thenReturn(GUEST_CLAIMS);
        com.beautica.master.entity.Master target = master();
        when(masterRepository.findByBookingSlugWithUser(SLUG)).thenReturn(Optional.of(target));
        org.mockito.Mockito.doThrow(com.beautica.common.exception.BookingUnavailableException.forMaster())
                .when(bookingBlockGuard).requireGuestMayBook(target, GUEST_PHONE);

        assertThatThrownBy(() -> service.createGuestBooking(
                "Bearer t", SLUG, new GuestBookingRequest(serviceId, null, startsAt, "Олена", "Коваль", true, "2026-10-20")))
                .isInstanceOf(com.beautica.common.exception.BookingUnavailableException.class);

        verifyNoInteractions(masterServiceRepository, smsService);
        verify(bookingRepository, never()).acquireAdvisoryLockWithTimeout(any());
    }

    // ── REGRESSION PINS (Phase 13.3): startsAt lead-time + max-window parity ──
    // The authenticated BookingService.validateStartsAt enforces MIN_MINUTES_AHEAD (15 min) and
    // the booking horizon (730 d). The guest path once relied ONLY on the DTO's @Future, so a guest could
    // book 1 minute from now or 5 years out; these two tests were written RED against that gap.
    //
    // The fix landed in 3afa360 (2026-07-01) — GuestBookingService#createGuestBooking now calls
    // BookingStartsAtValidator.validate(req.startsAt(), kyivClock), the very same guard the
    // authenticated path uses — so both have been GREEN since. They are ordinary regression pins now:
    // deleting that validate() call turns them red again, which is exactly their job. (The stale
    // "EXPECTED-RED until the fix lands" markers they carried until 2026-08-11 claimed the opposite and
    // invited a reader to dismiss a real failure as expected.)
    //
    // NOT made redundant by the create-path schedule-fit gate added the same day: that gate answers
    // "does the master work then", returns 409, and is only reached for a start these 400s let through.

    @Test
    @DisplayName("guest create — 400 when startsAt is below the 15-min lead time (parity with the "
            + "authenticated path's BookingStartsAtValidator)")
    void should_reject_when_guestStartsAtBelowLeadTime() {
        // clock is fixed at 2026-06-01T10:00:00Z; +5 min is in the future (passes @Future)
        // but below the 15-min lead time the authenticated path enforces.
        OffsetDateTime tooSoon = OffsetDateTime.parse("2026-06-01T10:05:00Z");
        // lenient: the fix may validate startsAt before OR after the master/service lookup;
        // either ordering is acceptable, so these stubs must not be required.
        lenient().when(guestTokenProvider.validateClaims(anyString())).thenReturn(GUEST_CLAIMS);
        lenient().when(masterRepository.findByBookingSlugWithUser(SLUG)).thenReturn(Optional.of(master()));
        lenient().when(masterServiceRepository.findByMasterIdAndIdWithGraph(masterId, serviceId))
                .thenReturn(Optional.of(masterService()));

        assertThatThrownBy(() -> service.createGuestBooking(
                "Bearer t", SLUG, new GuestBookingRequest(serviceId, null, tooSoon, "Олена", "Коваль", true, "2026-10-20")))
                .as("guest startsAt below the 15-min lead time must be a 400 (parity with "
                        + "BookingService.validateStartsAt)")
                .isInstanceOf(BusinessException.class)
                .extracting("status").isEqualTo(org.springframework.http.HttpStatus.BAD_REQUEST);

        verify(bookingRepository, never()).saveAll(any());
        verifyNoInteractions(smsService);
    }

    @Test
    @DisplayName("guest create — 400 when startsAt is beyond the 730-day booking horizon (parity "
            + "with the authenticated path's BookingStartsAtValidator)")
    void should_reject_when_guestStartsAtBeyondAvailabilityWindow() {
        // clock is fixed at 2026-06-01; +400 days is well beyond both the authenticated
        // 730-day horizon (app.booking.max-days-ahead) every path now shares.
        OffsetDateTime tooFar = OffsetDateTime.parse("2026-06-01T10:00:00Z").plusDays(800);
        // lenient: the fix may validate startsAt before OR after the master/service lookup.
        lenient().when(guestTokenProvider.validateClaims(anyString())).thenReturn(GUEST_CLAIMS);
        lenient().when(masterRepository.findByBookingSlugWithUser(SLUG)).thenReturn(Optional.of(master()));
        lenient().when(masterServiceRepository.findByMasterIdAndIdWithGraph(masterId, serviceId))
                .thenReturn(Optional.of(masterService()));

        assertThatThrownBy(() -> service.createGuestBooking(
                "Bearer t", SLUG, new GuestBookingRequest(serviceId, null, tooFar, "Олена", "Коваль", true, "2026-10-20")))
                .as("guest startsAt beyond the availability window must be a 400 (parity with "
                        + "BookingService.validateStartsAt / availabilityMaxDays)")
                .isInstanceOf(BusinessException.class)
                .extracting("status").isEqualTo(org.springframework.http.HttpStatus.BAD_REQUEST);

        verify(bookingRepository, never()).saveAll(any());
        verifyNoInteractions(smsService);
    }

    @Test
    @DisplayName("should propagate JwtException (→401) when the guest token is expired/invalid")
    void should_throwJwt_when_tokenExpired() {
        when(guestTokenProvider.validateClaims(anyString()))
                .thenThrow(new io.jsonwebtoken.ExpiredJwtException(null, null, "expired"));

        assertThatThrownBy(() -> service.createGuestBooking(
                "Bearer expired", SLUG,
                new GuestBookingRequest(serviceId, null, OffsetDateTime.parse("2026-06-10T12:00:00+03:00"), "A", "B", true, "2026-10-20")))
                .isInstanceOf(JwtException.class);

        verifyNoInteractions(masterRepository, masterServiceRepository, bookingRepository);
    }

    @Test
    @DisplayName("should reject a missing Authorization header as a JwtException (→401)")
    void should_throwJwt_when_noAuthHeader() {
        assertThatThrownBy(() -> service.createGuestBooking(
                null, SLUG,
                new GuestBookingRequest(serviceId, null, OffsetDateTime.parse("2026-06-10T12:00:00+03:00"), "A", "B", true, "2026-10-20")))
                .isInstanceOf(JwtException.class);

        verifyNoInteractions(guestTokenProvider, masterRepository, bookingRepository);
    }

    // ── multi-service visit (BE-7) — ONE SMS naming the whole visit ───────────

    @Test
    @DisplayName("phase 435: ONE guest confirmation SMS for a multi-service visit, naming no service at all")
    void should_sendOneSmsWithoutServiceNames_when_guestBooksMultipleServices() {
        OffsetDateTime startsAt = OffsetDateTime.parse("2026-06-10T12:00:00+03:00");
        UUID secondServiceId = UUID.randomUUID();
        UUID thirdServiceId = UUID.randomUUID();
        when(guestTokenProvider.validateClaims(anyString())).thenReturn(GUEST_CLAIMS);
        when(masterRepository.findByBookingSlugWithUser(SLUG)).thenReturn(Optional.of(master()));
        // The visit path resolves the whole chain through VisitPlanner, which batch-loads the
        // DISTINCT id set in ONE round-trip (perf LOW, 2026-08-22) rather than one SELECT per id.
        // Stubbing the exact set — not any() — is what keeps this stub falsifying a planner that
        // silently narrowed or widened the id set it asks for.
        when(masterServiceRepository.findByMasterIdAndIdInWithGraph(
                masterId, Set.of(serviceId, secondServiceId, thirdServiceId)))
                .thenReturn(List.of(
                        masterService(),
                        masterService(secondServiceId, "Педикюр"),
                        masterService(thirdServiceId, "Брови")));
        when(bookingRepository.acquireAdvisoryLockWithTimeout(masterId)).thenReturn(1);
        when(bookingRepository.findPostLockBookabilityAndOverlap(eq(masterId), any(), any()))
                .thenReturn(Optional.of(new TestPostLockSlotCheck(true, false)));
        when(bookingRepository.saveAll(any())).thenAnswer(GuestBookingServiceTest::persistedWithIds);
        stubVisitSlotAvailable(startsAt, List.of(serviceId, secondServiceId, thirdServiceId));

        GuestBookingResponse response = service.createGuestBooking(
                "Bearer guest.jwt.token", SLUG,
                new GuestBookingRequest(null, List.of(serviceId, secondServiceId, thirdServiceId), startsAt, "Олена", "Коваль", true, "2026-10-20"));

        ArgumentCaptor<String> textCaptor = ArgumentCaptor.forClass(String.class);
        verify(smsService).send(eq(GUEST_PHONE), textCaptor.capture());
        assertThat(textCaptor.getValue())
                .as("phase 435 copy: date/time, master and cancel link — no service name, no «та ще» phrase")
                .isEqualTo("Beautica: Ваш запис підтверджено!\n\n"
                        + "10.06.2026 о 12:00\n"
                        + "Майстер Марія Левченко.\n"
                        + "Скасувати: " + response.cancelUrl())
                .doesNotContain("Манікюр")
                .doesNotContain("та ще");
        // Exactly ONE SMS and ONE outbox row for the whole visit — cardinality is unchanged.
        verify(smsService).send(anyString(), anyString());
        verify(outboxService).enqueueNewBooking(any());
    }

    // ── phase 385: «Коментар для майстра» ─────────────────────────────────────────────────────

    private GuestBookingRequest withComment(String comment) {
        OffsetDateTime startsAt = OffsetDateTime.parse("2026-06-10T12:00:00+03:00");
        return new GuestBookingRequest(serviceId, null, startsAt, "Олена", "Коваль", true, "2026-10-20", comment);
    }

    private Booking createSingleAndCapture(GuestBookingRequest request) {
        stubHappyPath(request.startsAt());
        when(bookingRepository.saveAll(any())).thenAnswer(GuestBookingServiceTest::persistedWithIds);
        service.createGuestBooking("Bearer guest.jwt.token", SLUG, request);
        ArgumentCaptor<List<Booking>> savedCaptor = ArgumentCaptor.forClass(List.class);
        verify(bookingRepository).saveAll(savedCaptor.capture());
        return savedCaptor.getValue().get(0);
    }

    @Test
    @DisplayName("should_persistClientComment_when_provided")
    void should_persistClientComment_when_provided() {
        Booking saved = createSingleAndCapture(withComment("Буду з дитиною"));

        assertThat(saved.getClientComment()).isEqualTo("Буду з дитиною");
    }

    @Test
    @DisplayName("should_storeNull_when_commentBlank")
    void should_storeNull_when_commentBlank() {
        assertThat(createSingleAndCapture(withComment("   \n\t ")).getClientComment()).isNull();
    }

    @Test
    @DisplayName("should_normaliseLikeTheAppPath_when_commentHasInvisibleCharacters")
    void should_normaliseLikeTheAppPath_when_commentHasInvisibleCharacters() {
        Booking saved = createSingleAndCapture(withComment("  Буду\u200B з дитиною  "));

        assertThat(saved.getClientComment()).isEqualTo(BookingComments.normalize("  Буду\u200B з дитиною  "))
                .doesNotContain("\u200B");
    }

    @Test
    @DisplayName("should_storeNull_when_commentOmitted_byteIdenticalToToday")
    void should_storeNull_when_commentOmitted_byteIdenticalToToday() {
        assertThat(createSingleAndCapture(withComment(null)).getClientComment()).isNull();
    }

    @Test
    @DisplayName("multi-service visit: the note lands on the appointment HEADER (where the app path puts it), not on the children")
    void should_storeNoteOnHeaderOnly_when_visitBooked() {
        OffsetDateTime startsAt = OffsetDateTime.parse("2026-06-10T12:00:00+03:00");
        UUID secondServiceId = UUID.randomUUID();
        when(guestTokenProvider.validateClaims(anyString())).thenReturn(GUEST_CLAIMS);
        when(masterRepository.findByBookingSlugWithUser(SLUG)).thenReturn(Optional.of(master()));
        when(masterServiceRepository.findByMasterIdAndIdInWithGraph(masterId, Set.of(serviceId, secondServiceId)))
                .thenReturn(List.of(masterService(), masterService(secondServiceId, "Педикюр")));
        when(bookingRepository.acquireAdvisoryLockWithTimeout(masterId)).thenReturn(1);
        when(bookingRepository.findPostLockBookabilityAndOverlap(eq(masterId), any(), any()))
                .thenReturn(Optional.of(new TestPostLockSlotCheck(true, false)));
        when(bookingRepository.saveAll(any())).thenAnswer(GuestBookingServiceTest::persistedWithIds);
        stubVisitSlotAvailable(startsAt, List.of(serviceId, secondServiceId));

        service.createGuestBooking("Bearer guest.jwt.token", SLUG,
                new GuestBookingRequest(null, List.of(serviceId, secondServiceId), startsAt, "Олена", "Коваль",
                        true, "2026-10-20", "Буду з дитиною"));

        ArgumentCaptor<List<Booking>> savedCaptor = ArgumentCaptor.forClass(List.class);
        verify(bookingRepository).saveAll(savedCaptor.capture());
        List<Booking> children = savedCaptor.getValue();
        assertThat(children.get(0).getAppointment().getClientComment()).isEqualTo("Буду з дитиною");
        assertThat(children).allSatisfy(child -> assertThat(child.getClientComment()).isNull());
    }

    @Test
    @DisplayName("phase 435: a visit seals the HEADER token (the one in the guest's link); child tokens stay hash-only")
    void should_sealHeaderTokenOnly_when_visitBooked() {
        // Arrange
        OffsetDateTime startsAt = OffsetDateTime.parse("2026-06-10T12:00:00+03:00");
        UUID secondServiceId = UUID.randomUUID();
        when(guestTokenProvider.validateClaims(anyString())).thenReturn(GUEST_CLAIMS);
        when(masterRepository.findByBookingSlugWithUser(SLUG)).thenReturn(Optional.of(master()));
        when(masterServiceRepository.findByMasterIdAndIdInWithGraph(masterId, Set.of(serviceId, secondServiceId)))
                .thenReturn(List.of(masterService(), masterService(secondServiceId, "Педикюр")));
        when(bookingRepository.acquireAdvisoryLockWithTimeout(masterId)).thenReturn(1);
        when(bookingRepository.findPostLockBookabilityAndOverlap(eq(masterId), any(), any()))
                .thenReturn(Optional.of(new TestPostLockSlotCheck(true, false)));
        when(bookingRepository.saveAll(any())).thenAnswer(GuestBookingServiceTest::persistedWithIds);
        stubVisitSlotAvailable(startsAt, List.of(serviceId, secondServiceId));

        // Act
        GuestBookingResponse response = service.createGuestBooking("Bearer guest.jwt.token", SLUG,
                new GuestBookingRequest(null, List.of(serviceId, secondServiceId), startsAt, "Олена", "Коваль",
                        true, "2026-10-20", null));

        // Assert
        ArgumentCaptor<List<Booking>> savedCaptor = ArgumentCaptor.forClass(List.class);
        verify(bookingRepository).saveAll(savedCaptor.capture());
        List<Booking> children = savedCaptor.getValue();
        GuestCancelToken linkToken = GuestCancelToken.valueOf(response.cancelUrl().substring((FRONTEND + "/c/").length()));
        assertThat(GuestCancelTokenCipherFixtures.testCipher()
                .open(children.get(0).getAppointment().getCancelTokenSealed(),
                        com.beautica.booking.crypto.GuestCancelTokenCipher.Row.appointment(
                                children.get(0).getAppointment().getId()))).isEqualTo(linkToken);
        assertThat(children).allSatisfy(child -> assertThat(child.getCancelTokenSealed()).isNull());
    }

    @Test
    @DisplayName("the request's toString never prints the note or the guest identity")
    void should_notPrintNoteOrIdentity_when_requestToString() {
        String text = withComment("секретна примітка").toString();

        assertThat(text).doesNotContain("секретна примітка").doesNotContain("Олена").doesNotContain("Коваль");
    }

    @Test
    @DisplayName("should stamp the visit header and every child with ONE identical consent (phase 381)")
    void should_persistIdenticalConsentOnHeaderAndChildren_when_visitBooked() {
        OffsetDateTime startsAt = OffsetDateTime.parse("2026-06-10T12:00:00+03:00");
        UUID secondServiceId = UUID.randomUUID();
        when(guestTokenProvider.validateClaims(anyString())).thenReturn(GUEST_CLAIMS);
        when(masterRepository.findByBookingSlugWithUser(SLUG)).thenReturn(Optional.of(master()));
        when(masterServiceRepository.findByMasterIdAndIdInWithGraph(masterId, Set.of(serviceId, secondServiceId)))
                .thenReturn(List.of(masterService(), masterService(secondServiceId, "Педикюр")));
        when(bookingRepository.acquireAdvisoryLockWithTimeout(masterId)).thenReturn(1);
        when(bookingRepository.findPostLockBookabilityAndOverlap(eq(masterId), any(), any()))
                .thenReturn(Optional.of(new TestPostLockSlotCheck(true, false)));
        when(bookingRepository.saveAll(any())).thenAnswer(GuestBookingServiceTest::persistedWithIds);
        stubVisitSlotAvailable(startsAt, List.of(serviceId, secondServiceId));

        service.createGuestBooking("Bearer guest.jwt.token", SLUG,
                new GuestBookingRequest(null, List.of(serviceId, secondServiceId), startsAt, "Олена", "Коваль",
                        true, "2026-10-20"));

        ArgumentCaptor<List<Booking>> savedCaptor = ArgumentCaptor.forClass(List.class);
        verify(bookingRepository).saveAll(savedCaptor.capture());
        List<Booking> children = savedCaptor.getValue();
        java.time.Instant expected = java.time.Instant.parse("2026-06-01T10:00:00Z");
        assertThat(children).hasSize(2).allSatisfy(child -> {
            assertThat(child.getGuestPrivacyAcceptedAt()).isEqualTo(expected);
            assertThat(child.getGuestPrivacyPolicyVersion()).isEqualTo("2026-10-20");
        });
        var header = children.get(0).getAppointment();
        assertThat(header.getGuestPrivacyAcceptedAt()).isEqualTo(expected);
        assertThat(header.getGuestPrivacyPolicyVersion()).isEqualTo("2026-10-20");
    }

    @Test
    @DisplayName("phase 435: a one-item masterServiceIds visit renders the exact new confirmation copy")
    void should_renderExactConfirmation_when_guestVisitCarriesASingleService() {
        OffsetDateTime startsAt = OffsetDateTime.parse("2026-06-10T12:00:00+03:00");
        when(guestTokenProvider.validateClaims(anyString())).thenReturn(GUEST_CLAIMS);
        when(masterRepository.findByBookingSlugWithUser(SLUG)).thenReturn(Optional.of(master()));
        // Single-element masterServiceIds still goes through the planner's BATCH finder — N = 1 is
        // not special-cased there either.
        when(masterServiceRepository.findByMasterIdAndIdInWithGraph(masterId, Set.of(serviceId)))
                .thenReturn(List.of(masterService()));
        when(bookingRepository.acquireAdvisoryLockWithTimeout(masterId)).thenReturn(1);
        when(bookingRepository.findPostLockBookabilityAndOverlap(eq(masterId), any(), any()))
                .thenReturn(Optional.of(new TestPostLockSlotCheck(true, false)));
        when(bookingRepository.saveAll(any())).thenAnswer(GuestBookingServiceTest::persistedWithIds);
        stubVisitSlotAvailable(startsAt, List.of(serviceId));

        GuestBookingResponse response = service.createGuestBooking(
                "Bearer guest.jwt.token", SLUG,
                new GuestBookingRequest(null, List.of(serviceId), startsAt, "Олена", "Коваль", true, "2026-10-20"));

        ArgumentCaptor<String> textCaptor = ArgumentCaptor.forClass(String.class);
        verify(smsService).send(eq(GUEST_PHONE), textCaptor.capture());
        // CHAR-EXACT on purpose: this is the dominant production shape (user copy 2026-11-04).
        assertThat(textCaptor.getValue())
                .as("a one-item visit must render the confirmation SMS byte for byte")
                .isEqualTo("Beautica: Ваш запис підтверджено!\n\n"
                        + "10.06.2026 о 12:00\n"
                        + "Майстер Марія Левченко.\n"
                        + "Скасувати: " + response.cancelUrl());
    }

    @Test
    @DisplayName("phase 435: a SALON booking renders the salon variant — salon name and the performing master")
    void should_renderSalonVariant_when_masterBelongsToASalon() {
        // Arrange
        OffsetDateTime startsAt = OffsetDateTime.parse("2026-06-10T12:00:00+03:00");
        User user = new User("m@beautica.test", "x", com.beautica.auth.Role.SALON_MASTER,
                "Марія", "Левченко", null);
        Master salonMaster = Master.builder().id(masterId).user(user).isActive(true)
                .salon(com.beautica.salon.entity.Salon.builder()
                        .id(UUID.randomUUID()).name("Beauty\nRoom").isActive(true).build())
                .build();
        when(guestTokenProvider.validateClaims(anyString())).thenReturn(GUEST_CLAIMS);
        when(masterRepository.findByBookingSlugWithUser(SLUG)).thenReturn(Optional.of(salonMaster));
        when(masterServiceRepository.findByMasterIdAndIdInWithGraph(masterId, Set.of(serviceId)))
                .thenReturn(List.of(masterService()));
        when(bookingRepository.acquireAdvisoryLockWithTimeout(masterId)).thenReturn(1);
        when(bookingRepository.findPostLockBookabilityAndOverlap(eq(masterId), any(), any()))
                .thenReturn(Optional.of(new TestPostLockSlotCheck(true, false)));
        when(bookingRepository.saveAll(any())).thenAnswer(GuestBookingServiceTest::persistedWithIds);
        stubVisitSlotAvailable(startsAt, List.of(serviceId));

        // Act
        GuestBookingResponse response = service.createGuestBooking(
                "Bearer guest.jwt.token", SLUG,
                new GuestBookingRequest(null, List.of(serviceId), startsAt, "Олена", "Коваль", true, "2026-10-20"));

        // Assert — the salon name arrives with a line break (provider text) and is flattened to one line
        ArgumentCaptor<String> textCaptor = ArgumentCaptor.forClass(String.class);
        verify(smsService).send(eq(GUEST_PHONE), textCaptor.capture());
        assertThat(textCaptor.getValue()).isEqualTo("Beautica: Ваш запис підтверджено!\n\n"
                + "10.06.2026 о 12:00\n"
                + "Салон Beauty Room, майстер Марія Левченко.\n"
                + "Скасувати: " + response.cancelUrl());
    }

    @Test
    @DisplayName("phase 435 follow-up: the salon address and location note follow the master line, brackets around the note")
    void should_renderSalonAddressWithNote_when_salonHasThem() {
        // Arrange
        OffsetDateTime startsAt = OffsetDateTime.parse("2026-06-10T12:00:00+03:00");
        User user = new User("m@beautica.test", "x", com.beautica.auth.Role.SALON_MASTER,
                "Марія", "Левченко", null);
        com.beautica.salon.entity.Salon salon = com.beautica.salon.entity.Salon.builder()
                .id(UUID.randomUUID()).name("Beauty Room").isActive(true)
                .street("Хрещатик").buildingNo("10").locationNote("вхід з двору").build();
        Master salonMaster = Master.builder().id(masterId).user(user).isActive(true).salon(salon).build();
        when(guestTokenProvider.validateClaims(anyString())).thenReturn(GUEST_CLAIMS);
        when(masterRepository.findByBookingSlugWithUser(SLUG)).thenReturn(Optional.of(salonMaster));
        when(masterServiceRepository.findByMasterIdAndIdInWithGraph(masterId, Set.of(serviceId)))
                .thenReturn(List.of(masterService()));
        when(bookingRepository.acquireAdvisoryLockWithTimeout(masterId)).thenReturn(1);
        when(bookingRepository.findPostLockBookabilityAndOverlap(eq(masterId), any(), any()))
                .thenReturn(Optional.of(new TestPostLockSlotCheck(true, false)));
        when(bookingRepository.saveAll(any())).thenAnswer(GuestBookingServiceTest::persistedWithIds);
        stubVisitSlotAvailable(startsAt, List.of(serviceId));

        // Act
        GuestBookingResponse response = service.createGuestBooking(
                "Bearer guest.jwt.token", SLUG,
                new GuestBookingRequest(null, List.of(serviceId), startsAt, "Олена", "Коваль", true, "2026-10-20"));

        // Assert
        ArgumentCaptor<String> textCaptor = ArgumentCaptor.forClass(String.class);
        verify(smsService).send(eq(GUEST_PHONE), textCaptor.capture());
        assertThat(textCaptor.getValue()).isEqualTo("Beautica: Ваш запис підтверджено!\n\n"
                + "10.06.2026 о 12:00\n"
                + "Салон Beauty Room, майстер Марія Левченко.\n"
                + "Адреса: Хрещатик 10 (вхід з двору)\n"
                + "Скасувати: " + response.cancelUrl());
        assertThat(response.cancelUrl()).matches("https://app\\.beautica\\.test/c/[0-9A-Za-z]{16}");
    }

    @Test
    @DisplayName("audit-fix cycle 2: a URL-like master name is dropped — independent copy loses «Майстер», salon copy reads «Салон X.»")
    void should_omitMasterName_when_masterNameIsUrlLike() {
        // Arrange
        OffsetDateTime startsAt = OffsetDateTime.parse("2026-06-10T12:00:00+03:00");
        User user = new User("m@beautica.test", "x", com.beautica.auth.Role.SALON_MASTER,
                "bit.ly/sale", "Знижки", null);
        Master salonMaster = Master.builder().id(masterId).user(user).isActive(true)
                .salon(com.beautica.salon.entity.Salon.builder()
                        .id(UUID.randomUUID()).name("Beauty Room").isActive(true).build())
                .build();
        when(guestTokenProvider.validateClaims(anyString())).thenReturn(GUEST_CLAIMS);
        when(masterRepository.findByBookingSlugWithUser(SLUG)).thenReturn(Optional.of(salonMaster));
        when(masterServiceRepository.findByMasterIdAndIdInWithGraph(masterId, Set.of(serviceId)))
                .thenReturn(List.of(masterService()));
        when(bookingRepository.acquireAdvisoryLockWithTimeout(masterId)).thenReturn(1);
        when(bookingRepository.findPostLockBookabilityAndOverlap(eq(masterId), any(), any()))
                .thenReturn(Optional.of(new TestPostLockSlotCheck(true, false)));
        when(bookingRepository.saveAll(any())).thenAnswer(GuestBookingServiceTest::persistedWithIds);
        stubVisitSlotAvailable(startsAt, List.of(serviceId));

        // Act
        GuestBookingResponse response = service.createGuestBooking(
                "Bearer guest.jwt.token", SLUG,
                new GuestBookingRequest(null, List.of(serviceId), startsAt, "Олена", "Коваль", true, "2026-10-20"));

        // Assert
        ArgumentCaptor<String> textCaptor = ArgumentCaptor.forClass(String.class);
        verify(smsService).send(eq(GUEST_PHONE), textCaptor.capture());
        assertThat(textCaptor.getValue()).isEqualTo("Beautica: Ваш запис підтверджено!\n\n"
                + "10.06.2026 о 12:00\n"
                + "Салон Beauty Room.\n"
                + "Скасувати: " + response.cancelUrl());
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    private void stubHappyPath(OffsetDateTime startsAt) {
        when(guestTokenProvider.validateClaims(anyString())).thenReturn(GUEST_CLAIMS);
        when(masterRepository.findByBookingSlugWithUser(SLUG)).thenReturn(Optional.of(master()));
        when(masterServiceRepository.findByMasterIdAndIdWithGraph(masterId, serviceId))
                .thenReturn(Optional.of(masterService()));
        when(bookingRepository.acquireAdvisoryLockWithTimeout(masterId)).thenReturn(1);
        when(bookingRepository.findPostLockBookabilityAndOverlap(eq(masterId), any(), any()))
                .thenReturn(Optional.of(new TestPostLockSlotCheck(true, false)));
        stubSlotAvailable(startsAt);
    }

    /**
     * Stubs the create-path schedule-fit oracle (2026-08-11) for the LEGACY single-service guest path,
     * so {@code startsAt} resolves to a slot the master actually works.
     *
     * <p>Required by every guest test that expects the booking to be PERSISTED: the guest/LINK create
     * path now asserts schedule fit exactly as the authenticated path does, and an unstubbed mock
     * answers with an empty slot list — i.e. "the master does not work then" — which is a 409.
     */
    private void stubSlotAvailable(OffsetDateTime startsAt) {
        when(slotCalculationService.getAvailableSlots(eq(masterId), any(java.time.LocalDate.class), eq(serviceId),
                nullable(MasterServiceAssignment.class)))
                .thenReturn(List.of(new com.beautica.booking.dto.AvailableSlotResponse(
                        startsAt.toZonedDateTime(), startsAt.plusMinutes(60).toZonedDateTime())));
    }

    /** {@link #stubSlotAvailable} for the multi-service VISIT path — the BE-2 ordered-list overload. */
    private void stubVisitSlotAvailable(OffsetDateTime startsAt, List<UUID> serviceIds) {
        when(slotCalculationService.getAvailableSlots(eq(masterId), any(java.time.LocalDate.class), eq(serviceIds),
                anyList()))
                .thenReturn(List.of(new com.beautica.booking.dto.AvailableSlotResponse(
                        startsAt.toZonedDateTime(), startsAt.plusMinutes(60).toZonedDateTime())));
    }

    private Master master() {
        User user = new User("m@beautica.test", "x", com.beautica.auth.Role.SALON_MASTER,
                "Марія", "Левченко", null);
        return Master.builder().id(masterId).user(user).isActive(true).build();
    }

    @Test
    @DisplayName("phase 435: a provider-chosen service name (even one holding a placeholder) never reaches the "
            + "guest SMS and cannot duplicate the cancel link")
    void should_notExpandAPlaceholderInsideAServiceName_when_theConfirmationSmsIsBuilt() {
        // The service name is provider-controlled free text. Chained String.replace substituted
        // {serviceName} BEFORE {date}/{time}/{cancelUrl}, so each later replace re-scanned the name
        // it had just written in — a service called "Манікюр {cancelUrl}" got the guest's one-time
        // cancellation link expanded a second time, in a position the provider chose, inside a
        // message the guest reads as platform copy.
        OffsetDateTime startsAt = OffsetDateTime.parse("2026-06-10T12:00:00+03:00");
        when(guestTokenProvider.validateClaims(anyString())).thenReturn(GUEST_CLAIMS);
        when(masterRepository.findByBookingSlugWithUser(SLUG)).thenReturn(Optional.of(master()));
        when(masterServiceRepository.findByMasterIdAndIdWithGraph(masterId, serviceId))
                .thenReturn(Optional.of(masterService(serviceId, "Манікюр {cancelUrl} {date}")));
        when(bookingRepository.acquireAdvisoryLockWithTimeout(masterId)).thenReturn(1);
        when(bookingRepository.findPostLockBookabilityAndOverlap(eq(masterId), any(), any()))
                .thenReturn(Optional.of(new TestPostLockSlotCheck(true, false)));
        when(bookingRepository.saveAll(any())).thenAnswer(GuestBookingServiceTest::persistedWithIds);
        stubSlotAvailable(startsAt);

        GuestBookingResponse response = service.createGuestBooking(
                "Bearer guest.jwt.token", SLUG,
                new GuestBookingRequest(serviceId, null, startsAt, "Олена", "Коваль", true, "2026-10-20"));

        ArgumentCaptor<String> textCaptor = ArgumentCaptor.forClass(String.class);
        verify(smsService).send(eq(GUEST_PHONE), textCaptor.capture());
        String sms = textCaptor.getValue();
        assertThat(sms)
                .as("phase 435: the service name is not part of the copy at all")
                .doesNotContain("Манікюр");
        assertThat(countOccurrences(sms, response.cancelUrl()))
                .as("the cancel link appears exactly once, where the TEMPLATE puts it")
                .isEqualTo(1);
    }

    private static int countOccurrences(String haystack, String needle) {
        int count = 0;
        for (int i = haystack.indexOf(needle); i >= 0; i = haystack.indexOf(needle, i + needle.length())) {
            count++;
        }
        return count;
    }

    private MasterServiceAssignment masterService() {
        return masterService(serviceId, "Манікюр");
    }

    private MasterServiceAssignment masterService(UUID id, String name) {
        ServiceDefinition def = ServiceDefinition.builder()
                .name(name)
                .baseDurationMinutes(60)
                .bufferMinutesAfter(0)
                .basePrice(new BigDecimal("350.00"))
                .isActive(true)
                .build();
        return MasterServiceAssignment.builder()
                .id(id)
                .master(master())
                .serviceDefinition(def)
                .isActive(true)
                .build();
    }

    // ── Phase 387: public bookable-days ──────────────────────────────────────────────────────

    private static final java.time.LocalDate TODAY = java.time.LocalDate.of(2026, 6, 1);

    @Test
    @DisplayName("bookableDays — one serviceId routes to the CACHED single-service day-gate with the slug's master")
    void should_delegateToCachedSingleServiceDayGate_when_oneServiceId() {
        var days = List.of(new com.beautica.master.dto.MasterWorkingDayResponse(TODAY.plusDays(1), true));
        when(masterRepository.findBookableIdByBookingSlug(SLUG)).thenReturn(Optional.of(masterId));
        when(slotCalculationService.getBookableWorkingDays(masterId, TODAY, TODAY.plusDays(6), serviceId))
                .thenReturn(days);

        var result = service.bookableDays(SLUG, TODAY, TODAY.plusDays(6), List.of(serviceId));

        assertThat(result).isSameAs(days);
        // Phase 379 D2 — a live slug never probes the tombstones.
        verifyNoInteractions(retiredBookingSlugGuard);
        verify(slotCalculationService, never()).getBookableWorkingDays(any(), any(), any(), anyList());
    }

    @Test
    @DisplayName("bookableDays — several serviceIds route to the multi-service (summed-duration) day-gate in order")
    void should_delegateToMultiServiceDayGate_when_severalServiceIds() {
        UUID second = UUID.randomUUID();
        var days = List.of(new com.beautica.master.dto.MasterWorkingDayResponse(TODAY, false));
        when(masterRepository.findBookableIdByBookingSlug(SLUG)).thenReturn(Optional.of(masterId));
        when(slotCalculationService.getBookableWorkingDays(masterId, TODAY, TODAY, List.of(serviceId, second)))
                .thenReturn(days);

        var result = service.bookableDays(SLUG, TODAY, TODAY, List.of(serviceId, second));

        assertThat(result).isSameAs(days);
        verify(slotCalculationService, never()).getBookableWorkingDays(any(), any(), any(), any(UUID.class));
    }

    @Test
    @DisplayName("bookableDays — from in the past, to past the guest window, or from > to → 400 before any DB read")
    void should_throw400BeforeLookup_when_rangeOutsideGuestWindowOrInverted() {
        var maxDay = TODAY.plusDays(new BookingSmsProperties().getMaxDaysAhead());

        assertThatThrownBy(() -> service.bookableDays(SLUG, TODAY.minusDays(1), TODAY, List.of(serviceId)))
                .isInstanceOf(BusinessException.class).hasMessage("date is in the past");
        assertThatThrownBy(() -> service.bookableDays(SLUG, TODAY, maxDay.plusDays(1), List.of(serviceId)))
                .isInstanceOf(BusinessException.class).hasMessage("date too far ahead");
        assertThatThrownBy(() -> service.bookableDays(SLUG, TODAY.plusDays(3), TODAY.plusDays(2), List.of(serviceId)))
                .isInstanceOf(BusinessException.class).hasMessage("from must not be after to");
        verifyNoInteractions(masterRepository, slotCalculationService);
    }

    @Test
    @DisplayName("bookableDays — the last day of the guest window is accepted (boundary is inclusive)")
    void should_accept_when_toIsLastDayOfGuestWindow() {
        var maxDay = TODAY.plusDays(new BookingSmsProperties().getMaxDaysAhead());
        when(masterRepository.findBookableIdByBookingSlug(SLUG)).thenReturn(Optional.of(masterId));
        when(slotCalculationService.getBookableWorkingDays(masterId, maxDay, maxDay, serviceId)).thenReturn(List.of());

        var result = service.bookableDays(SLUG, maxDay, maxDay, List.of(serviceId));

        assertThat(result).isEmpty();
    }

    @Test
    @DisplayName("bookableDays — the 2-year horizon: today+700 is accepted, today+731 is rejected with 400 (2026-12-06)")
    void should_acceptDay700AndReject731_when_guestBookableDaysUsesTwoYearHorizon() {
        var day700 = TODAY.plusDays(700);
        when(masterRepository.findBookableIdByBookingSlug(SLUG)).thenReturn(Optional.of(masterId));
        when(slotCalculationService.getBookableWorkingDays(masterId, day700, day700, serviceId)).thenReturn(List.of());

        var accepted = service.bookableDays(SLUG, day700, day700, List.of(serviceId));

        assertThat(accepted).isEmpty();
        assertThatThrownBy(() -> service.bookableDays(SLUG, TODAY.plusDays(731), TODAY.plusDays(731), List.of(serviceId)))
                .isInstanceOf(BusinessException.class).hasMessage("date too far ahead");
    }

    @Test
    @DisplayName("bookableDays — unknown / unbookable slug → 404 and the day-gate never runs")
    void should_throw404_when_bookableDaysSlugUnknown() {
        when(masterRepository.findBookableIdByBookingSlug(SLUG)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.bookableDays(SLUG, TODAY, TODAY.plusDays(1), List.of(serviceId)))
                .isInstanceOf(NotFoundException.class);

        verifyNoInteractions(slotCalculationService);
    }

    @Test
    @DisplayName("availableSlots — resolves the slug with the scalar id finder, never hydrating Master + User (phase 387 audit)")
    void should_resolveMasterIdOnly_when_availableSlotsRequested() {
        var slots = List.<com.beautica.booking.dto.AvailableSlotResponse>of();
        when(masterRepository.findBookableIdByBookingSlug(SLUG)).thenReturn(Optional.of(masterId));
        when(slotCalculationService.getAvailableSlots(masterId, TODAY, serviceId)).thenReturn(slots);

        var result = service.availableSlots(SLUG, TODAY, serviceId);

        assertThat(result).isSameAs(slots);
        verify(masterRepository, never()).findByBookingSlugWithUser(any());
    }

    @Test
    @DisplayName("availableSlots (multi-service) — unknown / unbookable slug → 404 via the id finder, slot walk never runs")
    void should_throw404_when_multiServiceAvailabilitySlugUnknown() {
        when(masterRepository.findBookableIdByBookingSlug(SLUG)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.availableSlots(SLUG, TODAY, List.of(serviceId, UUID.randomUUID())))
                .isInstanceOf(NotFoundException.class);

        verifyNoInteractions(slotCalculationService);
    }

    // ── phase 379 — retired slug → 410 on the miss path ────────────────────

    @Test
    @DisplayName("phase 379: availability / bookable-days miss + MASTER tombstone → GoneException, no slot work")
    void should_throwGone_when_slotReadSlugRetired() {
        when(masterRepository.findBookableIdByBookingSlug(SLUG)).thenReturn(Optional.empty());
        org.mockito.Mockito.doThrow(com.beautica.common.exception.GoneException.bookingLinkRetired())
                .when(retiredBookingSlugGuard).throwGoneIfRetired(com.beautica.booking.dto.BookingLinkKind.MASTER, SLUG);

        assertThatThrownBy(() -> service.availableSlots(SLUG, TODAY.plusDays(1), serviceId))
                .isInstanceOf(com.beautica.common.exception.GoneException.class);
        assertThatThrownBy(() -> service.bookableDays(SLUG, TODAY, TODAY.plusDays(2), List.of(serviceId)))
                .isInstanceOf(com.beautica.common.exception.GoneException.class);
        verifyNoInteractions(slotCalculationService);
    }

    @Test
    @DisplayName("phase 379: booking miss + MASTER tombstone → GoneException, nothing saved or sent")
    void should_throwGoneAndPersistNothing_when_bookingSlugRetired() {
        OffsetDateTime startsAt = OffsetDateTime.parse("2026-06-10T12:00:00+03:00");
        when(guestTokenProvider.validateClaims(anyString())).thenReturn(GUEST_CLAIMS);
        when(masterRepository.findByBookingSlugWithUser(SLUG)).thenReturn(Optional.empty());
        org.mockito.Mockito.doThrow(com.beautica.common.exception.GoneException.bookingLinkRetired())
                .when(retiredBookingSlugGuard).throwGoneIfRetired(com.beautica.booking.dto.BookingLinkKind.MASTER, SLUG);

        assertThatThrownBy(() -> service.createGuestBooking("Bearer t", SLUG,
                new GuestBookingRequest(serviceId, null, startsAt, "Олена", "Коваль", true, "2026-10-20")))
                .isInstanceOf(com.beautica.common.exception.GoneException.class);
        verify(bookingRepository, never()).saveAll(any());
        verifyNoInteractions(outboxService);
    }

    @Test
    @DisplayName("phase 379: booking miss without tombstone → unchanged 404")
    void should_throwNotFound_when_bookingSlugUnknownAndNotRetired() {
        OffsetDateTime startsAt = OffsetDateTime.parse("2026-06-10T12:00:00+03:00");
        when(guestTokenProvider.validateClaims(anyString())).thenReturn(GUEST_CLAIMS);
        when(masterRepository.findByBookingSlugWithUser(SLUG)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.createGuestBooking("Bearer t", SLUG,
                new GuestBookingRequest(serviceId, null, startsAt, "Олена", "Коваль", true, "2026-10-20")))
                .isInstanceOf(NotFoundException.class);
        verify(retiredBookingSlugGuard).throwGoneIfRetired(com.beautica.booking.dto.BookingLinkKind.MASTER, SLUG);
    }

    // ── phases 392/393 — salon-scoped guest routes ───────────────────────────────────────────

    private static final String SALON_SLUG = "studiia-krasa-ab12";

    @Test
    @DisplayName("phase 392: salonAvailableSlots — N=1 → cached single-service slots of the RESOLVED master; "
            + "N>1 → summed-visit overload; the master-slug finders are never touched")
    void should_routeLikeMasterRoute_when_salonAvailabilityRequested() {
        UUID second = UUID.randomUUID();
        var single = List.<com.beautica.booking.dto.AvailableSlotResponse>of();
        var multi = List.<com.beautica.booking.dto.AvailableSlotResponse>of();
        when(salonGuestMasterResolver.resolveBookableMasterId(SALON_SLUG, masterId)).thenReturn(masterId);
        when(slotCalculationService.getAvailableSlots(masterId, TODAY, serviceId)).thenReturn(single);
        when(slotCalculationService.getAvailableSlots(masterId, TODAY, List.of(serviceId, second))).thenReturn(multi);

        var one = service.salonAvailableSlots(SALON_SLUG, masterId, TODAY, List.of(serviceId));
        var two = service.salonAvailableSlots(SALON_SLUG, masterId, TODAY, List.of(serviceId, second));

        assertThat(one).isSameAs(single);
        assertThat(two).isSameAs(multi);
        verifyNoInteractions(masterRepository, retiredBookingSlugGuard);
    }

    @Test
    @DisplayName("phase 392: salonAvailableSlots — date outside the guest window → 400 before the master is resolved")
    void should_throw400BeforeResolving_when_salonAvailabilityDateOutsideWindow() {
        assertThatThrownBy(() -> service.salonAvailableSlots(SALON_SLUG, masterId, TODAY.minusDays(1), List.of(serviceId)))
                .isInstanceOf(BusinessException.class).hasMessage("date is in the past");
        verifyNoInteractions(salonGuestMasterResolver, slotCalculationService);
    }

    @Test
    @DisplayName("phase 392: salonAvailableSlots — resolver 404 (foreign master) propagates, slot walk never runs")
    void should_propagate404_when_salonMasterNotResolvable() {
        when(salonGuestMasterResolver.resolveBookableMasterId(SALON_SLUG, masterId))
                .thenThrow(new NotFoundException("Booking page not found"));

        assertThatThrownBy(() -> service.salonAvailableSlots(SALON_SLUG, masterId, TODAY, List.of(serviceId)))
                .isInstanceOf(NotFoundException.class);
        verifyNoInteractions(slotCalculationService);
    }

    @Test
    @DisplayName("phase 392: salonBookableDays — same guards (inverted / past → 400, no resolve) and same day-gate routing")
    void should_guardAndRoute_when_salonBookableDaysRequested() {
        var days = List.of(new com.beautica.master.dto.MasterWorkingDayResponse(TODAY, true));
        when(salonGuestMasterResolver.resolveBookableMasterId(SALON_SLUG, masterId)).thenReturn(masterId);
        when(slotCalculationService.getBookableWorkingDays(masterId, TODAY, TODAY.plusDays(6), serviceId))
                .thenReturn(days);

        assertThatThrownBy(() -> service.salonBookableDays(SALON_SLUG, masterId, TODAY.plusDays(3), TODAY.plusDays(2),
                List.of(serviceId))).isInstanceOf(BusinessException.class).hasMessage("from must not be after to");
        assertThatThrownBy(() -> service.salonBookableDays(SALON_SLUG, masterId, TODAY.minusDays(1), TODAY,
                List.of(serviceId))).isInstanceOf(BusinessException.class);
        var result = service.salonBookableDays(SALON_SLUG, masterId, TODAY, TODAY.plusDays(6), List.of(serviceId));

        assertThat(result).isSameAs(days);
        verify(salonGuestMasterResolver, org.mockito.Mockito.times(1)).resolveBookableMasterId(SALON_SLUG, masterId);
        verifyNoInteractions(masterRepository);
    }

    @Test
    @DisplayName("phase 393: createSalonGuestBooking — books the RESOLVED salon master through the shared create "
            + "body (CONFIRMED LINK row, SMS with cancel link), never the master-slug finder")
    void should_createConfirmedBooking_when_salonRouteResolvesMaster() {
        OffsetDateTime startsAt = OffsetDateTime.parse("2026-06-10T12:00:00+03:00");
        when(guestTokenProvider.validateClaims(anyString())).thenReturn(GUEST_CLAIMS);
        when(salonGuestMasterResolver.resolveBookableMaster(SALON_SLUG, masterId)).thenReturn(master());
        when(masterServiceRepository.findByMasterIdAndIdWithGraph(masterId, serviceId))
                .thenReturn(Optional.of(masterService()));
        when(bookingRepository.acquireAdvisoryLockWithTimeout(masterId)).thenReturn(1);
        stubSlotAvailable(startsAt);
        when(bookingRepository.saveAll(any())).thenAnswer(GuestBookingServiceTest::persistedWithIds);

        GuestBookingResponse response = service.createSalonGuestBooking("Bearer guest.jwt", SALON_SLUG, masterId,
                new GuestBookingRequest(serviceId, null, startsAt, "Олена", "Коваль", true, "2026-10-20"));

        ArgumentCaptor<List<Booking>> saved = ArgumentCaptor.forClass(List.class);
        verify(bookingRepository).saveAll(saved.capture());
        assertThat(saved.getValue().get(0).getBookingSource()).isEqualTo(BookingSource.LINK);
        assertThat(saved.getValue().get(0).getGuestPhone()).isEqualTo(GUEST_PHONE);
        assertThat(response.cancelUrl()).startsWith(FRONTEND + "/c/");
        verify(smsService).send(eq(GUEST_PHONE), org.mockito.ArgumentMatchers.contains(response.cancelUrl()));
        verify(masterRepository, never()).findByBookingSlugWithUser(any());
    }

    @Test
    @DisplayName("phase 393: createSalonGuestBooking — missing/invalid guest token → JwtException BEFORE the master "
            + "is resolved (401 never leaks master existence)")
    void should_rejectTokenBeforeResolving_when_salonBookingTokenMissing() {
        OffsetDateTime startsAt = OffsetDateTime.parse("2026-06-10T12:00:00+03:00");

        assertThatThrownBy(() -> service.createSalonGuestBooking(null, SALON_SLUG, masterId,
                new GuestBookingRequest(serviceId, null, startsAt, "Олена", "Коваль", true, "2026-10-20")))
                .isInstanceOf(io.jsonwebtoken.JwtException.class);
        verifyNoInteractions(salonGuestMasterResolver, bookingRepository);
    }

    @Test
    @DisplayName("phase 393: createSalonGuestBooking — resolver 410/404 propagates, nothing persisted or notified")
    void should_persistNothing_when_salonMasterNotResolvable() {
        OffsetDateTime startsAt = OffsetDateTime.parse("2026-06-10T12:00:00+03:00");
        when(guestTokenProvider.validateClaims(anyString())).thenReturn(GUEST_CLAIMS);
        when(salonGuestMasterResolver.resolveBookableMaster(SALON_SLUG, masterId))
                .thenThrow(com.beautica.common.exception.GoneException.bookingLinkRetired());

        assertThatThrownBy(() -> service.createSalonGuestBooking("Bearer t", SALON_SLUG, masterId,
                new GuestBookingRequest(serviceId, null, startsAt, "Олена", "Коваль", true, "2026-10-20")))
                .isInstanceOf(com.beautica.common.exception.GoneException.class);
        verify(bookingRepository, never()).saveAll(any());
        verifyNoInteractions(outboxService, smsService);
    }

    // ── phase 393 audit: per-guest-token booking cap ────────────────────────────────────────────

    @Test
    @DisplayName("phase 393 audit: both create routes reserve the per-token cap with the VERIFIED token claims")
    void should_reservePerTokenCap_when_eitherRouteCreates() {
        OffsetDateTime startsAt = OffsetDateTime.parse("2026-06-10T12:00:00+03:00");
        when(guestTokenProvider.validateClaims(anyString())).thenReturn(GUEST_CLAIMS);
        when(salonGuestMasterResolver.resolveBookableMaster(SALON_SLUG, masterId))
                .thenThrow(new com.beautica.common.exception.NotFoundException("Booking page not found"));
        when(masterRepository.findByBookingSlugWithUser(SLUG))
                .thenThrow(new com.beautica.common.exception.NotFoundException("Booking page not found"));
        GuestBookingRequest req = new GuestBookingRequest(serviceId, null, startsAt, "Олена", "Коваль", true, "2026-10-20");

        assertThatThrownBy(() -> service.createSalonGuestBooking("Bearer t", SALON_SLUG, masterId, req))
                .isInstanceOf(com.beautica.common.exception.NotFoundException.class);
        assertThatThrownBy(() -> service.createGuestBooking("Bearer t", SLUG, req))
                .isInstanceOf(com.beautica.common.exception.NotFoundException.class);

        verify(guestTokenBookingCap, org.mockito.Mockito.times(2)).reserve(GUEST_CLAIMS);
    }

    @Test
    @DisplayName("phase 393 audit: cap exhausted → 429 on BOTH routes before any master lookup, write, SMS")
    void should_throw429AndTouchNothing_when_perTokenCapExhausted() {
        OffsetDateTime startsAt = OffsetDateTime.parse("2026-06-10T12:00:00+03:00");
        when(guestTokenProvider.validateClaims(anyString())).thenReturn(GUEST_CLAIMS);
        org.mockito.Mockito.doThrow(new BusinessException(org.springframework.http.HttpStatus.TOO_MANY_REQUESTS, "cap"))
                .when(guestTokenBookingCap).reserve(GUEST_CLAIMS);
        GuestBookingRequest req = new GuestBookingRequest(serviceId, null, startsAt, "Олена", "Коваль", true, "2026-10-20");

        assertThatThrownBy(() -> service.createSalonGuestBooking("Bearer t", SALON_SLUG, masterId, req))
                .isInstanceOf(BusinessException.class)
                .extracting("status").isEqualTo(org.springframework.http.HttpStatus.TOO_MANY_REQUESTS);
        assertThatThrownBy(() -> service.createGuestBooking("Bearer t", SLUG, req))
                .isInstanceOf(BusinessException.class)
                .extracting("status").isEqualTo(org.springframework.http.HttpStatus.TOO_MANY_REQUESTS);

        verifyNoInteractions(salonGuestMasterResolver, masterRepository, bookingRepository, outboxService, smsService);
    }

    @Test
    @DisplayName("phase 393 audit: an invalid token is rejected (401) before the cap is touched")
    void should_notTouchCap_when_tokenInvalid() {
        when(guestTokenProvider.validateClaims(anyString()))
                .thenThrow(new io.jsonwebtoken.MalformedJwtException("bad"));

        assertThatThrownBy(() -> service.createGuestBooking("Bearer bad", SLUG, new GuestBookingRequest(
                serviceId, null, OffsetDateTime.parse("2026-06-10T12:00:00+03:00"), "A", "B", true, "2026-10-20")))
                .isInstanceOf(io.jsonwebtoken.JwtException.class);

        verifyNoInteractions(guestTokenBookingCap);
    }

    /** Phase 435 audit-fix — a mocked {@code saveAll} that assigns ids like Hibernate's persist (seal needs the id). */
    private static List<Booking> persistedWithIds(org.mockito.invocation.InvocationOnMock inv) {
        List<Booking> bookings = inv.getArgument(0);
        bookings.forEach(b -> org.springframework.test.util.ReflectionTestUtils.setField(b, "id", UUID.randomUUID()));
        return bookings;
    }
}
