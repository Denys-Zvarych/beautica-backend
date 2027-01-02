package com.beautica.booking.job;

import com.beautica.common.observability.JobHeartbeatsTestSupport;
import com.beautica.booking.GuestMessageExpectedCopy;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.beautica.booking.entity.Appointment;
import com.beautica.booking.entity.Booking;
import com.beautica.booking.event.GuestRemindersDueEvent;
import com.beautica.booking.repository.BookingRepository;
import com.beautica.config.BookingSmsProperties;
import com.beautica.notification.service.NotificationOutboxService;
import com.beautica.notification.service.ReminderKind;
import com.beautica.master.entity.Master;
import com.beautica.notification.sms.SmsService;
import com.beautica.service.entity.MasterServiceAssignment;
import com.beautica.service.entity.ServiceDefinition;
import com.beautica.user.User;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;

import java.lang.reflect.Field;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static com.beautica.booking.repository.ReminderFeedTargetFixtures.reminderFeedTarget;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("BookingReminderJob — hourly 24h reminder sweep")
class BookingReminderJobTest {

    @Mock private BookingRepository bookingRepository;
    @Mock private org.springframework.transaction.PlatformTransactionManager transactionManager;
    @Mock private ApplicationEventPublisher events;
    @Mock private NotificationOutboxService outboxService;
    @Mock private com.beautica.common.security.ReviewAccountWall wall;
    @Mock private com.beautica.notification.inapp.service.InAppNotificationService inAppNotificationService;

    private BookingReminderJob job;
    private final com.beautica.common.observability.WatchState watchState =
            org.mockito.Mockito.mock(com.beautica.common.observability.WatchState.class);
    private io.micrometer.core.instrument.simple.SimpleMeterRegistry meters;
    private ListAppender<ILoggingEvent> logAppender;
    private Logger jobLogger;

    @BeforeEach
    void setUp() {
        Clock clock = Clock.fixed(OffsetDateTime.parse("2026-06-01T10:00:00Z").toInstant(), ZoneOffset.UTC);
        meters = new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        job = new BookingReminderJob(bookingRepository, new BookingSmsProperties(), events, clock,
                meters, com.beautica.booking.crypto.GuestCancelTokenCipherFixtures.testPageLinks("https://beautica.app"),
                new RegisteredBookingReminderSweep(bookingRepository, outboxService, inAppNotificationService),
                transactionManager, wall, JobHeartbeatsTestSupport.heartbeats(watchState));
        logAppender = new ListAppender<>();
        logAppender.start();
        jobLogger = (Logger) LoggerFactory.getLogger(BookingReminderJob.class);
        jobLogger.addAppender(logAppender);
        // Default: this instance WINS every claim (echoes back what it asked for). Tests of the lost-race
        // path re-stub these. Booking ids are null in these POJO fixtures, which the echo preserves.
        lenient().when(bookingRepository.claimRemindersByIds(any()))
                .thenAnswer(inv -> new ArrayList<>((java.util.Collection<UUID>) inv.getArgument(0)));
        lenient().when(bookingRepository.claimRegisteredRemindersByIds(any()))
                .thenAnswer(inv -> new ArrayList<>((java.util.Collection<UUID>) inv.getArgument(0)));
        lenient().when(bookingRepository.claimVisitRemindersByAppointmentIds(any()))
                .thenAnswer(inv -> new ArrayList<>((java.util.Collection<UUID>) inv.getArgument(0)));
    }

    @AfterEach
    void tearDown() {
        jobLogger.detachAppender(logAppender);
        logAppender.stop();
    }

    @Test
    @DisplayName("should publish one reminder per due booking and claim them via the native UPDATE, "
            + "without a redundant entity write")
    void should_publishRemindersAndMark_when_bookingsDue() {
        Booking b1 = guestBooking("+380501111113");
        Booking b2 = guestBooking("+380502222223");
        when(bookingRepository.findGuestBookingsForReminder(any(), any(), anyBoolean())).thenReturn(List.of(b1, b2));

        job.sendReminders();

        assertThat(publishedEvent().reminders())
                .extracting(GuestRemindersDueEvent.GuestReminderSms::phoneE164)
                .containsExactly("+380501111113", "+380502222223");
        verify(bookingRepository).claimRemindersByIds(org.mockito.ArgumentMatchers.argThat(ids -> ids.size() == 2));
        // The native claim persists reminder_sent; the entity flag is deliberately NOT touched, so
        // Hibernate's dirty check issues no second UPDATE per row at commit.
        assertThat(b1.isReminderSent()).isFalse();
        assertThat(b2.isReminderSent()).isFalse();
    }

    @Test
    @DisplayName("B589 (GST-89): a review provider's guest booking is claimed but never reminded")
    void should_publishNoReminder_when_providerIsAReviewAccount() {
        Booking b1 = guestBooking("+380501111113");
        when(bookingRepository.findGuestBookingsForReminder(any(), any(), anyBoolean())).thenReturn(List.of(b1));
        when(wall.isReviewProvider(any(com.beautica.master.entity.Master.class))).thenReturn(true);

        job.sendReminders();

        verifyNoInteractions(events);
    }

    /**
     * The rows come from {@code findGuestBookingsForReminder} inside this same {@code @Transactional}
     * method, so they are managed and Hibernate's dirty check flushes {@code reminderSent} at commit. The
     * explicit {@code saveAll} only added a merge pass over entities already in the persistence context.
     * Asserting its ABSENCE (rather than deleting the old assertion silently) keeps the reasoning visible:
     * re-adding it must be a deliberate act, and the flag assertions above still pin the behaviour that
     * matters.
     */
    @Test
    @DisplayName("should not re-save managed rows — dirty checking flushes reminderSent at commit")
    void should_notCallSaveAll_when_bookingsDue() {
        when(bookingRepository.findGuestBookingsForReminder(any(), any(), anyBoolean()))
                .thenReturn(List.of(guestBooking("+380501111113")));

        job.sendReminders();

        verify(bookingRepository, never()).saveAll(any());
    }

    @Test
    @DisplayName("should publish nothing and not save when nothing is due (already-reminded excluded by query)")
    void should_doNothing_when_noBookingsDue() {
        when(bookingRepository.findGuestBookingsForReminder(any(), any(), anyBoolean())).thenReturn(List.of());

        job.sendReminders();

        verifyNoInteractions(events);
        verify(bookingRepository, times(0)).saveAll(any());
    }

    /**
     * The audit trail after a lost batch. {@code due.size()} alone cannot distinguish a whole batch from
     * a half-delivered one: BE-7 dedup means an N-item visit contributes N rows but exactly ONE reminder,
     * and a render failure silently drops a reminder without moving the row count either. So a sweep that
     * dispatched 2 of 3 and one that dispatched 3 of 3 logged the identical line — and since the flags are
     * committed regardless, the log was the only surviving evidence. This fixture is deliberately shaped so
     * the two numbers DIVERGE (3 rows → 2 reminders); asserting a row count here would pass on either.
     */
    @Test
    @DisplayName("the sweep must log the DISPATCHED reminder count, not the dedup-inflated row count")
    void should_logTheDispatchedReminderCount_when_aVisitDedupesRows() {
        UUID appointmentId = UUID.randomUUID();
        Booking single = guestBooking("+380501111113");
        Booking visitItem1 = guestBooking("+380502222223");
        Booking visitItem2 = guestBooking("+380502222223");
        visitItem1.setAppointment(Appointment.builder().id(appointmentId).build());
        visitItem2.setAppointment(Appointment.builder().id(appointmentId).build());
        when(bookingRepository.findGuestBookingsForReminder(any(), any(), anyBoolean()))
                .thenReturn(List.of(single, visitItem1, visitItem2));

        job.sendReminders();

        assertThat(publishedEvent().reminders())
                .as("fixture sanity: 3 due rows must collapse to 2 reminders, or the counts cannot diverge")
                .hasSize(2);
        assertThat(logAppender.list)
                .as("a line reporting only rows reads identically whether the batch went out whole or not")
                .anySatisfy(e -> assertThat(e.getFormattedMessage())
                        .contains("2 dispatched")
                        .contains("3 due rows"));
    }

    /**
     * Pins backend-perf MEDIUM at its structural seam: the job no longer holds an {@link SmsService} at
     * all, so no blocking Turbosms call can exist inside its {@code @Transactional} sweep whatever a
     * future edit does to the loop body. Delivery is the after-commit dispatcher's job.
     */
    @Test
    @DisplayName("the transactional sweep must hold no SMS sender — sending cannot happen inside the transaction")
    void should_holdNoSmsSender_when_theJobIsWired() {
        assertThat(BookingReminderJob.class.getDeclaredFields())
                .as("an SmsService field would put a blocking provider call back inside the transaction")
                .extracting(Field::getType)
                .doesNotContain(SmsService.class);
    }

    /**
     * Pins the at-most-once contract. The flag must already be set when the event is published, because
     * the publish rides the SAME commit: the dispatcher can therefore only ever attempt a send for a
     * booking durably marked as reminded. Flag the other way round (publish, then set) and a crash
     * between commit and dispatch re-sends the whole batch on the next tick.
     */
    @Test
    @DisplayName("the claim must precede the hand-off, so a lost dispatch never duplicates")
    void should_markReminderSentBeforePublishing_when_bookingsDue() {
        Booking due = guestBooking("+380501111113");
        when(bookingRepository.findGuestBookingsForReminder(any(), any(), anyBoolean())).thenReturn(List.of(due));
        List<String> order = new ArrayList<>();
        doAnswer(inv -> {
            order.add("claim");
            return new ArrayList<>((java.util.Collection<UUID>) inv.getArgument(0));
        }).when(bookingRepository).claimRemindersByIds(any());
        doAnswer(inv -> order.add("publish")).when(events).publishEvent(any(Object.class));

        job.sendReminders();

        assertThat(order).containsExactly("claim", "publish");
    }

    @Test
    @DisplayName("should remind nobody and flag nothing when another instance already claimed the rows")
    void should_remindNobody_when_anotherInstanceWonTheClaim() {
        Booking single = guestBooking("+380501111113");
        Booking visitItem = guestBooking("+380502222223");
        visitItem.setAppointment(Appointment.builder().id(UUID.randomUUID()).build());
        when(bookingRepository.findGuestBookingsForReminder(any(), any(), anyBoolean())).thenReturn(List.of(single, visitItem));
        org.mockito.Mockito.doReturn(List.of()).when(bookingRepository).claimRemindersByIds(any());
        org.mockito.Mockito.doReturn(List.of()).when(bookingRepository).claimVisitRemindersByAppointmentIds(any());

        job.sendReminders();

        verifyNoInteractions(events);
        assertThat(single.isReminderSent()).as("the losing instance must not touch the flag").isFalse();
    }

    @Test
    @DisplayName("the reminder SMS must not expand a {time} placeholder that arrived inside a provider value")
    void should_notExpandAPlaceholderThatArrivedAsAValue_when_aMasterNameContainsOne() {
        // Provider text is only ever a VALUE (single pass): chained String.replace would re-scan the name it had
        // just written and fabricate a second, provider-positioned time inside platform copy.
        Booking due = guestBooking("+380501111113");
        due.getMaster().getUser().setLastName("Левченко {time}");
        when(bookingRepository.findGuestBookingsForReminder(any(), any(), anyBoolean())).thenReturn(List.of(due));

        job.sendReminders();

        assertThat(publishedEvent().reminders().get(0).text())
                .as("the literal braces from the DATA must survive as text, never be expanded")
                .contains("Марія Левченко {time}")
                .as("the real time appears exactly once, where the TEMPLATE puts it")
                .containsOnlyOnce("10:00");
    }

    private GuestRemindersDueEvent publishedEvent() {
        ArgumentCaptor<Object> captor = ArgumentCaptor.forClass(Object.class);
        verify(events).publishEvent(captor.capture());
        assertThat(captor.getValue()).isInstanceOf(GuestRemindersDueEvent.class);
        return (GuestRemindersDueEvent) captor.getValue();
    }

    // ── phase 413 D4 (after 412) — walk-ins in the 24h sweep ─────────────────────────────────

    @Test
    @DisplayName("should select LINK guests only when the walk-in SMS gate is off")
    void should_excludeWalkIns_when_smsGateOff() {
        when(bookingRepository.findGuestBookingsForReminder(any(), any(), anyBoolean())).thenReturn(List.of());

        job.sendReminders();

        verify(bookingRepository).findGuestBookingsForReminder(any(), any(), org.mockito.ArgumentMatchers.eq(false));
    }

    @Test
    @DisplayName("should include walk-ins when the walk-in SMS gate is on, naming no service at all")
    void should_includeWalkInsWithNoServiceName_when_smsGateOn() {
        BookingSmsProperties properties = new BookingSmsProperties();
        properties.getSms().setEnabled(true);
        job = new BookingReminderJob(bookingRepository, properties, events,
                Clock.fixed(OffsetDateTime.parse("2026-06-01T10:00:00Z").toInstant(), ZoneOffset.UTC),
                new io.micrometer.core.instrument.simple.SimpleMeterRegistry(), com.beautica.booking.crypto.GuestCancelTokenCipherFixtures.testPageLinks("https://beautica.app"),
                new RegisteredBookingReminderSweep(bookingRepository, outboxService, inAppNotificationService),
                transactionManager, org.mockito.Mockito.mock(com.beautica.common.security.ReviewAccountWall.class), JobHeartbeatsTestSupport.heartbeats());
        Booking walkIn = walkInBooking("+380503333335", "Акція! пишіть на example.test");
        when(bookingRepository.findGuestBookingsForReminder(any(), any(), org.mockito.ArgumentMatchers.eq(true)))
                .thenReturn(List.of(walkIn));

        job.sendReminders();

        GuestRemindersDueEvent.GuestReminderSms sms = publishedEvent().reminders().get(0);
        assertThat(sms.phoneE164()).isEqualTo("+380503333335");
        assertThat(sms.text())
                .isEqualTo(GuestMessageExpectedCopy.reminder24h(
                        walkIn.getStartsAt(), "Марія Левченко", null, null))
                .doesNotContain("Манікюр", "example.test");
    }

    @Test
    @DisplayName("phase 693: a long salon reminder drops the salon name, keeps the capped master and address")
    void should_dropSalonKeepMasterAndAddress_when_valuesAreLong() {
        // Arrange — salon 60, master 2×30, address 100, plus the link
        Booking booking = longSalonBooking("п".repeat(100));
        when(bookingRepository.findGuestBookingsForReminder(any(), any(), anyBoolean())).thenReturn(List.of(booking));

        // Act
        job.sendReminders();

        // Assert
        assertThat(publishedEvent().reminders().get(0).text()).isEqualTo(GuestMessageExpectedCopy.reminder24h(
                booking.getStartsAt(), "Олександра" + "а".repeat(20) + " Левченко…", "вулиця " + "Х".repeat(52) + "…",
                "https://beautica.app/c/" + booking.getCancelToken().value()));
    }

    @Test
    @DisplayName("phase 693: a salon reminder renders the exact copy — «salon, master», address without the note")
    void should_renderExactSalonReminder_when_salonHasAddressAndNote() {
        // Arrange
        User user = new User("m@beautica.test", "x", com.beautica.auth.Role.SALON_MASTER, "Марія", "Левченко", null);
        Master master = Master.builder().user(user).isActive(true).build();
        ServiceDefinition def = ServiceDefinition.builder()
                .name("Манікюр").baseDurationMinutes(60).bufferMinutesAfter(0)
                .basePrice(new BigDecimal("350.00")).build();
        MasterServiceAssignment msa = MasterServiceAssignment.builder()
                .master(master).serviceDefinition(def).isActive(true).build();
        com.beautica.salon.entity.Salon salon = com.beautica.salon.entity.Salon.builder().id(UUID.randomUUID())
                .name("Beauty Room").street("Хрещатик").buildingNo("10").locationNote("вхід з двору")
                .isActive(true).build();
        Booking booking = sealed(Booking.guestBooking(master, msa, salon,
                OffsetDateTime.parse("2026-06-02T14:00:00+03:00"), OffsetDateTime.parse("2026-06-02T15:00:00+03:00"),
                new BigDecimal("350.00"), null, 60, 0, "Олена", "Коваль", "+380501111113", null));
        when(bookingRepository.findGuestBookingsForReminder(any(), any(), anyBoolean())).thenReturn(List.of(booking));

        // Act
        job.sendReminders();

        // Assert
        assertThat(publishedEvent().reminders().get(0).text()).isEqualTo(GuestMessageExpectedCopy.reminder24h(
                booking.getStartsAt(), "Beauty Room, Марія Левченко", "Хрещатик 10",
                "https://beautica.app/c/" + booking.getCancelToken().value()));
    }

    private static Booking longSalonBooking(String locationNote) {
        User user = new User("m@beautica.test", "x", com.beautica.auth.Role.SALON_MASTER,
                "Олександра" + "а".repeat(20), "Левченко" + "о".repeat(22), null);
        Master master = Master.builder().user(user).isActive(true).build();
        ServiceDefinition def = ServiceDefinition.builder()
                .name("Манікюр " + "м".repeat(52)).baseDurationMinutes(60).bufferMinutesAfter(0)
                .basePrice(new BigDecimal("350.00")).build();
        MasterServiceAssignment msa = MasterServiceAssignment.builder()
                .master(master).serviceDefinition(def).isActive(true).build();
        com.beautica.salon.entity.Salon salon = com.beautica.salon.entity.Salon.builder().id(UUID.randomUUID())
                .name("Студія " + "С".repeat(53)).street("вулиця " + "Х".repeat(93)).buildingNo("10")
                .locationNote(locationNote).isActive(true).build();
        return sealed(Booking.guestBooking(master, msa, salon,
                OffsetDateTime.parse("2026-06-02T10:00:00+03:00"), OffsetDateTime.parse("2026-06-02T11:00:00+03:00"),
                new BigDecimal("350.00"), null, 60, 0, "Олена", "Коваль", "+380501111113", null));
    }

    private static Booking sealed(Booking booking) {
        org.springframework.test.util.ReflectionTestUtils.setField(booking, "id", UUID.randomUUID());
        booking.attachSealedCancelToken(com.beautica.booking.crypto.GuestCancelTokenCipherFixtures.testCipher()
                .seal(booking.getCancelToken(),
                        com.beautica.booking.crypto.GuestCancelTokenCipher.Row.booking(booking.getId())));
        return booking;
    }

    @Test
    @DisplayName("audit-fix cycle 2: a URL-like master name is dropped from the reminder (independent + salon)")
    void should_omitMasterName_when_masterNameIsUrlLike() {
        // Arrange
        User user = new User("m@beautica.test", "x", com.beautica.auth.Role.SALON_MASTER, "t.me/promo", "Знижки", null);
        Master master = Master.builder().user(user).isActive(true).build();
        ServiceDefinition def = ServiceDefinition.builder()
                .name("Манікюр").baseDurationMinutes(60).bufferMinutesAfter(0)
                .basePrice(new BigDecimal("350.00")).build();
        MasterServiceAssignment msa = MasterServiceAssignment.builder()
                .master(master).serviceDefinition(def).isActive(true).build();
        com.beautica.salon.entity.Salon salon = com.beautica.salon.entity.Salon.builder().id(UUID.randomUUID())
                .name("Beauty Room").isActive(true).build();
        OffsetDateTime start = OffsetDateTime.parse("2026-06-02T10:00:00+03:00");
        Booking independent = Booking.guestBooking(master, msa, null, start, start.plusHours(1),
                new BigDecimal("350.00"), null, 60, 0, "Олена", "Коваль", "+380501111113", null);
        Booking atSalon = Booking.guestBooking(master, msa, salon, start, start.plusHours(1),
                new BigDecimal("350.00"), null, 60, 0, "Олена", "Коваль", "+380502222223", null);
        when(bookingRepository.findGuestBookingsForReminder(any(), any(), anyBoolean()))
                .thenReturn(List.of(independent, atSalon));

        // Act
        job.sendReminders();

        // Assert
        List<GuestRemindersDueEvent.GuestReminderSms> sms = publishedEvent().reminders();
        assertThat(sms).extracting(GuestRemindersDueEvent.GuestReminderSms::text)
                .noneMatch(text -> text.contains("t.me") || text.contains("Знижки"));
        assertThat(sms.get(0).text())
                .isEqualTo(GuestMessageExpectedCopy.reminder24h(start, null, null, null));
        assertThat(sms.get(1).text())
                .isEqualTo(GuestMessageExpectedCopy.reminder24h(start, "Beauty Room", null, null));
    }

    // ── phase 494: registered-client (APP) e-mail leg ────────────────────────────────────────────

    @Test
    @DisplayName("phase 494: due APP bookings are claimed on the 24h window and get one H24 outbox row each")
    void should_enqueueOneDayBeforeReminderPerClaimedBooking_when_registeredBookingsDue() {
        // Arrange
        UUID first = UUID.randomUUID();
        UUID second = UUID.randomUUID();
        when(bookingRepository.findRegisteredBookingsForReminder(any(), any(), any()))
                .thenReturn(List.of(candidate(first), candidate(second)));

        // Act
        job.sendReminders();

        // Assert
        verify(bookingRepository).findRegisteredBookingsForReminder(
                OffsetDateTime.parse("2026-06-02T09:00:00Z"), OffsetDateTime.parse("2026-06-02T11:00:00Z"),
                org.springframework.data.domain.Limit.of(BookingRepository.REGISTERED_DAY_BEFORE_REMINDER_BATCH_CAP));
        verify(bookingRepository).claimRegisteredRemindersByIds(List.of(first, second));
        verify(outboxService).enqueueBookingReminder(first, ReminderKind.H24, CLAIM_TICK);
        verify(outboxService).enqueueBookingReminder(second, ReminderKind.H24, CLAIM_TICK);
    }

    @Test
    @DisplayName("phase 495: every claimed APP booking goes to ONE bulk BOOKING_REMINDER feed write in the claim transaction")
    void should_writeFeedRowPerClaimedBooking_when_registeredBookingsClaimed() {
        // Arrange
        UUID first = UUID.randomUUID();
        UUID second = UUID.randomUUID();
        UUID clientId = UUID.randomUUID();
        UUID salonId = UUID.randomUUID();
        OffsetDateTime firstStart = OffsetDateTime.parse("2026-11-15T10:30:00Z");
        OffsetDateTime secondStart = OffsetDateTime.parse("2026-11-15T11:30:00Z");
        when(bookingRepository.findRegisteredBookingsForReminder(any(), any(), any()))
                .thenReturn(List.of(candidate(first), candidate(second)));
        when(bookingRepository.findReminderFeedTargetsByIds(List.of(first, second))).thenReturn(List.of(
                reminderFeedTarget(first, clientId, salonId, firstStart), reminderFeedTarget(second, clientId, null, secondStart)));

        // Act
        job.sendReminders();

        // Assert
        verify(inAppNotificationService).notifyBookingRemindersBulk(List.of(
                reminderFeedTarget(first, clientId, salonId, firstStart), reminderFeedTarget(second, clientId, null, secondStart)),
                com.beautica.notification.service.ReminderKind.H24);
        org.mockito.Mockito.verifyNoMoreInteractions(inAppNotificationService);
        verify(bookingRepository, never()).findAllById(any());
    }

    @Test
    @DisplayName("phase 494: the registered leg runs even when no guest booking is due (guest early return)")
    void should_runBothLegs_when_onlyRegisteredBookingsDue() {
        // Arrange
        UUID bookingId = UUID.randomUUID();
        when(bookingRepository.findRegisteredBookingsForReminder(any(), any(), any())).thenReturn(List.of(candidate(bookingId)));

        // Act
        job.sendReminders();

        // Assert
        verify(outboxService).enqueueBookingReminder(bookingId, ReminderKind.H24, CLAIM_TICK);
        verify(bookingRepository).findGuestBookingsForReminder(any(), any(), anyBoolean());
        verifyNoInteractions(events);
    }

    @Test
    @DisplayName("phase 494: a registered booking whose claim another instance won is not enqueued")
    void should_enqueueNothing_when_registeredClaimLost() {
        // Arrange
        UUID bookingId = UUID.randomUUID();
        when(bookingRepository.findRegisteredBookingsForReminder(any(), any(), any())).thenReturn(List.of(candidate(bookingId)));
        when(bookingRepository.claimRegisteredRemindersByIds(List.of(bookingId))).thenReturn(List.of());

        // Act
        job.sendReminders();

        // Assert
        verifyNoInteractions(outboxService);
        verifyNoInteractions(inAppNotificationService);
        verify(bookingRepository, never()).findReminderFeedTargetsByIds(any());
    }

    @Test
    @DisplayName("phase 494: no due registered booking → no claim and no outbox row")
    void should_notClaim_when_noRegisteredBookingDue() {
        // Act
        job.sendReminders();

        // Assert
        verify(bookingRepository, never()).claimRegisteredRemindersByIds(any());
        verifyNoInteractions(outboxService);
    }

    @Test
    @DisplayName("B522 audit-fix cycle 2: the registered 24 h leg throws → the guest 24 h reminder is still "
            + "published, the failure is counted and logged by class name only")
    void should_publishGuestReminder_when_registeredDayBeforeLegThrows() {
        // Arrange
        when(bookingRepository.findRegisteredBookingsForReminder(any(), any(), any()))
                .thenThrow(new IllegalStateException("secret +380501111113"));
        when(bookingRepository.findGuestBookingsForReminder(any(), any(), anyBoolean()))
                .thenReturn(List.of(guestBooking("+380501111113")));

        // Act
        job.sendReminders();

        // Assert
        assertThat(publishedEvent().reminders()).hasSize(1);
        assertThat(meters.counter(BookingReminderJob.REMINDER_METRIC, "type", "h24", "outcome",
                BookingReminderJob.OUTCOME_REGISTERED_FAILED).count()).isEqualTo(1.0);
        assertThat(logAppender.list).anySatisfy(e -> assertThat(e.getFormattedMessage())
                .contains("IllegalStateException").doesNotContain("secret").doesNotContain("+380"));
        // Phase 795 D4 — a run with a failed leg is not a finished run.
        org.mockito.Mockito.verifyNoInteractions(watchState);
        verifyNoInteractions(outboxService, inAppNotificationService);
    }

    @Test
    @DisplayName("B522 audit-fix cycle 2: the registered 24 h leg (claim + outbox) finishes BEFORE the job opens the "
            + "guest leg's transaction, and the job opens exactly one transaction (the guest leg's)")
    void should_runRegisteredLegOutsideGuestTransaction_when_dayBeforeSweepRuns() {
        // Arrange
        UUID bookingId = UUID.randomUUID();
        when(bookingRepository.findRegisteredBookingsForReminder(any(), any(), any()))
                .thenReturn(List.of(candidate(bookingId)));
        org.mockito.InOrder order = org.mockito.Mockito.inOrder(bookingRepository, outboxService, transactionManager);

        // Act
        job.sendReminders();

        // Assert
        order.verify(bookingRepository).claimRegisteredRemindersByIds(List.of(bookingId));
        order.verify(outboxService).enqueueBookingReminder(bookingId, ReminderKind.H24, CLAIM_TICK);
        order.verify(transactionManager).getTransaction(any());
        order.verify(bookingRepository).findGuestBookingsForReminder(any(), any(), anyBoolean());
        order.verify(transactionManager).commit(any());
        verify(transactionManager, times(1)).getTransaction(any());
    }

    @Test
    @DisplayName("B522 audit-fix cycle 2: the 24 h sweep is no longer @Transactional (the legs own their transactions)")
    void should_notBeTransactional_when_dayBeforeSweepDeclared() throws NoSuchMethodException {
        assertThat(BookingReminderJob.class.getMethod("sendReminders")
                .isAnnotationPresent(org.springframework.transaction.annotation.Transactional.class)).isFalse();
        assertThat(RegisteredBookingReminderSweep.class.getMethod("remindDayBefore", OffsetDateTime.class)
                .getAnnotation(org.springframework.transaction.annotation.Transactional.class).propagation())
                .isEqualTo(org.springframework.transaction.annotation.Propagation.REQUIRES_NEW);
    }

    /** The pinned sweep tick — the claim instant every enqueued row carries. */
    private static final java.time.Instant CLAIM_TICK = java.time.Instant.parse("2026-06-01T10:00:00Z");

    @Test
    @DisplayName("795: a run with both legs done is recorded as finished")
    void should_recordHeartbeat_when_bothLegsSucceed() {
        job.sendReminders();

        verify(watchState).countOk(org.mockito.ArgumentMatchers.eq("job:" + BookingReminderJob.HEARTBEAT_24H), any());
    }

    private static BookingRepository.RegisteredReminderCandidate candidate(UUID id) {
        return new RegisteredCandidate(id, OffsetDateTime.parse("2026-06-02T10:00:00Z"),
                OffsetDateTime.parse("2026-05-20T10:00:00Z").toInstant());
    }

    private record RegisteredCandidate(UUID id, OffsetDateTime startsAt, java.time.Instant createdAt)
            implements BookingRepository.RegisteredReminderCandidate {
        @Override public UUID getId() { return id; }
        @Override public OffsetDateTime getStartsAt() { return startsAt; }
        @Override public java.time.Instant getCreatedAt() { return createdAt; }
    }



    private Booking walkInBooking(String phone, String customServiceName) {
        User user = new User("m@beautica.test", "x", com.beautica.auth.Role.SALON_MASTER, "Марія", "Левченко", null);
        Master master = Master.builder().user(user).isActive(true).build();
        com.beautica.service.entity.ServiceType type = com.beautica.service.entity.ServiceType.builder()
                .nameUk("Манікюр класичний").build();
        ServiceDefinition def = ServiceDefinition.builder()
                .name(customServiceName).serviceType(type).baseDurationMinutes(60).bufferMinutesAfter(0)
                .basePrice(new BigDecimal("350.00")).build();
        MasterServiceAssignment msa = MasterServiceAssignment.builder()
                .master(master).serviceDefinition(def).isActive(true).build();
        return Booking.staffBooking(
                master, msa, null,
                OffsetDateTime.parse("2026-06-02T10:00:00+03:00"),
                OffsetDateTime.parse("2026-06-02T11:00:00+03:00"),
                new BigDecimal("350.00"), null, 60, 0, "Олена", "Коваль", phone, UUID.randomUUID());
    }

    private Booking guestBooking(String phone) {
        return guestBooking(phone, "Манікюр");
    }

    private Booking guestBooking(String phone, String serviceName) {
        User user = new User("m@beautica.test", "x", com.beautica.auth.Role.SALON_MASTER, "Марія", "Левченко", null);
        Master master = Master.builder().user(user).isActive(true).build();
        ServiceDefinition def = ServiceDefinition.builder()
                .name(serviceName).baseDurationMinutes(60).bufferMinutesAfter(0)
                .basePrice(new BigDecimal("350.00")).build();
        MasterServiceAssignment msa = MasterServiceAssignment.builder()
                .master(master).serviceDefinition(def).isActive(true).build();
        return Booking.guestBooking(
                master, msa, null,
                OffsetDateTime.parse("2026-06-02T10:00:00+03:00"),
                OffsetDateTime.parse("2026-06-02T11:00:00+03:00"),
                new BigDecimal("350.00"), null, 60, 0, "Олена", "Коваль", phone, null);
    }
}
