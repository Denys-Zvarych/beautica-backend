package com.beautica.notification.telegram.account;

import com.beautica.notification.service.EmailDeliveryException;
import com.beautica.notification.inapp.service.InAppNotificationService;
import com.beautica.notification.service.NotificationOutboxDrainWorker;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

@DisplayName("Telegram account link — security notice (phase 772 D11)")
class TelegramAccountLinkedNoticeIT extends AbstractTelegramAccountIT {

    private static final long CHAT = 7_721_000_001L;
    private static final long OTHER_CHAT = 7_721_000_002L;

    @Autowired private NotificationOutboxDrainWorker drainWorker;
    @Autowired private com.beautica.notification.inapp.repository.InAppNotificationRepository feedRepository;
    @Autowired private com.beautica.notification.inapp.service.NotificationViewAssembler assembler;
    @Autowired private org.springframework.transaction.support.TransactionTemplate transactions;
    @MockitoSpyBean private InAppNotificationService inAppNotifications;

    private TelegramAccountTestSupport.Client confirmedEmailClient() {
        var client = data.client();
        jdbcTemplate.update("UPDATE users SET email_verified = true WHERE id = ?", client.id());
        return client;
    }

    private int feedRows(UUID userId) {
        return data.count("SELECT count(*) FROM in_app_notification WHERE recipient_user_id = ? "
                + "AND type = 'SECURITY_TELEGRAM_LINKED'", userId);
    }

    private int emailRows(UUID userId) {
        return data.count("SELECT count(*) FROM notification_outbox WHERE event_type = 'TELEGRAM_LINKED_EMAIL' "
                + "AND aggregate_id = ?", userId);
    }

    @Test
    @DisplayName("a new link writes the feed row and the email row; a renewal writes neither; a new chat again")
    void should_writeNoticeForEveryNewChatOnly_when_linking() {
        var client = confirmedEmailClient();
        var booking = data.booking(client);

        connect(client, booking, CHAT);
        assertThat(feedRows(client.id())).isEqualTo(1);
        assertThat(emailRows(client.id())).isEqualTo(1);

        connect(client, booking, CHAT);
        assertThat(feedRows(client.id())).isEqualTo(1);
        assertThat(emailRows(client.id())).isEqualTo(1);

        // Two notices inside one second share the TYPE:<user>:<epoch s> dedup key.
        jdbcTemplate.update("UPDATE in_app_notification SET dedup_key = type || ':' || recipient_user_id || ':1'");
        connect(client, booking, OTHER_CHAT);
        assertThat(feedRows(client.id())).isEqualTo(2);
        assertThat(emailRows(client.id())).isEqualTo(2);
    }

    @Test
    @DisplayName("no confirmed email: the feed row only")
    void should_skipEmailRow_when_noConfirmedEmail() {
        var client = data.client();

        connect(client, data.booking(client), CHAT);

        assertThat(feedRows(client.id())).isEqualTo(1);
        assertThat(emailRows(client.id())).isZero();
    }

    @Test
    @DisplayName("the first email send fails, the retried row delivers")
    void should_retryEmail_when_firstSendFails() {
        var client = confirmedEmailClient();
        connect(client, data.booking(client), CHAT);
        doThrow(new EmailDeliveryException("email/contact-changed", true)).doNothing()
                .when(emailNotificationService).sendTelegramLinkedEmail(any(), anyBoolean());

        drainWorker.drain();
        jdbcTemplate.update("UPDATE notification_outbox SET not_before = NULL");
        drainWorker.drain();

        verify(emailNotificationService, times(2)).sendTelegramLinkedEmail(any(), anyBoolean());
        assertThat(jdbcTemplate.queryForObject("SELECT status FROM notification_outbox "
                + "WHERE event_type = 'TELEGRAM_LINKED_EMAIL'", String.class)).isEqualTo("SENT");
    }

    @Test
    @DisplayName("a failed notice insert rolls the link back")
    void should_writeNoLink_when_noticeFails() {
        var client = data.client();
        accountLinks.claim(issueRaw(data.booking(client)), CHAT);
        // Stub behind the transaction proxy: the stubbing call itself must not need a transaction.
        InAppNotificationService target = org.springframework.test.util.AopTestUtils
                .getUltimateTargetObject(inAppNotifications);
        doThrow(new IllegalStateException("notice")).when(target)
                .notifySecurityNotice(any(), any(), any(), any());

        assertThatThrownBy(() -> share(client, CHAT)).isInstanceOf(IllegalStateException.class);

        assertThat(data.links(client.id())).isZero();
    }

    @Test
    @DisplayName("the assembled push body of the stored row is the support line, not the generic text")
    void should_assembleTheNoticeText_when_rowIsResolved() {
        var client = data.client();
        connect(client, data.booking(client), CHAT);
        UUID row = jdbcTemplate.queryForObject("SELECT id FROM in_app_notification "
                + "WHERE type = 'SECURITY_TELEGRAM_LINKED' AND recipient_user_id = ?", UUID.class, client.id());

        String body = transactions.execute(status -> {
            var rows = feedRepository.findAllForPushDispatch(java.util.List.of(row));
            var view = assembler.assembleForRecipients(rows,
                    java.util.Map.of(client.id(), com.beautica.auth.Role.CLIENT)).get(row);
            return com.beautica.notification.inapp.push.PushCopy.body(rows.get(0).getType(), true, view.params(),
                    clock);
        });

        assertThat(body).isEqualTo(com.beautica.notification.inapp.push.SecurityNoticeExpectedCopy.PUSH_BODY);
    }

    @Test
    @DisplayName("push off: the feed row, no push row, and the drained email goes to the confirmed address")
    void should_mailTheConfirmedAddress_when_pushOff() {
        var client = confirmedEmailClient();
        connect(client, data.booking(client), CHAT);

        drainWorker.drain();

        assertThat(feedRows(client.id())).isEqualTo(1);
        assertThat(data.count("SELECT count(*) FROM notification_outbox WHERE event_type = 'INAPP_PUSH'")).isZero();
        verify(emailNotificationService).sendTelegramLinkedEmail(org.mockito.ArgumentMatchers.eq(jdbcTemplate.queryForObject(
                "SELECT email FROM users WHERE id = ?", String.class, client.id())),
                org.mockito.ArgumentMatchers.eq(false));
    }
}
