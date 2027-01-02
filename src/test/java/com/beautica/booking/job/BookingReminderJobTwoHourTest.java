package com.beautica.booking.job;

import com.beautica.common.observability.JobHeartbeatsTestSupport;
import com.beautica.booking.GuestMessageExpectedCopy;
import com.beautica.booking.entity.Booking;
import com.beautica.booking.event.GuestRemindersDueEvent;
import com.beautica.booking.event.GuestRemindersDueEvent.ReminderType;
import com.beautica.booking.repository.BookingRepository;
import com.beautica.common.AuditableEntity;
import com.beautica.config.BookingSmsProperties;
import com.beautica.notification.service.NotificationOutboxService;
import com.beautica.notification.service.ReminderKind;
import com.beautica.master.entity.Master;
import com.beautica.salon.entity.Salon;
import com.beautica.service.entity.MasterServiceAssignment;
import com.beautica.service.entity.ServiceDefinition;
import com.beautica.user.User;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.Limit;

import java.lang.reflect.Field;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.UUID;

import static com.beautica.booking.repository.ReminderFeedTargetFixtures.reminderFeedTarget;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/**
 * Phase 413 — {@link BookingReminderJob#sweepTwoHour()}: window, Kyiv night rule (incl. DST days), short-notice
 * skip, single claim across overlapping ticks. Clocks are pinned instants; the Kyiv conversion is explicit, so the
 * JVM default time zone cannot mask a bug.
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("BookingReminderJob — 2h-before reminder sweep (phase 413)")
class BookingReminderJobTwoHourTest {

    /** 12:00 Kyiv (EEST, UTC+3). */
    private static final Instant MIDDAY_KYIV = Instant.parse("2026-06-01T09:00:00Z");

    @Mock private BookingRepository bookingRepository;
    @Mock private org.springframework.transaction.PlatformTransactionManager transactionManager;
    @Mock private ApplicationEventPublisher events;
    @Mock private NotificationOutboxService outboxService;
    @Mock private com.beautica.notification.inapp.service.InAppNotificationService inAppNotificationService;

    private BookingSmsProperties properties;
    private SimpleMeterRegistry meters;

    @BeforeEach
    void setUp() {
        properties = new BookingSmsProperties();
        properties.getReminder2h().setEnabled(true);
        meters = new SimpleMeterRegistry();
        lenient().when(bookingRepository.claimTwoHourRemindersByIds(any()))
                .thenAnswer(inv -> new ArrayList<>((Collection<UUID>) inv.getArgument(0)));
        lenient().when(bookingRepository.claimRegisteredTwoHourRemindersByIds(any()))
                .thenAnswer(inv -> new ArrayList<>((Collection<UUID>) inv.getArgument(0)));
        lenient().when(bookingRepository.claimTwoHourVisitRemindersByAppointmentIds(any(), any()))
                .thenAnswer(inv -> ((Collection<UUID>) inv.getArgument(0)).stream()
                        .map(appointmentId -> (BookingRepository.TwoHourVisitClaim) new BookingRepository.TwoHourVisitClaim() {
                            @Override public UUID getId() { return UUID.randomUUID(); }
                            @Override public UUID getAppointmentId() { return appointmentId; }
                        }).toList());
    }

    @Test
    @DisplayName("audit-fix: the 2h cron is offset from the top of the hour (:05/:20/:35/:50)")
    void should_offsetCronFromTopOfHour_when_scheduled() throws NoSuchMethodException {
        org.springframework.scheduling.annotation.Scheduled scheduled = BookingReminderJob.class
                .getMethod("sweepTwoHour").getAnnotation(org.springframework.scheduling.annotation.Scheduled.class);

        assertThat(scheduled.cron()).isEqualTo("${app.booking.reminder.cron-2h:0 5/15 * * * *}");
    }

    @Test
    @DisplayName("flag off → no query, no claim, no event")
    void should_doNothing_when_flagOff() {
        properties.getReminder2h().setEnabled(false);

        jobAt(MIDDAY_KYIV).sweepTwoHour();

        verifyNoInteractions(bookingRepository, events);
    }

    @Test
    @DisplayName("window = [now+1h45, now+2h15): the query gets exactly those bounds")
    void should_queryHalfOpenWindow_when_daytime() {
        when(bookingRepository.findGuestBookingsForTwoHourReminder(any(), any(), anyBoolean(), any())).thenReturn(List.of());

        jobAt(MIDDAY_KYIV).sweepTwoHour();

        OffsetDateTime now = OffsetDateTime.ofInstant(MIDDAY_KYIV, ZoneOffset.UTC);
        verify(bookingRepository).findGuestBookingsForTwoHourReminder(
                now.plus(Duration.ofMinutes(105)), now.plus(Duration.ofMinutes(135)), false, Limit.of(500));
    }

    @ParameterizedTest(name = "{0} → night={1}")
    @CsvSource({
            // ordinary summer day (EEST, UTC+3)
            "2026-06-01T17:59:00Z, false",  // 20:59 Kyiv
            "2026-06-01T18:00:00Z, true",   // 21:00
            "2026-06-01T05:59:00Z, true",   // 08:59
            "2026-06-01T06:00:00Z, false",  // 09:00
            // DST start 2027-03-28 (03:00 → 04:00): 09:00 EEST = 06:00Z
            "2027-03-28T05:59:00Z, true",
            "2027-03-28T06:00:00Z, false",
            // DST end 2026-10-25 (04:00 → 03:00): 09:00 EET = 07:00Z, 21:00 EET = 19:00Z
            "2026-10-25T06:59:00Z, true",
            "2026-10-25T07:00:00Z, false",
            "2026-10-25T18:59:00Z, false",
            "2026-10-25T19:00:00Z, true"
    })
    @DisplayName("Kyiv night is [21:00, 09:00) in wall-clock time, DST-aware")
    void should_classifyKyivNight_when_instantGiven(String instant, boolean night) {
        assertThat(BookingReminderJob.isKyivNight(Instant.parse(instant))).isEqualTo(night);
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource({"2026-06-01T18:00:00Z", "2026-06-01T05:59:00Z", "2026-06-01T23:30:00Z"})
    @DisplayName("at night the sweep neither selects nor claims nor publishes (skip, not defer)")
    void should_selectNothing_when_kyivNight(String instant) {
        jobAt(Instant.parse(instant)).sweepTwoHour();

        verifyNoInteractions(bookingRepository, events);
        assertThat(meters.counter(BookingReminderJob.REMINDER_METRIC, "type", "h2", "outcome",
                BookingReminderJob.OUTCOME_SKIPPED_NIGHT).count()).isEqualTo(1.0);
    }

    @Test
    @DisplayName("20:59 Kyiv still sends")
    void should_send_when_justBeforeNight() {
        Instant now = Instant.parse("2026-06-01T17:59:00Z");
        Booking booking = guestBooking("+380501111111", now.plus(Duration.ofHours(2)), now.minus(Duration.ofDays(1)));
        when(bookingRepository.findGuestBookingsForTwoHourReminder(any(), any(), anyBoolean(), any())).thenReturn(List.of(booking));

        jobAt(now).sweepTwoHour();

        assertThat(publishedEvent().reminders()).hasSize(1);
    }

    @Test
    @DisplayName("publishes ONE H2 event rendered with the 2h template, claimed through the lock_timeout wrapper")
    void should_publishH2EventWithTwoHourTemplate_when_bookingDue() {
        Booking booking = guestBooking("+380501111111", MIDDAY_KYIV.plus(Duration.ofHours(2)),
                MIDDAY_KYIV.minus(Duration.ofDays(1)));
        when(bookingRepository.findGuestBookingsForTwoHourReminder(any(), any(), anyBoolean(), any())).thenReturn(List.of(booking));

        jobAt(MIDDAY_KYIV).sweepTwoHour();

        GuestRemindersDueEvent event = publishedEvent();
        assertThat(event.type()).isEqualTo(ReminderType.H2);
        assertThat(event.reminders()).singleElement().satisfies(r -> {
            assertThat(r.phoneE164()).isEqualTo("+380501111111");
            // This master has no address and the row no sealed token: two lines.
            assertThat(r.text()).isEqualTo(GuestMessageExpectedCopy.reminder2h(
                    booking.getStartsAt(), "Марія Левченко", null));
        });
        verify(bookingRepository).claimTwoHourRemindersByIds(any());
        verify(bookingRepository, never()).claimRemindersByIds(any());
    }

    @Test
    @DisplayName("short notice (created < min-lead before start) → not claimed, not sent, counted")
    void should_skipAndNotClaim_when_shortNotice() {
        Instant startsAt = MIDDAY_KYIV.plus(Duration.ofHours(2));
        Booking shortNotice = guestBooking("+380501111111", startsAt, startsAt.minus(Duration.ofMinutes(179)));
        when(bookingRepository.findGuestBookingsForTwoHourReminder(any(), any(), anyBoolean(), any())).thenReturn(List.of(shortNotice));

        jobAt(MIDDAY_KYIV).sweepTwoHour();

        verify(bookingRepository, never()).claimTwoHourRemindersByIds(any());
        verifyNoInteractions(events);
        assertThat(meters.counter(BookingReminderJob.REMINDER_METRIC, "type", "h2", "outcome",
                BookingReminderJob.OUTCOME_SKIPPED_SHORT_NOTICE).count()).isEqualTo(1.0);
    }

    @Test
    @DisplayName("created exactly min-lead before start is NOT short notice")
    void should_send_when_createdExactlyMinLeadBefore() {
        Instant startsAt = MIDDAY_KYIV.plus(Duration.ofHours(2));
        Booking booking = guestBooking("+380501111111", startsAt, startsAt.minus(Duration.ofHours(3)));
        when(bookingRepository.findGuestBookingsForTwoHourReminder(any(), any(), anyBoolean(), any())).thenReturn(List.of(booking));

        jobAt(MIDDAY_KYIV).sweepTwoHour();

        assertThat(publishedEvent().reminders()).hasSize(1);
    }

    @Test
    @DisplayName("a second overlapping tick that loses the claim publishes nothing (claimed once)")
    void should_publishNothing_when_claimLost() {
        Booking booking = guestBooking("+380501111111", MIDDAY_KYIV.plus(Duration.ofHours(2)),
                MIDDAY_KYIV.minus(Duration.ofDays(1)));
        when(bookingRepository.findGuestBookingsForTwoHourReminder(any(), any(), anyBoolean(), any())).thenReturn(List.of(booking));
        doReturn(List.of()).when(bookingRepository).claimTwoHourRemindersByIds(any());

        jobAt(MIDDAY_KYIV).sweepTwoHour();

        verifyNoInteractions(events);
    }

    // ── phase 494: registered-client (APP) e-mail leg ────────────────────────────────────────────

    @Test
    @DisplayName("phase 494/522: daytime, flag on, booked ≥3h ahead → claimed on the 2h window, one H2 outbox row "
            + "and one H2 feed write for the claimed booking")
    void should_enqueueTwoHourReminder_when_registeredBookingDueInDaytime() {
        // Arrange
        UUID bookingId = UUID.randomUUID();
        Instant start = MIDDAY_KYIV.plus(Duration.ofHours(2));
        when(bookingRepository.findRegisteredBookingsForTwoHourReminder(any(), any(), any()))
                .thenReturn(List.of(candidate(bookingId, start, MIDDAY_KYIV.minus(Duration.ofDays(1)))));
        BookingRepository.ReminderFeedTarget target = reminderFeedTarget(bookingId, UUID.randomUUID(), null,
                OffsetDateTime.ofInstant(start, ZoneOffset.UTC));
        when(bookingRepository.findReminderFeedTargetsByIds(List.of(bookingId))).thenReturn(List.of(target));

        // Act
        jobAt(MIDDAY_KYIV).sweepTwoHour();

        // Assert
        verify(bookingRepository).findRegisteredBookingsForTwoHourReminder(
                OffsetDateTime.ofInstant(MIDDAY_KYIV.plus(Duration.ofMinutes(105)), ZoneOffset.UTC),
                OffsetDateTime.ofInstant(MIDDAY_KYIV.plus(Duration.ofMinutes(135)), ZoneOffset.UTC),
                Limit.of(BookingRepository.TWO_HOUR_REMINDER_BATCH_CAP));
        verify(bookingRepository).claimRegisteredTwoHourRemindersByIds(List.of(bookingId));
        verify(outboxService).enqueueBookingReminder(bookingId, ReminderKind.H2, MIDDAY_KYIV);
        verify(inAppNotificationService).notifyBookingRemindersBulk(List.of(target), ReminderKind.H2);
        verifyNoMoreInteractions(inAppNotificationService);
    }

    @Test
    @DisplayName("phase 494: a registered booking created <3h before its start is neither claimed nor enqueued")
    void should_skipRegisteredBooking_when_bookedAtShortNotice() {
        // Arrange
        Instant start = MIDDAY_KYIV.plus(Duration.ofHours(2));
        when(bookingRepository.findRegisteredBookingsForTwoHourReminder(any(), any(), any()))
                .thenReturn(List.of(candidate(UUID.randomUUID(), start, start.minus(Duration.ofMinutes(170)))));

        // Act
        jobAt(MIDDAY_KYIV).sweepTwoHour();

        // Assert
        verify(bookingRepository, never()).claimRegisteredTwoHourRemindersByIds(any());
        verifyNoInteractions(outboxService, inAppNotificationService);
    }

    @Test
    @DisplayName("phase 494: Kyiv night → the registered leg selects and claims nothing")
    void should_skipRegisteredLeg_when_kyivNight() {
        // Act
        jobAt(Instant.parse("2026-06-01T19:30:00Z")).sweepTwoHour(); // 22:30 Kyiv

        // Assert
        verify(bookingRepository, never()).findRegisteredBookingsForTwoHourReminder(any(), any(), any());
        verifyNoInteractions(outboxService, inAppNotificationService);
    }

    @Test
    @DisplayName("phase 494: 2h flag off → the registered leg selects and claims nothing (D4)")
    void should_skipRegisteredLeg_when_flagOff() {
        // Arrange
        properties.getReminder2h().setEnabled(false);

        // Act
        jobAt(MIDDAY_KYIV).sweepTwoHour();

        // Assert
        verify(bookingRepository, never()).findRegisteredBookingsForTwoHourReminder(any(), any(), any());
        verifyNoInteractions(outboxService, inAppNotificationService);
    }

    @Test
    @DisplayName("phase 494: a registered 2h claim another tick already won enqueues nothing")
    void should_enqueueNothing_when_registeredTwoHourClaimLost() {
        // Arrange
        UUID bookingId = UUID.randomUUID();
        when(bookingRepository.findRegisteredBookingsForTwoHourReminder(any(), any(), any()))
                .thenReturn(List.of(candidate(bookingId, MIDDAY_KYIV.plus(Duration.ofHours(2)),
                        MIDDAY_KYIV.minus(Duration.ofDays(1)))));
        doReturn(List.of()).when(bookingRepository).claimRegisteredTwoHourRemindersByIds(any());

        // Act
        jobAt(MIDDAY_KYIV).sweepTwoHour();

        // Assert
        verifyNoInteractions(outboxService, inAppNotificationService);
        verify(bookingRepository, never()).findReminderFeedTargetsByIds(any());
    }

    @Test
    @DisplayName("B522: two due, only one claim won → the H2 feed write reads and writes ONLY the claimed booking")
    void should_feedOnlyClaimedBooking_when_registeredTwoHourClaimPartlyLost() {
        // Arrange
        UUID won = UUID.randomUUID();
        UUID lost = UUID.randomUUID();
        Instant start = MIDDAY_KYIV.plus(Duration.ofHours(2));
        Instant created = MIDDAY_KYIV.minus(Duration.ofDays(1));
        when(bookingRepository.findRegisteredBookingsForTwoHourReminder(any(), any(), any()))
                .thenReturn(List.of(candidate(won, start, created), candidate(lost, start, created)));
        doReturn(List.of(won)).when(bookingRepository).claimRegisteredTwoHourRemindersByIds(any());
        BookingRepository.ReminderFeedTarget target = reminderFeedTarget(won, UUID.randomUUID(), null,
                OffsetDateTime.ofInstant(start, ZoneOffset.UTC));
        when(bookingRepository.findReminderFeedTargetsByIds(List.of(won))).thenReturn(List.of(target));

        // Act
        jobAt(MIDDAY_KYIV).sweepTwoHour();

        // Assert
        verify(bookingRepository).findReminderFeedTargetsByIds(List.of(won));
        verify(inAppNotificationService).notifyBookingRemindersBulk(List.of(target), ReminderKind.H2);
        verifyNoMoreInteractions(inAppNotificationService);
        verify(outboxService).enqueueBookingReminder(won, ReminderKind.H2, MIDDAY_KYIV);
        verify(outboxService, never()).enqueueBookingReminder(eq(lost), any(), any());
    }

    @Test
    @DisplayName("B522 audit-fix 4: the registered 2 h leg (claim + feed + outbox) finishes BEFORE the job opens the "
            + "guest leg's transaction, and the job opens exactly one transaction (the guest leg's)")
    void should_runRegisteredLegOutsideGuestTransaction_when_twoHourSweepRuns() {
        // Arrange
        UUID bookingId = UUID.randomUUID();
        Instant start = MIDDAY_KYIV.plus(Duration.ofHours(2));
        when(bookingRepository.findRegisteredBookingsForTwoHourReminder(any(), any(), any()))
                .thenReturn(List.of(candidate(bookingId, start, MIDDAY_KYIV.minus(Duration.ofDays(1)))));
        BookingRepository.ReminderFeedTarget target = reminderFeedTarget(bookingId, UUID.randomUUID(), null,
                OffsetDateTime.ofInstant(start, ZoneOffset.UTC));
        when(bookingRepository.findReminderFeedTargetsByIds(List.of(bookingId))).thenReturn(List.of(target));
        org.mockito.InOrder order = org.mockito.Mockito.inOrder(
                bookingRepository, inAppNotificationService, outboxService, transactionManager);

        // Act
        jobAt(MIDDAY_KYIV).sweepTwoHour();

        // Assert
        order.verify(bookingRepository).claimRegisteredTwoHourRemindersByIds(List.of(bookingId));
        order.verify(inAppNotificationService).notifyBookingRemindersBulk(List.of(target), ReminderKind.H2);
        order.verify(outboxService).enqueueBookingReminder(bookingId, ReminderKind.H2, MIDDAY_KYIV);
        order.verify(transactionManager).getTransaction(any());
        order.verify(bookingRepository).findGuestBookingsForTwoHourReminder(any(), any(), anyBoolean(), any());
        order.verify(transactionManager).commit(any());
        verify(transactionManager, org.mockito.Mockito.times(1)).getTransaction(any());
    }

    @Test
    @DisplayName("B522 audit-fix cycle 2: the registered 2 h leg throws → the guest 2 h reminder is still published, "
            + "the failure is counted and logged by class name only")
    void should_publishGuestReminder_when_registeredTwoHourLegThrows() {
        // Arrange
        when(bookingRepository.findRegisteredBookingsForTwoHourReminder(any(), any(), any()))
                .thenThrow(new IllegalStateException("secret +380501111111"));
        Booking booking = guestBooking("+380501111111", MIDDAY_KYIV.plus(Duration.ofHours(2)),
                MIDDAY_KYIV.minus(Duration.ofDays(1)));
        when(bookingRepository.findGuestBookingsForTwoHourReminder(any(), any(), anyBoolean(), any()))
                .thenReturn(List.of(booking));
        ch.qos.logback.classic.Logger jobLogger =
                (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(BookingReminderJob.class);
        ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> logs =
                new ch.qos.logback.core.read.ListAppender<>();
        logs.start();
        jobLogger.addAppender(logs);

        // Act
        try {
            jobAt(MIDDAY_KYIV).sweepTwoHour();
        } finally {
            jobLogger.detachAppender(logs);
        }

        // Assert
        assertThat(publishedEvent().reminders()).hasSize(1);
        assertThat(meters.counter(BookingReminderJob.REMINDER_METRIC, "type", "h2", "outcome",
                BookingReminderJob.OUTCOME_REGISTERED_FAILED).count()).isEqualTo(1.0);
        assertThat(logs.list).anySatisfy(e -> assertThat(e.getFormattedMessage())
                .contains("IllegalStateException").doesNotContain("secret").doesNotContain("+380"));
        verifyNoInteractions(outboxService, inAppNotificationService);
    }

    private static BookingRepository.RegisteredReminderCandidate candidate(UUID id, Instant startsAt, Instant createdAt) {
        return new RegisteredCandidate(id, OffsetDateTime.ofInstant(startsAt, ZoneOffset.UTC), createdAt);
    }

    private record RegisteredCandidate(UUID id, OffsetDateTime startsAt, Instant createdAt)
            implements BookingRepository.RegisteredReminderCandidate {
        @Override public UUID getId() { return id; }
        @Override public OffsetDateTime getStartsAt() { return startsAt; }
        @Override public Instant getCreatedAt() { return createdAt; }
    }


    private final com.beautica.common.observability.WatchState watchState =
            org.mockito.Mockito.mock(com.beautica.common.observability.WatchState.class);

    private static final String HEARTBEAT_ROW = "job:" + BookingReminderJob.HEARTBEAT_2H;

    @Test
    @DisplayName("795 D15: a night run writes nothing")
    void should_notRecordHeartbeat_when_nightRun() {
        jobAt(Instant.parse("2026-06-01T20:00:00Z")).sweepTwoHour();

        org.mockito.Mockito.verifyNoInteractions(watchState);
    }

    @Test
    @DisplayName("795 D15: a daytime run writes")
    void should_recordHeartbeat_when_daytimeRun() {
        jobAt(MIDDAY_KYIV).sweepTwoHour();

        verify(watchState).countOk(org.mockito.ArgumentMatchers.eq(HEARTBEAT_ROW), any());
    }

    @Test
    @DisplayName("795 D15: switched off, a night run writes")
    void should_recordHeartbeat_when_switchedOffAtNight() {
        properties.getReminder2h().setEnabled(false);

        jobAt(Instant.parse("2026-06-01T20:00:00Z")).sweepTwoHour();

        verify(watchState).countOk(org.mockito.ArgumentMatchers.eq(HEARTBEAT_ROW), any());
    }

    @Test
    @DisplayName("795: the registered leg throws: same guest leg and ERROR path, no heartbeat")
    void should_notRecordHeartbeat_when_registeredLegThrows() {
        when(bookingRepository.findRegisteredBookingsForTwoHourReminder(any(), any(), any()))
                .thenThrow(new IllegalStateException("boom"));

        jobAt(MIDDAY_KYIV).sweepTwoHour();

        verify(bookingRepository).findGuestBookingsForTwoHourReminder(any(), any(), anyBoolean(), any());
        assertThat(meters.get(BookingReminderJob.REMINDER_METRIC).tag("outcome", BookingReminderJob.OUTCOME_REGISTERED_FAILED)
                .counter().count()).isEqualTo(1.0);
        org.mockito.Mockito.verifyNoInteractions(watchState);
    }

    private BookingReminderJob jobAt(Instant now) {
        return new BookingReminderJob(bookingRepository, properties, events, Clock.fixed(now, ZoneOffset.UTC), meters,
                com.beautica.booking.crypto.GuestCancelTokenCipherFixtures.testPageLinks("https://beautica.app"),
                new RegisteredBookingReminderSweep(bookingRepository, outboxService, inAppNotificationService),
                transactionManager, org.mockito.Mockito.mock(com.beautica.common.security.ReviewAccountWall.class), JobHeartbeatsTestSupport.heartbeats(watchState));
    }

    // ── phase 693 copy: provider line, optional address line, one reminder per visit ──────────

    @Test
    @DisplayName("phase 435: an independent master's reminder names the master and their own address")
    void should_renderMasterVariantWithOwnAddress_when_independentMasterHasAddress() {
        // Arrange
        Booking booking = guestBooking("+380501111111", MIDDAY_KYIV.plus(Duration.ofHours(2)),
                MIDDAY_KYIV.minus(Duration.ofDays(1)));
        booking.getMaster().getUser().setStreet("Хуторівка");
        booking.getMaster().getUser().setBuildingNo("40А");
        when(bookingRepository.findGuestBookingsForTwoHourReminder(any(), any(), anyBoolean(), any()))
                .thenReturn(List.of(booking));

        // Act
        jobAt(MIDDAY_KYIV).sweepTwoHour();

        // Assert
        assertThat(publishedEvent().reminders()).singleElement().satisfies(r -> assertThat(r.text()).isEqualTo(
                GuestMessageExpectedCopy.reminder2h(booking.getStartsAt(), "Марія Левченко", "Хуторівка 40А")));
    }

    @Test
    @DisplayName("phase 435: a salon booking's reminder names the salon, the performing master and the SALON address")
    void should_renderSalonVariantWithSalonAddress_when_bookingHasSalon() {
        // Arrange — the master's own address must NOT be used for a salon booking
        Salon salon = Salon.builder().id(UUID.randomUUID()).name("Beauty Room").street("Хрещатик").buildingNo("10")
                .isActive(true).build();
        Booking booking = guestBooking("+380501111111", MIDDAY_KYIV.plus(Duration.ofHours(2)),
                MIDDAY_KYIV.minus(Duration.ofDays(1)), salon);
        booking.getMaster().getUser().setStreet("Хуторівка");
        when(bookingRepository.findGuestBookingsForTwoHourReminder(any(), any(), anyBoolean(), any()))
                .thenReturn(List.of(booking));

        // Act
        jobAt(MIDDAY_KYIV).sweepTwoHour();

        // Assert
        assertThat(publishedEvent().reminders()).singleElement().satisfies(r -> assertThat(r.text()).isEqualTo(
                GuestMessageExpectedCopy.reminder2h(booking.getStartsAt(), "Beauty Room, Марія Левченко", "Хрещатик 10")));
    }

    @Test
    @DisplayName("phase 693: a salon with no address drops the address line; provider line breaks are flattened")
    void should_dropAddressLineAndFlattenSalonName_when_salonHasNoAddress() {
        // Arrange
        Salon salon = Salon.builder().id(UUID.randomUUID()).name("Beauty\nRoom").street("  ").isActive(true).build();
        Booking booking = guestBooking("+380501111111", MIDDAY_KYIV.plus(Duration.ofHours(2)),
                MIDDAY_KYIV.minus(Duration.ofDays(1)), salon);
        when(bookingRepository.findGuestBookingsForTwoHourReminder(any(), any(), anyBoolean(), any()))
                .thenReturn(List.of(booking));

        // Act
        jobAt(MIDDAY_KYIV).sweepTwoHour();

        // Assert
        assertThat(publishedEvent().reminders()).singleElement().satisfies(r -> assertThat(r.text()).isEqualTo(
                GuestMessageExpectedCopy.reminder2h(booking.getStartsAt(), "Beauty Room, Марія Левченко", null)));
    }

    @Test
    @DisplayName("phase 693: a three-service visit gets ONE reminder with the first service's time and no «та ще»")
    void should_remindOnceWithFirstServiceTime_when_threeServiceVisitDue() {
        // Arrange — due rows deliberately out of order; the earliest one leads
        UUID appointmentId = UUID.randomUUID();
        var header = com.beautica.booking.entity.Appointment.builder().id(appointmentId).build();
        List<Booking> items = java.util.stream.IntStream.of(10, 0, 5)
                .mapToObj(offset -> guestBooking("+380501111111",
                        MIDDAY_KYIV.plus(Duration.ofHours(2)).plus(Duration.ofMinutes(offset)),
                        MIDDAY_KYIV.minus(Duration.ofDays(1))))
                .toList();
        items.forEach(item -> item.setAppointment(header));
        when(bookingRepository.findGuestBookingsForTwoHourReminder(any(), any(), anyBoolean(), any()))
                .thenReturn(items);

        // Act
        jobAt(MIDDAY_KYIV).sweepTwoHour();

        // Assert
        assertThat(publishedEvent().reminders()).singleElement().satisfies(r -> assertThat(r.text())
                .isEqualTo(GuestMessageExpectedCopy.reminder2h(
                        items.get(1).getStartsAt(), "Марія Левченко", null))
                .doesNotContain("та ще", "Манікюр"));
    }

    @Test
    @DisplayName("phase 693: a sealed-token reminder renders the address (no note) and NO cancel link")
    void should_omitCancelLine_when_tokenSealed() {
        // Arrange
        Salon salon = Salon.builder().id(UUID.randomUUID()).name("Beauty Room").street("Хрещатик").buildingNo("10")
                .locationNote("вхід з двору").isActive(true).build();
        Booking booking = guestBooking("+380501111111", MIDDAY_KYIV.plus(Duration.ofHours(2)),
                MIDDAY_KYIV.minus(Duration.ofDays(1)), salon);
        org.springframework.test.util.ReflectionTestUtils.setField(booking, "id", UUID.randomUUID());
        booking.attachSealedCancelToken(CIPHER.seal(booking.getCancelToken(),
                com.beautica.booking.crypto.GuestCancelTokenCipher.Row.booking(booking.getId())));
        when(bookingRepository.findGuestBookingsForTwoHourReminder(any(), any(), anyBoolean(), any()))
                .thenReturn(List.of(booking));

        // Act
        jobAt(MIDDAY_KYIV).sweepTwoHour();

        // Assert
        assertThat(publishedEvent().reminders()).singleElement().satisfies(r -> assertThat(r.text()).isEqualTo(
                GuestMessageExpectedCopy.reminder2h(booking.getStartsAt(), "Beauty Room, Марія Левченко", "Хрещатик 10"))
                .doesNotContain("Скасувати", "/c/"));
    }

    @Test
    @DisplayName("phase 435: a visit reminder carries no link even when the VISIT header's token is sealed")
    void should_omitCancelLine_when_visitHeaderTokenSealed() {
        // Arrange
        UUID headerToken = UUID.randomUUID();
        Booking lead = guestBooking("+380501111111", MIDDAY_KYIV.plus(Duration.ofHours(2)),
                MIDDAY_KYIV.minus(Duration.ofDays(1)));
        UUID headerId = UUID.randomUUID();
        lead.setAppointment(com.beautica.booking.entity.Appointment.builder().id(headerId)
                .cancelToken(headerToken).cancelTokenSealed(CIPHER.seal(headerToken,
                        com.beautica.booking.crypto.GuestCancelTokenCipher.Row.appointment(headerId))).build());
        when(bookingRepository.findGuestBookingsForTwoHourReminder(any(), any(), anyBoolean(), any()))
                .thenReturn(List.of(lead));

        // Act
        jobAt(MIDDAY_KYIV).sweepTwoHour();

        // Assert
        assertThat(publishedEvent().reminders()).singleElement().satisfies(r -> assertThat(r.text())
                .doesNotContain("Скасувати", "/c/", headerToken.toString()));
    }

    private static final com.beautica.booking.crypto.GuestCancelTokenCipher CIPHER =
            com.beautica.booking.crypto.GuestCancelTokenCipherFixtures.testCipher();

    private GuestRemindersDueEvent publishedEvent() {
        ArgumentCaptor<GuestRemindersDueEvent> captor = ArgumentCaptor.forClass(GuestRemindersDueEvent.class);
        verify(events).publishEvent(captor.capture());
        return captor.getValue();
    }

    private static Booking guestBooking(String phone, Instant startsAt, Instant createdAt) {
        return guestBooking(phone, startsAt, createdAt, null);
    }

    private static Booking guestBooking(String phone, Instant startsAt, Instant createdAt, Salon salon) {
        User user = new User("m@beautica.test", "x", com.beautica.auth.Role.SALON_MASTER, "Марія", "Левченко", null);
        Master master = Master.builder().user(user).isActive(true).build();
        ServiceDefinition def = ServiceDefinition.builder()
                .name("Манікюр").baseDurationMinutes(60).bufferMinutesAfter(0)
                .basePrice(new BigDecimal("350.00")).build();
        MasterServiceAssignment msa = MasterServiceAssignment.builder()
                .master(master).serviceDefinition(def).isActive(true).build();
        OffsetDateTime start = OffsetDateTime.ofInstant(startsAt, ZoneOffset.UTC);
        Booking booking = Booking.guestBooking(master, msa, salon, start, start.plusHours(1),
                new BigDecimal("350.00"), null, 60, 0, "Олена", "Коваль", phone, null);
        setCreatedAt(booking, createdAt);
        return booking;
    }

    private static void setCreatedAt(Booking booking, Instant createdAt) {
        try {
            Field field = AuditableEntity.class.getDeclaredField("createdAt");
            field.setAccessible(true);
            field.set(booking, createdAt);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }
}
