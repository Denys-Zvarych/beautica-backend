package com.beautica.notification.telegram.account;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * Phase 772 (D17) — the change happens between {@code prepare} and the send (the test holds the gap open by calling the
 * two itself), against the real query and Postgres.
 */
@DisplayName("Telegram account — nothing is sent when the world changes before the send (phase 772)")
class TelegramAccountRecheckIT extends AbstractTelegramAccountIT {

    private static final long CHAT = 7_723_000_001L;

    @Autowired private TelegramAccountDispatcher dispatcher;
    @Autowired private AccountBookingDetailsSender detailsSender;
    @Autowired private com.beautica.notification.service.NotificationOutboxDrainWorker drainWorker;
    @Autowired private org.springframework.transaction.support.TransactionTemplate transactions;
    @Autowired private com.beautica.notification.inapp.service.InAppNotificationService notifications;
    @org.springframework.test.context.bean.override.mockito.MockitoSpyBean
    private com.beautica.config.TelegramAccountProperties accountProperties;
    @org.springframework.test.context.bean.override.mockito.MockitoSpyBean
    private TelegramAccountLinkRepository linkRepositorySpy;

    /** What happens after the message was prepared. */
    enum Change {
        STOP, PHONE_CHANGED, INACTIVE, OTHER_CHAT, BLOCKED, ACCOUNT_REMOVED
    }

    private record Ready(TelegramAccountTestSupport.Client client, TelegramAccountTestSupport.Attached booking) {
    }

    private Ready connected() {
        var client = data.client();
        var booking = data.booking(client);
        connect(client, booking, CHAT);
        // The push body needs the counterpart's name; without it the message is dropped as incomplete.
        jdbcTemplate.update("UPDATE users SET first_name = 'Олена', last_name = 'Тестова' "
                + "WHERE id IN (SELECT m.user_id FROM masters m JOIN bookings b ON b.master_id = m.id "
                + "WHERE b.id = ?)", booking.bookingId());
        clearInvocations(telegram);
        return new Ready(client, booking);
    }

    private UUID feedRow(Ready ready, String type) {
        UUID id = UUID.randomUUID();
        jdbcTemplate.update("INSERT INTO in_app_notification (id, recipient_user_id, type, booking_id, dedup_key) "
                + "VALUES (?, ?, ?, ?, ?)", id, ready.client().id(), type, ready.booking().bookingId(), type + ":" + ready.booking().bookingId());
        return id;
    }

    private void apply(Change change, Ready ready) {
        UUID userId = ready.client().id();
        switch (change) {
            case STOP -> assertThat(accountLinks.stopChat(CHAT)).isTrue();
            case PHONE_CHANGED -> jdbcTemplate.update(
                    "UPDATE users SET phone_number = '+380639999999' WHERE id = ?", userId);
            case INACTIVE -> jdbcTemplate.update("UPDATE users SET is_active = false WHERE id = ?", userId);
            case OTHER_CHAT -> jdbcTemplate.update(
                    "UPDATE telegram_account_links SET chat_id = ? WHERE user_id = ?", CHAT + 1, userId);
            case BLOCKED -> accountLinks.markBlocked(CHAT);
            case ACCOUNT_REMOVED -> {
                jdbcTemplate.update("DELETE FROM telegram_account_link_tokens WHERE user_id = ?", userId);
                jdbcTemplate.update("DELETE FROM telegram_account_links WHERE user_id = ?", userId);
                jdbcTemplate.update("DELETE FROM in_app_notification WHERE recipient_user_id = ?", userId);
            }
        }
    }

    private TelegramAccountDispatcher.Plan prepare(UUID notificationId) {
        Map<UUID, TelegramAccountDispatcher.Plan> plans = dispatcher.prepare(List.of(notificationId));
        assertThat(plans).containsKey(notificationId);
        return plans.get(notificationId);
    }

    @Test
    @DisplayName("control: with no change the prepared message goes out")
    void should_send_when_nothingChanged() {
        Ready ready = connected();

        dispatcher.dispatch(prepare(feedRow(ready, "BOOKING_CREATED")));

        verify(telegram).sendWaiting(org.mockito.ArgumentMatchers.eq(CHAT), anyString());
    }

    @Test
    @DisplayName("a renewal from the same chat between prepare and send does not drop the message")
    void should_send_when_linkRenewedInSameChatBeforeSend() {
        Ready ready = connected();
        var plan = prepare(feedRow(ready, "BOOKING_CREATED"));
        clock.advance(java.time.Duration.ofMinutes(5));
        connect(ready.client(), ready.booking(), CHAT);
        clearInvocations(telegram);

        dispatcher.dispatch(plan);

        verify(telegram).sendWaiting(org.mockito.ArgumentMatchers.eq(CHAT), anyString());
    }

    @ParameterizedTest
    @EnumSource(Change.class)
    @DisplayName("a change between prepare and send stops the message")
    void should_sendNothing_when_changedBeforeSend(Change change) {
        Ready ready = connected();
        var plan = prepare(feedRow(ready, "BOOKING_CREATED"));
        apply(change, ready);

        dispatcher.dispatch(plan);

        verify(telegram, never()).sendWaiting(anyLong(), anyString());
    }

    @Test
    @DisplayName("the feed row read in the app meanwhile is not repeated in Telegram")
    void should_sendNothing_when_feedRowReadBeforeSend() {
        Ready ready = connected();
        UUID row = feedRow(ready, "BOOKING_CREATED");
        var plan = prepare(row);
        jdbcTemplate.update("UPDATE in_app_notification SET read_at = NOW() WHERE id = ?", row);

        dispatcher.dispatch(plan);

        verify(telegram, never()).sendWaiting(anyLong(), anyString());
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {
            "UPDATE bookings SET status = 'CANCELLED' WHERE id = ?",
            "UPDATE bookings SET starts_at = NOW() - interval '1 minute', ends_at = NOW() + interval '1 hour' "
                    + "WHERE id = ?"})
    @DisplayName("a reminder is dropped when the booking was cancelled or has started")
    void should_sendNoReminder_when_bookingNoLongerDue(String change) {
        Ready ready = connected();
        var plan = prepare(feedRow(ready, "BOOKING_REMINDER"));
        jdbcTemplate.update(change, ready.booking().bookingId());

        dispatcher.dispatch(plan);

        verify(telegram, never()).sendWaiting(anyLong(), anyString());
    }

    @Test
    @DisplayName("control: the D9 confirmation goes out with no change")
    void should_sendConfirmation_when_nothingChanged() {
        Ready ready = connected();

        detailsSender.sendConfirmation(ready.client().id(), CHAT, ready.booking().bookingId());

        verify(telegram).sendWaiting(org.mockito.ArgumentMatchers.eq(CHAT), anyString());
    }

    @ParameterizedTest
    @EnumSource(Change.class)
    @DisplayName("D9: the confirmation is checked right before it is sent too")
    void should_sendNoConfirmation_when_changedBeforeSend(Change change) {
        Ready ready = connected();
        apply(change, ready);

        detailsSender.sendConfirmation(ready.client().id(), CHAT, ready.booking().bookingId());

        verify(telegram, never()).sendWaiting(anyLong(), anyString());
    }

    @Test
    @DisplayName("the role switched off between prepare and send: nothing, neither message nor confirmation")
    void should_sendNothing_when_roleSwitchedOffBeforeSend() {
        Ready ready = connected();
        var plan = prepare(feedRow(ready, "BOOKING_CREATED"));
        org.mockito.Mockito.doReturn(false).when(accountProperties).allows(org.mockito.ArgumentMatchers.any());

        dispatcher.dispatch(plan);
        detailsSender.sendConfirmation(ready.client().id(), CHAT, ready.booking().bookingId());

        verify(telegram, never()).sendWaiting(anyLong(), anyString());
    }

    @Test
    @DisplayName("the check itself fails: not sent, neither the message nor the confirmation")
    void should_sendNothing_when_checkFails() {
        Ready ready = connected();
        var plan = prepare(feedRow(ready, "BOOKING_CREATED"));
        var boom = new org.springframework.dao.QueryTimeoutException("check");
        org.mockito.Mockito.doThrow(boom).when(linkRepositorySpy)
                .findDeliveryFacts(org.mockito.ArgumentMatchers.any());
        org.mockito.Mockito.doThrow(boom).when(linkRepositorySpy)
                .findLinkState(org.mockito.ArgumentMatchers.any());

        dispatcher.dispatch(plan);
        detailsSender.sendConfirmation(ready.client().id(), CHAT, ready.booking().bookingId());

        verify(telegram, never()).sendWaiting(anyLong(), anyString());
    }

    @Test
    @DisplayName("through the real drain: /stop committed by another thread after prepare stops the send")
    void should_sendNothing_when_stopCommitsBetweenPrepareAndSendOfTheDrain() {
        Ready ready = connected();
        jdbcTemplate.update("DELETE FROM notification_outbox");
        transactions.executeWithoutResult(status -> notifications.notifyClientOnlyBulk(
                com.beautica.notification.inapp.entity.InAppNotificationType.BOOKING_CANCELLED_SALON_CLOSED,
                List.of(ready.booking().bookingId()), null));
        assertThat(data.count("SELECT count(*) FROM notification_outbox WHERE event_type = 'INAPP_TELEGRAM'"))
                .isEqualTo(1);
        var stopped = new java.util.concurrent.atomic.AtomicBoolean();
        org.mockito.Mockito.doAnswer(invocation -> {
            // The second read of the facts is the check before the send: /stop commits first, on its own thread.
            if (stopped.getAndSet(true)) {
                java.util.concurrent.CompletableFuture.runAsync(() -> accountLinks.stopChat(CHAT))
                        .get(10, java.util.concurrent.TimeUnit.SECONDS);
            }
            // A repository proxy has no "real method"; the spy's default answer forwards to it.
            return org.mockito.Mockito.mockingDetails(linkRepositorySpy).getMockCreationSettings()
                    .getDefaultAnswer().answer(invocation);
        }).when(linkRepositorySpy).findDeliveryFacts(org.mockito.ArgumentMatchers.any());

        drainWorker.drain();

        assertThat(data.links(ready.client().id())).as("/stop ran inside the drain").isZero();
        verify(telegram, never()).sendWaiting(anyLong(), anyString());
    }
}
