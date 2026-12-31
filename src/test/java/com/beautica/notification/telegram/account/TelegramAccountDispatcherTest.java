package com.beautica.notification.telegram.account;

import com.beautica.auth.Role;
import com.beautica.common.security.PhoneHasher;
import com.beautica.config.PhoneHashPepperConfig;
import com.beautica.config.TelegramAccountProperties;
import com.beautica.config.TelegramProperties;
import com.beautica.notification.inapp.dto.NotificationParams;
import com.beautica.notification.inapp.dto.NotificationResponse;
import com.beautica.notification.inapp.dto.NotificationTarget;
import com.beautica.notification.inapp.dto.TargetKind;
import com.beautica.notification.inapp.entity.InAppNotification;
import com.beautica.notification.inapp.entity.InAppNotificationType;
import com.beautica.notification.inapp.repository.InAppNotificationRepository;
import com.beautica.notification.inapp.service.NotificationViewAssembler;
import com.beautica.notification.telegram.TelegramDeliveryException;
import com.beautica.notification.telegram.TelegramMessenger;
import com.beautica.notification.telegram.TelegramNotAllowListedException;
import com.beautica.notification.telegram.TelegramRecipientGoneException;
import com.beautica.notification.telegram.TelegramSendRejectedException;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.core.task.SyncTaskExecutor;
import org.springframework.transaction.PlatformTransactionManager;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("TelegramAccountDispatcher — D17, D18, D21 (phase 772)")
class TelegramAccountDispatcherTest {

    private static final Instant NOW = Instant.parse("2026-10-01T09:00:00Z");
    private static final long CHAT = 772_555L;
    private static final String PHONE = "+380630000001";
    private static final String BASE = "https://beautica.app";

    private final PhoneHasher hasher =
            new PhoneHasher(new PhoneHashPepperConfig("unit-test-pepper-unit-test-pepper-0123456789"));
    private final TelegramAccountLinkRepository links = mock(TelegramAccountLinkRepository.class);
    private final TelegramAccountLinkService linkService = mock(TelegramAccountLinkService.class);
    private final InAppNotificationRepository feed = mock(InAppNotificationRepository.class);
    private final NotificationViewAssembler assembler = mock(NotificationViewAssembler.class);
    private final TelegramMessenger messenger = mock(TelegramMessenger.class);
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final TelegramProperties telegram = mock(TelegramProperties.class);
    private final TelegramAccountProperties account = mock(TelegramAccountProperties.class);

    private TelegramAccountDispatcher dispatcher;

    @BeforeEach
    void setUp() {
        when(telegram.enabled()).thenReturn(true);
        when(account.allows(Role.CLIENT)).thenReturn(true);
        dispatcher = new TelegramAccountDispatcher(links,
                new TelegramAccountSendRules(links, telegram, account, hasher), linkService, feed, assembler,
                messenger, new SyncTaskExecutor(),
                mock(PlatformTransactionManager.class), meters, Clock.fixed(NOW, ZoneOffset.UTC), BASE);
    }

    /** One eligible row; each test changes one field. */
    private final class Facts implements TelegramAccountLinkRepository.DeliveryFacts {
        private final UUID notificationId = UUID.randomUUID();
        private final UUID userId = UUID.randomUUID();
        private final UUID bookingId = UUID.randomUUID();
        private boolean read;
        private Instant createdAt = NOW.minusSeconds(30);
        private Instant linkedAt = NOW.minus(Duration.ofDays(3));
        private String type = InAppNotificationType.BOOKING_CREATED.name();
        private String linkStatus = "ACTIVE";
        private String bookingStatus = "CONFIRMED";
        private String role = "CLIENT";
        private Instant startsAt = NOW.plus(Duration.ofDays(1));

        @Override public UUID getNotificationId() { return notificationId; }
        @Override public UUID getUserId() { return userId; }
        @Override public String getType() { return type; }
        @Override public boolean getAlreadyRead() { return read; }
        @Override public Instant getCreatedAt() { return createdAt; }
        @Override public String getBookingStatus() { return bookingStatus; }
        @Override public Instant getStartsAt() { return startsAt; }
        @Override public Long getChatId() { return CHAT; }
        @Override public String getLinkStatus() { return linkStatus; }
        @Override public Instant getLinkedAt() { return linkedAt; }
        @Override public byte[] getPhoneHash() { return hasher.hash(PHONE).hash(); }
        @Override public String getRole() { return role; }
        @Override public boolean getActive() { return true; }
        @Override public String getVerifiedPhone() { return PHONE; }
    }

    private void world(String service, Facts... facts) {
        world("Салон", service, 1, facts);
    }

    /** As the real write path: a row about {@code serviceCount > 1} services is a visit row without a booking id. */
    private void world(String counterpart, String service, int serviceCount, Facts... facts) {
        List<Facts> all = List.of(facts);
        when(links.findDeliveryFacts(anyCollection())).thenAnswer(call -> {
            Collection<UUID> ids = call.getArgument(0);
            return all.stream().filter(f -> ids.contains(f.notificationId))
                    .map(TelegramAccountLinkRepository.DeliveryFacts.class::cast).toList();
        });
        List<InAppNotification> rows = new ArrayList<>();
        for (Facts f : all) {
            InAppNotification row = mock(InAppNotification.class);
            when(row.getId()).thenReturn(f.notificationId);
            when(row.getType()).thenReturn(InAppNotificationType.valueOf(f.type));
            when(row.getBookingId()).thenReturn(serviceCount == 1 ? f.bookingId : null);
            rows.add(row);
        }
        when(feed.findAllForPushDispatch(anyCollection())).thenReturn(rows);
        NotificationParams params = new NotificationParams(
                counterpart, service, serviceCount, NOW.plus(Duration.ofDays(1)), null, null, null, null, null, null, null, null);
        when(assembler.assembleForRecipients(any(), any())).thenReturn(all.stream().collect(Collectors.toMap(
                f -> f.notificationId,
                f -> new NotificationResponse(f.notificationId, InAppNotificationType.valueOf(f.type),
                        f.createdAt, false,
                        new NotificationTarget(TargetKind.BOOKING, f.bookingId, null, null), params))));
    }

    private Map<UUID, TelegramAccountDispatcher.Plan> prepare(Facts... facts) {
        return dispatcher.prepare(java.util.Arrays.stream(facts).map(f -> f.notificationId).toList());
    }

    private double counted(String result) {
        return meters.find(TelegramAccountDispatcher.METRIC).tag("result", result).counters().stream()
                .mapToDouble(c -> c.count()).sum();
    }

    private Facts sendOne() {
        Facts facts = new Facts();
        world("Манікюр", facts);
        dispatcher.dispatch(prepare(facts).get(facts.notificationId));
        return facts;
    }

    @Test
    @DisplayName("sent: title, push body and the booking link")
    void should_countSent_when_messageDelivered() {
        Facts facts = sendOne();

        verify(messenger).sendWaiting(org.mockito.ArgumentMatchers.eq(CHAT), org.mockito.ArgumentMatchers.argThat(
                text -> text.startsWith("Вас записано\nМанікюр, ")
                        && text.endsWith("\n" + BASE + "/bookings/" + facts.bookingId)));
        assertThat(counted("sent")).isEqualTo(1);
    }

    @Test
    @DisplayName("gone: counted and the link is marked blocked")
    void should_blockLink_when_recipientGone() {
        doThrow(new TelegramRecipientGoneException("gone")).when(messenger).sendWaiting(anyLong(), anyString());

        Facts facts = sendOne();

        verify(linkService).markBlocked(facts.userId, CHAT);
        assertThat(counted("gone")).isEqualTo(1);
    }

    @ParameterizedTest
    @CsvSource({"not_allow_listed", "rejected", "transient"})
    @DisplayName("each provider failure has its own result and nothing is repeated")
    void should_countFailureResult_when_sendFails(String result) {
        RuntimeException failure = switch (result) {
            case "not_allow_listed" -> new TelegramNotAllowListedException("x");
            case "rejected" -> new TelegramSendRejectedException("x");
            default -> new TelegramDeliveryException("x");
        };
        doThrow(failure).when(messenger).sendWaiting(anyLong(), anyString());

        sendOne();

        assertThat(counted(result)).isEqualTo(1);
        verify(messenger, times(1)).sendWaiting(anyLong(), anyString());
        verify(linkService, never()).markBlocked(any(), anyLong());
    }

    @Test
    @DisplayName("a feed row already read is skipped")
    void should_skipRead_when_feedRowRead() {
        Facts facts = new Facts();
        facts.read = true;
        world("Манікюр", facts);

        assertThat(prepare(facts)).isEmpty();
        assertThat(counted("skipped_read")).isEqualTo(1);
    }

    @Test
    @DisplayName("a blocked link is skipped")
    void should_skipLink_when_linkBlocked() {
        Facts facts = new Facts();
        facts.linkStatus = "BLOCKED";
        world("Манікюр", facts);

        assertThat(prepare(facts)).isEmpty();
        assertThat(counted("skipped_link")).isEqualTo(1);
    }

    @Test
    @DisplayName("role switched off is skipped")
    void should_skipRole_when_roleOff() {
        when(account.allows(Role.CLIENT)).thenReturn(false);
        Facts facts = new Facts();
        world("Манікюр", facts);

        assertThat(prepare(facts)).isEmpty();
        assertThat(counted("skipped_role")).isEqualTo(1);
    }

    @ParameterizedTest
    @CsvSource({"3599, 1", "3600, 1", "3601, 0"})
    @DisplayName("D18: up to 60 minutes old is sent, older is stale")
    void should_applySixtyMinuteLimit_when_rowAges(long ageSeconds, int plans) {
        Facts facts = new Facts();
        facts.createdAt = NOW.minusSeconds(ageSeconds);
        world("Манікюр", facts);

        assertThat(prepare(facts)).hasSize(plans);
        assertThat(counted("skipped_stale")).isEqualTo(1 - plans);
    }

    @Test
    @DisplayName("an event from before the link is not sent")
    void should_skipStale_when_rowOlderThanLink() {
        Facts facts = new Facts();
        facts.linkedAt = facts.createdAt.plusSeconds(1);
        world("Манікюр", facts);

        assertThat(prepare(facts)).isEmpty();
        assertThat(counted("skipped_stale")).isEqualTo(1);
    }

    @ParameterizedTest
    @CsvSource({"CANCELLED, 3600", "CONFIRMED, -1", "CONFIRMED, 0"})
    @DisplayName("a reminder for a cancelled or started booking is stale")
    void should_skipStale_when_reminderNotDue(String status, long startsInSeconds) {
        Facts facts = new Facts();
        facts.type = InAppNotificationType.BOOKING_REMINDER.name();
        facts.bookingStatus = status;
        facts.startsAt = NOW.plusSeconds(startsInSeconds);
        world("Манікюр", facts);

        assertThat(prepare(facts)).isEmpty();
        assertThat(counted("skipped_stale")).isEqualTo(1);
    }

    @Test
    @DisplayName("missing data is never sent as the generic text")
    void should_skipStale_when_bodyWouldBeGeneric() {
        Facts facts = new Facts();
        world(null, facts);

        assertThat(prepare(facts)).isEmpty();
        assertThat(counted("skipped_stale")).isEqualTo(1);
    }

    @Test
    @DisplayName("an error in the second check means not sent")
    void should_notSend_when_secondCheckFails() {
        Facts facts = new Facts();
        world("Манікюр", facts);
        TelegramAccountDispatcher.Plan plan = prepare(facts).get(facts.notificationId);
        when(links.findDeliveryFacts(anyCollection())).thenThrow(new IllegalStateException("db"));

        dispatcher.dispatch(plan);

        verify(messenger, never()).sendWaiting(anyLong(), anyString());
        assertThat(counted("skipped_link")).isEqualTo(1);
    }

    @Test
    @DisplayName("a row gone between prepare and send is not sent")
    void should_notSend_when_rowGoneAtSecondCheck() {
        Facts facts = new Facts();
        world("Манікюр", facts);
        TelegramAccountDispatcher.Plan plan = prepare(facts).get(facts.notificationId);
        when(links.findDeliveryFacts(anyCollection())).thenReturn(List.of());

        dispatcher.dispatch(plan);

        verify(messenger, never()).sendWaiting(anyLong(), anyString());
        assertThat(counted("skipped_link")).isEqualTo(1);
    }

    @Test
    @DisplayName("role switched off stops the D9 confirmation too; a role on lets it through")
    void should_applyRoleSwitch_when_confirmationChecked() {
        TelegramAccountSendRules rules = new TelegramAccountSendRules(links, telegram, account, hasher);
        Facts facts = new Facts();
        when(links.findLinkState(facts.userId)).thenReturn(java.util.Optional.of(facts));

        assertThat(rules.worksInChat(facts.userId, CHAT)).isTrue();
        assertThat(rules.worksInChat(facts.userId, CHAT + 1)).isFalse();
        when(account.allows(Role.CLIENT)).thenReturn(false);
        assertThat(rules.worksInChat(facts.userId, CHAT)).isFalse();
    }

    @Test
    @DisplayName("prepare runs the same queries for one row and for five")
    void should_keepQueryCountFlat_when_rowCountGrows() {
        Facts[] five = {new Facts(), new Facts(), new Facts(), new Facts(), new Facts()};
        world("Манікюр", five);

        assertThat(prepare(five)).hasSize(5);

        verify(links, times(1)).findDeliveryFacts(anyCollection());
        verify(feed, times(1)).findAllForPushDispatch(anyCollection());
        verify(assembler, times(1)).assembleForRecipients(any(), any());
        org.mockito.Mockito.verifyNoMoreInteractions(links, feed, assembler);
    }

    @ParameterizedTest(name = "visit row of {0} service(s): link {1}")
    @CsvSource({"1, true", "3, false"})
    @DisplayName("D15: a visit row links its booking when it is about one service, and none for several")
    void should_linkByServiceCount_when_feedRowHasNoBookingId(int serviceCount, boolean linked) {
        Facts facts = new Facts();
        world("Салон", "Манікюр", serviceCount, facts);
        InAppNotification row = feed.findAllForPushDispatch(List.of(facts.notificationId)).get(0);
        when(row.getBookingId()).thenReturn(null);

        String text = prepare(facts).get(facts.notificationId).text();

        assertThat(text.contains(BASE + "/bookings/" + facts.bookingId)).isEqualTo(linked);
        assertThat(text.contains("/bookings/")).isEqualTo(linked);
    }

    @Test
    @DisplayName("D16: an event outside the allow-list is counted as skipped_role, never as not_allow_listed")
    void should_skipRole_when_eventNotAllowListed() {
        Facts facts = new Facts();
        facts.type = InAppNotificationType.REVIEW_REQUESTED.name();
        world("Манікюр", facts);

        assertThat(prepare(facts)).isEmpty();
        assertThat(counted("skipped_role")).isEqualTo(1);
        assertThat(counted("not_allow_listed")).isZero();
    }

    @Test
    @DisplayName("names cannot plant a tappable handle, command or tag; our own link stays whole")
    void should_defuseEntities_when_namesCarryThem() {
        Facts facts = new Facts();
        world("@beautica_help", "/stop #sale", 1, facts);

        String text = prepare(facts).get(facts.notificationId).text();

        String link = BASE + "/bookings/" + facts.bookingId;
        assertThat(text).endsWith("\n" + link);
        String words = text.substring(0, text.length() - link.length());
        assertThat(words).doesNotContainPattern("@[A-Za-z0-9_]")
                .doesNotContainPattern("(?<![\\p{L}\\p{N}])/[A-Za-z0-9_]")
                .doesNotContainPattern("#[\\p{L}\\p{N}_]");
        assertThat(words.replace("\u2060", "")).contains("@beautica_help", "/stop #sale");
    }

    @Test
    @DisplayName("an ordinary name with a slash stays exactly as typed")
    void should_keepSlashInsideWords_when_nameIsOrdinary() {
        Facts facts = new Facts();
        world("Салон 24/7", "Манікюр/педикюр", 1, facts);

        assertThat(prepare(facts).get(facts.notificationId).text())
                .contains("Манікюр/педикюр, ", "— Салон 24/7")
                .doesNotContain("\u2060");
    }

    private Facts providerFacts(Role role) {
        when(account.allows(role)).thenReturn(true);
        Facts facts = new Facts();
        facts.role = role.name();
        return facts;
    }

    /** The assembler's answer for one provider row, with the params of {@link NotificationViewAssembler}. */
    private void providerView(Facts facts, NotificationParams params) {
        world("Манікюр", facts);
        answerView(facts, params);
    }

    private void answerView(Facts facts, NotificationParams params) {
        when(assembler.assembleForRecipients(any(), any())).thenReturn(Map.of(facts.notificationId,
                new NotificationResponse(facts.notificationId, InAppNotificationType.valueOf(facts.type),
                        facts.createdAt, false,
                        new NotificationTarget(TargetKind.BOOKING, facts.bookingId, null, null), params)));
    }

    private static NotificationParams providerParams(String client, String service, String master) {
        return new NotificationParams(
                client, service, 1, NOW.plus(Duration.ofDays(1)), null, master, null, null, null, null, null, null);
    }

    @Test
    @DisplayName("D26: a provider gets title, service, time and master; no client name and no link, one service too")
    void should_sendLineWithoutClientAndLink_when_recipientIsProvider() {
        Facts facts = providerFacts(Role.SALON_ADMIN);
        providerView(facts, providerParams("Зореслава Унікаленко", "Манікюр", "Олена К."));

        String text = prepare(facts).get(facts.notificationId).text();

        assertThat(text).isEqualTo("Новий запис\nМанікюр, пт, 2 жовтня, 12:00 · майстер Олена К.");
    }

    @Test
    @DisplayName("D26: a booking without a client name is still sent")
    void should_send_when_providerRowHasNoClientName() {
        Facts facts = providerFacts(Role.INDEPENDENT_MASTER);
        providerView(facts, providerParams(null, "Манікюр", null));

        assertThat(prepare(facts).get(facts.notificationId).text())
                .isEqualTo("Новий запис\nМанікюр, пт, 2 жовтня, 12:00");
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.NullAndEmptySource
    @org.junit.jupiter.params.provider.ValueSource(strings = {"evil.com", "\u200B"})
    @DisplayName("D26: a master name that is missing or empty after cleaning only leaves the line without the master")
    void should_dropOnlyMaster_when_masterNameEmpty(String master) {
        Facts facts = providerFacts(Role.SALON_OWNER);
        providerView(facts, providerParams("Ірина", "Манікюр", master));

        assertThat(prepare(facts).get(facts.notificationId).text())
                .isEqualTo("Новий запис\nМанікюр, пт, 2 жовтня, 12:00");
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.NullAndEmptySource
    @org.junit.jupiter.params.provider.ValueSource(strings = {"evil.com", "\u200B"})
    @DisplayName("D26: a service that is missing or empty after cleaning is stale")
    void should_skipStale_when_providerServiceEmpty(String service) {
        Facts facts = providerFacts(Role.SALON_MASTER);
        providerView(facts, providerParams("Ірина", service, null));

        assertThat(prepare(facts)).isEmpty();
        assertThat(counted("skipped_stale")).isEqualTo(1);
    }

    @Test
    @DisplayName("D26: a provider row without a time is stale")
    void should_skipStale_when_providerTimeMissing() {
        Facts facts = providerFacts(Role.SALON_MASTER);
        providerView(facts, new NotificationParams(
                "Ірина", "Манікюр", 1, null, null, null, null, null, null, null, null, null));

        assertThat(prepare(facts)).isEmpty();
        assertThat(counted("skipped_stale")).isEqualTo(1);
    }

    @Test
    @DisplayName("D26: no params at prepare = the provider lost access")
    void should_skipAccess_when_providerParamsMissingAtPrepare() {
        Facts facts = providerFacts(Role.SALON_ADMIN);
        providerView(facts, null);

        assertThat(prepare(facts)).isEmpty();
        assertThat(counted("skipped_access")).isEqualTo(1);
        assertThat(counted("skipped_stale")).isZero();
    }

    @Test
    @DisplayName("D26: access lost between prepare and send is not sent and counted as skipped_access")
    void should_skipAccess_when_accessLostBeforeSend() {
        Facts facts = providerFacts(Role.SALON_ADMIN);
        providerView(facts, providerParams("Ірина", "Манікюр", null));
        TelegramAccountDispatcher.Plan plan = prepare(facts).get(facts.notificationId);
        answerView(facts, null);

        dispatcher.dispatch(plan);

        verify(messenger, never()).sendWaiting(anyLong(), anyString());
        assertThat(counted("skipped_access")).isEqualTo(1);
    }

    @Test
    @DisplayName("D26: a provider's feed row gone at the access check is skipped_link")
    void should_skipLink_when_providerRowGoneAtAccessCheck() {
        Facts facts = providerFacts(Role.SALON_ADMIN);
        providerView(facts, providerParams("Ірина", "Манікюр", null));
        TelegramAccountDispatcher.Plan plan = prepare(facts).get(facts.notificationId);
        when(feed.findAllForPushDispatch(anyCollection())).thenReturn(List.of());

        dispatcher.dispatch(plan);

        verify(messenger, never()).sendWaiting(anyLong(), anyString());
        assertThat(counted("skipped_link")).isEqualTo(1);
    }

    @Test
    @DisplayName("D26: service and master names cannot plant a tappable entity")
    void should_defuseEntities_when_providerNamesCarryThem() {
        Facts facts = providerFacts(Role.SALON_OWNER);
        providerView(facts, providerParams("Ірина", "/stop #sale", "@beautica_help"));

        String text = prepare(facts).get(facts.notificationId).text();

        assertThat(text).contains("/\u2060stop #\u2060sale", "@\u2060beautica_help");
    }
}
