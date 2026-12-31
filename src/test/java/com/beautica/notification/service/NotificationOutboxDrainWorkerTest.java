package com.beautica.notification.service;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.beautica.booking.entity.Booking;
import com.beautica.booking.repository.BookingRepository;
import com.beautica.notification.crypto.OutboxPayloadCipher;
import com.beautica.notification.entity.NotificationOutboxEntry;
import com.beautica.notification.entity.OutboxEventType;
import com.beautica.notification.entity.OutboxStatus;
import com.beautica.notification.inapp.push.InAppPushDispatcher;
import com.beautica.notification.repository.NotificationOutboxRepository;
import tools.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.mockito.Spy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.slf4j.LoggerFactory;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Unit tests for {@link NotificationOutboxDrainWorker}.
 *
 * <p><strong>Coverage note — {@code dispatchAll()} propagation contract:</strong>
 * The {@code dispatchAll()} method is annotated with
 * {@code @Transactional(propagation = Propagation.NOT_SUPPORTED)} so that SMTP
 * delivery runs outside any active database transaction. This propagation
 * behaviour cannot be exercised by a plain Mockito unit test because there is no
 * Spring transaction infrastructure present. It is verified end-to-end by the
 * Spring context integration test
 * {@code NotificationOutboxIntegrationTest#drain_to_SENT}, which loads the full
 * application context with a real PostgreSQL container and asserts that SMTP
 * dispatch occurs without a surrounding DB transaction.
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("NotificationOutboxDrainWorker — unit")
class NotificationOutboxDrainWorkerTest {

    @Mock
    private NotificationOutboxRepository outboxRepository;

    @Mock
    private NotificationService notificationService;

    @Mock
    private BookingRepository bookingRepository;

    /**
     * Stubbed to the identity visit ({@code BookingVisit.single(booking)}) in {@link #wireself()},
     * which is exactly what the real resolver returns for a booking with no appointment — the
     * single-service shape every test here uses. Multi-service hydration is the resolver's own
     * responsibility and is covered by {@code BookingVisitResolverTest}.
     */
    @Mock
    private BookingVisitResolver visitResolver;

    @Mock
    private ObjectMapper objectMapper;

    @Mock
    private OutboxPayloadCipher cipher;

    @Mock
    private InAppPushDispatcher inAppPushDispatcher;

    @Spy
    private MeterRegistry meterRegistry = new SimpleMeterRegistry();

    @Mock
    private RequestDecisionLoader requestDecisionLoader;

    @Mock
    private com.beautica.notification.telegram.account.TelegramAccountDispatcher telegramDispatcher;

    @InjectMocks
    private NotificationOutboxDrainWorker worker;

    // Shared real mapper — avoids repeated construction overhead across tests that need real JSON.
    private static final ObjectMapper REAL_MAPPER = tools.jackson.databind.json.JsonMapper.builderWithJackson2Defaults().build();

    @BeforeEach
    void wireself() {
        // The `self` field is a @Lazy @Autowired self-proxy reference used so drain() calls
        // the phase methods through the Spring AOP proxy. In unit tests there is no proxy,
        // so we point `self` directly at the worker instance so drain() operates correctly.
        ReflectionTestUtils.setField(worker, "self", worker);
        lenient().when(visitResolver.resolve(any(Booking.class), anyMap()))
                .thenAnswer(inv -> BookingVisit.single(inv.getArgument(0)));
        lenient().when(requestDecisionLoader.load(any())).thenReturn(RequestDecisionLoader.Snapshot.EMPTY);
    }

    private final Logger workerLogger = (Logger) LoggerFactory.getLogger(NotificationOutboxDrainWorker.class);
    private final ListAppender<ILoggingEvent> logAppender = new ListAppender<>();

    @BeforeEach
    void attachLogAppender() {
        logAppender.start();
        workerLogger.addAppender(logAppender);
    }

    @AfterEach
    void detachLogAppender() {
        workerLogger.detachAppender(logAppender);
    }

    // ── Helper ────────────────────────────────────────────────────────────────

    private NotificationOutboxEntry entry(OutboxEventType type, int attempts, String payload, UUID aggregateId) {
        NotificationOutboxEntry e = new NotificationOutboxEntry();
        e.setEventType(type);
        e.setAttempts(attempts);
        e.setStatus(OutboxStatus.PENDING);
        e.setAggregateId(aggregateId);
        e.setPayload(payload);
        return e;
    }

    // ── Test 1: NEW_BOOKING dispatches to notifyNewBooking ────────────────────

    @Test
    @DisplayName("notifyNewBooking is called and status set to SENT when NEW_BOOKING entry processed")
    void should_callNotifyNewBooking_when_newBookingEntryProcessed() {
        UUID bookingId = UUID.randomUUID();
        NotificationOutboxEntry outboxEntry = entry(OutboxEventType.NEW_BOOKING, 0, null, bookingId);
        Booking booking = mock(Booking.class);

        when(outboxRepository.claimPendingBatch(50)).thenReturn(List.of(outboxEntry));
        when(booking.getId()).thenReturn(bookingId);
        when(bookingRepository.findAllByIdsWithGraph(anyList())).thenReturn(List.of(booking));

        worker.drain();

        verify(notificationService, times(1)).notifyNewBooking(BookingVisit.single(booking));
        assertThat(outboxEntry.getStatus()).isEqualTo(OutboxStatus.SENT);
    }

    // ── Phase 339: INAPP_PUSH dispatches to InAppPushDispatcher ───────────────

    private static InAppPushDispatcher.PushPlan plan() {
        return new InAppPushDispatcher.PushPlan(UUID.randomUUID(), "T", "B", Map.of(), List.of());
    }

    @Test
    @DisplayName("INAPP_PUSH ids are pre-loaded in ONE prepare call, the plan is dispatched, the entry ends SENT, "
            + "and the aggregate_id is never fed to the booking pre-load")
    void should_callInAppPushDispatcher_when_inAppPushEntryProcessed() {
        UUID feedRowId = UUID.randomUUID();
        NotificationOutboxEntry outboxEntry = entry(OutboxEventType.INAPP_PUSH, 0, null, feedRowId);
        InAppPushDispatcher.PushPlan plan = plan();

        when(outboxRepository.claimPendingBatch(50)).thenReturn(List.of(outboxEntry));
        when(bookingRepository.findAllByIdsWithGraph(org.mockito.ArgumentMatchers.argThat(ids -> ids.isEmpty())))
                .thenReturn(List.of());
        when(inAppPushDispatcher.prepare(List.of(feedRowId))).thenReturn(Map.of(feedRowId, plan));

        worker.drain();

        verify(inAppPushDispatcher, times(1)).dispatch(plan);
        assertThat(outboxEntry.getStatus()).isEqualTo(OutboxStatus.SENT);
        verifyNoInteractions(notificationService);
    }

    @Test
    @DisplayName("INAPP_PUSH with no plan (row gone/read, recipient gone or token-less) is a D8 skip: SENT, no FCM hand-off")
    void should_markSentWithoutDispatch_when_noPlanForPushEntry() {
        UUID feedRowId = UUID.randomUUID();
        NotificationOutboxEntry outboxEntry = entry(OutboxEventType.INAPP_PUSH, 0, null, feedRowId);

        when(outboxRepository.claimPendingBatch(50)).thenReturn(List.of(outboxEntry));
        when(bookingRepository.findAllByIdsWithGraph(anyList())).thenReturn(List.of());
        when(inAppPushDispatcher.prepare(any())).thenReturn(Map.of());

        worker.drain();

        verify(inAppPushDispatcher, never()).dispatch(any());
        assertThat(outboxEntry.getStatus()).isEqualTo(OutboxStatus.SENT);
        assertThat(outboxEntry.getAttempts()).isZero();
    }

    @Test
    @DisplayName("INAPP_PUSH whose dispatch throws is retried (PENDING, attempts+1), never lost")
    void should_retryInAppPush_when_dispatcherThrows() {
        UUID feedRowId = UUID.randomUUID();
        NotificationOutboxEntry outboxEntry = entry(OutboxEventType.INAPP_PUSH, 0, null, feedRowId);
        InAppPushDispatcher.PushPlan plan = plan();

        when(outboxRepository.claimPendingBatch(50)).thenReturn(List.of(outboxEntry));
        when(bookingRepository.findAllByIdsWithGraph(anyList())).thenReturn(List.of());
        when(inAppPushDispatcher.prepare(any())).thenReturn(Map.of(feedRowId, plan));
        org.mockito.Mockito.doThrow(new IllegalStateException("boom"))
                .when(inAppPushDispatcher).dispatch(plan);

        worker.drain();

        assertThat(outboxEntry.getStatus()).isEqualTo(OutboxStatus.PENDING);
        assertThat(outboxEntry.getAttempts()).isEqualTo(1);
    }

    @Test
    @DisplayName("executor rejection re-queues the entry WITHOUT counting an attempt and stops the rest of the batch")
    void should_requeueWithoutAttempt_andStopBatch_when_pushExecutorRejects() {
        UUID id1 = UUID.randomUUID();
        UUID id2 = UUID.randomUUID();
        UUID id3 = UUID.randomUUID();
        NotificationOutboxEntry sent = entry(OutboxEventType.INAPP_PUSH, 0, null, id1);
        NotificationOutboxEntry rejected = entry(OutboxEventType.INAPP_PUSH, 1, null, id2);
        NotificationOutboxEntry untouched = entry(OutboxEventType.INAPP_PUSH, 2, null, id3);
        InAppPushDispatcher.PushPlan p1 = plan();
        InAppPushDispatcher.PushPlan p2 = plan();
        InAppPushDispatcher.PushPlan p3 = plan();

        when(outboxRepository.claimPendingBatch(50)).thenReturn(List.of(sent, rejected, untouched));
        when(bookingRepository.findAllByIdsWithGraph(anyList())).thenReturn(List.of());
        when(inAppPushDispatcher.prepare(any())).thenReturn(Map.of(id1, p1, id2, p2, id3, p3));
        // lenient: dispatch(p1) legitimately runs with different args than the stubbed p2.
        lenient().doThrow(new org.springframework.core.task.TaskRejectedException("queue full"))
                .when(inAppPushDispatcher).dispatch(p2);

        worker.drain();

        assertThat(sent.getStatus()).isEqualTo(OutboxStatus.SENT);
        assertThat(rejected.getStatus()).isEqualTo(OutboxStatus.PENDING);
        assertThat(rejected.getAttempts()).as("a rejection is backpressure, not a failed attempt").isEqualTo(1);
        assertThat(untouched.getStatus()).isEqualTo(OutboxStatus.PENDING);
        assertThat(untouched.getAttempts()).isEqualTo(2);
        verify(inAppPushDispatcher, never()).dispatch(p3);
    }

    @Test
    @DisplayName("a saturated push executor defers only the push rows; e-mail rows behind them are still dispatched")
    void should_dispatchEmailRows_when_pushExecutorRejects() throws Exception {
        NotificationOutboxDrainWorker w = workerWithRealMapper();
        UUID id1 = UUID.randomUUID();
        UUID id2 = UUID.randomUUID();
        NotificationOutboxEntry push1 = entry(OutboxEventType.INAPP_PUSH, 1, null, id1);
        NotificationOutboxEntry push2 = entry(OutboxEventType.INAPP_PUSH, 2, null, id2);
        NotificationOutboxEntry email1 = emailEntry();
        NotificationOutboxEntry email2 = emailEntry();
        InAppPushDispatcher.PushPlan p1 = plan();
        InAppPushDispatcher.PushPlan p2 = plan();

        when(outboxRepository.claimPendingBatch(50)).thenReturn(List.of(push1, push2, email1, email2));
        when(bookingRepository.findAllByIdsWithGraph(anyList())).thenReturn(List.of());
        when(inAppPushDispatcher.prepare(any())).thenReturn(Map.of(id1, p1, id2, p2));
        lenient().doThrow(new org.springframework.core.task.TaskRejectedException("queue full"))
                .when(inAppPushDispatcher).dispatch(any());

        w.drain();

        assertThat(push1.getStatus()).isEqualTo(OutboxStatus.PENDING);
        assertThat(push1.getAttempts()).isEqualTo(1);
        assertThat(push2.getStatus()).isEqualTo(OutboxStatus.PENDING);
        assertThat(push2.getAttempts()).isEqualTo(2);
        assertThat(email1.getStatus()).isEqualTo(OutboxStatus.SENT);
        assertThat(email2.getStatus()).isEqualTo(OutboxStatus.SENT);
        verify(notificationService, times(2)).notifyRequestDecided(any(), any(), any());
    }

    @Test
    @DisplayName("a raw RejectedExecutionException is treated the same: no attempt burned, a row at attempts=2 "
            + "is NOT driven to DEAD")
    void should_notDeadLetter_when_rawRejectedExecutionAtLastAttempt() {
        UUID feedRowId = UUID.randomUUID();
        NotificationOutboxEntry outboxEntry = entry(OutboxEventType.INAPP_PUSH, 2, null, feedRowId);
        InAppPushDispatcher.PushPlan plan = plan();

        when(outboxRepository.claimPendingBatch(50)).thenReturn(List.of(outboxEntry));
        when(bookingRepository.findAllByIdsWithGraph(anyList())).thenReturn(List.of());
        when(inAppPushDispatcher.prepare(any())).thenReturn(Map.of(feedRowId, plan));
        doThrow(new java.util.concurrent.RejectedExecutionException("saturated"))
                .when(inAppPushDispatcher).dispatch(plan);

        worker.drain();

        assertThat(outboxEntry.getStatus()).isEqualTo(OutboxStatus.PENDING);
        assertThat(outboxEntry.getAttempts()).isEqualTo(2);
        assertThat(outboxEntry.getLastError()).isNull();
    }

    @Test
    @DisplayName("Phase 390: a guest provider-cancellation SMS refused by a saturated smsSendExecutor re-queues "
            + "the row as PENDING without counting an attempt (the SMS is retried, never marked SENT and lost)")
    void should_requeueEntry_when_guestProviderCancellationSmsRejected() {
        UUID bookingId = UUID.randomUUID();
        NotificationOutboxEntry outboxEntry = entry(OutboxEventType.STATUS_CHANGED, 1, null, bookingId);
        Booking booking = mock(Booking.class);
        when(outboxRepository.claimPendingBatch(50)).thenReturn(List.of(outboxEntry));
        when(booking.getId()).thenReturn(bookingId);
        when(bookingRepository.findAllByIdsWithGraph(anyList())).thenReturn(List.of(booking));
        // What BookingSmsDispatcher#dispatchOrThrow propagates through NotificationService.
        doThrow(new com.beautica.notification.sms.SmsBackpressureException("smsSendExecutor saturated"))
                .when(notificationService).notifyBookingStatusChanged(eq(BookingVisit.single(booking)), any());

        worker.drain();

        assertThat(outboxEntry.getStatus()).isEqualTo(OutboxStatus.PENDING);
        assertThat(outboxEntry.getAttempts()).as("backpressure, not a failed attempt").isEqualTo(1);
        assertThat(outboxEntry.getLastError()).isNull();
    }

    @Test
    @DisplayName("Phase 390 (perf LOW-1): SMS backpressure defers only the SMS rows — e-mail rows behind it are "
            + "still sent, and a later SMS row is deferred WITHOUT being resubmitted to the SMS pool")
    void should_dispatchEmailRows_andDeferLaterSmsRows_when_smsBackpressure() throws Exception {
        NotificationOutboxDrainWorker w = workerWithRealMapper();
        UUID declinedId = UUID.randomUUID();
        UUID closedId = UUID.randomUUID();
        NotificationOutboxEntry declinedSms = entry(OutboxEventType.STATUS_CHANGED, 1, null, declinedId);
        NotificationOutboxEntry email1 = emailEntry();
        NotificationOutboxEntry closedSms = entry(OutboxEventType.SALON_CLOSED, 2, null, closedId);
        NotificationOutboxEntry email2 = emailEntry();
        Booking declined = mock(Booking.class);
        Booking closed = mock(Booking.class);
        when(declined.getId()).thenReturn(declinedId);
        when(closed.getId()).thenReturn(closedId);

        when(outboxRepository.claimPendingBatch(50)).thenReturn(List.of(declinedSms, email1, closedSms, email2));
        when(bookingRepository.findAllByIdsWithGraph(anyList())).thenReturn(List.of(declined, closed));
        doThrow(new com.beautica.notification.sms.SmsBackpressureException("smsSendExecutor saturated"))
                .when(notificationService).notifyBookingStatusChanged(eq(BookingVisit.single(declined)), any());
        when(notificationService.routesToLinkGuestSms(OutboxEventType.SALON_CLOSED, closed)).thenReturn(true);

        w.drain();

        assertThat(declinedSms.getStatus()).isEqualTo(OutboxStatus.PENDING);
        assertThat(declinedSms.getAttempts()).as("backpressure, not a failed attempt").isEqualTo(1);
        assertThat(closedSms.getStatus()).isEqualTo(OutboxStatus.PENDING);
        assertThat(closedSms.getAttempts()).as("deferred, not attempted").isEqualTo(2);
        assertThat(email1.getStatus()).isEqualTo(OutboxStatus.SENT);
        assertThat(email2.getStatus()).isEqualTo(OutboxStatus.SENT);
        verify(notificationService, times(2)).notifyRequestDecided(any(), any(), any());
        verify(notificationService, never()).notifySalonClosed(any(), any());
    }

    @Test
    @DisplayName("Phase 390: after SMS backpressure, a later row of an SMS-capable type that does NOT route to "
            + "an SMS (registered client) is still dispatched")
    void should_dispatchNonSmsRowOfSmsCapableType_when_smsBackpressure() {
        UUID declinedId = UUID.randomUUID();
        UUID clientRowId = UUID.randomUUID();
        NotificationOutboxEntry declinedSms = entry(OutboxEventType.STATUS_CHANGED, 0, null, declinedId);
        NotificationOutboxEntry clientRow = entry(OutboxEventType.MASTER_REMOVED, 0, null, clientRowId);
        Booking declined = mock(Booking.class);
        Booking clientBooking = mock(Booking.class);
        when(declined.getId()).thenReturn(declinedId);
        when(clientBooking.getId()).thenReturn(clientRowId);

        when(outboxRepository.claimPendingBatch(50)).thenReturn(List.of(declinedSms, clientRow));
        when(bookingRepository.findAllByIdsWithGraph(anyList())).thenReturn(List.of(declined, clientBooking));
        doThrow(new com.beautica.notification.sms.SmsBackpressureException("smsSendExecutor saturated"))
                .when(notificationService).notifyBookingStatusChanged(eq(BookingVisit.single(declined)), any());
        when(notificationService.routesToLinkGuestSms(OutboxEventType.MASTER_REMOVED, clientBooking)).thenReturn(false);

        worker.drain();

        assertThat(declinedSms.getStatus()).isEqualTo(OutboxStatus.PENDING);
        assertThat(clientRow.getStatus()).isEqualTo(OutboxStatus.SENT);
        verify(notificationService).notifyMasterRemoved(eq(BookingVisit.single(clientBooking)), any());
    }

    @Test
    @DisplayName("Phase 390 D11: SMS-backpressure-deferred rows get their claim eligibility pushed out "
            + "(not_before), the e-mail rows of the same batch do not")
    void should_deferClaimEligibilityOfSmsRowsOnly_when_smsBackpressure() throws Exception {
        // Arrange
        NotificationOutboxDrainWorker w = workerWithRealMapper();
        UUID declinedId = UUID.randomUUID();
        UUID closedId = UUID.randomUUID();
        NotificationOutboxEntry declinedSms = entry(OutboxEventType.STATUS_CHANGED, 1, null, declinedId);
        NotificationOutboxEntry email = emailEntry();
        NotificationOutboxEntry closedSms = entry(OutboxEventType.SALON_CLOSED, 2, null, closedId);
        declinedSms.setId(UUID.randomUUID());
        email.setId(UUID.randomUUID());
        closedSms.setId(UUID.randomUUID());
        Booking declined = mock(Booking.class);
        Booking closed = mock(Booking.class);
        when(declined.getId()).thenReturn(declinedId);
        when(closed.getId()).thenReturn(closedId);
        when(outboxRepository.claimPendingBatch(50)).thenReturn(List.of(declinedSms, email, closedSms));
        when(bookingRepository.findAllByIdsWithGraph(anyList())).thenReturn(List.of(declined, closed));
        doThrow(new com.beautica.notification.sms.SmsBackpressureException("smsSendExecutor saturated"))
                .when(notificationService).notifyBookingStatusChanged(eq(BookingVisit.single(declined)), any());
        when(notificationService.routesToLinkGuestSms(OutboxEventType.SALON_CLOSED, closed)).thenReturn(true);

        // Act
        w.drain();

        // Assert — the throwing row AND the later skipped SMS row are deferred; nothing else is
        verify(outboxRepository).deferPendingRow(declinedSms.getId(),
                NotificationOutboxDrainWorker.SMS_BACKPRESSURE_DEFER_SECONDS);
        verify(outboxRepository).deferPendingRow(closedSms.getId(),
                NotificationOutboxDrainWorker.SMS_BACKPRESSURE_DEFER_SECONDS);
        verify(outboxRepository, never()).deferPendingRow(eq(email.getId()), org.mockito.ArgumentMatchers.anyInt());
        assertThat(declinedSms.getAttempts()).as("deferral counts no attempt").isEqualTo(1);
        assertThat(closedSms.getAttempts()).as("deferral counts no attempt").isEqualTo(2);
    }

    @Test
    @DisplayName("Phase 390 D11: push-saturation deferral keeps its next-tick retry — no not_before is set")
    void should_notDeferClaimEligibility_when_pushExecutorSaturated() {
        // Arrange
        UUID feedRowId = UUID.randomUUID();
        NotificationOutboxEntry outboxEntry = entry(OutboxEventType.INAPP_PUSH, 1, null, feedRowId);
        InAppPushDispatcher.PushPlan plan = plan();
        when(outboxRepository.claimPendingBatch(50)).thenReturn(List.of(outboxEntry));
        when(bookingRepository.findAllByIdsWithGraph(anyList())).thenReturn(List.of());
        when(inAppPushDispatcher.prepare(any())).thenReturn(Map.of(feedRowId, plan));
        doThrow(new java.util.concurrent.RejectedExecutionException("saturated"))
                .when(inAppPushDispatcher).dispatch(plan);

        // Act
        worker.drain();

        // Assert
        assertThat(outboxEntry.getStatus()).isEqualTo(OutboxStatus.PENDING);
        verify(outboxRepository, never()).deferPendingRow(any(), org.mockito.ArgumentMatchers.anyInt());
    }

    // ── Per-batch e-mail circuit breaker ──────────────────────────────────────

    private NotificationOutboxDrainWorker workerWithRealMapper() {
        NotificationOutboxDrainWorker w = new NotificationOutboxDrainWorker(
                outboxRepository, notificationService, bookingRepository, visitResolver, REAL_MAPPER, cipher,
                inAppPushDispatcher, meterRegistry, requestDecisionLoader,
                org.mockito.Mockito.mock(com.beautica.user.security.TelegramLinkedMailer.class),
                telegramDispatcher);
        ReflectionTestUtils.setField(w, "self", w);
        return w;
    }

    /**
     * An e-mail row. B520: the invite became an SMS, so the requester's decision e-mail (REQUEST_DECIDED, no booking
     * pre-load) is the plain e-mail row these breaker / backpressure tests drive; {@code notificationService} is a
     * mock, so the row's dispatch is whatever {@code notifyRequestDecided} is stubbed to do.
     */
    private NotificationOutboxEntry emailEntry() throws Exception {
        UUID requesterId = UUID.randomUUID();
        String payload = REAL_MAPPER.writeValueAsString(Map.of(
                NotificationOutboxService.REQUEST_KIND, RequestKind.CATEGORY_REQUEST.name(),
                NotificationOutboxService.REQUEST_ID, "1",
                NotificationOutboxService.REQUEST_APPROVED, "true",
                NotificationOutboxService.RECIPIENT_USER_ID, requesterId.toString()));
        return entry(OutboxEventType.REQUEST_DECIDED, 1, payload, requesterId);
    }

    @Test
    @DisplayName("3 consecutive EmailDeliveryExceptions trip the breaker: the remaining e-mail rows go back to PENDING "
            + "with attempts unchanged and are not dispatched, while a push row of the same batch is still sent")
    void should_requeueRemainingEmailRows_andStillDispatchPush_when_threeConsecutiveEmailFailures() throws Exception {
        NotificationOutboxDrainWorker w = workerWithRealMapper();
        List<NotificationOutboxEntry> invites = new java.util.ArrayList<>();
        for (int i = 0; i < 5; i++) {
            invites.add(emailEntry());
        }
        UUID feedRowId = UUID.randomUUID();
        NotificationOutboxEntry push = entry(OutboxEventType.INAPP_PUSH, 0, null, feedRowId);
        InAppPushDispatcher.PushPlan plan = plan();
        List<NotificationOutboxEntry> batch = new java.util.ArrayList<>(invites);
        batch.add(push);

        when(outboxRepository.claimPendingBatch(50)).thenReturn(batch);
        when(bookingRepository.findAllByIdsWithGraph(anyList())).thenReturn(List.of());
        when(inAppPushDispatcher.prepare(any())).thenReturn(Map.of(feedRowId, plan));
        doThrow(new EmailDeliveryException("invite", true)).when(notificationService).notifyRequestDecided(any(), any(), any());

        w.drain();

        for (int i = 0; i < 3; i++) {
            assertThat(invites.get(i).getStatus()).isEqualTo(OutboxStatus.PENDING);
            assertThat(invites.get(i).getAttempts()).as("failed attempts are counted").isEqualTo(2);
        }
        for (int i = 3; i < 5; i++) {
            assertThat(invites.get(i).getStatus()).isEqualTo(OutboxStatus.PENDING);
            assertThat(invites.get(i).getAttempts()).as("breaker-deferred rows burn no attempt").isEqualTo(1);
            assertThat(invites.get(i).getLastError()).isNull();
        }
        verify(notificationService, times(3)).notifyRequestDecided(any(), any(), any());
        verify(inAppPushDispatcher).dispatch(plan);
        assertThat(push.getStatus()).isEqualTo(OutboxStatus.SENT);
    }

    @Test
    @DisplayName("a successful e-mail resets the consecutive-failure counter: fail, fail, ok, fail, fail does not trip "
            + "the breaker and every row is dispatched")
    void should_notTripBreaker_when_aSuccessInterruptsTheFailures() throws Exception {
        NotificationOutboxDrainWorker w = workerWithRealMapper();
        List<NotificationOutboxEntry> invites = new java.util.ArrayList<>();
        for (int i = 0; i < 6; i++) {
            invites.add(emailEntry());
        }

        when(outboxRepository.claimPendingBatch(50)).thenReturn(List.copyOf(invites));
        when(bookingRepository.findAllByIdsWithGraph(anyList())).thenReturn(List.of());
        doThrow(new EmailDeliveryException("invite", true))
                .doThrow(new EmailDeliveryException("invite", true))
                .doNothing()
                .doThrow(new EmailDeliveryException("invite", true))
                .doThrow(new EmailDeliveryException("invite", true))
                .doNothing()
                .when(notificationService).notifyRequestDecided(any(), any(), any());

        w.drain();

        verify(notificationService, times(6)).notifyRequestDecided(any(), any(), any());
        assertThat(invites.get(2).getStatus()).isEqualTo(OutboxStatus.SENT);
        assertThat(invites.get(5).getStatus()).isEqualTo(OutboxStatus.SENT);
        assertThat(invites.get(4).getAttempts()).isEqualTo(2);
    }

    @Test
    @DisplayName("3 consecutive permanent (template) failures do NOT trip the breaker: every row is dispatched, "
            + "each fails its own row, and no trip is counted")
    void should_notTripBreaker_when_threeConsecutiveTemplateFailures() throws Exception {
        NotificationOutboxDrainWorker w = workerWithRealMapper();
        List<NotificationOutboxEntry> invites = new java.util.ArrayList<>();
        for (int i = 0; i < 5; i++) {
            invites.add(emailEntry());
        }

        when(outboxRepository.claimPendingBatch(50)).thenReturn(List.copyOf(invites));
        when(bookingRepository.findAllByIdsWithGraph(anyList())).thenReturn(List.of());
        doThrow(new EmailDeliveryException("invite", false)).when(notificationService).notifyRequestDecided(any(), any(), any());

        w.drain();

        verify(notificationService, times(5)).notifyRequestDecided(any(), any(), any());
        assertThat(invites).allSatisfy(e -> assertThat(e.getAttempts()).isEqualTo(2));
        assertThat(meterRegistry.counter(NotificationOutboxDrainWorker.METRIC_BREAKER_TRIPS).count()).isZero();
    }

    @Test
    @DisplayName("breaker trip increments notification.outbox.breaker.trips and a row reaching DEAD increments "
            + "notification.outbox.dead; deferred rows keep their previous lastError")
    void should_incrementCountersAndKeepLastError_when_breakerTripsAndRowGoesDead() throws Exception {
        NotificationOutboxDrainWorker w = workerWithRealMapper();
        List<NotificationOutboxEntry> invites = new java.util.ArrayList<>();
        for (int i = 0; i < 4; i++) {
            invites.add(emailEntry());
        }
        invites.get(0).setAttempts(NotificationOutboxDrainWorker.MAX_ATTEMPTS - 1);
        invites.get(3).setLastError("previous failure");

        when(outboxRepository.claimPendingBatch(50)).thenReturn(List.copyOf(invites));
        when(bookingRepository.findAllByIdsWithGraph(anyList())).thenReturn(List.of());
        doThrow(new EmailDeliveryException("invite", true)).when(notificationService).notifyRequestDecided(any(), any(), any());

        w.drain();

        assertThat(invites.get(0).getStatus()).isEqualTo(OutboxStatus.DEAD);
        assertThat(invites.get(3).getStatus()).isEqualTo(OutboxStatus.PENDING);
        assertThat(invites.get(3).getLastError()).isEqualTo("previous failure");
        assertThat(meterRegistry.counter(NotificationOutboxDrainWorker.METRIC_BREAKER_TRIPS).count()).isEqualTo(1.0);
        assertThat(meterRegistry.counter(NotificationOutboxDrainWorker.METRIC_DEAD).count()).isEqualTo(1.0);
    }

    @Test
    @DisplayName("S3: a prepare() failure fails ONLY the INAPP_PUSH entries (attempt+1, error = exception class "
            + "name); the e-mail entry of the same batch is still dispatched and SENT")
    void should_failOnlyPushEntries_when_prepareThrows() {
        UUID bookingId = UUID.randomUUID();
        UUID feedRowId = UUID.randomUUID();
        NotificationOutboxEntry emailEntry = entry(OutboxEventType.NEW_BOOKING, 0, null, bookingId);
        NotificationOutboxEntry pushEntry = entry(OutboxEventType.INAPP_PUSH, 0, null, feedRowId);
        Booking booking = mock(Booking.class);

        when(outboxRepository.claimPendingBatch(50)).thenReturn(List.of(emailEntry, pushEntry));
        when(booking.getId()).thenReturn(bookingId);
        when(bookingRepository.findAllByIdsWithGraph(anyList())).thenReturn(List.of(booking));
        when(inAppPushDispatcher.prepare(any())).thenThrow(new IllegalStateException("secret-detail"));

        worker.drain();

        assertThat(emailEntry.getStatus()).isEqualTo(OutboxStatus.SENT);
        verify(notificationService, times(1)).notifyNewBooking(BookingVisit.single(booking));
        assertThat(pushEntry.getStatus()).isEqualTo(OutboxStatus.PENDING);
        assertThat(pushEntry.getAttempts()).isEqualTo(1);
        assertThat(pushEntry.getLastError()).isEqualTo("IllegalStateException");
        verify(inAppPushDispatcher, never()).dispatch(any());
    }

    @Test
    @DisplayName("S3: a push entry already at its last attempt goes DEAD when prepare() throws")
    void should_deadLetterPushEntry_when_prepareThrowsAtLastAttempt() {
        NotificationOutboxEntry pushEntry = entry(OutboxEventType.INAPP_PUSH, 2, null, UUID.randomUUID());

        when(outboxRepository.claimPendingBatch(50)).thenReturn(List.of(pushEntry));
        when(bookingRepository.findAllByIdsWithGraph(anyList())).thenReturn(List.of());
        when(inAppPushDispatcher.prepare(any())).thenThrow(new IllegalStateException("boom"));

        worker.drain();

        assertThat(pushEntry.getStatus()).isEqualTo(OutboxStatus.DEAD);
        assertThat(pushEntry.getAttempts()).isEqualTo(3);
    }

    // ── Phase 494: BOOKING_REMINDER ───────────────────────────────────────────

    private NotificationOutboxEntry bookingReminderEntry(UUID bookingId, String kind, java.time.Instant claimedAt)
            throws Exception {
        return entry(OutboxEventType.BOOKING_REMINDER, 0, REAL_MAPPER.writeValueAsString(Map.of(
                "bookingId", bookingId.toString(), "kind", kind,
                "claimedAt", String.valueOf(claimedAt.getEpochSecond()))), bookingId);
    }

    @Test
    @DisplayName("Phase 494: BOOKING_REMINDER dispatches the pre-loaded booking with its payload kind and claim instant; SENT")
    void should_dispatchBookingReminder_when_bookingReminderEntryProcessed() throws Exception {
        // Arrange
        NotificationOutboxDrainWorker w = workerWithRealMapper();
        UUID bookingId = UUID.randomUUID();
        java.time.Instant claimedAt = java.time.Instant.parse("2026-06-01T09:00:00Z");
        NotificationOutboxEntry outboxEntry = bookingReminderEntry(bookingId, "H2", claimedAt);
        Booking booking = mock(Booking.class);
        when(booking.getId()).thenReturn(bookingId);
        when(outboxRepository.claimPendingBatch(50)).thenReturn(List.of(outboxEntry));
        when(bookingRepository.findAllByIdsWithGraph(List.of(bookingId))).thenReturn(List.of(booking));

        // Act
        w.drain();

        // Assert
        verify(notificationService).notifyBookingReminder(booking, ReminderKind.H2, claimedAt);
        assertThat(outboxEntry.getStatus()).isEqualTo(OutboxStatus.SENT);
    }

    @Test
    @DisplayName("Phase 494: a BOOKING_REMINDER whose booking is gone is a no-op that ends SENT, never retried")
    void should_markSentWithoutNotify_when_reminderBookingGone() throws Exception {
        // Arrange
        NotificationOutboxDrainWorker w = workerWithRealMapper();
        NotificationOutboxEntry outboxEntry = bookingReminderEntry(UUID.randomUUID(), "H24", java.time.Instant.parse("2026-06-01T09:00:00Z"));
        when(outboxRepository.claimPendingBatch(50)).thenReturn(List.of(outboxEntry));
        when(bookingRepository.findAllByIdsWithGraph(anyList())).thenReturn(List.of());

        // Act
        w.drain();

        // Assert
        verify(notificationService, never()).notifyBookingReminder(any(), any(), any());
        assertThat(outboxEntry.getStatus()).isEqualTo(OutboxStatus.SENT);
        assertThat(outboxEntry.getAttempts()).isZero();
    }

    @Test
    @DisplayName("Phase 494: a BOOKING_REMINDER with an unreadable kind fails that row (attempt+1), sends nothing")
    void should_failRow_when_reminderKindUnreadable() throws Exception {
        // Arrange
        NotificationOutboxDrainWorker w = workerWithRealMapper();
        UUID bookingId = UUID.randomUUID();
        NotificationOutboxEntry outboxEntry = bookingReminderEntry(bookingId, "H48", java.time.Instant.parse("2026-06-01T09:00:00Z"));
        Booking booking = mock(Booking.class);
        when(booking.getId()).thenReturn(bookingId);
        when(outboxRepository.claimPendingBatch(50)).thenReturn(List.of(outboxEntry));
        when(bookingRepository.findAllByIdsWithGraph(anyList())).thenReturn(List.of(booking));

        // Act
        w.drain();

        // Assert
        verify(notificationService, never()).notifyBookingReminder(any(), any(), any());
        assertThat(outboxEntry.getStatus()).isEqualTo(OutboxStatus.PENDING);
        assertThat(outboxEntry.getAttempts()).isEqualTo(1);
    }

    // ── Phase 491: REQUEST_DECIDED ────────────────────────────────────────────

    private NotificationOutboxEntry requestDecidedEntry(UUID recipient, String requestId, int attempts) throws Exception {
        String payload = REAL_MAPPER.writeValueAsString(Map.of(
                "kind", "CATEGORY_REQUEST", "requestId", requestId, "approved", false,
                "recipientUserId", recipient.toString()));
        return entry(OutboxEventType.REQUEST_DECIDED, attempts, payload, recipient);
    }

    @Test
    @DisplayName("REQUEST_DECIDED is pre-loaded once, dispatched with the live snapshot and ends SENT; "
            + "its aggregate (a user id) is never looked up as a booking")
    void should_dispatchRequestDecidedWithSnapshot_when_requestDecidedEntryProcessed() throws Exception {
        NotificationOutboxDrainWorker w = workerWithRealMapper();
        UUID recipient = UUID.randomUUID();
        NotificationOutboxEntry outboxEntry = requestDecidedEntry(recipient, "42", 0);
        RequestDecisionEvent event = new RequestDecisionEvent(RequestKind.CATEGORY_REQUEST, "42", false, recipient);
        RequestDecisionTarget target = new RequestDecisionTarget("Нейл-арт", "дублікат", recipient);
        com.beautica.user.User user = mock(com.beautica.user.User.class);
        when(outboxRepository.claimPendingBatch(50)).thenReturn(List.of(outboxEntry));
        when(bookingRepository.findAllByIdsWithGraph(anyList())).thenReturn(List.of());
        when(requestDecisionLoader.load(List.of(event))).thenReturn(new RequestDecisionLoader.Snapshot(
                Map.of("CATEGORY_REQUEST:42", target), Map.of(recipient, user)));

        w.drain();

        verify(notificationService).notifyRequestDecided(event, target, user);
        assertThat(outboxEntry.getStatus()).isEqualTo(OutboxStatus.SENT);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<UUID>> bookingIds = ArgumentCaptor.forClass(List.class);
        verify(bookingRepository).findAllByIdsWithGraph(bookingIds.capture());
        assertThat(bookingIds.getValue()).doesNotContain(recipient);
    }

    @Test
    @DisplayName("a REQUEST_DECIDED pre-load failure fails ONLY those entries (attempt+1, error = class name); "
            + "the e-mail entry of the same batch is still SENT")
    void should_failOnlyRequestDecidedEntries_when_loaderThrows() throws Exception {
        NotificationOutboxDrainWorker w = workerWithRealMapper();
        UUID bookingId = UUID.randomUUID();
        NotificationOutboxEntry emailEntry = entry(OutboxEventType.NEW_BOOKING, 0, null, bookingId);
        NotificationOutboxEntry decided = requestDecidedEntry(UUID.randomUUID(), "7", 0);
        Booking booking = mock(Booking.class);
        when(booking.getId()).thenReturn(bookingId);
        when(outboxRepository.claimPendingBatch(50)).thenReturn(List.of(emailEntry, decided));
        when(bookingRepository.findAllByIdsWithGraph(anyList())).thenReturn(List.of(booking));
        when(requestDecisionLoader.load(any())).thenThrow(new IllegalStateException("db-detail"));

        w.drain();

        assertThat(emailEntry.getStatus()).isEqualTo(OutboxStatus.SENT);
        assertThat(decided.getStatus()).isEqualTo(OutboxStatus.PENDING);
        assertThat(decided.getAttempts()).isEqualTo(1);
        assertThat(decided.getLastError()).isEqualTo("IllegalStateException");
        verify(notificationService, never()).notifyRequestDecided(any(), any(), any());
    }

    @Test
    @DisplayName("a batch without REQUEST_DECIDED never touches the request-decision pre-load")
    void should_notLoadRequestDecisions_when_batchHasNone() {
        UUID bookingId = UUID.randomUUID();
        NotificationOutboxEntry emailEntry = entry(OutboxEventType.NEW_BOOKING, 0, null, bookingId);
        Booking booking = mock(Booking.class);
        when(booking.getId()).thenReturn(bookingId);
        when(outboxRepository.claimPendingBatch(50)).thenReturn(List.of(emailEntry));
        when(bookingRepository.findAllByIdsWithGraph(anyList())).thenReturn(List.of(booking));

        worker.drain();

        verifyNoInteractions(requestDecisionLoader);
    }

    // ── Test 2: STATUS_CHANGED dispatches to notifyBookingStatusChanged ───────

    @Test
    @DisplayName("notifyBookingStatusChanged is called and status set to SENT when STATUS_CHANGED entry processed")
    void should_callNotifyStatusChanged_when_statusChangedEntryProcessed() {
        UUID bookingId = UUID.randomUUID();
        NotificationOutboxEntry outboxEntry = entry(OutboxEventType.STATUS_CHANGED, 0, null, bookingId);
        org.springframework.test.util.ReflectionTestUtils.setField(outboxEntry, "id", UUID.randomUUID());
        Booking booking = mock(Booking.class);

        when(outboxRepository.claimPendingBatch(50)).thenReturn(List.of(outboxEntry));
        when(booking.getId()).thenReturn(bookingId);
        when(bookingRepository.findAllByIdsWithGraph(anyList())).thenReturn(List.of(booking));

        worker.drain();

        // Phase 408 audit-fix cycle 2: the entry id is threaded through (walk-in budget retry idempotency).
        verify(notificationService, times(1)).notifyBookingStatusChanged(
                eq(BookingVisit.single(booking)), eq(outboxEntry.getId()));
        assertThat(outboxEntry.getStatus()).isEqualTo(OutboxStatus.SENT);
    }

    /** B520 — a staff invite SMS row; the cipher stub opens its sealed phone and link. */
    private NotificationOutboxEntry inviteSmsEntry() throws Exception {
        String payload = REAL_MAPPER.writeValueAsString(Map.of(
                "phoneSealed", "v1:PHONE", "salonName", "Beauty", "inviteUrlSealed", "v1:URL"));
        return entry(OutboxEventType.INVITE, 0, payload, UUID.randomUUID());
    }

    private List<NotificationOutboxEntry> inviteSmsBatch(int size) throws Exception {
        List<NotificationOutboxEntry> rows = new java.util.ArrayList<>();
        for (int i = 0; i < size; i++) {
            rows.add(inviteSmsEntry());
        }
        when(outboxRepository.claimPendingBatch(50)).thenReturn(List.copyOf(rows));
        when(bookingRepository.findAllByIdsWithGraph(anyList())).thenReturn(List.of());
        when(cipher.open(anyString())).thenAnswer(inv -> "v1:PHONE".equals(inv.getArgument(0))
                ? "+380501234560" : "https://app.beautica.ua/invite/accept?token=A");
        return rows;
    }

    @Test
    @DisplayName("B520 audit-fix: 3 consecutive TRANSIENT invite-SMS failures (provider outage) trip the breaker: the "
            + "remaining rows are deferred without an attempt, and the trip is counted")
    void should_tripBreaker_when_threeConsecutiveTransientSmsFailures() throws Exception {
        NotificationOutboxDrainWorker w = workerWithRealMapper();
        List<NotificationOutboxEntry> rows = inviteSmsBatch(5);
        doThrow(new com.beautica.notification.sms.SmsDeliveryException("SMS delivery failed", null, true))
                .when(notificationService).sendStaffInviteSms(any(), any(), any());

        w.drain();

        verify(notificationService, times(NotificationOutboxDrainWorker.SMS_BREAKER_THRESHOLD))
                .sendStaffInviteSms(any(), any(), any());
        for (int i = 0; i < 3; i++) {
            assertThat(rows.get(i).getAttempts()).as("failed sends are counted").isEqualTo(1);
        }
        for (int i = 3; i < 5; i++) {
            assertThat(rows.get(i).getStatus()).isEqualTo(OutboxStatus.PENDING);
            assertThat(rows.get(i).getAttempts()).as("breaker-deferred rows burn no attempt").isZero();
        }
        assertThat(meterRegistry.counter(NotificationOutboxDrainWorker.METRIC_BREAKER_TRIPS).count()).isEqualTo(1.0);
    }

    @Test
    @DisplayName("B520 audit-fix: per-message SMS refusals (not transient) never trip the breaker — every row is sent")
    void should_notTripBreaker_when_smsFailuresAreRefusals() throws Exception {
        NotificationOutboxDrainWorker w = workerWithRealMapper();
        List<NotificationOutboxEntry> rows = inviteSmsBatch(5);
        doThrow(new com.beautica.notification.sms.SmsDeliveryException("SMSClub rejected the request with HTTP 400"))
                .when(notificationService).sendStaffInviteSms(any(), any(), any());

        w.drain();

        verify(notificationService, times(5)).sendStaffInviteSms(any(), any(), any());
        assertThat(rows).allSatisfy(e -> assertThat(e.getAttempts()).isEqualTo(1));
        assertThat(meterRegistry.counter(NotificationOutboxDrainWorker.METRIC_BREAKER_TRIPS).count()).isZero();
    }

    @Test
    @DisplayName("B520 audit-fix 2: 3 transient invite-SMS failures trip only the SMS breaker — a later e-mail row of "
            + "the same batch is still sent, while a later INVITE row is deferred without an attempt")
    void should_stillSendEmailRow_when_smsBreakerTrips() throws Exception {
        NotificationOutboxDrainWorker w = workerWithRealMapper();
        List<NotificationOutboxEntry> sms = new java.util.ArrayList<>();
        for (int i = 0; i < 4; i++) {
            sms.add(inviteSmsEntry());
        }
        NotificationOutboxEntry email = emailEntry();
        List<NotificationOutboxEntry> batch = new java.util.ArrayList<>(sms.subList(0, 3));
        batch.add(email);
        batch.add(sms.get(3));
        when(outboxRepository.claimPendingBatch(50)).thenReturn(batch);
        when(bookingRepository.findAllByIdsWithGraph(anyList())).thenReturn(List.of());
        when(cipher.open(anyString())).thenReturn("+380501234560");
        doThrow(new com.beautica.notification.sms.SmsDeliveryException("SMS delivery failed", null, true))
                .when(notificationService).sendStaffInviteSms(any(), any(), any());

        w.drain();

        verify(notificationService).notifyRequestDecided(any(), any(), any());
        assertThat(email.getStatus()).isEqualTo(OutboxStatus.SENT);
        verify(notificationService, times(NotificationOutboxDrainWorker.SMS_BREAKER_THRESHOLD))
                .sendStaffInviteSms(any(), any(), any());
        assertThat(sms.get(3).getStatus()).isEqualTo(OutboxStatus.PENDING);
        assertThat(sms.get(3).getAttempts()).isZero();
    }

    @Test
    @DisplayName("B520 audit-fix 3: 3 transient e-mail failures trip only the e-mail breaker — a later INVITE (SMS) row "
            + "of the same batch is still sent, while a later e-mail row is deferred without an attempt")
    void should_stillSendInviteSmsRow_when_emailBreakerTrips() throws Exception {
        NotificationOutboxDrainWorker w = workerWithRealMapper();
        List<NotificationOutboxEntry> emails = new java.util.ArrayList<>();
        for (int i = 0; i < 4; i++) {
            emails.add(emailEntry());
        }
        NotificationOutboxEntry invite = inviteSmsEntry();
        List<NotificationOutboxEntry> batch = new java.util.ArrayList<>(emails.subList(0, 3));
        batch.add(invite);
        batch.add(emails.get(3));
        when(outboxRepository.claimPendingBatch(50)).thenReturn(batch);
        when(bookingRepository.findAllByIdsWithGraph(anyList())).thenReturn(List.of());
        when(cipher.open(anyString())).thenReturn("+380501234560");
        doThrow(new EmailDeliveryException("decided", true)).when(notificationService).notifyRequestDecided(any(), any(), any());

        w.drain();

        verify(notificationService).sendStaffInviteSms(any(), any(), any());
        assertThat(invite.getStatus()).isEqualTo(OutboxStatus.SENT);
        verify(notificationService, times(NotificationOutboxDrainWorker.EMAIL_BREAKER_THRESHOLD))
                .notifyRequestDecided(any(), any(), any());
        assertThat(emails.get(3).getStatus()).isEqualTo(OutboxStatus.PENDING);
        assertThat(emails.get(3).getAttempts()).as("breaker-deferred rows burn no attempt").isEqualTo(1);
    }

    @Test
    @DisplayName("B520 extra pass: a guest-SMS booking row's success never touched the relay, so it does not reset the "
            + "e-mail breaker — fail, sms ok, fail, sms ok, fail still trips it and the next e-mail row is deferred")
    void should_tripEmailBreaker_when_emailFailuresInterleavedWithGuestSmsSuccesses() throws Exception {
        NotificationOutboxDrainWorker w = workerWithRealMapper();
        List<NotificationOutboxEntry> emails = new java.util.ArrayList<>();
        for (int i = 0; i < 4; i++) {
            emails.add(emailEntry());
        }
        UUID smsId1 = UUID.randomUUID();
        UUID smsId2 = UUID.randomUUID();
        NotificationOutboxEntry sms1 = entry(OutboxEventType.STATUS_CHANGED, 0, null, smsId1);
        NotificationOutboxEntry sms2 = entry(OutboxEventType.STATUS_CHANGED, 0, null, smsId2);
        Booking guest1 = mock(Booking.class);
        Booking guest2 = mock(Booking.class);
        when(guest1.getId()).thenReturn(smsId1);
        when(guest2.getId()).thenReturn(smsId2);
        when(outboxRepository.claimPendingBatch(50))
                .thenReturn(List.of(emails.get(0), sms1, emails.get(1), sms2, emails.get(2), emails.get(3)));
        when(bookingRepository.findAllByIdsWithGraph(anyList())).thenReturn(List.of(guest1, guest2));
        when(notificationService.routesToLinkGuestSms(eq(OutboxEventType.STATUS_CHANGED), any())).thenReturn(true);
        doThrow(new EmailDeliveryException("decided", true)).when(notificationService).notifyRequestDecided(any(), any(), any());

        w.drain();

        assertThat(sms1.getStatus()).isEqualTo(OutboxStatus.SENT);
        assertThat(sms2.getStatus()).isEqualTo(OutboxStatus.SENT);
        verify(notificationService, times(NotificationOutboxDrainWorker.EMAIL_BREAKER_THRESHOLD))
                .notifyRequestDecided(any(), any(), any());
        assertThat(emails.get(3).getStatus()).isEqualTo(OutboxStatus.PENDING);
        assertThat(emails.get(3).getAttempts()).as("breaker-deferred rows burn no attempt").isEqualTo(1);
    }

    @Test
    @DisplayName("B520 audit-fix 2: an ambiguous invite-SMS outcome (request on the wire) is final — one send, row SENT "
            + "with the outcome noted, never back to PENDING for a duplicate paid SMS")
    void should_finishRowWithoutRetry_when_inviteSmsOutcomeAmbiguous() throws Exception {
        NotificationOutboxDrainWorker w = workerWithRealMapper();
        List<NotificationOutboxEntry> rows = inviteSmsBatch(1);
        doThrow(new com.beautica.notification.sms.SmsDeliveryAmbiguousException("SMS read timeout", null))
                .when(notificationService).sendStaffInviteSms(any(), any(), any());

        w.drain();

        verify(notificationService, times(1)).sendStaffInviteSms(any(), any(), any());
        assertThat(rows.get(0).getStatus()).isEqualTo(OutboxStatus.SENT);
        assertThat(rows.get(0).getAttempts()).isEqualTo(1);
        assertThat(rows.get(0).getLastError()).isEqualTo(NotificationOutboxDrainWorker.AMBIGUOUS_SMS_ERROR);
    }

    // ── Test 3a: INVITE (B520 SMS) happy path — sealed phone + URL are opened via cipher ──

    private NotificationOutboxDrainWorker realMapperWorker() {
        NotificationOutboxDrainWorker w = new NotificationOutboxDrainWorker(
                outboxRepository, notificationService, bookingRepository, visitResolver, REAL_MAPPER, cipher,
                inAppPushDispatcher, meterRegistry, requestDecisionLoader,
                org.mockito.Mockito.mock(com.beautica.user.security.TelegramLinkedMailer.class),
                telegramDispatcher);
        ReflectionTestUtils.setField(w, "self", w);
        return w;
    }

    @Test
    @DisplayName("B520: phoneSealed and inviteUrlSealed are opened and forwarded to sendStaffInviteSms")
    void should_openSealedPhoneAndUrlAndSendSms_when_inviteEntryProcessed() throws Exception {
        UUID aggregateId = UUID.randomUUID();
        String decryptedUrl = "https://app.beautica.ua/invite/accept?token=ABC123";
        String payload = REAL_MAPPER.writeValueAsString(Map.of(
                "phoneSealed", "v1:PHONE",
                "salonName", "Beauty",
                "inviteUrlSealed", "v1:URL"));
        NotificationOutboxEntry outboxEntry = entry(OutboxEventType.INVITE, 0, payload, aggregateId);
        when(outboxRepository.claimPendingBatch(50)).thenReturn(List.of(outboxEntry));
        // INVITE entries are excluded from the bookingIds set — stub returns empty to be safe.
        when(bookingRepository.findAllByIdsWithGraph(anyList())).thenReturn(List.of());
        when(cipher.open("v1:PHONE")).thenReturn("+380501234560");
        when(cipher.open("v1:URL")).thenReturn(decryptedUrl);

        realMapperWorker().drain();

        verify(notificationService).sendStaffInviteSms("+380501234560", decryptedUrl, "Beauty");
        assertThat(outboxEntry.getStatus()).isEqualTo(OutboxStatus.SENT);
    }

    @Test
    @DisplayName("B520: a provider failure of the invite SMS retries the row (PENDING, attempt +1), never SENT")
    void should_retryRow_when_inviteSmsSendFails() throws Exception {
        String payload = REAL_MAPPER.writeValueAsString(Map.of(
                "phoneSealed", "v1:PHONE", "salonName", "Beauty", "inviteUrlSealed", "v1:URL"));
        NotificationOutboxEntry outboxEntry = entry(OutboxEventType.INVITE, 0, payload, UUID.randomUUID());
        when(outboxRepository.claimPendingBatch(50)).thenReturn(List.of(outboxEntry));
        when(bookingRepository.findAllByIdsWithGraph(anyList())).thenReturn(List.of());
        when(cipher.open(anyString())).thenReturn("+380501234560", "https://app.beautica.ua/invite/accept?token=A");
        doThrow(new com.beautica.notification.sms.SmsDeliveryException("provider down"))
                .when(notificationService).sendStaffInviteSms(any(), any(), any());

        realMapperWorker().drain();

        assertThat(outboxEntry.getStatus()).isEqualTo(OutboxStatus.PENDING);
        assertThat(outboxEntry.getAttempts()).isEqualTo(1);
    }

    @Test
    @DisplayName("B520: a pre-deploy e-mail INVITE row (no phoneSealed) is finished as a no-op — SENT, nothing sent, "
            + "nothing decrypted")
    void should_skipRetiredEmailInvite_when_payloadHasNoPhone() throws Exception {
        String payload = REAL_MAPPER.writeValueAsString(Map.of(
                "email", "a@b.com", "salonName", "Beauty", "inviteUrlSealed", "v1:STUB"));
        NotificationOutboxEntry outboxEntry = entry(OutboxEventType.INVITE, 0, payload, UUID.randomUUID());
        when(outboxRepository.claimPendingBatch(50)).thenReturn(List.of(outboxEntry));
        when(bookingRepository.findAllByIdsWithGraph(anyList())).thenReturn(List.of());

        realMapperWorker().drain();

        assertThat(outboxEntry.getStatus()).isEqualTo(OutboxStatus.SENT);
        verify(cipher, never()).open(anyString());
        verify(notificationService, never()).sendStaffInviteSms(any(), any(), any());
    }

    // ── Test 3b: INVITE corrupt ciphertext → dead-letter after MAX_ATTEMPTS ──

    @Test
    @DisplayName("entry transitions to DEAD without dispatch when cipher.open throws on corrupt ciphertext")
    void should_dead_letter_when_cipherOpenThrows() throws Exception {
        String payload = REAL_MAPPER.writeValueAsString(Map.of(
                "phoneSealed", "v1:CORRUPT",
                "salonName", "Beauty",
                "inviteUrlSealed", "v1:CORRUPT"));
        // attempts=2 so this third attempt promotes the entry to DEAD.
        NotificationOutboxEntry outboxEntry = entry(OutboxEventType.INVITE, 2, payload, UUID.randomUUID());
        when(outboxRepository.claimPendingBatch(50)).thenReturn(List.of(outboxEntry));
        when(bookingRepository.findAllByIdsWithGraph(anyList())).thenReturn(List.of());
        when(cipher.open(anyString())).thenThrow(new IllegalStateException(
                "OutboxPayloadCipher open failed — corrupt or tampered ciphertext"));

        realMapperWorker().drain();

        assertThat(outboxEntry.getStatus()).isEqualTo(OutboxStatus.DEAD);
        assertThat(outboxEntry.getAttempts()).isEqualTo(3);
        assertThat(outboxEntry.getLastError())
                .isNotNull()
                .contains("OutboxPayloadCipher")
                // Sanitiser must not leak plaintext fragments or sealed Base64.
                .doesNotContain("v1:CORRUPT")
                .doesNotContain("+380")
                .doesNotContain("token=");
        verify(notificationService, never()).sendStaffInviteSms(any(), any(), any());
    }

    // ── Test 3c: INVITE missing inviteUrlSealed → dead-letter, cipher untouched ─

    @Test
    @DisplayName("entry transitions to DEAD without invoking cipher when inviteUrlSealed is missing from payload")
    void should_dead_letter_when_inviteUrlSealedMissing() throws Exception {
        String payload = REAL_MAPPER.writeValueAsString(Map.of(
                "phoneSealed", "v1:PHONE",
                "salonName", "Beauty"));
        NotificationOutboxEntry outboxEntry = entry(OutboxEventType.INVITE, 2, payload, UUID.randomUUID());
        when(outboxRepository.claimPendingBatch(50)).thenReturn(List.of(outboxEntry));
        when(bookingRepository.findAllByIdsWithGraph(anyList())).thenReturn(List.of());

        realMapperWorker().drain();

        assertThat(outboxEntry.getStatus()).isEqualTo(OutboxStatus.DEAD);
        assertThat(outboxEntry.getAttempts()).isEqualTo(3);
        assertThat(outboxEntry.getLastError())
                .isNotNull()
                .contains("missing inviteUrlSealed");
        verify(cipher, never()).open(anyString());
        verify(notificationService, never()).sendStaffInviteSms(any(), any(), any());
    }

    // ── Test 4: failure below MAX_ATTEMPTS → PENDING ──────────────────────────

    @Test
    @DisplayName("status set to PENDING and attempts incremented when delivery fails below max attempts")
    void should_setStatusToPending_when_deliveryFailsAndAttemptsLessThanMax() {
        UUID bookingId = UUID.randomUUID();
        NotificationOutboxEntry outboxEntry = entry(OutboxEventType.NEW_BOOKING, 0, null, bookingId);
        Booking booking = mock(Booking.class);

        when(outboxRepository.claimPendingBatch(50)).thenReturn(List.of(outboxEntry));
        when(booking.getId()).thenReturn(bookingId);
        when(bookingRepository.findAllByIdsWithGraph(anyList())).thenReturn(List.of(booking));
        doThrow(new RuntimeException("dispatch error")).when(notificationService).notifyNewBooking(BookingVisit.single(booking));

        worker.drain();

        assertThat(outboxEntry.getStatus()).isEqualTo(OutboxStatus.PENDING);
        assertThat(outboxEntry.getAttempts()).isEqualTo(1);
        assertThat(outboxEntry.getLastError()).isNotNull().contains("dispatch error");
    }

    // ── Test 5: failure at MAX_ATTEMPTS → DEAD ────────────────────────────────

    @Test
    @DisplayName("status set to DEAD and attempts set to MAX when delivery fails at max attempts")
    void should_setStatusToDead_when_deliveryFailsAtMaxAttempts() {
        UUID bookingId = UUID.randomUUID();
        // attempts=2 means this is the 3rd attempt (MAX_ATTEMPTS=3), so it goes DEAD.
        NotificationOutboxEntry outboxEntry = entry(OutboxEventType.NEW_BOOKING, 2, null, bookingId);
        Booking booking = mock(Booking.class);

        when(outboxRepository.claimPendingBatch(50)).thenReturn(List.of(outboxEntry));
        when(booking.getId()).thenReturn(bookingId);
        when(bookingRepository.findAllByIdsWithGraph(anyList())).thenReturn(List.of(booking));
        doThrow(new RuntimeException("persistent failure")).when(notificationService).notifyNewBooking(BookingVisit.single(booking));

        worker.drain();

        assertThat(outboxEntry.getStatus()).isEqualTo(OutboxStatus.DEAD);
        assertThat(outboxEntry.getAttempts()).isEqualTo(3);
    }

    // ── Test 6: lastError is truncated to 500 characters ─────────────────────

    @Test
    @DisplayName("lastError is truncated to 500 characters when exception message exceeds limit")
    void should_truncateLastError_when_exceptionMessageExceeds500Chars() {
        UUID bookingId = UUID.randomUUID();
        NotificationOutboxEntry outboxEntry = entry(OutboxEventType.NEW_BOOKING, 0, null, bookingId);
        Booking booking = mock(Booking.class);

        when(outboxRepository.claimPendingBatch(50)).thenReturn(List.of(outboxEntry));
        when(booking.getId()).thenReturn(bookingId);
        when(bookingRepository.findAllByIdsWithGraph(anyList())).thenReturn(List.of(booking));
        doThrow(new RuntimeException("x".repeat(600))).when(notificationService).notifyNewBooking(BookingVisit.single(booking));

        worker.drain();

        assertThat(outboxEntry.getLastError()).isNotNull();
        assertThat(outboxEntry.getLastError().length()).isLessThanOrEqualTo(500);
    }

    // ── Test 7: mixed batch — success + failure proceed independently ─────────

    @Test
    @DisplayName("entire batch is processed: successful entries get SENT, failed entry gets PENDING")
    void should_processEntireBatch_when_mixedSuccessAndFailure() {
        UUID bookingId1 = UUID.randomUUID();
        UUID bookingId2 = UUID.randomUUID();
        UUID bookingId3 = UUID.randomUUID();

        NotificationOutboxEntry entry1 = entry(OutboxEventType.NEW_BOOKING,    0, null, bookingId1);
        NotificationOutboxEntry entry2 = entry(OutboxEventType.NEW_BOOKING,    0, null, bookingId2);
        NotificationOutboxEntry entry3 = entry(OutboxEventType.STATUS_CHANGED, 0, null, bookingId3);

        Booking booking1 = mock(Booking.class);
        Booking booking2 = mock(Booking.class);
        Booking booking3 = mock(Booking.class);

        when(outboxRepository.claimPendingBatch(50)).thenReturn(List.of(entry1, entry2, entry3));
        when(booking1.getId()).thenReturn(bookingId1);
        when(booking2.getId()).thenReturn(bookingId2);
        when(booking3.getId()).thenReturn(bookingId3);
        when(bookingRepository.findAllByIdsWithGraph(anyList())).thenReturn(List.of(booking1, booking2, booking3));
        doThrow(new RuntimeException("status change failed"))
                .when(notificationService).notifyBookingStatusChanged(eq(BookingVisit.single(booking3)), any());

        worker.drain();

        assertThat(entry1.getStatus()).isEqualTo(OutboxStatus.SENT);
        assertThat(entry2.getStatus()).isEqualTo(OutboxStatus.SENT);
        assertThat(entry3.getStatus()).isEqualTo(OutboxStatus.PENDING);
        verify(outboxRepository, times(1)).claimPendingBatch(50);
    }

    // ── Test 8: URL query string token is redacted from lastError ─────────────

    @Test
    @DisplayName("query-string token is redacted from lastError when exception message contains ?token=...")
    void should_redactQueryString_when_exceptionMessageContainsTokenInQueryParam() {
        UUID bookingId = UUID.randomUUID();
        NotificationOutboxEntry outboxEntry = entry(OutboxEventType.NEW_BOOKING, 0, null, bookingId);
        Booking booking = mock(Booking.class);

        when(outboxRepository.claimPendingBatch(50)).thenReturn(List.of(outboxEntry));
        when(booking.getId()).thenReturn(bookingId);
        when(bookingRepository.findAllByIdsWithGraph(anyList())).thenReturn(List.of(booking));
        doThrow(new RuntimeException("Request failed: https://api.example.com/send?token=abc123secret"))
                .when(notificationService).notifyNewBooking(BookingVisit.single(booking));

        worker.drain();

        assertThat(outboxEntry.getLastError())
                .isNotNull()
                .doesNotContain("abc123secret");
    }

    // ── Test 9: JWT-shaped token is redacted from lastError ───────────────────

    @Test
    @DisplayName("JWT-shaped value is redacted from lastError when exception message contains header.payload.signature")
    void should_redactJwtShape_when_exceptionMessageContainsJwtToken() {
        UUID bookingId = UUID.randomUUID();
        NotificationOutboxEntry outboxEntry = entry(OutboxEventType.NEW_BOOKING, 0, null, bookingId);
        Booking booking = mock(Booking.class);

        // Each segment must be 20+ chars to trigger the JWT pattern.
        String segment = "a".repeat(20);
        String jwtLike = segment + "." + segment + "." + segment;

        when(outboxRepository.claimPendingBatch(50)).thenReturn(List.of(outboxEntry));
        when(booking.getId()).thenReturn(bookingId);
        when(bookingRepository.findAllByIdsWithGraph(anyList())).thenReturn(List.of(booking));
        doThrow(new RuntimeException("Auth header invalid: " + jwtLike))
                .when(notificationService).notifyNewBooking(BookingVisit.single(booking));

        worker.drain();

        assertThat(outboxEntry.getLastError())
                .isNotNull()
                .doesNotContain(jwtLike);
    }

    // ── Test 10: CLIENT_CANCELLED arm dispatches to notifyClientCancelled ─────

    @Test
    @DisplayName("notifyClientCancelled is called and status set to SENT when CLIENT_CANCELLED entry processed")
    void should_callNotifyClientCancelled_when_clientCancelledEntryProcessed() {
        UUID bookingId = UUID.randomUUID();
        NotificationOutboxEntry outboxEntry = entry(OutboxEventType.CLIENT_CANCELLED, 0, null, bookingId);
        Booking booking = mock(Booking.class);

        when(outboxRepository.claimPendingBatch(50)).thenReturn(List.of(outboxEntry));
        when(booking.getId()).thenReturn(bookingId);
        when(bookingRepository.findAllByIdsWithGraph(anyList())).thenReturn(List.of(booking));

        worker.drain();

        verify(notificationService, times(1)).notifyClientCancelled(booking);
        assertThat(outboxEntry.getStatus()).isEqualTo(OutboxStatus.SENT);
    }

    @Test
    @DisplayName("Phase 496: a CLIENT_CANCEL_RECEIPT row → notifyClientCancelReceipt only, never the master's e-mail")
    void should_callNotifyClientCancelReceipt_when_cancelReceiptEntryProcessed() {
        // Arrange
        UUID bookingId = UUID.randomUUID();
        NotificationOutboxEntry outboxEntry = entry(OutboxEventType.CLIENT_CANCEL_RECEIPT, 0, null, bookingId);
        Booking booking = mock(Booking.class);
        when(outboxRepository.claimPendingBatch(50)).thenReturn(List.of(outboxEntry));
        when(booking.getId()).thenReturn(bookingId);
        when(bookingRepository.findAllByIdsWithGraph(anyList())).thenReturn(List.of(booking));

        // Act
        worker.drain();

        // Assert
        verify(notificationService).notifyClientCancelReceipt(booking);
        verify(notificationService, never()).notifyClientCancelled(any(Booking.class));
        assertThat(outboxEntry.getStatus()).isEqualTo(OutboxStatus.SENT);
    }

    @Test
    @DisplayName("Phase 496: a CLIENT_RESCHEDULE_RECEIPT row → notifyClientRescheduleReceipt only, never the master's")
    void should_callNotifyClientRescheduleReceipt_when_rescheduleReceiptEntryProcessed() {
        // Arrange
        UUID bookingId = UUID.randomUUID();
        NotificationOutboxEntry outboxEntry = entry(OutboxEventType.CLIENT_RESCHEDULE_RECEIPT, 0, null, bookingId);
        Booking booking = mock(Booking.class);
        when(outboxRepository.claimPendingBatch(50)).thenReturn(List.of(outboxEntry));
        when(booking.getId()).thenReturn(bookingId);
        when(bookingRepository.findAllByIdsWithGraph(anyList())).thenReturn(List.of(booking));

        // Act
        worker.drain();

        // Assert
        verify(notificationService).notifyClientRescheduleReceipt(booking);
        verify(notificationService, never()).notifyBookingRescheduled(any());
        assertThat(outboxEntry.getStatus()).isEqualTo(OutboxStatus.SENT);
    }

    @Test
    @DisplayName("Phase 496: a failed receipt row retries alone — the master's CLIENT_CANCELLED row of the same booking "
            + "is SENT once and never re-dispatched")
    void should_retryOnlyReceiptRow_when_receiptSendFails() {
        // Arrange
        UUID bookingId = UUID.randomUUID();
        NotificationOutboxEntry masterRow = entry(OutboxEventType.CLIENT_CANCELLED, 0, null, bookingId);
        NotificationOutboxEntry receiptRow = entry(OutboxEventType.CLIENT_CANCEL_RECEIPT, 0, null, bookingId);
        Booking booking = mock(Booking.class);
        when(outboxRepository.claimPendingBatch(50)).thenReturn(List.of(masterRow, receiptRow));
        when(booking.getId()).thenReturn(bookingId);
        when(bookingRepository.findAllByIdsWithGraph(anyList())).thenReturn(List.of(booking));
        doThrow(new EmailDeliveryException("email/booking-cancelled-client", true))
                .when(notificationService).notifyClientCancelReceipt(booking);

        // Act
        worker.drain();

        // Assert
        verify(notificationService, times(1)).notifyClientCancelled(booking);
        assertThat(masterRow.getStatus()).isEqualTo(OutboxStatus.SENT);
        assertThat(receiptRow.getStatus()).isEqualTo(OutboxStatus.PENDING);
        assertThat(receiptRow.getAttempts()).isEqualTo(1);
    }

    // ── Test 10b: CLOSURE_REMINDER dispatches to notifyClosureReminder (Phase 29.5) ──

    @Test
    @DisplayName("notifyClosureReminder is called and status set to SENT when CLOSURE_REMINDER entry processed")
    void should_callNotifyClosureReminder_when_closureReminderEntryProcessed() {
        UUID bookingId = UUID.randomUUID();
        NotificationOutboxEntry outboxEntry = entry(OutboxEventType.CLOSURE_REMINDER, 0, null, bookingId);
        Booking booking = mock(Booking.class);

        when(outboxRepository.claimPendingBatch(50)).thenReturn(List.of(outboxEntry));
        when(booking.getId()).thenReturn(bookingId);
        when(bookingRepository.findAllByIdsWithGraph(anyList())).thenReturn(List.of(booking));

        worker.drain();

        verify(notificationService, times(1)).notifyClosureReminder(booking);
        // CLOSURE_REMINDER must never route through notifyReviewRequested — the mass-mail vector
        // this whole track was designed to avoid coupling to.
        verify(notificationService, never()).notifyReviewRequested(any());
        assertThat(outboxEntry.getStatus()).isEqualTo(OutboxStatus.SENT);
    }

    // ── Test 10c: SALON_CLOSED dispatches to notifySalonClosed as a VISIT (Phase 269/293) ──

    @Test
    @DisplayName("notifySalonClosed is called with the resolved visit and status set to SENT when "
            + "SALON_CLOSED entry processed")
    void should_callNotifySalonClosed_when_salonClosedEntryProcessed() {
        UUID bookingId = UUID.randomUUID();
        NotificationOutboxEntry outboxEntry = entry(OutboxEventType.SALON_CLOSED, 0, null, bookingId);
        org.springframework.test.util.ReflectionTestUtils.setField(outboxEntry, "id", UUID.randomUUID());
        Booking booking = mock(Booking.class);

        when(outboxRepository.claimPendingBatch(50)).thenReturn(List.of(outboxEntry));
        when(booking.getId()).thenReturn(bookingId);
        when(bookingRepository.findAllByIdsWithGraph(anyList())).thenReturn(List.of(booking));

        worker.drain();

        // SALON_CLOSED is visit-aware (VISIT_AWARE_EVENTS) so it must route through the resolved
        // BookingVisit, exactly like NEW_BOOKING/STATUS_CHANGED — not a bare Booking.
        verify(notificationService, times(1)).notifySalonClosed(eq(BookingVisit.single(booking)), eq(outboxEntry.getId()));
        assertThat(outboxEntry.getStatus()).isEqualTo(OutboxStatus.SENT);
    }

    // ── Test 10d: MASTER_REMOVED dispatches to notifyMasterRemoved as a VISIT (Phase 298) ──
    //
    // Phase 298 case 6 (D1 drain pin): the failure mode this phase can most plausibly ship
    // silently is enqueuing MASTER_REMOVED rows that the drain worker's switch has no case for —
    // the row sits enqueued, nothing ever sends, and no test that only asserts the outbox row
    // would notice. Deleting `case MASTER_REMOVED ->` from the switch must turn THIS test red.

    @Test
    @DisplayName("notifyMasterRemoved is called with the resolved visit and status set to SENT "
            + "when MASTER_REMOVED entry processed")
    void should_callNotifyMasterRemoved_when_masterRemovedEntryProcessed() {
        UUID bookingId = UUID.randomUUID();
        NotificationOutboxEntry outboxEntry = entry(OutboxEventType.MASTER_REMOVED, 0, null, bookingId);
        Booking booking = mock(Booking.class);

        when(outboxRepository.claimPendingBatch(50)).thenReturn(List.of(outboxEntry));
        when(booking.getId()).thenReturn(bookingId);
        when(bookingRepository.findAllByIdsWithGraph(anyList())).thenReturn(List.of(booking));

        worker.drain();

        // MASTER_REMOVED is visit-aware (VISIT_AWARE_EVENTS), exactly like SALON_CLOSED — must
        // route through the resolved BookingVisit, not a bare Booking.
        verify(notificationService, times(1)).notifyMasterRemoved(eq(BookingVisit.single(booking)), any());
        assertThat(outboxEntry.getStatus()).isEqualTo(OutboxStatus.SENT);
    }

    // ── Test 11: booking deleted between enqueue and drain → PENDING ──────────

    @Test
    @DisplayName("status set to PENDING and lastError populated when booking not found in cache")
    void should_setStatusToPending_when_bookingNotFoundInCache() {
        UUID bookingId = UUID.randomUUID();
        NotificationOutboxEntry outboxEntry = entry(OutboxEventType.NEW_BOOKING, 0, null, bookingId);

        when(outboxRepository.claimPendingBatch(50)).thenReturn(List.of(outboxEntry));
        when(bookingRepository.findAllByIdsWithGraph(anyList())).thenReturn(List.of());

        worker.drain();

        assertThat(outboxEntry.getStatus()).isEqualTo(OutboxStatus.PENDING);
        assertThat(outboxEntry.getAttempts()).isEqualTo(1);
        assertThat(outboxEntry.getLastError()).isNotNull();
    }

    // ── Test A: empty batch no-op ─────────────────────────────────────────────

    @Test
    @DisplayName("drain does nothing when claimPendingBatch returns empty list")
    void should_doNothing_when_batchIsEmpty() {
        when(outboxRepository.claimPendingBatch(50)).thenReturn(List.of());

        worker.drain();

        verify(notificationService, never()).notifyNewBooking(any());
        verify(notificationService, never()).notifyBookingStatusChanged(any(), any());
        verify(notificationService, never()).notifyRequestDecided(any(), any(), any());
    }

    // ── Test B: Bearer header token redaction ─────────────────────────────────

    @Test
    @DisplayName("Bearer header token is redacted from lastError")
    void should_redactBearerToken_when_exceptionMessageContainsBearerHeader() {
        UUID bookingId = UUID.randomUUID();
        NotificationOutboxEntry outboxEntry = entry(OutboxEventType.NEW_BOOKING, 0, null, bookingId);
        Booking booking = mock(Booking.class);

        when(outboxRepository.claimPendingBatch(50)).thenReturn(List.of(outboxEntry));
        when(booking.getId()).thenReturn(bookingId);
        when(bookingRepository.findAllByIdsWithGraph(anyList())).thenReturn(List.of(booking));
        doThrow(new RuntimeException("Authorization: Bearer eyJhbGciOiJIUzI1NiJ9.secret.sig"))
                .when(notificationService).notifyNewBooking(BookingVisit.single(booking));

        worker.drain();

        assertThat(outboxEntry.getLastError())
                .isNotNull()
                .doesNotContain("eyJhbGciOiJIUzI1NiJ9")
                .doesNotContain("secret");
    }

    // ── Test D: purgeStaleOutboxRows deletes SENT and DEAD, not PENDING ─────────

    @Test
    @DisplayName("purge batch is called with SENT and DEAD statuses, a 30-day cutoff and the batch size")
    void should_callDeleteWithCorrectStatusesAndCutoff_when_purgeStaleOutboxRowsCalled() {
        // Arrange
        ArgumentCaptor<Collection<String>> statusCaptor =
                ArgumentCaptor.forClass((Class) Collection.class);
        ArgumentCaptor<Instant> cutoffCaptor = ArgumentCaptor.forClass(Instant.class);

        // Act
        worker.purgeStaleOutboxRows();

        // Assert — statuses and cutoff
        verify(outboxRepository).deleteTerminalBatchBefore(
                statusCaptor.capture(), cutoffCaptor.capture(),
                org.mockito.ArgumentMatchers.eq(NotificationOutboxDrainWorker.PURGE_BATCH_SIZE));

        assertThat(statusCaptor.getValue())
                .as("purge status list must be exactly SENT and DEAD")
                .containsExactlyInAnyOrder(OutboxStatus.SENT.name(), OutboxStatus.DEAD.name());

        Instant expectedCutoff = Instant.now().minus(java.time.Duration.ofDays(30));
        assertThat(cutoffCaptor.getValue())
                .as("cutoff must be within 5 seconds of 30 days ago")
                .isBetween(expectedCutoff.minusSeconds(5), expectedCutoff.plusSeconds(5));
    }

    @Test
    @DisplayName("purge batch is never called with PENDING in the status list")
    void should_notIncludePendingInPurge_when_purgeStaleOutboxRowsCalled() {
        // Arrange
        ArgumentCaptor<Collection<String>> statusCaptor =
                ArgumentCaptor.forClass((Class) Collection.class);

        // Act
        worker.purgeStaleOutboxRows();

        // Assert — PENDING must never appear in the delete predicate
        verify(outboxRepository).deleteTerminalBatchBefore(
                statusCaptor.capture(), any(Instant.class), org.mockito.ArgumentMatchers.anyInt());

        assertThat(statusCaptor.getValue())
                .as("PENDING rows must never be purged by the TTL job")
                .doesNotContain(OutboxStatus.PENDING.name());
    }

    @Test
    @DisplayName("purge loops while a batch is full, stops on the first short batch, all with the same cutoff")
    void should_loopUntilShortBatch_when_purgeBacklogSpansSeveralBatches() {
        // Arrange — two full batches, then a short one
        int full = NotificationOutboxDrainWorker.PURGE_BATCH_SIZE;
        when(outboxRepository.deleteTerminalBatchBefore(
                org.mockito.ArgumentMatchers.anyCollection(), any(Instant.class), org.mockito.ArgumentMatchers.anyInt()))
                .thenReturn(full, full, 7);
        ArgumentCaptor<Instant> cutoffCaptor = ArgumentCaptor.forClass(Instant.class);

        // Act
        worker.purgeStaleOutboxRows();

        // Assert
        verify(outboxRepository, times(3)).deleteTerminalBatchBefore(
                org.mockito.ArgumentMatchers.anyCollection(), cutoffCaptor.capture(),
                org.mockito.ArgumentMatchers.anyInt());
        assertThat(cutoffCaptor.getAllValues()).as("one cutoff for the whole run").containsOnly(cutoffCaptor.getValue());
    }

    @Test
    @DisplayName("purge stops at the per-run batch ceiling even when every batch is full")
    void should_stopAtMaxBatches_when_everyBatchIsFull() {
        // Arrange
        when(outboxRepository.deleteTerminalBatchBefore(
                org.mockito.ArgumentMatchers.anyCollection(), any(Instant.class), org.mockito.ArgumentMatchers.anyInt()))
                .thenReturn(NotificationOutboxDrainWorker.PURGE_BATCH_SIZE);

        // Act
        worker.purgeStaleOutboxRows();

        // Assert
        verify(outboxRepository, times(NotificationOutboxDrainWorker.PURGE_MAX_BATCHES)).deleteTerminalBatchBefore(
                org.mockito.ArgumentMatchers.anyCollection(), any(Instant.class), org.mockito.ArgumentMatchers.anyInt());
    }

    // ── Test C: malformed INVITE JSON payload → dead-letter ───────────────────

    @Test
    @DisplayName("INVITE entry with malformed JSON payload is dead-lettered without throwing")
    void should_setStatusToPending_when_invitePayloadIsInvalidJson() {
        NotificationOutboxDrainWorker workerWithRealMapper = new NotificationOutboxDrainWorker(
                outboxRepository, notificationService, bookingRepository, visitResolver, REAL_MAPPER, cipher, inAppPushDispatcher, meterRegistry, requestDecisionLoader,
                org.mockito.Mockito.mock(com.beautica.user.security.TelegramLinkedMailer.class),
                telegramDispatcher);
        ReflectionTestUtils.setField(workerWithRealMapper, "self", workerWithRealMapper);

        UUID aggregateId = UUID.randomUUID();
        NotificationOutboxEntry outboxEntry = entry(OutboxEventType.INVITE, 0, "NOT_JSON", aggregateId);

        when(outboxRepository.claimPendingBatch(50)).thenReturn(List.of(outboxEntry));
        when(bookingRepository.findAllByIdsWithGraph(anyList())).thenReturn(List.of());

        workerWithRealMapper.drain();

        assertThat(outboxEntry.getStatus()).isIn(OutboxStatus.PENDING, OutboxStatus.DEAD);
        assertThat(outboxEntry.getLastError()).isNotNull();
        verify(notificationService, never()).notifyRequestDecided(any(), any(), any());
    }

    // ── Phase 431 audit-fix cycle 1: the performing-master mail is its own row ─────────────────

    private static final String PROVIDER_RESCHEDULE_PAYLOAD = "{\"initiatedBy\":\"PROVIDER\",\"startsAt\":\"1785600000\"}";

    private static String actorPayload(UUID actor) {
        return "{\"actorUserId\":\"" + actor + "\"}";
    }

    @Test
    @DisplayName("Phase 431: the guest SMS row is back-pressured and retried, the master row is sent ONCE — the "
            + "master mail is never repeated by the guest row's re-queue")
    void should_sendMasterEmailOnce_when_guestSmsBackpressuredThenRetried() {
        NotificationOutboxDrainWorker w = workerWithRealMapper();
        UUID bookingId = UUID.randomUUID();
        UUID actor = UUID.randomUUID();
        NotificationOutboxEntry guestRow = entry(OutboxEventType.BOOKING_RESCHEDULED, 0, PROVIDER_RESCHEDULE_PAYLOAD, bookingId);
        NotificationOutboxEntry masterRow = entry(OutboxEventType.MASTER_BOOKING_RESCHEDULED, 0, actorPayload(actor), bookingId);
        Booking booking = mock(Booking.class);
        when(booking.getId()).thenReturn(bookingId);
        when(bookingRepository.findAllByIdsWithGraph(anyList())).thenReturn(List.of(booking));
        when(outboxRepository.claimPendingBatch(50))
                .thenReturn(List.of(guestRow, masterRow))
                .thenReturn(List.of(guestRow));
        doThrow(new com.beautica.notification.sms.SmsBackpressureException("saturated"))
                .doNothing()
                .when(notificationService).notifyBookingRescheduledClient(booking, null, 1785600000L);

        w.drain();
        assertThat(guestRow.getStatus()).isEqualTo(OutboxStatus.PENDING);
        assertThat(masterRow.getStatus()).isEqualTo(OutboxStatus.SENT);
        w.drain();

        assertThat(guestRow.getStatus()).isEqualTo(OutboxStatus.SENT);
        assertThat(guestRow.getAttempts()).as("back-pressure is not an attempt").isZero();
        verify(notificationService, times(1)).notifyMasterOfProviderReschedule(booking, actor);
        verify(notificationService, times(2)).notifyBookingRescheduledClient(booking, null, 1785600000L);
    }

    @Test
    @DisplayName("Phase 431: a permanently failing master mail walks only ITS row to DEAD — the guest row is SENT")
    void should_stillSendGuestSms_when_masterEmailPermanentlyFails() {
        NotificationOutboxDrainWorker w = workerWithRealMapper();
        UUID bookingId = UUID.randomUUID();
        UUID actor = UUID.randomUUID();
        NotificationOutboxEntry guestRow = entry(OutboxEventType.BOOKING_RESCHEDULED, 0, PROVIDER_RESCHEDULE_PAYLOAD, bookingId);
        NotificationOutboxEntry masterRow = entry(OutboxEventType.MASTER_BOOKING_RESCHEDULED,
                NotificationOutboxDrainWorker.MAX_ATTEMPTS - 1, actorPayload(actor), bookingId);
        Booking booking = mock(Booking.class);
        when(booking.getId()).thenReturn(bookingId);
        when(bookingRepository.findAllByIdsWithGraph(anyList())).thenReturn(List.of(booking));
        when(outboxRepository.claimPendingBatch(50)).thenReturn(List.of(masterRow, guestRow));
        doThrow(new IllegalStateException("template broken"))
                .when(notificationService).notifyMasterOfProviderReschedule(booking, actor);

        w.drain();

        assertThat(masterRow.getStatus()).isEqualTo(OutboxStatus.DEAD);
        assertThat(guestRow.getStatus()).isEqualTo(OutboxStatus.SENT);
        verify(notificationService).notifyBookingRescheduledClient(booking, null, 1785600000L);
    }

    @Test
    @DisplayName("Phase 431: a legacy PROVIDER row (no startsAt, no actor) drains to SENT through the client path "
            + "with no start, and never reaches the master mail")
    void should_drainLegacyProviderRow_when_payloadPredatesPhase431() {
        NotificationOutboxDrainWorker w = workerWithRealMapper();
        UUID bookingId = UUID.randomUUID();
        NotificationOutboxEntry legacy = entry(OutboxEventType.BOOKING_RESCHEDULED, 0, "{\"initiatedBy\":\"PROVIDER\"}", bookingId);
        Booking booking = mock(Booking.class);
        when(booking.getId()).thenReturn(bookingId);
        when(bookingRepository.findAllByIdsWithGraph(anyList())).thenReturn(List.of(booking));
        when(outboxRepository.claimPendingBatch(50)).thenReturn(List.of(legacy));

        w.drain();

        assertThat(legacy.getStatus()).isEqualTo(OutboxStatus.SENT);
        verify(notificationService).notifyBookingRescheduledClient(booking, null, null);
        verify(notificationService, never()).notifyMasterOfProviderReschedule(any(), any());
        verify(notificationService, never()).notifyBookingRescheduled(any());
    }

    @Test
    @DisplayName("Phase 431: a MASTER_BOOKING_DECLINED row resolves the visit and passes the payload actor")
    void should_dispatchMasterDecline_when_masterDeclinedRowProcessed() {
        NotificationOutboxDrainWorker w = workerWithRealMapper();
        UUID bookingId = UUID.randomUUID();
        UUID actor = UUID.randomUUID();
        NotificationOutboxEntry row = entry(OutboxEventType.MASTER_BOOKING_DECLINED, 0, actorPayload(actor), bookingId);
        Booking booking = mock(Booking.class);
        when(booking.getId()).thenReturn(bookingId);
        when(bookingRepository.findAllByIdsWithGraph(anyList())).thenReturn(List.of(booking));
        when(outboxRepository.claimPendingBatch(50)).thenReturn(List.of(row));

        w.drain();

        assertThat(row.getStatus()).isEqualTo(OutboxStatus.SENT);
        verify(notificationService).notifyMasterOfProviderDecline(BookingVisit.single(booking), actor);
        verify(notificationService, never()).notifyBookingStatusChanged(any(), any());
    }

    @Test
    @DisplayName("Phase 431: an unreadable actor id is treated as unknown (null), never thrown")
    void should_passNullActor_when_actorIdUnreadable() {
        NotificationOutboxDrainWorker w = workerWithRealMapper();
        UUID bookingId = UUID.randomUUID();
        NotificationOutboxEntry row = entry(OutboxEventType.MASTER_BOOKING_RESCHEDULED, 0,
                "{\"actorUserId\":\"not-a-uuid\"}", bookingId);
        Booking booking = mock(Booking.class);
        when(booking.getId()).thenReturn(bookingId);
        when(bookingRepository.findAllByIdsWithGraph(anyList())).thenReturn(List.of(booking));
        when(outboxRepository.claimPendingBatch(50)).thenReturn(List.of(row));

        w.drain();

        assertThat(row.getStatus()).isEqualTo(OutboxStatus.SENT);
        verify(notificationService).notifyMasterOfProviderReschedule(booking, null);
    }

    // ── Phase 668 D5: dead-letter ERROR ───────────────────────────────────────

    private List<String> errorLines() {
        return logAppender.list.stream().filter(e -> e.getLevel() == Level.ERROR)
                .map(ILoggingEvent::getFormattedMessage).toList();
    }

    @Test
    @DisplayName("Phase 668: attempts 1 and 2 of a failing dispatch log no ERROR")
    void should_logNoError_when_failingDispatchBelowMaxAttempts() {
        for (int attempts = 0; attempts < 2; attempts++) {
            UUID bookingId = UUID.randomUUID();
            NotificationOutboxEntry row = entry(OutboxEventType.NEW_BOOKING, attempts, null, bookingId);
            Booking booking = mock(Booking.class);
            when(outboxRepository.claimPendingBatch(50)).thenReturn(List.of(row));
            when(booking.getId()).thenReturn(bookingId);
            when(bookingRepository.findAllByIdsWithGraph(anyList())).thenReturn(List.of(booking));
            doThrow(new RuntimeException("boom")).when(notificationService)
                    .notifyNewBooking(BookingVisit.single(booking));

            worker.drain();
        }

        assertThat(errorLines()).isEmpty();
    }

    @Test
    @DisplayName("Phase 668: attempt 3 on the loop-catch path logs exactly one outbox/dead_letter ERROR without id or error text")
    void should_logOneDeadLetterError_when_loopCatchPathReachesMaxAttempts() {
        UUID bookingId = UUID.randomUUID();
        NotificationOutboxEntry row = entry(OutboxEventType.NEW_BOOKING, 2, null, bookingId);
        Booking booking = mock(Booking.class);
        when(outboxRepository.claimPendingBatch(50)).thenReturn(List.of(row));
        when(booking.getId()).thenReturn(bookingId);
        when(bookingRepository.findAllByIdsWithGraph(anyList())).thenReturn(List.of(booking));
        doThrow(new RuntimeException("secret-provider-text")).when(notificationService)
                .notifyNewBooking(BookingVisit.single(booking));

        worker.drain();

        assertThat(errorLines()).singleElement().satisfies(line -> {
            assertThat(line).contains("service=outbox", "op=dispatch", "reason=dead_letter",
                    "event=NEW_BOOKING", "attempts=3");
            assertThat(line).doesNotContain("secret-provider-text").doesNotContain(String.valueOf(row.getId()));
        });
        assertThat(logAppender.list).filteredOn(e -> e.getLevel() == Level.ERROR).singleElement()
                .satisfies(e -> assertThat(e.getMDCPropertyMap())
                        .containsEntry("ext_call_service", "outbox").containsEntry("ext_call_reason", "dead_letter"));
        assertThat(logAppender.list).filteredOn(e -> e.getLevel() == Level.WARN)
                .anyMatch(e -> e.getFormattedMessage().contains("attempt 3/3: RuntimeException"));
    }

    @Test
    @DisplayName("Phase 668: attempt 3 on the failedAttempt path (push prepare throws) logs exactly one dead_letter ERROR")
    void should_logOneDeadLetterError_when_failedAttemptPathReachesMaxAttempts() {
        NotificationOutboxEntry pushEntry = entry(OutboxEventType.INAPP_PUSH, 2, null, UUID.randomUUID());
        when(outboxRepository.claimPendingBatch(50)).thenReturn(List.of(pushEntry));
        when(bookingRepository.findAllByIdsWithGraph(anyList())).thenReturn(List.of());
        when(inAppPushDispatcher.prepare(any())).thenThrow(new IllegalStateException("boom"));

        worker.drain();

        assertThat(errorLines()).singleElement().satisfies(line -> {
            assertThat(line).contains("reason=dead_letter", "event=INAPP_PUSH", "attempts=3");
            assertThat(line).doesNotContain(String.valueOf(pushEntry.getId()));
        });
    }

    @Test
    @DisplayName("Phase 668: a batch of two rows reaching DEAD logs exactly one dead_letter ERROR per row")
    void should_logOneErrorPerRow_when_batchHasTwoDeadRows() {
        UUID firstId = UUID.randomUUID();
        UUID secondId = UUID.randomUUID();
        NotificationOutboxEntry first = entry(OutboxEventType.NEW_BOOKING, 2, null, firstId);
        NotificationOutboxEntry second = entry(OutboxEventType.NEW_BOOKING, 2, null, secondId);
        Booking firstBooking = mock(Booking.class);
        Booking secondBooking = mock(Booking.class);
        when(firstBooking.getId()).thenReturn(firstId);
        when(secondBooking.getId()).thenReturn(secondId);
        when(outboxRepository.claimPendingBatch(50)).thenReturn(List.of(first, second));
        when(bookingRepository.findAllByIdsWithGraph(anyList())).thenReturn(List.of(firstBooking, secondBooking));
        doThrow(new RuntimeException("boom")).when(notificationService).notifyNewBooking(BookingVisit.single(firstBooking));
        doThrow(new RuntimeException("boom")).when(notificationService).notifyNewBooking(BookingVisit.single(secondBooking));

        worker.drain();

        assertThat(first.getStatus()).isEqualTo(OutboxStatus.DEAD);
        assertThat(second.getStatus()).isEqualTo(OutboxStatus.DEAD);
        assertThat(errorLines()).hasSize(2).allSatisfy(line -> assertThat(line).contains("reason=dead_letter"));
    }

    // ── Phase 772 (D19): the INAPP_TELEGRAM rows ──────────────────────────────

    private static com.beautica.notification.telegram.account.TelegramAccountDispatcher.Plan telegramPlan(UUID row) {
        return new com.beautica.notification.telegram.account.TelegramAccountDispatcher.Plan(
                row, UUID.randomUUID(), 1L, "BOOKING_CREATED", "text");
    }

    private NotificationOutboxEntry telegramEntry(UUID feedRowId) {
        return entry(OutboxEventType.INAPP_TELEGRAM, 0, null, feedRowId);
    }

    @Test
    @DisplayName("INAPP_TELEGRAM ids are prepared once, the plan is dispatched and a planless row ends SENT")
    void should_dispatchTelegramPlan_when_telegramEntriesProcessed() {
        UUID planned = UUID.randomUUID();
        UUID skipped = UUID.randomUUID();
        NotificationOutboxEntry first = telegramEntry(planned);
        NotificationOutboxEntry second = telegramEntry(skipped);
        var plan = telegramPlan(planned);
        when(outboxRepository.claimPendingBatch(50)).thenReturn(List.of(first, second));
        when(telegramDispatcher.prepare(List.of(planned, skipped))).thenReturn(Map.of(planned, plan));

        worker.drain();

        verify(telegramDispatcher).dispatch(plan);
        verify(telegramDispatcher, times(1)).dispatch(any());
        assertThat(List.of(first, second)).allSatisfy(e -> assertThat(e.getStatus()).isEqualTo(OutboxStatus.SENT));
    }

    @Test
    @DisplayName("a full Telegram executor defers only the Telegram rows, 15 s, without counting an attempt")
    void should_deferOnlyTelegramRows_when_telegramExecutorFull() throws Exception {
        NotificationOutboxDrainWorker w = workerWithRealMapper();
        UUID one = UUID.randomUUID();
        UUID two = UUID.randomUUID();
        NotificationOutboxEntry first = telegramEntry(one);
        NotificationOutboxEntry second = telegramEntry(two);
        NotificationOutboxEntry email = emailEntry();
        when(outboxRepository.claimPendingBatch(50)).thenReturn(List.of(first, second, email));
        when(telegramDispatcher.prepare(any()))
                .thenReturn(Map.of(one, telegramPlan(one), two, telegramPlan(two)));
        doThrow(new org.springframework.core.task.TaskRejectedException("full"))
                .when(telegramDispatcher).dispatch(any());

        w.drain();

        verify(telegramDispatcher, times(1)).dispatch(any());
        assertThat(List.of(first, second)).allSatisfy(e -> {
            assertThat(e.getStatus()).isEqualTo(OutboxStatus.PENDING);
            assertThat(e.getAttempts()).isZero();
        });
        verify(outboxRepository, times(2))
                .deferPendingRow(any(), eq(NotificationOutboxDrainWorker.SMS_BACKPRESSURE_DEFER_SECONDS));
        assertThat(email.getStatus()).isEqualTo(OutboxStatus.SENT);
    }

    @Test
    @DisplayName("a Telegram success between e-mail failures does not reset the breaker, and Telegram rows still go out "
            + "while it is open")
    void should_keepEmailBreakerIndependent_when_telegramRowsInterleaved() throws Exception {
        NotificationOutboxDrainWorker w = workerWithRealMapper();
        UUID one = UUID.randomUUID();
        UUID two = UUID.randomUUID();
        NotificationOutboxEntry between = telegramEntry(one);
        NotificationOutboxEntry after = telegramEntry(two);
        NotificationOutboxEntry afterBreaker = emailEntry();
        when(outboxRepository.claimPendingBatch(50)).thenReturn(List.of(
                emailEntry(), emailEntry(), between, emailEntry(), afterBreaker, after));
        when(telegramDispatcher.prepare(any()))
                .thenReturn(Map.of(one, telegramPlan(one), two, telegramPlan(two)));
        doThrow(new EmailDeliveryException("invite", true))
                .when(notificationService).notifyRequestDecided(any(), any(), any());

        w.drain();

        assertThat(afterBreaker.getAttempts()).as("deferred by the e-mail breaker").isEqualTo(1);
        verify(notificationService, times(3)).notifyRequestDecided(any(), any(), any());
        verify(telegramDispatcher, times(2)).dispatch(any());
        assertThat(after.getStatus()).isEqualTo(OutboxStatus.SENT);
    }

    @Test
    @DisplayName("Telegram prepare throwing fails only the Telegram rows; e-mail and push still go out")
    void should_failOnlyTelegramRows_when_telegramPrepareThrows() throws Exception {
        NotificationOutboxDrainWorker w = workerWithRealMapper();
        UUID pushRow = UUID.randomUUID();
        NotificationOutboxEntry push = entry(OutboxEventType.INAPP_PUSH, 0, null, pushRow);
        NotificationOutboxEntry email = emailEntry();
        NotificationOutboxEntry telegram = telegramEntry(UUID.randomUUID());
        var pushPlan = plan();
        when(outboxRepository.claimPendingBatch(50)).thenReturn(List.of(push, email, telegram));
        when(inAppPushDispatcher.prepare(any())).thenReturn(Map.of(pushRow, pushPlan));
        when(telegramDispatcher.prepare(any())).thenThrow(new IllegalStateException("boom"));

        w.drain();

        assertThat(push.getStatus()).isEqualTo(OutboxStatus.SENT);
        assertThat(email.getStatus()).isEqualTo(OutboxStatus.SENT);
        assertThat(telegram.getStatus()).isEqualTo(OutboxStatus.PENDING);
        assertThat(telegram.getAttempts()).isEqualTo(1);
        verify(telegramDispatcher, never()).dispatch(any());
    }

    @Test
    @DisplayName("a batch without Telegram rows does not call the Telegram prepare")
    void should_skipTelegramPrepare_when_batchHasNoTelegramRows() throws Exception {
        NotificationOutboxDrainWorker w = workerWithRealMapper();
        when(outboxRepository.claimPendingBatch(50)).thenReturn(List.of(emailEntry()));

        w.drain();

        verify(telegramDispatcher, never()).prepare(any());
    }

    @Test
    @DisplayName("an open SMS breaker defers only SMS rows: the Telegram rows behind it still go out")
    void should_dispatchTelegramRows_when_smsBreakerOpen() throws Exception {
        NotificationOutboxDrainWorker w = workerWithRealMapper();
        List<NotificationOutboxEntry> sms = inviteSmsBatch(4);
        UUID one = UUID.randomUUID();
        NotificationOutboxEntry telegram = telegramEntry(one);
        List<NotificationOutboxEntry> batch = new java.util.ArrayList<>(sms);
        batch.add(telegram);
        when(outboxRepository.claimPendingBatch(50)).thenReturn(batch);
        var plan = telegramPlan(one);
        when(telegramDispatcher.prepare(any())).thenReturn(Map.of(one, plan));
        doThrow(new com.beautica.notification.sms.SmsDeliveryException("SMS delivery failed", null, true))
                .when(notificationService).sendStaffInviteSms(any(), any(), any());

        w.drain();

        assertThat(sms.get(3).getAttempts()).as("the breaker is open").isZero();
        verify(telegramDispatcher).dispatch(plan);
        assertThat(telegram.getStatus()).isEqualTo(OutboxStatus.SENT);
    }

    @Test
    @DisplayName("three failing Telegram hand-offs trip neither the e-mail nor the SMS breaker")
    void should_tripNoBreaker_when_telegramHandOffsFail() throws Exception {
        NotificationOutboxDrainWorker w = workerWithRealMapper();
        List<UUID> ids = List.of(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());
        List<NotificationOutboxEntry> batch = new java.util.ArrayList<>();
        ids.forEach(id -> batch.add(telegramEntry(id)));
        NotificationOutboxEntry email = emailEntry();
        NotificationOutboxEntry sms = inviteSmsEntry();
        batch.add(email);
        batch.add(sms);
        when(outboxRepository.claimPendingBatch(50)).thenReturn(batch);
        when(cipher.open(anyString())).thenReturn("+380501234560");
        when(telegramDispatcher.prepare(any())).thenReturn(Map.of(
                ids.get(0), telegramPlan(ids.get(0)), ids.get(1), telegramPlan(ids.get(1)),
                ids.get(2), telegramPlan(ids.get(2))));
        doThrow(new IllegalStateException("telegram")).when(telegramDispatcher).dispatch(any());

        w.drain();

        verify(telegramDispatcher, times(3)).dispatch(any());
        assertThat(email.getStatus()).isEqualTo(OutboxStatus.SENT);
        assertThat(sms.getStatus()).isEqualTo(OutboxStatus.SENT);
        assertThat(meterRegistry.counter(NotificationOutboxDrainWorker.METRIC_BREAKER_TRIPS).count()).isZero();
    }
}
